#!/usr/bin/env bash
# Saved gRPC calls for inventory-service (local dev only).
# Logs in to Keycloak on every run, so the token never expires on you.
#
#   ./scripts/grpc.sh list                      list services and methods (no token)
#   ./scripts/grpc.sh health                    health check (no token)
#   ./scripts/grpc.sh receive [qty]             ADMIN: put milk on the shelf (default 10)
#   ./scripts/grpc.sh levels                    stock levels for milk
#   ./scripts/grpc.sh reserve [qty] [orderId]   reserve milk (default 3, new order id)
#   ./scripts/grpc.sh commit  [orderId]         commit (default: last reserved order)
#   ./scripts/grpc.sh release [orderId]         release (default: last reserved order)
#   ./scripts/grpc.sh noauth                    call without a token -> Unauthenticated
#
# Log in as someone else:  AS=customer ./scripts/grpc.sh receive   -> PermissionDenied
# Users: admin, customer, venue, picker, courier (all @quickdrop.dev, password "password")
set -euo pipefail

ADDR="${ADDR:-localhost:9088}"
KEYCLOAK="${KEYCLOAK:-http://localhost:8081}"
AS="${AS:-admin}"
STORE="11111111-1111-1111-1111-111111111111"   # demo store Vantaa-1
MILK="22222222-2222-2222-2222-222222222222"
SVC="inventory.v1.InventoryService"
LAST_ORDER_FILE="${TMPDIR:-/tmp}/quickdrop-last-order"

need() { command -v "$1" >/dev/null || { echo "missing: $1 (brew install $1)" >&2; exit 1; }; }
need grpcurl; need curl; need jq

token() {
  curl -s -X POST "$KEYCLOAK/realms/quickdrop/protocol/openid-connect/token" \
    -d grant_type=password -d client_id=quickdrop-dev-cli \
    -d "username=$AS@quickdrop.dev" -d password=password | jq -r '.access_token // empty'
}

call() { # call <method> <json>
  local t; t="$(token)"
  [ -n "$t" ] || { echo "login failed for $AS@quickdrop.dev (is Keycloak up on $KEYCLOAK?)" >&2; exit 1; }
  echo ">> $1 as $AS" >&2
  grpcurl -plaintext -H "authorization: Bearer $t" -d "$2" "$ADDR" "$SVC/$1"
}

last_order() { [ -f "$LAST_ORDER_FILE" ] && cat "$LAST_ORDER_FILE" || { echo "no order id given and none saved; run reserve first" >&2; exit 1; }; }

case "${1:-}" in
  list)    grpcurl -plaintext "$ADDR" list; grpcurl -plaintext "$ADDR" list "$SVC" ;;
  health)  grpcurl -plaintext "$ADDR" grpc.health.v1.Health/Check ;;
  receive) call ReceiveStock "{\"store_id\":\"$STORE\",\"product_id\":\"$MILK\",\"quantity\":${2:-10},\"expires_on\":\"$(date -v+14d +%F 2>/dev/null || date -d '+14 days' +%F)\"}" ;;
  levels)  call GetStockLevels "{\"store_id\":\"$STORE\",\"product_ids\":[\"$MILK\"]}" ;;
  reserve)
    order="${3:-$(uuidgen | tr 'A-Z' 'a-z')}"
    echo "$order" > "$LAST_ORDER_FILE"
    echo "order_id: $order" >&2
    call ReserveStock "{\"order_id\":\"$order\",\"store_id\":\"$STORE\",\"lines\":[{\"product_id\":\"$MILK\",\"quantity\":${2:-3}}]}" ;;
  commit)  call CommitReservation  "{\"order_id\":\"${2:-$(last_order)}\"}" ;;
  release) call ReleaseReservation "{\"order_id\":\"${2:-$(last_order)}\"}" ;;
  noauth)  grpcurl -plaintext -d "{\"store_id\":\"$STORE\"}" "$ADDR" "$SVC/GetStockLevels" ;;
  *) sed -n '2,16p' "$0"; exit 1 ;;
esac
