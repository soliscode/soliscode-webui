# Chart types: Line, Bar, Area

**Phase:** MVP. **Binding:** cartesian (the base case).
Part of the charts feature area ([../charts.md](../charts.md) — the shared behavior IS most of
these types' spec); T-numbers are globally scoped to the charts area.

## Functional behavior

- T1. MVP chart types: `line`, `bar`, `area`, and `candlestick` (OHLC — its per-type behaviors
  are T17, [candlestick.md](candlestick.md)), each with multi-series support and a time or
  category x-axis; `area` is `line` with a fill. Append vs update semantics follow the x
  binding ([../charts.md](../charts.md) T5); the `seriesKey` fan-out (T10),
  zoom/crosshair/legend interactions (T11–T13), and theming (T15) apply unchanged to the
  types this doc owns.

## Consumers

Everywhere — the Market watchlist price chart, demo-system's per-core CPU (line) and memory
(area) charts, and the dev-harness suites.
