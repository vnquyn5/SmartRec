import { create } from "zustand";
import {
  DEFAULT_DEDUPE_WINDOW_MS,
  DEFAULT_DURATION_BY_TYPE,
  MAX_VISIBLE_TOASTS,
  TOAST_TYPES,
  enqueueToastItem,
  redactSensitiveText,
  shouldSuppressDuplicateToast,
} from "../utils/toastPolicy.js";
import { buildRateLimitToastPayload } from "../utils/rateLimitPolicy.js";

const recentToastTimestamps = new Map();
let sequence = 0;

function nextToastId() {
  sequence += 1;
  return `toast-${Date.now()}-${sequence}`;
}

function normalizeRateLimitMeta(rateLimit) {
  if (!rateLimit || typeof rateLimit !== "object") return null;
  return {
    statusCode: Number(rateLimit.statusCode) || 429,
    retryAfterSeconds: Number(rateLimit.retryAfterSeconds) || 0,
    retryUntil: Number(rateLimit.retryUntil) || 0,
    scopeLabel: redactSensitiveText(rateLimit.scopeLabel || ""),
    limit:
      rateLimit.limit !== null && rateLimit.limit !== undefined
        ? Number(rateLimit.limit)
        : null,
    remaining:
      rateLimit.remaining !== null && rateLimit.remaining !== undefined
        ? Number(rateLimit.remaining)
        : null,
  };
}

function normalizeToastInput(type, input, extra = {}) {
  const payload =
    typeof input === "string"
      ? { message: input, ...extra }
      : { ...(input || {}), ...extra };

  const normalizedType = Object.values(TOAST_TYPES).includes(type)
    ? type
    : TOAST_TYPES.INFO;

  const title = redactSensitiveText(payload.title || "");
  const message = redactSensitiveText(payload.message || "");
  const duration =
    typeof payload.duration === "number" && payload.duration >= 0
      ? payload.duration
      : DEFAULT_DURATION_BY_TYPE[normalizedType];

  return {
    id: payload.id || nextToastId(),
    type: normalizedType,
    title,
    message,
    duration,
    dedupeKey: payload.dedupeKey || "",
    dedupeWindowMs:
      typeof payload.dedupeWindowMs === "number"
        ? payload.dedupeWindowMs
        : DEFAULT_DEDUPE_WINDOW_MS,
    rateLimit: normalizeRateLimitMeta(payload.rateLimit),
    action:
      payload.action && typeof payload.action.onClick === "function"
        ? {
            label: String(payload.action.label || "Thực hiện"),
            onClick: payload.action.onClick,
          }
        : null,
    createdAt: Date.now(),
  };
}

export const useToastStore = create((set) => ({
  toasts: [],

  pushToast: (type, input, extra = {}) => {
    const item = normalizeToastInput(type, input, extra);
    if (!item.title && !item.message) return null;

    const now = Date.now();
    if (
      shouldSuppressDuplicateToast(
        recentToastTimestamps,
        item.dedupeKey,
        now,
        item.dedupeWindowMs,
      )
    ) {
      return null;
    }

    if (item.dedupeKey) {
      recentToastTimestamps.set(item.dedupeKey, now);
    }

    set((state) => ({
      toasts: enqueueToastItem(state.toasts, item, {
        maxVisible: MAX_VISIBLE_TOASTS,
      }),
    }));

    return item.id;
  },

  dismissToast: (id) => {
    set((state) => ({
      toasts: state.toasts.filter((item) => item.id !== id),
    }));
  },

  clearToasts: () => {
    recentToastTimestamps.clear();
    set({ toasts: [] });
  },
}));

export const toast = {
  show: (type, input, extra) =>
    useToastStore.getState().pushToast(type, input, extra),
  success: (input, extra) =>
    useToastStore.getState().pushToast(TOAST_TYPES.SUCCESS, input, extra),
  info: (input, extra) =>
    useToastStore.getState().pushToast(TOAST_TYPES.INFO, input, extra),
  warning: (input, extra) =>
    useToastStore.getState().pushToast(TOAST_TYPES.WARNING, input, extra),
  error: (input, extra) =>
    useToastStore.getState().pushToast(TOAST_TYPES.ERROR, input, extra),
  rateLimit: (options = {}) => {
    const payload = buildRateLimitToastPayload(options);
    return useToastStore.getState().pushToast(payload.type, payload);
  },
  dismiss: (id) => useToastStore.getState().dismissToast(id),
  clear: () => useToastStore.getState().clearToasts(),
};
