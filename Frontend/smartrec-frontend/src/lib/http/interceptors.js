import { api } from "./client.js";
import { tokenStore, refreshTokenStore, authEvents } from "../auth/tokenStore.js";
import { toAppError } from "./errors.js";
import { toast } from "../../store/toastStore.js";
import { toUserErrorNotification } from "../../utils/toastPolicy.js";
import {
  isAuthEndpoint,
  resolveSessionExpiryReason,
} from "../../utils/sessionExpiryPolicy.js";

function generateRequestId() {
  const cryptoObj = typeof globalThis !== "undefined" ? globalThis.crypto : null;
  if (cryptoObj && typeof cryptoObj.randomUUID === "function") {
    return cryptoObj.randomUUID();
  }
  return "10000000-1000-4000-8000-100000000000".replace(/[018]/g, (c) => {
    const rand = cryptoObj?.getRandomValues
      ? cryptoObj.getRandomValues(new Uint8Array(1))[0]
      : Math.floor(Math.random() * 256);
    return (c ^ (rand & (15 >> (c / 4)))).toString(16);
  });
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

function stableValue(value) {
  if (Array.isArray(value)) return value.map(stableValue);
  if (value && typeof value === "object") {
    return Object.fromEntries(Object.keys(value).sort().map((key) => [key, stableValue(value[key])]));
  }
  return value;
}

function rateLimitScope(url) {
  const path = String(url || "").split(/[?#]/, 1)[0];
  return /(?:^|\/)upload(?:\/|$)/i.test(path) || /(?:^|\/)meetings\/upload$/i.test(path)
    ? "upload"
    : "general";
}

function getRequestAuthorization(config, tokenStoreRef) {
  if (config?.skipAuth) return "<skip-auth>";
  const headers = config?.headers;
  return headers?.Authorization || headers?.authorization || headers?.get?.("Authorization")
    || tokenStoreRef.get() || "<anonymous>";
}

function canCoalesceGet(url, config = {}) {
  if (config.signal || config.cancelToken || config.onDownloadProgress || config.onUploadProgress
    || config._skipRequestDedup || config.paramsSerializer || config.validateStatus
    || config.transformResponse || config.responseType === "stream" || config.responseType === "blob") return false;
  const path = String(url || "").split(/[?#]/, 1)[0];
  return !/(?:^|\/)(?:api\/auth|meetings\/files\/access|public\/share|share)(?:\/|$)/i.test(path);
}

function waitForRateLimitCooldown(milliseconds, signal) {
  if (milliseconds <= 0 || signal?.aborted) {
    return signal?.aborted ? Promise.reject(signal.reason || new Error("Request cancelled")) : Promise.resolve();
  }
  return new Promise((resolve, reject) => {
    const finish = (callback, value) => {
      clearTimeout(timer);
      signal?.removeEventListener("abort", onAbort);
      callback(value);
    };
    const onAbort = () => finish(reject, signal.reason || new Error("Request cancelled"));
    const timer = setTimeout(() => finish(resolve), milliseconds);
    signal?.addEventListener("abort", onAbort, { once: true });
  });
}

/**
 * Attaches Request & Response Axios Interceptors for:
 * - Bearer Authorization & X-Request-Id injection
 * - HTTP 429 Rate Limit Toast notification
 * - HTTP 403 Forbidden notification
 * - HTTP 401 Unauthorized single-flight token refresh, retry loop protection,
 *   deduplicated session-expired emission, and automatic login redirect coordination.
 */
export function attachHttpInterceptors(
  axiosInstance,
  {
    tokenStoreRef = tokenStore,
    refreshTokenStoreRef = refreshTokenStore,
    authEventsRef = authEvents,
    toastRef = toast,
  } = {},
) {
  let refreshPromise = null;
  let sessionExpiredEmitted = false;
  const pendingGetRequests = new Map();
  const cooldownUntil = { general: 0, upload: 0 };
  const originalGet = axiosInstance.get.bind(axiosInstance);

  axiosInstance.get = (url, config = {}) => {
    if (!canCoalesceGet(url, config)) return originalGet(url, config);
    const key = JSON.stringify({
      baseURL: config.baseURL || axiosInstance.defaults?.baseURL || "",
      url,
      params: stableValue(config.params || null),
      responseType: config.responseType || "json",
      responseEncoding: config.responseEncoding || "",
      timeout: config.timeout ?? axiosInstance.defaults?.timeout ?? 0,
      silentErrorToast: Boolean(config.silentErrorToast),
      authorization: getRequestAuthorization(config, tokenStoreRef),
      withCredentials: config.withCredentials ?? axiosInstance.defaults?.withCredentials ?? false,
      headers: stableValue(Object.fromEntries(
        Object.entries(typeof config.headers?.toJSON === "function"
          ? config.headers.toJSON()
          : config.headers || {}).filter(([name]) => name.toLowerCase() !== "x-request-id"),
      )),
    });
    const existing = pendingGetRequests.get(key);
    if (existing) return existing;
    const pending = originalGet(url, config).finally(() => {
      if (pendingGetRequests.get(key) === pending) pendingGetRequests.delete(key);
    });
    pendingGetRequests.set(key, pending);
    return pending;
  };

  const unsubscribeToken =
    typeof tokenStoreRef?.subscribe === "function"
      ? tokenStoreRef.subscribe((nextToken) => {
          if (nextToken) {
            sessionExpiredEmitted = false;
          }
        })
      : () => {};

  function triggerSessionExpired(error, config) {
    tokenStoreRef.set(null);
    refreshTokenStoreRef.set(null);
    if (sessionExpiredEmitted) return;
    sessionExpiredEmitted = true;
    authEventsRef.emit("session-expired", {
      status: 401,
      endpoint: config?.url || "",
      reason: resolveSessionExpiryReason(error),
    });
  }

  async function refreshAccessToken() {
    const refreshToken = refreshTokenStoreRef.get();
    if (!refreshToken) throw new Error("Missing refresh token");

    const response = await axiosInstance.post(
      "/api/auth/refresh-token",
      { refreshToken },
      { skipAuth: true, silentErrorToast: true },
    );
    if (!response?.accessToken) {
      throw new Error("Refresh response did not include an access token");
    }
    tokenStoreRef.set(response.accessToken);
    if (response.refreshToken) {
      refreshTokenStoreRef.set(response.refreshToken);
    }
    sessionExpiredEmitted = false;
    return response.accessToken;
  }

  const requestInterceptorId = axiosInstance.interceptors.request.use(async (config) => {
    const scope = rateLimitScope(config.url);
    const remainingCooldown = cooldownUntil[scope] - Date.now();
    await waitForRateLimitCooldown(remainingCooldown, config.signal);

    if (!config.skipAuth) {
      const token = tokenStoreRef.get();
      if (token) {
        if (!config.headers) config.headers = {};
        config.headers["Authorization"] = `Bearer ${token}`;
      }
    }

    if (!config.headers) config.headers = {};
    if (!config.headers["X-Request-Id"]) {
      config.headers["X-Request-Id"] = generateRequestId();
    }

    return config;
  });

  const responseInterceptorId = axiosInstance.interceptors.response.use(
    (response) => {
      if (response?.config?.responseType === "blob") return response;
      if (response && response.data !== undefined) {
        return response.data;
      }
      return response;
    },
    async (error) => {
      const config = error?.config;
      const status = error?.response?.status;
      const appError = toAppError(error);

      if (status === 429) {
        const scope = rateLimitScope(config?.url);
        const retryAfterSeconds = Number(appError.retryAfterSeconds);
        if (Number.isFinite(retryAfterSeconds) && retryAfterSeconds > 0) {
          cooldownUntil[scope] = Math.max(
            cooldownUntil[scope],
            Date.now() + retryAfterSeconds * 1000,
          );
        }
        if (!config?.silentErrorToast) {
          const rateLimitInfo = {
            status,
            retryAfterSeconds: appError.retryAfterSeconds,
            limit: appError.limit ?? null,
            remaining: appError.remaining ?? null,
            endpoint: appError.endpoint || config?.url || "",
            serverMessage: error?.response?.data?.message || "",
          };
          authEventsRef.emit("rate-limited", rateLimitInfo);
          toastRef.rateLimit(rateLimitInfo);
        }
        return Promise.reject(appError);
      }

      if (status === 403 && !config?.silentErrorToast) {
        authEventsRef.emit("forbidden", {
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
        // Guard against infinite retry loops when the retried request still returns 401
        if (config._retry) {
          triggerSessionExpired(error, config);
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
              if (refreshPromise === currentRefresh) {
                refreshPromise = null;
              }
            }
          }
          config.headers = config.headers ?? {};
          config.headers.Authorization = `Bearer ${accessToken}`;
          return axiosInstance.request(config);
        } catch (refreshError) {
          const sourceError =
            refreshError?.code ||
            refreshError?.response ||
            refreshError?.cause?.response
              ? refreshError
              : error;
          triggerSessionExpired(sourceError, config);
          return Promise.reject(appError);
        }
      }

      if (shouldEmitGlobalErrorToast(appError, config)) {
        const notification = toUserErrorNotification(appError);
        if (notification) {
          toastRef.show(notification.type, notification);
        }
      }

      return Promise.reject(appError);
    },
  );

  return function detachHttpInterceptors() {
    axiosInstance.interceptors.request.eject(requestInterceptorId);
    axiosInstance.interceptors.response.eject(responseInterceptorId);
    unsubscribeToken();
    axiosInstance.get = originalGet;
    pendingGetRequests.clear();
  };
}

// Automatically attach interceptors to the default SmartRec Axios client
attachHttpInterceptors(api);
