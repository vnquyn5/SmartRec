import React, { useCallback, useEffect, useRef, useState } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { authEvents } from "../../lib/auth/tokenStore.js";
import { useAuth } from "./AuthProvider.jsx";
import { toast } from "../../store/toastStore.js";
import { envConfig } from "../../config/env.js";
import {
  isPublicAuthOrGuestPath,
  redactSensitiveText,
  sanitizeReturnUrl,
} from "../../utils/toastPolicy.js";
import {
  DEFAULT_SESSION_EXPIRED_REASON,
  consumeSessionExpiredNotice,
  consumeSessionReturnUrl,
  persistSessionExpiredNotice,
  persistSessionReturnUrl,
  splitReturnUrl,
} from "../../utils/sessionExpiryPolicy.js";

const REDIRECT_COUNTDOWN_SECONDS = 6;

export {
  persistSessionExpiredNotice,
  consumeSessionExpiredNotice,
  persistSessionReturnUrl,
  consumeSessionReturnUrl,
};

export default function SessionExpiryHandler() {
  const location = useLocation();
  const navigate = useNavigate();
  const { status, sessionExpiredReason, acknowledgeSessionExpiry } = useAuth();
  const [countdown, setCountdown] = useState(REDIRECT_COUNTDOWN_SECONDS);
  const [simulatedReason, setSimulatedReason] = useState("");
  const redirectingRef = useRef(false);

  const isPublicPage = isPublicAuthOrGuestPath(location.pathname);
  const isModalVisible =
    !isPublicPage && (status === "session-expired" || Boolean(simulatedReason));
  const activeReason =
    redactSensitiveText(simulatedReason || sessionExpiredReason) || DEFAULT_SESSION_EXPIRED_REASON;

  const proceedToLogin = useCallback(() => {
    if (redirectingRef.current) return;
    redirectingRef.current = true;

    const safeReturnUrl = persistSessionReturnUrl(
      location.pathname,
      location.search,
    );
    const fromLocation = splitReturnUrl(safeReturnUrl);

    persistSessionExpiredNotice(activeReason);
    setSimulatedReason("");
    acknowledgeSessionExpiry();
    navigate("/login", {
      replace: true,
      state: {
        from: fromLocation,
        sessionExpiredNotice: activeReason,
      },
    });
  }, [
    location.pathname,
    location.search,
    activeReason,
    acknowledgeSessionExpiry,
    navigate,
  ]);

  useEffect(() => {
    if (!isModalVisible) {
      redirectingRef.current = false;
    }
  }, [isModalVisible]);

  useEffect(() => {
    return authEvents.on((eventName, payload) => {
      if (eventName === "forbidden") {
        toast.warning({
          title: "Không đủ quyền truy cập",
          message:
            payload?.message ||
            "Bạn không có quyền thực hiện thao tác hoặc truy cập tài nguyên này.",
          dedupeKey: "auth:forbidden",
        });
      }

      if (eventName === "session-expiring-soon") {
        toast.warning({
          title: "Phiên đăng nhập sắp hết hạn",
          message:
            payload?.message ||
            "Phiên làm việc của bạn sắp hết hạn. Vui lòng lưu công việc đang thực hiện.",
          dedupeKey: "auth:session-expiring-soon",
          duration: 7000,
        });
      }

      if (
        eventName === "session-expired" &&
        !isPublicAuthOrGuestPath(window.location?.pathname)
      ) {
        toast.warning({
          title: "Phiên đăng nhập đã hết hạn",
          message: payload?.reason || DEFAULT_SESSION_EXPIRED_REASON,
          dedupeKey: "auth:session-expired",
          duration: 6000,
        });
      }
    });
  }, []);

  useEffect(() => {
    if (typeof window === "undefined") return undefined;
    if (!envConfig.enableDebugEvents) return undefined;
    const handleSimulateExpiry = (event) => {
      const reason = redactSensitiveText(event?.detail?.reason) || DEFAULT_SESSION_EXPIRED_REASON;
      setSimulatedReason(reason);
      toast.warning({
        title: "Phiên đăng nhập đã hết hạn",
        message: reason,
        dedupeKey: "auth:session-expired-simulated",
      });
    };
    window.addEventListener("smartrec:simulate-session-expired", handleSimulateExpiry);
    return () => {
      window.removeEventListener(
        "smartrec:simulate-session-expired",
        handleSimulateExpiry,
      );
    };
  }, []);

  useEffect(() => {
    if (!isModalVisible) {
      setCountdown(REDIRECT_COUNTDOWN_SECONDS);
      return undefined;
    }

    setCountdown(REDIRECT_COUNTDOWN_SECONDS);
    const intervalId = window.setInterval(() => {
      setCountdown((prev) => {
        if (prev <= 1) {
          window.clearInterval(intervalId);
          return 0;
        }
        return prev - 1;
      });
    }, 1000);

    return () => window.clearInterval(intervalId);
  }, [isModalVisible]);

  useEffect(() => {
    if (isModalVisible && countdown === 0) {
      proceedToLogin();
    }
  }, [isModalVisible, countdown, proceedToLogin]);

  if (!isModalVisible) return null;

  const displayReturnPath = sanitizeReturnUrl(location.pathname, location.search);

  return (
    <div
      className="sr-session-backdrop"
      role="dialog"
      aria-modal="true"
      aria-labelledby="sr-session-expired-title"
      data-testid="session-expiry-modal"
    >
      <div className="sr-session-modal">
        <div className="sr-session-header">
          <span className="sr-session-badge" aria-hidden="true">
            <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round">
              <circle cx="12" cy="12" r="10" />
              <polyline points="12 6 12 12 16 14" />
            </svg>
          </span>
          <div>
            <h2 id="sr-session-expired-title" className="sr-session-title">
              Phiên đăng nhập đã hết hạn
            </h2>
            <p className="sr-session-desc">{activeReason}</p>
          </div>
        </div>

        <div className="sr-session-meta">
          Sau khi đăng nhập lại, hệ thống sẽ tự động đưa bạn quay về trang hiện tại (
          <code>{displayReturnPath}</code>). Tự động chuyển trang sau{" "}
          <strong>{countdown}s</strong>.
        </div>

        <div className="sr-session-actions">
          <button
            type="button"
            autoFocus
            className="sr-session-btn-primary"
            onClick={proceedToLogin}
          >
            Đăng nhập lại ngay
          </button>
        </div>
      </div>
    </div>
  );
}
