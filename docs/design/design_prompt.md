
# Goal
Develop a web-based application framework that supports real-time data updates. It should support
data-dense views and high-speed data updates. Example applications include:
- Financial market applications
- Dashboards
- Control systems

$ Performance targets (SLOs)
- all of the SLOs for the project should be documented in the design
- Support 500 active concurrent heavy users and 2,500 connected users per deployment.
- Support 4-8 top-level windows and 20-40 active panels per heavy user.
- Support 25k-100k subscribed rows/entities per heavy user.
- Support 100k/sec normal and 500k/sec peak inbound source updates per UI-server cluster.
- Support 5k/sec normal and 25k/sec peak logical row updates affecting a heavy user.
- Deliver browser updates using conflation/windowing, targeting 10-30 visual updates/sec under normal load.
- Keep visible market-data freshness p95 < 150 ms normal, p95 < 300 ms peak.
- Keep order/execution/blotter freshness p99 < 250 ms normal, p99 < 500 ms peak.
- Keep user input response p95 < 50 ms and p99 < 100 ms while streaming.
- Keep UI-server command-routing overhead p99 < 25 ms excluding downstream systems.
- Show command ack/reject p95 < 150 ms and p99 < 300 ms excluding downstream systems.
- Restore a saved workspace to interactive state in < 3 seconds and fully hydrated state in < 10 seconds.
- Reconnect/resume after transient disconnect in < 1 seconds with explicit gap/stale detection.
- During overload, preserve command responsiveness and correctness before visual update fidelity.

## General
### Architecture
- web client connects to a UI server.
- Single persistent connection to the back end (UI server)
    - Data and commands flow bidirectionally over the connection
    - Multiple connections only for performance/responsiveness reasons (e.g. commands and data separately)
- minimize the cpu and memory load on the client.
- Use only Open Source Initiative (OSI) approved libraries.
### Features
- Dynamically Scalable
- Rolling releases with minimal client downtime (e.g. rolling updates)
- Application definition is metadata that is sent to the web client
    - Application definition is a JSON file that describes the application.
    - Enable deployment of new views at run time.
- support for real-time streaming data updates (e.g. publish/subscribe)
- support for on-demand data queries
- support for multiple data formats for client connection (e.g. JSON, Protobuf, etc.)

## Front-End
### Architecture
- Reactive application framework
- Support real-time data updates
- Minimize the load on the client through data windowing.
- Multiple panels in multiple top-level windows
    - Top-level windows share a single connection
- Observability
    - Server-side logging
    - Server-side metrics
    - Record user actions and store in the server for support and auditing. 
- Target standard browsers
    - Chrome, Edge, Safari, Firefox 
- Support web applications
  - Electron, OpenFin, Interop, etc.
  - Support alternate implementations and additional functionality.
- User-customizable layout
- Multiple customizable themes
   - Color themes that support light and dark mode
   - Spacing themes (e.g. compact, normal, spacious)
   - Color and spacing themes are independent of each other
- Support for tables
    - Efficient real-time updates
    - Sorting, filtering, searching.
    - Customizable column layout
    - Editable Columns
    - Column Groups
    - Hierarchical data display
       - Expand/collapse rows
- Support for charts
   - Charts should support efficient real-time updates
   - Support for a large variety of chart types
- Support for text/code editors
- support for fields and forms
- support for alerts and notifications
   - notifications displayed as toasts
   - notification panel with table of recent notifications
- support for sounds
   - sounds have defaults and are user-customizable
- Secure communication between the client and the server
- Secure login and logout
   - supports multiple authentication providers
   - default to KeyCloak for testing but support other providers
- Common settings framework
   - Global settings available through top-level window menu
   - Views can contribute their own settings to the global settings framework
   - views can also make their settings available in the panel settings menu

## Backend
- Support multiple data sources
    - On-Demand Data Sources
        - SQL databases, Document Databases, Time Series Databases, NoSQL databases, Graph databases
        - REST APIs
    - Real-Time streaming data sources 
        - Messaging systems (e.g. Kafka, RabbitMQ, etc.)
    - Data sources added using a plugin framework
    - Support for virtual tables by combining multiple data sources
        - Support for basic operations (e.g. filtering, joining, sorting, aggregations)
        - Defined using metadata so new tables can be created at run time.
- Support multiple data formats
- Throttling and coalescing of data updates
    - per-client connection (outbound)
    - per-source (inbound)
- Full observability support
    - logging
    - metrics
    - tracing

# Tech Stack
## Requirements
- Java 25
- Spring Boot 
- Slf4j
- Micrometer
- Junit/Mockito

## Preferences (for discussion)
- React
- Typescript
- Ant Design
- Apache ECharts
- Graphana (for internal monitoring of metrics)
- maven

# Project
The project will be a multi-module project with a mono-repo that contains the implementation of both
the font end web client and the back-end server.

## Folder Layout
Design documents kept in the docs/design folder, using the following structure:
|| Folder                 || Files                                 ||
|| ---------------------- || --------------------------------------||
|| docs/design/system     ||  architecture and general design docs || 
|| docs/design/features   ||  features specifications              || 
|| docs/design/decisions  ||  architecture design records (ADR)    || 
|| docs/design/components ||  component designs                    ||
|| docs/design/modules    ||  module designs                       || 

## Versioning and Source Control
The project will use semantic versioning.
Source code control will use Gitlab (once the design is finalized)
  - git@gitlab.com:soliscode/soliscode-webui.git
Tasks will be recorded in gitlab issues (once the design is finalized).

# Expected Output

Produce a complete design suitable for driving implementation. Include:

1. Executive summary and explicit assumptions.
2. MVP scope, later phases, and out-of-scope items.
3. Measurable non-functional requirements.
4. System architecture with component responsibilities.
5. Frontend architecture, state model, layout/windowing model, and rendering strategy.
6. Backend architecture, service boundaries, data-source plugin SPI, and virtual table model.
7. Metadata schema with JSON examples.
8. Bidirectional client/server protocol with message examples.
9. Security/authentication/authorization design.
10. Observability and audit design.
11. Deployment, scaling, rolling upgrade, and failure recovery design.
12. Monorepo/module layout for Java, Spring Boot, React, TypeScript, and Maven.
13. Testing strategy: unit, integration, performance, browser, security.
14. ADRs for major choices.
15. Implementation plan with sequenced tasks and acceptance criteria.
16. Open questions and risks.

