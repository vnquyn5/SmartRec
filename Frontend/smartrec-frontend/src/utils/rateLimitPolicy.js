import { TOAST_TYPES, redactSensitiveText } from "./toastPolicy.js";

export const DEFAULT_RATE_LIMIT_RETRY_SECONDS = 30;
export const MIN_RATE_LIMIT_RETRY_SECONDS = 1;
export const MAX_RATE_LIMIT_RETRY_SECONDS = 3600;
export const RATE_LIMIT_DEDUPE_KEY = "http:rate-limited";

function readHeaderCaseInsensitive(headers, targetName) {
  if (!headers || typeof headers !== "object") return undefined;
  if (typeof headers.get === "function") {
    const val = headers.get(targetName);
    if (val !== null && val !== undefined) return val;
  }
  const lowerTarget = targetName.toLowerCase();
  for (const [key, value] of Object.entries(headers)) {
    if (key.toLowerCase() === lowerTarget && value !== undefined && value !== null) {
      return value;
    }
  }
  return undefined;
}

function clampRetrySeconds(seconds) {
  const rounded = Math.ceil(Number(seconds));
  if (!Number.isFinite(rounded) || rounded <= 0) {
    return DEFAULT_RATE_LIMIT_RETRY_SECONDS;
  }
  return Math.min(
    MAX_RATE_LIMIT_RETRY_SECONDS,
    Math.max(MIN_RATE_LIMIT_RETRY_SECONDS, rounded),
  );
}

/**
 * Extracts Retry-After delay in seconds from HTTP 429 headers or response body.
 * Supports RFC 7231 Retry-After (delta-seconds or HTTP-date), X-RateLimit-Reset,
 * RateLimit-Reset, X-Retry-After, and JSON body retryAfter fields.
 */
export function parseRetryAfterSeconds(headers = {}, body = {}, nowMs = Date.now()) {
  const retryAfterHeader =
    readHeaderCaseInsensitive(headers, "retry-after") ??
    readHeaderCaseInsensitive(headers, "x-retry-after");

  if (retryAfterHeader !== undefined && retryAfterHeader !== "") {
    const trimmed = String(retryAfterHeader).trim();
    if (/^\d+(\.\d+)?$/.test(trimmed)) {
      return clampRetrySeconds(Number(trimmed));
    }
    const parsedDateMs = Date.parse(trimmed);
    if (!Number.isNaN(parsedDateMs)) {
      const deltaSeconds = Math.ceil((parsedDateMs - nowMs) / 1000);
      if (deltaSeconds > 0) {
        return clampRetrySeconds(deltaSeconds);
      }
      return MIN_RATE_LIMIT_RETRY_SECONDS;
    }
  }

  const resetHeader =
    readHeaderCaseInsensitive(headers, "x-ratelimit-reset") ??
    readHeaderCaseInsensitive(headers, "ratelimit-reset");

  if (resetHeader !== undefined && resetHeader !== "") {
    const numericReset = Number(String(resetHeader).trim());
    if (Number.isFinite(numericReset) && numericReset > 0) {
      // Epoch seconds (e.g., 1796117500) vs relative seconds (e.g., 45)
      if (numericReset > 1_000_000_000) {
        const deltaSeconds = Math.ceil(numericReset - nowMs / 1000);
        return deltaSeconds > 0
          ? clampRetrySeconds(deltaSeconds)
          : MIN_RATE_LIMIT_RETRY_SECONDS;
      }
      return clampRetrySeconds(numericReset);
    }
  }

  const bodyCandidate =
    body?.retryAfterSeconds ?? body?.retryAfter ?? body?.retry_after;
  if (bodyCandidate !== undefined && bodyCandidate !== null && bodyCandidate !== "") {
    const numericBody = Number(bodyCandidate);
    if (Number.isFinite(numericBody) && numericBody > 0) {
      return clampRetrySeconds(numericBody);
    }
  }

  return DEFAULT_RATE_LIMIT_RETRY_SECONDS;
}

export function extractRateLimitQuota(headers = {}) {
  const rawLimit =
    readHeaderCaseInsensitive(headers, "x-ratelimit-limit") ??
    readHeaderCaseInsensitive(headers, "ratelimit-limit");
  const rawRemaining =
    readHeaderCaseInsensitive(headers, "x-ratelimit-remaining") ??
    readHeaderCaseInsensitive(headers, "ratelimit-remaining");

  const limit = Number.isFinite(Number(rawLimit)) && rawLimit !== "" ? Number(rawLimit) : null;
  const remaining =
    Number.isFinite(Number(rawRemaining)) && rawRemaining !== ""
      ? Number(rawRemaining)
      : null;

  return { limit, remaining };
}

export function formatRetryCountdown(totalSeconds) {
  const safeSeconds = Math.max(0, Math.ceil(Number(totalSeconds) || 0));
  if (safeSeconds < 60) {
    return `${safeSeconds} giây`;
  }
  const minutes = Math.floor(safeSeconds / 60);
  const seconds = safeSeconds % 60;
  if (seconds === 0) {
    return `${minutes} phút`;
  }
  return `${minutes} phút ${seconds} giây`;
}

export function resolveRateLimitScopeLabel(endpoint = "") {
  const url = String(endpoint || "").toLowerCase();
  if (url.includes("/auth/login") || url.includes("/auth/google")) {
    return "Đăng nhập";
  }
  if (url.includes("otp") || url.includes("forgot-password") || url.includes("reset-password")) {
    return "Xác thực OTP / Khôi phục mật khẩu";
  }
  if (url.includes("/auth/register")) {
    return "Đăng ký tài khoản";
  }
  if (url.includes("/upload") || url.includes("/chunks")) {
    return "Tải lên tệp";
  }
  if (url.includes("/export")) {
    return "Xuất tài liệu";
  }
  if (url.includes("/share")) {
    return "Chia sẻ cuộc họp";
  }
  if (url.includes("/meetings") || url.includes("/jobs")) {
    return "Không gian cuộc họp";
  }
  return "Hệ thống SmartRec";
}

export function buildRateLimitToastPayload({
  retryAfterSeconds = DEFAULT_RATE_LIMIT_RETRY_SECONDS,
  endpoint = "",
  limit = null,
  remaining = null,
  serverMessage = "",
  nowMs = Date.now(),
} = {}) {
  const safeRetrySeconds = clampRetrySeconds(retryAfterSeconds);
  const scopeLabel = resolveRateLimitScopeLabel(endpoint);
  const cleanServerMessage = redactSensitiveText(serverMessage);
  const hasUsableServerMessage =
    Boolean(cleanServerMessage) &&
    cleanServerMessage.length <= 180 &&
    !/^Request failed with status code/i.test(cleanServerMessage) &&
    !/^Too Many Requests$/i.test(cleanServerMessage);

  const baseMessage = hasUsableServerMessage
    ? cleanServerMessage
    : `Bạn đã gửi quá nhiều yêu cầu tới khu vực "${scopeLabel}". Vui lòng tạm dừng và thử lại sau ${formatRetryCountdown(safeRetrySeconds)}.`;

  // Backend refill is minute-based; keep the notice through its reported retry window.
  const duration = Math.min(65_000, Math.max(6_500, safeRetrySeconds * 1000 + 1_000));

  return {
    type: TOAST_TYPES.WARNING,
    title: "Quá nhiều yêu cầu (429 Too Many Requests)",
    message: baseMessage,
    dedupeKey: RATE_LIMIT_DEDUPE_KEY,
    duration,
    rateLimit: {
      statusCode: 429,
      retryAfterSeconds: safeRetrySeconds,
      retryUntil: nowMs + safeRetrySeconds * 1000,
      scopeLabel,
      limit,
      remaining,
    },
  };
}
