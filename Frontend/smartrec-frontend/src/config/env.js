export const DEFAULT_DEV_API_BASE_URL = "http://localhost:8082/api/v1";
export const DEFAULT_API_TIMEOUT_MS = 50_000;
export const MIN_API_TIMEOUT_MS = 5_000;
export const MAX_API_TIMEOUT_MS = 300_000;

const FORBIDDEN_PUBLIC_SECRET_KEY_PATTERN =
  /(secret|password|private_key|jwt_secret|minio_secret|hf_token|api_secret)/i;

const FORBIDDEN_SECRET_VALUE_PATTERN =
  /^(?:hf_[A-Za-z0-9]{10,}|sk-[A-Za-z0-9]{16,}|ghp_[A-Za-z0-9]{16,}|AIza[0-9A-Za-z\-_]{20,})$/;

const LOCALHOST_HOST_PATTERN = /^https?:\/\/(?:localhost|127\.0\.0\.1|0\.0\.0\.0)(?::\d+)?(?:\/|$)/i;

function stripTrailingSlashes(url) {
  return String(url || "").trim().replace(/\/+$/, "");
}

function parseBooleanFlag(value, defaultValue = false) {
  if (value === undefined || value === null || value === "") return defaultValue;
  const normalized = String(value).trim().toLowerCase();
  if (["true", "1", "yes", "on"].includes(normalized)) return true;
  if (["false", "0", "no", "off"].includes(normalized)) return false;
  return defaultValue;
}

function parseTimeoutMs(value) {
  if (value === undefined || value === null || value === "") {
    return DEFAULT_API_TIMEOUT_MS;
  }
  const numeric = Number(value);
  if (!Number.isFinite(numeric)) return DEFAULT_API_TIMEOUT_MS;
  return Math.min(MAX_API_TIMEOUT_MS, Math.max(MIN_API_TIMEOUT_MS, Math.floor(numeric)));
}

export function deriveWebSocketUrl(apiBaseUrl) {
  const cleanBase = stripTrailingSlashes(apiBaseUrl || DEFAULT_DEV_API_BASE_URL);
  const hostRoot = cleanBase.replace(/\/api\/v1$/i, "");
  return `${hostRoot}/ws-stomp`;
}

export function buildFrontendEnvConfig(rawEnv = {}) {
  const mode = String(rawEnv.VITE_APP_ENV || rawEnv.MODE || "development").trim();
  const isProd = Boolean(rawEnv.PROD) || mode.toLowerCase() === "production";
  const isDev = Boolean(rawEnv.DEV) || (!isProd && mode.toLowerCase() === "development");

  const apiBaseUrl = stripTrailingSlashes(
    rawEnv.VITE_API_BASE_URL || DEFAULT_DEV_API_BASE_URL,
  );
  const wsUrl = stripTrailingSlashes(
    rawEnv.VITE_WS_URL || deriveWebSocketUrl(apiBaseUrl),
  );

  return Object.freeze({
    appName: String(rawEnv.VITE_APP_NAME || "SmartRec").trim(),
    appVersion: String(rawEnv.VITE_APP_VERSION || "1.0.0").trim(),
    appEnv: mode,
    isProd,
    isDev,
    apiBaseUrl,
    wsUrl,
    apiTimeoutMs: parseTimeoutMs(rawEnv.VITE_API_TIMEOUT_MS),
    googleClientId: String(rawEnv.VITE_GOOGLE_CLIENT_ID || "").trim(),
    enableDebugEvents: parseBooleanFlag(
      rawEnv.VITE_ENABLE_DEBUG_EVENTS,
      !isProd,
    ),
  });
}

function isValidHttpOrWsUrl(value, allowedProtocols) {
  try {
    const parsed = new URL(value);
    return allowedProtocols.includes(parsed.protocol);
  } catch {
    return false;
  }
}

/**
 * Validates environment key-value entries for Production deployment readiness.
 * Returns { valid, errors, warnings }.
 */
export function validateProductionEnv(rawEnv = {}) {
  const errors = [];
  const warnings = [];

  for (const [key, value] of Object.entries(rawEnv || {})) {
    if (!key.startsWith("VITE_")) continue;
    if (FORBIDDEN_PUBLIC_SECRET_KEY_PATTERN.test(key)) {
      errors.push(`Biến công khai "${key}" chứa từ khóa bí mật và không được phép xuất hiện ở Frontend.`);
    }
    const strVal = String(value ?? "").trim();
    if (strVal && FORBIDDEN_SECRET_VALUE_PATTERN.test(strVal)) {
      errors.push(`Giá trị của "${key}" có dấu hiệu là API key/token bí mật (không được lộ trên FE bundle).`);
    }
  }

  const apiBase = stripTrailingSlashes(rawEnv.VITE_API_BASE_URL || "");
  if (!apiBase) {
    errors.push("Thiếu biến bắt buộc VITE_API_BASE_URL cho môi trường Production.");
  } else if (!isValidHttpOrWsUrl(apiBase, ["https:", "http:"])) {
    errors.push(`VITE_API_BASE_URL không hợp lệ: "${apiBase}".`);
  } else {
    if (LOCALHOST_HOST_PATTERN.test(apiBase)) {
      errors.push("VITE_API_BASE_URL không được trỏ tới localhost/127.0.0.1 trong môi trường Production.");
    }
    if (apiBase.startsWith("http://")) {
      warnings.push("VITE_API_BASE_URL đang dùng HTTP không mã hóa; khuyến nghị dùng HTTPS ở Production.");
    }
  }

  const wsUrl = stripTrailingSlashes(rawEnv.VITE_WS_URL || "");
  if (wsUrl) {
    if (!isValidHttpOrWsUrl(wsUrl, ["https:", "http:", "wss:", "ws:"])) {
      errors.push(`VITE_WS_URL không hợp lệ: "${wsUrl}".`);
    } else if (LOCALHOST_HOST_PATTERN.test(wsUrl)) {
      errors.push("VITE_WS_URL không được trỏ tới localhost/127.0.0.1 trong môi trường Production.");
    }
  }

  if (
    rawEnv.VITE_API_TIMEOUT_MS !== undefined &&
    rawEnv.VITE_API_TIMEOUT_MS !== ""
  ) {
    const timeoutVal = Number(rawEnv.VITE_API_TIMEOUT_MS);
    if (
      !Number.isFinite(timeoutVal) ||
      timeoutVal < MIN_API_TIMEOUT_MS ||
      timeoutVal > MAX_API_TIMEOUT_MS
    ) {
      errors.push(
        `VITE_API_TIMEOUT_MS phải nằm trong khoảng ${MIN_API_TIMEOUT_MS}..${MAX_API_TIMEOUT_MS} ms.`,
      );
    }
  }

  if (!String(rawEnv.VITE_GOOGLE_CLIENT_ID || "").trim()) {
    warnings.push("VITE_GOOGLE_CLIENT_ID chưa được cấu hình (nút Google Login sẽ không hiển thị).");
  }

  if (parseBooleanFlag(rawEnv.VITE_ENABLE_DEBUG_EVENTS, false)) {
    warnings.push("VITE_ENABLE_DEBUG_EVENTS đang bật true; nên đặt false trên Production.");
  }

  return {
    valid: errors.length === 0,
    errors,
    warnings,
  };
}

export const envConfig = buildFrontendEnvConfig(
  typeof import.meta !== "undefined" && import.meta.env ? import.meta.env : {},
);

