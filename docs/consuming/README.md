# Using this framework from another project

For a team building a service that this framework provides an admin UI for. It assumes you will
**not** clone this repository — you consume its artifacts and read its contracts from your IDE.

Everything here was verified by doing it rather than by describing it. Where something does not work
yet, it says so rather than describing the intent.

---

## 1. Get the artifacts

There is **no published repository yet** (issue #208). Until there is, build once from a checkout and
install into your local repository:

```bash
mvn -P consumer-artifacts install -DskipTests
```

`buf` must be on your `PATH` — the protocol module generates protobuf sources at build time and does
not commit them.

The `consumer-artifacts` profile is the part that matters to you: it attaches **sources and javadoc
jars**. They are not attached by default, because every module would pay a javadoc run on every build
for value that is only realised elsewhere.

**Read the javadoc.** The contracts of this SPI live there, not in prose documents: what `stop()`
promises about in-flight callbacks, why `ScheduledHandle.cancel()` is non-interrupting, what a
refusal message may and may not say. With the javadoc jar attached your IDE shows all of it on hover.

Coordinates: `com.soliscode.webui:*:0.1.0-SNAPSHOT`. A BOM exists (`webui-bom`) but covers 13 of the
26 modules — `webui-plugin-host`, `webui-metadata`, `webui-command` and others are not in it, so pin
those yourself. **Do not inherit `webui-parent`**: a module outside this tree resolves a *stale*
parent from `~/.m2` and builds against it silently. Import the BOM instead.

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
it, and it is never the boundary. And return **one reason per kind of refusal**: a message that
distinguishes "you may not read that" from "that does not exist" tells a caller what exists where it
may not look.

### The packaging contract, which is enforced at load time

Four things, and a jar that misses any of them is refused:

- the manifest's `SolisCode-SPI-Version` must **equal** your `descriptor().spiVersion()` — equality,
  not compatibility, and they live in two files nothing relates;
- your SPI version must be **loadable on the host's**: same major, host minor ≥ yours;
- a `META-INF/services/com.soliscode.webui.datasource.spi.DataSourcePlugin` entry;
- a public no-arg constructor.

Plus: the SPI and `webui-common` are **shade-excluded** — you link the host's copy.

The template's packaging IT checks all of these against the built jar. Keep it. Writing this
framework's own filesystem plugin, an equivalent IT caught a missing services entry and a POM edit
that silently produced no jar at all.

### Run the TCK

Subclass `AbstractDataSourcePluginTck`. It pins what the host relies on and cannot check per call —
lifecycle idempotence, per-key listener ordering, error containment, and that nothing is delivered
after `stop()` returns.

## 4. Describe your UI

The admin UI is metadata-driven: tables, panels, views, params, actions and commands come from a JSON
**application definition**, not from code. The reference is
[`docs/design/system/07-metadata-schema.md`](../design/system/07-metadata-schema.md).

There is **no JSON schema** — validation is a hand-written validator, so your editor will not help
you. Publish a document and read the rejection message; they name the field and the rule.

## 5. Deploy your plugin

**Not yet possible without modifying this repo.** The monolith builds its plugin registry from a
hardcoded list and never calls `loadPlugins`, so there is no supported way to introduce an external
plugin. Issue **#206** wires a `webui.plugins.dir` and is designed and gate-approved but not built.

Until it lands, a plugin can be developed and tested against the SPI and the TCK — which is most of
the work — but not loaded into a running UI service.

---

## Known gaps, so you can plan around them

| | issue |
|---|---|
| The SPI is not published anywhere | #208 |
| The monolith cannot load an external plugin | #206 |
| The threading rule is unenforced and partly incoherent | #207 / ADR-0036 |
| No Kafka UI server, so no distributed topology | #205 |
| No JSON schema for the application definition | — |
