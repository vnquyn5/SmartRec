export const DEFAULT_DEV_API_BASE_URL = "http://localhost:8082/api/v1";
export const DEFAULT_API_TIMEOUT_MS = 50_000;
export const MIN_API_TIMEOUT_MS = 5_000;
export const MAX_API_TIMEOUT_MS = 300_000;

const FORBIDDEN_PUBLIC_SECRET_KEY_PATTERN =
  /(secret|password|private|token|credential|api[_-]?key|access[_-]?key)/i;
const FORBIDDEN_SECRET_VALUE_PATTERN =
  /^(?:hf_[A-Za-z0-9]{10,}|sk-[A-Za-z0-9]{16,}|ghp_[A-Za-z0-9]{16,}|AIza[0-9A-Za-z\-_]{20,}|eyJ[A-Za-z0-9_-]{16,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,})$/;
const SENSITIVE_QUERY_PARAMETER_PATTERN =
  /(?:^|[_-])(?:token|secret|password|signature|credential|api[_-]?key|access[_-]?key|sig|code)(?:$|[_-])/i;

function stripTrailingSlashes(value) {
  return String(value || "").trim().replace(/\/+$/, "");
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
  const cleanBase = stripTrailingSlashes(apiBaseUrl);
  if (!cleanBase) return "";
  const hostRoot = cleanBase.replace(/\/api\/v1$/i, "");
  return `${hostRoot}/ws-stomp`;
}

export function buildFrontendEnvConfig(rawEnv = {}) {
  const mode = String(rawEnv.VITE_APP_ENV || rawEnv.MODE || "development").trim();
  const isProd = Boolean(rawEnv.PROD) || mode.toLowerCase() === "production";
  const isDev = !isProd && (Boolean(rawEnv.DEV) || mode.toLowerCase() === "development");

  const apiBaseUrl = stripTrailingSlashes(
    rawEnv.VITE_API_BASE_URL || (isDev ? DEFAULT_DEV_API_BASE_URL : ""),
  );
  const wsUrl = stripTrailingSlashes(
    rawEnv.VITE_WS_URL || (apiBaseUrl ? deriveWebSocketUrl(apiBaseUrl) : ""),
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
    enableDebugEvents:
      isDev && parseBooleanFlag(rawEnv.VITE_ENABLE_DEBUG_EVENTS, isDev),
  });
}

function parseHttpUrl(value, allowedProtocols) {
  try {
    const parsed = new URL(value);
    if (!allowedProtocols.includes(parsed.protocol)) return null;
    return parsed;
  } catch {
    return null;
  }
}

function isPrivateHost(hostname) {
  const host = String(hostname || "").replace(/^\[|\]$/g, "").toLowerCase();
  if (host === "localhost" || host.endsWith(".localhost") || host === "::" || host === "::1") {
    return true;
  }
  if (host.startsWith("::ffff:")) return isPrivateHost(host.slice(7));
  if (/^(?:fc|fd|fe[89ab])[^:]*:/i.test(host)) return true;

  const octets = host.split(".").map(Number);
  if (octets.length !== 4 || octets.some((value) => !Number.isInteger(value) || value < 0 || value > 255)) {
    return false;
  }
  const [first, second] = octets;
  return first === 0 || first === 10 || first === 127 ||
    (first === 169 && second === 254) ||
    (first === 172 && second >= 16 && second <= 31) ||
    (first === 192 && second === 168) ||
    (first === 100 && second >= 64 && second <= 127);
}

function hasSensitiveUrlData(parsedUrl) {
  if (parsedUrl.username || parsedUrl.password) return true;
  for (const key of parsedUrl.searchParams.keys()) {
    if (SENSITIVE_QUERY_PARAMETER_PATTERN.test(key)) return true;
  }
  return false;
}

function validateConfiguredUrl(value, key, protocols, errors) {
  const parsed = parseHttpUrl(value, protocols);
  if (!parsed) {
    errors.push(`${key} must be an absolute URL using an allowed HTTP or WebSocket protocol.`);
    return;
  }
  if (isPrivateHost(parsed.hostname)) {
    errors.push(`${key} must not point to localhost or a private IP address.`);
  }
  if (hasSensitiveUrlData(parsed)) {
    errors.push(`${key} must not contain credentials or sensitive query parameters.`);
  }
}

export function validateProductionEnv(rawEnv = {}) {
  const errors = [];
  const warnings = [];

  for (const [key, value] of Object.entries(rawEnv || {})) {
    if (!key.startsWith("VITE_")) continue;
    if (FORBIDDEN_PUBLIC_SECRET_KEY_PATTERN.test(key)) {
      errors.push(`Public variable "${key}" must not contain credentials or secrets.`);
    }
    const stringValue = String(value ?? "").trim();
    if (stringValue && FORBIDDEN_SECRET_VALUE_PATTERN.test(stringValue)) {
      errors.push(`Public variable "${key}" contains a token-like value.`);
    }
  }

  const apiBase = stripTrailingSlashes(rawEnv.VITE_API_BASE_URL || "");
  if (!apiBase) {
    errors.push("VITE_API_BASE_URL is required for Production.");
  } else {
    validateConfiguredUrl(apiBase, "VITE_API_BASE_URL", ["https:", "http:"], errors);
    const parsed = parseHttpUrl(apiBase, ["https:", "http:"]);
    if (parsed?.protocol === "http:") {
      warnings.push("VITE_API_BASE_URL uses unencrypted HTTP; HTTPS is recommended.");
    }
  }

  const wsUrl = stripTrailingSlashes(rawEnv.VITE_WS_URL || "");
  if (wsUrl) {
    validateConfiguredUrl(wsUrl, "VITE_WS_URL", ["https:", "http:", "wss:", "ws:"], errors);
  }

  if (rawEnv.VITE_API_TIMEOUT_MS !== undefined && rawEnv.VITE_API_TIMEOUT_MS !== "") {
    const timeoutValue = Number(rawEnv.VITE_API_TIMEOUT_MS);
    if (
      !Number.isFinite(timeoutValue) ||
      timeoutValue < MIN_API_TIMEOUT_MS ||
      timeoutValue > MAX_API_TIMEOUT_MS
    ) {
      errors.push(
        `VITE_API_TIMEOUT_MS must be between ${MIN_API_TIMEOUT_MS} and ${MAX_API_TIMEOUT_MS} milliseconds.`,
      );
    }
  }

  if (!String(rawEnv.VITE_GOOGLE_CLIENT_ID || "").trim()) {
    warnings.push("VITE_GOOGLE_CLIENT_ID is unset; Google Login will be unavailable.");
  }
  if (parseBooleanFlag(rawEnv.VITE_ENABLE_DEBUG_EVENTS, false)) {
    warnings.push("VITE_ENABLE_DEBUG_EVENTS is enabled; it should be disabled in Production.");
  }

  return { valid: errors.length === 0, errors, warnings };
}

export const envConfig = buildFrontendEnvConfig(
  typeof import.meta !== "undefined" && import.meta.env ? import.meta.env : {},
);
