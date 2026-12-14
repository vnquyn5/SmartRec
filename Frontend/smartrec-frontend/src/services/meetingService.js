import { api as httpClient } from "../lib/http/client.js";

const normalizePageResponse = (response) => {
  const content = Array.isArray(response?.content) ? response.content : [];
  const pageNumber = Number(response?.pageNumber ?? response?.page ?? 0);
  const pageSize = Number(response?.pageSize ?? response?.size ?? 10);
  const totalElements = Number(response?.totalElements ?? content.length);
  const totalPages = Number(
    response?.totalPages ??
    (totalElements ? Math.ceil(totalElements / pageSize) : 0),
  );

  return {
    content,
    pageNumber,
    pageSize,
    totalElements,
    totalPages,
    first: response?.first ?? pageNumber === 0,
    last: response?.last ?? (totalPages === 0 || pageNumber >= totalPages - 1),
  };
};

export async function getMeetings({
  page = 0,
  size = 10,
  status = "",
  keyword = "",
  folderId,
  silentErrorToast = false,
} = {}) {
  const response = await httpClient.get("/meetings", {
    silentErrorToast,
    params: {
      page,
      size,
      ...(status ? { status } : {}),
      ...(keyword ? { keyword } : {}),
      ...(folderId ? { folderId } : {}),
    },
  });
  return normalizePageResponse(response);
}

export async function getAllMeetings({
  status = "",
  keyword = "",
  folderId,
  size = 100,
  silentErrorToast = false,
} = {}) {
  const filters = { status, keyword, folderId, size, silentErrorToast };
  const firstPage = await getMeetings({ page: 0, ...filters });
  if (firstPage.totalPages <= 1) return firstPage;

  const remainingPages = await Promise.all(
    Array.from({ length: firstPage.totalPages - 1 }, (_, index) =>
      getMeetings({ page: index + 1, ...filters }),
    ),
  );

  return {
    ...firstPage,
    content: [
      ...firstPage.content,
      ...remainingPages.flatMap((page) => page.content),
    ],
  };
}

export async function deleteMeeting(id, options = {}) {
  return httpClient.delete(`/meetings/${id}`, options);
}

export async function getMeetingPlaybackUrl(id, signal) {
  return httpClient.get(`/meetings/${id}/playback-url`, { signal });
}

export async function downloadMeeting(id) {
  return httpClient.get(`/meetings/${id}/download`, {
    responseType: "blob",
    timeout: 0,
  });
}

export async function downloadMeetings(ids) {
  return httpClient.post("/meetings/download", ids, {
    responseType: "blob",
    timeout: 0,
  });
}

export async function renameMeeting(id, fileName) {
  return httpClient.patch(`/meetings/${id}/name`, { fileName });
}

export async function startMeetingProcessing(id) {
  return httpClient.post(`/meetings/${id}/process`);
}

export async function getJob(id, options = {}) {
  return httpClient.get(`/jobs/${id}`, options);
}

export async function getJobSnapshot(id, options = {}) {
  return httpClient.get(`/jobs/${id}/snapshot`, options);
}

export async function pauseJob(id, options = {}) {
  return httpClient.post(`/jobs/${id}/pause`, {}, options);
}

export async function resumeJob(id, options = {}) {
  return httpClient.post(`/jobs/${id}/resume`, {}, options);
}

export async function cancelJob(id, options = {}) {
  return httpClient.post(`/jobs/${id}/cancel`, {}, options);
}

export async function retryJob(id, options = {}) {
  return httpClient.post(`/jobs/${id}/retry`, {}, options);
}
