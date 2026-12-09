import react from "@vitejs/plugin-react";
import { defineConfig } from "vite";

export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      "/api/trading/v3": {
        target: process.env.TRADING_API_ORIGIN ?? "http://localhost:8080",
        ws: true,
      },
    },
  },
});
