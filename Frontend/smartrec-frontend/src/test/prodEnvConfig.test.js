/**
 * Automation Test Suite — Task 6.11:
 * [FE WORKSPACE & BA] Production Environment Config & Handover Package Prep
 *
 * Run standalone (lightweight, no browser needed):
 *   node --test src/test/prodEnvConfig.test.js
 */

import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

import {
  DEFAULT_API_TIMEOUT_MS,
  DEFAULT_DEV_API_BASE_URL,
  MAX_API_TIMEOUT_MS,
  MIN_API_TIMEOUT_MS,
  buildFrontendEnvConfig,
  deriveWebSocketUrl,
  validateProductionEnv,
} from "../config/env.js";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const PROJECT_ROOT = path.resolve(__dirname, "../..");

function parseDotEnv(content) {
  const map = {};
  for (const line of content.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#")) continue;
    const eq = trimmed.indexOf("=");
    if (eq <= 0) continue;
    map[trimmed.slice(0, eq).trim()] = trimmed.slice(eq + 1).trim();
  }
  return map;
}

test("ENV-01 [Config Normalization]: Strips trailing slashes, derives WS URL, clamps timeout, and toggles debug flag by env", () => {
  const devCfg = buildFrontendEnvConfig({});
  assert.equal(devCfg.apiBaseUrl, DEFAULT_DEV_API_BASE_URL);
  assert.equal(devCfg.wsUrl, "http://localhost:8082/ws-stomp");
  assert.equal(devCfg.apiTimeoutMs, DEFAULT_API_TIMEOUT_MS);
  assert.equal(devCfg.enableDebugEvents, true);

  const prodCfg = buildFrontendEnvConfig({
    VITE_APP_ENV: "production",
    VITE_API_BASE_URL: "https://api.smartrec.vn/api/v1///",
    VITE_API_TIMEOUT_MS: "9999999",
    VITE_GOOGLE_CLIENT_ID: "pub-client-id.apps.googleusercontent.com",
  });
  assert.equal(prodCfg.isProd, true);
  assert.equal(prodCfg.apiBaseUrl, "https://api.smartrec.vn/api/v1");
  assert.equal(prodCfg.wsUrl, "https://api.smartrec.vn/ws-stomp");
  assert.equal(prodCfg.apiTimeoutMs, MAX_API_TIMEOUT_MS);
  assert.equal(prodCfg.enableDebugEvents, false);

  const lowTimeout = buildFrontendEnvConfig({ VITE_API_TIMEOUT_MS: "100" });
  assert.equal(lowTimeout.apiTimeoutMs, MIN_API_TIMEOUT_MS);
  assert.equal(
    deriveWebSocketUrl("https://meeting.smartrec.vn/api/v1/"),
    "https://meeting.smartrec.vn/ws-stomp",
  );
});

test("ENV-02 [Valid Production Env]: Accepts clean HTTPS production config with zero errors and zero warnings", () => {
  const result = validateProductionEnv({
    VITE_APP_ENV: "production",
    VITE_API_BASE_URL: "https://api.smartrec.example.com/api/v1",
    VITE_WS_URL: "https://api.smartrec.example.com/ws-stomp",
    VITE_API_TIMEOUT_MS: "50000",
    VITE_GOOGLE_CLIENT_ID: "12345.apps.googleusercontent.com",
    VITE_ENABLE_DEBUG_EVENTS: "false",
  });

  assert.equal(result.valid, true);
  assert.deepEqual(result.errors, []);
  assert.deepEqual(result.warnings, []);
});

test("ENV-03 [Production Guardrails]: Rejects localhost URLs, malformed endpoints, and out-of-range timeouts", () => {
  const result = validateProductionEnv({
    VITE_API_BASE_URL: "http://localhost:8082/api/v1",
    VITE_WS_URL: "http://127.0.0.1:8082/ws-stomp",
    VITE_API_TIMEOUT_MS: "500",
    VITE_ENABLE_DEBUG_EVENTS: "true",
  });

  assert.equal(result.valid, false);
  assert.ok(result.errors.some((e) => e.includes("VITE_API_BASE_URL")));
  assert.ok(result.errors.some((e) => e.includes("VITE_WS_URL")));
  assert.ok(result.errors.some((e) => e.includes("VITE_API_TIMEOUT_MS")));
  assert.ok(result.warnings.some((w) => w.includes("VITE_ENABLE_DEBUG_EVENTS")));
});

test("ENV-04 [Zero-Secret Policy]: Blocks secret key names and token-like values in VITE_* variables", () => {
  const result = validateProductionEnv({
    VITE_API_BASE_URL: "https://api.smartrec.example.com/api/v1",
    VITE_JWT_SECRET: "super-secret-signing-key",
    VITE_CUSTOM_KEY: "hf_AbCdEfGhIjKlMnOpQrStUvWx",
  });

  assert.equal(result.valid, false);
  assert.ok(result.errors.some((e) => e.includes("VITE_JWT_SECRET")));
  assert.ok(result.errors.some((e) => e.includes("VITE_CUSTOM_KEY")));
});

test("ENV-05 [Handover Package Contract]: Verifies all production config & handover deliverables exist and pass validation", () => {
  const requiredFiles = [
    ".env.example",
    ".env.production.example",
    "nginx.production.conf",
    "Dockerfile.production",
    "HANDOVER_PACKAGE_DRAFT.md",
    "scripts/verify-prod-env.mjs",
  ];

  for (const rel of requiredFiles) {
    const full = path.join(PROJECT_ROOT, rel);
    assert.equal(fs.existsSync(full), true, `Missing deliverable file: ${rel}`);
  }

  const prodTemplateContent = fs.readFileSync(
    path.join(PROJECT_ROOT, ".env.production.example"),
    "utf8",
  );
  const prodReport = validateProductionEnv(parseDotEnv(prodTemplateContent));
  assert.equal(prodReport.valid, true, `Production template failed validation: ${prodReport.errors.join("; ")}`);

  const nginxContent = fs.readFileSync(
    path.join(PROJECT_ROOT, "nginx.production.conf"),
    "utf8",
  );
  assert.ok(nginxContent.includes("try_files $uri $uri/ /index.html;"));
  assert.ok(nginxContent.includes("X-Content-Type-Options"));
  assert.ok(nginxContent.includes("immutable"));

  const handoverDoc = fs.readFileSync(
    path.join(PROJECT_ROOT, "HANDOVER_PACKAGE_DRAFT.md"),
    "utf8",
  );
  assert.ok(handoverDoc.includes("VITE_API_BASE_URL"));
  assert.ok(handoverDoc.includes("nginx.production.conf"));
  assert.ok(handoverDoc.includes("Dockerfile.production"));
  assert.ok(handoverDoc.includes("Runbook"));
});

test("ENV-06 [Official .env.production]: Exists, points to official HTTPS API domain without localhost/placeholder/secrets", () => {
  const prodEnvPath = path.join(PROJECT_ROOT, ".env.production");
  assert.equal(fs.existsSync(prodEnvPath), true, "Missing .env.production deliverable");

  const parsed = parseDotEnv(fs.readFileSync(prodEnvPath, "utf8"));
  const report = validateProductionEnv(parsed);

  assert.equal(report.valid, true, `Errors: ${report.errors.join("; ")}`);
  assert.deepEqual(report.warnings, [], `Unexpected warnings: ${report.warnings.join("; ")}`);
  assert.equal(parsed.VITE_APP_ENV, "production");
  assert.ok(parsed.VITE_API_BASE_URL.startsWith("https://"));
  assert.ok(!parsed.VITE_API_BASE_URL.includes("example.com"));
  assert.ok(!parsed.VITE_API_BASE_URL.includes("localhost"));
  assert.ok(parsed.VITE_WS_URL.startsWith("https://"));
  assert.equal(parsed.VITE_ENABLE_DEBUG_EVENTS, "false");
});

