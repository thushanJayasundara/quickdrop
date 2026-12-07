/// <reference types="vitest/config" />
import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// The browser only ever talks to this origin (localhost:3000). Everything that is not the app
// itself goes to the BFF gateway: API calls, the Keycloak login round trip, logout and the
// live-tracking WebSocket. changeOrigin stays false, so the gateway sees Host: localhost:3000
// and builds its login redirect back to this page. The page never sees a token.
const bff = "http://localhost:8080";
const toBff = { target: bff, changeOrigin: false };

export default defineConfig({
  plugins: [react()],
  server: {
    port: 3000,
    strictPort: true,
    proxy: {
      "/api": toBff,
      "/oauth2": toBff,
      "/login": toBff, // /login/oauth2/code/keycloak (the return from Keycloak)
      "/logout": toBff,
      "/ws": { ...toBff, ws: true },
    },
  },
  test: {
    environment: "jsdom",
    setupFiles: ["./src/test/setup.ts"],
    css: false,
  },
});
