# Installation

SolisCode WebUI has two ends, and you install both:

- **the server end**, Maven artifacts under the group `com.soliscode.webui`: the UI server (`webui-monolith-app`), the data-source interface your plugins implement (`webui-datasource-spi`), its test kit (`webui-datasource-tck`), the plugins that come with it, the panel packs, and a BOM;
- **the browser end**, the `@soliscode/*` npm packages and the browser shell, which you build from the release's source.

Every Maven artifact and every `@soliscode/*` package of a release has the same version, `0.1.N`. [RELEASES.md](../../../RELEASES.md) lists the releases, newest first, and each is tagged `v0.1.N` on the commit its gates passed on. A release never changes once it is published. These pages use the newest release, 0.1.3. (Its entry is missing from `RELEASES.md` for now, #385; the tag's annotation, `git tag -n99 v0.1.3`, carries its notes.)

## Requirements

| Requirement | Version | Notes |
|---|---|---|
| Java | 25 | A JDK on the `PATH` |
| Maven | 3.9 or later | |
| Node | 24 or later | For the browser shell and the npm packages |
| pnpm | the version the repository's `packageManager` names | Through corepack: `corepack enable`. Node 25 and later no longer ship corepack: run `npm install -g corepack` first |
| buf | any recent version, on the `PATH` | [buf](https://buf.build) generates the protocol code when the shell builds |
| Git | any recent version | To check out the release the shell is built from |
| Operating system | macOS or Linux | |

## Where the releases are

Before 1.0.0, no release is on Maven Central or npmjs (#284, #285). Releases are published to two registries on the maintainer's machine:

- a Maven repository at `~/.soliscode/maven-repo`;
- a Verdaccio npm registry on `http://127.0.0.1:4873/`, which `tools/release/registry.sh start` starts.

Both serve only the machine they run on: on yours, `~/.soliscode/maven-repo` is your own home directory and `127.0.0.1` is your own machine. So to install a release you need a copy of the Maven repository at that path and an npm registry holding the `@soliscode/*` packages, on that machine or one you can reach (change the two addresses below to it). Without them, [build from source](#from-source) instead: that path needs neither release registry, and First steps says what changes on it.

When the registries move to GitLab, only the two addresses below change. Your POM and your `package.json` name a version, never a location.

## Install

### 1. The SolisCode parent

Every released webui POM names a parent POM, `com.soliscode:soliscode-parent`, at the version the release was built with: the `<parent>` of `webui-parent-0.1.N.pom` ([ADR-0051](../../design/decisions/adr-0051-server-build-on-soliscode-parent.md) D6). 0.1.3 was built with 0.1.9. The release repository carries that parent POM beside the webui artifacts, so a build that resolves from the release repository gets it with no step of its own. If you mirror or proxy the release repository, carry the parent too, or no module resolves. (The `junit-bom` the parent imports comes from Maven Central.)

You install the parent yourself only to build webui from a checkout: see [From source](#from-source).

### 2. The Maven repository

Put the release repository in `~/.m2/settings.xml`, so that your committed POM names only a version:

```xml
<settings>
  <profiles>
    <profile>
      <id>webui-release</id>
      <repositories>
        <repository>
          <id>webui-release</id>
          <url>file://${user.home}/.soliscode/maven-repo</url>
          <releases><enabled>true</enabled></releases>
          <snapshots><enabled>false</enabled></snapshots>
        </repository>
      </repositories>
    </profile>
  </profiles>
  <activeProfiles><activeProfile>webui-release</activeProfile></activeProfiles>
</settings>
```

If your `settings.xml` already exists, add the profile and the active profile to it.

**Keep repository ids distinct.** If your POM also declares a repository, give it an id of its own, never `webui-release`. A `settings.xml` repository with the same id replaces the POM's, so the POM's address is ignored without a warning (#292). Maven also asks a `settings.xml` repository before a POM's. That is why the [plugin template](../../../tools/plugin-template/README.md) and [`pack-install/pom.xml`](../../consuming/pack-install/pom.xml) each use an id of their own. The template's `webui-release` profile is the block above with the id `webui-plugin-release`, and takes its address from the `webui.release.repo` property. A release builds the template through that profile before it is published, so this recipe is tested at every release.

### 3. Add it to your POM

Import the BOM, and add the modules you use:

```xml
<properties>
  <webui.version>0.1.3</webui.version>
</properties>

<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>com.soliscode.webui</groupId>
      <artifactId>webui-bom</artifactId>
      <version>${webui.version}</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>

<dependencies>
  <dependency>
    <groupId>com.soliscode.webui</groupId>
    <artifactId>webui-datasource-spi</artifactId>
  </dependency>
</dependencies>
```

**Do not inherit `webui-parent`**: import the BOM instead. The BOM manages 13 of the server's modules: `webui-common`, `-protocol`, `-transport-spi`, `-transport-inproc`, `-datasource-spi`, `-datasource-tck`, `-datasource-simulator`, `-view-engine`, `-conflation`, `-observability`, `-repository-spi`, `-repository-sql` and `-audit`, and every panel pack. Give any other module, such as `webui-plugin-host`, `webui-metadata`, `webui-expr` or `webui-command`, the version `${webui.version}` yourself.

The modules you are most likely to use:

| Module | What it is for |
|---|---|
| `webui-datasource-spi` | The interface a data-source plugin implements |
| `webui-datasource-tck` | The test kit that checks a plugin against that interface. Add it with `<scope>test</scope>`: it brings JUnit, which must stay off your production classpath |
| `webui-monolith-app` | The UI server, an executable jar. You run it rather than depend on it |
| `webui-plugin-kafka`, `webui-plugin-rest`, `webui-plugin-sql` | Plugins that come with webui |
| `webui-pack-<id>` (type `zip`) | A panel pack, such as `webui-pack-finance`, which you install on the UI server |

**A plugin bundle is a classifier**, and nothing resolves it for you. To run a plugin that comes with webui, such as Kafka, fetch `com.soliscode.webui:webui-plugin-kafka:${webui.version}:jar:plugin` yourself, for example with `dependency:copy`. Copying it out of `~/.m2` by path works only for a version something else already put there.

### 4. The npm registry

Map the `@soliscode` scope to the registry in `~/.npmrc`:

```ini
@soliscode:registry=http://127.0.0.1:4873/
```

Then exempt the scope from pnpm's minimum-release-age policy, or pnpm refuses a version published minutes ago. That setting goes in your `pnpm-workspace.yaml` (or the global pnpm configuration), not in `.npmrc`:

```yaml
minimumReleaseAgeExclude:
  - '@soliscode/*'
```

The packages you are most likely to use are `@soliscode/panel-sdk`, for writing a panel pack, `@soliscode/app-schema`, the JSON Schema of the application definition, and `@soliscode/pack-<id>`, a panel pack whose `dist/` is its install directory.

### 5. The browser shell

The browser shell is not a release artifact. Its gateway address and its sign-in (OIDC) settings are fixed when it is built, so you build it with your own. Build it from the release's source, not from whatever a checkout has on it:

```sh
git clone https://gitlab.com/soliscode/soliscode-webui.git webui-src
cd webui-src
git checkout v0.1.3
pnpm install --frozen-lockfile
SC_CLIENT_VERSION=0.1.3 VITE_SWP_URL=ws://localhost:8080/swp pnpm build
```

If you already have a clone, `git worktree add --detach ~/.soliscode/webui-src/0.1.3 v0.1.3` gives you the release's source beside it. If the project is private, you need to be a member of it; clone it over SSH instead, with your GitLab key: `git clone git@gitlab.com:soliscode/soliscode-webui.git webui-src`.

`SC_CLIENT_VERSION` is the version the browser reports when it connects. Without it, the build takes the release tag on the checked-out commit, and it refuses a value that contradicts that tag. The shell is `client/apps/demo`, and `pnpm --filter demo preview` serves the built shell at `http://localhost:4174/shell.html`.

**The gateway address is built in, and the Content-Security-Policy must name the same one.** `VITE_SWP_URL` goes into the bundle when you build. Unset, the shell dials port 8080 on whatever host served the page. Changing it means building again. Whatever serves the shell sends the Content-Security-Policy, and its `connect-src` must allow that same origin, or the browser blocks the socket:

- **`vite preview`** computes the policy from its own environment when it starts, not from the build. Give it the `VITE_SWP_URL` you built with: `VITE_SWP_URL=ws://localhost:<gateway port>/swp pnpm preview` (the gateway's port, not the preview server's). A `VITE_SWP_URL` in the app's `.env` file is read by both, which avoids the mismatch. Built with one and previewed without it, the bundle dials your gateway while the policy allows only `:8080`. `SWP_WS_ORIGINS` (comma-separated origins) replaces the policy's socket origins.
- **Your own web server** sends the policy itself: put the gateway's `ws://` or `wss://` origin in `connect-src` ([doc 11](../../design/system/11-deployment-and-operations.md), §Security headers).
- **Tabs left open on the old build keep the old address.** The connection runs in a SharedWorker, and a build with a new address is a new worker script, so a reloaded tab gets it. A tab still open on the old build keeps the old worker, and new tabs of that build join it. Close every tab of the shell after building again.

A blocked socket shows as `connection: connecting` and `disconnected` in turn, retrying, with the reason in the status line's tooltip: the socket to that address never opened, because no server is there, a proxy refused the upgrade, or the policy does not allow it. When the shell gives up waiting for its application definition, its error says the same. The browser logs the policy violation in the SharedWorker's own console (`chrome://inspect/#workers`), not the page's, except on the fallback path, where the connection runs in the page.

**Which builds work together.** The shell and the server must speak the same protocol major version. The handshake refuses a different one at once, naming both versions. A different protocol minor version or a different release is not refused: they work together ([doc 08](../../design/system/08-protocol.md), §Versioning and compatibility).

### The Javadoc

Every release carries sources and Javadoc jars. The contracts of the data-source interface are in the Javadoc, not in prose documents: what `stop()` promises about callbacks in flight, why `ScheduledHandle.cancel()` does not interrupt, what a refusal message may say. With the Javadoc jar attached, your IDE shows them on hover.

### From source

To use changes that are not released yet, or when you cannot reach the release registries, build from a checkout of `main`. It needs neither release registry. The server's build inherits the SolisCode parent, which no public repository serves, so install it first, once for each parent version. From a clone (`git clone https://gitlab.com/soliscode/soliscode-webui.git webui-src`, then `cd webui-src`):

```sh
bash tools/ci/install-soliscode-parent.sh
mvn -P consumer-artifacts install -DskipTests -DskipITs
pnpm install --frozen-lockfile
VITE_SWP_URL=ws://localhost:8080/swp pnpm build
```

The first command builds the parent release the root POM names and installs it into `~/.m2`; once that version is installed, it does nothing. It clones soliscode-parent over SSH, so you need a GitLab SSH key with access to that project, or set `SOLISCODE_PARENT_REPO` to a clone address you can use.

The second installs `com.soliscode.webui:*:0.1.0-SNAPSHOT` into `~/.m2`, with the sources and Javadoc jars, and builds the UI server, `server/webui-monolith-app/target/webui-monolith-app-0.1.0-SNAPSHOT.jar`. `buf` must be on your `PATH`. Keep `-DskipITs` beside `-DskipTests`: Failsafe 3.6 no longer reads `-DskipTests`, so without it the modules' integration tests still run; some need Docker, and the coverage check then fails on the few that ran. The last two build the browser shell, as in [step 5](#5-the-browser-shell), which reports the version `0.1.0-SNAPSHOT`. A SNAPSHOT is whatever was installed last, possibly from another branch, and a project outside this repository that inherits `webui-parent` resolves a stale parent from `~/.m2` without a warning. Prefer a release when you can reach one. [Building](../../developer-guide/getting-started/building.md) in the developer guide has the rest.

## Verify the installation

For a release, ask Maven for the BOM, and npm for the packages:

```sh
mvn -q dependency:get -Dartifact=com.soliscode.webui:webui-bom:0.1.3:pom
ls ~/.m2/repository/com/soliscode/webui/webui-bom/0.1.3/
npm view @soliscode/panel-sdk versions
```

The `ls` lists the BOM, beside Maven's own bookkeeping files:

```text
_remote.repositories
webui-bom-0.1.3.pom
webui-bom-0.1.3.pom.sha1
```

and `npm view` lists the published versions, `0.1.3` among them:

```text
[ '0.1.2', '0.1.3' ]
```

For a build from source, which reaches neither registry, look for what the build installed and built instead, from the checkout:

```sh
ls ~/.m2/repository/com/soliscode/webui/webui-bom/0.1.0-SNAPSHOT/
ls server/webui-monolith-app/target/webui-monolith-app-0.1.0-SNAPSHOT.jar client/apps/demo/dist/shell.html
```

The first lists `webui-bom-0.1.0-SNAPSHOT.pom` among Maven's bookkeeping files; the second prints both paths, with no error.

## Uninstall

```sh
rm -rf ~/.m2/repository/com/soliscode/webui/
```

That removes every version of webui that Maven resolved. It leaves the parent, `~/.m2/repository/com/soliscode/soliscode-parent/`, which every SolisCode project and a webui checkout share; delete the version from step 1 too only if nothing else on this machine builds on it. Remove the profile from `~/.m2/settings.xml`, the `@soliscode:registry` line from `~/.npmrc` and the `minimumReleaseAgeExclude` entry from `pnpm-workspace.yaml`, and delete the clone you built the shell from if you no longer need it.

## See also

- [First steps](first-steps.md)
- [Troubleshooting](../troubleshooting.md#installation)
- [Releases](../../../RELEASES.md)
- [How a release is made](../../../tools/release/README.md)
