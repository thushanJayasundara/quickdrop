#!/usr/bin/env bash
# Adds the service-account clients (and the frontend's address) to an ALREADY RUNNING Keycloak.
# Needed once: Keycloak imports quickdrop-realm.json only when the realm does not exist yet,
# so clients added to the file later are not picked up by an existing installation.
# Local development only (fixed dev secret).
#
# Usage: ./infra/keycloak/add-service-clients.sh
#        KEYCLOAK_ADMIN_PASSWORD=yourpassword ./infra/keycloak/add-service-clients.sh
set -euo pipefail
cd "$(dirname "$0")/.."

docker compose -f docker-compose.yml exec -T \
  -e ADMIN_USER="${KEYCLOAK_ADMIN_USER:-admin}" -e ADMIN_PASSWORD="${KEYCLOAK_ADMIN_PASSWORD:-admin}" \
  keycloak sh -ec '
  KC=/opt/keycloak/bin/kcadm.sh
  if ! $KC config credentials --server http://localhost:8080 --realm master --user "$ADMIN_USER" --password "$ADMIN_PASSWORD" >/dev/null; then
    echo "ERROR: cannot log in to Keycloak as $ADMIN_USER. Use the admin password you set, e.g." >&2
    echo "  KEYCLOAK_ADMIN_PASSWORD=... ./infra/keycloak/add-service-clients.sh" >&2
    exit 1
  fi
  if $KC get clients -r quickdrop -q clientId=replenishment-service --fields clientId | grep -q replenishment-service; then
    echo "replenishment-service client already exists"
  else
    $KC create clients -r quickdrop \
      -s clientId=replenishment-service -s enabled=true -s publicClient=false \
      -s secret=replenishment-dev-secret -s serviceAccountsEnabled=true \
      -s standardFlowEnabled=false -s directAccessGrantsEnabled=false
    echo "replenishment-service client created"
  fi
  # The React app (frontend, :3000) logs in through the BFF too: Keycloak must accept its return address.
  # (Double quotes inside: this whole block is one single-quoted sh -c string.)
  BFF_ID=$($KC get clients -r quickdrop -q clientId=bff-gateway --fields id --format csv --noquotes)
  $KC update clients/$BFF_ID -r quickdrop \
    -s "redirectUris=[\"http://localhost:8080/*\",\"http://localhost:3000/*\"]" \
    -s "attributes.\"post.logout.redirect.uris\"=http://localhost:8080/*##http://localhost:3000/*"
  echo "bff-gateway client accepts http://localhost:3000 (frontend)"
'
