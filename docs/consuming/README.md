# Using this framework from another project

For a team building a service that this framework provides an admin UI for. It assumes you will
**not** clone this repository — you consume its artifacts and read its contracts from your IDE.

Everything here was verified by doing it rather than by describing it. Where something does not work
yet, it says so rather than describing the intent.

---

## 1. Get the artifacts

Depend on a **release**: `0.1.N`, one version for every Maven artifact and every `@soliscode/*` npm
package, listed newest-first in [`RELEASES.md`](../../RELEASES.md) and tagged `v0.1.N` on the commit its
gates passed on (ADR-0043). A release never changes once published.

Releases are currently published to registries **on the framework developer's machine**: a Maven
repository at `~/.soliscode/maven-repo` and a Verdaccio npm registry on `http://127.0.0.1:4873/`
(`tools/release/registry.sh start`). When they move to GitLab, only the two URLs below change; your
POM and `package.json` name a version, never a location.

**Maven.** Put the repository in `~/.m2/settings.xml`, so your committed POM names only a version:

```xml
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
```

then `<webui.version>0.1.N</webui.version>`. Besides `com.soliscode.webui:*`, the repository holds
the parent POM every released webui POM names, `com.soliscode:soliscode-parent` (the version is the
`<parent>` of `webui-parent-0.1.N.pom`; ADR-0051 D6). If you mirror or proxy the release repository,
carry that too, or no module resolves. Its `junit-bom` import comes from Maven Central. [`tools/plugin-template`](../../tools/plugin-template)'s
`webui-release` profile is the same block, except that its repository id is `webui-plugin-release`
and it takes the URL from the `webui.release.repo` property. The release process builds the template through that profile before
publishing, so this recipe is under test.

**Keep repository ids distinct.** If your POM also declares a repository, give it an id of its own,
never `webui-release`. A `settings.xml` repository with the same id **replaces** the POM's, so the
POM's URL is silently ignored (#292). That is why the template and
[`pack-install/pom.xml`](pack-install/pom.xml) each use their own id. Maven also asks a `settings.xml`
repository before a POM's.

**A plugin bundle is a classifier**, and nothing resolves it for you: to run a framework plugin such as
Kafka, fetch `com.soliscode.webui:webui-plugin-kafka:${webui.version}:jar:plugin` yourself (e.g.
`dependency:copy`). Copying it out of `~/.m2` by path works only for a version something else already
put there.

**npm.** Map the scope in `~/.npmrc`:

```ini
@soliscode:registry=http://127.0.0.1:4873/
```

and exempt it from pnpm's minimum-release-age policy, or a version published minutes ago is refused.
That setting lives in your `pnpm-workspace.yaml` (or the global pnpm config), **not** `.npmrc`:

```yaml
minimumReleaseAgeExclude:
  - '@soliscode/*'
```

**The browser shell** is not a release artifact: its gateway URL and OIDC settings are fixed at build
time, so you build it with your own. Build it from the released source, not from whatever a checkout
has on it (`buf` must be on your `PATH`: the protocol package generates its sources at build time):

```bash
git -C <framework checkout> worktree add --detach ~/.soliscode/webui-src/0.1.N v0.1.N
cd ~/.soliscode/webui-src/0.1.N && pnpm install --frozen-lockfile && SC_CLIENT_VERSION=0.1.N VITE_SWP_URL=ws://localhost:<port>/swp pnpm build
```

`SC_CLIENT_VERSION` is the version the browser reports in its handshake. Without it the build takes the
release tag on the checked-out commit, and refuses a value that contradicts that tag.

**The gateway URL is built in, and the CSP must name the same one.** `VITE_SWP_URL` is substituted into
the bundle when you build; unset, the shell dials port `8080` on whatever host served the page. Changing
it later means rebuilding. Whatever serves the shell sends the Content-Security-Policy, and its
`connect-src` must allow that same origin, or the browser blocks the socket:

- **`vite preview`** computes the CSP from its *own* environment when it starts, not from the build. Give
  it the same `VITE_SWP_URL` you built with: `VITE_SWP_URL=ws://localhost:<gateway port>/swp pnpm preview`
  (the gateway's port, not the preview server's). A `VITE_SWP_URL` in the app's `.env` file is read by
  both, which avoids the mismatch. Built with one and previewed without it, the bundle dials your
  gateway while the CSP allows only `:8080`. `SWP_WS_ORIGINS` (comma-separated origins) overrides the
  CSP's socket origins outright.
- **Your own web server** sends the policy itself: put the gateway's `ws://`/`wss://` origin in
  `connect-src` (doc 11, §Security headers).
- **Tabs left open on the old build keep the old URL.** The connection runs in a SharedWorker, and a
  build with a new URL is a new worker script, so a reloaded tab gets it. A tab still open on the old
  build keeps the old worker, and new tabs of that build join it. Close every tab of the shell after
  rebuilding.

A blocked socket shows as `connection: connecting` and `disconnected` in turn, retrying, with the reason
in the status line's tooltip: the socket to that URL never opened, because no server is there, a proxy
refused the upgrade, or the CSP does not allow it. When the shell gives up waiting for its definition,
its error says the same. The browser logs the CSP violation in the SharedWorker's own console
(`chrome://inspect/#workers`), not the page's, except on the fallback path, where the connection runs
in a page.

**Which builds work together.** The shell and the server must speak the same protocol **major**. The
handshake refuses a different one at once, naming both versions. A different protocol minor or a
different release version is not refused: they interoperate (doc 08, §Versioning and compatibility).

**Read the javadoc.** Every release carries **sources and javadoc jars**. The contracts of this SPI
live there, not in prose documents: what `stop()` promises about in-flight callbacks, why
`ScheduledHandle.cancel()` is non-interrupting, what a refusal message may and may not say. With the
javadoc jar attached your IDE shows all of it on hover.

A BOM exists (`webui-bom`) but manages only **13** of the 26 modules: `webui-common`, `-protocol`,
`-transport-spi`, `-transport-inproc`, `-datasource-spi`, `-datasource-tck`, `-datasource-simulator`,
`-view-engine`, `-conflation`, `-observability`, `-repository-spi`, `-repository-sql`, `-audit`.
Everything else, including `webui-plugin-host`, `webui-metadata`, `webui-expr` and `webui-command`, you
pin yourself at `${webui.version}`. **Do not inherit `webui-parent`**: import the BOM instead.

### Alternative: build from a checkout (unreleased changes)

```bash
mvn -P consumer-artifacts install -DskipTests
```

installs `com.soliscode.webui:*:0.1.0-SNAPSHOT` into `~/.m2`. `buf` must be on your `PATH`. A SNAPSHOT
is "whatever was last installed", possibly from another branch, and a module outside this tree that
inherits `webui-parent` resolves a *stale* parent from `~/.m2` silently. Use it only to try changes not
yet released.

## 2. Choose a topology

**One UI service, your plugins in-process, reaching out to your services.** That is the shape that
works, and it is what the monolith does.

The framework also defines a split — a UI tier and a separate adapter tier over Kafka — but do not
plan around it: `webui-monolith-app` has no Kafka dependency and constructs an in-process transport
unconditionally, so **there is no Kafka UI server today**. Issue #205 carries that work and the three
Criticals a design gate found in it.

## 3. Write a plugin

Copy [`tools/plugin-template/`](../../tools/plugin-template). It builds standalone — no parent POM,
because your project inherits nothing — and carries the shade configuration, a skeleton for each
source shape, a TCK subclass and a packaging IT.

### Which shape

| your data | shape | you implement |
|---|---|---|
| behind a request/response API (REST, RPC, a query) | **pull** | `snapshot(TableSpec, SnapshotRequest)` |
| arriving on a socket or a feed | **push** | `subscribe(TableSpec, SubscriptionRequest, SubscriptionListener)` |

A pull source keeps **no timer, no prior state and no diff**: the host drives it on the table's
declared `refreshMs`, diffs against what it holds, and turns that into record/patch/delete traffic.
That is the cheaper shape whenever the data can be fetched.

`webui-plugin-rest` is a working REST-backed source — read it for the HTTP client lifecycle
(built in `start()`, not `init`, so it matches the source's life across supervisor restarts). Note it
declares `QUERY`/`COMMAND` rather than `SNAPSHOT`, so it answers ad-hoc queries rather than serving a
streaming table; the template supplies the table shape.

### Threading, before you pick a library

`plugin-spi.md` says plugins create no raw threads — all work runs via `ctx.scheduler()`. Read that
rule together with **ADR-0036**, which is `Proposed` and honest about the state of it: the rule is
asserted in seven places, enforced in none, and already broken by a bundled plugin. What the host
actually needs is that `stop()` returns promptly, that delivery ceases and never resumes, and that
what you started you can end.

In practice:

1. **Prefer a polled duty cycle on `ctx.scheduler()`.** A `poll(n)` API, a `select` loop, a drain —
   the host owns the thread and you own the loop. `ctx.scheduler()::execute` is already an
   `Executor`, so a library that takes one needs nothing extra.
2. **Consider not running the engine here at all.** If your services already own the session — a FIX
   engine, a market connection — the admin UI should read its state from them rather than standing up
   a second one. That usually turns a push source into a pull source.
3. **If the library owns threads**, own its lifecycle: acquire no earlier than `start`, release in
   `stop`, stop delivering before `stop()` returns, and **stay answerable afterwards** — `health()`,
   `refuseScope()` and `scopeReleased()` can be called during or after `stop()`, so do not null a
   handle and then throw out of one.

Be aware `stop()` can currently be interrupted mid-shutdown: it runs on the source's own scheduler,
which the host then shuts down without waiting. ADR-0036's first slice fixes that.

### Params are untrusted input

If your table declares params, a client supplies their values and they reach your plugin. A param
that selects a resource — a path, a URL, a table name, a query fragment — must be confined against
what you serve, **on every read**, not once when the subscription is accepted. A param whose value
decides *entitlement* must come from the session: declare it `provenance: principal` and the host
refuses a client-supplied value rather than overriding it.

`refuseScope` gives a user a reason instead of an empty table. It is advisory — the host may not call
it, and it is never the boundary. And return **the same single reason for every refusal, whatever its
cause**: a message that distinguishes "you may not read that" from "that does not exist" is an
existence oracle for everything the caller may not look at. Collapse them to one constant and put the
detail in your log. The TCK enforces this by asserting two different refusals are *equal*.

### The packaging contract, which is enforced at load time

Four things, and a jar that misses any of them is refused:

- the manifest's `SolisCode-SPI-Version` must **equal** your `descriptor().spiVersion()` — equality,
  not compatibility, and they live in two files nothing relates;
- your SPI version must be **loadable on the host's**: same major, host minor ≥ yours;
- a `META-INF/services/com.soliscode.webui.datasource.spi.DataSourcePlugin` entry;
- a public no-arg constructor.

Plus: the SPI and `webui-common` are **shade-excluded** — you link the host's copy.

The template's packaging IT checks all four by running the host's **real** `PluginDiscovery` over the
built jar — one call, which also proves the classloader isolation. Keep it. Writing this framework's
own filesystem plugin, an equivalent IT caught a missing services entry and a POM edit that silently
produced no jar at all.

(The first version of that IT hand-rolled the assertions and silently covered only two of the four:
it compared the manifest against a constant in its own source tree, which relates nothing to the
host. Running the real discovery is both shorter and strictly stronger — prefer it.)

### Run the TCK

Add the kit. **JUnit comes with it** — you declare nothing:

```xml
<dependency>
  <groupId>com.soliscode.webui</groupId>
  <artifactId>webui-datasource-tck</artifactId>
  <version>${webui.version}</version>
  <scope>test</scope>          <!-- ← this matters; see below -->
</dependency>
```

The kit carries `junit-jupiter` 6.0.3 at compile scope, so adding it gives you a working API **and
engine**. If you already pin a JUnit of your own, yours wins — a depth-1 declaration beats the kit's
depth-2 edge — and 5.9+ is fine: the kit uses only nine long-stable `org.junit.jupiter.api` symbols
(`@Test`, `@Timeout`, `@BeforeEach`, `@AfterEach`, four `Assertions`, one `Assumptions`).

**Do not omit `<scope>test</scope>`.** It is a plain jar, so the default is compile — and that would put
JUnit on your production classpath, which is the thing this arrangement exists to prevent. In-repo
modules have an enforcer rule that fails the build if they forget; you do not.

*History, because the shape recurs:* the kit used to be the SPI's test-jar, and a test-jar cannot carry
test-scoped dependencies — so JUnit sat at **compile** scope on the SPI and reached every consumer of the
SPI's main artifact (#213). Moving it to test scope fixed that and made the failure **silent**: a TCK
subclass imports no JUnit type of its own, so without JUnit it still compiled, surefire found no engine,
and the build went green with `Tests run: 0` and the kit never run. ADR-0037 gave the kit its own jar,
which keeps the hand-off without the leak.

**A build-level backstop, and its limit.** Surefire's `failIfNoTests` defaults to **false**, so a module
where *no test ran* still reports `Tests run: 0` under BUILD SUCCESS. Setting it to `true` in your own
build makes that case loud, and is worth doing — `tools/plugin-template` sets it, so a project started
from the template already has it. But it is per **module**, not per class: it fires only when nothing in
the module ran, so a single other test class of your own keeps it silent while the kit sits unrun. The
two instruments cover different halves — `failIfNoTests` catches "nothing ran at all", the skip count
below catches "the kit ran and tested almost nothing" — and neither substitutes for the other. (This
repo sets it; #215.)

It is also worth knowing *why* the kit cannot go quiet on you: it carries `junit-jupiter` at **compile**
scope, so adding the kit puts the Jupiter **API** on your test classpath, and that is the half that
matters: with the API present, Surefire 3.5.4 at its default settings resolves a matching
`junit-jupiter-engine` for you, even if you never declare one. Do not lean on that — it is a
convenience of this Surefire's defaults, and `excludeJUnit5Engines`, an older or custom provider, or an
offline build with no cached engine all change it (loudly, but they change it). Declare the engine, or
take the kit, which brings both. A test base distributed at *test* scope gives you no such guarantee: a subclass that
inherits its whole suite names no JUnit type, so **its compiling does not prove the API is present at
all** — and with no API, Surefire has nothing to align to and discovers nothing.

Subclass `AbstractDataSourcePluginTck`. It pins what the host relies on and cannot check per call —
lifecycle idempotence, per-key listener ordering, error containment, and that delivery **ceases and does
not resume** after `stop()`. (Not that it is fenced at `stop()`: the SPI lets an in-flight run finish, so
the kit drains to quiescence first and then requires the stream to stay stopped.)

**Read the skip count, not just the colour.** Most cases are gated on the `SUBSCRIBE` capability, so a
pull-only source runs 3 of 17 and skips 14 — green, and it has tested almost nothing. The template
subclasses the TCK for *both* its plugins for this reason.

Scope it with **`scopeParams()`**. The kit calls the **scoped** `subscribe` — the overload the host
actually calls — and asks `snapshot()` with the same scope, so a parameterised source is tested the way
it will be run. If you override `refuseScope`, it also checks you do not refuse that scope.

**A pull source must also override `providesSnapshot()` to `true`** — it defaults to off, so announcing
the fix above changes nothing on its own. That turns on `snapshotRowsAreWellFormed`, and
`snapshotRowsBelongToTheScopeAskedFor` as well if you also supply a `scopeParams()`. (Both were broken
until **#209**: the kit called the unscoped overload, so a source overriding only the scoped one — what
a parameterised source is supposed to do — errored out of every SUBSCRIBE case; and the snapshot cases
were gated on SUBSCRIBE, so a pull-only source got none.)

**Since #210 the kit asserts that the rows come back scoped.** `subscribedRowsBelongToTheScopeAskedFor`
and `snapshotRowsBelongToTheScopeAskedFor` check every row you deliver against the scope they asked
with, so overriding the scoped `subscribe` and then ignoring `request.params()` is now a red test
rather than a green one. Both are gated on a non-empty `scopeParams()` — supplying one is what turns
scope conformance on for your plugin — and both require **at least one row**, so an empty scope fails
loudly instead of passing while checking nothing.

Two things to know when it reddens on you:

- **every row must carry every param column**, with a value that matches the scope. The host drops rows
  that do not (`SourceIngestBridge`), so a plugin failing this case is one whose rows would not be
  served — an empty panel, not a leak.
- **`onClear()` is for unscoped tables only** (#241). It carries no scope at any layer, so it would
  reset every other scope's subscribers; from a scoped subscription it is dropped with a warning.
  Retract rows with `onDelete` instead. And **delete only what your scope holds** — a delete for a key
  another scope holds is dropped (one for a key the server does not hold is still delivered, since a
  client may still have it).
- **a patch is judged by whether its key is already held** (#239). Onto a row the host holds for your
  scope, a patch may carry only what changed — the row it lands on answers the rest. But a patch for a
  key nothing holds **inserts** (the host merges it into a new row), so it must carry every param
  column exactly as an upsert does. The kit replays your deliveries in order and applies the same two
  rules, so emit the upsert before the patch and the ordinary case needs nothing special.

## 4. Describe your UI

The admin UI is metadata-driven: tables, panels, views, params, actions and commands come from a JSON
**application definition**, not from code. The reference is
[`docs/design/system/07-metadata-schema.md`](../design/system/07-metadata-schema.md).

**Your editor can help.** `@soliscode/app-schema` publishes `app-definition.schema.json` with each
release. Name it from the document, and the editor offers completion and hover for every section:

```json
{
  "$schema": "./node_modules/@soliscode/app-schema/dist/app-definition.schema.json",
  "metadataVersion": "1.22"
}
```

Publish ignores the `"$schema"` key. You can also map the schema to your files in the editor's
settings, for example VS Code's `json.schemas`.

The schema is **advisory**. It never flags a document that publish accepts, for a deployment whose
packs are the ones it was built with. It checks only what
publish checks at every metadata version, such as a pack view's `bind` and `config` and a setting
default's type, and it is not version-aware. **Publish is the authority**: publish your document and
read the rejection message, which names the field and the rule.

The published schema covers the core view types only: no panel pack is built in. A deployment composes
its own schema from the `pack.json` of each pack it installs (§6), finance included:

```bash
npx -p @soliscode/app-schema soliscode-app-schema --pack /opt/webui/packs/finance --out app-definition.schema.json
```

**Ship your own definition without rebuilding the server.** `webui.metadata.bundled` takes a `file:`
path as well as a classpath resource (#218):

```bash
java -jar webui-monolith-app.jar --webui.metadata.bundled=file:/etc/myapp/app.json
```

A bare path still means a classpath resource, so the default is unchanged. A named-but-missing file
**fails startup** naming the path — deliberately, because quietly falling back to the bundled definition
would leave a healthy-looking server showing someone else's UI. Both forms log which source they loaded.

**Name your topics and queries per table.** A source table takes `sourceOptions` (metadataVersion
**1.18**, #217) — the per-table map its plugin reads: `topic` for `soliscode.kafka-consumer`, `query` for
`soliscode.sql`. Both plugins refuse a table without theirs, and before 1.18 there was no way to supply
it from metadata at all.

```json
{ "id": "table.book", "type": "source", "source": "src.md", "key": ["sym"],
  "sourceOptions": { "topic": "market.${VENUE_ID}.state.book" },
  "columns": [ { "id": "sym", "type": "string" } ] }
```

`${...}` resolves from the server environment, so one definition serves every environment; an unset
variable resolves to empty and the server warns, naming the table and the key. Values must be JSON
**strings** — `{ "maxPollRecords": 500 }` is a publish error, not a coercion. It is stripped from every
definition delivered to a browser, so the client never sees your topics or your SQL.

## 5. Deploy your plugin

Put the shaded `-plugin` jar in a directory and point the server at it:

```bash
java -jar webui-monolith-app.jar --webui.plugins.dir=/opt/webui/plugins
```

or `WEBUI_PLUGINS_DIR=/opt/webui/plugins`. Five things worth knowing:

- discovered plugins are **merged** with the ones compiled into the server, never replacing them. A
  `pluginId` claimed by both refuses at boot and names which side is which — you cannot override a
  bundled source;
- the directory is matched `*.jar` **non-recursively**. The `-plugin` classifier is a build convention,
  not a load rule;
- **a bad plugin set refuses at boot** — a missing directory, an unreadable jar, a collision. That is
  deliberate: a plugin you installed and that never loaded is a configuration error, not a degraded
  state. A *source* that later fails to start only warns, because that is one source among many;
- blank or unset means no discovery, so the server runs perfectly well with no directory;
- discovery runs **once, at boot**: adding, replacing or removing a jar takes effect on the next
  restart.

Loading a plugin is not the same as running it: a source only starts when the **application definition**
declares a `dataSource` naming your plugin id **and** the monolith's adapter group:

```json
{ "id": "my-source", "plugin": "my-plugin", "adapterGroup": "monolith", "config": { } }
```

`adapterGroup` is optional when you publish, but the monolith runs only the sources in group
`monolith`. A source with another group, or none, publishes and never starts, and the plugin
serves none of its tables. (Publish refuses a source with no group only when a command targets
it.) Until both are true, a discovered plugin is registered and inert, which is also how you stage
one safely. If a source you expected never shows up, check its `adapterGroup` first: when the
source's plugin is registered on this host, the monolith logs a warning on each activation naming
the source, its plugin and its group (or `none`). A source whose plugin is not here is skipped
silently, since it may belong to another host.

The set of served tables is fixed at boot, so changing a source's `adapterGroup` in a republish
needs a restart too: a source moved into `monolith` starts, but its tables answer `UNKNOWN_TABLE`
until the restart.

## 6. Install panel packs

A panel pack (the finance pack's `finance.candlestick`, or your own) is **installed on the UI server**,
never compiled into the shell (ADR-0046): put its directory in `webui.packs.dir` (`WEBUI_PACKS_DIR`),
restart, and route `/packs/` to the UI server in your proxy (doc 11). A document naming a pack type the
server has not installed fails publish; the shell loads each pack from `/packs` the first time one of its
panels opens. Install packs from the **same release** as the UI server.

**From Maven.** Each pack is `com.soliscode.webui:webui-pack-<id>:0.1.N:zip`, managed by `webui-bom`. Copy
[`pack-install/pom.xml`](pack-install/pom.xml), keep one `<dependency>` per pack you install, and run:

```bash
rm -rf /opt/webui/packs/finance
mvn -f pack-install/pom.xml -Dwebui.version=0.1.N dependency:unpack-dependencies \
    -DincludeTypes=zip -DoutputDirectory=/opt/webui/packs -DoverWriteReleases=true
```

Add `-Dwebui.release.repo=<url>` when your releases are not in the local default repository. Two details
the command depends on, both learned the hard way:

- `dependency:unpack -Dartifact=…` is **not** a substitute: that goal has no `remoteRepositories`
  parameter, so it would quietly ignore your repository;
- `-DoverWriteReleases=true` (this goal's spelling; `mdep.overWriteReleases` belongs to `unpack`) makes
  a re-run of the same version unpack again. Without it the plugin's markers skip it and, after the
  `rm -rf`, leave an empty directory.

The release runs exactly this command against every release before publishing
(`tools/release/pack-install-check.sh`).

**From npm.** The package `@soliscode/pack-<id>` has no importable code; its `dist/` is the install
directory:

```bash
rm -rf /opt/webui/packs/finance && mkdir -p /opt/webui/packs/finance
cp -R node_modules/@soliscode/pack-finance/dist/. /opt/webui/packs/finance/
```

**An application that uses a pack** cannot be the server's bundled document, which is validated at boot
against whatever is installed: ship it as a file, `--webui.metadata.bundled=file:/etc/myapp/app.json`,
beside the packs directory.

---

## Known gaps, so you can plan around them

| | issue |
|---|---|
| The SPI is not published anywhere | #208 |
| The threading rule is unenforced and partly incoherent | #207 / ADR-0036 |
| No Kafka UI server, so no distributed topology | #205 |
