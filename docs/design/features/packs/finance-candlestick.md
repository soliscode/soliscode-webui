# Chart type: Candlestick

**Phase:** MVP (#55). **Binding:** cartesian + OHLC column quad.
Part of the charts feature area ([../charts.md](../charts.md) — shared streaming, zoom,
legend, status, and theming behavior apply); T-numbers are globally scoped to the charts area.

## Functional behavior

MVP membership is T1 ([line-bar-area.md](line-bar-area.md)); the per-type behaviors:

- T17. A candlestick series binds a complete OHLC quad
  (`series[].ohlc: { open, high, low, close }`) over the shared time x-axis, and may pair a
  `volume` column: the volume renders as a bottom-anchored bar pane in a second grid below the
  candles, kept in lockstep by a shared zoom and linked axis pointer (band geometry per
  #112/#117: [components/frontend/charts](../../components/frontend/charts.md)). Candles ride
  *update* semantics per bar ([../charts.md](../charts.md) T5); the SOURCE aggregates ticks
  into bars (e.g. the simulator's `barIntervalMs` dataSource option) — the client never
  aggregates. A single-key `seriesKey` fan-out (`seriesCap: 1`) registers its volume bar at
  runtime; multi-key fan-outs suppress volume (overlapping bars — #55). Up/down candle colors
  come from the active theme's token set ([../charts.md](../charts.md) T15).

## Consumers

The dev-harness chart suite over the simulator's real OHLC-bar source (`ohlc-bars`, M6.22/#55).
No demo-app consumer today — `demo.json` is narrowed to `prices`/`blotter` by design
([modules/demo-system-app](../../modules/demo-system-app.md) §serving path).
