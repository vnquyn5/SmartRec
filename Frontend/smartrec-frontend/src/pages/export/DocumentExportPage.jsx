import React, { useEffect, useMemo, useRef, useState } from 'react';
import { useSearchParams } from 'react-router-dom';
import LivePreviewExporter from '../../components/exporter/LivePreviewExporter';
import { getMeetings } from '../../services/meetingService';
import { downloadMeetingExport, getMeetingExportPreview } from '../../services/meetingExportService.js';
import { loadTaskDescriptions } from '../../services/meetingReviewService.js';
import { saveMeetingReview } from '../../services/meetingReviewService.js';
import { buildReviewSaveActionItems } from '../../services/reviewSaveDraft.js';
import SmartExporterTools from './SmartExporterTools.jsx';

export default function DocumentExportPage() {
  const [searchParams, setSearchParams] = useSearchParams();
  const queryMeetingId = searchParams.get('meetingId') || '';
  const initialMeetingId = useRef(queryMeetingId).current;
  const [meetings, setMeetings] = useState([]);
  const [selectedMeetingId, setSelectedMeetingId] = useState(queryMeetingId);
  const [loadingMeetings, setLoadingMeetings] = useState(true);
  const [meetingsError, setMeetingsError] = useState(null);
  const [meetingsLoaded, setMeetingsLoaded] = useState(false);
  const [preview, setPreview] = useState(null);
  const [previewError, setPreviewError] = useState(null);
  const [loadingPreview, setLoadingPreview] = useState(false);
  const [summaryDraft, setSummaryDraft] = useState('');
  const [taskDrafts, setTaskDrafts] = useState([]);

  useEffect(() => {
    let cancelled = false;
    getMeetings({ page: 0, size: 100 })
      .then((response) => {
        if (cancelled) return;
        const list = Array.isArray(response?.content) ? response.content : [];
        setMeetings(list);
        setMeetingsError(null);
        setSelectedMeetingId((current) => {
          if (current && list.some((meeting) => meeting.id === current)) return current;
          if (initialMeetingId && list.some((meeting) => meeting.id === initialMeetingId)) return initialMeetingId;
          const completed = list.find((meeting) => String(meeting.status || '').toUpperCase() === 'COMPLETED');
          return (completed || list[0])?.id || '';
        });
      })
      .catch((error) => {
        if (!cancelled) {
          setMeetings([]);
          setMeetingsError(error);
        }
      })
      .finally(() => {
        if (!cancelled) {
          setLoadingMeetings(false);
          setMeetingsLoaded(true);
        }
      });
    return () => { cancelled = true; };
  }, [initialMeetingId]);

  useEffect(() => {
    if (!meetingsLoaded || !selectedMeetingId) {
      setPreview(null);
      setPreviewError(null);
      setLoadingPreview(false);
      return undefined;
    }
    const controller = new AbortController();
    setPreview(null);
    setPreviewError(null);
    setLoadingPreview(true);
    getMeetingExportPreview(selectedMeetingId, { signal: controller.signal })
      .then((result) => {
        if (!controller.signal.aborted) {
          setPreview(result);
          setSummaryDraft(result?.executiveSummary || '');
          setTaskDrafts((result?.actionItems || []).map((item, index) => ({
            id: item.id,
            task_index: index + 1,
            content: item.title,
            assignee: item.assigneeName || '',
            dueDate: item.dueDate || '',
            deadlineRaw: item.deadlineRaw || '',
            deadline: item.deadline || '',
            responsible: '',
            status: item.status || '',
          })));
        }
      })
      .catch((error) => {
        if (!controller.signal.aborted) {
          setPreview(null);
          setPreviewError(error);
        }
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoadingPreview(false);
      });
    return () => controller.abort();
  }, [meetingsLoaded, selectedMeetingId]);

  const activeMeeting = useMemo(
    () => meetings.find((meeting) => meeting.id === selectedMeetingId) || null,
    [meetings, selectedMeetingId],
  );

  const handleMeetingSelect = (nextId) => {
    setSelectedMeetingId(nextId);
    setSearchParams(nextId ? { meetingId: nextId } : {}, { replace: true });
  };

  const handleServerExport = (format) => downloadMeetingExport(selectedMeetingId, format);
  const handleSaveReview = async ({ summary, actionItems }) => {
    if (!preview?.reviewedJobId || !selectedMeetingId) {
      throw new Error('Không có Job đã Review để lưu nội dung preview.');
    }
    await saveMeetingReview(selectedMeetingId, preview.reviewedJobId, {
      summary,
      actionItems: buildReviewSaveActionItems(preview.actionItems || [], actionItems || []),
    });
    const refreshed = await getMeetingExportPreview(selectedMeetingId);
    setPreview(refreshed);
    setSummaryDraft(refreshed.executiveSummary || '');
    setTaskDrafts((refreshed.actionItems || []).map((item, index) => ({
      id: item.id,
      task_index: index + 1,
      content: item.title,
      assignee: item.assigneeName || '',
      dueDate: item.dueDate || '',
      deadlineRaw: item.deadlineRaw || '',
      deadline: item.deadline || '',
      responsible: '',
      status: item.status || '',
    })));
  };
  const reportMeeting = preview && activeMeeting ? {
    ...activeMeeting,
    id: preview.meetingId,
    title: preview.title,
    fileName: preview.title || activeMeeting.fileName,
    createdAt: preview.createdAt,
  } : null;
  const summaryList = summaryDraft
    ? [{ heading: 'Tóm tắt điều hành', content: summaryDraft }]
    : [];
  const savedDescriptions = useMemo(
    () => (selectedMeetingId ? loadTaskDescriptions(selectedMeetingId) : {}),
    [selectedMeetingId],
  );
  const tasks = taskDrafts.map((item) => {
    const key = item.id ? String(item.id) : item.content;
    return { ...item, description: key ? (savedDescriptions[key] || '') : '' };
  });

  return (
    <div className="min-h-full bg-[#070b19] text-slate-100 p-4 sm:p-6 flex flex-col gap-5">
      <header className="flex flex-col lg:flex-row lg:items-center justify-between gap-4 border-b border-[#162038] pb-4">
        <div>
          <div className="flex flex-wrap items-center gap-2.5">
            <h1 className="text-xl sm:text-2xl font-bold tracking-tight text-white">Xuất báo cáo cuộc họp</h1>
            <span className="px-2.5 py-0.5 rounded-full text-[11px] font-semibold bg-[#13203d] text-[#38bdf8] border border-[#243b6b">
              Dữ liệu Review từ Backend
            </span>
          </div>
          <p className="text-xs text-slate-400 mt-1.5">
            Chọn cuộc họp đã lưu Review để xem nội dung và tải báo cáo Word, PDF hoặc CSV.
          </p>
        </div>

        <label className="flex items-center gap-2 text-xs text-slate-300 self-start lg:self-auto">
          <span className="text-slate-400 whitespace-nowrap">Cuộc họp:</span>
          <select
            value={selectedMeetingId}
            disabled={loadingMeetings || meetings.length === 0}
            onChange={(event) => handleMeetingSelect(event.target.value)}
            aria-label="Chọn cuộc họp để xuất tài liệu"
            className="min-w-[230px] max-w-xs px-3 py-2 rounded-xl bg-[#0c1324] border border-[#1b2742] text-xs text-slate-100 focus:outline-none focus:border-[#38bdf8]"
          >
            {meetings.map((meeting) => (
              <option key={meeting.id} value={meeting.id}>{meeting.fileName || meeting.title || meeting.id}</option>
            ))}
          </select>
        </label>
      </header>

      {loadingMeetings && <p role="status" className="text-sm text-slate-400">Đang tải danh sách cuộc họp…</p>}
      {meetingsError && (
        <p role="alert" className="rounded-xl border border-rose-500/40 bg-rose-950/25 px-4 py-3 text-sm text-rose-200">
          Không thể tải danh sách cuộc họp từ Backend: {meetingsError.message || 'lỗi kết nối'}
        </p>
      )}
      {!loadingMeetings && !meetingsError && meetings.length === 0 && (
        <p role="status" className="rounded-xl border border-[#1e2742] bg-[#0c101d] px-4 py-3 text-sm text-slate-300">
          Chưa có cuộc họp để xuất.
        </p>
      )}
      {loadingPreview && <p role="status" className="text-sm text-slate-400">Đang tải Review đã lưu…</p>}
      {previewError && (
        <p role="alert" className="rounded-xl border border-amber-500/40 bg-amber-950/20 px-4 py-3 text-sm text-amber-200">
          {previewError.status === 403
            ? 'Bạn không có quyền truy cập cuộc họp này.'
            : previewError.status === 409
              ? 'Báo cáo chưa có Review-Save hợp lệ. Hãy lưu Review của cuộc họp trước khi xuất.'
              : 'Không thể đọc báo cáo đã lưu từ Backend.'}
          {previewError.message ? ` ${previewError.message}` : ''}
        </p>
      )}
      {preview && reportMeeting && (
        <LivePreviewExporter
          meeting={reportMeeting}
          speakers={[]}
          summaryList={summaryList}
          tasks={tasks}
          ocrSlides={[]}
          serverBacked
          editableReview
          onSaveReview={handleSaveReview}
          onServerExport={handleServerExport}
        />
      )}
      {selectedMeetingId && <SmartExporterTools meetingId={selectedMeetingId} reviewReady={Boolean(preview)} />}
    </div>
  );
}
