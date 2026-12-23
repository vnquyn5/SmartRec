const text = (value) => value == null ? '' : String(value);

function fieldValue(item, apiField, viewField) {
  return item?.[apiField] ?? item?.[viewField] ?? '';
}

export function buildReviewSaveActionItems(originalItems = [], draftItems = []) {
  const originalById = new Map(originalItems.map((item) => [String(item.id), item]));
  return draftItems.flatMap((draft) => {
    if (draft.id == null) return [];
    const original = originalById.get(String(draft.id));
    if (!original) return [];

    const title = text(fieldValue(draft, 'title', 'content'));
    const assigneeName = fieldValue(draft, 'assigneeName', 'assignee');
    const dueDate = fieldValue(draft, 'dueDate', 'dueDate');
    const deadlineRaw = fieldValue(draft, 'deadlineRaw', 'deadlineRaw');
    const changes = { id: draft.id, title };

    if (title !== text(fieldValue(original, 'title', 'content'))) changes.title = title;
    if (text(assigneeName) !== text(fieldValue(original, 'assigneeName', 'assignee'))) {
      changes.assigneeName = text(assigneeName) || null;
    }
    if (text(dueDate) !== text(fieldValue(original, 'dueDate', 'dueDate'))) {
      changes.dueDate = text(dueDate) || null;
    }
    if (text(deadlineRaw) !== text(fieldValue(original, 'deadlineRaw', 'deadlineRaw'))) {
      changes.deadlineRaw = text(deadlineRaw) || null;
    }

    const changed = title !== text(fieldValue(original, 'title', 'content'))
      || text(assigneeName) !== text(fieldValue(original, 'assigneeName', 'assignee'))
      || text(dueDate) !== text(fieldValue(original, 'dueDate', 'dueDate'))
      || text(deadlineRaw) !== text(fieldValue(original, 'deadlineRaw', 'deadlineRaw'));
    return changed ? [changes] : [];
  });
}

export function reviewSnapshotDraftIsDirty(originalSummary, draftSummary, originalItems = [], draftItems = []) {
  return text(originalSummary) !== text(draftSummary)
    || buildReviewSaveActionItems(originalItems, draftItems).length > 0;
}
