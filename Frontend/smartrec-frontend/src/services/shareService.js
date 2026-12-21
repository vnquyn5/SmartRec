import { api as httpClient } from "../lib/http/client.js";
import { normalizeShareLink } from "../types/share.js";

function requireMeetingId(meetingId) {
  if (!meetingId) throw new Error("meetingId không hợp lệ");
  return encodeURIComponent(meetingId);
}

function requireShareLinkId(linkId) {
  if (!linkId) throw new Error("Thiếu ID liên kết chia sẻ.");
  return encodeURIComponent(linkId);
}

function serverMessage(error, fallback) {
  const message = error?.response?.data?.message || error?.message;
  return new Error(message || fallback, { cause: error });
}

export async function getMeetingShareLinks(meetingId) {
  const path = `/meetings/${requireMeetingId(meetingId)}/share-links`;
  try {
    const response = await httpClient.get(path);
    const rows = response?.data ?? response;
    if (!Array.isArray(rows)) throw new Error("Backend trả về danh sách liên kết không hợp lệ.");
    return rows.map((item) => normalizeShareLink(item, meetingId)).filter(Boolean);
  } catch (error) {
    throw serverMessage(error, "Không thể tải liên kết chia sẻ từ Backend.");
  }
}

export async function createMeetingShareLink(meetingId, {
  expiresInDays = 7,
  passcode = null,
} = {}) {
  const path = `/meetings/${requireMeetingId(meetingId)}/share-links`;
  const expiresAt = expiresInDays == null
    ? null
    : new Date(Date.now() + Number(expiresInDays) * 24 * 60 * 60 * 1000).toISOString();

  if (passcode != null && (String(passcode).length < 4 || String(passcode).length > 72)) {
    throw new Error("Mật mã phải có từ 4 đến 72 ký tự.");
  }

  try {
    const response = await httpClient.post(path, { expiresAt, passcode });
    const created = normalizeShareLink(response?.data ?? response, meetingId);
    if (!created?.id || !created?.token || !created?.shareUrl) {
      throw new Error("Backend không trả về token và đường dẫn của liên kết vừa tạo.");
    }
    return created;
  } catch (error) {
    throw serverMessage(error, "Không thể tạo liên kết chia sẻ trên Backend.");
  }
}

export async function revokeMeetingShareLink(meetingId, linkId) {
  const path = `/meetings/${requireMeetingId(meetingId)}/share-links/${requireShareLinkId(linkId)}`;
  try {
    await httpClient.delete(path);
  } catch (error) {
    throw serverMessage(error, "Không thể thu hồi liên kết trên Backend.");
  }
}

export async function updateMeetingShareLinkPasscode(meetingId, linkId, passcode) {
  const path = `/meetings/${requireMeetingId(meetingId)}/share-links/${requireShareLinkId(linkId)}`;
  if (passcode !== null && (String(passcode).length < 4 || String(passcode).length > 72)) {
    throw new Error("Mật mã phải có từ 4 đến 72 ký tự.");
  }

  try {
    const response = await httpClient.patch(path, { passcode });
    return normalizeShareLink(response?.data ?? response, meetingId);
  } catch (error) {
    throw serverMessage(error, "Không thể cập nhật mật mã liên kết trên Backend.");
  }
}

export async function getPublicShareMetadata(token, accessToken = null) {
  if (!token) throw new Error("Thiếu token liên kết chia sẻ.");
  try {
    const response = await httpClient.get(`/public/share/${encodeURIComponent(token)}`, {
      skipAuth: true,
      ...(accessToken ? { headers: { Authorization: `Bearer ${accessToken}` } } : {}),
    });
    return response?.data ?? response;
  } catch (error) {
    throw serverMessage(error, "Không thể xác minh liên kết chia sẻ.");
  }
}

export async function verifyPublicSharePasscode(token, passcode) {
  if (!token) throw new Error("Thiếu token liên kết chia sẻ.");
  try {
    const response = await httpClient.post(
      `/public/share/${encodeURIComponent(token)}/verify`,
      { passcode },
      { skipAuth: true },
    );
    return response?.data ?? response;
  } catch (error) {
    throw serverMessage(error, "Mật mã không hợp lệ hoặc liên kết không còn khả dụng.");
  }
}
