import assert from 'node:assert/strict';
import test from 'node:test';
import { buildReviewTaskChanges } from './reviewMapping.js';

const AI_ID = '11111111-1111-4111-8111-111111111111';
const REMOVED_ID = '22222222-2222-4222-8222-222222222222';
const EXCLUDED_ID = '33333333-3333-4333-8333-333333333333';

test('maps existing updates, human additions and soft removals without evidence fields', () => {
  const changes = buildReviewTaskChanges([
    { id: AI_ID, title: 'AI task', assigneeName: null, dueDate: null, deadlineRaw: null },
    { id: REMOVED_ID, title: 'Remove me', reviewDisposition: 'INCLUDED' },
    { id: EXCLUDED_ID, title: 'Already excluded', reviewDisposition: 'EXCLUDED' },
  ], [
    { id: AI_ID, content: 'Reviewed title', assignee: 'Minh', deadline: 'next week' },
    { id: null, content: 'Human task', assignee: '', deadline: '2026-12-15' },
  ]);

  assert.deepEqual(changes.actionItems, [{
    id: AI_ID,
    title: 'Reviewed title',
    assigneeName: 'Minh',
    dueDate: null,
    deadlineRaw: 'next week',
  }]);
  assert.deepEqual(changes.removedActionItemIds, [REMOVED_ID]);
  assert.equal(changes.newActionItems.length, 1);
  assert.equal(changes.newActionItems[0].title, 'Human task');
  assert.equal(changes.newActionItems[0].assigneeName, null);
  assert.ok(Number.isFinite(Date.parse(changes.newActionItems[0].dueDate)));
  assert.equal(Object.hasOwn(changes.newActionItems[0], 'sourceRefs'), false);
  assert.equal(Object.hasOwn(changes.newActionItems[0], 'sourceTranscriptId'), false);
});

test('rejects changed assignee text when the existing row is linked to a speaker', () => {
  assert.throws(() => buildReviewTaskChanges([
    { id: AI_ID, title: 'AI task', assigneeName: 'Speaker', assigneeSpeakerId: 'speaker-1' },
  ], [{ id: AI_ID, content: 'AI task', assignee: 'Reviewer', deadline: '' }]), /linked|liên kết/i);
});
