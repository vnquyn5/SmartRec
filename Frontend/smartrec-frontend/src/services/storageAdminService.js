import { api as httpClient } from '../lib/http/client.js';

export const STORAGE_STATUSES = [
  'ALL',
  'UPLOADED',
  'TRASHED',
  'UPLOADING',
  'INTEGRITY_FAILED',
];

export const CLEANUP_TASK_TYPES = {
  EXPIRED_TRASH: 'EXPIRED_TRASH',
  STALE_PENDING_UPLOADS: 'STALE_PENDING_UPLOADS',
  CANCELLED_CHUNK_SESSIONS: 'CANCELLED_CHUNK_SESSIONS',
  ORPHAN_MINIO_OBJECTS: 'ORPHAN_MINIO_OBJECTS',
  ALL_SAFE: 'ALL_SAFE',
};

export function formatBytes(bytes) {
  const value = Number(bytes || 0);
  if (!Number.isFinite(value) || value <= 0) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  const exp = Math.min(Math.floor(Math.log(value) / Math.log(1024)), units.length - 1);
  const scaled = value / 1024 ** exp;
  return `${scaled >= 100 || exp === 0 ? scaled.toFixed(0) : scaled.toFixed(1)} ${units[exp]}`;
}

export function formatDateTime(isoString) {
  if (!isoString) return '—';
  const date = new Date(isoString);
  if (Number.isNaN(date.getTime())) return '—';
  return date.toLocaleString('vi-VN', {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  });
}

function unwrapResponse(res) {
  if (res && typeof res === 'object' && 'config' in res && 'data' in res) {
    return res.data;
  }
  return res;
}

export async function getStorageOverview(client = httpClient) {
  try {
    const response = await client.get('/admin/storage/overview');
    return { data: unwrapResponse(response), source: 'api' };
  } catch (error) {
    throw error;
  }
}

export async function getStorageObjects(filters = {}, client = httpClient) {
  const params = {
    status: filters.status && filters.status !== 'ALL' ? filters.status : undefined,
    keyword: filters.keyword?.trim() || undefined,
    sort: filters.sort || 'created_at,desc',
    page: filters.page ?? 0,
    size: filters.size ?? 8,
  };
  try {
    const response = await client.get('/admin/storage/objects', { params });
    return { data: unwrapResponse(response), source: 'api' };
  } catch (error) {
    throw error;
  }
}

export async function getOrphanObjects(client = httpClient) {
  try {
    const response = await client.get('/admin/storage/orphans');
    const payload = unwrapResponse(response);
    return { data: Array.isArray(payload) ? payload : [], source: 'api' };
  } catch (error) {
    throw error;
  }
}

export async function runStorageCleanup(taskType, client = httpClient) {
  try {
    const response = await client.post('/admin/storage/cleanup', { taskType });
    return { data: unwrapResponse(response), source: 'api' };
  } catch (error) {
    throw error;
  }
}

export async function deleteStorageObject(mediaFileId, force = false, client = httpClient) {
  try {
    await client.delete(`/admin/storage/objects/${mediaFileId}`, {
      params: { force },
    });
    return { source: 'api' };
  } catch (error) {
    throw error;
  }
}

export async function deleteOrphanObjects(objectKeys = [], client = httpClient) {
  try {
    const response = await client.delete('/admin/storage/orphans', {
      data: { objectKeys },
    });
    return { data: unwrapResponse(response), source: 'api' };
  } catch (error) {
    throw error;
  }
}
