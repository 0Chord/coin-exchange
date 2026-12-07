import { defineConfig } from "vite";

export default defineConfig({
  server: {
    proxy: {
      "/api/trading/v3": {
        target: process.env.TRADING_API_ORIGIN ?? "http://localhost:8080",
        ws: true,
      },
    },
  },
});
