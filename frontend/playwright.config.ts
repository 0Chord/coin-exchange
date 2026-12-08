import { defineConfig } from "@playwright/test";

const fixturePort = Number(process.env.PLAYWRIGHT_FIXTURE_PORT ?? 17843);
const clientPort = Number(process.env.PLAYWRIGHT_CLIENT_PORT ?? 17844);
const fixture = "http://127.0.0.1:" + fixturePort;
const client = "http://127.0.0.1:" + clientPort;

export default defineConfig({
  testDir: "./tests",
  workers: 1,
  reporter: [["list"], ["html", { open: "never" }]],
  use: {
    baseURL: client,
    browserName: "chromium",
    launchOptions: {
      executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE_PATH,
    },
    trace: "retain-on-failure",
    screenshot: "only-on-failure",
  },
  webServer: [
    {
      command: "node tests/fixture-server.mjs",
      url: fixture + "/__fixture",
      env: { FIXTURE_PORT: String(fixturePort) },
    },
    {
      command: "npm run dev -- --host 127.0.0.1 --port " + clientPort + " --strictPort --bypass-lock",
      url: client,
      env: { TRADING_API_ORIGIN: fixture },
    },
  ],
});
