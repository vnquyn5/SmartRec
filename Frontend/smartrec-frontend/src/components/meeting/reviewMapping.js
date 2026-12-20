const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export function getAssigneeIdentityKind(item) {
  if (item?.assigneeUserId) return 'user';
  if (item?.assigneeSpeakerId) return 'speaker';
  const name = String(item?.assignee ?? item?.assigneeName ?? '').trim();
  return name ? 'manual' : 'unassigned';
}

export function buildReviewTaskChanges(actionItems, draftTasks) {
  if (!Array.isArray(actionItems)) throw new Error('Không có Action Items từ Backend để review.');
  const includedItems = actionItems.filter((item) => item.reviewDisposition !== 'EXCLUDED');
  const serverItems = new Map(includedItems.map((item) => [String(item.id), item]));
  const drafts = Array.isArray(draftTasks) ? draftTasks : [];
  const existingIds = drafts.filter((item) => item.id != null).map((item) => String(item.id));
  if (new Set(existingIds).size !== existingIds.length
    || drafts.some((item) => item.id != null && !serverItems.has(String(item.id)))) {
    throw new Error('Action Item tham chiếu không hợp lệ với kết quả Meeting/Job hiện tại.');
  }

  const updates = drafts.filter((draft) => draft.id != null).map((draft) => {
    if (!UUID_PATTERN.test(String(draft.id))) {
      throw new Error('Action Item thiếu ID Backend hợp lệ nên không thể lưu review.');
    }
    const original = serverItems.get(String(draft.id));
    const update = { id: draft.id, title: String(draft.content || '').trim() };
    if (!update.title) throw new Error('Tên Action Item không được để trống.');
    const nextAssignee = String(draft.assignee || '').trim() || null;
    if (nextAssignee !== (original.assigneeName || null)) {
      if (original.assigneeSpeakerId || original.assigneeUserId) {
        throw new Error('Người phụ trách này đang liên kết với Speaker/User và không thể đổi tên từ Action Item.');
      }
      update.assigneeName = nextAssignee;
    }

    const originalDue = original.dueDate
      ? (() => {
          const date = new Date(original.dueDate);
          if (Number.isNaN(date.getTime())) return '';
          const local = new Date(date.getTime() - date.getTimezoneOffset() * 60_000);
          return local.toISOString().slice(0, 10);
        })()
      : (original.deadlineRaw || '');
    const nextDue = String(draft.deadline || '').trim();
    if (nextDue !== originalDue) {
      if (/^\d{4}-\d{2}-\d{2}$/.test(nextDue)) {
        const parsed = new Date(`${nextDue}T00:00:00`);
        if (Number.isNaN(parsed.getTime())) throw new Error('Ngày hạn chót không hợp lệ.');
        update.dueDate = parsed.toISOString();
        update.deadlineRaw = null;
      } else {
        update.dueDate = null;
        update.deadlineRaw = nextDue || null;
      }
    }
    return update;
  });

  const newActionItems = drafts.filter((draft) => draft.id == null).map((draft) => {
    const title = String(draft.content || '').trim();
    if (!title) throw new Error('Tên Action Item mới không được để trống.');
    const item = { title, assigneeName: String(draft.assignee || '').trim() || null };
    const deadline = String(draft.deadline || '').trim();
    if (/^\d{4}-\d{2}-\d{2}$/.test(deadline)) {
      const parsed = new Date(`${deadline}T00:00:00`);
      if (Number.isNaN(parsed.getTime())) throw new Error('Ngày hạn chót không hợp lệ.');
      item.dueDate = parsed.toISOString();
    } else if (deadline) {
      item.deadlineRaw = deadline;
    }
    return item;
  });
  const retainedIds = new Set(existingIds);
  const removedActionItemIds = includedItems
    .filter((item) => !retainedIds.has(String(item.id)))
    .map((item) => item.id);
  return { actionItems: updates, newActionItems, removedActionItemIds };
}
