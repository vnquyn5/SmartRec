import { api as httpClient } from '../lib/http/client.js';

const STORAGE_PREFIX = 'smartrec.review.v1';

function buildKey(scope, meetingId) {
  const safeId = meetingId ? String(meetingId).trim() : 'default';
  return `${STORAGE_PREFIX}.${scope}.${safeId || 'default'}`;
}

function readStorageJson(key, fallback) {
  try {
    if (typeof window === 'undefined' || !window.localStorage) return fallback;
    const raw = window.localStorage.getItem(key);
    if (!raw) return fallback;
    return JSON.parse(raw);
  } catch {
    return fallback;
  }
}

function writeStorageJson(key, value) {
  try {
    if (typeof window === 'undefined' || !window.localStorage) return false;
    window.localStorage.setItem(key, JSON.stringify(value));
    return true;
  } catch {
    return false;
  }
}

/**
 * Checks whether custom task edits are stored for a meeting.
 */
export function hasSavedMeetingTasks(meetingId) {
  const saved = readStorageJson(buildKey('tasks', meetingId), null);
  return Array.isArray(saved);
}

/**
 * Loads saved tasks for a meeting, falling back to default/mock tasks.
 */
export function loadMeetingTasks(meetingId, fallbackTasks = []) {
  const saved = readStorageJson(buildKey('tasks', meetingId), null);
  return Array.isArray(saved) ? saved : fallbackTasks;
}

/** Saves an authenticated human review through the persist-and-audit Backend endpoint. */
export async function saveMeetingReview(meetingId, jobId, {
  summary,
  actionItems = [],
  newActionItems,
  removedActionItemIds,
  transcriptCorrections,
} = {}) {
  if (!meetingId || !jobId) {
    throw new Error('Thiếu Meeting ID hoặc Job ID để lưu review.');
  }
  if (typeof summary !== 'string' || !summary.trim()) {
    throw new Error('Tóm tắt review không được để trống.');
  }
  return httpClient.post(`/meetings/${encodeURIComponent(meetingId)}/review-save`, {
    jobId,
    summary: { executiveSummary: summary.trim() },
    actionItems,
    ...(newActionItems ? { newActionItems } : {}),
    ...(removedActionItemIds ? { removedActionItemIds } : {}),
    ...(transcriptCorrections ? { transcriptCorrections } : {}),
  });
}

export async function getMeetingReviewHistory(meetingId) {
  if (!meetingId) throw new Error('Thiếu Meeting ID để tải lịch sử review.');
  return httpClient.get(`/meetings/${encodeURIComponent(meetingId)}/review-history`);
}

/** Persists task edits as a local draft only; this is not Backend review persistence. */
export async function saveMeetingTasks(meetingId, tasks) {
  const normalized = Array.isArray(tasks) ? tasks : [];
  if (!writeStorageJson(buildKey('tasks', meetingId), normalized)) {
    throw new Error('Không thể lưu bản nháp công việc trên trình duyệt này.');
  }
  return normalized;
}

export function loadTaskDescriptions(meetingId) {
  const saved = readStorageJson(buildKey('task_descriptions', meetingId), {});
  return saved && typeof saved === 'object' && !Array.isArray(saved) ? saved : {};
}

export function saveTaskDescriptions(meetingId, descriptionMap) {
  const safeMap = descriptionMap && typeof descriptionMap === 'object' && !Array.isArray(descriptionMap)
    ? descriptionMap
    : {};
  return writeStorageJson(buildKey('task_descriptions', meetingId), safeMap);
}

export function loadTranscriptEditHistory(meetingId) {
  const saved = readStorageJson(buildKey('transcript_history', meetingId), {});
  return saved && typeof saved === 'object' && !Array.isArray(saved) ? saved : {};
}

export function appendTranscriptEditHistory(meetingId, segmentId, entry) {
  if (!meetingId || !segmentId || !entry) return {};
  const key = String(segmentId);
  const current = loadTranscriptEditHistory(meetingId);
  const existing = Array.isArray(current[key]) ? current[key] : [];
  const next = {
    ...current,
    [key]: [
      {
        versionId: `ver-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
        previousText: entry.previousText ?? '',
        nextText: entry.nextText ?? '',
        action: entry.action || 'EDIT',
        savedAt: new Date().toISOString(),
      },
      ...existing,
    ].slice(0, 20),
  };
  writeStorageJson(buildKey('transcript_history', meetingId), next);
  return next;
}

/**
 * Clears saved task overrides for a meeting so it reverts to original AI tasks.
 */
export function resetMeetingTasks(meetingId) {
  try {
    if (typeof window === 'undefined' || !window.localStorage) return false;
    window.localStorage.removeItem(buildKey('tasks', meetingId));
    return true;
  } catch {
    return false;
  }
}

/**
 * Loads edited transcript segment text overrides keyed by chunkKey.
 */
export function loadTranscriptOverrides(meetingId) {
  const saved = readStorageJson(buildKey('transcript_overrides', meetingId), {});
  return saved && typeof saved === 'object' && !Array.isArray(saved) ? saved : {};
}

/**
 * Persists transcript segment text overrides keyed by chunkKey.
 */
export async function saveTranscriptOverrides(meetingId, overridesMap) {
  const safeMap =
    overridesMap && typeof overridesMap === 'object' && !Array.isArray(overridesMap)
      ? overridesMap
      : {};
  writeStorageJson(buildKey('transcript_overrides', meetingId), safeMap);
  return safeMap;
}

/**
 * Clears all saved transcript text overrides for a meeting.
 */
export function resetTranscriptOverrides(meetingId) {
  try {
    if (typeof window === 'undefined' || !window.localStorage) return false;
    window.localStorage.removeItem(buildKey('transcript_overrides', meetingId));
    return true;
  } catch {
    return false;
  }
}

/**
 * Loads local speaker display name overrides keyed by speakerId/originalLabel.
 */
export function loadSpeakerNameOverrides(meetingId) {
  const saved = readStorageJson(buildKey('speaker_names', meetingId), {});
  return saved && typeof saved === 'object' && !Array.isArray(saved) ? saved : {};
}

/**
 * Persists local speaker display name overrides keyed by speakerId/originalLabel.
 */
export function saveSpeakerNameOverrides(meetingId, nameMap) {
  const safeMap =
    nameMap && typeof nameMap === 'object' && !Array.isArray(nameMap) ? nameMap : {};
  writeStorageJson(buildKey('speaker_names', meetingId), safeMap);
  return safeMap;
}

/**
 * Calls the backend speaker rename endpoint for a persisted meeting.
 */
export async function renameSpeakerApi(meetingId, { speakerId, speakerLabel, newName }) {
  if (!meetingId) {
    throw new Error('Thiếu mã cuộc họp để đổi tên người nói.');
  }
  return httpClient.put(`/meetings/${meetingId}/speakers/rename`, {
    ...(speakerId ? { speakerId } : {}),
    speakerLabel,
    newName,
  });
}
