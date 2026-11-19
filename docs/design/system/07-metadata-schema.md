# 07 — Metadata Schema (Application Definition)

## Principles

- An **Application Definition** is a versioned JSON document fully describing one application:
  data sources, tables, virtual tables, panels (and the views they lay out), commands, menus,
  themes, settings, and role requirements. The client renders the app by interpreting it; the
  server uses the same document to authorize, instantiate sources/virtual tables, and route
  commands.
- Validated at **publish**, which is the authority: the Metadata Service rejects invalid or
  type-incoherent definitions (expression type-check, reference check, cycle check), with
  compatibility rules per `metadataVersion` (ADR-0015).
- Described by a published, **advisory** JSON Schema, `@soliscode/app-schema`'s
  `app-definition.schema.json` (ADR-0045 §S7, #277), for editor completion and hover. It is never
  stricter than publish: it checks only what publish closes at every metadata version (a pack view's
  `bind`, `config` and `settingDefaults`, a core view's `settingDefaults` keys, a setting default's
  type), and describes everything else. It is not version-aware. It covers the core view types only (no
  pack is built in, ADR-0046 D8); `soliscode-app-schema --pack <dir>` composes one for a deployment's
  installed packs, finance included. A document may name it in a top-level `"$schema"`, which publish ignores.
- Identifiers are namespaced strings (`watchlist.equities`); references are by id. Definitions
  are immutable per version; publishing creates a new version.

## Document structure

```json
{
  "metadataVersion": "1.1",
  "app": {
    "id": "market-app",
    "version": "1.4.0",
    "title": "Market App",
    "requiredRoles": ["trader", "viewer"]
  },
  "dataSources": [ ... ],
  "tables":      [ ... ],
  "panels":      [ ... ],
  "commands":    [ ... ],
  "actions":     [ ... ],
  "menus":       [ ... ],
  "chrome":      { ... },
  "dialogs":     { ... },
  "themes":      [ ... ],
  "defaultThemes": { "light": "...", "dark": "...", "density": "..." },
  "settings":    [ ... ],
  "sounds":      [ ... ],
  "contextTypes":[ ... ],
  "defaultWorkspace": { ... }   // 1.24: the first-run panels and links (ADR-0049)
}
```

## Data sources

A source instantiates a plugin with configuration. **There is no config-schema validation** — publish
checks only that a data source has an `id` and a `plugin`; an earlier version of this line claimed
otherwise, and nothing has ever implemented it. A wrong key is discovered by the plugin at start.

```json
{
  "id": "src.marketdata",
  "plugin": "soliscode.kafka-consumer",
  "adapterGroup": "md-adapters",
  "config": { "bootstrapServers": "${KAFKA_MD_BOOTSTRAP}", "groupId": "webui-md" },
  "inboundThrottle": { "maxUpdatesPerSecPerKey": 10, "coalesce": true }
}
```

`adapterGroup` assigns the source to an adapter-server group (static assignment, doc 04). A source
that a command targets **must** have one, since the command is routed to that group; publish refuses
it otherwise (#313, command-router.md §Validation). The monolith's plugin host runs only group `monolith`
(`MarketDataBackend.ADAPTER_GROUP`); a source in any other group, or none, publishes there and never
starts (#326). When the source's plugin is registered on this host, the reconciler warns on each
activation, naming the source, the plugin, its group (or none) and the host's group (#327); a source
whose plugin is absent is another host's and is skipped silently.
`${...}` placeholders resolve from server environment at instantiation — secrets never live in
metadata. An **unset** variable resolves to empty and the reconciler logs a warning naming the source,
the key and the variable: without it the plugin reports a missing option, which names the wrong cause.

Note the keys above are the Kafka consumer's real ones. An earlier version of this example used
`bootstrap`/`topic`/`format`, none of which the plugin reads — and `topic` belongs on the **table**, not
here: see `sourceOptions` under Tables. Publishing a changed `dataSources[]` **reconciles the running Plugin Host at runtime**
(ADR-0021, O7): an added source starts, a removed one drains and stops, and a config change
hot-patches the source for keys the plugin descriptor marks `patchable`, else restarts that one
source — no adapter restart, peers undisturbed.

## Tables

Source tables declare schema + origin; virtual tables declare an operator pipeline.

### `searchable` needs a text column (table views, metadataVersion 1.19)

Full search (tables.md T9) ORs a `contains` clause over the columns a table view marks `searchable`, and
`contains` is a text match — so the flag means nothing on a numeric, boolean or timestamp column. Since
#223 it also decides whether the framework's **Search** control is offered, so a table whose only
`searchable` column is an `int64` would advertise a search it cannot run.

**Text is `string` and `enum`** — the same pair the client treats as text when it builds the clause set,
deliberately: the client's own guard reads the DECLARED type, so publish and presentation cannot
disagree about which columns count.

**Refused only for a source table.** A virtual table's output schema is derived and belongs to pipeline
reconcile, the same split a column `format` already makes, so the flag is left alone there rather than
refused — failing closed would reject a search that works.

**Fenced because it makes a previously-valid document invalid.** A document with `searchable` on a
numeric column publishes today, and refusing it unconditionally would break it on upgrade. Below 1.19 the
client still declines to offer the control for such a column, so the behaviour is the same at every
version and 1.19 adds only the diagnostic.

### A `literal` param carries its `value` (source + virtual tables, metadataVersion 1.21)

ADR-0035 §6 says a `literal` param's value comes from **the table declaration**. Until 1.21 there was
nowhere for it to come from: no `value` member was parsed anywhere, so the declaration could not be
honoured — only two things could happen, and neither is what it says. Either the **client** supplied
the value (it was accepted exactly like a `client` param's, which is the constraint the document states
and the server did not enforce) or nothing supplied it and the table was read **unscoped**.

```json
{ "id": "dir", "type": "string", "provenance": "literal", "value": "/srv/data" }
```

- **A `literal` param must declare a `value`** from 1.21, and **only** a `literal` may: a `value` on a
  `client` or `principal` param is refused, being the "literal default" §6 names as a publish error.
- The value is validated against the param's declared **type**, and against its own `values`/`pattern`
  — a declaration that violates its own constraint would be injected and then rejected at every
  subscribe, which is a table nobody can read.
- It takes the **literal** kind rule, not the looser `values`-entry rule: an `int64` value is `4821`,
  not `"4821"`, and a `decimal` takes the string form (`"1.50"`) because JSON parsing a number loses
  the scale. The two rules differ only because applying the strict one to `values` entries would have
  been an unversioned tightening of documents that already published; a new member carries no such debt.
- At subscribe the value is **injected** from the declaration, whether or not the param is `required`,
  and a client that sends one is **refused**. That refusal is *not* version-gated: fencing it would
  preserve the hole for every older document indefinitely.

Fenced at 1.21 because it is a new member and a new refusal. A `literal` param declared below the fence
carries no value, so nothing fills it — unchanged, and still unusable, which is what the fence means.

**And a view may not scope a column whose param the client cannot supply** — `literal` or `principal`.
Nothing refused that before, so such a document published cleanly and then failed *every* scoped
subscribe: the client does not see provenance, so it sends the value as a source param and the resolver
rejects it. Refused at publish from 1.21, which is where §6 says this belongs — "publish errors rather
than runtime ones, because the document says statically that they are wrong". Fenced for the one reason
a publish refusal always is here: for a bundled document it is not an error, it is a server that will
not boot.

### A view column may be declared `hidden` (table views, metadataVersion 1.20)

`"hidden": true` on a table view's column means **available but off**: the column is part of the view,
the column chooser lists it, and the user can turn it on — it simply is not shown until they do. It is
the declarative half of the chooser (tables.md T11, ADR-0042), and what makes a wide table shippable
with a sane default screen: ten columns declared, four on by default, the other six one click away.

**It is a DEFAULT, not a state.** A user's own show/hide is an override recorded per column, so a
column the author declared `hidden` and the user turned on stays on across a remount, and one left
untouched follows the declaration if a later publish changes it.

**A view may not declare every column `hidden`.** The result is a table with no columns at all, whose
chooser is the only way back and which looks exactly like a broken panel. Refused at publish from 1.20.
A view that declares **no** `columns` array is untouched: that is the "take the live schema" case, not
an all-hidden one.

The count is over refs the **table actually declares**, because the client drops a configured ref that
is not in the live schema — otherwise a stale ref beside a hidden one passes the check and then renders
nothing. For the same reason a column list that has gone *entirely* stale is **not** refused: nothing
resolves, so the client falls back to the whole schema and every column shows. A virtual table is left
alone, like `searchable`, its output schema being pipeline reconcile's business.

**Fenced because it is a new field, so an older server would reject the document outright** — the
client's reader is gated to match, and below 1.20 the flag is ignored rather than honoured. Honouring
it below the fence would mean a document that hides columns on a new client and shows them on an old
one.

### `sourceOptions` (source tables, metadataVersion 1.18)

Optional per-table options the source's plugin reads — a string → string map. The two bundled plugins
that use it **refuse a table without theirs**:

| plugin | key | value |
|---|---|---|
| `soliscode.kafka-consumer` | `topic` | the compacted topic backing this table |
| `soliscode.sql` | `query` | the statement whose rows are this table |

```json
{ "id": "table.book", "type": "source", "source": "src.md", "key": ["sym"],
  "sourceOptions": { "topic": "market.${VENUE_ID}.state.book" },
  "columns": [ { "id": "sym", "type": "string" } ] }
```

Four things worth knowing, because each is a rule rather than a convention:

- **`${...}` resolves from the server environment**, as `dataSources[].config` does, so one definition
  serves every environment. An **unset** variable resolves to empty and the reconciler warns, naming the
  table, the key and the variable — the plugin would otherwise report a missing option, which names the
  wrong cause.
- **Values must be JSON strings.** `{ "maxPollRecords": 500 }` is a publish **error**, not a coercion to
  `"500"`. This is deliberately stricter than `dataSources[].config`, which does coerce and gets no
  publish validation at all: a plugin reads these by key, and a silently reshaped value surfaces much
  later as a plugin failure.
- **Source tables only.** A virtual table has no plugin, so the field is refused there rather than
  ignored.
- **Changing it restarts the source**, dropping its open subscriptions — the table set is compared as a
  whole, and a table change restarts rather than hot-patches.

It is fenced at 1.18 although it is optional and server-only, and the reason is the failure being
avoided: an N−1 server would otherwise accept the document, ignore the field, and leave every Kafka or
SQL table unsubscribable for its users. Refusing at activation is the louder half of that choice. A
document already carrying `sourceOptions` at ≤1.17 publishes clean today and is ignored; after the fence
it is refused, so bump to 1.18 when you adopt it.

**`sourceOptions` never reaches a client.** It is stripped from every delivered definition regardless of
roles — the client reads it nowhere, and for the SQL plugin the value is the operator's statement.

**A note for whoever builds the RBAC publish API.** `${...}` expansion in `sourceOptions` and in
`dataSources[].config` lets a definition's author read any environment variable the server process holds.
And because `sourceOptions["query"]` is executed unaltered as the configured JDBC user, with its rows
delivered to entitled viewers, the publish role is an arbitrary-read capability against the source
database. So: the publish role must be an operator role, or expansion must be restricted to an
allow-listed prefix — and the JDBC credential should be least-privilege regardless.

```json
{
  "id": "table.quotes",
  "type": "source",
  "source": "src.marketdata",
  "key": ["symbol"],
  "columns": [
    { "id": "symbol",  "type": "string" },
    { "id": "bid",     "type": "decimal" },
    { "id": "ask",     "type": "decimal" },
    { "id": "last",    "type": "decimal" },
    { "id": "volume",  "type": "int64" },
    { "id": "updated", "type": "timestamp" }
  ],
  "requiredRoles": ["viewer"]
}
```

```json
{
  "id": "table.position-summary",
  "type": "virtual",
  "key": ["account", "symbol"],
  "pipeline": [
    { "op": "filter",  "input": "table.positions", "expr": "qty != 0" },
    { "op": "join",    "right": "table.quotes", "on": { "symbol": "symbol" },
      "select": { "last": "last" } },
    { "op": "derive",  "columns": [
        { "id": "mktValue", "type": "decimal", "expr": "qty * last" } ] },
    { "op": "aggregate", "groupBy": ["account", "symbol"],
      "aggregates": [
        { "id": "qty", "fn": "sum", "of": "qty" },
        { "id": "mktValue", "fn": "sum", "of": "mktValue" } ] }
  ],
  "requiredRoles": ["trader"]
}
```

An `aggregate` stage's `fn` is one of **`sum`, `count`, `avg`, `min`, `max`, `last`** (doc 06;
mechanics in components/backend/view-engine.md §Indexed aggregates). `count` takes no `of`; the
rest aggregate the named `of` column. **`by` is accepted only with `last`**
(`{ "id": "percent", "fn": "last", "of": "percent", "by": "sampleTime" }`): with it, the group's
value comes from the member with the greatest `by`; without it, from the most recently updated
member — which is **unspecified across a reseed**, so a value that must survive a republish names
`by`. Rules for `by`: it must be a column in scope at that stage (the same requirement `of`
carries), of any orderable carrier — `timestamp` is the expected case; `by == of` is legal (it
degenerates to `max`); `by` on a `groupBy` column is legal but degenerate (every member ties, so
the sequence stamp decides); and `by` with any other `fn` is an error, never ignored.

`sum`/`avg` still require a NUMERIC `of`, but `min`/`max`/`last` do not — they pass the value
through unchanged, so the output column's type is the `of` column's own type (a `last` of a string
or a `timestamp` is legal).

The `min`/`max`/`last` functions are new in **metadataVersion 1.6**, enforced in two places by
design: the **publish** validator owns what it can see without a schema — the `fn` allow-list, the
version fence, and the `by`-only-with-`last` shape — producing a precise metadata error, while
column existence and type stay at pipeline **reconcile**, where the in-force stage schema lives.
That split also closes a pre-existing gap: an unknown `fn` currently fails at reconcile rather than
at publish. The client never evaluates a pipeline and never reads `fn`, so it is unaffected and
**no cross-language fixture is owed** — the behaviour exists in Java only.

A `union` head names its inputs as an **array** (`{"op":"union","inputs":[...]}`) rather than the
scalar `input`/`right` every other operator uses — which is how it fell out of both publish checks at
once (#138): the operator allow-list omitted it, so a union pipeline the engine implements and the
reconcile parser accepts could not be published at all, and the unknown-table ref check never looked
at `inputs`, so a typo'd member would have published clean and failed at reconcile. Both are closed.
Cycle detection reads the same reference set, so a cycle carried through `inputs[]` is a publish
error like any other. The remaining split is deliberate and follows the 1.6 rule above: publish
decides what a document may SAY (the op, the table refs, the cycle), reconcile decides what it can
MEAN — a union whose inputs are schema-aligned but keyed differently is a reconcile rejection. Not
because the validator cannot see per-table keys (it can — the declared `key[]` is right there), but
because deciding a union's alignment needs each input's RESOLVED output key, which only exists once
the pipelines are compiled in dependency order.

Expressions use CEL; the publish-time type-checker verifies them against column types. Virtual
tables can reference other virtual tables (DAG; cycles rejected). Operator logic beyond the closed
declarative set (doc 06) is a hot-loaded plugin stage — `{ "op": "plugin", "plugin": "<id>",
"config": { ... } }` binding a `TRANSFORM`-capability plugin (ADR-0021, Phase 3) — not a new
declarative operator.

## Panels and views

A **panel** is a dockable unit of the workspace (a Dockview tab/window). A panel lays out one or
more **views**; the application controls that arrangement, while the user docks and resizes
*panels* but cannot rearrange the views *within* a panel. A panel may declare optional `icon`
(icon-registry token or safe `{asset}` ref — a same-origin relative path, ADR-0026) and
`description` — shown by the panel-catalog
dialog (ADR-0022); absent, the catalog shows the title alone. A **view** binds one view type to a table/command set with configuration and contributed settings: a
core type (`table | chart | form | record`, from 1.32 `kpi`, and from 1.33 `markdown`), or, from 1.22, a **pack view type** `<packId>.<name>` that an
installed panel pack declares (ADR-0045; see *Pack view types* below). `custom` and `editor` are withdrawn
(#273): no client renders either, so publish refuses them. A **`record`** view (1.11, ADR-0033)
renders ONE row of its bound table as label/value pairs, scoped by its declared `params` — see
*View parameters* below. A `custom` view names a registered
component; it may instead carry `bundle: { url, contractVersion, hosting }` (content-hashed `url`;
`hosting` `self`/`proxied` same-origin by default or `external` opt-in) to load that component at
runtime by direct dynamic `import()` (ADR-0021, Phase 3) — absent a bundle, `custom` resolves from
the compiled-in registry. *(Superseded by ADR-0045: the `custom`/`bundle` naming is withdrawn and a
non-core panel is a pack view type; hot loading returns in Phase 3 as a pack type with a runtime source.)*

A single-view panel uses the `view` shorthand:

```json
{
  "id": "panel.watchlist",
  "title": "Watchlist",
  "requiredRoles": ["viewer"],
  "view": {
    "type": "table",
    "table": "table.quotes",
    "config": {
      "columns": [
        { "ref": "symbol", "pinned": "left" },
        { "ref": "bid", "format": "#,##0.00", "flashOnChange": true },
        { "ref": "ask", "format": "#,##0.00", "flashOnChange": true },
        { "ref": "last", "format": "#,##0.00", "flashOnChange": true },
        { "ref": "volume", "format": "#,##0" },
        { "ref": "exchange", "hidden": true }
      ],
      "columnGroups": [ { "title": "Quote", "children": ["bid", "ask", "last"] } ],
      "defaultSort": [ { "column": "symbol", "dir": "asc" } ],
      "userFilter": true, "search": true,
      "editable": [],
      "updateCadenceMs": 100
    },
    "settings": [
      { "id": "flashDurationMs", "type": "integer", "default": 400,
        "minimum": 0, "maximum": 2000, "title": "Flash duration (ms)",
        "scopes": ["panel", "global"] }
    ]
  }
}
```

A multi-view panel declares a `layout` instead — a **split tree** of rows/columns with relative
sizes. Each `children` entry carries a `size` (a flex weight) and is either a leaf (a `view`) or a
nested split (its own `direction` + `children`). The application owns this arrangement; the user
cannot change it.

```json
{
  "id": "panel.trade",
  "title": "Trade",
  "layout": {
    "direction": "column",
    "children": [
      { "size": 3, "view": { "id": "quotes", "title": "Quotes", "type": "table", "table": "table.quotes",
                             "config": { "...": "table view config" } } },
      { "size": 2, "view": { "id": "order", "title": "Order", "type": "form", "command": "cmd.submit-order" } }
    ]
  }
}
```

A panel declares **exactly one** of `view` (single-view shorthand) or `layout` (a split tree);
publishing rejects a panel with neither or both. View ids are unique within their panel (defaulted
to `view0`, `view1`, … in document order when omitted, and validated for uniqueness at publish
time) and address per-view workspace state as `"<panelId>/<viewId>"`.

A leaf view's optional `title` is that region's **caption** in a multi-view panel
(layout-and-windowing.md T15–T20): the client captions each declared-title leaf and names the
region for assistive tech. It is display text — free-form, but **absent or `null` means
undeclared, and any other value must be textual and non-blank**, publish-rejected otherwise (the
`requireString` predicate panel and command titles already carry, applied only when the field is
present — absence is legal here, emptiness is not; `null` follows the validator's established
"absent or null ⇒ omitted" convention for optional fields). It is ignored for a
single-view panel, whose tab shows the panel title. Omitting it leaves that region uncaptioned;
the view `id` is never shown to the user. The client stays lenient per ADR-0015 — a blank or
non-string title that reached it anyway parses as *undeclared* (no caption) rather than an empty
band — and `metadata/vectors/panels/` pins that accept/reject pair.

There is **no `metadataVersion` bump and no version gate** for this. The *rendering* is a pure
client change — the field already existed and already parsed, so a document behaves identically
across minors — but the *validation above tightens un-gated*, the #72/#73 precedent: a published
document carrying a blank or non-string leaf title validates today and must be corrected before
its next publish. Two consequences worth stating plainly: that migration, and the fact that an app
already setting leaf titles in a multi-view panel for other reasons will see captions appear on
client upgrade — intended, since that is the field's documented meaning.

`requiredRoles` is declared at the **panel** level — it gates whether the panel appears in menus
and opens. A panel's individual views are not separately role-gated in metadata; server-side
authorization is still enforced per each bound table's or command's own `requiredRoles` at
subscribe/command time, so a user may open a panel yet receive an `UNAUTHORIZED` subscribe reject
for a view whose table they lack.

A panel may also declare `intents` — a list of intent names it handles (FDC3 `listensFor`, #69). An
action with an `intent` target raises the intent, and the in-app resolver opens the handling panel (or
disambiguates when several handle it); the server rejects an `intent` target no panel's `intents` covers.

Hierarchical example (order blotter): `"hierarchy": { "parentKey": "parentOrderId" }` in a table
view's config enables tree display over a self-referencing key. A tree takes no scope, so a
hierarchy view may not be scoped by params (§View parameters, 1.27). From 1.28 publish refuses a
`parentKey` (a non-empty string, matched exactly: no trimming or case folding) that names no column
of the bound **source** table, since SUBSCRIBE refuses it with INVALID_HIERARCHY *"unknown hierarchy
parent_key column"* (#325); `key` is not a column. A virtual table's columns are derived by pipeline
reconcile, so its `parentKey` is not checked at publish, only at SUBSCRIBE. Below 1.28 the document
publishes and the panel shows the refusal; the client keeps the hierarchy at every version. Chart view config names the chart
type, series→column bindings, and history depth; the known chart types are pinned cross-language
by `metadata/vectors/charts` (features/charts.md T2). `chartType: "candlestick"`, and a series' `ohlc` or
`volume` binding, are refused at every version since #274 with *"moved to the finance pack: use type
finance.candlestick"* (ADR-0045 D9, a stated pre-1.0 exception to ADR-0015); the client shows its
unsupported-chart placeholder with the same pointer. A `gauge` chart (metadataVersion 1.3+,
features/charts/gauge.md T16) binds `gauge: { keyValue, column, min?, max?, unit? }` INSTEAD of
`xAxis`/`series` — the value of `column` on the row whose single declared key column equals
`keyValue` (the key column's value, not a RecordKey; tables without exactly one declared key entry
are rejected for gauge; `min < max`, defaulting 0/100).

A chart view may also declare **`titlePosition`** (`"top" | "bottom"`, default `bottom`,
**metadataVersion 1.5+**, gauge.md T19): where a view type that draws the region's NAME itself puts
it. It sits at chart-config top level beside `legendPosition`, NOT inside a type's binding block —
it is presentation, and the next self-labelling type reuses it rather than re-declaring it. The
name itself is the view's declared `title` (#131), never a string declared here: one name per
region, one place to set it. Today only `gauge` honors it; a rejected value fails publish while the
client, lenient per ADR-0015, falls back to `bottom`; the interpreter always materializes it (the
`legendPosition` convention). Declaring it where nothing draws a name is legal but inert — the
mirror of `legendPosition`, which gauge and pie validate but ignore (they have no legend band). A `pie` chart
(metadataVersion 1.4+, features/charts/pie.md T18) binds
`pie: { category, value, limit? }` INSTEAD of `xAxis`/`series` — rows-as-slices, top-N by the
numeric `value` column via the server-sorted subscription window (`limit` 1..50, default 10).
From 1.30 a pie or gauge refuses `xAxis`, `series`, `seriesKey`, `seriesCap`, `historyDepth` and
`maxPoints` (doc 16 G2, #348); below 1.30 they stay accepted and ignored.
From **metadataVersion 1.30** (#280): a `scatter` chart (features/charts/scatter.md T28) keeps the
cartesian `xAxis`/`series` and adds an optional `scatter: { label?, limit? }` (rows-as-points; `label` a
column of any type but `bytes`, `limit` 1..1000, default 1000); it refuses `seriesKey`, `xAxis.range`,
`xAxis.ranges`, `series[].stack` and a `category` x. A `histogram` chart (features/charts/histogram.md
T29) binds `histogram: { column, bins?, min?, max?, limit? }` INSTEAD of `xAxis`/`series` (numeric
`column`; `bins` 1..100, default 20; `min`/`max` JSON numbers, both or neither, `min < max`; `limit`
1..1000, default 1000), refusing `xAxis`, `series`, `seriesKey` and unknown keys in its block. A
`line`/`area`/`bar` series may declare `stack` (a non-empty string; members of one group share a y
axis) and a `line`/`area`/`bar`/`scatter` series `yAxis: "left" | "right"`, with optional axis names in
`yAxes: { left?: { name? }, right?: { name? } }` (no unknown keys; `right` only when a series is on the
right; neither on `gauge`, `pie` or `histogram`) — features/charts/line-bar-area.md T26/T27. Scatter
also refuses `seriesCap`, `historyDepth`, `maxPoints` and unknown `scatter` keys; histogram refuses
`seriesCap`, `historyDepth`, `maxPoints` and `yAxes` too (doc 16 G2: no new option accepted and
ignored; `legendPosition` and `titlePosition` stay legal but inert on types that draw no legend or name,
the existing rule above).
Below 1.30 every one of these is refused (*"requires metadataVersion 1.30+"*), the precedent for a new
chart field (`titlePosition` 1.5, `xAxis.range` 1.7); no bundled or example document below 1.30
carries `stack`, `yAxis` or `yAxes` (`git grep`; the charts vectors carry them at 1.29 only to pin the
fence), so the refusal stops nothing from booting. The client honors
each only from 1.30.
From **metadataVersion 1.31** (#126): a `heatmap` chart (features/charts/heatmap.md T31) binds
`heatmap: { x, y, value, min?, max?, limit? }` INSTEAD of `xAxis`/`series` — rows-as-cells over a row
window sorted by `x` descending. `x` and `y` are columns of any type but `bytes`, `value` numeric;
`min`/`max` follow the histogram's rule (numbers, both or neither, `min < max`, finite width); `limit`
1..1000, default 1000. It refuses `xAxis`, `series`, `seriesKey`, `seriesCap`, `historyDepth`,
`maxPoints`, `yAxes` and unknown keys in its block, and is refused below 1.31 (*"requires metadataVersion
1.31+"*); the client honors the block only from 1.31.
A form view's config (or a top-level `command`) references a command and lays out its
parameters. The command is **required** (#287): publish reads `config.command`, falling back to the
top-level `command` when that is absent, `null` or empty (the order the client reads them), and refuses
a form view where both are missing or empty — such a view publishes nothing the client can render (it
shows a "references an unknown command" placeholder), the same reason `custom`/`editor` were withdrawn
(ADR-0045 D2). Only a string names a command: the client reads any other value as none, so publish
refuses a non-string, non-null `command` at either key rather than read it differently. Both rules are
un-gated tightenings on the #72/#73 precedent (every bundled and every known consumer document already
complies), and belong before the first public release, after which such a change would need a version.
`metadata/vectors/panels/` pins the refusals and which command each side reads, including which key
wins. **Only a form view has a command** (#290): neither side reads `command` (at either key) on any
other view type, so it is neither checked nor refused there, and a pack view type may declare an option
named `command` (`metadata/vectors/packs/views.json`). Before #290 both sides read it on every view
type, and publish refused such an option's value as an unknown command.

**Form view config (1.34, ADR-0055 D5–D7).** Three keys, each refused below 1.34:

- `config.layout`: `{ "sections": [{ "title"?, "columns"? (1..4, default 1), "fields": [param ids] }] }`.
  Every param of the command is placed exactly once; an unknown key, an unknown or repeated id, or a
  param left out is refused. Absent: one column, declaration order.
- `config.onSuccess`: `keep` (default) | `reset` | `close` (closes the panel; refused on a form that is
  not its panel's only view).
- **Editing a row**: `table`, view `params` and `config.load` together, or none of them. `table` and
  `params` follow the record view's one-row rules (§View parameters). `load` maps a param of the
  command to a column of the table of the same type (an `enum` param may take a `string` column; a
  `list` param takes none; not checked on a virtual table). `load` maps every key column, and a param
  loaded from a key column must be `required: true` with no `visibleWhen` or `requiredWhen`. A param loaded from a key column takes the
  view param's exact value and is read-only. The form loads the row once per scope (and again after its
  own successful result, following the row until the next edit), shows a notice with Reload when a
  mapped value it does not match changes, disables submit while the row is deleted, and remounts on a re-scope; a change to `table`/`params`/`load` is a breaking update. `metadata/vectors/view-params/form-views.json` pins the refusals and,
  in its `client` half, the client's lenient read (ADR-0055 D10).

### `defaultWorkspace` and `chrome.eventLog` (1.24, ADR-0049)

**`defaultWorkspace`** is what a user's FIRST RUN of the app opens: when their saved workspace for the
app (`<appId>:default`) is missing, or present with no document body, in the window that won the
main-window claim, while its layout is still empty. A saved document with an empty layout, one that does not parse, one whose layout
fails to restore, and a workspace load that fails (a timeout) are not a first run: none of them seeds
anything.

```json
"defaultWorkspace": {
  "panels": ["panel.watchlist", "panel.price-chart", "panel.blotter", "panel.order"],
  "links": { "panel.price-chart": ["panel.watchlist"], "panel.blotter": ["panel.watchlist"] }
}
```

- **`panels`**: opened in order. The first is the anchor, the second goes right of it, and the rest go
  below the panel two before.
- **`links`**: ADR-0031 direct links, `{ sink: [source, …] }`, seeded between panels that opened. Seeding
  is not audited.
- A saved workspace document, even one holding an empty layout, always wins. The seed runs with
  autosave suppressed, so it is meant to be saved on the user's first change (intent, not pinned by a
  test). One window, fixed placement; "Reset to default", geometry and several
  windows are future work (ADR-0049 D5).

Below 1.24 both keys are IGNORED (they always were), by the validator and the client.

**Publish refuses** (1.24+):
- `defaultWorkspace` that is not an object, or a key other than `panels` and `links`;
- `panels` that is not an array of strings; an entry that is not a declared panel; a duplicate; more
  than 16 entries;
- `links` that is not an object whose values are arrays of strings;
- a link whose sink or source is not in `panels`, a self link, or a duplicate source;
- a pair whose declared `linking` could carry nothing: the source's `emits` types and the sink's
  `consumes` types do not intersect.

`MetadataFilter` drops the entries naming a panel the session cannot see.

**`chrome.eventLog`** gives the app the framework's panel-event log, as a catalog entry (ADR-0032 §5):
`"chrome": { "eventLog": {} }`, optionally `{ "requiredRoles": ["support"] }`.
- Absent means no event log.
- `defaultWorkspace.panels` cannot name the log (`chrome.event-log` is not an app panel, so it is an
  unknown panel there): the log never opens on a first run, only from the catalog.
- Publish refuses `chrome.eventLog` when the app also declares its own panel `chrome.event-log`, which
  would shadow the log. A document with such a panel and no `chrome.eventLog` is unaffected.
- `MetadataFilter` removes it for a session whose roles miss a non-empty `requiredRoles`.
- Publish refuses a non-object, an unknown key, or a `requiredRoles` the panel rule refuses (the
  same check as a panel's `requiredRoles`: an array of role strings) (1.24+).

### Declared core view types: `kpi` (1.32), `markdown` (1.33) (ADR-0052)

A **declared core type** is a core view type with a pack-style declaration: unqualified, compiled into
the framework, and written with `bind` and `config` exactly like a pack view, under the same publish
rules (below). Beyond those, a declared core view refuses `commands`, `settingDefaults` (it consumes no
setting), a `linking.emits` rule (it reports no selection) and `onUnlink: "keep"`. The first is the KPI tile, `kpi` (features/kpi-tile.md), from
1.32 (*"view type 'kpi' requires metadataVersion 1.32+"* below it):

```json
"view": { "type": "kpi", "table": "account-summary",
          "bind": { "value": "equity", "reference": "openingEquity" },
          "config": { "label": "Equity", "prefix": "$", "decimals": 2, "change": "both" } }
```

The second is the Markdown or text panel, `markdown` (features/markdown-panel.md), from 1.33 (*"view
type 'markdown' requires metadataVersion 1.33+"* below it). Its content is a bound string column, so
the server streams the Markdown but never validates it; publish checks the binding and `format` only:

```json
"view": { "type": "markdown", "table": "process-notes", "bind": { "content": "notes" } }
```

### Pack view types, `bind`, `settingDefaults` (1.22, ADR-0045)

A pack view names its type, its table, a `bind` of slot → column, its `config` (the pack's options) and
optionally `settingDefaults`. The pack's declaration (its `pack.json`) says which slots exist and which
column types each accepts, which options exist with their bounds and defaults, and which settings the
type consumes. Publish checks every one of those against the installed declaration and the bound table
(source columns, or a virtual table's compiled schema) and refuses, naming the slot, option or setting:

```json
"view": { "type": "finance.candlestick", "table": "ohlc-bars",
          "bind": { "time": "barStart", "open": "o", "high": "h", "low": "l", "close": "c" },
          "config": { "historyDepth": 1000 },
          "settingDefaults": { "finance.candlestick.upColor": "#1a9850" },
          "linking": { "consumes": [ { "type": "fdc3.instrument", "reaction": "resubscribe",
                                       "fields": { "symbol": "id.ticker" } } ] } }
```

- A pack view may not declare `params` in this release; linking re-scopes it, as it does a chart.
- `bind` is for declared types only (pack types, and declared core types such as `kpi`); any other core type binds through its own config.
- `settingDefaults` is allowed on **any** view: each key must be a setting the view type consumes (a
  core type's from `metadata/vectors/view-types/consumed-settings.json`, declared in `settings[]`; a pack
  type's from its declaration) and its value must satisfy that declaration. It replaces the declaration's
  default for that **panel**, beneath every scope a user can set. Two views in one panel giving different
  defaults for the same setting are refused.
- An app setting may not be declared in an installed pack's namespace (`<packId>.*`).
- The client stays lenient (ADR-0015): what cannot work is shown in the panel as a problem naming the
  slot and column, never a blank panel; the live columns are re-checked on every SUBSCRIBED.

Pinned by `metadata/vectors/packs/` (declarations and views) and `metadata/vectors/view-types/`, run by
both languages.

### Pack view `commands` (1.23, ADR-0048)

A pack view type may declare command INTENTS (for example the depth ladder's `buy` and `sell`, each
with `symbol`, `price` and `quantity`). A pack view maps each intent it wants to one of the
application's `commands[]`, binding every REQUIRED command param (an optional one may be omitted)
with an action expression over the one root
`intent`:

```json
"commands": {
  "buy": { "command": "cmd.limitOrder",
           "bind": { "symbol": "intent.symbol", "price": "intent.price", "qty": "intent.quantity",
                     "side": "'BUY'" } }
}
```

**Publish refuses:**
- `commands` on a core view, or below 1.23;
- `commands` that is not an object, or an entry that is not exactly `{ command, bind }`;
- a key that is not a declared intent;
- an unknown command;
- a `bind` that is not an object, a bind key that is not a param of the command, or a bind value that
  is not a string that parses;
- a bind that reads anything but `intent.<declared param>`;
- a REQUIRED command param left unbound (an optional one may be bound or left out).

**Other rules:**
- An unmapped intent is unavailable to the panel.
- A mapping to a command the session's roles do not satisfy is filtered out per session, as a
  command action is.
- The server's per-command role and param checks apply to every send, as for a form.
- This is `commands` (plural, a view key), unrelated to a form's `command` (#290).

### Panel linking (per view)

A view declares how it participates in context channels (ADR-0016,
[../features/panel-linking.md](../features/panel-linking.md)) via a `linking` block: what it
**emits** on selection and how it **consumes** incoming context. Omit the block and the view never
links. Context types are FDC3 (`fdc3.*`) or app-defined (`org.soliscode.*`). **`chrome.` is reserved
for the framework** (ADR-0032) and is rejected in `contextTypes[]` at publish — one enforcement
point, because a type an app cannot declare is a type it cannot bind: the rule below already refuses
any `emits`/`consumes` type that is neither `fdc3.*` nor declared. The reservation is deliberately
not an `fdc3.` prefix, which would short-circuit that check and bypass it entirely.

```json
"linking": {
  "emits": [
    { "trigger": "selection", "type": "fdc3.instrument",
      "fields": { "id.ticker": "symbol" } }          // context-path <- table column
  ],
  "consumes": [
    { "type": "fdc3.instrument", "reaction": "resubscribe", "fields": { "symbol": "id.ticker" } },
    { "type": "fdc3.instrument", "reaction": "highlight",    "fields": { "symbol": "id.ticker" } }
  ]
}
```

**`onUnlink`** (1.25, [ADR-0050](../decisions/adr-0050-kept-link-context.md)): on a `resubscribe`
consume rule of a `chart` or pack view, what cutting the panel's last source of that type does. `"clear"` (the default)
withdraws the overlay and restores the panel's own view; `"keep"` goes on showing the scope the
overlay last showed, and persists it with the workspace. **Publish refuses** (1.25+) a value other
than those two (`"clear"` is accepted on any `resubscribe` rule); `onUnlink` on any other reaction (`filter`, `highlight`, `parameter`) or on an `emits`
rule; `"keep"` on any other view type (a table ANDs the overlay invisibly into its own filter); and
`keep` rules beyond ADR-0050's limits (8 distinct paths per type, each at most 128 bytes, 4 types per
view, 16 views per panel). Below 1.25 the key is ignored by the
validator and the client. A kept rule's values (the strings at its context paths) are stored in the
user's workspace: declare `keep` only on a rule whose paths carry nothing secret.

### View parameters (1.11 record views, 1.15 table views; ADR-0033, ADR-0035)

A **`record`** view, and from **1.15** a **`table`** view, declares `params`: named state that scopes
its subscription. Each param names a column on the view's own bound table; its value scopes the
subscription to `<column> = <value>`.

```jsonc
{
  "id": "detail",
  "type": "record",
  "table": "processes",
  "params": { "pid": { "scopes": "pid" } },
  "linking": {
    "consumes": [
      { "type": "org.soliscode.process", "reaction": "parameter", "fields": { "pid": "id.pid" } }
    ]
  }
}
```

`params` is an object keyed by param name, valid on a **`record`** view (1.11), a **`table`** view
(1.15) and, with `table` and `config.load`, a **`form`** view that edits one row (1.34, ADR-0055 D7,
under the record view's rules below), and refused on every other view type. A param whose column is a **source param** of the table
(1.14, below) travels as a `Subscribe.params` entry, since it says which data exists; any other param
travels as a filter clause on the same SUBSCRIBE. Either way the join is on the COLUMN, never on the
name.

**A table view's params (1.15)** make a master-detail list a scoped subscription: the agents of the
selected run, scoped by `runId`, rather than every run's agents served in full and narrowed by a
`filter` link in the client.

```jsonc
{
  "id": "agents",
  "type": "table",
  "table": "agents",
  "params": { "run": { "scopes": "runId" } },
  "linking": {
    "consumes": [
      { "type": "org.example.run", "reaction": "parameter", "fields": { "run": "id.runId" } }
    ]
  },
  "config": { "userFilter": true, "search": true, "...": "table view config" }
}
```

- **Publish rules.** Each param `scopes` a column of the bound table (not checked for a virtual
  table, whose columns are reconcile's to know), and no two scope the same column. Unlike a record
  view, the params need not cover the key: a list scoped to one run leaves the agent column free. A
  `required` source param that a view can supply (not a `principal` one, whose value is the
  session's) must be scoped by a view param, otherwise the view is UNSET forever. From 1.21, no view
  param may scope a `literal` or `principal` param's column (ADR-0035 §6). The
  `filter`/`resubscribe` rule below applies too; `highlight` is allowed.
- **Not a hierarchy.** A tree view takes no scope: its membership is its parent/child closure, not
  a predicate. A table view is a tree when `config.hierarchy.parentKey` is a non-empty **string**
  (not trimmed; any other value names no tree on either side). Such a view may not declare `params`,
  and its bound table may not declare `params` (1.14 source, 1.17 virtual, of any provenance),
  because the server refuses both at SUBSCRIBE: a filter clause with *"filter is not supported with a
  hierarchy view"*, and a table that declares params with *"a table that declares params cannot be
  subscribed as a hierarchy view"*, whether or not the view supplies any. **Publish refuses either
  from 1.27** (#324). A hierarchy over a table with a `required` param also gets the required-param
  error above; both are reported, and binding a table without params clears both. Below 1.27 the
  document still publishes and the panel shows the SUBSCRIBE refusal; the fence is there because a
  new refusal stops a bundled document from booting. A client holding a 1.27+ table view that is a
  tree and has view params **or** a table with params drops the **hierarchy**, never the params, and
  logs a warning: the view becomes an ordinary scoped table (flat, with its user filter, search and
  link filters back). That is a narrower read than the document asked for, whereas dropping the
  params would serve every scope at once, the read the params exist to prevent.
- **Composition (ADR-0033 §5).** The param scope is the view's **base scope**. The user filter ANDs
  onto it and the search box's `contains` match ORs across the searchable columns *within* it.
  Neither can widen past it: clearing the filter, or a rejected filter update rolling back, falls
  back to the base scope, never to an empty filter. The base is not written into `viewState` as the
  user's filter; it is re-derived from the params on every mount.
- **Persistence.** The params and the grid's own state (sort, filter, search, column layout) are
  one `viewState` entry, written as a merge: a sort keeps the persisted params, and a re-scope keeps
  the sort and layout, which the remounted grid restores on the new scope.
- **Re-scoping.** A new param value (a new selection in a linked panel) **remounts** the table on
  the new scope: the old subscription closes and a fresh SUBSCRIBE opens, so selection, scroll and
  pending edits never point at another scope's rows (ADR-0035 §4). Re-delivering the same value is a
  no-op.
- **A control (#323).** A table view's param may declare the same `control` a record view's does
  (below), and it renders the same way: in the view toolbar strip, writing the one param slot a
  `parameter` reaction writes, so a pick re-scopes the list exactly as a link does and an incoming
  link moves the dropdown. The control sits outside the scoped grid, so a re-scope remounts the grid
  and not the control. **Publish checks it from 1.26** with the record view's rules (`kind` is
  `dropdown`; `from` is an object; `from.table` is a declared **source** table; `value`, `label` and
  `orderBy.column` are columns of it; `direction` is `asc` or `desc`; `limit` is an integer in
  1..1000). Below 1.26 the control renders but publish does not check it. The client drops a
  structurally malformed one, leaving the param link-driven. Of a well-formed one: a `from.table`
  the server refuses shows "list unavailable"; an unknown `value` column offers an empty list; an
  unknown `label` column labels each choice by its value; an unknown `orderBy.column` offers the
  first `limit` rows by key rather than by the authored order. The fence is there because a new
  refusal stops a bundled document from booting.

Record-view publish rules, all of which exist to make "a record view shows exactly ONE row" true by
construction rather than by hope — a scope on a non-key column can legitimately match many, and a
view that rendered the first of them would be a wrong answer that looks like a right one:

- the bound table declares a **non-empty** key (otherwise the coverage rule below passes vacuously);
- **every** key column is scoped by a param, and **no two** params scope the same column (two scopes
  on one column compose to an unsatisfiable filter);
- a record view may consume **only** with the `parameter` reaction — `filter` and `resubscribe` are
  second mechanisms for scoping the same subscription, and `highlight` presupposes a selection it
  does not have;
- no view may declare `params` **and** a `filter`/`resubscribe` reaction, at any version.

A param with no value means the view has **no subscription** and renders its "nothing selected"
state; there is deliberately no `default`. Values are persisted in the view's `viewState`, and a
replayed context on restore overwrites the persisted one.

**A control (1.12)** lets the user set a param directly, from a table column:

```jsonc
"params": {
  "pid": {
    "scopes": "pid",
    "control": {
      "kind": "dropdown",
      "label": "Process",
      "from": {
        "table": "processes",
        "value": "pid",
        "label": "name",
        "orderBy": { "column": "cpuPercent", "direction": "desc" },
        "limit": 200
      }
    }
  }
}
```

It renders in the view toolbar strip, so a one-view panel folds it into the panel header. `from.table`
may be any declared **source** table — a detail panel fed from a list table is the normal case
(a virtual table is refused as unknown; #323 keeps that rule rather than widening it). `orderBy` is
structured `{column, direction}` and `limit` an integer in **1..1000**, both **required**: the choice
list is a real subscription with no column projection, so requiring them makes the data-plane cost
authored rather than defaulted. The control writes and renders the SAME param slot a `parameter`
reaction writes (or, while the view is UNSET, its draft; below), which is what makes an incoming link
move it. A param with no control is
link-driven only.

A write is a **whole answer** (ADR-0033 §1): the view applies a set of values only when it covers
every declared param. A pick on a view whose params all have values re-states the others' current
values. While some param still has **no** value, a pick is held as that control's **draft**: the
dropdown shows it, the view stays UNSET, and the strip writes once the picks and the values cover
every param (#323). Without the draft, a view with two controlled params and no link could never
leave UNSET, since no single pick is a whole answer. While the view is UNSET a draft beats a value
from a partial restore, since the pick is newer; once the view holds a whole answer, from a link or a
pick, every draft is discarded. Drafts are not persisted, so a reload drops a half-made choice
(ADR-0033 §1, amended). A view mixing a controlled param with a link-only one leaves UNSET only
when the link delivers: its whole answer carries every param, so the control's draft is discarded.

Both `emits` and `consumes` use the same `fields` map (the direction is fixed by role: emits map
context-path ← column; consumes map column ← context-path). Reactions are `filter` | `resubscribe` | `highlight` | `parameter` (Phase 2 adds the separate
intent/`open` action). The first three overlay the view's own data; **`parameter`** (1.11, ADR-0033)
writes the view's declared `params` instead, so its `fields` map reads *param* ← context-path rather
than *column* ← context-path — the same direction in a different namespace, which is what the
reaction name says. A rule mapping something that is not a declared param is rejected at publish. The `selection` trigger emits only on
**user-initiated** selection (loop safety, ADR-0016). Custom context types are declared once at the
top level:

```json
"contextTypes": [
  { "type": "org.soliscode.account", "fields": { "id": "string" } }
]
```

Validated at publish time: emitted/consumed `fields` exist on the view's bound table schema, and
each `type` is FDC3-standard or declared in `contextTypes[]` — so a `chrome.`-prefixed type, which
cannot be declared, cannot be bound to a rule either. The **client** enforces its own half: its
lenient parse DROPS a reserved rule (never the whole `linking` block), which is what holds for a
document written before this gate existed. The two are pinned together by
`metadata/vectors/link-events/`. Channel **membership** is
framework-owned panel state in the Workspace (`panels[p].framework.linkSources`), not view
`viewState`. An application declares none of it, with one exception: the FIRST-RUN seed,
`defaultWorkspace.links` (1.24, ADR-0049), applied once and the user's from then on.

## Commands

```json
{
  "id": "cmd.submit-order",
  "title": "Submit Order",
  "source": "src.oms",
  "timeoutMs": 5000,
  "unknownOutcomeGuidance": "Check the order blotter before resubmitting — the order may have been accepted.",
  "requiredRoles": ["trader"],
  "defaultsFromServer": true,
  "params": [
    { "id": "symbol", "type": "string", "required": true },
    { "id": "side", "type": "enum", "values": ["BUY", "SELL"], "required": true },
    { "id": "qty", "type": "int64", "required": true, "minimum": 1 },
    { "id": "limitPrice", "type": "decimal" },
    { "id": "linkedOrderIds", "type": "list", "items": "string" }
  ]
}
```

Publish refuses a command the server could not route or validate: its source needs an `adapterGroup`,
`timeoutMs` a positive integer, `params` an array (not a non-empty object) of unique ids, and each param boolean
`required`/`sensitive`, non-empty string `values` on an enum, and finite, ordered `minimum`/`maximum`
on a numeric type only (component spec command-router.md §Validation, #313).

**Param rules (1.34, ADR-0055).** A param may declare `visibleWhen`, `requiredWhen` and `enabledWhen`,
each an action expression that reads only `params.<id>` of the same command:

```json
{ "id": "limitPrice", "type": "decimal", "required": true, "visibleWhen": "params.orderType == 'LIMIT'" }
```

A hidden param is not shown, validated, sent or required (`required` means *required while visible*),
and the server **strips** a value sent for it during param validation. The order is: the
unknown-command, rate-limit and role checks (which audit as before); a **shape gate** that rejects any
present declared param whose carrier is not its declared one (a flat list for a `list` param), would-be
hidden ones included, auditing the params as received (redacted); the rules, where an exhausted budget
also rejects with the params as received; then the strip. Every reject after the strip, the submission
audit and the handoff see the stripped params; `requiredWhen` true
makes it required and the **server enforces it**; `enabledWhen` false makes it
read-only and it is still sent. A rule reads each param's wire value (int64, timestamp in epoch
microseconds and decimal as numbers); an absent param is an absent key (`has(params.x)`); a hidden one
reads as absent; a runtime error is false. A rule reading a string longer than 4096 UTF-16 units (or
a list longer than 4096), or building one, **rejects** the submission with *"is too large to evaluate a
rule"* on that field: a rule over a free-text param rejects every value past that length. Publish refuses a rule below 1.34, a non-string or
unparseable one, any read but `params.<a param of this command>`, `required: true` with `requiredWhen`,
and a cycle among `visibleWhen` dependencies. A blank rule is absent. Publish also refuses a rule naming `params.__proto__`,
`params.constructor` or `params.prototype`. Publish does not require a `requiredWhen` param to be bound
at a toggle, dropdown or pack mapping; the server's check at send is authoritative. Pinned by
`metadata/vectors/command-rules/` and the two-sided `metadata/vectors/expr/`.

**A bound's exact form (#320).** On an `int64` or `decimal` param (or a `list` of either), `minimum` and
`maximum` may be a JSON number or a **string** holding the exact value: `"9007199254740993"`,
`"1.0000000000000000001"`. A safe integer and a fraction read the same as a number on both sides, but
beyond that only the string is exact on both. The browser's `JSON.parse` makes every number a double,
so an integer at or past ±2^53 and a decimal past 15 significant digits may already be rounded when the
client sees them; the server reads an integer exactly and a fraction as a double.

- **The string's form.** It must match the client's own patterns, whole-string, ASCII, no surrounding
  space: `-?\d+` for `int64`, `-?\d+(\.\d+)?` for `decimal` (no exponent, no `+`, no `.5` or `5.`),
  and be at most 1000 characters, the size of number token Jackson already accepts (an uncapped one
  would cost `new BigDecimal` seconds at every publish and compile; it is parsed with
  `DecimalValues.parseBounded`, which bounds the text before the parse). Anything else is refused at
  publish. On any other type, `float64` included (a double is its carrier anyway), a string bound is
  refused as before. `"-0"` is zero: both sides compare a zero magnitude unsigned.
- **One rule, one conversion.** `CommandRules` checks the form and converts the bound (a string through
  `parseBounded`, a number with `decimalValue()`); the compile calls that same conversion, so the two
  gates cannot read one bound two ways.
- **The number form stays valid, and the client is never stricter than the server about a bound.** The
  client skips a bound it cannot read as the server does, as the int64 path already does for an unsafe
  or fractional number: an integer-valued number past ±(2^53−1) is skipped on `decimal` too. A number
  bound is written out in plain digits before the decimal comparison, and they are `String(n)`'s
  digits with the exponent shifted out: for a normal double, the shortest round-trip digits, which are
  what the server's `decimalValue()` (`BigDecimal.valueOf(double)`) reads. A non-finite or subnormal
  number bound is skipped too (Java picks two digits where a subnormal's shortest form has one, so
  `5e-324` reads as `4.9E-324`). (`String(1e-8)` is `"1e-8"`, which the decimal
  comparison mis-ordered, refusing every value below 2000 against a `0.00000001` minimum; and
  `toFixed(20)` would write `0.1` as `0.10000000000000000555`, refusing `"0.1"`.) The server stays
  authoritative, so a skipped bound only moves the error from the form to the server's reply. (A decimal
  VALUE is a separate contract: the server takes `"1e3"`, the form does not, by design.)
- **Pinned** by the shared forms vector (`protocol/swp/vectors/forms/param-cases-v1.json`), which the
  client's `compileField` runs and which now also crosses both declaration gates (`FormParamDriftTest`
  publishes and compiles each case's declaration, then validates with the COMPILED validator):
  - exactness cases whose bounds are not doubles (`"9007199254740993"`, `"1.0000000000000000001"`, a
    list case), failed by a compile that parsed the string through a double;
  - one case per client fix, each a value the server accepts and the unfixed client refuses: a
    `0.00000001` number minimum against `"0.5"` (no write-out), a `12345678901234567891` number maximum
    against `"12345678901234567500"` (no decimal skip), `"-0"` and `"-0.00"` maxima against `"0"` and a
    `"0"` minimum against `"-0"` (signed zero), a `0.1` minimum against `"0.1"` (`toFixed` digits), and a
    `9007199254740993` number int64 maximum against `"9007199254740993"` (rounding, not skipping).

  `metadata/vectors/command-compile` pins the refusals and a pair ordered only under exact comparison.
- **Rollout: no metadataVersion fence, today.** The only release, v0.1.1, checks no bound at publish,
  and only its compile refuses a string bound; builds from #313 until #320 refuse it at publish. A fence (string
  bounds only at a new minor) would make an older server refuse the new minor at publish instead. But
  an instance activates only its own bundled document, at boot (`MetadataService` publishes it; the
  hot-swap path is dev-only, `DevMetadataController`), so an older build given a string-bound document
  fails its boot either way, fence or not. Revisit, and fence it, when cross-instance activation or the
  RBAC publish API lands (see the note for whoever builds that API, above).

### A command's `refreshes` (1.29, #316)

A command that changes what a table shows can name that table, so the change is on screen at once
rather than at the table's next `refreshMs`:

```json
{ "id": "cmd.start-run", "source": "src.sim-admin", "refreshes": ["runs", "agents"], "...": "..." }
```

When the command's plugin answers with a **result**, the host that ran it re-reads every scope it
currently holds for each named table: the same debounced re-read a source's own
`PluginContext.invalidate` asks for (ADR-0035 §4, trigger 5), at the same per-scope floor. The rule is
the reply the host emits: a `Result` refreshes, anything else does not. So a reject, a plugin fault and
a malformed result (which the host turns into an `INTERNAL` reject) refresh nothing, and a result that
arrives after the router's deadline still refreshes, because the adapter still emitted it (§Late
results, below). A result
means the command's effect is visible to readers (plugin-spi.md §Internal design, "Making another plugin's table re-read"): a plugin whose
effect lands later answers when it lands, or leaves the table to its own source's `invalidate` or
cadence. The tables may belong to any plugin: this is how an
action plugin makes a data-source plugin's table re-read without either knowing about the other
(`invalidate` itself is routed by the caller's own source id, and reaches only that source's tables).

Publish refuses, and the compile refuses the same declarations (`CommandRules`, one copy):

- `refreshes` that is not an array, an entry that is not a non-blank string, or the same table twice;
- an entry that names no table, or a virtual table (it has no materialisation of its own to re-read;
  name its source tables);
- a table whose `mode` (a source table's feed, 1.16, ADR-0035 §4; read through `DeclaredFeed`, the one
  reading of it) is not `snapshot`: a subscribed table is pushed by its source and has nothing for the
  host to re-read, so the entry would be a silent no-op;
- a table whose source's `adapterGroup` differs from the command source's. The re-read runs on the
  host that executed the command, and that host holds only its own group's sources. Today every
  command runs in the monolith's group, so the rule is one a two-tier split also needs (necessary, not
  sufficient: see below), not a new limit. A table whose own `source` is blank or unknown gets no group error here: the validator
  reports that table already.

**Co-location is what makes the group rule sufficient, and it holds only while commands run in the
monolith.** The monolith runs every source of its group in one JVM, so the executing host holds every
table the rule admits. Commands are not served over the bus today (only the in-process transport
implements `commandServer`; the adapter app builds no `CommandBridge`). Once they are, a group may have
several instances whose sources are singletons (#44), the command's source and the table's may hold
their leases on different members, and a host-local re-read would find no scope every time. **A bus
command transport must not ship until the refresh reaches the table source's active holder (#328).**

**Late results.** The router's deadline and the adapter's are not the same thing. After the router's
`timeoutMs` it has sent `COMMAND_TIMEOUT` and drops a late terminal rather than forwarding it
(command-router.md §Routing and lifecycle). The adapter side keeps no deadline (the bridge has no
timer), so it still emits a late `Result` onto the bus and runs its `refreshes`: the effect happened,
and the table should show it even though the user was told the outcome is unknown.

The scopes are the ones held when the result arrives; a scope opened a moment later is read fresh
anyway. Params are not mapped: every held scope of the table is re-read, so a command on a table
scoped by many params costs one read per open scope (each still debounced). Below 1.29 the key is
ignored at both gates, as an unknown key always was: publish checks nothing, and the compile yields
no refreshes at all, so a malformed 1.28 `refreshes` neither fails boot nor does anything at runtime
(pinned by a `metadata/vectors/command-compile` case).

### How a value is rendered (ADR-0034)

Every column renders by its **declared type** before any metadata says anything: a `timestamp` shows
`2026-09-10 13:43:40` (a fixed layout at the viewer's local time zone, from a carrier of epoch
**micro**seconds), a `float64` shows at most six fraction digits with trailing zeros trimmed, a
`decimal` shows its carrier's digits untouched — expanded out of exponent form, since
`BigDecimal.toString()` emits `1E+10` at some scales — and a `bytes` column shows `…`.

### A column `format` (1.13, ADR-0034)

> The `view` shorthand example earlier in this document carries `format` on a `metadataVersion: "1.1"`
> definition, to keep one example readable end to end. Copied verbatim it fails publish with
> `a column 'format' requires metadataVersion 1.13 or later` — the gate is on the document's declared
> version, not on whether the field is present, so a pre-1.13 definition that already carried a
> `format` (parsed and ignored before this version) must bump its version to keep it.


A view column's `format` overrides that default, and it is an **ICU/CLDR decimal pattern** — the
grammar `java.text.DecimalFormat` implements and most authors already know:

```jsonc
{ "ref": "cpuPercent", "format": "0.0'%'" }          // 12.4%  — a LITERAL %, no rescale
{ "ref": "rssBytes",   "format": "#,##0" }           // 1,234,567
{ "ref": "pnl",        "format": "+#,##0.00;-#,##0.00" }  // a sign on every value
{ "ref": "loss",       "format": "#,##0.00;(#,##0.00)" }  // accounting negatives
```

The `,` and `.` in a pattern are **placeholders for the locale's symbols**, not literal characters, so
one pattern renders `1,234,567.89` under `en-US`, `1.234.567,89` under `de-DE` and `१,२३४,५६७.८९`
under a Devanagari locale. A pattern states **layout**; the locale supplies the symbols and the digits.
The pattern also owns the grouping SIZES, so `#,##0` is three-digit grouping in every locale rather
than the locale's own default.

For what a fixed pattern is the wrong SHAPE for — magnitude-adaptive output, and dates whose field
order belongs to the locale — the `intl` form passes allow-listed options straight to `Intl`:

```jsonc
{ "ref": "count",   "format": { "intl": { "notation": "compact" } } }            // 1.2M
{ "ref": "vmBytes", "format": { "intl": { "style": "unit", "unit": "gigabyte",
                                          "unitDisplay": "short",
                                          "maximumFractionDigits": 1,
                                          "scale": 1e-9 } } }                     // 423.5 GB
{ "ref": "at",      "format": { "intl": { "dateStyle": "medium",
                                          "timeStyle": "short" } } }              // the VIEWER's order
```

Exactly one of `pattern` or `intl` carries a format, and the `Intl` options are **nested** rather than
spread as siblings, so no key means different things depending on what sits beside it. `prefix`,
`suffix` and `scale` are this framework's own and never reach the constructor. The allow-list is **per
grammar**: a `dateStyle` on a numeric column is a key from the other grammar, not a typo, and the
error says which. Compact notation, unit styles and `scale` are all refused on a `decimal` column,
because each makes an exact value inexact.

The object form carries what no pattern can:

```jsonc
{ "ref": "fee",   "format": { "pattern": "#,##0.00", "roundingMode": "halfEven" } }
{ "ref": "price", "format": { "pattern": "¤#,##0.00", "currency": "USD" } }
```

Rounding defaults to **`halfExpand`** (half away from zero), named per ECMA-402. A `currency` is
**required** whenever the pattern contains `¤` and rejected when it does not: an unqualified `¤`
resolves against the *viewer's* locale, so the same amount would render as a different currency per
reader — and, in a currency with no minor unit, would silently drop the pattern's fraction digits.

A `format` in a **pre-1.13** document is ignored by the client as well as rejected by publish: the
field predates the grammar, so an older document may carry a value that meant something else.

Publish rejects a pattern that does not parse, a format on a non-numeric column, a `currency` that is
not a real ISO-4217 code (three capitals is not enough — `ZZZ` is shaped like one and is not one), and
— new with this version — a formatted column whose `ref` does not resolve to a declared column of its bound source
table. A format on a **virtual** table's column has its syntax checked at publish and its type at
pipeline reconcile, the same split column existence follows elsewhere. The client, which has no
publish step, falls back to the **type default** for anything it cannot honour.

### A source table's `params` (1.14, ADR-0035)

A **source** table may declare `params` — the values a subscription passes to its data source to say
**which data exists**, as opposed to a `filter`, which narrows data that already does. The test for an
author: *would the source have to invent a value to proceed?*

```jsonc
{
  "id": "files", "type": "source", "source": "fs",
  "key": ["dir", "path"],
  "columns": [ { "id": "dir", "type": "string" }, { "id": "path", "type": "string" } ],
  "params": [ { "id": "dir", "type": "string", "required": true } ]
}
```

Two rules are about the **table**, not the param, and both are publish-checked:

- every param must be a **column** of its table, so a consumer can derive which scope a row belongs
  to — records carry no scope of their own. The column is the param's `id` unless it declares a
  **`column`** naming a different one, which is also what a view param binds to: the join between a
  view's param and a table's is on the COLUMN, never on the name, so a view param called `process`
  that scopes `pid` reaches the `pid` param rather than silently reaching nothing;
- that column must be a **key** column, so two scopes' rows cannot merge. If two scopes can produce
  the same key with different data, they were never two scopes of one table.

A param declares its **`provenance`**: `client` (a view param, a link or a user control), `literal`, or
`principal` — whose value comes from the **session** and from nothing else, for anything
entitlement-bearing. A `principal` param's session value must **coerce to its declared type**, and a
subscription whose session cannot supply it is refused rather than served unscoped — so a non-`string`
principal param is only as useful as the session's ability to answer that claim.

**A `principal` param names a CLAIM, and the claim is the param's own `id`** (#197). A param `desk`
asks the session for its `desk`; before #197 the subject was injected for every principal param
whatever it was called, so of ADR-0035 §6's examples only a subject-named one worked. Which claims a
session can answer, and as what type, is a deployment's statement rather than something the server can
discover: `webui.session.claims` declares them, the subject is a built-in under the name
`webui.session.subject-claim` gives it, and publish refuses a principal param naming anything else.
Two consequences worth stating because they are not symmetrical:

- the declaration and the IdP can DISAGREE. A claim declared here that tokens never carry publishes
  clean and then refuses every subscribe, which is why that refusal also logs server-side naming the
  param, the claim and the config key — the client-facing message reaches the wrong audience.
- a claim must arrive as a **scalar of its declared type**. A JWT claim is arbitrary JSON and an array
  is the ordinary shape for a group claim; an array, an object, or a scalar of the wrong kind is
  treated as ABSENT (and warned about) rather than stringified into a scope value no row carries.

It may constrain itself with `values` or a `pattern`. **Publish constrains the declaration; the server
validates the value** — the two are different jobs, and a rule checked only at publish is not checked
at all, because the values a `client` param takes are typed by a user long after it. A source is
responsible for confining what it does see regardless, because only it knows that its param is a path.

Three things about those constraints are worth knowing before writing one:

- a **`values` entry must be a value the declared type can take**, checked the same way a real value
  is, and publish refuses one that is not — an entry that cannot match is a silently dead member that
  quietly narrows the enumeration you wrote;
- for a **`decimal`** param an entry takes the **string form** (`"1.50"`, not `1.50`), because JSON
  parses a number as a double and the scale is gone before anything can read it. Decimal entries are
  then compared **numerically**, so an entry written `1.50` admits a value written `1.5`: they are one
  scope, and an enumeration admitting one must admit the other (#186);
- a **`pattern`** on a numeric param matches the value's **canonical** form, not the digits the user
  typed. If you need to constrain the spelling of a number, declare a `string` param.

A `values` or `pattern` on a **`principal`** param now applies to the session's own value too, which
means it can **lock a session out** rather than merely empty a panel — previously it constrained
nothing at the source.

**Where provenance is enforced is not publish.** A param the *plugin* declares entitlement-bearing
must be `principal`, but publish validates a document on its own and has no plugin registry to ask, so
that rule runs at **reconcile**, where the source refuses to start and names both sides. Publish
checks the spelling; reconcile checks the agreement (ADR-0035 §7).

`required` is likewise only **type**-checked here — its meaning is a view-side obligation (a view bound
to a table with a required param must supply one, or the subscription is UNSET). It is type-checked
anyway because the alternative fails quietly: `"required": "yes"` would read as `false` when the
view-side check finally asks, and the panel would come up empty instead of the document being rejected.

A table declaring no params is unaffected, and that is every document written before 1.14.

### A virtual table's `params` and a stage's `paramMap` (1.17, ADR-0035 §5)

Both are fenced at **1.17** — a virtual table's `params` later than a source table's 1.14,
because they are useless without the `paramMap` that carries them.

A **virtual** table may declare `params` the same way, and a stage maps them onto its inputs'. The
map is per INPUT, because the interesting pipelines read more than one table and the two sides need
not name a param the same way — which is why this is a map and not inheritance:

```jsonc
{ "id": "big-files", "type": "virtual", "key": ["dir", "name"],
  "params": [ { "id": "folder", "column": "dir", "type": "string", "required": true } ],
  "pipeline": [
    { "op": "filter", "input": "files", "expr": "size > 1000",
      "paramMap": { "files": { "dir": { "ref": "folder" } } } } ] }
```

A value is `{"ref": "<a param of this table>"}` or `{"literal": <scalar>}`, strictly and with
nothing else in it. A bare `"$folder"` is refused rather than guessed at — literals are permitted,
so a string beginning with `$` is both a plausible reference and a plausible value, and being wrong
about which is silent. A `literal` is a scalar, because a scope is a tuple of them.

The split follows the same line the aggregate functions and `union`'s key alignment already follow —
**publish decides what a document may SAY, reconcile what it can MEAN** — and here it is unusually
load-bearing, because the failure it guards is a scope that quietly does not happen:

- **publish** gates `paramMap` on 1.17, checks its shape, and checks that it keys an input the stage
  actually reads. From 1.17 a stage also carries only the members its op defines — a fence added for
  this one member, since a stage that meant to scope its input and wrote `paramMaps` would publish
  clean, reconcile clean, and serve every scope's rows to every subscriber, with nothing else in the
  document wrong for anything to report. The fence does not reach back before 1.17;
- **publish** also validates a virtual table's `params`, minus the half that needs a schema: the
  param's column must be a **key** column (`key[]` is declared on both table kinds), while *which
  columns a pipeline emits* is reconcile's, as a key column missing from the output schema already
  is. Until it did, a scoped virtual table published clean and served nothing — the view-side rule
  ("a view over a table with a required param must supply one") read a collection the virtual path
  never wrote to;
- **reconcile** owns everything that needs the compiled pipeline: that a param names a column the
  pipeline emits and keys, **of the declared type, and that the pipeline actually carries the param
  in that column** (a different claim from the first two, and the one an aggregate can break); that
  **every** input param is supplied (not only the required ones — nothing implements a default, so
  an unmapped param means "demanded with no scope") and no unknown one is mapped; that a `ref` names
  a declared param of the same type which a subscription ALWAYS carries (`required`, or `principal`
  — never `literal`); that a `literal` is of the target param's type **and satisfies its
  `values`/`pattern`**; that **no stage breaks the
  binding** — an `aggregate` must group by a column carrying a param, a `derive` may not write one,
  and a `project` may not narrow one out; that a join equates the columns carrying the same param
  on both sides, a self-join included;
  that a mapping never weakens `provenance`; and that no table is read twice at two scopes.

A virtual table that declares params — **or reads anything that does** — is not served at all yet;
carrying a scope down a live pipeline is the next slice. A pipeline can touch a scope without
declaring one (a literal-pinned input, or an input param nothing maps), and serving such a table
would hand every subscriber every scope resident in its inputs' stores.

The shape rule has ONE implementation (`ParamMap`, in `webui-metadata`) called by both gates. A rule
enforced in two places drifts, and this repo has paid for that: `union` was reconcilable and
unpublishable for its entire life, each gate well tested on its own (#138).

A `list` param (ADR-0019 §bulk) carries a homogeneous, non-nested list of scalars. It **requires**
an `items` naming the element scalar type — one of `string`, `enum`, `int64`, `float64`, `decimal`,
`bool`, `timestamp` (never `list`) — and the element-level facets (`values`, `minimum`, `maximum`) apply
to *each* element. The forms engine renders it as a repeatable add/remove control; on the wire it is a
`FieldValue.list_value` (a `ListValue` of element `FieldValue`s). `required` means at least one element.

`defaultsFromServer` (ADR-0029 §7/§9) opts this command's parameter form into asking the server what
its parameters should default to, resolved **once, before the form opens** — never on render and never
re-fired on edit. It is declared on the **command**, not on an action: it is the opt-in to ask about
*this command's* parameters, and the servicer is routed by the target command, so two actions aiming at
one command cannot disagree about whether server defaults are part of correctness. (Its sibling
`optionsFromServer` stays on the *action*, because that one is about a dropdown control's value list —
a property of the affordance.) A resolved `bind` outranks a server default; a command declaring no
`params` is rejected at publish. A deployment that does not advertise the `action-params` capability
makes the flag inert — the form opens on its declared static defaults — while a *serviced refusal*
fails the surface closed and opens nothing.

Server validates params (types, bounds, required) before routing; the forms engine generates the
order-entry UI from the same declaration. `unknownOutcomeGuidance` is the user-facing string the
client shows on `COMMAND_TIMEOUT`/unknown outcome (forms.md T10, risk R12); it is required for
every command (publish-time validation) since any command can time out during failover.

## Actions and chrome (ADR-0019)

Actions are the scoped affordance layer over commands ([actions-framework.md](../components/frontend/actions-framework.md)).
Scope is **positional**: top-level `actions[]` (global), a panel's `actions[]`, a view's `actions[]`,
a table view's `config.rowActions[]` (row). Every action carries `{ name, label, icon?, description? }`
(`description` is a hover tooltip) plus `menuLocation?`/`placement?` and a presence-discriminated
`target` (`command`/`builtin`/`openPanel`/`intent`).

**From `metadataVersion` 1.9 (ADR-0029 §5)** `menuLocation` is **required** on every action — it is
what puts the action in its surface's menu, and menu membership is what makes every action reachable.
It is a `/`-separated path of at most four non-blank segments (no leading, trailing or empty segment),
it is **position and identity, never the rendered text** (`label` is what a user reads), and at row
scope it is a single segment because a row context menu is flat. Two optional companions order it:
`menuGroup` (groups sort lexicographically, ungrouped last, with a separator between them) and
`menuOrder` (within a group; then nearest scope, then declaration order). `placement: "menu"` is a
publish error at 1.9 — every action is in its surface's menu already, so `placement` now names only the
*additional* surfaces `context` and `row-inline`.

**From `metadataVersion` 1.10 (#158)** an action with `placement: "row-inline"` must declare an
`icon`. The row surface is icon-only by design — a row is short, and the affordance carries its label
as its accessible name and its tooltip — and the synthetic action column is sized for a glyph. An
action without an icon therefore rendered its label CLIPPED ("Kill" as "Ki…"), which is invisible to
a11y assertions and to any test that queries by label, because both read the accessible name. Sizing
the column to fit instead was the alternative and it is worse: a row of text buttons eats the grid
width the row exists to show. The constraint is stated where the action is authored.

This is a REQUIREMENT, not an addition, which is why it takes a new minor rather than tightening 1.9:
"valid at 1.9" must not change meaning for a document already published against it.

**From `metadataVersion` 1.9 (ADR-0029 §6)** toolbar membership is the pin model: `primary` and
`placement: "toolbar"` / `"overflow"` are **publish errors**, replaced by a per-container map

```jsonc
"toolbars": { "view-toolbar": "pinned", "panel-header": "available" }
```

whose keys are the three toolbar containers (`topbar`, `panel-header`, `view-toolbar`) and whose values
mean *pinned by default* and *pinnable, off by default*; **absent = not pinnable there**, the default
for every action. A container may be named only at or **below** the action's own scope — how an
inherited action reaches a subordinate toolbar, and why a row action can name none. `placement` keeps
`menu | context | row-inline`. Also from 1.9, an action `name` must be a namespaced identifier: it is
spelled as a scope-qualified wire id, and a name carrying `:`, `/` or `#` could not be. Phases A and B are both **complete**:
all four scopes are interpreted and surfaced (global → menu bar/top bar, panel → panel header, view →
view toolbar, row → row context menu), as are the `builtin`/`openPanel`/`command` targets — the last via
a command-form modal host prefilled from the action's `bind`. `enabledWhen`/`visibleWhen`/`selection` and
`row.*`/`selection.*` binds are live. The **`intent`** target (`{ intent, context? }`) is now realized by
the in-app intent resolver (ADR-0016 Phase 2, #69): a panel declares the intents it services via
`panels[].intents` (FDC3 `listensFor`), and the app-shell opens the sole handler, disambiguates several via
a themed picker, or warns on none. The server rejects an intent no panel handles (a typo fails publish,
not accept-then-silently-drop), and an FDC3 `context` — if present — must be a JSON object with a non-empty
string `type`. Matching is by intent name only for now, and delivering the `context` into the resolved view
is a tracked follow-up (the context is validated + audited, never silently dropped). **`bulk: "array"`**
(#67 slice 3) binds the current selection into ONE command's `list` param and opens that command's form
prefilled — a `list`-param bind spelled `row.<col>`/`row.key` is collected once
per selected row, one spelled `selection.keys` is evaluated once and must be an array, and a scalar param is
evaluated once. It is a **validation error** unless the action binds ≥1 of the command's `list` params;
the additional requirement to run in form mode is gone with ADR-0029 slice 4, which runs `submit`.
`bulk: "per-row"` (fan out one command per row) remains the other mode.

**Invocation `mode` and `confirm`** (ADR-0019; ADR-0029 §9b). A command target declares
`mode: "form"` (open the command's form prefilled from `bind` — the default, and what an omitted `mode`
means) or `mode: "submit"` (bind and submit directly, no form). An unknown mode is a validation error,
and a non-button control may not declare `mode: "form"` — a toggle sets a value and a dropdown carries
its own single param, so neither collects anything through a form.

`confirm` is an optional question shown before a submit. It interpolates only `{selection.count}`,
`{row.key}` and `{row.<column-id>}`, resolved by lookup rather than evaluated: a confirm is UI copy in
front of an irreversible action, not a computation. An unknown placeholder is a validation error, and a
permitted one with no value at runtime aborts the invocation rather than showing a sentence the author
did not write. `confirm` requires an **explicit** `mode: "submit"` — under `form` it would gate opening
the form rather than submitting the command — and is rejected on a toggle, whose optimistic pending
state is claimed at click and cannot survive a window in which the underlying data may change.

Note that `bulk: "per-row"` already submits without a form while still being spelled `mode: "form"`.
Requiring `mode: "submit"` for it is the end state, but it breaks a published spelling and so rides
`metadataVersion` 1.9 with the pin model and `menuLocation`; until then it is a legacy alias, and
`confirm`'s requirement of an EXPLICIT submit is what stops the misleading spelling spreading.

**Guards and binds are parse-checked at publish** (ADR-0019 B5b-2): `enabledWhen`/`visibleWhen` at every
scope, plus every `bind` source, must parse as an action expression or the document is rejected — so
server-valid metadata cannot silently drop an action client-side. Two semantics to know, because they are
deliberately **not** symmetric: a guard is trimmed and a blank one means *absent*, while a blank `bind`
source is a parse **error**.

Duplicate action `name`s are a **validation error**; the client also drops a duplicate defensively
(first-wins). `menus[]` remains valid — its actionable items lower into generated global actions under a
reserved `legacy-menu:` id namespace (separators/order preserved) and render through one action-derived
menu tree.

```json
"actions": [
  { "name": "open-blotter", "label": "Blotter", "icon": "table", "description": "Open the order blotter",
    "menuLocation": "Market/Blotter", "target": { "openPanel": "panel.blotter" } },
  { "name": "app-settings", "label": "Settings", "icon": "settings", "description": "Application settings",
    "target": { "builtin": "settings" } }
],
"chrome": {
  "topbar":  { "labelStyle": "icon" },
  "menubar": { "labelStyle": "text" }
}
```

`chrome.<container>.labelStyle` (`icon` | `text` | `both`) sets each UI container's **default** label
style; the framework owns the canonical container set — `topbar`, `menubar`, `panel-header`,
`view-toolbar`, `row` (this set is fixed in BOTH the client interpreter and the server validator; an
unknown container is ignored, forward-compatibly; `chrome.eventLog`, 1.24, is the one key that is not a
container, ADR-0049) — and **emits a
`chrome.<container>.labelStyle` setting** (enum, `[global, app]` scope) so the value resolves
**user-setting → this app default → framework default**. `chrome.*` setting ids are reserved (app
`settings[]` may not declare them). Icons resolve through the inline-SVG registry (no
`@ant-design/icons` dependency) or a safe `{ "asset": "icons/x.svg" }` ref, with a fallback glyph.
The named set is **open** (ADR-0030, #162): any icon in Phosphor's regular weight may be named, with
no pre-registration and no client release — the registry is generated whole at build time, so it is
runtime-complete and a `METADATA_UPDATE` may name anything in it. The set of accepted names only ever
widens, which is additive, so this needed **no `metadataVersion` bump**. Names are **not** validated
at publish: doing so would put the icon list in the server as a second authority for a rule that has
one, and an unknown name already reports itself at render, as the fallback glyph.
**Safe** means a **same-origin relative path** (ADR-0026): absolute URLs, scheme URLs
(`javascript:`, `data:`, `blob:`) and protocol-relative `//host` refs are refused at publish, and
the asset must be served from the origin serving the shell. The same rule governs `sounds[].default`
and the `default` of a `soundRef` setting.

## Menus, dialogs, themes, settings, sounds

```json
"menus": [
  { "id": "menu.market", "title": "Market",
    "items": [
      { "type": "builtin", "action": "notifications" },
      { "type": "separator" },
      { "type": "builtin", "action": "settings" } ] }
],
"dialogs": {
  "dialog.sc-panel-catalog": { "presentations": ["drawer-right", "drawer-left"], "default": "drawer-right" }
},
"themes": [
  { "id": "theme.dark", "kind": "color", "mode": "dark",
    "tokens": {
      "semantic":  { "--sc-color-primary": "#1668dc",
                     "--sc-color-bg-base": "#141414",
                     "--sc-color-bg-surface": "#1f1f1f",
                     "--sc-color-bg-elevated": "#262626",
                     "--sc-color-border": "#424242",
                     "--sc-color-border-subtle": "#303030",
                     "--sc-color-text": "rgba(255,255,255,.85)",
                     "--sc-color-success": "#49aa19",
                     "--sc-color-error": "#dc4446",
                     "--sc-color-selected": "#111a2c" },
      "series": ["#4096ff","#73d13d","#ffc53d","#ff7875","#9254de",
                 "#36cfc9","#f759ab","#ffa940","#597ef7","#bae637"],
      "component": { "--sc-table-row-hover-bg": "var(--sc-color-selected)" }
    } },
  { "id": "density.compact", "kind": "density",
    "tokens": { "--sc-row-height": "22px", "--sc-pad": "4px",
    "--sc-dock-tabbar-height": "24px", "--sc-dock-tab-pad-x": "2px", "--sc-dock-tab-gap": "2px" } }
],
"settings": [
  { "id": "app.priceFormat", "type": "enum", "values": ["fraction", "decimal"],
    "default": "decimal", "title": "Price format", "scopes": ["global"] }
],
"sounds": [
  { "event": "notification.fill", "default": "sounds/fill.ogg", "userCustomizable": true },
  { "event": "notification.reject", "default": "sounds/reject.ogg", "userCustomizable": true }
]
```

Menu items are `builtin` (shell functions: notifications, settings; add-panel joins with the
catalog dialog in ADR-0022 slice 3, and workspace save/load are declared future builtins —
the mirrored sets hold only the implemented ones) or `separator`.
**The item-type allow-list is a `metadataVersion` 1.1 rule** (ADR-0022, the
schema's first minor; extends ADR-0015): a document declaring 1.1 that contains an
`open-panel` item — or any unknown type — fails publish validation with an error naming the
type. A document declaring **1.0** validates under 1.0 rules, where `open-panel` is legal and
an unknown type passes silently (rendered as nothing) — stored 1.0 documents are immutable and
keep serving. At runtime the client interpreter drops `open-panel` items in documents of ANY
version — the whole item, with a console error — so legacy documents degrade to thinner menus,
never a broken shell. Panels are opened through the panel-catalog dialog ("Add Panel" in the
topbar) or contextual `target.openPanel` actions. (Action-reference items are future work.)

Panels gain two optional presentation fields for the catalog dialog: `icon` (icon-registry
token or `{asset}` ref) and `description` (hover text) — additive, validated in both languages.

`dialogs` (optional) narrows framework dialogs per app. The framework owns a **fixed dialog
table** (`dialog.sc-panel-catalog`, `dialog.sc-settings`, `dialog.sc-themes`,
`dialog.sc-command-params` — the `dialog.sc-*`
id space is framework-reserved), mirrored in the client interpreter and the server validator
like the `chrome` container set and pinned by `metadata/vectors/dialogs/`. Per known id the app
may narrow the **allowed presentations** (`floating` | `drawer-right` | `drawer-left` |
`window`) and set the **default**. Validation (both languages): `presentations` is a non-empty
subset of the table's ceiling containing at least one non-`window` entry; `default`, when
present, ∈ `presentations`; when absent, the default resolves to the framework default if still
allowed, else the first allowed entry in canonical order (floating, drawer-right, drawer-left,
window). An unknown dialog id is ignored (forward-compatible, matching the `chrome` container
rule). The interpreter **emits a `dialog.<id>.presentation` setting** per known dialog (enum of
the effective allowed set, `[global, app]` scopes) so the user's choice rides the settings
cascade. `dialog.*` setting ids are **reserved** alongside `chrome.*` and `theme.*`: the client
interpreter filters app-declared ids today, and publish validation rejects them server-side
from metadataVersion 1.1 ([dialogs](../components/frontend/dialogs.md)).

`dialog.sc-command-params` (ADR-0029 §9) is the dialog **every command parameter form** is presented
through — one dialog class with dynamic content, not one dialog per action. Narrowing is therefore
app-wide like every other entry's: an action does not carry its own `presentations`, because the
setting is addressed by dialog id and a per-action allowed set would leave the settings row resolving
successfully and then being silently vetoed for some actions. Its ceiling carries all four
presentations so a document may legally name `window` and a stored choice survives, but the client
does not yet **host** a detached command window (the form's snapshot, its `CommandTracker` and the
pre-open defaults round-trip have to cross into a shell root that has none of them), so `window` is
not offered in the emitted enum until it does. Ceiling and hosting are different questions.

Color themes use the **two-tier-editable token model** (ADR-0020, refining ADR-0017;
[../features/themes.md](../features/themes.md)): the editable layer is `semantic` — ~15 top-level
`--sc-color-*` anchors (primary, bg-base/surface/elevated, border/border-subtle,
text/secondary/disabled, success/warning/error/info, selected, overlay; AntD-v5-aligned) that carry
the light/dark values. `component` tokens (`--sc-table-*`, `--sc-dock-*`, `--sc-form-*`,
`--sc-chart-*`, plus the retained finance domain tokens `--sc-up`/`--sc-down`/`--sc-flash-*`) each
**default to (alias) a semantic anchor** and are set only to diverge (the dock's three SIZING tokens —
`--sc-dock-tabbar-height`, `--sc-dock-tab-pad-x`, `--sc-dock-tab-gap` — are the exception: they are
**density-axis** tokens, not component tokens, and alias no anchor; theme-engine.md §Dock chrome
sizing). The categorical chart `series`
ramp (8–10 hues, `--sc-ref-series-1..10`) is its own palette — it does not alias the neutrals.
**Optional `ref` seeds** (Tier 0) remain available for a generated tonal ramp (OKLCH), but a theme
that sets the semantic anchors directly needs no seeds. Token values may be literal colors or
references (`var(--sc-color-*)` / `var(--sc-ref-*)`): a reference is the whole value, and a literal
is `#rgb`, `#rrggbb` or `rgb()`/`rgba()` in a color theme and a `px` length in a density theme (#310,
below). Density themes keep a flat token map. `defaultThemes` names the app's default `light`/`dark` color
theme ids (used by OS-sync, which toggles between them — themes.md T14) and the default `density`
id. The same schema describes built-in, app, and **user-owned** themes — but user themes persist
via the Theme service (owner-scoped `ThemeRepository`), not the Application Definition (themes.md). Publish/save-time validation: token names match their tier,
references resolve, axes don't share tokens, and semantic text/background pairs get a WCAG AA
contrast lint (Q5). Token NAMES and VALUES are also checked as a security boundary, at every
`metadataVersion` (#310): a value reaches AntD's generated `<style>` text and ECharts' HTML, so a
theme whose name or value breaks the rule above is rejected, naming the token
(theme-engine.md, "Token values").

## Versioning and runtime updates

- `metadataVersion` (the **schema** version; distinct from `app.version`) is `major.minor`,
  currently **1.34** (1.1 ADR-0022; 1.2 ADR-0023; 1.3 the gauge binding #123; 1.4 the pie binding
  #124; 1.5 the chart `titlePosition` #132; 1.6 the indexed aggregate functions #135; 1.7 the chart
  x-axis `range` and 1.8 its selectable `ranges` #137; 1.9 the action pin model, required
  `menuLocation` with `menuGroup`/`menuOrder`, the retirement of `primary` and of
  `placement: "toolbar"|"overflow"|"menu"`, `per-row` requiring `mode: "submit"`, and identifier
  action names — ADR-0029 §5/§5b/§6/§9b; **1.10** a `row-inline` action must declare an `icon`, #158;
  **1.11** the `record` view type, view `params`, and the `parameter` consume reaction, and **1.12** a
  param's `control` — ADR-0033, #180; **1.13** a column `format` as an ICU decimal pattern — ADR-0034,
  #182; **1.14** a source table's `params`, **1.15** a table view's `params` and **1.16** a source
  table's `mode`/`refreshMs`, and **1.17** a virtual table's `params` plus a stage's `paramMap` —
  ADR-0035, #184; **1.18** a source table's `sourceOptions`, #217; **1.19** a view column's
  `searchable` must name a TEXT column, #223; **1.20** a view column's `hidden` — ADR-0042, #230;
  **1.21** a `literal` table param's `value` — ADR-0035 §6, #187; **1.22** panel-pack view types, `bind` and
  `settingDefaults` — ADR-0045, #273; **1.23** a pack view's `commands` — ADR-0048, #299; **1.24** `defaultWorkspace` and `chrome.eventLog` — ADR-0049, #282; **1.25** a consume rule's `onUnlink` — ADR-0050, #314; **1.26** a table view's param `control` is checked at publish, #323; **1.27** a hierarchy table view may not be scoped by params, #324; **1.28** a hierarchy's `parentKey` must name a column of its source table, #325; **1.29** a command's `refreshes`, #316; **1.30** the `scatter` and `histogram` chart types, stacked series and a second y axis, #280; **1.31** the `heatmap` chart type, #126; **1.32** the `kpi` view type — ADR-0052, #278; **1.33** the `markdown` view type — features/markdown-panel.md, #279; **1.34** command-param `visibleWhen`/`requiredWhen`/`enabledWhen`, form `layout` and `onSuccess`, and a form that edits a row — ADR-0055, #281 — each extends ADR-0015): the server
  validates only known versions and
  rejects an unknown one at publish; the client tolerates an unknown minor within a known major
  (interpreting with the rules it knows) and hard-errors only on a major mismatch. Validation
  rules may be version-conditional (e.g. the menu-item allow-list applies from 1.1; the gauge
  binding — and its relaxation of the xAxis/series requirement for that type — from 1.3;
  `titlePosition` from 1.5; the `min`/`max`/`last` aggregate functions from 1.6; the
  pie binding likewise from 1.4).
- **1.9 is the only minor so far that REMOVES rather than adds**, so it is the only one an existing
  document cannot adopt by changing the version string alone. It lands across two slices of ADR-0029 —
  the pin model, then required `menuLocation` — which is why a document may satisfy the first and not
  yet the second; the bundled definitions move only when both are in.
- `app.version` is semver. **Additive** changes (new panels/tables/commands, new optional config)
  are minor and adopted live by connected clients via `METADATA_UPDATE`. **Breaking** changes
  (removed/retyped columns, removed panels) are major; open panels on affected views show
  "reload panel" and continue on the old version until reloaded (server keeps serving the prior
  version's tables for a configured grace period).
- The Metadata Service stores all versions (MetadataRepository); publish is
  validate → persist → activate → push. Rollback = re-activate previous version.
- The **code tier** (ADR-0021) — data-source/`TRANSFORM` plugin jars, client view bundles — follows
  the same ADR-0015 N±1 rule against its SPI/component contract, not `app.version`: a compatible
  (minor) artifact hot-swaps via drain; an incompatible (major) one is rejected at load or requires a
  reload/rolling restart. The live-vs-restart contract per surface is
  [dynamic-loading.md](../features/dynamic-loading.md).
- Authorization is evaluated server-side from `requiredRoles` at subscribe/command time; the
  client additionally hides UI for unauthorized resources (the server response is authoritative).
