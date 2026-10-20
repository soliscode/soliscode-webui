// The client build version that HELLO carries as `client.ver` (#251; ADR-0043 §Consequences).
//
//   node tools/client-version/client-version.mjs              print it
//   node tools/client-version/client-version.mjs --exec cmd…  run cmd with SC_CLIENT_VERSION set
//
// The value is fixed when @soliscode/connection is BUILT (its dist/ is what the apps bundle), and two
// builds produce a released client, each seeing a different input:
//   - release.sh stamps every client/packages/*/package.json with 0.1.N BEFORE `pnpm build`, in a
//     worktree whose HEAD is NOT tagged yet (the tag is made after publishing);
//   - a consumer builds the shell from a worktree of tag v0.1.N, where package.json holds the
//     placeholder 0.1.0 (ADR-0043 D1).
// So neither source alone is right, and the order below takes whichever applies.
//
// `--exec` rather than `SC_CLIENT_VERSION=$(node …) turbo …`: a shell ignores the exit status of a
// command substitution that only prefixes a command, so a failure here would build `ver: ''`.
import { spawnSync } from 'node:child_process';
import { readFileSync, realpathSync } from 'node:fs';
import { constants } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

/** The in-tree npm version: never published (ADR-0043 D1). */
export const PLACEHOLDER = '0.1.0';
/** An unreleased build. Matches Maven's day-to-day version, so both sides read the same. */
export const DEV_VERSION = '0.1.0-SNAPSHOT';

const RELEASE = /^0\.1\.[1-9]\d*$/;
const RELEASE_TAG = /^v(0\.1\.[1-9]\d*)$/;
const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..', '..');

/** Throws unless `version` is a release (0.1.N, N ≥ 1) or the dev value. Returns it. */
export function assertClientVersion(version) {
  if (typeof version !== 'string' || !(RELEASE.test(version) || version === DEV_VERSION)) {
    throw new Error(
      `client version ${JSON.stringify(version)} is neither a release (0.1.N) nor ${DEV_VERSION} (#251)`
    );
  }
  return version;
}

/**
 * The precedence, as a pure function.
 *
 * @param {{ env?: string, packageVersion: string, git: null | { tags: string[], dirty: boolean } }} input
 *   `env` is SC_CLIENT_VERSION (empty means unset); `git` is null when there is no repository.
 */
export function resolveClientVersion({ env, packageVersion, git }) {
  const tagged =
    git !== null && !git.dirty
      ? git.tags.map((t) => RELEASE_TAG.exec(t)?.[1]).filter((v) => v !== undefined)
      : [];
  // 1. Explicit. The consumer guide passes it, because the reader already typed N for the worktree —
  //    and so can mistype it, or leave it exported: a value contradicting the single release tag on
  //    HEAD, or a stamped package.json (the release build), is refused.
  if (env !== undefined && env !== '') {
    assertClientVersion(env);
    if (tagged.length === 1 && tagged[0] !== env) {
      throw new Error(`SC_CLIENT_VERSION=${env}, but HEAD is tagged v${tagged[0]} (#251)`);
    }
    if (packageVersion !== PLACEHOLDER && packageVersion !== env) {
      throw new Error(
        `SC_CLIENT_VERSION=${env}, but package.json is stamped ${packageVersion} (#251)`
      );
    }
    return env;
  }
  // 2. A stamped package.json: the release build, whose HEAD is not tagged yet.
  if (packageVersion !== PLACEHOLDER) {
    return assertClientVersion(packageVersion);
  }
  // 3. The single release tag on HEAD: a consumer building from the tag without saying so.
  //    NOT `git describe --exact-match`: with two tags on one commit it reports the NEWEST, not the
  //    one the worktree was made from. Two candidates is ambiguous, so refuse rather than guess.
  //    A checkout with tracked changes on a tag is not the release.
  if (tagged.length > 1) {
    throw new Error(
      `HEAD carries several release tags (${tagged.join(', ')}); set SC_CLIENT_VERSION to say which (#251)`
    );
  }
  if (tagged.length === 1) {
    return tagged[0];
  }
  // 4. Unreleased.
  return DEV_VERSION;
}

function git(cwd, args) {
  const r = spawnSync('git', args, { cwd, encoding: 'utf8' });
  return r.status === 0 ? r.stdout : null;
}

/** What rule 3 needs from the repository at `cwd`, or null when it is not one. */
export function readGit(cwd) {
  const tags = git(cwd, ['tag', '--points-at', 'HEAD', '--list', 'v0.1.*']);
  const status = git(cwd, ['status', '--porcelain', '--untracked-files=no']);
  if (tags === null || status === null) {
    return null;
  }
  return { tags: tags.split('\n').filter((t) => t !== ''), dirty: status.trim() !== '' };
}

/** The version for the repository at `root` (default: this checkout). */
export function clientVersion(root = ROOT, env = process.env.SC_CLIENT_VERSION) {
  const pkg = JSON.parse(
    readFileSync(join(root, 'client/packages/connection/package.json'), 'utf8')
  );
  return resolveClientVersion({ env, packageVersion: pkg.version, git: readGit(root) });
}

/**
 * Run `cmd` with SC_CLIENT_VERSION set; the exit code to use. Never 0 unless the child exited 0:
 * `gates.sh` records a gate as passed on exit 0, so a child that could not start or was killed by a
 * signal (spawnSync reports `status: null` for both) must not read as success.
 */
export function execWithVersion(version, cmd, args) {
  const r = spawnSync(cmd, args, {
    stdio: 'inherit',
    env: { ...process.env, SC_CLIENT_VERSION: version },
  });
  if (r.error) {
    process.stderr.write(`client-version: could not run ${cmd}: ${r.error.message}\n`);
    return 127;
  }
  if (r.status !== null) {
    return r.status;
  }
  return 128 + (constants.signals[r.signal] ?? 0) || 1;
}

function main(argv) {
  let version;
  try {
    version = clientVersion();
  } catch (e) {
    process.stderr.write(`client-version: ${e instanceof Error ? e.message : String(e)}\n`);
    return 2;
  }
  if (argv[0] !== '--exec') {
    process.stdout.write(`${version}\n`);
    return 0;
  }
  const [cmd, ...args] = argv.slice(1);
  if (cmd === undefined) {
    process.stderr.write('client-version: --exec needs a command\n');
    return 2;
  }
  process.stderr.write(`client-version: ${version}\n`);
  return execWithVersion(version, cmd, args);
}

// Through realpath: Node resolves symlinks for the module URL but not for argv[1], so started via a
// symlinked path a plain comparison is false, nothing runs, and the process exits 0 — a false green
// for a gate (#251 review).
if (
  process.argv[1] !== undefined &&
  realpathSync(process.argv[1]) === fileURLToPath(import.meta.url)
) {
  process.exit(main(process.argv.slice(2)));
}
