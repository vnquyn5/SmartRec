function errorCode(error) {
  return String(error?.code || error?.response?.data?.code || '');
}

function httpStatus(error) {
  return Number(error?.status || error?.response?.status) || null;
}

export function isTemplateReviewConfirmationError(error) {
  return httpStatus(error) === 409 && errorCode(error).includes('REVIEW_NOT_CONFIRMED');
}

export function isAiTemplateMappingFailure(error) {
  const code = errorCode(error);
  const status = httpStatus(error);
  return (status === 502 || status === 503)
    && (code === 'CUSTOM_AI_TASK_FAILED' || code.startsWith('AI_ENGINE_') || code.startsWith('LOCAL_ADAPTER_'));
}

export function buildManualTemplateMapping(fields = []) {
  return {
    mappings: fields.map((field) => ({
      fieldId: field.fieldId,
      value: '',
      status: 'MISSING',
      sourceRefs: [],
    })),
    missingInformation: fields.length > 0 ? ['AI mapping unavailable; fill each field manually.'] : [],
    modelIdentifier: null,
    modelConfigVersion: null,
  };
}

export function formatTemplateError(error, fallback) {
  const code = errorCode(error);
  const status = httpStatus(error);
  const safeCode = /^[A-Z][A-Z0-9_]{0,95}$/.test(code) ? code : '';

  if (isTemplateReviewConfirmationError(error)) {
    return 'Chưa có Review-Save hợp lệ cho dữ liệu này. Hãy xác nhận Review-Save rồi thử lại.';
  }
  if (code === 'TEMPLATE_STORAGE_UNAVAILABLE') {
    return 'Không đọc/ghi được biểu mẫu trong MinIO (HTTP 503). Kiểm tra kho lưu trữ rồi thử lại.';
  }
  if (code === 'USER_TEMPLATE_INTEGRITY_FAILED' || code === 'USER_TEMPLATE_STORAGE_INVALID') {
    return 'Không xác minh được tệp biểu mẫu trong kho. Hãy tải lại DOCX.';
  }
  if (code === 'TEMPLATE_DOCX_INVALID' || status === 400) {
    return error?.message || 'Tệp DOCX không hợp lệ hoặc có cấu trúc chưa được hỗ trợ (HTTP 400).';
  }
  if (isAiTemplateMappingFailure(error)) {
    return `AI Engine không hoàn thành mapping (HTTP ${status}${safeCode ? ` · ${safeCode}` : ''}). Có thể điền các trường thủ công bên dưới.`;
  }
  if (status === 502 || status === 503) {
    return `Dịch vụ xuất biểu mẫu tạm thời lỗi (HTTP ${status}${safeCode ? ` · ${safeCode}` : ''}).`;
  }
  if (error?.message && error.message.length < 300) return error.message;
  if (safeCode && status) return `${fallback} (HTTP ${status} · ${safeCode}).`;
  return fallback;
}
