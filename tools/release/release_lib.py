#!/usr/bin/env python3
"""Helpers for tools/release/*.sh (ADR-0043). Stdlib only; every check that a release rests on is here,
so it can be selftested (`release_lib.py selftest`) instead of living in shell one-liners.

    clean                         D4: refuse a working copy whose gate input differs from the commit
    revision-check                D2: the root and webui-bom <revision> defaults are equal
    module-sets                   D7.1: modules the BOM manages / does not manage, and the packs, as JSON
    consumer-pom V STAGING OUT    D7.1+D7.2: write the scratch consumer pom
    check-deps LIST V             D7.1: every resolved com.soliscode.webui coordinate is V; no SNAPSHOT
    check-files DIR V             D7.2: the copied plugin jar and fat jar are what market runs
    npm-order DIR                 D7: the staged tarballs, leaves first
    npm-names DIR                 the package names in the staged tarballs
    npm-check-staging DIR V SRC   D7.4: exactly SRC's packages are staged, each pinning V for itself and every sibling
    npm-consumer DIR V OUT        D7.4: write the scratch npm consumer (overrides -> file:)
    npm-check-installed OUT V     D7.4: each package resolved at V with every exports target present
    tsc-check OUTPUT              D7.4: tsc errors in OUR packages fail; third-party .d.ts errors are listed
    maven-publish STAGING REPO V  D6: copy */V only, and the parent POM the root names; MERGE maven-metadata.xml
    parent-gav                    ADR-0051 D6: the root pom.xml's <parent>, as G:A:V
    parent-pom M2                 ADR-0051 D6: the installed parent POM's path in the local repo M2; refuse if missing
    check-parent REPO_URL REF     ADR-0051 D6: REPO holds the parent POM, byte-identical to the repo dir REF's
    parent-publishable STAGING REPO_URL  ADR-0051 D6: REPO's parent version is absent or exactly staging's
    pack-zip PACKDIR OUT          ADR-0046 D3: zip a built pack's dist/ as <id>/..., reproducibly
    pack-pom ID V OUT             ADR-0046 D3: render tools/release/pack-pom.xml; refuse anything uninterpolated
    resolved-from M2 V REPO_ID REPO_URL [G:A:V]  #292: every com.soliscode.webui:*:V in the local repo M2
                                  came from REPO_ID at REPO_URL (#347); and so did G:A:V, when given (the
                                  parent, ADR-0051 D6)
    issues FROM TO                D8: the issues merged in FROM..TO, from first-parent merge and squash subjects
    selftest
"""

import filecmp
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import xml.etree.ElementTree as ET
import zipfile

ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
GROUP = "com.soliscode.webui"
NS = {"m": "http://maven.apache.org/POM/4.0.0"}

# D4. Derived from a dry run of `git status --porcelain --ignored` on this repo's working copy.
BUILD_OUTPUT = {"node_modules", "target", "dist", ".turbo", "coverage", "test-results",
                "playwright-report", "blob-report", ".flattened-pom.xml", "__pycache__"}
IDE_METADATA = {".idea", ".project", ".classpath", ".settings", ".vscode", ".DS_Store"}
# An input, but it only replays earlier failures FIRST: it can make a run stricter, never more lenient.
REPLAY_ONLY = {".jqwik-database"}
ALLOWED_PATHS = {".claude/settings.local.json"}


def die(msg, code=1):
    print(f"release_lib: {msg}", file=sys.stderr)
    sys.exit(code)


# ---------------------------------------------------------------------------------------------- D4
def ignored_offender(path):
    """None if an ignored path is allowed, else the reason it is not."""
    path = path.rstrip("/")
    parts = path.split("/")
    if path in ALLOWED_PATHS:
        return None
    if any(p in BUILD_OUTPUT | IDE_METADATA | REPLAY_ONLY for p in parts):
        return None
    if parts[-1].endswith(".iml") or any(parts[i:i + 2] == ["src", "gen"] for i in range(len(parts) - 1)):
        return None
    return "ignored, but not build output or IDE metadata: a gate may read it and the release build will not"


def clean_offenders(porcelain):
    """Offenders in `git status --porcelain --ignored --untracked-files=all` output."""
    out = []
    for line in porcelain.splitlines():
        if not line.strip():
            continue
        code, path = line[:2], line[3:]
        if code == "!!":
            why = ignored_offender(path)
            if why:
                out.append(f"{path}: {why}")
        else:
            out.append(f"{path}: {'untracked' if code == '??' else 'modified'} — not in the commit")
    return out


def cmd_clean():
    porcelain = subprocess.run(["git", "status", "--porcelain", "--ignored", "--untracked-files=all"],
                               cwd=ROOT, capture_output=True, text=True, check=True).stdout
    offenders = clean_offenders(porcelain)
    for o in offenders:
        print(f"  {o}")
    return 1 if offenders else 0


# ---------------------------------------------------------------------------------------------- D2
def pom(path):
    return ET.parse(path).getroot()


def text(el, xpath):
    found = el.find(xpath, NS)
    return found.text.strip() if found is not None and found.text else None


def cmd_revision_check():
    root_rev = text(pom(os.path.join(ROOT, "pom.xml")), "m:properties/m:revision")
    bom_rev = text(pom(os.path.join(ROOT, "server/webui-bom/pom.xml")), "m:properties/m:revision")
    if not root_rev or root_rev != bom_rev:
        die(f"<revision> differs: root {root_rev!r}, webui-bom {bom_rev!r} (ADR-0043 D2: they must be equal)")
    # The npm side of the same rule: in-tree package versions are the never-published placeholder
    # (D1). The client version (#251, tools/client-version) reads "not the placeholder" as "a stamped
    # release build", so a stray bump would make every dev build claim to be a release.
    problems = npm_placeholder_problems(source_package_versions(ROOT))
    if problems:
        # In the message itself: both callers discard stdout (`revision-check >/dev/null`).
        die(f"revision-check: not at the placeholder {NPM_PLACEHOLDER}: " + "; ".join(problems))
    print(f"revision-check: root and webui-bom both default to {root_rev}; client packages at {NPM_PLACEHOLDER}")
    return 0


NPM_PLACEHOLDER = "0.1.0"


def source_package_versions(src):
    out = {}
    for parts in PACKAGE_DIRS:
        packages = os.path.join(src, *parts)
        if not os.path.isdir(packages):
            continue
        for d in sorted(os.listdir(packages)):
            pj = os.path.join(packages, d, "package.json")
            if os.path.isfile(pj):
                with open(pj, encoding="utf-8") as f:
                    m = json.load(f)
                out[m["name"]] = m.get("version")
    return out


def npm_placeholder_problems(versions):
    return [f"{n}: version {v}, not the placeholder {NPM_PLACEHOLDER}"
            for n, v in sorted(versions.items()) if v != NPM_PLACEHOLDER]


# -------------------------------------------------------------------------------------------- D7.1
def pack_artifacts():
    """The Maven artifact of each panel pack (ADR-0046 D3): webui-pack-<id> for each client/packs/<id>, a zip
    release.sh deploys from the client build. Derived from the directory, never hand-listed."""
    packs_dir = os.path.join(ROOT, "client", "packs")
    return sorted(f"webui-pack-{d}" for d in os.listdir(packs_dir)
                  if os.path.isfile(os.path.join(packs_dir, d, "pack.json")))


def classify(modules, managed, packs):
    """The reactor modules split by whether the BOM manages them, the packs, and what is wrong with the BOM.

    A pack is not a module (a reactor module would make `mvn verify` need the client build), so it is its
    own set; every pack must be managed (consumers resolve it through the BOM), and the BOM may manage
    nothing that is neither a module nor a pack."""
    managed = set(managed)
    problems = []
    stray = sorted(managed - set(modules) - set(packs))
    if stray:
        problems.append(f"webui-bom manages artifacts that are neither modules nor packs: {stray}")
    unmanaged_packs = sorted(set(packs) - managed)
    if unmanaged_packs:
        problems.append(f"webui-bom does not manage the panel pack artifacts {unmanaged_packs}")
    return {"managed": sorted(m for m in modules if m in managed),
            "unmanaged": sorted(m for m in modules if m not in managed),
            "packs": sorted(packs),
            "problems": problems}


def module_sets():
    root = pom(os.path.join(ROOT, "pom.xml"))
    modules = []
    for m in root.findall("m:modules/m:module", NS):
        a = text(pom(os.path.join(ROOT, m.text.strip(), "pom.xml")), "m:artifactId")
        if a != "webui-bom":
            modules.append(a)
    bom = pom(os.path.join(ROOT, "server/webui-bom/pom.xml"))
    managed = {text(d, "m:artifactId") for d in bom.findall("m:dependencyManagement/m:dependencies/m:dependency", NS)
               if text(d, "m:groupId") == GROUP}
    return classify(modules, managed, pack_artifacts())


def checked_module_sets():
    sets = module_sets()
    if sets["problems"]:
        die("; ".join(sets["problems"]))
    return sets


def cmd_module_sets():
    print(json.dumps(checked_module_sets(), indent=2))
    return 0


def consumer_pom(version, staging_url, sets):
    deps = "".join(f"""
    <dependency><groupId>{GROUP}</groupId><artifactId>{a}</artifactId></dependency>""" for a in sets["managed"])
    deps += "".join(f"""
    <dependency><groupId>{GROUP}</groupId><artifactId>{a}</artifactId><version>{version}</version></dependency>"""
                    for a in sets["unmanaged"])
    # A pack is a zip, resolved through the BOM with NO version here: a BOM entry with the wrong type or a
    # literal version then fails this consumer's resolution or check-deps (ADR-0046 D3).
    deps += "".join(f"""
    <dependency><groupId>{GROUP}</groupId><artifactId>{a}</artifactId><type>zip</type></dependency>"""
                    for a in sets["packs"])
    return f"""<?xml version="1.0" encoding="UTF-8"?>
<!-- Generated by tools/release/release_lib.py (ADR-0043 D7.1/D7.2): a consumer of release {version}. -->
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>release.check</groupId>
  <artifactId>webui-release-consumer</artifactId>
  <version>1</version>
  <packaging>pom</packaging>
  <repositories>
    <repository>
      <id>webui-release-staging-{version}</id>
      <url>{staging_url}</url>
    </repository>
  </repositories>
  <dependencyManagement>
    <dependencies>
      <dependency>
        <groupId>{GROUP}</groupId><artifactId>webui-bom</artifactId><version>{version}</version>
        <type>pom</type><scope>import</scope>
      </dependency>
    </dependencies>
  </dependencyManagement>
  <dependencies>{deps}
  </dependencies>
</project>
"""


def cmd_consumer_pom(version, staging_url, out):
    os.makedirs(out, exist_ok=True)
    with open(os.path.join(out, "pom.xml"), "w", encoding="utf-8") as f:
        f.write(consumer_pom(version, staging_url, checked_module_sets()))
    return 0


DEP_LINE = re.compile(r"^\s*([\w.\-]+):([\w.\-]+):([\w.\-]+)(?::([\w.\-]+))?:([\w.\-]+):(\w+)")


def deps_problems(listing, version, expected):
    problems, seen = [], set()
    for line in listing.splitlines():
        m = DEP_LINE.match(line)
        if not m:
            continue
        g, a, _type, _cls, v, _scope = m.groups()
        if "SNAPSHOT" in v:
            problems.append(f"{g}:{a}:{v} is a SNAPSHOT")
        if g == GROUP:
            seen.add(a)
            if v != version:
                problems.append(f"{g}:{a} resolved at {v}, not {version}")
    for a in sorted(set(expected) - seen):
        problems.append(f"{GROUP}:{a} was not resolved at all")
    return problems


def cmd_check_deps(listing_path, version):
    sets = checked_module_sets()
    with open(listing_path, encoding="utf-8") as f:
        problems = deps_problems(f.read(), version, sets["managed"] + sets["unmanaged"] + sets["packs"])
    for p in problems:
        print(f"  - {p}")
    if problems:
        die(f"check-deps: {len(problems)} problem(s) in the resolved model of {version}")
    print(f"check-deps: all {len(sets['managed']) + len(sets['unmanaged'])} modules and {len(sets['packs'])} "
          f"pack(s) resolve at {version} ({len(sets['managed']) + len(sets['packs'])} through the BOM); "
          f"no SNAPSHOT anywhere in the graph")
    return 0


# ------------------------------------------------------------------------------------ packs (ADR-0046)
ZIP_EPOCH = (1980, 1, 1, 0, 0, 0)   # fixed entry times: the same dist zips to the same bytes


def pack_zip_entries(pack_dir):
    """(arcname, path) for a built pack: one folder named by its id holding dist/'s files, exactly the
    install directory the SDK preset writes. Refuses a dist/ that is not one (no pack-index.json, a bundle
    it names that is missing, a pack.json differing from the declaration the server validates against)."""
    dist = os.path.join(pack_dir, "dist")
    with open(os.path.join(pack_dir, "pack.json"), encoding="utf-8") as f:
        declaration = json.load(f)
    pid = declaration["id"]
    try:
        with open(os.path.join(dist, "pack-index.json"), encoding="utf-8") as f:
            index = json.load(f)
    except OSError:
        die(f"pack-zip: {dist} has no pack-index.json; build the pack with @soliscode/panel-sdk/vite")
    if not os.path.isfile(os.path.join(dist, index.get("bundle") or "")):
        die(f"pack-zip: {dist}/pack-index.json names {index.get('bundle')!r}, which is not in {dist}")
    with open(os.path.join(dist, "pack.json"), encoding="utf-8") as f:
        if json.load(f) != declaration:
            die(f"pack-zip: {dist}/pack.json differs from {pack_dir}/pack.json")
    return [(f"{pid}/{name}", os.path.join(dist, name)) for name in sorted(os.listdir(dist))
            if os.path.isfile(os.path.join(dist, name))]


def cmd_pack_zip(pack_dir, out):
    import zipfile
    entries = pack_zip_entries(pack_dir)
    os.makedirs(os.path.dirname(os.path.abspath(out)), exist_ok=True)
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        for arc, path in entries:
            info = zipfile.ZipInfo(arc, ZIP_EPOCH)
            info.external_attr = 0o644 << 16
            info.compress_type = zipfile.ZIP_DEFLATED
            with open(path, "rb") as f:
                z.writestr(info, f.read())
    print(f"pack-zip: {out} ({len(entries)} files under {entries[0][0].split('/')[0]}/)")
    return 0


def render_pack_pom(template, pack_id, version):
    """The template with its placeholders filled; refuses anything left that Maven would have to
    interpolate, because deploy:deploy-file publishes a pom as it is."""
    out = template.replace("@ID@", pack_id).replace("@VERSION@", version)
    left = sorted(set(re.findall(r"@[A-Z_]+@|\$\{[^}]*\}", out)))
    if left:
        die(f"pack-pom: the rendered pom still holds {left}")
    return out


def cmd_pack_pom(pack_id, version, out):
    with open(os.path.join(ROOT, "tools", "release", "pack-pom.xml"), encoding="utf-8") as f:
        rendered = render_pack_pom(f.read(), pack_id, version)
    with open(out, "w", encoding="utf-8") as f:
        f.write(rendered)
    return 0


# -------------------------------------------------------------------------------------------- D7.2
def cmd_check_files(directory, version):
    problems = []
    plugin = os.path.join(directory, f"webui-plugin-kafka-{version}-plugin.jar")
    fat = os.path.join(directory, f"webui-monolith-app-{version}.jar")
    for p in (plugin, fat):
        if not os.path.isfile(p):
            problems.append(f"missing {os.path.basename(p)}")
    if os.path.isfile(plugin):
        with zipfile.ZipFile(plugin) as z:
            manifest = z.read("META-INF/MANIFEST.MF").decode()
        if "SolisCode-SPI-Version:" not in manifest:
            problems.append("the -plugin jar's manifest declares no SolisCode-SPI-Version")
    if os.path.isfile(fat):
        with zipfile.ZipFile(fat) as z:
            libs = [n.split("/")[-1] for n in z.namelist() if re.match(r"BOOT-INF/lib/webui-.*\.jar$", n)]
        if not libs:
            problems.append("the fat jar bundles no webui-* jars")
        problems += [f"the fat jar bundles {n}" for n in libs if not n.endswith(f"-{version}.jar")]
    for p in problems:
        print(f"  - {p}")
    if problems:
        die(f"check-files: {len(problems)} problem(s)")
    print(f"check-files: plugin jar declares its SPI; fat jar bundles {len(libs)} webui-* jars, all {version}")
    return 0


# ---------------------------------------------------------------------------------------------- npm
def tarball_manifests(directory):
    out = {}
    for name in sorted(os.listdir(directory)):
        if name.endswith(".tgz"):
            with tarfile.open(os.path.join(directory, name)) as t:
                out[name] = json.load(t.extractfile("package/package.json"))
    return out


def tarball_dist_js(path):
    """Every JavaScript file under package/dist of one tarball, by member name (source maps excluded)."""
    with tarfile.open(path) as t:
        return {m.name: t.extractfile(m).read().decode("utf-8", "replace") for m in t.getmembers()
                if m.isfile() and m.name.startswith("package/dist/") and m.name.endswith(".js")}


def client_version_problems(js_files, version):
    """HELLO's `client.ver` (#251) as BUILT into @soliscode/connection: present, and fully substituted.

    Every file, not `worker-core.js`: the two lib entries share code, so that file is a one-line
    re-export and the literal lives in a content-hashed chunk. A define that was not applied leaves the
    identifier itself behind (its `typeof` guard), which does not depend on quoting or folding."""
    problems = []
    if not any(f'"{version}"' in src or f"'{version}'" in src for src in js_files.values()):
        problems.append(f"@soliscode/connection: no dist/*.js carries the client version {version}")
    problems += [f"@soliscode/connection: {name} still references __SC_CLIENT_VERSION__ (define not applied)"
                 for name, src in sorted(js_files.items()) if "__SC_CLIENT_VERSION__" in src]
    return problems


def npm_order(manifests):
    """Tarball names, every package after its @soliscode dependencies (leaves first)."""
    by_name = {m["name"]: tgz for tgz, m in manifests.items()}
    deps = {m["name"]: {d for d in m.get("dependencies", {}) if d in by_name} for m in manifests.values()}
    order, done = [], set()
    while len(order) < len(deps):
        ready = sorted(n for n in deps if n not in done and deps[n] <= done)
        if not ready:
            die(f"npm-order: dependency cycle among {sorted(set(deps) - done)}")
        for n in ready:
            order.append(by_name[n])
            done.add(n)
    return order


def npm_staging_problems(manifests, version):
    problems = []
    for tgz, m in manifests.items():
        if m.get("version") != version:
            problems.append(f"{tgz}: version {m.get('version')}, not {version}")
        for section in ("dependencies", "peerDependencies", "optionalDependencies"):
            for d, spec in m.get(section, {}).items():
                if d.startswith("@soliscode/") and spec != version:
                    problems.append(f"{tgz}: {section} {d}@{spec}, not exactly {version}")
                if str(spec).startswith("workspace:"):
                    problems.append(f"{tgz}: {section} {d}@{spec} was not rewritten")
    return problems


# The published npm packages: the libraries and the in-repo panel packs (ADR-0045 D9; a pack carries only its install directory, ADR-0046). release.sh
# stamps and packs the same two globs.
PACKAGE_DIRS = (("client", "packages"), ("client", "packs"))


def source_package_names(src):
    names = set()
    for parts in PACKAGE_DIRS:
        packages = os.path.join(src, *parts)
        if not os.path.isdir(packages):
            continue
        for d in sorted(os.listdir(packages)):
            pj = os.path.join(packages, d, "package.json")
            if os.path.isfile(pj):
                with open(pj, encoding="utf-8") as f:
                    names.add(json.load(f)["name"])
    return names


def cmd_npm_check_staging(directory, version, src):
    manifests = tarball_manifests(directory)
    if not manifests:
        die(f"npm-check-staging: no tarballs in {directory}")
    problems = npm_staging_problems(manifests, version)
    # Every source package must be staged: a pack that failed silently would otherwise publish all but one.
    staged = {m["name"] for m in manifests.values()}
    expected = source_package_names(src)
    problems += [f"{n}: in the source but not staged" for n in sorted(expected - staged)]
    problems += [f"{n}: staged but not in the source" for n in sorted(staged - expected)]
    for tgz, m in manifests.items():
        if m["name"] == "@soliscode/connection":
            problems += client_version_problems(tarball_dist_js(os.path.join(directory, tgz)), version)
    for p in problems:
        print(f"  - {p}")
    if problems:
        die(f"npm-check-staging: {len(problems)} problem(s)")
    print(f"npm-check-staging: {len(manifests)} packages, each {version} and pinning every sibling at {version}")
    return 0


def export_targets(exports):
    if isinstance(exports, str):
        return [exports]
    if isinstance(exports, dict):
        return [t for v in exports.values() for t in export_targets(v)]
    return []


def consumer_dev_dependencies(manifests):
    """What the scratch consumer installs beside the packages, each at the range a package names.

    A React consumer supplies @types/* itself (React 19 ships no types). Taken from the packages' own
    devDependencies, so the RANGES match what they were built with; the resolved versions are fresh,
    not the workspace lockfile's, which is what a new consumer gets too. And the TypeScript they were
    built with, which the typecheck runs. And every OPTIONAL peer: a consumer that imports the entry
    needing it has it (panel-sdk's `./vite` types import `vite`, #276), and importing every entry point
    is what this consumer does.
    """
    out = {}
    for m in manifests:
        for d, spec in (m.get("devDependencies") or {}).items():
            if (d.startswith("@types/") and d != "@types/node") or d == "typescript":
                out.setdefault(d, spec)
        meta = m.get("peerDependenciesMeta") or {}
        for d, spec in (m.get("peerDependencies") or {}).items():
            if (meta.get(d) or {}).get("optional") and not d.startswith("@soliscode/"):
                out.setdefault(d, spec)
    return dict(sorted(out.items()))


def cmd_npm_consumer(directory, version, out):
    manifests = tarball_manifests(directory)
    os.makedirs(out, exist_ok=True)
    names = sorted(m["name"] for m in manifests.values())
    pkg = {"name": "webui-release-npm-consumer", "private": True, "type": "module",
           "dependencies": {n: version for n in names},
           "devDependencies": consumer_dev_dependencies(manifests.values())}
    with open(os.path.join(out, "package.json"), "w", encoding="utf-8") as f:
        json.dump(pkg, f, indent=2)
    # pnpm 11 reads overrides from pnpm-workspace.yaml only (a "pnpm" field in package.json is ignored
    # with a warning). This makes the scratch project its own workspace root. JSON strings are YAML.
    with open(os.path.join(out, "pnpm-workspace.yaml"), "w", encoding="utf-8") as f:
        f.write("overrides:\n" + "".join(
            f"  {json.dumps(m['name'])}: {json.dumps('file:' + os.path.join(os.path.abspath(directory), tgz))}\n"
            for tgz, m in sorted(manifests.items())))
    # Every entry point of every package, so a missing runtime dependency or type fails tsc.
    lines = []
    for m in sorted(manifests.values(), key=lambda m: m["name"]):
        for i, sub in enumerate(sorted(k for k in (m.get("exports") or {".": None}) if k.startswith("."))):
            spec = m["name"] + ("" if sub == "." else sub[1:])
            lines.append(f"import * as m{len(lines)} from '{spec}';")
    lines.append("export const all = [" + ", ".join(f"m{i}" for i in range(len(lines))) + "];")
    with open(os.path.join(out, "entry.ts"), "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    with open(os.path.join(out, "tsconfig.json"), "w", encoding="utf-8") as f:
        json.dump({"compilerOptions": {"target": "ES2022", "module": "ESNext", "moduleResolution": "bundler",
                                       "jsx": "react-jsx", "strict": True, "noEmit": True, "skipLibCheck": False,
                                       # a panel pack exports its pack.json declaration (ADR-0045 D1)
                                       "resolveJsonModule": True,
                                       "types": []}, "files": ["entry.ts"]}, f, indent=2)
    return 0


def cmd_npm_check_installed(out, version):
    problems = []
    with open(os.path.join(out, "package.json"), encoding="utf-8") as f:
        names = sorted(json.load(f)["dependencies"])
    for n in names:
        base = os.path.join(out, "node_modules", *n.split("/"))
        try:
            with open(os.path.join(base, "package.json"), encoding="utf-8") as f:
                m = json.load(f)
        except OSError:
            problems.append(f"{n}: not installed")
            continue
        if m.get("version") != version:
            problems.append(f"{n}: installed {m.get('version')}, not {version}")
        for t in export_targets(m.get("exports")) + [m.get("main"), m.get("types")]:
            if t and not os.path.isfile(os.path.join(base, t)):
                problems.append(f"{n}: export target {t} is not in the package")
        if n in pack_package_names():
            problems.extend(f"{n}: {p}" for p in installed_pack_problems(base))
    for p in problems:
        print(f"  - {p}")
    if problems:
        die(f"npm-check-installed: {len(problems)} problem(s)")
    print(f"npm-check-installed: {len(names)} packages at {version}, every exports target present")
    return 0


def pack_package_names():
    """The npm names of the panel packs: the packages under client/packs (ADR-0046 D3), by source directory."""
    packs_dir = os.path.join(ROOT, "client", "packs")
    names = set()
    for d in os.listdir(packs_dir):
        pj = os.path.join(packs_dir, d, "package.json")
        if os.path.isfile(pj):
            with open(pj, encoding="utf-8") as f:
                names.add(json.load(f)["name"])
    return names


def installed_pack_problems(base):
    """A pack package carries no importable code: its dist/ is the install directory an operator copies."""
    problems = []
    try:
        with open(os.path.join(base, "dist", "pack-index.json"), encoding="utf-8") as f:
            bundle = json.load(f).get("bundle") or ""
    except OSError:
        return ["dist/pack-index.json is not in the package"]
    if not os.path.isfile(os.path.join(base, "dist", bundle)):
        problems.append(f"dist/pack-index.json names {bundle!r}, which is not in dist/")
    try:
        with open(os.path.join(base, "dist", "pack.json"), encoding="utf-8") as a, \
                open(os.path.join(base, "pack.json"), encoding="utf-8") as b:
            if json.load(a) != json.load(b):
                problems.append("dist/pack.json differs from pack.json")
    except OSError:
        problems.append("dist/pack.json or pack.json is not in the package")
    return problems


TSC_ERROR = re.compile(r"^(?P<path>[^\s(]+)\(\d+,\d+\): error (?P<code>TS\d+)")


def tsc_ours(output):
    """(ours, theirs): tsc errors located in @soliscode packages or the entry file, and the rest.

    The typecheck runs with skipLibCheck OFF so that our published .d.ts files are checked as a consumer
    compiles them; that also checks every third-party .d.ts, and antd's ecosystem does not pass (two
    errors in @rc-component when this was written). Those are not ours to fix and say nothing about
    this release, so they are reported and not counted.
    """
    ours, theirs = [], []
    for line in output.splitlines():
        line = line.strip()
        if "error TS" not in line:
            continue
        m = TSC_ERROR.match(line)
        # Only an error positively LOCATED in a third-party package is theirs. Anything else counts,
        # including an error with no location at all ("Cannot find type definition file ...").
        if m and "node_modules" in m.group("path") and "@soliscode" not in m.group("path"):
            theirs.append(line)
        else:
            ours.append(line)
    return ours, theirs


def cmd_tsc_check(output_path):
    with open(output_path, encoding="utf-8") as f:
        ours, theirs = tsc_ours(f.read())
    for t in theirs:
        print(f"  (third-party, not counted) {t[:160]}")
    for o in ours:
        print(f"  - {o}")
    if ours:
        die(f"tsc-check: {len(ours)} error(s) in the @soliscode packages as a consumer compiles them")
    print(f"tsc-check: every entry point typechecks; {len(theirs)} third-party .d.ts error(s) not counted")
    return 0


# ---------------------------------------------------------------------------- ADR-0051 D6: the parent
def parent_gav(root_pom):
    """(groupId, artifactId, version) of the root pom's <parent>: every released webui POM reaches it
    through webui-parent (flatten's resolveCiFriendliesOnly keeps it), so a release must carry its POM.
    Read from the POM, never hard-coded, so a parent bump needs no tooling change. Refuses a root with no
    parent, or one whose coordinates are incomplete, a SNAPSHOT or a property: the release could not
    carry a fixed file for it."""
    el = pom(root_pom).find("m:parent", NS)
    if el is None:
        die(f"parent-gav: {root_pom} names no <parent>; ADR-0051 D6 expects com.soliscode:soliscode-parent")
    gav = tuple(text(el, f"m:{t}") for t in ("groupId", "artifactId", "version"))
    if not all(gav) or any("$" in c or "SNAPSHOT" in c for c in gav):
        die(f"parent-gav: the <parent> of {root_pom} is {gav}: not a fixed release coordinate")
    return gav


def parent_dir(repo, gav):
    g, a, v = gav
    return os.path.join(repo, *g.split("."), a, v)


def parent_pom_in(repo, gav, what="parent-pom"):
    """The parent POM's path in the repository directory REPO (~/.m2, or staging); refuses if missing."""
    path = os.path.join(parent_dir(repo, gav), f"{gav[1]}-{gav[2]}.pom")
    if not os.path.isfile(path):
        die(f"{what}: {':'.join(gav)} is not in {repo} ({path} is missing); for ~/.m2, run a build "
            f"first, which downloads it from Maven Central")
    return path


def parent_repo_problems(repo, reference, gav):
    """What is wrong with the parent POM in the repository REPO (a directory): it must be there, and every
    *.pom in its version directory must be byte-identical to REFERENCE's (a repository directory: ~/.m2's
    installed file before publishing, staging's copy of it after)."""
    want = parent_pom_in(reference, gav, "check-parent")
    d = parent_dir(repo, gav)
    name = f"{gav[1]}-{gav[2]}.pom"
    poms = sorted(f for f in os.listdir(d) if f.endswith(".pom")) if os.path.isdir(d) else []
    if name not in poms:
        return [f"{':'.join(gav)}: {os.path.join(d, name)} is not in the repository"]
    return [f"{':'.join(gav)}: {os.path.join(d, f)} differs from {want}"
            for f in poms if not filecmp.cmp(want, os.path.join(d, f), shallow=False)]


def file_repo(url):
    if not url.startswith("file://"):
        die(f"{url} is not a file:// repository; publishing to a public registry (ADR-0056 D8) is not built")
    return url[len("file://"):]


def cmd_parent_gav():
    print(":".join(parent_gav(os.path.join(ROOT, "pom.xml"))))
    return 0


def cmd_parent_pom(m2):
    print(parent_pom_in(m2, parent_gav(os.path.join(ROOT, "pom.xml"))))
    return 0


def cmd_check_parent(repo_url, reference):
    gav = parent_gav(os.path.join(ROOT, "pom.xml"))
    problems = parent_repo_problems(file_repo(repo_url), reference, gav)
    for p in problems:
        print(f"  - {p}")
    if problems:
        die(f"check-parent: {repo_url} does not carry the parent POM the build used (ADR-0051 D6)")
    print(f"check-parent: {repo_url} holds {':'.join(gav)}, byte-identical to {reference}'s")
    return 0


def parent_publish_problems(staging, repo, gav):
    """Why publishing STAGING's parent into REPO (directories) would be refused: its version directory
    exists in REPO and is not exactly staging's (version_dir_conflicts, strict). Run BEFORE `publishing`
    is recorded, so a conflicting parent abandons the release instead of stranding it part-way."""
    src, dst = parent_dir(staging, gav), parent_dir(repo, gav)
    if not os.path.isdir(src):
        return [f"staging holds no {':'.join(gav)}"]
    if not os.path.isdir(dst):
        return []
    extra, differ, missing = version_dir_conflicts(src, dst)
    if extra or differ or missing:
        return [f"{':'.join(gav)} already exists in {repo} and differs from staging "
                f"(extra {extra}, different {differ}, missing {missing}); a release is immutable"]
    return []


def cmd_parent_publishable(staging, repo_url):
    gav = parent_gav(os.path.join(ROOT, "pom.xml"))
    problems = parent_publish_problems(staging, file_repo(repo_url), gav)
    for p in problems:
        print(f"  - {p}")
    if problems:
        die(f"parent-publishable: publishing would be refused (ADR-0051 D6); nothing was published")
    print(f"parent-publishable: {':'.join(gav)} is absent from {repo_url}, or identical to staging")
    return 0


# ---------------------------------------------------------------------------------------------- D6
def write_atomic(path, data):
    """Write via a temp file and rename, so an interrupt leaves the old file or the new one, never half."""
    tmp = os.path.join(os.path.dirname(path), f".{os.path.basename(path)}.part")
    with open(tmp, "wb") as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


def checksums(path):
    data = open(path, "rb").read()
    for algo in ("md5", "sha1"):
        write_atomic(f"{path}.{algo}", hashlib.new(algo, data).hexdigest().encode("ascii"))


def older(a, b):
    """True if version A is numerically older than B; False when either is absent or not all digits."""
    if not a or not b or not re.fullmatch(r"\d+(\.\d+)*", a) or not re.fullmatch(r"\d+(\.\d+)*", b):
        return False
    return tuple(map(int, a.split("."))) < tuple(map(int, b.split(".")))


def merge_metadata(existing_xml, staged_xml, version):
    """The repository's artifact metadata with `version` added; staged gives groupId/artifactId."""
    staged = ET.fromstring(staged_xml)
    base = ET.fromstring(existing_xml) if existing_xml else staged
    versioning = base.find("versioning")
    if versioning is None:
        versioning = ET.SubElement(base, "versioning")
    versions_el = versioning.find("versions")
    if versions_el is None:
        versions_el = ET.SubElement(versioning, "versions")
    have = [v.text for v in versions_el.findall("version")]
    if version not in have:
        ET.SubElement(versions_el, "version").text = version
    for tag in ("latest", "release"):
        el = versioning.find(tag)
        if el is None:
            el = ET.SubElement(versioning, tag)
        if not older(version, el.text):     # an older parent version published later moves nothing back
            el.text = version
    stamp = staged.find("versioning/lastUpdated")
    last = versioning.find("lastUpdated")
    if last is None:
        last = ET.SubElement(versioning, "lastUpdated")
    last.text = stamp.text if stamp is not None else last.text
    ET.indent(base)
    return ET.tostring(base, encoding="unicode", xml_declaration=True) + "\n"


def version_dir_conflicts(src, dst):
    """(extra, differ, missing): files in the existing version directory DST that staging's SRC lacks, files
    in both whose bytes differ, and files SRC brings that DST lacks. Our own `.part` leftovers (a copy
    interrupted mid-file) are ignored. Pure: it reads, never writes."""
    ours = lambda f: f.startswith(".") and f.endswith(".part")
    have = {f for f in os.listdir(dst) if not ours(f)}
    want = set(os.listdir(src))
    differ = sorted(f for f in have & want
                    if not filecmp.cmp(os.path.join(src, f), os.path.join(dst, f), shallow=False))
    return sorted(have - want), differ, sorted(want - have)


def copy_durable(src, dst):
    tmp = os.path.join(os.path.dirname(dst), f".{os.path.basename(dst)}.part")
    shutil.copyfile(src, tmp)
    with open(tmp, "rb") as fh:
        os.fsync(fh.fileno())   # durable BEFORE the rename, so a renamed file is never short
    os.replace(tmp, dst)


def publish_artifact(src_art, dst_art, version, label, repo, strict=False):
    """Copy SRC_ART/VERSION into DST_ART/VERSION and merge DST_ART's maven-metadata.xml.

    Idempotent, so a publish interrupted part-way can be RESUMED: a version already present is accepted
    only if every file is byte-identical to staging (this release, copied before the interrupt). Anything
    else already there is a different artifact, and immutability refuses it. A partial copy is completed
    file by file under the same rule.

    STRICT (the parent, shared by every release on its version): the version directory appears only
    whole, built beside it and renamed in, so one that exists must hold EXACTLY staging's files. A
    staging bringing a file it lacks (a new checksum kind) is refused too, never added to a published
    version."""
    src, dst = os.path.join(src_art, version), os.path.join(dst_art, version)
    if os.path.exists(dst):
        # A `.part` file is only ever ours: a copy interrupted mid-file. Drop it and copy again.
        for f in os.listdir(dst):
            if f.startswith(".") and f.endswith(".part"):
                os.remove(os.path.join(dst, f))
        extra, differ, missing = version_dir_conflicts(src, dst)
        if extra or differ or (strict and missing):
            die(f"maven-publish: {label}:{version} already exists in {repo} and is NOT this release "
                f"(extra {extra}, different {differ}{f', missing {missing}' if strict else ''}); "
                f"a release is immutable")
    elif strict:
        tmp_dir = os.path.join(dst_art, f".{version}.part")
        if os.path.exists(tmp_dir):
            shutil.rmtree(tmp_dir)       # only ever ours: an interrupted whole-directory copy
        os.makedirs(tmp_dir)
        for f in sorted(os.listdir(src)):
            copy_durable(os.path.join(src, f), os.path.join(tmp_dir, f))
        os.replace(tmp_dir, dst)
    os.makedirs(dst, exist_ok=True)
    for f in sorted(os.listdir(src)):
        if not os.path.exists(os.path.join(dst, f)):
            copy_durable(os.path.join(src, f), os.path.join(dst, f))
    meta_dst = os.path.join(dst_art, "maven-metadata.xml")
    existing = open(meta_dst, encoding="utf-8").read() if os.path.exists(meta_dst) else None
    staged = open(os.path.join(src_art, "maven-metadata.xml"), encoding="utf-8").read()
    write_atomic(meta_dst, merge_metadata(existing, staged, version).encode("utf-8"))
    checksums(meta_dst)


def maven_publish(staging, repo, version, parent):
    """Publish every com.soliscode.webui:*:VERSION in STAGING, and the parent POM PARENT (G, A, V) that
    every released webui POM names (ADR-0051 D6): without it no consumer resolves any module."""
    src_group = os.path.join(staging, *GROUP.split("."))
    dst_group = os.path.join(repo, *GROUP.split("."))
    artifacts = sorted(a for a in os.listdir(src_group) if os.path.isdir(os.path.join(src_group, a, version)))
    if not artifacts:
        die(f"maven-publish: staging holds no {version}")
    pg, pa, pv = parent
    if not os.path.isdir(parent_dir(staging, parent)):
        die(f"maven-publish: staging holds no {pg}:{pa}:{pv}, the parent every webui POM names (ADR-0051 D6)")
    # The parent FIRST: same copy, same immutability rule, so a later release on the same parent version
    # accepts the byte-identical files and refuses different ones, and a refusal comes before any module
    # is copied (no module is ever published without the parent it names).
    publish_artifact(os.path.dirname(parent_dir(staging, parent)), os.path.dirname(parent_dir(repo, parent)),
                     pv, f"{pg}:{pa}", repo, strict=True)
    for a in artifacts:
        publish_artifact(os.path.join(src_group, a), os.path.join(dst_group, a), version, a, repo)
    return artifacts


def cmd_maven_publish(staging, repo_url, version):
    parent = parent_gav(os.path.join(ROOT, "pom.xml"))
    artifacts = maven_publish(staging, file_repo(repo_url), version, parent)
    print(f"maven-publish: {len(artifacts)} artifacts at {version}, and the parent {':'.join(parent)}, "
          f"into {repo_url}; metadata merged")
    return 0


# ---------------------------------------------------------------------------------------------- D8
MERGE_SUBJECT = re.compile(r"^Merge branch 'feat/m(\d+)\.(\d+)-([^']*)'")
# soliscode:commit-and-merge's squash commit (T-0395): "T-0395: <summary> (squash of T-0395-<slug>)".
SQUASH_SUBJECT = re.compile(r"^T-(\d+): .*\(squash of T-\d+-([^)]*)\)$")


def issues(log):
    out, seen = [], set()
    for subject in log.splitlines():
        m = MERGE_SUBJECT.match(subject)
        number, slug = (m.group(2), m.group(3)) if m else (None, None)
        s = SQUASH_SUBJECT.match(subject)
        if s:
            number, slug = str(int(s.group(1))), s.group(2)
        if number and number not in seen:
            seen.add(number)
            out.append(f"- #{number} ({slug})")
    return out


def recorded_repo_ids(repo_id, repo_url):
    """The ids `_remote.repositories` records for the repository REPO_ID at REPO_URL (#347): the bare id
    (Maven 3.9 and earlier), or `<id>-<sha1(url)>` (Maven 3.10, for every repository), whose hash is of
    the effective URL, after interpolation and exactly as written, so a trailing slash changes it. The
    3.10 form binds the URL too: a settings repository reusing the id at another URL records another
    hash (#293's gap, closed on 3.10 only)."""
    return {repo_id, f"{repo_id}-{hashlib.sha1(repo_url.encode('utf-8')).hexdigest()}"}


def resolved_from_problems(m2, version, repo_id, repo_url, extra=()):
    """(count, problems): the com.soliscode.webui:*:V directories in the local repository M2, plus each
    (G, A, V) in EXTRA, and every file in them that Maven's `_remote.repositories` records as fetched from
    a repository other than REPO_ID at REPO_URL (`recorded_repo_ids`).

    A check that resolves from a repository it was GIVEN must prove that repository was asked. A
    ~/.m2/settings.xml repository with the same id REPLACES a POM's (#292), and a settings repository or
    mirror is asked first, so "it built" proves nothing about where the artifacts came from. Nothing
    resolved is a problem too: a check that resolved nothing proved nothing, and an EXTRA coordinate
    (the parent POM, ADR-0051 D6) that is absent was not resolved at all. A locally INSTALLED file (a
    record with an empty id, as `install` writes) is served for any repository id, so it fails too.
    """
    base = os.path.join(m2, *GROUP.split("."))
    artifacts = os.listdir(base) if os.path.isdir(base) else []
    dirs = sorted(d for d in (os.path.join(base, a, version) for a in artifacts) if os.path.isdir(d))
    if not dirs:
        return 0, [f"no {GROUP}:*:{version} in {m2}: nothing was resolved"]
    problems = []
    accepted = recorded_repo_ids(repo_id, repo_url)
    for g, a, v in extra:
        d = os.path.join(m2, *g.split("."), a, v)
        if os.path.isdir(d):
            dirs.append(d)
        else:
            problems.append(f"no {g}:{a}:{v} in {m2}: it was not resolved")
    for d in dirs:
        artifact = os.path.basename(os.path.dirname(d))
        try:
            with open(os.path.join(d, "_remote.repositories"), encoding="utf-8") as f:
                records = [line.strip() for line in f if ">" in line and not line.startswith("#")]
        except FileNotFoundError:
            records = []
        if not records:
            problems.append(f"{artifact}: no _remote.repositories record (installed locally, not resolved)")
        for record in records:
            if record.split(">", 1)[1].rstrip("=") not in accepted:
                problems.append(record)
    return len(dirs), problems


def cmd_resolved_from(m2, version, repo_id, repo_url, gav=None):
    # A caller of the old `M2 V REPO_ID [G:A:V]` form would pass the G:A:V here, and drop the parent check.
    if not re.match(r"[a-z][a-z0-9+.-]*://", repo_url):
        die(f"resolved-from: REPO_URL {repo_url!r} is not a URL")
    extra = [tuple(gav.split(":"))] if gav else []
    if any(len(c) != 3 or not all(c) for c in extra):
        die(f"resolved-from: {gav!r} is not G:A:V")
    count, problems = resolved_from_problems(m2, version, repo_id, repo_url, extra)
    for p in problems:
        print(f"    {p}")
    print(f"    {count} artifact(s) checked; each must record the repository {repo_id} at {repo_url}")
    return 1 if problems else 0


def issue_subjects(frm, to, cwd=ROOT):
    """The first-parent subjects in FROM..TO. No --merges: a squash commit is not a merge (T-0395)."""
    rng = f"{frm}..{to}" if frm else to
    return subprocess.run(["git", "log", "--first-parent", "--format=%s", rng],
                          cwd=cwd, capture_output=True, text=True, check=True).stdout


def cmd_issues(frm, to):
    print("\n".join(reversed(issues(issue_subjects(frm, to)))) or "- (none)")
    return 0


# ------------------------------------------------------------------------------------------ selftest
def selftest():
    cases = []

    def check(name, got, want):
        cases.append((name, got == want, got, want))

    # D4
    check("build output under a module is allowed", clean_offenders("!! server/webui-common/target/\n"), [])
    check("IDE metadata is allowed", clean_offenders("!! server/webui-common/.classpath\n!! webui.iml\n"), [])
    check("generated sources are allowed", clean_offenders("!! client/packages/protocol/src/gen/\n"), [])
    check("settings.local.json is allowed", clean_offenders("!! .claude/settings.local.json\n"), [])
    check("python bytecode is allowed", clean_offenders("!! tools/release/__pycache__/\n"), [])
    check("an ignored .env is refused", len(clean_offenders("!! client/apps/demo/.env.local\n")), 1)
    check("an untracked source is refused", len(clean_offenders("?? server/x/src/main/java/A.java\n")), 1)
    check("a modified file is refused", len(clean_offenders(" M pom.xml\n")), 1)
    # D7.1
    listing = ("   com.soliscode.webui:webui-common:jar:0.1.5:compile -- module x\n"
               "   com.soliscode.webui:webui-plugin-kafka:jar:plugin:0.1.5:compile\n"
               "   org.example:lib:jar:2.0:compile\n")
    check("a clean graph passes", deps_problems(listing, "0.1.5", ["webui-common", "webui-plugin-kafka"]), [])
    check("a sibling at another version fails",
          len(deps_problems(listing.replace("webui-common:jar:0.1.5", "webui-common:jar:0.1.4"), "0.1.5",
                            ["webui-common"])), 1)
    check("a third-party SNAPSHOT fails", len(deps_problems(listing.replace("2.0", "2.1-SNAPSHOT"), "0.1.5", [])), 1)
    check("a module missing from the graph fails", len(deps_problems(listing, "0.1.5", ["webui-common", "webui-x"])), 1)
    check("a pack zip in the graph counts as resolved",
          deps_problems(listing + "   com.soliscode.webui:webui-pack-finance:zip:0.1.5:compile\n", "0.1.5",
                        ["webui-common", "webui-pack-finance"]), [])
    # ADR-0046 D3: the BOM may manage a pack, must manage every pack, and nothing else that is not a module
    check("a managed pack is accepted",
          classify(["webui-common"], ["webui-common", "webui-pack-finance"], ["webui-pack-finance"])["problems"], [])
    check("a non-module, non-pack BOM entry is refused",
          len(classify(["webui-common"], ["webui-common", "webui-ghost"], [])["problems"]), 1)
    check("an unmanaged pack is refused",
          len(classify(["webui-common"], ["webui-common"], ["webui-pack-finance"])["problems"]), 1)
    check("a rendered pack pom carries the id and version",
          render_pack_pom("<a>webui-pack-@ID@</a><v>@VERSION@</v>", "finance", "0.1.5"),
          "<a>webui-pack-finance</a><v>0.1.5</v>")
    for left in ("<v>${project.version}</v>", "<v>@OTHER@</v>"):
        try:
            render_pack_pom(left, "finance", "0.1.5")
            check(f"an uninterpolated {left} is refused", "rendered", "refused")
        except SystemExit:
            check(f"an uninterpolated {left} is refused", "refused", "refused")
    with tempfile.TemporaryDirectory() as tmp:
        os.makedirs(os.path.join(tmp, "dist"))
        decl = {"id": "finance", "version": "1.0.0"}
        for path, body in (("pack.json", decl), ("dist/pack.json", decl),
                           ("dist/pack-index.json", {"bundle": "finance-x.js", "version": "1.0.0"})):
            with open(os.path.join(tmp, path), "w", encoding="utf-8") as f:
                json.dump(body, f)
        with open(os.path.join(tmp, "dist", "finance-x.js"), "w", encoding="utf-8") as f:
            f.write("export default {};")
        check("a pack zips as one folder named by its id",
              [a for a, _ in pack_zip_entries(tmp)],
              ["finance/finance-x.js", "finance/pack-index.json", "finance/pack.json"])
        check("its installed package passes", installed_pack_problems(tmp), [])
        os.remove(os.path.join(tmp, "dist", "finance-x.js"))
        check("a missing bundle fails the installed package", len(installed_pack_problems(tmp)), 1)
        try:
            pack_zip_entries(tmp)
            check("a missing bundle is refused by pack-zip", "zipped", "refused")
        except SystemExit:
            check("a missing bundle is refused by pack-zip", "refused", "refused")
    # npm
    sdk = {"name": "@soliscode/panel-sdk", "devDependencies": {"@types/react": "^19", "@types/node": "^25", "vitest": "^4"},
           "peerDependencies": {"react": "^19", "vite": "^8"}, "peerDependenciesMeta": {"vite": {"optional": True}}}
    check("the consumer installs @types (not node) and every OPTIONAL peer, nothing else",
          consumer_dev_dependencies([sdk]), {"@types/react": "^19", "vite": "^8"})
    good = {"a.tgz": {"name": "@soliscode/a", "version": "0.1.5"},
            "b.tgz": {"name": "@soliscode/b", "version": "0.1.5", "dependencies": {"@soliscode/a": "0.1.5"}}}
    check("a staged set pinning every sibling passes", npm_staging_problems(good, "0.1.5"), [])
    bad = json.loads(json.dumps(good))
    bad["b.tgz"]["dependencies"]["@soliscode/a"] = "^0.1.5"
    check("a ranged sibling fails", len(npm_staging_problems(bad, "0.1.5")), 1)
    bad["b.tgz"]["dependencies"]["@soliscode/a"] = "workspace:*"
    check("an unrewritten workspace: fails", len(npm_staging_problems(bad, "0.1.5")), 2)
    # #251: the stub-plus-chunk layout the lib build really produces
    chunks = {"package/dist/worker-core.js": 'export { t as runConnectionWorker } from "./worker-core-Ab1.js";',
              "package/dist/worker-core-Ab1.js": 'const v = "0.1.5"; send({ ver: v });'}
    check("the version in a shared chunk passes", client_version_problems(chunks, "0.1.5"), [])
    check("a missing version fails", len(client_version_problems(chunks, "0.1.6")), 1)
    left = dict(chunks, **{"package/dist/worker-core-Ab1.js":
                           'const v = typeof __SC_CLIENT_VERSION__ === "string" ? __SC_CLIENT_VERSION__ : "0.1.5";'})
    check("an unapplied define fails even when the fallback matches", len(client_version_problems(left, "0.1.5")), 1)
    check("client packages at the placeholder pass", npm_placeholder_problems({"@soliscode/a": "0.1.0"}), [])
    check("a bumped client package fails", len(npm_placeholder_problems({"@soliscode/a": "0.1.0", "@soliscode/b": "0.1.2"})), 1)
    # Both package directories are read (#274): a bumped PACK fails the same rule as a bumped library.
    with tempfile.TemporaryDirectory() as tree:
        for parts, name, version in ((("client", "packages", "a"), "@soliscode/a", "0.1.0"),
                                     (("client", "packs", "b"), "@soliscode/pack-b", "0.1.2")):
            os.makedirs(os.path.join(tree, *parts))
            with open(os.path.join(tree, *parts, "package.json"), "w", encoding="utf-8") as f:
                json.dump({"name": name, "version": version}, f)
        check("a bumped pack fails the placeholder rule",
              npm_placeholder_problems(source_package_versions(tree)),
              ["@soliscode/pack-b: version 0.1.2, not the placeholder 0.1.0"])
        check("packs are release packages", sorted(source_package_names(tree)), ["@soliscode/a", "@soliscode/pack-b"])
    check("leaves come first", npm_order({"b.tgz": good["b.tgz"], "a.tgz": good["a.tgz"]}), ["a.tgz", "b.tgz"])
    check("every exports target is listed",
          sorted(export_targets({".": {"types": "./d.ts", "import": "./i.js"}, "./worker": "./w.js"})),
          ["./d.ts", "./i.js", "./w.js"])
    tsc = ("node_modules/.pnpm/@rc-component+picker@1/node_modules/@rc-component/picker/es/x.d.ts(40,3): error TS2344: a\n"
           "node_modules/.pnpm/@soliscode+app-shell@file+x/node_modules/@soliscode/app-shell/dist/index.d.ts(1,20): error TS7016: b\n"
           "entry.ts(3,1): error TS2307: c\n")
    ours, theirs = tsc_ours(tsc)
    check("an error in our .d.ts counts", any("@soliscode/app-shell" in o for o in ours), True)
    check("an error in the entry file counts", any(o.startswith("entry.ts") for o in ours), True)
    check("a third-party .d.ts error does not count", len(theirs), 1)
    check("an error with no location counts", tsc_ours("error TS2688: Cannot find type definition file for 'react'.\n")[0] != [], True)
    check("src/gen is matched as a segment", ignored_offender("client/packages/x/src/genre/a.ts") is not None, True)
    def refuses(fn, *args):
        try:
            fn(*args)
            return False
        except SystemExit:
            return True

    # ADR-0051 D6: the parent's coordinates come from the root pom's <parent>.
    parent = ("com.soliscode", "soliscode-parent", "0.1.7")
    with tempfile.TemporaryDirectory() as tmp:
        def root_pom(body):
            path = os.path.join(tmp, "pom.xml")
            with open(path, "w", encoding="utf-8") as f:
                f.write(f'<project xmlns="{NS["m"]}"><modelVersion>4.0.0</modelVersion>{body}'
                        f'<artifactId>webui-parent</artifactId></project>')
            return path
        check("the parent is read from the root pom's <parent>",
              parent_gav(root_pom("<parent><groupId>com.soliscode</groupId><artifactId>soliscode-parent"
                                  "</artifactId><version>0.1.7</version><relativePath/></parent>")), parent)
        check("a root with no <parent> is refused", refuses(parent_gav, root_pom("")), True)
        check("a parent version that is a property is refused",
              refuses(parent_gav, root_pom("<parent><groupId>g</groupId><artifactId>p</artifactId>"
                                           "<version>${x}</version></parent>")), True)
        check("a SNAPSHOT parent is refused",
              refuses(parent_gav, root_pom("<parent><groupId>g</groupId><artifactId>p</artifactId>"
                                           "<version>0.1.8-SNAPSHOT</version></parent>")), True)
        check("a parent with no artifactId is refused",
              refuses(parent_gav, root_pom("<parent><groupId>g</groupId><version>0.1.7</version></parent>")), True)

    def ls(d):
        return sorted(os.listdir(d)) if os.path.isdir(d) else []

    def stage_parent(staging, body, stamp="2"):
        d = os.path.join(staging, "com", "soliscode", "soliscode-parent")
        os.makedirs(os.path.join(d, "0.1.7"), exist_ok=True)
        for name, data in (("soliscode-parent-0.1.7.pom", body),
                           ("soliscode-parent-0.1.7.pom.sha1", hashlib.sha1(body.encode()).hexdigest())):
            with open(os.path.join(d, "0.1.7", name), "w") as f:
                f.write(data)
        with open(os.path.join(d, "maven-metadata.xml"), "w") as f:
            f.write("<metadata><groupId>com.soliscode</groupId><artifactId>soliscode-parent</artifactId>"
                    f"<versioning><release>0.1.7</release><versions><version>0.1.7</version></versions>"
                    f"<lastUpdated>{stamp}</lastUpdated></versioning></metadata>")

    # D6: two prior versions survive a publish, and an existing version is refused.
    with tempfile.TemporaryDirectory() as tmp:
        staging, repo = os.path.join(tmp, "s"), os.path.join(tmp, "r")
        stage_parent(staging, "<project>parent</project>")
        art = os.path.join(*GROUP.split("."), "webui-x")
        for v in ("0.1.1", "0.1.2"):
            os.makedirs(os.path.join(repo, art, v))
        with open(os.path.join(repo, art, "maven-metadata.xml"), "w") as f:
            f.write("<metadata><groupId>g</groupId><artifactId>webui-x</artifactId><versioning><release>0.1.2"
                    "</release><versions><version>0.1.1</version><version>0.1.2</version></versions>"
                    "<lastUpdated>1</lastUpdated></versioning></metadata>")
        os.makedirs(os.path.join(staging, art, "0.1.3"))
        open(os.path.join(staging, art, "0.1.3", "webui-x-0.1.3.jar"), "w").close()
        with open(os.path.join(staging, art, "maven-metadata.xml"), "w") as f:
            f.write("<metadata><groupId>g</groupId><artifactId>webui-x</artifactId><versioning><release>0.1.3"
                    "</release><versions><version>0.1.3</version></versions><lastUpdated>2</lastUpdated>"
                    "</versioning></metadata>")
        maven_publish(staging, repo, "0.1.3", parent)
        merged = ET.parse(os.path.join(repo, art, "maven-metadata.xml")).getroot()
        check("metadata keeps prior versions", [v.text for v in merged.iter("version")], ["0.1.1", "0.1.2", "0.1.3"])
        check("metadata release is the new version", merged.findtext("versioning/release"), "0.1.3")
        sha1 = open(os.path.join(repo, art, "maven-metadata.xml.sha1")).read()
        check("metadata checksum is regenerated",
              sha1, hashlib.sha1(open(os.path.join(repo, art, "maven-metadata.xml"), "rb").read()).hexdigest())
        check("re-publishing the SAME release is accepted (resume)", maven_publish(staging, repo, "0.1.3", parent), ["webui-x"])
        # an interrupt part-way: the version dir exists with only some files
        os.remove(os.path.join(repo, art, "0.1.3", "webui-x-0.1.3.jar"))
        open(os.path.join(staging, art, "0.1.3", "webui-x-0.1.3.pom"), "w").write("<project/>")
        maven_publish(staging, repo, "0.1.3", parent)
        check("a partial copy is completed on resume", sorted(os.listdir(os.path.join(repo, art, "0.1.3"))),
              ["webui-x-0.1.3.jar", "webui-x-0.1.3.pom"])
        # an interrupt MID-FILE: a leftover .part and no final file
        os.remove(os.path.join(repo, art, "0.1.3", "webui-x-0.1.3.pom"))
        open(os.path.join(repo, art, "0.1.3", ".webui-x-0.1.3.pom.part"), "w").write("<proj")
        maven_publish(staging, repo, "0.1.3", parent)
        check("an interrupted copy (.part left behind) is resumed", sorted(os.listdir(os.path.join(repo, art, "0.1.3"))),
              ["webui-x-0.1.3.jar", "webui-x-0.1.3.pom"])
        check("a publish leaves no temp file behind in the artifact dir",
              [f for f in os.listdir(os.path.join(repo, art)) if f.endswith(".part")], [])
        open(os.path.join(repo, art, "0.1.3", "webui-x-0.1.3.jar"), "w").write("different bytes")
        check("a DIFFERENT artifact at the same version is refused",
              refuses(maven_publish, staging, repo, "0.1.3", parent), True)

    # ADR-0051 D6: the parent POM is published beside the modules, under the same immutability rule, and
    # the consumer check's helper (check-parent) proves the repository holds the bytes the build used.
    with tempfile.TemporaryDirectory() as tmp:
        m2, repo = os.path.join(tmp, "m2"), os.path.join(tmp, "r")
        stage_parent(m2, "<project>parent</project>")          # the installed parent, in ~/.m2's layout
        pdir = os.path.join(repo, "com", "soliscode", "soliscode-parent")

        def release(v, parent_body, stamp):
            staging = os.path.join(tmp, f"s-{v}")
            os.makedirs(os.path.join(staging, art, v))
            open(os.path.join(staging, art, v, f"webui-x-{v}.pom"), "w").write("<project/>")
            with open(os.path.join(staging, art, "maven-metadata.xml"), "w") as f:
                f.write(f"<metadata><groupId>g</groupId><artifactId>webui-x</artifactId><versioning>"
                        f"<versions><version>{v}</version></versions><lastUpdated>{stamp}</lastUpdated>"
                        f"</versioning></metadata>")
            if parent_body is not None:
                stage_parent(staging, parent_body, stamp)
            return staging

        check("check-parent fails on a repository without the parent (D6's mutation: parent left out)",
              len(parent_repo_problems(repo, m2, parent)), 1)
        s3 = release("0.1.3", "<project>parent</project>", "3")
        check("pre-publish: a repository without the parent version is publishable",
              parent_publish_problems(s3, repo, parent), [])
        maven_publish(s3, repo, "0.1.3", parent)
        check("the parent's version directory is published",
              ls(os.path.join(pdir, "0.1.7")),
              ["soliscode-parent-0.1.7.pom", "soliscode-parent-0.1.7.pom.sha1"])
        meta = os.path.join(pdir, "maven-metadata.xml")
        check("the parent's metadata is published",
              ET.parse(meta).getroot().findtext("versioning/release") if os.path.isfile(meta) else None, "0.1.7")
        check("check-parent passes on the published repository, against ~/.m2", parent_repo_problems(repo, m2, parent), [])
        check("check-parent passes on the published repository, against staging", parent_repo_problems(repo, s3, parent), [])
        s4 = release("0.1.4", "<project>parent</project>", "4")
        check("pre-publish: an identical parent version already in the repository is publishable",
              parent_publish_problems(s4, repo, parent), [])
        maven_publish(s4, repo, "0.1.4", parent)
        check("a later release on the same parent version, byte-identical, is accepted",
              [v.text for v in ET.parse(meta).getroot().iter("version")] if os.path.isfile(meta) else None,
              ["0.1.7"])
        s5 = release("0.1.5", "<project>other</project>", "5")
        check("pre-publish: a DIFFERENT parent already in the repository is refused before publishing",
              len(parent_publish_problems(s5, repo, parent)), 1)
        check("a later release on the same parent version with DIFFERENT bytes is refused",
              refuses(maven_publish, s5, repo, "0.1.5", parent), True)
        check("the 0.1.5 refused for its parent published no module", os.path.exists(os.path.join(repo, art, "0.1.5")),
              False)
        check("a staging without the parent is refused",
              refuses(maven_publish, release("0.1.6", None, "6"), repo, "0.1.6", parent), True)
        check("the 0.1.6 refused for its parent published nothing", os.path.exists(os.path.join(repo, art, "0.1.6")),
              False)
        s7 = release("0.1.7", "<project>parent</project>", "7")
        open(os.path.join(s7, "com", "soliscode", "soliscode-parent", "0.1.7", "soliscode-parent-0.1.7.pom.sha256"),
             "w").write("x")
        check("pre-publish: a staging bringing a file the published parent version lacks is refused",
              len(parent_publish_problems(s7, repo, parent)), 1)
        check("... and publish refuses to add it to the published version",
              refuses(maven_publish, s7, repo, "0.1.7", parent), True)
        check("the published parent version is unchanged", ls(os.path.join(pdir, "0.1.7")),
              ["soliscode-parent-0.1.7.pom", "soliscode-parent-0.1.7.pom.sha1"])
        # an interrupted whole-directory parent copy is redone on resume
        repo2 = os.path.join(tmp, "r2")
        os.makedirs(os.path.join(repo2, "com", "soliscode", "soliscode-parent", ".0.1.7.part"))
        open(os.path.join(repo2, "com", "soliscode", "soliscode-parent", ".0.1.7.part", "half"), "w").write("x")
        maven_publish(s3, repo2, "0.1.3", parent)
        check("an interrupted parent copy (.part dir left behind) is redone whole",
              ls(os.path.join(repo2, "com", "soliscode", "soliscode-parent")),
              ["0.1.7", "maven-metadata.xml", "maven-metadata.xml.md5", "maven-metadata.xml.sha1"])
        os.makedirs(os.path.join(pdir, "0.1.7"), exist_ok=True)
        with open(os.path.join(pdir, "0.1.7", "soliscode-parent-0.1.7.pom"), "w") as f:
            f.write("<project>tampered</project>")
        check("check-parent fails on a parent that differs from the installed one",
              len(parent_repo_problems(repo, m2, parent)), 1)
        check("check-parent fails on a parent that differs from staging's", len(parent_repo_problems(repo, s3, parent)), 1)
        check("check-parent refuses when the parent is not installed",
              refuses(parent_repo_problems, repo, os.path.join(tmp, "empty"), parent), True)
    # #292
    url = "file:///release/maven"
    with tempfile.TemporaryDirectory() as m2:
        check("nothing resolved is a problem", len(resolved_from_problems(m2, "0.1.3", "r", url)[1]), 1)
        def resolved(art, *records):
            d = os.path.join(m2, "com", "soliscode", "webui", art, "0.1.3")
            os.makedirs(d)
            if records:
                with open(os.path.join(d, "_remote.repositories"), "w") as f:
                    f.write("#NOTE: internal\n#Sat Oct 24 2026\n" + "".join(f"{r}\n" for r in records))
        resolved("webui-a", "webui-a-0.1.3.jar>r=", "webui-a-0.1.3.pom>r=")
        resolved("webui-b", "webui-b-0.1.3.pom>r=")
        os.makedirs(os.path.join(m2, "com", "soliscode", "webui", "webui-a", "0.1.2"))  # another version
        check("every record naming the repository passes", resolved_from_problems(m2, "0.1.3", "r", url), (2, []))
        resolved("webui-c", "webui-c-0.1.3.jar>r=", "webui-c-0.1.3.pom>webui-release=")
        check("one file from another repository fails, by name",
              resolved_from_problems(m2, "0.1.3", "r", url)[1], ["webui-c-0.1.3.pom>webui-release="])
        resolved("webui-d")
        check("an artifact with no record (installed, not resolved) fails",
              len(resolved_from_problems(m2, "0.1.3", "r", url)[1]), 2)
    with tempfile.TemporaryDirectory() as m2:
        os.makedirs(os.path.join(m2, "com", "soliscode", "webui", "webui-a", "0.1.3"))
        open(os.path.join(m2, "com", "soliscode", "webui", "webui-a", "0.1.3", "_remote.repositories"),
             "w").write("webui-a-0.1.3.pom>r=\n")
        check("a parent that was not resolved at all fails", len(resolved_from_problems(m2, "0.1.3", "r", url, [parent])[1]), 1)
        pd = os.path.join(m2, "com", "soliscode", "soliscode-parent", "0.1.7")
        os.makedirs(pd)
        open(os.path.join(pd, "_remote.repositories"), "w").write("soliscode-parent-0.1.7.pom>=\n")
        check("a locally INSTALLED parent (served for any id) fails",
              resolved_from_problems(m2, "0.1.3", "r", url, [parent])[1], ["soliscode-parent-0.1.7.pom>="])
        open(os.path.join(pd, "_remote.repositories"), "w").write("soliscode-parent-0.1.7.pom>central=\n")
        check("a parent Maven Central served, since the repository has none, fails",
              resolved_from_problems(m2, "0.1.3", "r", url, [parent])[1], ["soliscode-parent-0.1.7.pom>central="])
        open(os.path.join(pd, "_remote.repositories"), "w").write("soliscode-parent-0.1.7.pom>r=\n")
        check("a parent resolved from the repository passes", resolved_from_problems(m2, "0.1.3", "r", url, [parent]), (2, []))
        # The CLI path: the G:A:V argument reaches the check (an installed `>=` parent fails), and a
        # malformed one is refused.
        open(os.path.join(pd, "_remote.repositories"), "w").write("soliscode-parent-0.1.7.pom>=\n")
        with open(os.devnull, "w") as null:
            out, sys.stdout = sys.stdout, null
            try:
                code = main(["resolved-from", m2, "0.1.3", "r", url, "com.soliscode:soliscode-parent:0.1.7"])
                plain = main(["resolved-from", m2, "0.1.3", "r", url])
            finally:
                sys.stdout = out
        check("resolved-from G:A:V on the CLI fails an installed parent", code, 1)
        check("resolved-from without G:A:V still passes the same repo", plain, 0)
        check("resolved-from refuses a malformed G:A:V", refuses(main, ["resolved-from", m2, "0.1.3", "r", url, "a:b"]), True)
    # #347: Maven 3.10 records `<id>-<sha1(url)>`. Two records it wrote, the release's and central's.
    check("Maven 3.10's record of the 0.1.2 staging repository is accepted",
          "webui-release-staging-0.1.2-7bd174754b6ec754e525c389756f357311917470" in recorded_repo_ids(
              "webui-release-staging-0.1.2", "file:///Users/evan/.soliscode/release/0.1.2/maven"), True)
    check("Maven 3.10's record of central is accepted",
          "central-8fac3ebd6edbaca3c794783fa38088af0aa128e7" in recorded_repo_ids(
              "central", "https://repo.maven.apache.org/maven2"), True)
    sha = lambda u: hashlib.sha1(u.encode("utf-8")).hexdigest()
    with tempfile.TemporaryDirectory() as m2:
        def recorded(*records):
            d = os.path.join(m2, "com", "soliscode", "webui", "webui-a", "0.1.3")
            os.makedirs(d, exist_ok=True)
            with open(os.path.join(d, "_remote.repositories"), "w") as f:
                f.write("".join(f"webui-a-0.1.3.jar>{r}=\n" for r in records))
            return resolved_from_problems(m2, "0.1.3", "r", url)[1]
        check("the 3.10 form for this id and URL passes", recorded(f"r-{sha(url)}"), [])
        check("the 3.10 form for another URL (a settings repository reusing the id) fails",
              len(recorded(f"r-{sha('file:///elsewhere')}")), 1)
        check("the hash of the URL with a trailing slash is another URL, and fails", len(recorded(f"r-{sha(url + '/')}")), 1)
        check("a URL given with a trailing slash is hashed with it, as Maven 3.10 does",
              f"r-{sha('file:///release/maven/')}" in recorded_repo_ids("r", "file:///release/maven/"), True)
        check("another id with this URL's hash fails", len(recorded(f"rr-{sha(url)}")), 1)
        check("an id that only starts with REPO_ID fails", len(recorded("r-extra", "r-")), 2)
        check("each bad record is named once, beside a good one",
              recorded("r", f"r-{sha(url)}", "r-extra"), ["webui-a-0.1.3.jar>r-extra="])
        # The CLI path the callers take hashes the REPO_URL it was given.
        with open(os.devnull, "w") as null:
            out, sys.stdout = sys.stdout, null
            try:
                recorded(f"r-{sha(url)}")
                right = main(["resolved-from", m2, "0.1.3", "r", url])
                recorded(f"r-{sha('file:///elsewhere')}")
                wrong = main(["resolved-from", m2, "0.1.3", "r", url])
            finally:
                sys.stdout = out
        check("resolved-from on the CLI passes the 3.10 form for its REPO_URL", right, 0)
        check("resolved-from on the CLI fails the 3.10 form for another URL", wrong, 1)
        with open(os.devnull, "w") as null:
            err, sys.stderr = sys.stderr, null
            try:
                code = main(["resolved-from", m2, "0.1.3", "r"])
            finally:
                sys.stderr = err
        check("resolved-from without REPO_URL is a usage error", code, 2)
        check("the old form, a G:A:V where REPO_URL goes, is refused",
              refuses(main, ["resolved-from", m2, "0.1.3", "r", "com.soliscode:soliscode-parent:0.1.7"]), True)
    meta = ("<metadata><groupId>com.soliscode</groupId><artifactId>soliscode-parent</artifactId><versioning>"
            "<latest>0.1.8</latest><release>0.1.8</release><versions><version>0.1.7</version><version>0.1.8"
            "</version></versions><lastUpdated>1</lastUpdated></versioning></metadata>")
    older_merged = ET.fromstring(merge_metadata(meta, meta, "0.1.6"))
    check("an older version published later does not move latest/release back",
          (older_merged.findtext("versioning/latest"), older_merged.findtext("versioning/release")), ("0.1.8", "0.1.8"))
    check("... but is listed", [v.text for v in older_merged.iter("version")], ["0.1.7", "0.1.8", "0.1.6"])
    check("a newer version moves latest/release",
          ET.fromstring(merge_metadata(meta, meta, "0.1.10")).findtext("versioning/release"), "0.1.10")
    # D8
    log = ("Merge branch 'feat/m5.249-knip-redundant-entries' into 'main'\nM5.249 (2/2): x\n"
           "Merge branch 'feat/m5.247-sast-timeout' into 'main'\n")
    check("issues come from merge subjects", issues(log),
          ["- #249 (knip-redundant-entries)", "- #247 (sast-timeout)"])
    log = ("T-0401: a later fix (squash of T-0401-later-fix)\nRelease 0.1.3\n"
           "T-0395: Move webui onto the soliscode plugin (squash of T-0395-soliscode-plugin)\n"
           "Merge branch 'feat/m8.394-parent-0.1.17' into 'main'\nT-0396: not squashed\n"
           "Revert \"Merge branch 'feat/m8.300-reverted' into 'main'\"\n")
    check("issues come from squash subjects too", issues(log),
          ["- #401 (later-fix)", "- #395 (soliscode-plugin)", "- #394 (parent-0.1.17)"])
    with tempfile.TemporaryDirectory() as repo:
        def git(*args):
            subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false",
                            *args], cwd=repo, check=True, capture_output=True)
        git("init", "-q", "-b", "main")
        git("commit", "-q", "--allow-empty", "-m", "base")
        git("tag", "v0.1.0")
        git("checkout", "-q", "-b", "feat/m8.394-parent-0.1.17")
        git("commit", "-q", "--allow-empty", "-m", "M8.394 (1/1): x")
        git("checkout", "-q", "main")
        git("merge", "-q", "--no-ff", "-m", "Merge branch 'feat/m8.394-parent-0.1.17' into 'main'",
            "feat/m8.394-parent-0.1.17")
        git("commit", "-q", "--allow-empty", "-m",
            "T-0395: Move webui onto the soliscode plugin (squash of T-0395-soliscode-plugin)")
        check("issues reads merge and squash commits from git", issues(issue_subjects("v0.1.0", "HEAD", repo)),
              ["- #395 (soliscode-plugin)", "- #394 (parent-0.1.17)"])

    failed = 0
    for name, ok, got, want in cases:
        failed += not ok
        print(("ok   " if ok else "FAIL ") + name + ("" if ok else f" (got {got!r}, want {want!r})"))
    return 1 if failed else 0


def main(argv):
    commands = {
        "clean": (cmd_clean, 0), "revision-check": (cmd_revision_check, 0), "module-sets": (cmd_module_sets, 0),
        "consumer-pom": (cmd_consumer_pom, 3), "check-deps": (cmd_check_deps, 2), "check-files": (cmd_check_files, 2),
        "npm-order": (lambda d: print("\n".join(npm_order(tarball_manifests(d)))) or 0, 1),
        "npm-names": (lambda d: print("\n".join(sorted(m["name"] for m in tarball_manifests(d).values()))) or 0, 1),
        "npm-check-staging": (cmd_npm_check_staging, 3), "npm-consumer": (cmd_npm_consumer, 3),
        "npm-check-installed": (cmd_npm_check_installed, 2), "maven-publish": (cmd_maven_publish, 3),
        "issues": (cmd_issues, 2), "tsc-check": (cmd_tsc_check, 1), "selftest": (selftest, 0),
        "pack-zip": (cmd_pack_zip, 2), "pack-pom": (cmd_pack_pom, 3), "resolved-from": (cmd_resolved_from, (4, 5)),
        "parent-gav": (cmd_parent_gav, 0), "parent-pom": (cmd_parent_pom, 1), "check-parent": (cmd_check_parent, 2),
        "parent-publishable": (cmd_parent_publishable, 2),
    }
    arity = commands[argv[0]][1] if argv and argv[0] in commands else None
    if arity is None or len(argv) - 1 not in (arity if isinstance(arity, tuple) else (arity,)):
        print(__doc__, file=sys.stderr)
        return 2
    fn, _ = commands[argv[0]]
    return fn(*argv[1:])


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
