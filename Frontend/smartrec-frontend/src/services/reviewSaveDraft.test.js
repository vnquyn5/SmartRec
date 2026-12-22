import test from 'node:test';
import assert from 'node:assert/strict';
import { buildReviewSaveActionItems, reviewSnapshotDraftIsDirty } from './reviewSaveDraft.js';

test('creates an empty action item diff for a no-op snapshot', () => {
  const item = { id: 'task-1', title: 'Prepare notes', assigneeName: 'An', dueDate: null, deadlineRaw: 'Friday' };
  assert.deepEqual(buildReviewSaveActionItems([item], [{
    id: 'task-1', content: 'Prepare notes', assignee: 'An', dueDate: '', deadlineRaw: 'Friday',
  }]), []);
  assert.equal(reviewSnapshotDraftIsDirty('Summary', 'Summary', [item], [{
    id: 'task-1', content: 'Prepare notes', assignee: 'An', dueDate: '', deadlineRaw: 'Friday',
  }]), false);
});

test('sends only changed API-supported action item fields', () => {
  const original = [{ id: 'task-1', title: 'Prepare notes', assigneeName: 'An', dueDate: null, deadlineRaw: 'Friday' }];
  const draft = [{ id: 'task-1', content: 'Send minutes', assignee: 'Binh', dueDate: '2026-12-30T10:00:00Z', deadlineRaw: '' }];
  assert.deepEqual(buildReviewSaveActionItems(original, draft), [{
    id: 'task-1', title: 'Send minutes', assigneeName: 'Binh',
    dueDate: '2026-12-30T10:00:00Z', deadlineRaw: null,
  }]);
  assert.equal(reviewSnapshotDraftIsDirty('Summary', 'Edited summary', original, draft), true);
});
