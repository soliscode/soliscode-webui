# Panel pack type: `finance.candlestick`

**Phase:** first public release (#274, ADR-0045 D9). **Pack:** `finance`
(`client/packs/finance`; installed into `webui.packs.dir` like any pack, ADR-0046: Maven
`webui-pack-finance:zip` or npm `@soliscode/pack-finance`'s `dist/`). Before #274 this was
the core chart type `chartType: "candlestick"` (MVP, #55); publish now refuses that chart type, and
the `ohlc`/`volume` series bindings, with *"moved to the finance pack: use type finance.candlestick"*.

## Why it is a pack

The candlestick is the first panel built **only** on the public panel contract
(`@soliscode/panel-sdk`) and the shared modules (ECharts). A dependency-cruiser rule
(`packs-use-only-the-public-contract`) refuses any other import, so a building block the pack needs
that is not SDK API is a contract gap, closed in the SDK. Two such gaps closed with it:
`ctx.theme.echarts()` (the core charts' ECharts theme, including the canvas font, #225) and
`ctx.bound(slot)` (whether an optional slot is bound).

## Metadata (metadataVersion 1.22)

```json
"view": {
  "type": "finance.candlestick",
  "table": "ohlc-bars",
  "bind": { "time": "barStart", "open": "open", "high": "high", "low": "low", "close": "close",
            "volume": "volume", "series": "symbol" },
  "config": { "historyDepth": 500, "volumePane": true },
  "settingDefaults": { "finance.candlestick.upColor": "#1a9850" }
}
```

| Slot | Column types | Required | Meaning |
|---|---|---|---|
| `time` | `timestamp`, `int64` | yes | the bar's time. A timestamp is converted by the shell; an int64 is read as epoch **milliseconds** |
| `open`, `high`, `low`, `close` | `int64`, `float64`, `decimal` | yes | the bar |
| `volume` | `int64`, `float64`, `decimal` | no | the bar's volume, drawn in a pane below the candles |
| `series` | `string` | no | fans rows out: one candlestick series per row (at most 64), named by this value |

| Option | Type | Default | Meaning |
|---|---|---|---|
| `historyDepth` | integer 1..10000 | 500 | bars kept per series |
| `volumePane` | boolean | true | draw the volume pane when `volume` is bound |

| Setting | Type | Scopes | Default |
|---|---|---|---|
| `finance.candlestick.upColor` | color | global, app, panel | the theme's `--sc-chart-up`, then `--sc-up`, then `#1ea672` |
| `finance.candlestick.downColor` | color | global, app, panel | the theme's `--sc-chart-down`, then `--sc-down`, then `#dc2626` |

The settings appear in the panel's settings menu (ADR-0028); `settingDefaults` sets the panel's
starting value beneath every user scope (ADR-0045 D7).

**Only a paintable colour is used (#309).** A `color` setting accepts any string, and an app-scope value
or `settingDefaults` reaches every user of the app. ECharts writes series colours into its HTML tooltip
markers' `style` attribute, encoded for HTML only, so an unchecked value such as
`red;position:fixed;inset:0;z-index:2147483647` became injected CSS declarations in the page (measured
on the marker's style). The colours are now resolved by the finance pack's shared `sideColors` with
`canvasColor` (`src/side-colors.ts`, shared with the depth chart; see
[finance-depth-chart.md](finance-depth-chart.md), "Metadata"): a setting OR a theme token that a canvas
cannot paint is skipped, down the cascade to the fixed fallback, and what reaches ECharts is the
CANVAS's serialisation of the colour (e.g. `#rrggbb`, `rgba(…)`, `oklch(…)`, `color(srgb …)`),
never the input; with no 2D context nothing is paintable (tested).

The serialisation, not the check, is what makes it safe (stand-in code review of !486). A browser's
colour parser accepts CSS comments, so `rgb(1,2,3/*;position:fixed;inset:0*/)` and
`rgb(1,2,3/*"><img src=x onerror=…>*/)` parse as one colour in Chromium and WebKit (and
`red/*;position:fixed*/` in WebKit); passed through raw, the second injects markup through ECharts'
tooltip ARROW, which writes the colour unescaped when the tooltip is item-triggered. Their
serialisation is `#010203` in both engines (measured), so no comment, quote, `;` or unclosed function
can reach ECharts' HTML. The tooltip is also axis-triggered, which keeps colours out of the arrow
entirely; a test pins it. `currentColor` serialises as black (the probe canvas is not in the page).

Tests: a hostile setting and a hostile token leave no injected style in the tooltip; the comment
payload and a mixed-case hex reach ECharts as `#010203` and `#abcdef`, with no `<style>` in the page;
black and white reach the bars and the tooltip marker. The test context parses and serialises like a
canvas (comments ignored, its own serialisation read back). Mutations each turn a test red: no check,
the CSS-only check, unchecked tokens, the raw input passed on, and an item trigger.

## Behaviour

T17 (the charts area's number for the candlestick, kept as a test-traceability anchor):

- The SOURCE aggregates ticks into bars (for example the simulator's `ohlc-bars`, `barIntervalMs`); the
  client never aggregates. The shell's feed upserts by bar time (`upsert: "byX"`), so a row whose bar
  is still open replaces that bar, and a rollover starts a new one. Bars are never downsampled and
  never backfilled (ADR-0045 D3): the chart fills from live updates.
- A bar missing any of open/high/low/close is not drawn.
- The volume pane is a second grid below the candles, with a shared zoom and a linked axis pointer.
  It is drawn only for a single series: several series' volume bars would overlap on the one pane,
  as their candles already do. Each volume bar takes its candle's direction colour.
- Text, axes, grid lines, tooltip and font come from the shell's chart theme, so the panel matches the
  core charts, and follow a theme change without a remount.
- A hidden panel does not paint, and catches up when shown (as the core charts).
- What cannot work is shown in the panel by the shell (a missing required slot, a column of the wrong
  type, the pack failing to load), never a blank panel (ADR-0045 D8).

## Consumers

The dev-harness e2e suite: `tools/e2e-monolith.sh` installs the pack, and
`client/apps/dev-harness/e2e/chart.spec.ts` publishes `panel.candle-chart` (over the simulator's
`ohlc-bars`) through `/dev/metadata/extend`, since a bundled document never names a pack type.
