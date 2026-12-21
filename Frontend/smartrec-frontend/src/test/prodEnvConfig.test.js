import test from "node:test";
import assert from "node:assert/strict";
import {
  DEFAULT_API_TIMEOUT_MS,
  DEFAULT_DEV_API_BASE_URL,
  MAX_API_TIMEOUT_MS,
  MIN_API_TIMEOUT_MS,
  buildFrontendEnvConfig,
  deriveWebSocketUrl,
  validateProductionEnv,
} from "../config/env.js";

test("ENV-01: development config keeps local defaults and derives the STOMP endpoint", () => {
  const config = buildFrontendEnvConfig({});
  assert.equal(config.apiBaseUrl, DEFAULT_DEV_API_BASE_URL);
  assert.equal(config.wsUrl, "http://localhost:8082/ws-stomp");
  assert.equal(config.apiTimeoutMs, DEFAULT_API_TIMEOUT_MS);
  assert.equal(config.enableDebugEvents, true);
  assert.equal(deriveWebSocketUrl("https://api.example.com/api/v1/"), "https://api.example.com/ws-stomp");
  assert.equal(deriveWebSocketUrl(""), "");
});

test("ENV-02: production config never invents API or WebSocket addresses", () => {
  const config = buildFrontendEnvConfig({
    MODE: "production",
    PROD: true,
    VITE_ENABLE_DEBUG_EVENTS: "true",
  });
  assert.equal(config.isProd, true);
  assert.equal(config.apiBaseUrl, "");
  assert.equal(config.wsUrl, "");
  assert.equal(config.enableDebugEvents, false);
  const stagingConfig = buildFrontendEnvConfig({ MODE: "staging" });
  assert.equal(stagingConfig.apiBaseUrl, "");
  assert.equal(stagingConfig.wsUrl, "");
  assert.ok(validateProductionEnv({ MODE: "production" }).errors.includes(
    "VITE_API_BASE_URL is required for Production.",
  ));
});

test("ENV-03: production config validates explicit public URLs and bounded timeouts", () => {
  const result = validateProductionEnv({
    VITE_API_BASE_URL: "https://api.example.com/api/v1",
    VITE_WS_URL: "https://api.example.com/ws-stomp",
    VITE_API_TIMEOUT_MS: "50000",
    VITE_GOOGLE_CLIENT_ID: "public-client-id.apps.exampleusercontent.com",
    VITE_ENABLE_DEBUG_EVENTS: "false",
  });
  assert.equal(result.valid, true);
  assert.deepEqual(result.errors, []);
  assert.deepEqual(result.warnings, []);

  assert.equal(MIN_API_TIMEOUT_MS, 5_000);
  assert.equal(MAX_API_TIMEOUT_MS, 300_000);
  const clamped = buildFrontendEnvConfig({ VITE_API_TIMEOUT_MS: "999999" });
  assert.equal(clamped.apiTimeoutMs, MAX_API_TIMEOUT_MS);
});

test("ENV-04: production validator rejects private hosts, embedded secrets, and secret variables", () => {
  const result = validateProductionEnv({
    VITE_API_BASE_URL: "https://user:password@10.20.30.40/api/v1?access_key=secret",
    VITE_WS_URL: "wss://[fd00::1]/ws-stomp",
    VITE_API_TOKEN: "opaque-value",
    VITE_CUSTOM_SETTING: "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.abcdEFGHijklmnop",
    VITE_API_TIMEOUT_MS: "500",
  });
  assert.equal(result.valid, false);
  assert.ok(result.errors.some((message) => message.includes("private IP")));
  assert.ok(result.errors.some((message) => message.includes("credentials or sensitive query")));
  assert.ok(result.errors.some((message) => message.includes("VITE_API_TOKEN")));
  assert.ok(result.errors.some((message) => message.includes("token-like value")));
  assert.ok(!result.errors.some((message) => message.includes("abcdEFGHijklmnop")));
  assert.ok(result.errors.some((message) => message.includes("VITE_API_TIMEOUT_MS")));
});
