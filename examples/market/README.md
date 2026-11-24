# Example: the market app

A trading desk built from **one metadata document and the finance pack** — no application code. It is
the first public release's proof that an application needs no client code (doc 16 G5): the document is
served by the stock shell (`client/apps/demo`), and the finance pack is installed the way an operator
installs any pack (ADR-0046).

## What it shows

Everything below is declared in [`metadata/market.json`](metadata/market.json):

| Panel | What it is |
|---|---|
| Watchlist | A streaming table of 20 simulated instruments. Selecting a row drives every linked panel. |
| Depth Ladder | The finance pack's price ladder. Click a **bid** to buy or an **ask** to sell at that price; re-centering pauses while the pointer is over it. |
| Candles | OHLC bars for the selected instrument (`finance.candlestick`). |
| Order Book | Bids and asks with cumulative size bars (`finance.order-book`). |
| Time & Sales | The tape for the selected instrument (`finance.time-and-sales`). |
| Depth Chart | Cumulative depth either side of the mid (`finance.depth-chart`). |
| Blotter | Orders and their fills, as a hierarchy; highlights the selected instrument's orders. |
| Order Entry | A form for the simulator's order command; accepted orders stream into the blotter. |

The first run opens all eight and links the six followers to the watchlist (`defaultWorkspace`, 1.24,
ADR-0049). The ladder's clicks are the application's own `cmd.limitOrder`, mapped onto the pack's `buy`
and `sell` intents (ADR-0048). The panel-event log is in the catalog (`chrome.eventLog`).

Unlink a finance panel and it keeps the instrument it was showing: its link rule declares
`onUnlink: "keep"` (1.25, ADR-0050), and the kept instrument is saved with the workspace, so it is still
there after a reload. Link it again and it follows the watchlist once more.

The data is the market simulator, one source for every table, so a symbol selected in the watchlist is
the same instrument in the book, the tape and the bars. With `"pricesFromBook": "true"` it is the same
market too: the watchlist price is the last trade, the bars are built from the tape, and a market order
fills at the book's best opposite price. Its scenario (20 instruments, a 10-level book, a
lively tape, 2-second bars, three fills per order) is the source's `config` in the document.

## Run it

From the repo root:

```sh
pnpm market
```

That builds the monolith jar, the finance pack and the shell's packages, installs the pack into a
scratch packs directory, starts the monolith with this document, and starts the shell on
<http://localhost:4174/shell.html>.
Ctrl-C stops both and removes the scratch packs directory. `SC_MARKET_SKIP_BUILD=1 pnpm market`
reuses the last build for a fast restart.

Or run the two halves yourself, as an operator would:

```sh
# 1. build and install the finance pack: its dist/ IS the install directory
pnpm turbo run build --filter=@soliscode/pack-finance
mkdir -p /tmp/packs/finance && cp client/packs/finance/dist/* /tmp/packs/finance/

# 2. the server: this document, those packs (`dev` = the accept-all dev login)
mvn -pl server/webui-monolith-app -am clean package -DskipTests
java -jar "$(tools/monolith-jar.sh)" --spring.profiles.active=dev \
  --webui.metadata.bundled=file:examples/market/metadata/market.json \
  --webui.packs.dir=/tmp/packs

# 3. the stock shell, after building the packages it imports
pnpm turbo run build --filter='demo^...'
pnpm --filter demo dev
```

## Tests

- `ExampleDocumentsTest` (server/webui-metadata) validates the document against the core view types
  and the checked-in pack declarations, as publish would.
- `pnpm --filter demo e2e:market` runs the functional suite against this exact setup: the first run and
  its links, a watchlist selection re-pointing every finance panel, order entry into the blotter, and a
  click on the ladder trading. It fails if the finance pack does not load.
