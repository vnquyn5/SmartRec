/**
 * Automation Test Suite — Rate Limit (429 Too Many Requests) Toast Notification UI
 *
 * Run standalone (lightweight, no browser needed):
 *   node --test src/test/rateLimitToast.test.js
 */

import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import axios from "axios";

import {
  DEFAULT_RATE_LIMIT_RETRY_SECONDS,
  MAX_RATE_LIMIT_RETRY_SECONDS,
  MIN_RATE_LIMIT_RETRY_SECONDS,
  RATE_LIMIT_DEDUPE_KEY,
  buildRateLimitToastPayload,
  extractRateLimitQuota,
  formatRetryCountdown,
  parseRetryAfterSeconds,
  resolveRateLimitScopeLabel,
} from "../utils/rateLimitPolicy.js";
import { toAppError } from "../lib/http/errors.js";
import { toast, useToastStore } from "../store/toastStore.js";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const SRC_ROOT = path.resolve(__dirname, "..");

test("RL-01 [Retry-After Parser]: Parses delta-seconds, HTTP-date, X-RateLimit-Reset, body fallback, and safe clamps", () => {
  const nowMs = Date.parse("2026-12-01T10:00:00.000Z");

  // RFC 7231 delta-seconds
  assert.equal(parseRetryAfterSeconds({ "Retry-After": "45" }, {}, nowMs), 45);
  assert.equal(parseRetryAfterSeconds({ "retry-after": "12" }, {}, nowMs), 12);

  // RFC 7231 HTTP-date (90 seconds in the future)
  const futureDate = "Tue, 01 Dec 2026 10:01:30 GMT";
  assert.equal(parseRetryAfterSeconds({ "Retry-After": futureDate }, {}, nowMs), 90);

  // Past HTTP-date clamps to minimum 1s
  const pastDate = "Tue, 01 Dec 2026 09:55:00 GMT";
  assert.equal(
    parseRetryAfterSeconds({ "Retry-After": pastDate }, {}, nowMs),
    MIN_RATE_LIMIT_RETRY_SECONDS,
  );

  // X-RateLimit-Reset epoch seconds (75s in the future)
  const resetEpoch = Math.floor(nowMs / 1000) + 75;
  assert.equal(parseRetryAfterSeconds({ "X-RateLimit-Reset": String(resetEpoch) }, {}, nowMs), 75);

  // Relative X-RateLimit-Reset seconds
  assert.equal(parseRetryAfterSeconds({ "RateLimit-Reset": "25" }, {}, nowMs), 25);

  // Body fallback
  assert.equal(parseRetryAfterSeconds({}, { retryAfterSeconds: 18 }, nowMs), 18);

  // Excessive values clamp to MAX_RATE_LIMIT_RETRY_SECONDS
  assert.equal(
    parseRetryAfterSeconds({ "Retry-After": "999999" }, {}, nowMs),
    MAX_RATE_LIMIT_RETRY_SECONDS,
  );

  // Missing / invalid fallback to default 30s
  assert.equal(parseRetryAfterSeconds({}, {}, nowMs), DEFAULT_RATE_LIMIT_RETRY_SECONDS);
  assert.equal(
    parseRetryAfterSeconds({ "Retry-After": "invalid-date" }, {}, nowMs),
    DEFAULT_RATE_LIMIT_RETRY_SECONDS,
  );
});

test("RL-02 [Quota Extractor]: Reads X-RateLimit-Limit and X-RateLimit-Remaining case-insensitively", () => {
  const quota = extractRateLimitQuota({
    "X-RateLimit-Limit": "60",
    "x-ratelimit-remaining": "0",
  });
  assert.deepEqual(quota, { limit: 60, remaining: 0 });

  assert.deepEqual(extractRateLimitQuota({}), { limit: null, remaining: null });
});

test("RL-03 [Countdown Formatter]: Formats Vietnamese retry countdown strings accurately", () => {
  assert.equal(formatRetryCountdown(0), "0 giây");
  assert.equal(formatRetryCountdown(45), "45 giây");
  assert.equal(formatRetryCountdown(60), "1 phút");
  assert.equal(formatRetryCountdown(125), "2 phút 5 giây");
});

test("RL-04 [Scope Resolver]: Maps endpoints to friendly Vietnamese module labels", () => {
  assert.equal(resolveRateLimitScopeLabel("/api/auth/login"), "Đăng nhập");
  assert.equal(resolveRateLimitScopeLabel("/api/auth/forgot-password"), "Xác thực OTP / Khôi phục mật khẩu");
  assert.equal(resolveRateLimitScopeLabel("/api/v1/upload/chunks"), "Tải lên tệp");
  assert.equal(resolveRateLimitScopeLabel("/api/v1/export/pdf"), "Xuất tài liệu");
  assert.equal(resolveRateLimitScopeLabel("/api/v1/meetings"), "Không gian cuộc họp");
  assert.equal(resolveRateLimitScopeLabel("/api/v1/unknown"), "Hệ thống SmartRec");
});

test("RL-05 [Axios 429 Error Mapping]: Extracts retryAfterSeconds, quota, and endpoint into AppError", () => {
  const config = { url: "/api/auth/login", headers: { "X-Request-Id": "req-429-1" } };
  const axiosErr = new axios.AxiosError(
    "Request failed with status code 429",
    "ERR_BAD_REQUEST",
    config,
    null,
    {
      status: 429,
      statusText: "Too Many Requests",
      headers: {
        "Retry-After": "42",
        "X-RateLimit-Limit": "10",
        "X-RateLimit-Remaining": "0",
      },
      config,
      data: { message: "Too Many Requests" },
    },
  );

  const appError = toAppError(axiosErr);
  assert.equal(appError.kind, "http");
  assert.equal(appError.status, 429);
  assert.equal(appError.retryAfterSeconds, 42);
  assert.equal(appError.limit, 10);
  assert.equal(appError.remaining, 0);
  assert.equal(appError.endpoint, "/api/auth/login");
  assert.match(appError.message, /quá nhanh/i);
});

test("RL-06 [ToastStore rateLimit]: Creates 429 toast with live retryUntil metadata and suppresses bursts", () => {
  toast.clear();

  const payload = buildRateLimitToastPayload({
    retryAfterSeconds: 20,
    endpoint: "/api/v1/meetings",
    limit: 60,
    remaining: 0,
    nowMs: 1_700_000_000_000,
  });
  assert.equal(payload.dedupeKey, RATE_LIMIT_DEDUPE_KEY);
  assert.equal(payload.rateLimit.statusCode, 429);
  assert.equal(payload.rateLimit.retryUntil, 1_700_000_020_000);
  assert.equal(payload.rateLimit.scopeLabel, "Không gian cuộc họp");

  // Fire 5 burst 429 events -> only 1 toast should be queued inside dedupe window
  const id1 = toast.rateLimit({ retryAfterSeconds: 25, endpoint: "/api/auth/login", limit: 5, remaining: 0 });
  const id2 = toast.rateLimit({ retryAfterSeconds: 25, endpoint: "/api/auth/login", limit: 5, remaining: 0 });
  const id3 = toast.rateLimit({ retryAfterSeconds: 25, endpoint: "/api/auth/login", limit: 5, remaining: 0 });

  assert.ok(id1);
  assert.equal(id2, null);
  assert.equal(id3, null);

  const [stored] = useToastStore.getState().toasts;
  assert.equal(stored.rateLimit.statusCode, 429);
  assert.equal(stored.rateLimit.scopeLabel, "Đăng nhập");
  assert.equal(stored.rateLimit.limit, 5);
  assert.equal(stored.rateLimit.remaining, 0);
  assert.ok(stored.rateLimit.retryUntil > Date.now());
  toast.clear();
});

test("RL-07 [FE Integration Contract]: Interceptor emits 429 rateLimit toast (even on auth routes) & UI renders badge + countdown", () => {
  const interceptorSource = fs.readFileSync(
    path.join(SRC_ROOT, "lib/http/interceptors.js"),
    "utf8",
  );
  assert.ok(interceptorSource.includes("status === 429"));
  assert.ok(interceptorSource.includes('authEvents.emit("rate-limited"'));
  assert.ok(interceptorSource.includes("toast.rateLimit(rateLimitInfo)"));

  const containerSource = fs.readFileSync(
    path.join(SRC_ROOT, "components/common/ToastContainer.jsx"),
    "utf8",
  );
  assert.ok(containerSource.includes('data-testid="rate-limit-countdown"'));
  assert.ok(containerSource.includes("toast-rate-limit"));
  assert.ok(containerSource.includes("formatRetryCountdown"));
  assert.ok(containerSource.includes("smartrec:simulate-rate-limit"));
});

