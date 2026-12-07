# The customer, picker and store ops app: built once, served by nginx.
#
# Stage 1 builds the static files (type-check + Vite). Stage 2 is a small nginx image that
# serves them and forwards everything that is not the app to the BFF gateway, exactly like the
# Vite dev server does in development: the browser only ever talks to one origin.

FROM node:22-alpine AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
RUN npm run build

# The unprivileged image runs nginx as a normal user and listens on 8080 instead of 80.
FROM nginxinc/nginx-unprivileged:1.27-alpine
# BFF_URL: where the gateway is. DNS_RESOLVER: Docker's DNS, so nginx looks the gateway up
# per request and starts even if the gateway is not up yet (127.0.0.11 inside Docker).
ENV BFF_URL=http://bff-gateway:8080 \
    DNS_RESOLVER=127.0.0.11
COPY nginx/default.conf.template /etc/nginx/templates/default.conf.template
COPY nginx/security-headers.conf /etc/nginx/snippets/security-headers.conf
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=3s --retries=3 CMD wget -q -O /dev/null http://127.0.0.1:8080/healthz || exit 1
