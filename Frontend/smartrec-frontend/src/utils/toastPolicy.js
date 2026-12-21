export const TOAST_TYPES = Object.freeze({
  SUCCESS: "success",
  INFO: "info",
  WARNING: "warning",
  ERROR: "error",
});

export const MAX_VISIBLE_TOASTS = 4;
export const DEFAULT_DEDUPE_WINDOW_MS = 3000;

export const DEFAULT_DURATION_BY_TYPE = Object.freeze({
  [TOAST_TYPES.SUCCESS]: 3500,
  [TOAST_TYPES.INFO]: 4000,
  [TOAST_TYPES.WARNING]: 5000,
  [TOAST_TYPES.ERROR]: 6000,
});

const SENSITIVE_QUERY_PATTERN =
  /([?&](?:X-Amz-Signature|X-Amz-Credential|X-Amz-Security-Token|token|access_token|refresh_token|api_key|secret|password|sig)=)[^&\s]+/gi;
const BEARER_PATTERN = /\b(Bearer\s+)[A-Za-z0-9\-._~+/]+=*/gi;

const AUTH_OR_PUBLIC_PREFIXES = [
  "/login",
  "/register",
  "/forgot-password",
  "/shared/",
  "/public/",
  "/share/",
];

const NON_RETURNABLE_PREFIXES = ["/login", "/register", "/forgot-password"];

export function redactSensitiveText(rawText) {
  if (rawText === null || rawText === undefined) return "";
  const text = String(rawText).trim();
  if (!text) return "";
  return text
    .replace(SENSITIVE_QUERY_PATTERN, "$1[REDACTED]")
    .replace(BEARER_PATTERN, "$1[REDACTED]");
}

export function isPublicAuthOrGuestPath(pathname = "/") {
  const path = String(pathname || "/").trim();
  return AUTH_OR_PUBLIC_PREFIXES.some(
    (prefix) => path === prefix || path.startsWith(prefix),
  );
}

export function sanitizeReturnUrl(pathname = "", search = "") {
  const rawPath = String(pathname || "").trim();
  if (!rawPath || !rawPath.startsWith("/") || rawPath.startsWith("//")) {
    return "/";
  }
  if (/^\/[a-zA-Z][a-zA-Z0-9+.-]*:/.test(rawPath)) {
    return "/";
  }
  if (
    NON_RETURNABLE_PREFIXES.some(
      (prefix) => rawPath === prefix || rawPath.startsWith(`${prefix}/`),
    )
  ) {
    return "/";
  }
  if (typeof search !== "string" || !search.startsWith("?")) return rawPath;
  const params = new URLSearchParams(search.slice(1));
  for (const key of [...params.keys()]) {
    if (/(?:token|secret|password|signature|credential|api[_-]?key|^sig$|^code$)/i.test(key)) {
      params.delete(key);
    }
  }
  const safeSearch = params.toString();
  return safeSearch ? `${rawPath}?${safeSearch}` : rawPath;
}

export function resolveHttpErrorMessage(status, serverMessage) {
  const cleanServerMessage = redactSensitiveText(serverMessage);
  const hasUsableServerMessage =
    Boolean(cleanServerMessage) &&
    cleanServerMessage.length <= 220 &&
    !/^Request failed with status code/i.test(cleanServerMessage);

  if (status === 401) {
    return "Phiên đăng nhập đã hết hạn hoặc không hợp lệ. Vui lòng đăng nhập lại.";
  }
  if (status === 403) {
    return (
      (hasUsableServerMessage && cleanServerMessage) ||
      "Bạn không có quyền thực hiện thao tác này."
    );
  }
  if (status === 404) {
    return (
      (hasUsableServerMessage && cleanServerMessage) ||
      "Không tìm thấy dữ liệu hoặc tài nguyên yêu cầu."
    );
  }
  if (status === 408) {
    return "Yêu cầu quá thời gian chờ. Vui lòng thử lại.";
  }
  if (status === 429) {
    return "Bạn thao tác quá nhanh. Vui lòng đợi vài giây rồi thử lại.";
  }
  if (status >= 500) {
    return "Hệ thống máy chủ tạm thời gián đoạn. Vui lòng thử lại sau ít phút.";
  }
  if (hasUsableServerMessage) {
    return cleanServerMessage;
  }
  return "Đã có lỗi xảy ra. Vui lòng thử lại.";
}

export function toUserErrorNotification(appError) {
  if (!appError || appError.kind === "canceled") return null;

  if (appError.kind === "network") {
    return {
      type: TOAST_TYPES.ERROR,
      title: "Mất kết nối máy chủ",
      message:
        redactSensitiveText(appError.message) ||
        "Không kết nối được tới máy chủ. Vui lòng kiểm tra mạng của bạn.",
      dedupeKey: "http:network-error",
      duration: DEFAULT_DURATION_BY_TYPE[TOAST_TYPES.ERROR],
    };
  }

  if (appError.kind === "timeout") {
    return {
      type: TOAST_TYPES.WARNING,
      title: "Hết thời gian phản hồi",
      message:
        redactSensitiveText(appError.message) ||
        "Yêu cầu quá thời gian chờ. Vui lòng thử lại.",
      dedupeKey: "http:timeout-error",
      duration: DEFAULT_DURATION_BY_TYPE[TOAST_TYPES.WARNING],
    };
  }

  const status = Number(appError.status);
  if (status === 401) {
    return {
      type: TOAST_TYPES.WARNING,
      title: "Phiên đăng nhập đã hết hạn",
      message: resolveHttpErrorMessage(401),
      dedupeKey: "auth:session-expired",
      duration: DEFAULT_DURATION_BY_TYPE[TOAST_TYPES.WARNING],
    };
  }

  if (status === 403) {
    return {
      type: TOAST_TYPES.WARNING,
      title: "Không đủ quyền truy cập",
      message: resolveHttpErrorMessage(403, appError.message),
      dedupeKey: "auth:forbidden",
      duration: DEFAULT_DURATION_BY_TYPE[TOAST_TYPES.WARNING],
    };
  }

  if (status === 429) {
    return {
      type: TOAST_TYPES.WARNING,
      title: "Giới hạn tần suất yêu cầu",
      message: resolveHttpErrorMessage(429, appError.message),
      dedupeKey: "http:rate-limited",
      duration: DEFAULT_DURATION_BY_TYPE[TOAST_TYPES.WARNING],
    };
  }

  if (status >= 500) {
    return {
      type: TOAST_TYPES.ERROR,
      title: "Máy chủ tạm thời gián đoạn",
      message: resolveHttpErrorMessage(status, appError.message),
      dedupeKey: `http:server-${status}`,
      duration: DEFAULT_DURATION_BY_TYPE[TOAST_TYPES.ERROR],
    };
  }

  return {
    type: TOAST_TYPES.ERROR,
    title: "Thao tác không thành công",
    message: resolveHttpErrorMessage(status, appError.message),
    dedupeKey: status ? `http:status-${status}` : "http:unknown",
    duration: DEFAULT_DURATION_BY_TYPE[TOAST_TYPES.ERROR],
  };
}

export function shouldSuppressDuplicateToast(
  recentMap,
  dedupeKey,
  now = Date.now(),
  windowMs = DEFAULT_DEDUPE_WINDOW_MS,
) {
  if (!dedupeKey || !recentMap) return false;
  const previousTimestamp = recentMap.get(dedupeKey);
  if (typeof previousTimestamp !== "number") return false;
  return now - previousTimestamp < windowMs;
}

export function enqueueToastItem(
  currentItems = [],
  nextItem,
  { maxVisible = MAX_VISIBLE_TOASTS } = {},
) {
  const withoutSameKey = nextItem.dedupeKey
    ? currentItems.filter((item) => item.dedupeKey !== nextItem.dedupeKey)
    : currentItems;
  const combined = [...withoutSameKey, nextItem];
  if (combined.length <= maxVisible) {
    return combined;
  }
  return combined.slice(combined.length - maxVisible);
}
