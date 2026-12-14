import test from "node:test";
import assert from "node:assert/strict";
import {
  DEFAULT_DEDUPE_WINDOW_MS,
  MAX_VISIBLE_TOASTS,
  TOAST_TYPES,
  enqueueToastItem,
  isPublicAuthOrGuestPath,
  redactSensitiveText,
  resolveHttpErrorMessage,
  sanitizeReturnUrl,
  shouldSuppressDuplicateToast,
  toUserErrorNotification,
} from "./toastPolicy.js";

test("TC01: Maps HTTP statuses, network, timeout, and canceled errors into user notifications", () => {
  assert.equal(toUserErrorNotification({ kind: "canceled" }), null);

  const networkNotif = toUserErrorNotification({ kind: "network" });
  assert.equal(networkNotif.type, TOAST_TYPES.ERROR);
  assert.equal(networkNotif.dedupeKey, "http:network-error");

  const timeoutNotif = toUserErrorNotification({ kind: "timeout" });
  assert.equal(timeoutNotif.type, TOAST_TYPES.WARNING);
  assert.equal(timeoutNotif.dedupeKey, "http:timeout-error");

  const expiredNotif = toUserErrorNotification({ kind: "http", status: 401 });
  assert.equal(expiredNotif.type, TOAST_TYPES.WARNING);
  assert.equal(expiredNotif.dedupeKey, "auth:session-expired");

  const forbiddenNotif = toUserErrorNotification({ kind: "http", status: 403 });
  assert.equal(forbiddenNotif.type, TOAST_TYPES.WARNING);
  assert.equal(forbiddenNotif.dedupeKey, "auth:forbidden");

  const rateLimitNotif = toUserErrorNotification({ kind: "http", status: 429 });
  assert.equal(rateLimitNotif.type, TOAST_TYPES.WARNING);
  assert.equal(rateLimitNotif.dedupeKey, "http:rate-limited");

  const serverNotif = toUserErrorNotification({ kind: "http", status: 503 });
  assert.equal(serverNotif.type, TOAST_TYPES.ERROR);
  assert.equal(serverNotif.dedupeKey, "http:server-503");
  assert.match(serverNotif.message, /máy chủ tạm thời gián đoạn/i);
});

test("TC02: Redacts sensitive query tokens and Bearer headers before displaying toast messages", () => {
  const raw =
    "Failed with Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig and ?X-Amz-Signature=supersecret&refresh_token=tok999";
  const cleaned = redactSensitiveText(raw);
  assert.ok(!cleaned.includes("eyJhbGciOiJIUzI1NiJ9"));
  assert.ok(!cleaned.includes("supersecret"));
  assert.ok(!cleaned.includes("tok999"));
  assert.ok(cleaned.includes("[REDACTED]"));

  const genericAxios = resolveHttpErrorMessage(404, "Request failed with status code 404");
  assert.match(genericAxios, /Không tìm thấy/i);
});

test("TC03: Suppresses duplicate toasts inside dedupe window and allows after expiry", () => {
  const recent = new Map();
  const key = "http:network-error";
  const t0 = 1_700_000_000_000;

  assert.equal(shouldSuppressDuplicateToast(recent, key, t0), false);
  recent.set(key, t0);

  assert.equal(
    shouldSuppressDuplicateToast(recent, key, t0 + DEFAULT_DEDUPE_WINDOW_MS - 100),
    true,
  );
  assert.equal(
    shouldSuppressDuplicateToast(recent, key, t0 + DEFAULT_DEDUPE_WINDOW_MS + 1),
    false,
  );
});

test("TC04: Caps visible toast queue at MAX_VISIBLE_TOASTS and replaces matching dedupeKey", () => {
  let queue = [];
  for (let i = 1; i <= 6; i += 1) {
    queue = enqueueToastItem(queue, { id: `t${i}`, message: `Msg ${i}` });
  }
  assert.equal(queue.length, MAX_VISIBLE_TOASTS);
  assert.deepEqual(
    queue.map((item) => item.id),
    ["t3", "t4", "t5", "t6"],
  );

  const replaced = enqueueToastItem(
    [
      { id: "a", dedupeKey: "k1", message: "old" },
      { id: "b", dedupeKey: "k2", message: "keep" },
    ],
    { id: "c", dedupeKey: "k1", message: "new" },
  );
  assert.equal(replaced.length, 2);
  assert.deepEqual(
    replaced.map((item) => item.id),
    ["b", "c"],
  );
});

test("TC05: Sanitizes post-login returnUrl and prevents open redirects or auth-page loops", () => {
  assert.equal(sanitizeReturnUrl("/workspace", "?q=sprint"), "/workspace?q=sprint");
  assert.equal(sanitizeReturnUrl("/meeting/42", ""), "/meeting/42");
  assert.equal(sanitizeReturnUrl("/login", ""), "/");
  assert.equal(sanitizeReturnUrl("/register", "?ref=1"), "/");
  assert.equal(sanitizeReturnUrl("/forgot-password", ""), "/");
  assert.equal(
    sanitizeReturnUrl("/meeting/42", "?tab=review&access_token=secret&X-Amz-Signature=sig&code=oauth"),
    "/meeting/42?tab=review",
  );
  assert.equal(sanitizeReturnUrl("//evil.example.com/phish", ""), "/");
  assert.equal(sanitizeReturnUrl("https://evil.example.com", ""), "/");
  assert.equal(sanitizeReturnUrl("/javascript:alert(1)", ""), "/");
});

test("TC06: Identifies public auth and guest share routes accurately", () => {
  assert.equal(isPublicAuthOrGuestPath("/login"), true);
  assert.equal(isPublicAuthOrGuestPath("/register"), true);
  assert.equal(isPublicAuthOrGuestPath("/shared/meeting/abc"), true);
  assert.equal(isPublicAuthOrGuestPath("/public/meeting/abc"), true);
  assert.equal(isPublicAuthOrGuestPath("/workspace"), false);
  assert.equal(isPublicAuthOrGuestPath("/history"), false);
});
