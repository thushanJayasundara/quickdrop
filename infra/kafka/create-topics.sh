#!/bin/bash
# Creates the quickdrop Kafka topics (idempotent). Runs once from the kafka-init container.
set -euo pipefail

BOOTSTRAP="kafka:9092"
PARTITIONS=3

TOPICS=(
  fulfillment.orders
  inventory.stock
  replenishment.purchase-orders
  catalog.prices
  restaurant.orders
  courier.dispatch
  courier.locations
  user.profiles
)

for topic in "${TOPICS[@]}"; do
  for name in "$topic" "$topic.dlq"; do
    /opt/kafka/bin/kafka-topics.sh --bootstrap-server "$BOOTSTRAP" \
      --create --if-not-exists --topic "$name" \
      --partitions "$PARTITIONS" --replication-factor 1
  done
done

# A DLQ per consumer GROUP when several groups read one topic, so their poison never mixes.
for name in inventory.stock.catalog-service.dlq fulfillment.orders.courier-service.dlq \
            fulfillment.orders.notification-service.dlq courier.dispatch.notification-service.dlq \
            courier.locations.notification-service.dlq restaurant.orders.courier-service.dlq \
            courier.dispatch.order-service.dlq; do
  /opt/kafka/bin/kafka-topics.sh --bootstrap-server "$BOOTSTRAP" \
    --create --if-not-exists --topic "$name" \
    --partitions "$PARTITIONS" --replication-factor 1
done

echo "Topics ready:"
/opt/kafka/bin/kafka-topics.sh --bootstrap-server "$BOOTSTRAP" --list
