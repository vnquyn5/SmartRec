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
};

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
    throw new Error(await serverErrorMessage(error));
  }
}
