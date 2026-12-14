import React, { Suspense, lazy, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useNavigate } from "react-router-dom";
import { cancelJob, deleteMeeting, getAllMeetings, getJobSnapshot, pauseJob, resumeJob, retryJob } from "../../services/meetingService";
import { PauseIcon, PlayIcon, RefreshIcon } from "../../components/common/icons.jsx";
import { subscribeToJobProgress } from "../../services/jobProgressSocket.js";
import { acceptJobProgressMessage, mergeWorkspaceJobProgress } from "../../services/jobProgressState.js";
import WorkspaceSearchBar from "../../components/workspace/WorkspaceSearchBar";
import { toast } from "../../store/toastStore.js";
import "./WorkspacePage.css";

const ExportModal = lazy(() => import("../../components/exporter/ExportModal"));
const ACTIVE_STATUSES = new Set(["PENDING", "QUEUED", "PROCESSING", "RUNNING", "RETRYING", "PAUSE_REQUESTED", "CANCEL_REQUESTED"]);
const TERMINAL_JOB_STATUSES = new Set(["COMPLETED", "SUCCESS", "SUCCEEDED", "FAILED", "DLQ", "CANCELLED"]);
const WORKSPACE_STATUSES = new Set([
  ...ACTIVE_STATUSES,
  "COMPLETED",
  "FAILED",
  "DLQ",
  "CANCELLED",
  "PAUSE_REQUESTED",
  "PAUSED",
  "CANCEL_REQUESTED",
]);

const STATUS_PRESENTATION = {
  PENDING: { label: "Chờ xử lý", className: "status-pending" },
  QUEUED: { label: "Chờ xử lý", className: "status-pending" },
  RUNNING: { label: "Đang xử lý", className: "status-processing" },
  PROCESSING: { label: "Đang xử lý", className: "status-processing" },
  RETRYING: { label: "Đang thử lại", className: "status-processing" },
  COMPLETED: { label: "Hoàn tất", className: "status-completed" },
  SUCCESS: { label: "Hoàn tất", className: "status-completed" },
  SUCCEEDED: { label: "Hoàn tất", className: "status-completed" },
  FAILED: { label: "Thất bại", className: "status-failed" },
  CANCELLED: { label: "Đã hủy", className: "status-terminal" },
  PAUSE_REQUESTED: { label: "Đang tạm dừng…", className: "status-processing" },
  PAUSED: { label: "Đã tạm dừng", className: "status-terminal" },
  CANCEL_REQUESTED: { label: "Đang hủy…", className: "status-processing" },
  DLQ: { label: "Xử lý lỗi", className: "status-failed" },
};

function formatDuration(seconds) {
  if (seconds == null || !Number.isFinite(Number(seconds))) return null;
  const total = Math.max(0, Math.floor(Number(seconds)));
  const hours = Math.floor(total / 3600);
  const minutes = Math.floor((total % 3600) / 60);
  const remainder = total % 60;
  return hours
    ? `${String(hours).padStart(2, "0")}:${String(minutes).padStart(2, "0")}:${String(remainder).padStart(2, "0")}`
    : `${String(minutes).padStart(2, "0")}:${String(remainder).padStart(2, "0")}`;
}

function formatDate(value) {
  if (!value) return "Chưa có ngày tải lên";
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return "Chưa có ngày tải lên";
  return date.toLocaleString("vi-VN", { dateStyle: "medium", timeStyle: "short" });
}

function getMeetingTitle(meeting) {
  return meeting.fileName || meeting.title || "Cuộc họp chưa có tên";
}

function getStatus(meeting) {
  const key = String(meeting.status || "").toUpperCase();
  return STATUS_PRESENTATION[key] || { label: key || "Chưa xác định", className: "status-terminal" };
}

function showRateLimitToast(error, endpoint) {
  if (Number(error?.status) !== 429) return false;
  toast.rateLimit({
    retryAfterSeconds: error.retryAfterSeconds,
    limit: error.limit ?? null,
    remaining: error.remaining ?? null,
    endpoint: error.endpoint || endpoint,
    serverMessage: error.message || "",
  });
  return true;
}

export default function WorkspacePage() {
  const navigate = useNavigate();
  const [meetings, setMeetings] = useState([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const [busyJobId, setBusyJobId] = useState(null);
  const [searchQuery, setSearchQuery] = useState("");
  const [exportTargetMeeting, setExportTargetMeeting] = useState(null);
  const requestRef = useRef(null);
  const mountedRef = useRef(false);
  const terminalJobIdsRef = useRef(new Set());
  const jobActionInFlightRef = useRef(false);
  const progressSequenceRef = useRef(new Map());

  const fetchMeetings = useCallback(async ({ initial = false } = {}) => {
    if (requestRef.current) return requestRef.current;
    if (initial) setLoading(true);

    const request = getAllMeetings({ silentErrorToast: !initial })
      .then((response) => {
        if (!mountedRef.current) return;
        const data = Array.isArray(response?.content) ? response.content : [];
        setMeetings(data.filter((meeting) =>
          WORKSPACE_STATUSES.has(String(meeting?.status || "").trim().toUpperCase()),
        ));
        setError("");
      })
      .catch((fetchError) => {
        if (!mountedRef.current) return;
        setError(fetchError?.response?.data?.message || "Không thể tải danh sách cuộc họp.");
      })
      .finally(() => {
        requestRef.current = null;
        if (mountedRef.current) setLoading(false);
      });
    requestRef.current = request;
    return request;
  }, []);

  useEffect(() => {
    mountedRef.current = true;
    fetchMeetings({ initial: true });
    return () => {
      mountedRef.current = false;
    };
  }, [fetchMeetings]);

  const activeJobs = meetings
    .filter((meeting) => ACTIVE_STATUSES.has(String(meeting.status || "").toUpperCase())
      && meeting.activeJobId && !terminalJobIdsRef.current.has(meeting.activeJobId))
    .map((meeting) => ({ meetingId: meeting.id, jobId: meeting.activeJobId }));
  const activeJobsKey = JSON.stringify(activeJobs);

  useEffect(() => {
    const jobsToSubscribe = JSON.parse(activeJobsKey);
    if (jobsToSubscribe.length === 0) return undefined;

    let cancelled = false;
    const applyProgress = (meetingId, jobId, message) => {
      if (cancelled || !mountedRef.current) return;
      const progress = acceptJobProgressMessage(
        progressSequenceRef.current, message, meetingId, jobId,
      );
      if (!progress) return;

      const status = String(progress.status || "").trim().toUpperCase();
      if (TERMINAL_JOB_STATUSES.has(status)) {
        const alreadyTerminal = terminalJobIdsRef.current.has(jobId);
        terminalJobIdsRef.current.add(jobId);
        if (!alreadyTerminal) void fetchMeetings();
      } else if (ACTIVE_STATUSES.has(status) || status === "PAUSED") {
        terminalJobIdsRef.current.delete(jobId);
      }
      setMeetings((current) => current.map((meeting) =>
        mergeWorkspaceJobProgress(meeting, progress),
      ));
    };

    const syncSnapshot = async ({ meetingId, jobId }) => {
      try {
        const snapshot = await getJobSnapshot(jobId, { silentErrorToast: true });
        applyProgress(meetingId, jobId, snapshot);
      } catch {
        // The last meeting state remains visible; reconnect requests another snapshot.
      }
    };

    // Read the persisted state once, then subscribe. Reconnect requests a fresh snapshot.
    jobsToSubscribe.forEach((job) => void syncSnapshot(job));
    const unsubscribe = jobsToSubscribe.map(({ meetingId, jobId }) =>
      subscribeToJobProgress(
        jobId,
        (event) => applyProgress(meetingId, jobId, event),
        (connected) => {
          if (connected) void syncSnapshot({ meetingId, jobId });
        },
      ),
    );

    return () => {
      cancelled = true;
      unsubscribe.forEach((remove) => remove());
    };
  }, [activeJobsKey, fetchMeetings]);

  const visibleMeetings = useMemo(() => {
    const keyword = searchQuery.trim().toLocaleLowerCase("vi");
    if (!keyword) return meetings;
    return meetings.filter((meeting) => getMeetingTitle(meeting).toLocaleLowerCase("vi").includes(keyword));
  }, [meetings, searchQuery]);

  const handleDelete = async (id, event) => {
    event.stopPropagation();
    if (!window.confirm("Bạn có chắc muốn xóa cuộc họp này?")) return;
    try {
      await deleteMeeting(id, { silentErrorToast: true });
      setMeetings((current) => current.filter((meeting) => meeting.id !== id));
      toast.success({
        title: "Đã xóa cuộc họp",
        message: "Cuộc họp đã được gỡ khỏi không gian làm việc.",
        dedupeKey: `workspace:delete-${id}`,
      });
    } catch (deleteError) {
      if (showRateLimitToast(deleteError, `/meetings/${id}`)) return;
      toast.error({
        title: "Không thể xóa cuộc họp",
        message: deleteError?.message || "Không thể xóa cuộc họp. Vui lòng thử lại.",
        dedupeKey: `workspace:delete-error-${id}`,
      });
    }
  };

  const handleShare = async (id, event) => {
    event.stopPropagation();
    try {
      await navigator.clipboard.writeText(`${window.location.origin}/meeting/${id}`);
      toast.success({
        title: "Đã sao chép liên kết",
        message: "Liên kết cuộc họp đã được lưu vào bộ nhớ tạm.",
        dedupeKey: "workspace:share-copy",
      });
    } catch {
      toast.error({
        title: "Không thể sao chép liên kết",
        message: "Trình duyệt chưa cấp quyền truy cập bộ nhớ tạm.",
        dedupeKey: "workspace:share-copy-error",
      });
    }
  };

  const runJobAction = async (meeting, event, action, nextStatus) => {
    event.stopPropagation();
    if (!meeting.activeJobId || jobActionInFlightRef.current) return;
    jobActionInFlightRef.current = true;
    setBusyJobId(meeting.activeJobId);
    try {
      await action(meeting.activeJobId, { silentErrorToast: true });
      terminalJobIdsRef.current.delete(meeting.activeJobId);
      setMeetings((current) => current.map((item) => item.id === meeting.id ? { ...item, status: nextStatus } : item));
      toast.info({
        title: "Đã cập nhật trạng thái xử lý",
        message: `Yêu cầu ${STATUS_PRESENTATION[nextStatus]?.label?.toLowerCase() || "điều khiển tiến trình"} đã được tiếp nhận.`,
        dedupeKey: `workspace:job-${meeting.activeJobId}-${nextStatus}`,
      });
    } catch (actionError) {
      if (showRateLimitToast(actionError, `/jobs/${meeting.activeJobId}`)) return;
      toast.error({
        title: "Thao tác tiến trình thất bại",
        message: actionError?.message || "Không thể cập nhật trạng thái xử lý. Vui lòng thử lại.",
        dedupeKey: `workspace:job-error-${meeting.activeJobId}`,
      });
    } finally {
      jobActionInFlightRef.current = false;
      setBusyJobId(null);
    }
  };

  const handleResume = (meeting, event) => {
    if (String(meeting.status || "").toUpperCase() !== "PAUSED") return;
    runJobAction(meeting, event, resumeJob, "QUEUED");
  };

  return (
    <div className="workspace-container">
      <div className="workspace-header">
        <h2 className="workspace-title">Cuộc họp đã xử lý</h2>
        <p className="workspace-description">
          Theo dõi trạng thái xử lý và xem kết quả của các cuộc họp trong không gian của bạn.
        </p>
        <div className="w-full max-w-3xl mt-4">
          <WorkspaceSearchBar
            meetings={meetings}
            onSelectMeeting={(id) => navigate(`/meeting/${id}`)}
            placeholder="Tìm theo tên cuộc họp, file, trạng thái... (Ctrl + K)"
          />
        </div>
      </div>

      <div className="meetings-grid">
        {loading && meetings.length === 0 ? (
          <div className="workspace-grid-state loading-container"><div className="spinner" /></div>
        ) : error && meetings.length === 0 ? (
          <div className="workspace-grid-state empty-state" role="alert">
            <p>{error}</p>
            <button onClick={() => fetchMeetings({ initial: true })} className="btn-action btn-insights">Thử lại</button>
          </div>
        ) : (
          <>
          {visibleMeetings.map((meeting) => {
            const status = getStatus(meeting);
            const duration = formatDuration(meeting.durationSeconds);
            const title = getMeetingTitle(meeting);
            const parsedProgress = Number(meeting.progressPercent);
            const hasProgress = meeting.progressPercent != null && Number.isFinite(parsedProgress);
            const progressPercent = Math.max(0, Math.min(100, parsedProgress));
            return (
              <article key={meeting.id} className="meeting-card" onClick={() => navigate(`/meeting/${meeting.id}`)}>
                <div className="meeting-card-thumbnail">
                  <div className="thumbnail-placeholder" aria-label="Không có ảnh xem trước">
                    <svg width="48" height="48" viewBox="0 0 24 24" fill="none" stroke="rgba(255,255,255,.3)" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                      <rect x="2" y="2" width="20" height="20" rx="3" /><path d="M7 2v20M17 2v20M2 12h20" />
                    </svg>
                  </div>
                  {duration && <span className="duration-badge">{duration}</span>}
                </div>
                <div className="meeting-card-content">
                  <div className="meeting-title-row">
                    <h3 className="meeting-card-title" title={title}>{title}</h3>
                    <span className={`status-badge ${status.className}`}>
                      {ACTIVE_STATUSES.has(String(meeting.status || "").toUpperCase()) && <span className="status-spinner" aria-hidden="true" />}
                      {!ACTIVE_STATUSES.has(String(meeting.status || "").toUpperCase()) && <span className="status-dot" />}
                      {status.label}
                    </span>
                  </div>
                  <div className="meeting-card-meta">
                    <div className="meta-item">
                      <svg className="meta-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round"><rect x="3" y="4" width="18" height="18" rx="2" /><path d="M16 2v4M8 2v4M3 10h18" /></svg>
                      <span>{formatDate(meeting.createdAt)}</span>
                    </div>
                    {hasProgress && <div className="job-progress-meta">
                      <div className="job-progress-label">
                        <span>{meeting.currentStage ? `Giai đoạn ${meeting.currentStage}` : "Tiến độ xử lý"}</span>
                        <span>{Math.round(progressPercent)}%</span>
                      </div>
                      <div
                        className="job-progress-track"
                        role="progressbar"
                        aria-label={`Tiến độ xử lý ${title}`}
                        aria-valuemin={0}
                        aria-valuemax={100}
                        aria-valuenow={Math.round(progressPercent)}
                      >
                        <div className="job-progress-value" style={{ width: `${progressPercent}%` }} />
                      </div>
                    </div>}
                  </div>
                  <div className="meeting-card-actions">
                    <button className="btn-action btn-insights" onClick={(event) => { event.stopPropagation(); navigate(`/meeting/${meeting.id}`); }}>Xem chi tiết</button>
                    {String(meeting.status).toUpperCase() === "COMPLETED" && (
                      <>
                        <button
                          type="button"
                          className="btn-action btn-icon-only"
                          title="Xuất biên bản & tài liệu"
                          aria-label="Xuất tài liệu"
                          onClick={(event) => {
                            event.stopPropagation();
                            setExportTargetMeeting(meeting);
                          }}
                        >
                          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                            <path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z" />
                            <polyline points="14 2 14 8 20 8" />
                            <line x1="12" y1="18" x2="12" y2="12" />
                            <polyline points="9 15 12 18 15 15" />
                          </svg>
                        </button>
                        <button className="btn-action btn-icon-only" title="Chia sẻ" aria-label="Chia sẻ" onClick={(event) => handleShare(meeting.id, event)}>
                          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round"><circle cx="18" cy="5" r="3" /><circle cx="6" cy="12" r="3" /><circle cx="18" cy="19" r="3" /><path d="m8.6 13.5 6.8 4m0-11-6.8 4" /></svg>
                        </button>
                      </>
                    )}
                    {ACTIVE_STATUSES.has(String(meeting.status).toUpperCase()) && meeting.status !== "PAUSE_REQUESTED" && meeting.status !== "CANCEL_REQUESTED" && <>
                      <button type="button" className="btn-action btn-icon-only" title="Tạm dừng xử lý" aria-label="Tạm dừng xử lý" disabled={busyJobId === meeting.activeJobId} onClick={(event) => runJobAction(meeting, event, pauseJob, "PAUSE_REQUESTED")}><PauseIcon className="h-4 w-4" /></button>
                      <button type="button" className="btn-action btn-icon-only" title="Hủy xử lý" aria-label="Hủy xử lý" disabled={busyJobId === meeting.activeJobId} onClick={(event) => runJobAction(meeting, event, cancelJob, "CANCEL_REQUESTED")}><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" aria-hidden="true"><path d="M6 6l12 12M18 6 6 18" /></svg></button>
                    </>}
                    {meeting.status === "PAUSE_REQUESTED" && <>
                      <button type="button" className="btn-action btn-icon-only" title="Đang tạm dừng" aria-label="Tiếp tục xử lý (đang tạm dừng)" disabled><PlayIcon className="h-4 w-4" /></button>
                      <button type="button" className="btn-action btn-icon-only" title="Hủy xử lý" aria-label="Hủy xử lý" disabled={busyJobId === meeting.activeJobId} onClick={(event) => runJobAction(meeting, event, cancelJob, "CANCEL_REQUESTED")}><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" aria-hidden="true"><path d="M6 6l12 12M18 6 6 18" /></svg></button>
                    </>}
                    {meeting.status === "CANCEL_REQUESTED" && <button type="button" className="btn-action btn-icon-only" title="Đang hủy" aria-label="Đang hủy xử lý" disabled><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" aria-hidden="true"><path d="M6 6l12 12M18 6 6 18" /></svg></button>}
                    {meeting.status === "PAUSED" && <>
                      <button type="button" className="btn-action btn-icon-only" title="Tiếp tục xử lý" aria-label="Tiếp tục xử lý" disabled={!meeting.activeJobId || busyJobId === meeting.activeJobId} onClick={(event) => handleResume(meeting, event)}><PlayIcon className="h-4 w-4" /></button>
                      <button type="button" className="btn-action btn-icon-only" title="Hủy xử lý" aria-label="Hủy xử lý" disabled={busyJobId === meeting.activeJobId} onClick={(event) => runJobAction(meeting, event, cancelJob, "CANCEL_REQUESTED")}><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" aria-hidden="true"><path d="M6 6l12 12M18 6 6 18" /></svg></button>
                    </>}
                    {["FAILED", "DLQ", "CANCELLED"].includes(String(meeting.status).toUpperCase()) && <button type="button" className="btn-action btn-icon-only" title="Thử xử lý lại" aria-label="Thử xử lý lại" disabled={busyJobId === meeting.activeJobId} onClick={(event) => runJobAction(meeting, event, retryJob, "RETRYING")}><RefreshIcon className="h-4 w-4" /></button>}
                    {["COMPLETED", "FAILED", "DLQ", "CANCELLED"].includes(String(meeting.status).toUpperCase()) && <button className="btn-action btn-icon-only btn-delete" title="Xóa" aria-label="Xóa" onClick={(event) => handleDelete(meeting.id, event)}>
                      <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round"><path d="M3 6h18M8 6V4h8v2m3 0-1 14H6L5 6m4 4v6m6-6v6" /></svg>
                    </button>}
                  </div>
                </div>
              </article>
            );
          })}
          <button type="button" className="meeting-card add-another-card" onClick={() => navigate("/upload")}>
            <span className="add-another-icon"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.5" strokeLinecap="round"><path d="M12 5v14M5 12h14" /></svg></span>
            <span className="add-another-text">Tải lên cuộc họp khác</span>
            <span className="add-another-subtext">Nhấn để chọn tệp và bắt đầu xử lý.</span>
          </button>
          {visibleMeetings.length === 0 && <p className="workspace-no-results">{meetings.length ? "Không tìm thấy cuộc họp phù hợp." : "Chưa có cuộc họp nào."}</p>}
          </>
        )}
      </div>

      {exportTargetMeeting && (
        <Suspense fallback={null}>
          <ExportModal
            isOpen={Boolean(exportTargetMeeting)}
            onClose={() => setExportTargetMeeting(null)}
            meeting={exportTargetMeeting}
          />
        </Suspense>
      )}
    </div>
  );
}
