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

  const requestInterceptorId = axiosInstance.interceptors.request.use((config) => {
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

      if (status === 429 && !config?.silentErrorToast) {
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
  };
}

// Automatically attach interceptors to the default SmartRec Axios client
attachHttpInterceptors(api);
