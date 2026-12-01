import React, { useEffect, useRef, useState } from "react";
import { toast, useToastStore } from "../../store/toastStore.js";
import { TOAST_TYPES } from "../../utils/toastPolicy.js";
import "./ToastContainer.css";

function ToastIcon({ type }) {
  if (type === TOAST_TYPES.SUCCESS) {
    return (
      <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
        <path d="M20 6 9 17l-5-5" />
      </svg>
    );
  }
  if (type === TOAST_TYPES.WARNING) {
    return (
      <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
        <path d="M12 9v4" />
        <path d="M12 17h.01" />
        <path d="M10.29 3.86 1.82 18a2 2 0 0 0 1.71 3h16.94a2 2 0 0 0 1.71-3L13.71 3.86a2 2 0 0 0-3.42 0Z" />
      </svg>
    );
  }
  if (type === TOAST_TYPES.ERROR) {
    return (
      <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
        <circle cx="12" cy="12" r="10" />
        <path d="m15 9-6 6" />
        <path d="m9 9 6 6" />
      </svg>
    );
  }
  return (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <circle cx="12" cy="12" r="10" />
      <path d="M12 16v-4" />
      <path d="M12 8h.01" />
    </svg>
  );
}

function ToastItem({ item, onDismiss }) {
  const [paused, setPaused] = useState(false);
  const remainingRef = useRef(item.duration);
  const startedAtRef = useRef(Date.now());
  const timerRef = useRef(null);

  useEffect(() => {
    if (!item.duration || item.duration <= 0) return undefined;
    if (paused) return undefined;

    startedAtRef.current = Date.now();
    timerRef.current = window.setTimeout(() => {
      onDismiss(item.id);
    }, Math.max(0, remainingRef.current));

    return () => {
      window.clearTimeout(timerRef.current);
      const elapsed = Date.now() - startedAtRef.current;
      remainingRef.current = Math.max(0, remainingRef.current - elapsed);
    };
  }, [item.id, item.duration, paused, onDismiss]);

  const isAssertive = item.type === TOAST_TYPES.ERROR;

  return (
    <div
      role={isAssertive ? "alert" : "status"}
      aria-live={isAssertive ? "assertive" : "polite"}
      data-testid={`toast-${item.type}`}
      className={`sr-toast-card sr-toast-card--${item.type}${paused ? " sr-toast-card--paused" : ""}`}
      onMouseEnter={() => setPaused(true)}
      onMouseLeave={() => setPaused(false)}
    >
      <span className={`sr-toast-icon sr-toast-icon--${item.type}`}>
        <ToastIcon type={item.type} />
      </span>

      <div className="sr-toast-body">
        {item.title && <p className="sr-toast-title">{item.title}</p>}
        {item.message && <p className="sr-toast-message">{item.message}</p>}
        {item.action && (
          <button
            type="button"
            className="sr-toast-action"
            onClick={() => {
              item.action.onClick();
              onDismiss(item.id);
            }}
          >
            {item.action.label}
          </button>
        )}
      </div>

      <button
        type="button"
        className="sr-toast-close"
        aria-label="Đóng thông báo"
        onClick={() => onDismiss(item.id)}
      >
        ×
      </button>

      {item.duration > 0 && (
        <span
          aria-hidden="true"
          className={`sr-toast-progress sr-toast-progress--${item.type}`}
          style={{ animationDuration: `${item.duration}ms` }}
        />
      )}
    </div>
  );
}

export default function ToastContainer() {
  const toasts = useToastStore((state) => state.toasts);
  const dismissToast = useToastStore((state) => state.dismissToast);

  useEffect(() => {
    if (typeof window === "undefined") return undefined;
    const handleSimulateToast = (event) => {
      const detail = event?.detail || {};
      const type = detail.type || TOAST_TYPES.INFO;
      toast.show(type, {
        title: detail.title || "Thông báo hệ thống",
        message: detail.message || "Đây là thông báo kiểm thử UI Toast Notification.",
        duration: detail.duration,
        dedupeKey: detail.dedupeKey,
      });
    };
    window.addEventListener("smartrec:simulate-toast", handleSimulateToast);
    return () => {
      window.removeEventListener("smartrec:simulate-toast", handleSimulateToast);
    };
  }, []);

  if (!toasts.length) return null;

  return (
    <section
      aria-label="Thông báo hệ thống"
      className="sr-toast-viewport"
      data-testid="toast-viewport"
    >
      {toasts.map((item) => (
        <ToastItem key={item.id} item={item} onDismiss={dismissToast} />
      ))}
    </section>
  );
}

