# Module Designs — Index

Per-module reference cards for the Maven modules and npm packages defined in
[../system/12-monorepo-layout.md](../system/12-monorepo-layout.md). Each card states purpose,
key contents/packages, public API vs internal, dependencies, and testing. These elaborate the
system docs; where they appear to differ, doc 12 governs.

| Doc | Covers |
|-----|--------|
| [protocol.md](protocol.md) | `protocol/swp` proto sources, Buf codegen, test vectors, versioning workflow |
| [server-core-modules.md](server-core-modules.md) | `webui-bom`, `webui-common`, `webui-protocol`, `webui-session`, `webui-gateway`, `webui-conflation`, `webui-command`, `webui-security`, `webui-observability` |
| [server-data-modules.md](server-data-modules.md) | transport SPI/impls, datasource SPI + TCK, view engine, metadata, repository SPI/SQL, audit, plugin host |
| [server-apps-and-plugins.md](server-apps-and-plugins.md) | the three Spring Boot assemblies; the four MVP plugins |
| [client-packages.md](client-packages.md) | `@soliscode/*` packages and `client/apps/dev-harness` |
| [examples-tools-deploy.md](examples-tools-deploy.md) | `examples/market-app`, `tools/loadgen`, `deploy/` |
| [demo-system-app.md](demo-system-app.md) | the `demo-system` demo application: `webui-datasource-system` (OSHI), `demo-system.json` + profile, client defaults, slices |

## Server module dependency diagram

Dependencies point downward only. Intra-layer edges exist only where a module card lists them;
cycles are forbidden (ArchUnit-enforced, see Layering rules).

```mermaid
flowchart TB
    subgraph L5["assemblies (Spring Boot)"]
        serverapp["webui-server-app<br/>(UI-server role)"]
        adapterapp["webui-adapter-app<br/>(adapter role)"]
        monolithapp["webui-monolith-app<br/>(both, inproc bus)"]
    end

    subgraph L4["composition"]
        gateway["webui-gateway"]
        pluginhost["webui-plugin-host"]
        plugins["plugins/*"]
    end

    subgraph L3["services"]
        session["webui-session"]
        viewengine["webui-view-engine"]
        conflation["webui-conflation"]
        command["webui-command"]
        metadata["webui-metadata"]
        repositorysql["webui-repository-sql"]
        audit["webui-audit"]
        transportinproc["webui-transport-inproc"]
        transportkafka["webui-transport-kafka"]
    end

    subgraph L2["contracts & cross-cutting"]
        protocol["webui-protocol"]
        transportspi["webui-transport-spi"]
        transporttck["webui-transport-tck"]
        datasourcespi["webui-datasource-spi"]
        datasourcetck["webui-datasource-tck"]
        repositoryspi["webui-repository-spi"]
        security["webui-security"]
        observability["webui-observability"]
    end

    subgraph L1["foundation"]
        common["webui-common"]
        bom["webui-bom<br/>(dependency versions only)"]
    end

    L5 --> L4
    L4 --> L3
    L3 --> L2
    L2 --> L1
```

Notable intra-layer edges (each justified on its card): `webui-session → webui-security`
(token re-validation on refresh) is layer-crossing and downward; within the services layer,
`webui-command → webui-metadata` (command declarations) and
`webui-transport-kafka → webui-protocol` (bus encoding); and within contracts,
`webui-datasource-tck → webui-datasource-spi` (the conformance kit tests the contract it ships beside,
ADR-0037), and `webui-transport-tck → webui-transport-spi` likewise. Those are the only allowed same/cross edges.

## Layering rules (server)

Enforced by ArchUnit tests in each module plus Maven enforcer rules in the parent POM
(doc 12 §Maven structure):

1. **SPI rule** — `webui-transport-spi`, `webui-datasource-spi`, `webui-repository-spi` depend
   on `webui-common` and nothing else in the repo. Their external surface is JDK + `jakarta`
   annotations only.
   **Two named exceptions, the test kits. `webui-datasource-tck`** (ADR-0037) depends on `webui-datasource-spi` and
   `webui-common`, and its external surface includes **JUnit at compile scope** — deliberately, because
   handing the kit's engine to its consumers is the module's whole purpose. `webui-transport-tck` is the same
   for `webui-transport-spi`. They are the only modules exempt from `ban-test-frameworks-outside-test-scope`,
   which lets that rule be absolute everywhere else.
2. **Assembly rule** — only `webui-server-app`, `webui-adapter-app`, `webui-monolith-app`
   depend on Spring Boot starters. Library modules use plain Spring (`spring-context`,
   `spring-jdbc`) and `jakarta` APIs so they stay framework-light.
3. **No cycles** — the module graph is a DAG; ArchUnit `slices().beCycleFree()` over
   `com.soliscode.webui.*`.
4. **Plugins** — plugin modules depend on `webui-datasource-spi` (+ `webui-common`
   transitively) only, plus `webui-datasource-tck` at **test** scope for the conformance kit
   (ADR-0037); everything else is shaded (see
   [server-apps-and-plugins.md](server-apps-and-plugins.md)).
5. **Generated code** — only `webui-protocol` contains generated Protobuf Java; no other module
   may declare a protobuf compile step.

## Client package dependency diagram

```mermaid
flowchart TB
    appshell["@soliscode/app-shell"]
    layout["layout"]
    components["components"]
    settings["settings"]
    theme["theme"]
    data["data"]
    connection["connection"]
    protocol["protocol"]

    appshell --> layout & components & settings & theme & data & connection
    layout --> theme & connection
    components --> data & theme & protocol
    settings --> theme & connection
    data --> connection & protocol
    connection --> protocol
```

Allowed edges (anything not listed is forbidden; enforced by `eslint-plugin-import` zone rules
and pnpm workspace `dependencies` review):

| Package | May depend on |
|---------|---------------|
| `@soliscode/protocol` | — (generated types + codec only) |
| `@soliscode/connection` | `protocol` |
| `@soliscode/data` | `connection`, `protocol` |
| `@soliscode/theme` | — |
| `@soliscode/components` | `data`, `theme`, `protocol` |
| `@soliscode/layout` | `connection`, `theme` |
| `@soliscode/settings` | `connection`, `theme` |
| `@soliscode/app-shell` | all of the above (composition root) |
| `client/apps/dev-harness` | any `@soliscode/*` package |

Corollaries: only `connection` touches the WebSocket/SharedWorker; only `app-shell` composes
the feature packages (`layout`, `components`, `settings` never import each other); React is a
peerDependency everywhere it appears, never bundled.
