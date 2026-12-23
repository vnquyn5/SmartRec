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

const EMPTY_REPORT_DRAFT = {
  title: null,
  titleStyle: null,
  fields: {},
  fieldStyles: {},
  summaryOverrides: {},
  summaryHeadings: {},
  summaryStyles: {},
  taskOverrides: {},
  taskStyles: {},
};

/**
 * Loads local inline-edited export report draft for a meeting (separate from Backend Review-Save).
 */
export function loadExportReportDraft(meetingId) {
  const saved = readStorageJson(buildKey('export_report_draft', meetingId), null);
  if (!saved || typeof saved !== 'object' || Array.isArray(saved)) {
    return {
      ...EMPTY_REPORT_DRAFT,
      fields: {},
      fieldStyles: {},
      summaryOverrides: {},
      summaryHeadings: {},
      summaryStyles: {},
      taskOverrides: {},
      taskStyles: {},
    };
  }
  return {
    title: typeof saved.title === 'string' && saved.title.trim() ? saved.title : null,
    titleStyle: saved.titleStyle && typeof saved.titleStyle === 'object' ? saved.titleStyle : null,
    fields: saved.fields && typeof saved.fields === 'object' ? saved.fields : {},
    fieldStyles: saved.fieldStyles && typeof saved.fieldStyles === 'object' ? saved.fieldStyles : {},
    summaryOverrides: saved.summaryOverrides && typeof saved.summaryOverrides === 'object' ? saved.summaryOverrides : {},
    summaryHeadings: saved.summaryHeadings && typeof saved.summaryHeadings === 'object' ? saved.summaryHeadings : {},
    summaryStyles: saved.summaryStyles && typeof saved.summaryStyles === 'object' ? saved.summaryStyles : {},
    taskOverrides: saved.taskOverrides && typeof saved.taskOverrides === 'object' ? saved.taskOverrides : {},
    taskStyles: saved.taskStyles && typeof saved.taskStyles === 'object' ? saved.taskStyles : {},
  };
}

/**
 * Saves local inline-edited export report draft for a meeting.
 */
export function saveExportReportDraft(meetingId, draft) {
  const normalized = {
    title: typeof draft?.title === 'string' && draft.title.trim() ? draft.title.trim() : null,
    titleStyle: draft?.titleStyle && typeof draft.titleStyle === 'object' ? draft.titleStyle : null,
    fields: draft?.fields && typeof draft.fields === 'object' ? draft.fields : {},
    fieldStyles: draft?.fieldStyles && typeof draft.fieldStyles === 'object' ? draft.fieldStyles : {},
    summaryOverrides: draft?.summaryOverrides && typeof draft.summaryOverrides === 'object' ? draft.summaryOverrides : {},
    summaryHeadings: draft?.summaryHeadings && typeof draft.summaryHeadings === 'object' ? draft.summaryHeadings : {},
    summaryStyles: draft?.summaryStyles && typeof draft.summaryStyles === 'object' ? draft.summaryStyles : {},
    taskOverrides: draft?.taskOverrides && typeof draft.taskOverrides === 'object' ? draft.taskOverrides : {},
    taskStyles: draft?.taskStyles && typeof draft.taskStyles === 'object' ? draft.taskStyles : {},
  };
  writeStorageJson(buildKey('export_report_draft', meetingId), normalized);
  return normalized;
}

/**
 * Clears local inline-edited export report draft for a meeting.
 */
export function clearExportReportDraft(meetingId) {
  try {
    if (typeof window === 'undefined' || !window.localStorage) return false;
    window.localStorage.removeItem(buildKey('export_report_draft', meetingId));
    return true;
  } catch {
    return false;
  }
}

/**
 * Applies inline report draft overrides onto a built export docModel without mutating Review-Save data.
 */
export function applyExportReportDraft(docModel, draft, includeCoverPage = true) {
  if (!docModel || !draft) return docModel;
  const fields = draft.fields || {};
  const summaryOverrides = draft.summaryOverrides || {};
  const summaryHeadings = draft.summaryHeadings || {};
  const taskOverrides = draft.taskOverrides || {};
  const nextTitle = typeof draft.title === 'string' && draft.title.trim()
    ? draft.title.trim()
    : docModel.title;

  const nextParticipants = typeof fields.participantsText === 'string'
    ? fields.participantsText.split(',').map((s) => s.trim()).filter(Boolean)
    : docModel.participants;

  const nextSummary = Array.isArray(docModel.summary)
    ? docModel.summary.map((item, idx) => {
        const key = String(idx);
        const hasContent = Object.hasOwn(summaryOverrides, key);
        const hasHeading = Object.hasOwn(summaryHeadings, key);
        if (!hasContent && !hasHeading) return item;
        return {
          ...item,
          ...(hasHeading ? { heading: summaryHeadings[key] } : {}),
          ...(hasContent ? { content: summaryOverrides[key] } : {}),
        };
      })
    : [];

  const nextTasks = Array.isArray(docModel.tasks)
    ? docModel.tasks.map((task, idx) => {
        const key = String(idx);
        const patch = taskOverrides[key];
        if (!patch || typeof patch !== 'object') return task;
        return {
          ...task,
          ...(typeof patch.content === 'string' ? { content: patch.content } : {}),
          ...(typeof patch.description === 'string' ? { description: patch.description } : {}),
          ...(typeof patch.assignee === 'string' ? { assignee: patch.assignee } : {}),
          ...(typeof patch.responsible === 'string' ? { responsible: patch.responsible } : {}),
          ...(typeof patch.deadline === 'string' ? { deadline: patch.deadline } : {}),
        };
      })
    : [];

  const wordText = [
    nextTitle,
    ...nextSummary.map((s) => `${s.heading || ''} ${s.content || ''}`),
    ...nextTasks.map((t) => `${t.content || ''} ${t.description || ''}`),
    ...(docModel.transcript || []).map((t) => t.text || ''),
  ].join(' ').trim();
  const wordCount = wordText ? wordText.split(/\s+/).length : 0;

  return {
    ...docModel,
    title: nextTitle,
    ...(typeof fields.documentSubtitle === 'string' ? { documentSubtitle: fields.documentSubtitle } : {}),
    ...(typeof fields.coverDescription === 'string' ? { coverDescription: fields.coverDescription } : {}),
    ...(typeof fields.recipientGroup === 'string' ? { recipientGroup: fields.recipientGroup } : {}),
    ...(typeof fields.organizationName === 'string' ? { organizationName: fields.organizationName } : {}),
    ...(typeof fields.authorName === 'string' ? { authorName: fields.authorName } : {}),
    ...(typeof fields.meetingLocation === 'string' ? { meetingLocation: fields.meetingLocation } : {}),
    ...(typeof fields.approverLabel === 'string' ? { approverLabel: fields.approverLabel } : {}),
    participants: nextParticipants,
    summary: nextSummary,
    tasks: nextTasks,
    stats: {
      ...(docModel.stats || {}),
      wordCount,
      estimatedPages: Math.max(1, Math.ceil(wordCount / 360)) + (includeCoverPage ? 1 : 0),
    },
  };
}
