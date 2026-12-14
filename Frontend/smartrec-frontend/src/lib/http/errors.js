import axios from "axios";
import {
  redactSensitiveText,
  resolveHttpErrorMessage,
} from "../../utils/toastPolicy.js";
import {
  extractRateLimitQuota,
  parseRetryAfterSeconds,
} from "../../utils/rateLimitPolicy.js";

export function toAppError(err) {
  if (axios.isCancel(err)) {
    return { kind: "canceled", message: "Yêu cầu đã bị huỷ.", cause: err };
  }
  if (axios.isAxiosError(err)) {
    const e = err;
    if (e.code === "ECONNABORTED") {
      return {
        kind: "timeout",
        message: "Yêu cầu quá thời gian chờ. Vui lòng thử lại.",
        cause: err,
      };
    }
    if (!e.response) {
      return {
        kind: "network",
        message: "Không kết nối được tới máy chủ. Vui lòng kiểm tra kết nối mạng.",
        cause: err,
      };
    }
    const status = e.response.status;
    const rawMessage = e.response.data?.message || e.response.data?.error;
    const rateLimitFields =
      status === 429
        ? {
            retryAfterSeconds: parseRetryAfterSeconds(
              e.response.headers,
              e.response.data,
            ),
            ...extractRateLimitQuota(e.response.headers),
            endpoint: e.config?.url || "",
          }
        : {};

    return {
      kind: "http",
      status,
      code: e.response.data?.code,
      message: resolveHttpErrorMessage(status, rawMessage),
      detail: redactSensitiveText(e.response.data?.detail || ""),
      requestId: e.config?.headers?.["X-Request-Id"],
      ...rateLimitFields,
      cause: err,
    };
  }
  const fallbackMessage = redactSensitiveText(err?.message);
  return {
    kind: "unknown",
    message: fallbackMessage || "Đã có lỗi không xác định.",
    cause: err,
  };
}
