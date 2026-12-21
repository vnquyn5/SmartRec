import React, {
  createContext,
  useContext,
  useEffect,
  useMemo,
  useState,
  useCallback,
} from "react";
import { api } from "../../lib/http/client.js";
import { tokenStore, refreshTokenStore, authEvents } from "../../lib/auth/tokenStore.js";

import "../../lib/http/interceptors.js";

const AuthContext = createContext(null);

const channel =
  typeof BroadcastChannel !== "undefined" ? new BroadcastChannel("auth") : null;
const USER_KEY = "smartrec_user";
const EXPIRY_WARNING_LEAD_MS = 60_000;
const DEFAULT_EXPIRED_REASON =
  "Phiên đăng nhập của bạn đã hết hạn. Vui lòng đăng nhập lại để tiếp tục.";

function readStoredUser() {
  try {
    const value = localStorage.getItem(USER_KEY);
    return value ? JSON.parse(value) : null;
  } catch {
    return null;
  }
}

function getExpirationDelay() {
  const expiration = tokenStore.getExpiration();
  return expiration ? Math.max(0, expiration * 1000 - Date.now()) : 0;
}

export function AuthProvider({ children }) {
  const [status, setStatus] = useState("bootstrapping");
  const [user, setUser] = useState(null);
  const [registeredUser, setRegisteredUser] = useState(null);
  const [sessionExpiredReason, setSessionExpiredReason] = useState("");

  const clearCredentials = useCallback(() => {
    tokenStore.set(null);
    refreshTokenStore.set(null);
    localStorage.removeItem(USER_KEY);
    setUser(null);
  }, []);

  const clearSession = useCallback(() => {
    clearCredentials();
    setSessionExpiredReason("");
    setStatus("unauthenticated");
  }, [clearCredentials]);

  const markSessionExpired = useCallback(
    (reason = DEFAULT_EXPIRED_REASON) => {
      clearCredentials();
      setSessionExpiredReason(reason || DEFAULT_EXPIRED_REASON);
      setStatus((current) =>
        current === "unauthenticated" ? "unauthenticated" : "session-expired",
      );
    },
    [clearCredentials],
  );

  const acknowledgeSessionExpiry = useCallback(() => {
    setSessionExpiredReason("");
    setStatus("unauthenticated");
  }, []);

  // 1. Bootstrap: Khởi tạo trạng thái ban đầu khi vừa chạy app
  useEffect(() => {
    let alive = true;
    (async () => {
      if (!alive) return;

      const storedUser = readStoredUser();
      if (tokenStore.get() && !tokenStore.isExpired() && storedUser) {
        setUser(storedUser);
        setStatus("authenticated");

        try {
          const profile = await api.get("/api/user/me");
          if (!alive) return;

          const currentUser = {
            ...storedUser,
            id: profile.id ?? storedUser.id,
            userCode: profile.userCode ?? storedUser.userCode,
            name: profile.full_name ?? storedUser.name,
            avatarUrl: profile.avatarUrl ?? storedUser.avatarUrl ?? null,
            email: profile.email ?? storedUser.email,
            authProvider: profile.authProvider ?? storedUser.authProvider ?? "LOCAL",
            phone: profile.phone ?? storedUser.phone,
            department: profile.department ?? storedUser.department,
            position: profile.position ?? storedUser.position,
            role: profile.role ?? storedUser.role,
            roles: profile.role ? [profile.role] : storedUser.roles,
          };
          setUser(currentUser);
          localStorage.setItem(USER_KEY, JSON.stringify(currentUser));
        } catch {
          if (alive) setUser(storedUser);
        }
      } else {
        clearSession();
      }
    })();
    return () => {
      alive = false;
    };
  }, [clearSession]);

  const [tokenRevision, setTokenRevision] = useState(0);
  useEffect(() => tokenStore.subscribe(() => setTokenRevision((revision) => revision + 1)), []);

  useEffect(() => {
    if (status !== "authenticated" || !tokenStore.get()) return undefined;
    const delay = getExpirationDelay();
    if (!delay) return undefined; // Request interceptor refreshes expired access tokens on demand.

    let warningTimeoutId = null;
    if (!refreshTokenStore.get() && delay > EXPIRY_WARNING_LEAD_MS) {
      warningTimeoutId = window.setTimeout(() => {
        if (!refreshTokenStore.get()) {
          authEvents.emit("session-expiring-soon", {
            message:
              "Phiên làm việc của bạn sẽ hết hạn sau khoảng 1 phút. Vui lòng lưu công việc đang làm.",
          });
        }
      }, delay - EXPIRY_WARNING_LEAD_MS);
    }

    const timeoutId = window.setTimeout(() => {
      if (!refreshTokenStore.get()) {
        authEvents.emit("session-expired", {
          reason: DEFAULT_EXPIRED_REASON,
        });
      }
    }, delay);

    return () => {
      if (warningTimeoutId) window.clearTimeout(warningTimeoutId);
      window.clearTimeout(timeoutId);
    };
  }, [status, user, tokenRevision]);

  // 2. Lắng nghe sự kiện hết phiên phát ra từ tầng HTTP.
  useEffect(
    () =>
      authEvents.on((eventName, payload) => {
        if (eventName === "session-expired") {
          const reason = payload?.reason || DEFAULT_EXPIRED_REASON;
          markSessionExpired(reason);
          channel?.postMessage({ type: "session-expired", reason });
        }
      }),
    [markSessionExpired],
  );

  // 3. Đồng bộ đa tab.
  useEffect(() => {
    if (!channel) return;
    const onMessage = (ev) => {
      if (ev.data?.type === "logout") clearSession();
      if (ev.data?.type === "session-expired") {
        markSessionExpired(ev.data?.reason || DEFAULT_EXPIRED_REASON);
      }
    };
    channel.addEventListener("message", onMessage);
    return () => channel.removeEventListener("message", onMessage);
  }, [clearSession, markSessionExpired]);

  const completeAuthentication = useCallback((response, fallbackUser) => {
    if (!response?.accessToken) throw new Error("Máy chủ không trả về access token hợp lệ.");
    const responseUser = response.user;
    const nextUser = responseUser
      ? {
          id: responseUser.id,
          name: responseUser.fullName ?? responseUser.full_name ?? responseUser.name ?? "",
          email: responseUser.email ?? "",
          avatarUrl: responseUser.avatarUrl ?? responseUser.avatar_url ?? null,
          roles: responseUser.roles ?? (responseUser.role ? [responseUser.role] : []),
          authProvider: responseUser.authProvider ?? "GOOGLE",
        }
      : fallbackUser;
    if (!nextUser) throw new Error("Máy chủ không trả về thông tin người dùng.");

    tokenStore.set(response.accessToken);
    refreshTokenStore.set(response.refreshToken ?? null);
    localStorage.setItem(USER_KEY, JSON.stringify(nextUser));
    setSessionExpiredReason("");
    setUser(nextUser);
    setStatus("authenticated");
    channel?.postMessage({ type: "login" });
    return nextUser;
  }, []);

  const login = useCallback(async (email, password) => {
    const response = await api.post(
      "/api/auth/login",
      {
        email,
        passWord: password,
      },
      { skipAuth: true },
    );
    const fallbackUser = {
      id: response.userId,
      name: response.fullName,
      email: response.email,
      roles: [],
    };
    return completeAuthentication(response, fallbackUser);
  }, [completeAuthentication]);

  const googleLogin = useCallback(async (idToken) => {
    const response = await api.post("/api/auth/google", { idToken }, { skipAuth: true });
    completeAuthentication(response);
  }, [completeAuthentication]);

  const register = useCallback(async (profile) => {
    await api.post(
      "/api/auth/register",
      {
        email: profile.email,
        phone: profile.phone,
        passWord: profile.password,
        full_name: profile.fullName,
      },
      { skipAuth: true },
    );
    setRegisteredUser({ name: profile.fullName, email: profile.email });
    return true;
  }, []);

  const logout = useCallback(async () => {
    clearSession();
    channel?.postMessage({ type: "logout" });
  }, [clearSession]);

  const updateUser = useCallback((updates) => {
    setUser((current) => {
      const next = { ...(current || {}), ...updates };
      localStorage.setItem(USER_KEY, JSON.stringify(next));
      return next;
    });
  }, []);

  const value = useMemo(
    () => ({
      status,
      user,
      registeredUser,
      sessionExpiredReason,
      acknowledgeSessionExpiry,
      login,
      googleLogin,
      register,
      logout,
      updateUser,
      hasRole: (role) => !!user?.roles?.includes(role),
    }),
    [
      status,
      user,
      registeredUser,
      sessionExpiredReason,
      acknowledgeSessionExpiry,
      login,
      googleLogin,
      register,
      logout,
      updateUser,
    ],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth() {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error("useAuth phải được dùng bên trong AuthProvider");
  return ctx;
}
