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

echo "Topics ready:"
/opt/kafka/bin/kafka-topics.sh --bootstrap-server "$BOOTSTRAP" --list
