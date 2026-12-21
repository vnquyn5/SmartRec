/**
 * Automation Test Suite — Task 7.2:
 * Axios 401 Unauthorized Interceptor, Single-Flight Refresh, Retry Loop Guard & Session Expiry Redirect Policy
 *
 * Run standalone (lightweight, no browser or backend needed):
 *   node --test src/test/axios401Interceptor.test.js
 */

import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import axios from "axios";

function createMemoryStorage() {
  const map = new Map();
  return {
    getItem: (key) => (map.has(key) ? map.get(key) : null),
    setItem: (key, value) => map.set(key, String(value)),
    removeItem: (key) => map.delete(key),
    clear: () => map.clear(),
  };
}

if (typeof globalThis.sessionStorage === "undefined") {
  globalThis.sessionStorage = createMemoryStorage();
}

const { attachHttpInterceptors } = await import("../lib/http/interceptors.js");
const {
  consumeSessionExpiredNotice,
  consumeSessionReturnUrl,
  isAuthEndpoint,
  persistSessionExpiredNotice,
  persistSessionReturnUrl,
  resolveSessionExpiryReason,
  splitReturnUrl,
} = await import("../utils/sessionExpiryPolicy.js");

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const SRC_ROOT = path.resolve(__dirname, "..");

function createMockHarness(adapterFn) {
  let accessToken = "expired-access-token";
  let refreshToken = "valid-refresh-token";
  const tokenSubscribers = new Set();
  const emittedEvents = [];
  const toastCalls = [];

  const tokenStoreRef = {
    get: () => accessToken,
    set: (next) => {
      accessToken = next;
      tokenSubscribers.forEach((fn) => fn(next));
    },
    subscribe: (fn) => {
      tokenSubscribers.add(fn);
      return () => tokenSubscribers.delete(fn);
    },
  };

  const refreshTokenStoreRef = {
    get: () => refreshToken,
    set: (next) => {
      refreshToken = next;
    },
  };

  const authEventsRef = {
    emit: (eventName, payload) => emittedEvents.push({ eventName, payload }),
  };

  const toastRef = {
    show: (type, payload) => toastCalls.push({ type, payload }),
    rateLimit: (payload) => toastCalls.push({ type: "rateLimit", payload }),
  };

  const client = axios.create({
    baseURL: "http://mock.local",
    adapter: adapterFn,
  });

  const detach = attachHttpInterceptors(client, {
    tokenStoreRef,
    refreshTokenStoreRef,
    authEventsRef,
    toastRef,
  });

  return {
    client,
    detach,
    tokenStoreRef,
    refreshTokenStoreRef,
    emittedEvents,
    toastCalls,
  };
}

function createAxiosErrorResponse(config, status, data = {}) {
  return new axios.AxiosError(
    `Request failed with status code ${status}`,
    "ERR_BAD_RESPONSE",
    config,
    null,
    {
      status,
      statusText: "Error",
      headers: {},
      config,
      data,
    },
  );
}

test("INT401-01 [Auto Refresh & Retry]: Refreshes access token on 401 and transparently retries original request", async () => {
  let refreshCalls = 0;
  let meetingCalls = 0;

  const harness = createMockHarness(async (config) => {
    if (config.url === "/api/auth/refresh-token") {
      refreshCalls += 1;
      return {
        status: 200,
        statusText: "OK",
        headers: {},
        config,
        data: { accessToken: "fresh-access-token", refreshToken: "fresh-refresh-token" },
      };
    }

    if (config.url === "/meetings") {
      meetingCalls += 1;
      if (config.headers.Authorization === "Bearer expired-access-token") {
        throw createAxiosErrorResponse(config, 401, { message: "JWT expired" });
      }
      if (config.headers.Authorization === "Bearer fresh-access-token") {
        return {
          status: 200,
          statusText: "OK",
          headers: {},
          config,
          data: { content: [{ id: "m-1" }] },
        };
      }
    }

    throw createAxiosErrorResponse(config, 500);
  });

  try {
    const result = await harness.client.get("/meetings");
    assert.deepEqual(result, { content: [{ id: "m-1" }] });
    assert.equal(refreshCalls, 1);
    assert.equal(meetingCalls, 2);
    assert.equal(harness.tokenStoreRef.get(), "fresh-access-token");
    assert.equal(harness.refreshTokenStoreRef.get(), "fresh-refresh-token");
    assert.equal(harness.emittedEvents.length, 0);
  } finally {
    harness.detach();
  }
});

test("INT401-02 [Single-Flight Lock]: 5 concurrent 401 requests trigger only ONE refresh-token call", async () => {
  let refreshCalls = 0;

  const harness = createMockHarness(async (config) => {
    if (config.url === "/api/auth/refresh-token") {
      refreshCalls += 1;
      await new Promise((resolve) => setTimeout(resolve, 25));
      return {
        status: 200,
        statusText: "OK",
        headers: {},
        config,
        data: { accessToken: "shared-new-token" },
      };
    }

    if (config.headers.Authorization !== "Bearer shared-new-token") {
      throw createAxiosErrorResponse(config, 401, { message: "Token expired" });
    }

    return {
      status: 200,
      statusText: "OK",
      headers: {},
      config,
      data: { ok: true, url: config.url },
    };
  });

  try {
    const results = await Promise.all([
      harness.client.get("/meetings/1"),
      harness.client.get("/meetings/2"),
      harness.client.get("/meetings/3"),
      harness.client.get("/meetings/4"),
      harness.client.get("/meetings/5"),
    ]);

    assert.equal(refreshCalls, 1, "Refresh endpoint must only be invoked once");
    assert.equal(results.length, 5);
    assert.ok(results.every((r) => r.ok === true));
    assert.equal(harness.emittedEvents.length, 0);
  } finally {
    harness.detach();
  }
});

test("INTGET-01 [Safe GET Coalescing]: identical in-flight GETs share one request while mutations remain separate", async () => {
  let getCalls = 0;
  let postCalls = 0;
  const harness = createMockHarness(async (config) => {
    if (config.method === "get") getCalls += 1;
    if (config.method === "post") postCalls += 1;
    await new Promise((resolve) => setTimeout(resolve, 20));
    return { status: 200, statusText: "OK", headers: {}, config, data: { ok: true } };
  });

  try {
    const [left, right] = await Promise.all([
      harness.client.get("/meetings", { params: { page: 0, size: 10 } }),
      harness.client.get("/meetings", { params: { size: 10, page: 0 } }),
    ]);
    assert.deepEqual(left, { ok: true });
    assert.deepEqual(right, { ok: true });
    assert.equal(getCalls, 1);

    await Promise.all([
      harness.client.post("/meetings/1/process", {}),
      harness.client.post("/meetings/1/process", {}),
    ]);
    assert.equal(postCalls, 2);
  } finally {
    harness.detach();
  }
});

test("INT429-01 [Retry-After Cooldown]: a 429 does not retry the failed mutation and delays later GENERAL requests", async () => {
  let mutationCalls = 0;
  let followupStartedAt = 0;
  const harness = createMockHarness(async (config) => {
    if (config.method === "post") {
      mutationCalls += 1;
      throw createAxiosErrorResponse(config, 429, { message: "rate limited", retryAfterSeconds: 1 });
    }
    followupStartedAt = Date.now();
    return { status: 200, statusText: "OK", headers: {}, config, data: { ok: true } };
  });

  try {
    const rejectedAt = Date.now();
    await assert.rejects(() => harness.client.post("/meetings/1/process", {}));
    await harness.client.get("/meetings");
    assert.equal(mutationCalls, 1);
    assert.ok(followupStartedAt - rejectedAt >= 900, "follow-up waits for the one-second Retry-After");
  } finally {
    harness.detach();
  }
});

test("INT429-02 [Upload Cooldown Isolation]: upload Retry-After does not delay unrelated GENERAL traffic", async () => {
  let getStartedAt = 0;
  const harness = createMockHarness(async (config) => {
    if (config.url === "/meetings/upload") {
      throw createAxiosErrorResponse(config, 429, { message: "rate limited", retryAfterSeconds: 1 });
    }
    getStartedAt = Date.now();
    return { status: 200, statusText: "OK", headers: {}, config, data: { ok: true } };
  });

  try {
    await assert.rejects(() => harness.client.post("/meetings/upload", {}));
    const startedAt = Date.now();
    await harness.client.get("/meetings");
    assert.ok(getStartedAt - startedAt < 500, "GENERAL request is not held by upload Retry-After");
  } finally {
    harness.detach();
  }
});

test("INT401-03 [Deduplicated Session Expiry]: Clears tokens and emits session-expired ONCE when refresh fails across burst 401s", async () => {
  const harness = createMockHarness(async (config) => {
    if (config.url === "/api/auth/refresh-token") {
      await new Promise((resolve) => setTimeout(resolve, 15));
      throw createAxiosErrorResponse(config, 401, {
        code: "TOKEN_REVOKED",
        message: "Refresh token invalidated",
      });
    }
    throw createAxiosErrorResponse(config, 401, { message: "Unauthorized" });
  });

  try {
    const settled = await Promise.allSettled([
      harness.client.get("/meetings"),
      harness.client.get("/folders"),
      harness.client.get("/user/me"),
      harness.client.get("/trash"),
    ]);

    assert.ok(settled.every((r) => r.status === "rejected"));
    assert.equal(harness.tokenStoreRef.get(), null);
    assert.equal(harness.refreshTokenStoreRef.get(), null);

    const expiredEvents = harness.emittedEvents.filter(
      (ev) => ev.eventName === "session-expired",
    );
    assert.equal(expiredEvents.length, 1, "session-expired must be emitted only once");
    assert.match(expiredEvents[0].payload.reason, /thu hồi/i);

    // After user logs back in with a fresh token, guard resets cleanly
    harness.tokenStoreRef.set("relogged-token");
    await assert.rejects(() => harness.client.get("/meetings"));
    const expiredEventsAfterRelogin = harness.emittedEvents.filter(
      (ev) => ev.eventName === "session-expired",
    );
    assert.equal(expiredEventsAfterRelogin.length, 2);
  } finally {
    harness.detach();
  }
});

test("INT401-04 [Retry Loop Guard]: Stops retrying if retried request STILL returns 401 and triggers session-expired", async () => {
  let refreshCalls = 0;
  let endpointCalls = 0;

  const harness = createMockHarness(async (config) => {
    if (config.url === "/api/auth/refresh-token") {
      refreshCalls += 1;
      return {
        status: 200,
        statusText: "OK",
        headers: {},
        config,
        data: { accessToken: "revoked-immediately-token" },
      };
    }
    endpointCalls += 1;
    throw createAxiosErrorResponse(config, 401, {
      code: "TOKEN_VERSION_MISMATCH",
      message: "Session invalidated on server",
    });
  });

  try {
    await assert.rejects(() => harness.client.get("/meetings"));
    assert.equal(refreshCalls, 1, "Must not loop refresh calls");
    assert.equal(endpointCalls, 2, "Original attempt + 1 retry only");
    assert.equal(harness.tokenStoreRef.get(), null);
    assert.equal(
      harness.emittedEvents.filter((e) => e.eventName === "session-expired").length,
      1,
    );
  } finally {
    harness.detach();
  }
});

test("INT401-05 [Auth Endpoint Bypass]: Login/Register 401 errors NEVER trigger token refresh or session-expired redirect", async () => {
  let refreshCalls = 0;
  const harness = createMockHarness(async (config) => {
    if (config.url === "/api/auth/refresh-token") {
      refreshCalls += 1;
    }
    throw createAxiosErrorResponse(config, 401, { message: "Sai email hoặc mật khẩu" });
  });

  try {
    await assert.rejects(() =>
      harness.client.post("/api/auth/login", { email: "a@b.com", passWord: "wrong" }),
    );
    assert.equal(refreshCalls, 0);
    assert.equal(harness.emittedEvents.length, 0);
    assert.equal(isAuthEndpoint("/api/auth/login"), true);
    assert.equal(isAuthEndpoint("/api/auth/forgot-password"), true);
    assert.equal(isAuthEndpoint("/api/v1/meetings"), false);
  } finally {
    harness.detach();
  }
});

test("INT401-06 [Session Expiry Policy & Redirect Recovery]: Classifies 401 reasons and persists safe returnUrl across reload", () => {
  assert.match(
    resolveSessionExpiryReason({ response: { data: { code: "TOKEN_REVOKED" } } }),
    /thu hồi/i,
  );
  assert.match(
    resolveSessionExpiryReason({ response: { data: { code: "ACCOUNT_DISABLED" } } }),
    /vô hiệu hóa/i,
  );
  assert.match(resolveSessionExpiryReason({}), /hết hạn/i);

  const storage = createMemoryStorage();
  const saved = persistSessionReturnUrl("/meeting/abc-123", "?tab=summary", storage);
  assert.equal(saved, "/meeting/abc-123?tab=summary");
  assert.deepEqual(splitReturnUrl(saved), {
    pathname: "/meeting/abc-123",
    search: "?tab=summary",
  });
  assert.equal(consumeSessionReturnUrl(storage), "/meeting/abc-123?tab=summary");
  assert.equal(consumeSessionReturnUrl(storage), "/");
  assert.deepEqual(splitReturnUrl("/meeting/abc-123?tab=summary&access_token=secret"), {
    pathname: "/meeting/abc-123",
    search: "?tab=summary",
  });

  // Open redirect attempt must collapse to "/"
  assert.equal(persistSessionReturnUrl("//evil.example.com", "", storage), "/");

  persistSessionExpiredNotice("Phiên đã hết hạn", storage);
  assert.equal(consumeSessionExpiredNotice(storage), "Phiên đã hết hạn");
  assert.equal(consumeSessionExpiredNotice(storage), "");

  // Static contract check on SessionExpiryHandler & LoginForm
  const handlerSource = fs.readFileSync(
    path.join(SRC_ROOT, "features/auth/SessionExpiryHandler.jsx"),
    "utf8",
  );
  assert.ok(handlerSource.includes("persistSessionReturnUrl"));
  assert.ok(handlerSource.includes("redirectingRef"));
  assert.ok(handlerSource.includes('navigate("/login"'));

  const loginFormSource = fs.readFileSync(
    path.join(SRC_ROOT, "components/auth/LoginForm.jsx"),
    "utf8",
  );
  assert.ok(loginFormSource.includes("consumeSessionReturnUrl"));
});
