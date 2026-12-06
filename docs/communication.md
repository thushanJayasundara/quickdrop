# How the services talk to each other

quickdrop uses three ways of communicating. Each one has a single job:

| Type | Meaning | Used for |
|---|---|---|
| **REST** | "A person wants something." | Browser → bff-gateway → services |
| **gRPC** | "I need the answer right now." | One service asking another and waiting (Marts) |
| **Kafka** | "This happened, whoever cares can react." | Events between services (transactional outbox) |

## Map of the platform

```mermaid
flowchart TB
    react["React frontend<br/><small>browser · 3000</small>"]
    bff["bff-gateway<br/><small>cookie in, JWT out · 8080</small>"]
    kc["Keycloak<br/><small>login, issues JWT · 8081</small>"]

    react -- "REST (cookie)" --> bff
    bff -. login .-> kc

    subgraph services["Services: each one checks the JWT itself"]
        direction TB
        subgraph platform["Platform, restaurants, logistics"]
            direction LR
            user["user<br/><small>Java</small>"]
            venue["venue<br/><small>Kotlin</small>"]
            order["order<br/><small>Kotlin</small>"]
            courier["courier<br/><small>Go</small>"]
            notification["notification<br/><small>Java</small>"]
        end
        subgraph marts["Marts (dark store)"]
            direction LR
            catalog["catalog<br/><small>Kotlin</small>"]
            fulfillment["fulfillment<br/><small>Go</small>"]
            inventory["inventory<br/><small>Go</small>"]
            replenishment["replenishment<br/><small>Kotlin</small>"]
        end
    end

    bff -- "REST + JWT" --> services

    fulfillment == "gRPC GetPrices" ==> catalog
    fulfillment == "gRPC Reserve / Commit / Release" ==> inventory
    replenishment == "gRPC GetStockLevels" ==> inventory

    kafka[["Kafka<br/><small>fulfillment.orders · inventory.stock · courier.dispatch · ...</small>"]]
    services -- "publish (outbox relay)" --> kafka
    kafka -- consume --> services

    linkStyle 0,2 stroke:#378ADD,stroke-width:2px
    linkStyle 3,4,5 stroke:#1D9E75,stroke-width:3px
    linkStyle 6,7 stroke:#D85A30,stroke-width:2px
```

- The browser only ever talks to the **BFF**. It holds an HttpOnly cookie, never a JWT.
- The BFF attaches the JWT to each call it forwards. Every service checks that token itself (defence in depth).
- gRPC appears only where one service must wait for another's answer before it can go on.
- Everything else is loosely coupled through **Kafka**. A service saves its event in its `outbox` table in the same transaction as its own data, and a relay publishes it.

## One grocery order, end to end

```mermaid
sequenceDiagram
    autonumber
    participant BFF as bff-gateway
    participant F as fulfillment
    participant I as inventory
    participant K as Kafka
    participant C as courier

    BFF->>F: REST POST /orders (customer)
    F->>I: gRPC ReserveStock
    I-->>F: reserved
    I-)K: StockReserved (inventory.stock)
    F-)K: OrderPlaced (fulfillment.orders)
    BFF->>F: REST picker marks order packed
    F->>I: gRPC CommitReservation
    F-)K: OrderPacked (fulfillment.orders)
    K-)C: OrderPacked → assign nearest courier
```

Why each step uses the type it does:

- **Steps 2–3 and 7 are gRPC.** Fulfillment can't accept the order until it knows the stock is really reserved, so it waits for the answer.
- **Steps 4, 5, 8 and 9 are Kafka.** Fulfillment doesn't need to know who reacts to `OrderPacked`. courier-service, notification-service and later replenishment can all subscribe without any change to fulfillment.
- **Steps 1 and 6 are REST.** People start these actions: the customer places the order, and the picker presses "packed".

See [architecture.md §3](architecture.md#3-communication) for the full list of gRPC calls and Kafka topics.
