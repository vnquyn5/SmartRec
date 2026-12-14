/**
 * Automation Test Suite — Task 6.7:
 * [FE WORKSPACE] UI Toast Notifications & Session Expiry Handler
 *
 * Run standalone (lightweight, no browser needed):
 *   node --test src/test/toastAndSessionExpiry.test.js
 */

import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import axios from "axios";

// Lightweight in-memory sessionStorage shim for Node environment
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

const { toast, useToastStore } = await import("../store/toastStore.js");
const { toAppError } = await import("../lib/http/errors.js");
const { tokenStore, refreshTokenStore, authEvents } = await import(
  "../lib/auth/tokenStore.js"
);
const { MAX_VISIBLE_TOASTS, TOAST_TYPES, toUserErrorNotification } =
  await import("../utils/toastPolicy.js");

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const SRC_ROOT = path.resolve(__dirname, "..");

function makeFakeJwt(expSeconds) {
  const header = Buffer.from(JSON.stringify({ alg: "HS256", typ: "JWT" })).toString("base64url");
  const payload = Buffer.from(JSON.stringify({ sub: "user-1", exp: expSeconds })).toString("base64url");
  return `${header}.${payload}.signature`;
}

function makeAxiosHttpError(status, data = {}, config = {}) {
  const err = new axios.AxiosError(`Request failed with status code ${status}`, "ERR_BAD_RESPONSE", config, null, {
    status,
    statusText: "Error",
    headers: {},
    config,
    data,
  });
  return err;
}

test("AUTO-01 [ToastStore]: Supports success, info, warning, error, dismiss, and clear lifecycle", () => {
  toast.clear();

  const id1 = toast.success({ title: "Thành công", message: "Đã sao chép liên kết." });
  const id2 = toast.info({ title: "Thông tin", message: "Đang xử lý cuộc họp." });
  const id3 = toast.warning({ title: "Cảnh báo", message: "Phiên sắp hết hạn." });
  const id4 = toast.error({ title: "Lỗi", message: "Không thể xóa cuộc họp." });

  const state = useToastStore.getState();
  assert.equal(state.toasts.length, 4);
  assert.deepEqual(
    state.toasts.map((t) => t.type),
    [TOAST_TYPES.SUCCESS, TOAST_TYPES.INFO, TOAST_TYPES.WARNING, TOAST_TYPES.ERROR],
  );
  assert.ok(id1 && id2 && id3 && id4);

  toast.dismiss(id2);
  assert.equal(useToastStore.getState().toasts.length, 3);
  assert.equal(
    useToastStore.getState().toasts.some((t) => t.id === id2),
    false,
  );

  toast.clear();
  assert.equal(useToastStore.getState().toasts.length, 0);
});

test("AUTO-02 [ToastStore]: Deduplicates repeated error toasts and caps stack at MAX_VISIBLE_TOASTS", () => {
  toast.clear();

  // Simulate 5 simultaneous failing requests with same dedupeKey
  const ids = [];
  for (let i = 0; i < 5; i += 1) {
    ids.push(
      toast.error({
        title: "Mất kết nối máy chủ",
        message: "Không thể kết nối Backend.",
        dedupeKey: "http:network-error",
      }),
    );
  }

  assert.ok(ids[0], "First toast must be created");
  assert.deepEqual(ids.slice(1), [null, null, null, null], "Duplicates inside window must be suppressed");
  assert.equal(useToastStore.getState().toasts.length, 1);

  // Push 6 distinct toasts to verify MAX_VISIBLE_TOASTS cap
  toast.clear();
  for (let i = 1; i <= 6; i += 1) {
    toast.info({ title: `Item ${i}`, message: `Body ${i}` });
  }
  const visible = useToastStore.getState().toasts;
  assert.equal(visible.length, MAX_VISIBLE_TOASTS);
  assert.deepEqual(
    visible.map((t) => t.title),
    ["Item 3", "Item 4", "Item 5", "Item 6"],
  );
  toast.clear();
});

test("AUTO-03 [ToastStore Security]: Redacts Bearer tokens & presigned query secrets before storing", () => {
  toast.clear();

  toast.error({
    title: "Lỗi tải tệp",
    message: "Failed with Bearer eyJhbGciOiJIUzI1NiJ9.abc.xyz and ?X-Amz-Signature=topsecret123",
  });

  const [stored] = useToastStore.getState().toasts;
  assert.ok(!stored.message.includes("eyJhbGciOiJIUzI1NiJ9"));
  assert.ok(!stored.message.includes("topsecret123"));
  assert.ok(stored.message.includes("[REDACTED]"));
  toast.clear();
});

test("AUTO-04 [HTTP Error Mapper]: Normalizes Axios 401/403/429/500, timeout, network, and cancel errors", () => {
  const err401 = toAppError(makeAxiosHttpError(401));
  assert.equal(err401.kind, "http");
  assert.equal(err401.status, 401);
  assert.match(err401.message, /hết hạn/i);

  const err403 = toAppError(makeAxiosHttpError(403));
  assert.equal(err403.status, 403);
  assert.match(err403.message, /không có quyền/i);

  const err429 = toAppError(makeAxiosHttpError(429));
  assert.equal(err429.status, 429);
  assert.match(err429.message, /quá nhanh/i);

  const err500 = toAppError(makeAxiosHttpError(500, { message: "NullPointerException internal" }));
  assert.equal(err500.status, 500);
  assert.ok(!err500.message.includes("NullPointerException"));
  assert.match(err500.message, /máy chủ tạm thời gián đoạn/i);

  const timeoutErr = toAppError(new axios.AxiosError("timeout", "ECONNABORTED"));
  assert.equal(timeoutErr.kind, "timeout");
  assert.equal(toUserErrorNotification(timeoutErr).type, TOAST_TYPES.WARNING);

  const networkErr = toAppError(new axios.AxiosError("Network Error", "ERR_NETWORK"));
  assert.equal(networkErr.kind, "network");
  assert.equal(toUserErrorNotification(networkErr).type, TOAST_TYPES.ERROR);

  const cancelErr = toAppError(new axios.CanceledError("canceled"));
  assert.equal(cancelErr.kind, "canceled");
  assert.equal(toUserErrorNotification(cancelErr), null);
});

test("AUTO-05 [Auth TokenStore & Session Events]: Tracks JWT expiry and delivers session-expired / forbidden payloads", () => {
  const futureExp = Math.floor(Date.now() / 1000) + 3600;
  const pastExp = Math.floor(Date.now() / 1000) - 60;

  tokenStore.set(makeFakeJwt(futureExp));
  assert.equal(tokenStore.isExpired(), false);

  tokenStore.set(makeFakeJwt(pastExp));
  assert.equal(tokenStore.isExpired(), true);

  refreshTokenStore.set("refresh-tok-1");
  assert.equal(refreshTokenStore.get(), "refresh-tok-1");
  refreshTokenStore.set(null);
  assert.equal(refreshTokenStore.get(), null);

  const received = [];
  const unsubscribe = authEvents.on((eventName, payload) => {
    received.push({ eventName, payload });
  });

  authEvents.emit("forbidden", { status: 403, message: "Không đủ quyền" });
  authEvents.emit("session-expiring-soon", { message: "Còn 60 giây" });
  authEvents.emit("session-expired", { reason: "Token revoked" });
  unsubscribe();
  authEvents.emit("session-expired", { reason: "Should not be received after unsubscribe" });

  assert.equal(received.length, 3);
  assert.equal(received[0].eventName, "forbidden");
  assert.equal(received[0].payload.status, 403);
  assert.equal(received[1].eventName, "session-expiring-soon");
  assert.equal(received[2].eventName, "session-expired");
  assert.equal(received[2].payload.reason, "Token revoked");

  tokenStore.set(null);
});

test("AUTO-06 [FE Integration Contract]: Workspace removes window.alert and wires ToastContainer + SessionExpiryHandler", () => {
  const workspaceSource = fs.readFileSync(
    path.join(SRC_ROOT, "pages/workspace/WorkspacePage.jsx"),
    "utf8",
  );
  assert.equal(
    workspaceSource.includes("window.alert("),
    false,
    "WorkspacePage must not contain blocking window.alert calls",
  );
  assert.ok(workspaceSource.includes("toast.success("));
  assert.ok(workspaceSource.includes("toast.error("));
  assert.ok(workspaceSource.includes("toast.info("));
  assert.ok(workspaceSource.includes("silentErrorToast: true"));

  const appSource = fs.readFileSync(path.join(SRC_ROOT, "App.jsx"), "utf8");
  assert.ok(appSource.includes("<SessionExpiryHandler />"));
  assert.ok(appSource.includes("<ToastContainer />"));

  const requireAuthSource = fs.readFileSync(
    path.join(SRC_ROOT, "features/auth/RequireAuth.jsx"),
    "utf8",
  );
  assert.ok(requireAuthSource.includes('status === "session-expired"'));
  assert.match(
    requireAuthSource,
    /status === "session-expired"\)\s*\{\s*return null;/,
    "Protected route content must unmount immediately after session expiry",
  );

  const loginFormSource = fs.readFileSync(
    path.join(SRC_ROOT, "components/auth/LoginForm.jsx"),
    "utf8",
  );
  assert.ok(loginFormSource.includes("sanitizeReturnUrl("));
  assert.ok(loginFormSource.includes("navigate(returnDestination"));

  const loginPageSource = fs.readFileSync(
    path.join(SRC_ROOT, "pages/auth/LoginPage.jsx"),
    "utf8",
  );
  assert.ok(loginPageSource.includes("consumeSessionExpiredNotice"));
  assert.ok(loginPageSource.includes("sr-auth-warning-banner"));
});
