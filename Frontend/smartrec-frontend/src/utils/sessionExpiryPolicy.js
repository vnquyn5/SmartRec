import { redactSensitiveText, sanitizeReturnUrl } from "./toastPolicy.js";

export const SESSION_NOTICE_STORAGE_KEY = "smartrec_session_expired_notice";
export const SESSION_RETURN_URL_STORAGE_KEY = "smartrec_session_return_url";

export const DEFAULT_SESSION_EXPIRED_REASON =
  "Phiên đăng nhập của bạn đã hết hạn. Vui lòng đăng nhập lại để tiếp tục công việc.";

export const AUTH_BYPASS_ENDPOINTS = Object.freeze([
  "/api/auth/login",
  "/api/auth/register",
  "/api/auth/google",
  "/api/auth/refresh-token",
  "/api/auth/forgot-password",
  "/api/auth/reset-password",
]);

export function isAuthEndpoint(url = "") {
  const normalized = String(url || "").toLowerCase();
  return AUTH_BYPASS_ENDPOINTS.some((endpoint) => normalized.includes(endpoint));
}

export function resolveSessionExpiryReason(error) {
  const code = String(
    error?.response?.data?.code ||
      error?.cause?.response?.data?.code ||
      error?.code ||
      "",
  ).toUpperCase();
  const rawMessage = redactSensitiveText(
    error?.response?.data?.message ||
      error?.cause?.response?.data?.message ||
      error?.message ||
      "",
  );
  const combined = `${code} ${rawMessage}`.toLowerCase();

  if (
    combined.includes("revoked") ||
    combined.includes("invalidated") ||
    combined.includes("token_version") ||
    combined.includes("another device")
  ) {
    return "Phiên đăng nhập đã bị thu hồi do thay đổi bảo mật hoặc đăng nhập trên thiết bị khác. Vui lòng đăng nhập lại.";
  }

  if (
    combined.includes("disabled") ||
    combined.includes("locked") ||
    combined.includes("inactive") ||
    combined.includes("suspended")
  ) {
    return "Tài khoản của bạn tạm thời bị vô hiệu hóa. Vui lòng liên hệ quản trị viên.";
  }

  return DEFAULT_SESSION_EXPIRED_REASON;
}

export function splitReturnUrl(rawUrl = "/") {
  const value = String(rawUrl || "");
  const inputQueryIndex = value.indexOf("?");
  const pathname = inputQueryIndex === -1 ? value : value.slice(0, inputQueryIndex);
  const search = inputQueryIndex === -1 ? "" : value.slice(inputQueryIndex);
  const safeUrl = sanitizeReturnUrl(pathname, search);
  const queryIndex = safeUrl.indexOf("?");
  if (queryIndex === -1) {
    return { pathname: safeUrl, search: "" };
  }
  return {
    pathname: safeUrl.slice(0, queryIndex) || "/",
    search: safeUrl.slice(queryIndex),
  };
}

function getStorage(storageOverride) {
  if (storageOverride) return storageOverride;
  if (typeof globalThis !== "undefined" && globalThis.sessionStorage) {
    return globalThis.sessionStorage;
  }
  return null;
}

export function persistSessionExpiredNotice(message, storageOverride) {
  const storage = getStorage(storageOverride);
  if (!storage) return;
  try {
    storage.setItem(
      SESSION_NOTICE_STORAGE_KEY,
      redactSensitiveText(message) || DEFAULT_SESSION_EXPIRED_REASON,
    );
  } catch {
    // Ignore storage quota or private mode restrictions
  }
}

export function consumeSessionExpiredNotice(storageOverride) {
  const storage = getStorage(storageOverride);
  if (!storage) return "";
  try {
    const value = storage.getItem(SESSION_NOTICE_STORAGE_KEY) || "";
    if (value) {
      storage.removeItem(SESSION_NOTICE_STORAGE_KEY);
    }
    return value;
  } catch {
    return "";
  }
}

export function persistSessionReturnUrl(pathname, search = "", storageOverride) {
  const storage = getStorage(storageOverride);
  if (!storage) return "/";
  const safeUrl = sanitizeReturnUrl(pathname, search);
  try {
    if (safeUrl && safeUrl !== "/") {
      storage.setItem(SESSION_RETURN_URL_STORAGE_KEY, safeUrl);
    } else {
      storage.removeItem(SESSION_RETURN_URL_STORAGE_KEY);
    }
  } catch {
    // Ignore storage quota or private mode restrictions
  }
  return safeUrl;
}

export function consumeSessionReturnUrl(storageOverride) {
  const storage = getStorage(storageOverride);
  if (!storage) return "/";
  try {
    const raw = storage.getItem(SESSION_RETURN_URL_STORAGE_KEY) || "";
    if (raw) {
      storage.removeItem(SESSION_RETURN_URL_STORAGE_KEY);
    }
    const { pathname, search } = splitReturnUrl(raw);
    return `${pathname}${search}`;
  } catch {
    return "/";
  }
}
