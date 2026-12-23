import test from 'node:test';
import assert from 'node:assert/strict';
import { api } from '../lib/http/client.js';
import { downloadMeetingExport, getMeetingExportPreview, mapMeetingTemplate, requestCustomMeetingReport, uploadMeetingTemplate } from './meetingExportService.js';
import { applyExportReportDraft } from './meetingReviewService.js';

test('preserves a review-not-confirmed error code for the export confirmation CTA', async () => {
  const originalGet = api.get;
  api.get = async () => {
    throw {
      response: {
        status: 409,
        data: new Blob([JSON.stringify({
          code: 'MEETING_WORD_EXPORT_REVIEW_NOT_CONFIRMED',
          message: 'Review-Save marker is missing',
        })], { type: 'application/json' }),
      },
    };
  };
  try {
    await assert.rejects(() => downloadMeetingExport('meeting-1', 'docx'), (error) => {
      assert.equal(error.status, 409);
      assert.equal(error.code, 'MEETING_WORD_EXPORT_REVIEW_NOT_CONFIRMED');
      assert.equal(error.message, 'Review-Save marker is missing');
      return true;
    });
  } finally {
    api.get = originalGet;
  }
});

test('export preview reads the owner-scoped persisted review endpoint without requesting speaker data', async () => {
  const originalGet = api.get;
  const calls = [];
  const controller = new AbortController();
  api.get = async (...args) => {
    calls.push(args);
    return { meetingId: 'meeting-1', executiveSummary: 'Reviewed summary', actionItems: [] };
  };
  try {
    const preview = await getMeetingExportPreview('meeting-1', { signal: controller.signal });
    assert.equal(preview.executiveSummary, 'Reviewed summary');
    assert.deepEqual(calls, [['/meetings/meeting-1/export/preview', { signal: controller.signal }]]);
  } finally {
    api.get = originalGet;
  }
});

test('export preview requires a meeting identifier', async () => {
  await assert.rejects(() => getMeetingExportPreview(''), /Thiếu Meeting ID/);
});

test('custom report submits only the bounded user request through the existing API client', async () => {
  const originalPost = api.post;
  const calls = [];
  const controller = new AbortController();
  api.post = async (...args) => { calls.push(args); return { status: 'DRAFT_REQUIRES_USER_CONFIRMATION' }; };
  try {
    const result = await requestCustomMeetingReport('meeting/1', 'Summarize decisions', { signal: controller.signal });
    assert.equal(result.status, 'DRAFT_REQUIRES_USER_CONFIRMATION');
    assert.deepEqual(calls, [[
      '/meetings/meeting%2F1/export/custom-report',
      { prompt: 'Summarize decisions' },
      { signal: controller.signal },
    ]]);
  } finally {
    api.post = originalPost;
  }
});

test('template mapping is meeting-scoped and uses the existing API client', async () => {
  const originalPost = api.post;
  const calls = [];
  api.post = async (...args) => { calls.push(args); return { mappings: [] }; };
  try {
    await mapMeetingTemplate('meeting-1', 'template-2');
    assert.deepEqual(calls, [[
      '/meetings/meeting-1/export/templates/template-2/mapping', {}, { silentErrorToast: true },
    ]]);
  } finally {
    api.post = originalPost;
  }
});

test('applyExportReportDraft applies inline report edits without mutating Review-Save source', () => {
  const baseDocModel = {
    title: 'Original Meeting',
    summary: [{ heading: 'Tóm tắt điều hành', content: 'Original summary' }],
    tasks: [{ task_index: 1, content: 'Original task', description: '' }],
    transcript: [],
    stats: { wordCount: 4, estimatedPages: 2 },
  };
  const edited = applyExportReportDraft(baseDocModel, {
    title: 'Edited Report Title',
    summaryOverrides: { 0: 'Edited summary for export' },
    taskOverrides: { 0: { content: 'Edited task', description: 'Line 1\nLine 2' } },
  });
  assert.equal(edited.title, 'Edited Report Title');
  assert.equal(edited.summary[0].content, 'Edited summary for export');
  assert.equal(edited.tasks[0].content, 'Edited task');
  assert.equal(edited.tasks[0].description, 'Line 1\nLine 2');
  assert.equal(baseDocModel.title, 'Original Meeting');
  assert.equal(baseDocModel.summary[0].content, 'Original summary');
});

test('template upload sends the DOCX and display name to the meeting template endpoint', async () => {
  const originalPost = api.post;
  const calls = [];
  const file = new Blob(['docx bytes'], { type: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document' });
  api.post = async (...args) => { calls.push(args); return { id: 'template-2', name: 'Team template' }; };
  try {
    const result = await uploadMeetingTemplate('meeting-1', file, ' Team template ');
    assert.equal(result.id, 'template-2');
    assert.equal(calls.length, 1);
    assert.equal(calls[0][0], '/meetings/meeting-1/export/templates');
    assert.ok(calls[0][1] instanceof FormData);
    const uploadedFile = calls[0][1].get('file');
    assert.ok(uploadedFile instanceof Blob);
    assert.equal(await uploadedFile.text(), 'docx bytes');
    assert.equal(uploadedFile.type, file.type);
    assert.equal(calls[0][1].get('name'), 'Team template');
    assert.deepEqual(calls[0][2], { silentErrorToast: true });
  } finally {
    api.post = originalPost;
  }
});
