import { api } from '../lib/http/client.js';

const EXPORT_FORMATS = {
  docx: {
    path: (meetingId) => `/meetings/${encodeURIComponent(meetingId)}/export-word`,
    extension: 'docx',
    mediaType: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
  },
  pdf: {
    path: (meetingId) => `/meetings/${encodeURIComponent(meetingId)}/export?format=pdf`,
    extension: 'pdf',
    mediaType: 'application/pdf',
  },
  csv: {
    path: (meetingId) => `/meetings/${encodeURIComponent(meetingId)}/export?format=csv`,
    extension: 'csv',
    mediaType: 'text/csv',
  },
  json: {
    path: (meetingId) => `/meetings/${encodeURIComponent(meetingId)}/export?format=json`,
    extension: 'json',
    mediaType: 'application/json',
  },
};

function templateRequestConfig(config = {}) {
  return { ...config, silentErrorToast: true };
}

function safeFilename(value, fallback, extension) {
  const basename = String(value || '')
    .split(/[\\/]/)
    .pop()
    .replace(/[\u0000-\u001f<>:"|?*]/g, '_')
    .replace(/^\.+/, '')
    .trim();
  const withoutExtension = basename.replace(/\.[^.]*$/, '') || fallback;
  return `${withoutExtension}.${extension}`;
}

function filenameFromDisposition(header, fallback, extension) {
  const encoded = String(header || '').match(/filename\*=UTF-8''([^;]+)/i)?.[1];
  let candidate = '';
  if (encoded) {
    try { candidate = decodeURIComponent(encoded.trim()); } catch { candidate = ''; }
  }
  if (!candidate) {
    const match = String(header || '').match(/filename\s*=\s*(?:"([^"]+)"|([^;]+))/i);
    candidate = match?.[1] || match?.[2] || '';
  }
  return safeFilename(candidate, fallback, extension);
}

async function serverErrorMessage(error) {
  const response = error?.cause?.response || error?.response;
  const data = response?.data;
  if (typeof Blob !== 'undefined' && data instanceof Blob) {
    try {
      const parsed = JSON.parse(await data.text());
      if (typeof parsed.message === 'string' && parsed.message.trim()) return parsed.message;
    } catch { /* Keep the mapped HTTP error message. */ }
  } else if (typeof data?.message === 'string' && data.message.trim()) {
    return data.message;
  }
  return error?.message || 'Backend không thể tạo tệp báo cáo.';
}

async function serverError(error) {
  const response = error?.cause?.response || error?.response;
  const data = response?.data;
  let parsed = data;
  if (typeof Blob !== 'undefined' && data instanceof Blob) {
    try { parsed = JSON.parse(await data.text()); } catch { parsed = null; }
  }
  const wrapped = new Error(await serverErrorMessage(error));
  wrapped.status = response?.status || error?.status;
  wrapped.code = parsed?.code || error?.code;
  return wrapped;
}

/** Downloads the Backend's persisted, owner-authorized reviewed report as a binary response. */
export async function downloadMeetingExport(meetingId, format) {
  const definition = EXPORT_FORMATS[format];
  if (!meetingId) throw new Error('Thiếu Meeting ID để xuất báo cáo.');
  if (!definition) throw new Error('Định dạng xuất không được Backend hỗ trợ.');

  try {
    const response = await api.get(definition.path(meetingId), { responseType: 'blob' });
    const blob = response?.data;
    const contentType = String(response?.headers?.['content-type'] || blob?.type || '').toLowerCase();
    if (!(blob instanceof Blob) || contentType.includes('application/json')
      || !contentType.includes(definition.mediaType)) {
      throw new Error('Backend trả về nội dung không đúng định dạng tệp yêu cầu.');
    }

    const fallbackName = `meeting-report-${String(meetingId).replace(/[^a-zA-Z0-9-]/g, '')}`;
    const fileName = filenameFromDisposition(
      response.headers?.['content-disposition'], fallbackName, definition.extension,
    );
    const objectUrl = URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = objectUrl;
    link.download = fileName;
    document.body.appendChild(link);
    link.click();
    link.remove();
    window.setTimeout(() => URL.revokeObjectURL(objectUrl), 1000);
    return { fileName, format };
  } catch (error) {
    throw await serverError(error);
  }
}

/** Reads only the persisted review snapshot after Backend ownership and audit checks. */
export async function getMeetingExportPreview(meetingId, config = {}) {
  if (!meetingId) throw new Error('Thiếu Meeting ID để xem trước báo cáo.');
  return api.get(`/meetings/${encodeURIComponent(meetingId)}/export/preview`, config);
}

export async function requestCustomMeetingReport(meetingId, prompt, config = {}) {
  if (!meetingId || !String(prompt || '').trim()) throw new Error('Cuộc họp và yêu cầu báo cáo là bắt buộc.');
  return api.post(`/meetings/${encodeURIComponent(meetingId)}/export/custom-report`, { prompt }, config);
}

export async function listMeetingTemplates(meetingId, config = {}) {
  if (!meetingId) throw new Error('Thiếu Meeting ID để tải biểu mẫu.');
  return api.get(`/meetings/${encodeURIComponent(meetingId)}/export/templates`, templateRequestConfig(config));
}

export async function uploadMeetingTemplate(meetingId, file, name, config = {}) {
  if (!meetingId || !file || !String(name || '').trim()) throw new Error('Cần chọn tệp DOCX và tên biểu mẫu.');
  const data = new FormData();
  data.append('file', file);
  data.append('name', String(name).trim());
  return api.post(`/meetings/${encodeURIComponent(meetingId)}/export/templates`, data, templateRequestConfig(config));
}

export async function analyzeMeetingTemplate(meetingId, templateId, config = {}) {
  return api.get(`/meetings/${encodeURIComponent(meetingId)}/export/templates/${encodeURIComponent(templateId)}/analysis`,
    templateRequestConfig(config));
}

export async function mapMeetingTemplate(meetingId, templateId, config = {}) {
  return api.post(`/meetings/${encodeURIComponent(meetingId)}/export/templates/${encodeURIComponent(templateId)}/mapping`,
    {}, templateRequestConfig(config));
}

export async function renameMeetingTemplate(meetingId, templateId, name, config = {}) {
  return api.patch(`/meetings/${encodeURIComponent(meetingId)}/export/templates/${encodeURIComponent(templateId)}`,
    { name }, templateRequestConfig(config));
}

export async function deleteMeetingTemplate(meetingId, templateId, config = {}) {
  return api.delete(`/meetings/${encodeURIComponent(meetingId)}/export/templates/${encodeURIComponent(templateId)}`,
    templateRequestConfig(config));
}

async function downloadGeneratedDocx(path, payload, config = {}) {
  try {
    const response = await api.post(path, payload, templateRequestConfig({ ...config, responseType: 'blob' }));
    const blob = response?.data;
    const contentType = String(response?.headers?.['content-type'] || blob?.type || '').toLowerCase();
    if (!(blob instanceof Blob) || !contentType.includes(EXPORT_FORMATS.docx.mediaType)) {
      throw new Error('Backend trả về nội dung không đúng định dạng DOCX.');
    }
    const fallbackName = 'smartrec-meeting-report.docx';
    const fileName = filenameFromDisposition(response.headers?.['content-disposition'], fallbackName, 'docx');
    const objectUrl = URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = objectUrl;
    link.download = fileName;
    document.body.appendChild(link);
    link.click();
    link.remove();
    window.setTimeout(() => URL.revokeObjectURL(objectUrl), 1000);
    return { fileName, format: 'docx' };
  } catch (error) {
    throw await serverError(error);
  }
}

export function downloadConfirmedCustomReport(meetingId, content, config = {}) {
  return downloadGeneratedDocx(`/meetings/${encodeURIComponent(meetingId)}/export/custom-word`, { content }, config);
}

export function downloadMappedTemplate(meetingId, templateId, fields, config = {}) {
  return downloadGeneratedDocx(
    `/meetings/${encodeURIComponent(meetingId)}/export/templates/${encodeURIComponent(templateId)}/docx`,
    { fields },
    config,
  );
}
