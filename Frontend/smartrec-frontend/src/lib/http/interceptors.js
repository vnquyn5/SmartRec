import { api } from "./client.js";
import { tokenStore, refreshTokenStore, authEvents } from "../auth/tokenStore.js";
import { toAppError } from "./errors.js";
import { toast } from "../../store/toastStore.js";
import { toUserErrorNotification } from "../../utils/toastPolicy.js";

// Polyfill uuid for fallback
const uuidv4 = () => {
  return "10000000-1000-4000-8000-100000000000".replace(/[018]/g, (c) =>
    (
      c ^
      (crypto.getRandomValues(new Uint8Array(1))[0] & (15 >> (c / 4)))
    ).toString(16),
  );
};

let refreshPromise = null;
const AUTH_ENDPOINTS = [
  "/api/auth/login",
  "/api/auth/register",
  "/api/auth/google",
  "/api/auth/refresh-token",
];

function isAuthEndpoint(url = "") {
  return AUTH_ENDPOINTS.some((endpoint) => url.includes(endpoint));
}

function shouldEmitGlobalErrorToast(appError, config) {
  if (!appError || config?.silentErrorToast) return false;
  if (isAuthEndpoint(config?.url)) return false;
  if (appError.kind === "network" || appError.kind === "timeout") return true;
  if (appError.kind === "http") {
    return appError.status >= 500;
  }
  return false;
}

function expireCurrentSession(reason) {
  tokenStore.set(null);
  refreshTokenStore.set(null);
  authEvents.emit("session-expired", { reason });
}

async function refreshAccessToken() {
  const refreshToken = refreshTokenStore.get();
  if (!refreshToken) throw new Error("Missing refresh token");

  const response = await api.post(
    "/api/auth/refresh-token",
    { refreshToken },
    { skipAuth: true, silentErrorToast: true },
  );
  if (!response?.accessToken) {
    throw new Error("Refresh response did not include an access token");
  }
  tokenStore.set(response.accessToken);
  if (response.refreshToken) refreshTokenStore.set(response.refreshToken);
  return response.accessToken;
}

api.interceptors.request.use((config) => {
  if (!config.skipAuth) {
    const token = tokenStore.get();
    if (token) {
      if (!config.headers) config.headers = {};
      config.headers["Authorization"] = `Bearer ${token}`;
    }
  }

  const reqId =
    window.crypto && window.crypto.randomUUID
      ? window.crypto.randomUUID()
      : uuidv4();
  if (!config.headers) config.headers = {};
  config.headers["X-Request-Id"] = reqId;

  return config;
});

api.interceptors.response.use(
  (response) => {
    if (response?.config?.responseType === "blob") return response;
    if (response && response.data) {
      return response.data;
    }
    return response;
  },
  async (error) => {
    const config = error.config;
    const status = error.response?.status;
    const appError = toAppError(error);

    if (status === 429 && !config?.silentErrorToast) {
      const rateLimitInfo = {
        status,
        retryAfterSeconds: appError.retryAfterSeconds,
        limit: appError.limit ?? null,
        remaining: appError.remaining ?? null,
        endpoint: appError.endpoint || config?.url || "",
        serverMessage: error.response?.data?.message || "",
      };
      authEvents.emit("rate-limited", rateLimitInfo);
      toast.rateLimit(rateLimitInfo);
      return Promise.reject(appError);
    }

    if (status === 403 && !config?.silentErrorToast) {
      authEvents.emit("forbidden", {
        status,
        message: appError.message,
      });
    }

    if (
      status === 401 &&
      config &&
      !config.skipAuth &&
      !isAuthEndpoint(config.url)
    ) {
      if (config._retry) {
        expireCurrentSession(
          "Phiên đăng nhập đã hết hạn hoặc bị thu hồi. Vui lòng đăng nhập lại để tiếp tục.",
        );
        return Promise.reject(appError);
      }
      config._retry = true;
      try {
        let accessToken;
        if (refreshPromise) {
          accessToken = await refreshPromise;
        } else {
          const currentRefresh = refreshAccessToken();
          refreshPromise = currentRefresh;
          try {
            accessToken = await currentRefresh;
          } finally {
            if (refreshPromise === currentRefresh) refreshPromise = null;
          }
        }
        config.headers = config.headers ?? {};
        config.headers.Authorization = `Bearer ${accessToken}`;
        return api.request(config);
      } catch {
        expireCurrentSession(
          "Phiên đăng nhập đã hết hạn hoặc bị thu hồi. Vui lòng đăng nhập lại để tiếp tục.",
        );
        return Promise.reject(appError);
      }
    }

    if (shouldEmitGlobalErrorToast(appError, config)) {
      const notification = toUserErrorNotification(appError);
      if (notification) {
        toast.show(notification.type, notification);
      }
    }

    return Promise.reject(appError);
  },
);
