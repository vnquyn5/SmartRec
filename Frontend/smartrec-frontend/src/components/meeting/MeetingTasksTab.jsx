import React, { useMemo } from 'react';
import { getTasksViewState } from './meetingResults';
import TaskTableEditor from './TaskTableEditor';
import { formatTranscriptTime, mapTranscriptResults } from './transcriptData';

function toEditorTasks(tasks, transcripts) {
  const segments = mapTranscriptResults({ transcripts });
  const segmentById = new Map(segments.map((segment) => [String(segment.id), segment]));
  return tasks.map((task) => {
    const source = task.sourceTranscriptId == null
      ? null
      : segmentById.get(String(task.sourceTranscriptId));
    return {
      ...task,
      content: task.title || '',
      assignee: task.assigneeName || '',
      responsible: '',
      // Only show a timestamp when an Action Item links to a real transcript segment.
      timestamp: source ? formatTranscriptTime(source.startTimeMs) : '',
      deadline: task.dueDate
        ? (() => {
            const date = new Date(task.dueDate);
            if (Number.isNaN(date.getTime())) return task.deadlineRaw || '';
            const local = new Date(date.getTime() - date.getTimezoneOffset() * 60_000);
            return local.toISOString().slice(0, 10);
          })()
        : (task.deadlineRaw || ''),
    };
  });
}

export default function MeetingTasksTab({
  meetingId,
  tasks = [],
  transcripts = [],
  speakers = [],
  onEvidenceClick,
  onSeekSegment,
  onSaveTasks,
  onDraftChange,
  hasSummary = false,
  aiStatus = 'processing',
  loading = false,
  error = '',
}) {
  const includedTasks = useMemo(
    () => tasks.filter((task) => task.reviewDisposition !== 'EXCLUDED'), [tasks],
  );
  const viewState = getTasksViewState({ tasks: includedTasks, hasSummary, aiStatus, loading, error });
  const editorTasks = useMemo(() => toEditorTasks(includedTasks, transcripts), [includedTasks, transcripts]);

  return (
    <div className="w-full min-w-0 flex flex-col gap-4">
      <header className="flex items-center justify-between gap-3 border-b border-[#1b2640] pb-3">
        <div>
          <h3 className="text-sm font-bold text-white">Action Items</h3>
          <p className="mt-1 text-xs text-slate-400">Nhiệm vụ được trích xuất từ kết quả AI của cuộc họp.</p>
        </div>
        <span className="shrink-0 rounded-full border border-[#233863] bg-[#182642] px-2.5 py-1 text-xs font-semibold text-[#38bdf8]">
          {includedTasks.length}
        </span>
      </header>

      {viewState === 'error' ? (
        <p role="alert" className="rounded-xl border border-amber-500/30 bg-amber-950/20 px-4 py-5 text-sm text-amber-200">{error}</p>
      ) : viewState === 'loading' ? (
        <p role="status" className="rounded-xl border border-[#1e2742] bg-[#0c101d] px-4 py-5 text-sm text-slate-400">Đang tải nhiệm vụ…</p>
      ) : viewState === 'success' || (viewState === 'empty' && onSaveTasks) ? (
        <TaskTableEditor
          meetingId={meetingId}
          initialTasks={editorTasks}
          speakers={speakers}
          onSeekSegment={onSeekSegment}
          onSaveTasks={onSaveTasks}
          onDraftChange={onDraftChange}
          transcripts={transcripts}
          onEvidenceClick={onEvidenceClick}
        />
      ) : viewState === 'processing' ? (
        <p role="status" className="rounded-xl border border-[#1e2742] bg-[#0c101d] px-4 py-5 text-sm text-slate-400">Đang xử lý. Nhiệm vụ sẽ xuất hiện khi có kết quả AI.</p>
      ) : viewState === 'failed' ? (
        <p className="rounded-xl border border-rose-500/30 bg-rose-950/20 px-4 py-5 text-sm text-rose-200">Xử lý cuộc họp thất bại; không có nhiệm vụ AI khả dụng.</p>
      ) : viewState === 'enrichment_failed' ? (
        <p role="status" className="rounded-xl border border-amber-500/30 bg-amber-950/20 px-4 py-5 text-sm text-amber-200">Xử lý transcript đã hoàn tất nhưng AI Action Items không tạo được. Transcript vẫn khả dụng.</p>
      ) : viewState === 'enrichment_disabled' ? (
        <p role="status" className="rounded-xl border border-amber-500/30 bg-amber-950/20 px-4 py-5 text-sm text-amber-200">Xử lý transcript đã hoàn tất nhưng AI Action Items đang bị tắt. Transcript vẫn khả dụng.</p>
      ) : viewState === 'unprocessed' ? (
        <p className="rounded-xl border border-[#1e2742] bg-[#0c101d] px-4 py-5 text-sm text-slate-400">Cuộc họp chưa được xử lý.</p>
      ) : viewState === 'empty' ? (
        <p className="rounded-xl border border-[#1e2742] bg-[#0c101d] px-4 py-5 text-sm text-slate-400">Không có action items được lưu cho cuộc họp.</p>
      ) : viewState === 'unavailable' ? (
        <p className="rounded-xl border border-[#1e2742] bg-[#0c101d] px-4 py-5 text-sm text-slate-400">Xử lý âm thanh đã kết thúc nhưng AI action items chưa khả dụng.</p>
      ) : (
        <p className="rounded-xl border border-[#1e2742] bg-[#0c101d] px-4 py-5 text-sm text-slate-400">Chưa có action items.</p>
      )}
    </div>
  );
}
