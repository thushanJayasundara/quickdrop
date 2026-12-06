# catalog-service (Kotlin · Ktor)

Products, the price of each product in each store, campaigns and automatic near-expiry markdowns.
It answers "what does this cost right now?" for other services (gRPC `GetPrices`) and tells
everyone when a price moves (`PriceChanged` on `catalog.prices`).

Ports: HTTP **8086**, gRPC **9086** (see `docs/architecture.md`).

## Pricing rules (the domain, C1)

```
base 2.49 €  ───────────────────────┐
campaign "Weekend" −20 % → 1.99 €  ─┼──▶  lowest wins → 1.74 € (markdown)
markdown −30 % (lot near expiry) → 1.74 € ─┘
```

| Rule | Where |
|---|---|
| Money is a `Cents` value class (a `Long` at runtime), never a Double | `Cents.kt` |
| Percent off rounds **down** to the cent (1.393 € → 1.39 €) | `Cents.percentOff` |
| **Lowest price wins, discounts never stack.** Tie → base, then campaign, then markdown, so the label is stable | `PriceCalculator` |
| Never below 1 cent; any single discount at most 90 % | `PriceCalculator`, `Discount`, `MarkdownRule` |
| Campaign window is half-open `[startsAt, endsAt)`; `storeId = null` means every store | `Campaign` |
| Markdown rules are tiered per category ("≤ 2 days −30 %, last day −50 %"), deepest match wins | `MarkdownPolicy` |
| A markdown lasts until the end of the lot's best-before day in the store's time zone; expired lots get none | `MarkdownPolicy.markdownFor` |
| One markdown per lot; a repeated or shallower event changes nothing (Kafka redelivers) | `StorePrice.addMarkdown` |
| Every change returns a new copy with `version + 1`; nothing changed → same object, no event | `StorePrice` |
| `PriceChange` (→ history row + `PriceChanged` event) only when the **selling** price moves | `StorePrice.recompute` |
| "Was" price on a sale = lowest price of the previous 30 days (EU Omnibus Directive) | `ReferencePrice` |

**Simplification:** a markdown lowers the price of the product in that store, not of the single
lot. A real store prints a markdown label on the item instead. Good enough to show the loop
inventory → `LotNearExpiry` → catalog → `PriceChanged`.

## Build plan

| Step | What | Status |
|---|---|---|
| C1 | Domain: money, products, campaigns, markdown policy, store price, reference price + unit tests | done |
| C2 | Use cases, Postgres (JDBC + Flyway), price history, outbox for `PriceChanged`, Testcontainers | next |
| C3 | Kafka consumer for `LotNearExpiry` (idempotent, DLQ); repricing scheduler for campaign start/end and markdown expiry; inventory-service starts emitting `LotNearExpiry` | |
| C4 | gRPC `GetPrices` server (JWT checked), Ktor REST API for buyers (prices, campaigns, rules) | |
| C5 | Metrics, Dockerfile, CI, compose entry, Prometheus job, `requests.http` demo | |

## Run the tests

Gradle must run on Java 21 (the Kotlin 2.1 plugin cannot read the version string of Java 25):

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)   # macOS, once per terminal
./gradlew test               # unit tests, no Docker
./gradlew check              # + integration tests (from C2, Docker needed)
```
