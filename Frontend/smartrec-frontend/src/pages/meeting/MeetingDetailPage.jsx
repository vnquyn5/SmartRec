import React, { Suspense, lazy, useCallback, useEffect, useRef, useState } from "react";
import { useNavigate, useParams } from "react-router-dom";
import MeetingDetail from "../../components/meeting/MeetingDetail";
import MeetingVideoPlayer from "../../components/meeting/MeetingVideoPlayer";
import { useAuth } from "../../features/auth/AuthProvider";
import { usePageHeader } from "../../components/layout/PageHeaderContext.jsx";
import { api } from "../../lib/http/client";
import {
  cancelJob,
  pauseJob,
  resumeJob,
  startMeetingProcessing,
} from "../../services/meetingService";
import { mapSpeakerManagementSegments } from "../../components/meeting/transcriptData";
import { mapMeetingResults } from "../../components/meeting/meetingResults";
import { buildReviewTaskChanges } from "../../components/meeting/reviewMapping.js";
import { saveMeetingReview, renameSpeakerApi } from "../../services/meetingReviewService";
import { buildReviewSaveActionItems } from "../../services/reviewSaveDraft.js";
import { getMeetingExportPreview } from "../../services/meetingExportService.js";
import { subscribeToJobProgress } from "../../services/jobProgressSocket.js";
import { acceptJobProgressMessage } from "../../services/jobProgressState.js";

const ShareMeetingModal = lazy(() => import("../../components/meeting/ShareMeetingModal"));
const ExportModal = lazy(() => import("../../components/exporter/ExportModal"));

const ACTIVE_STATUSES = new Set([
  "PENDING",
  "QUEUED",
  "RUNNING",
  "PROCESSING",
  "RETRYING",
  "PAUSE_REQUESTED",
  "CANCEL_REQUESTED",
]);
const FAILURE_STATUSES = new Set(["FAILED", "DLQ", "CANCELLED"]);
const COMPLETE_STATUSES = new Set(["COMPLETED", "SUCCESS", "SUCCEEDED"]);
const UNPROCESSED_STATUS = "UNPROCESSED";

function groupSegments(segments = []) {
  return mapSpeakerManagementSegments(segments);
}

function formatReviewSaveError(error, fallback) {
  const status = error?.status || error?.response?.status;
  const code = error?.code || error?.response?.data?.code;
  const msg = error?.message || error?.response?.data?.message || fallback;
  if (status) {
    return `[HTTP ${status}${code ? ` · ${code}` : ""}] ${msg}`;
  }
  return msg || fallback;
}

export default function MeetingDetailPage() {
  const { id } = useParams();
  const navigate = useNavigate();
  const { user } = useAuth();
  const { setPageHeader } = usePageHeader();
  const mediaRef = useRef(null);
  const [meeting, setMeeting] = useState(null);
  const [meetingId, setMeetingId] = useState(null);
  const [meetingLoading, setMeetingLoading] = useState(true);
  const [meetingError, setMeetingError] = useState("");
  const [job, setJob] = useState(null);
  const [jobLoading, setJobLoading] = useState(false);
  const [speakers, setSpeakers] = useState([]);
  const [speakersMeetingId, setSpeakersMeetingId] = useState(null);
  const [speakerLoading, setSpeakerLoading] = useState(false);
  const [pageState, setPageState] = useState("loading");
  const [loadError, setLoadError] = useState("");
  const [speakerError, setSpeakerError] = useState("");
  const [results, setResults] = useState(null);
  const [resultsLoading, setResultsLoading] = useState(false);
  const [resultsError, setResultsError] = useState("");
  const [retrying, setRetrying] = useState(false);
  const [startingProcess, setStartingProcess] = useState(false);
  const [lifecycleAction, setLifecycleAction] = useState(false);
  const [refreshGeneration, setRefreshGeneration] = useState(0);
  const [shareMeeting, setShareMeeting] = useState(null);
  const [isExportModalOpen, setIsExportModalOpen] = useState(false);
  const [reviewSummaryDirty, setReviewSummaryDirty] = useState(false);
  const [reviewTasksDirty, setReviewTasksDirty] = useState(false);
  const [reviewTranscriptDirty, setReviewTranscriptDirty] = useState(false);
  const [reviewRefreshWarning, setReviewRefreshWarning] = useState("");
  const activeMeetingIdRef = useRef(null);
  const requestedJobIdsRef = useRef(new Set());
  const resultsSnapshotRef = useRef(null);
  const saveReviewInFlightRef = useRef(false);
  const progressSequenceRef = useRef(new Map());

  useEffect(() => {
    setShareMeeting(null);
    setIsExportModalOpen(false);
    setReviewSummaryDirty(false);
    setReviewTasksDirty(false);
    setReviewTranscriptDirty(false);
    setReviewRefreshWarning("");
  }, [id]);

  const refresh = useCallback(
    async (isCancelled) => {
      const currentMeeting = await api.get(`/meetings/${id}`);
      if (isCancelled()) return;
      if (!currentMeeting || currentMeeting.id !== id) {
        throw new Error("API không trả về đúng thông tin cuộc họp.");
      }
      setMeeting(currentMeeting);
      setMeetingId(id);
      setMeetingLoading(false);
      setMeetingError("");
      const initialMeetingStatus = String(
        currentMeeting.status || "",
      ).toUpperCase();
      if (initialMeetingStatus === UNPROCESSED_STATUS) {
        setJob(null);
        setJobLoading(false);
        setSpeakers([]);
        setResults(null);
        setResultsError("");
        setResultsLoading(false);
        setSpeakersMeetingId(null);
        setSpeakerLoading(false);
        setSpeakerError("");
        resultsSnapshotRef.current = null;
        setResults(null);
        setResultsLoading(false);
        setResultsError("");
        setLoadError("");
        setPageState("unprocessed");
        return;
      }
      if (FAILURE_STATUSES.has(initialMeetingStatus)) {
        setPageState("failed");
      } else if (COMPLETE_STATUSES.has(initialMeetingStatus)) {
        setPageState("completed-loading-speakers");
        setSpeakerLoading(true);
      } else if (ACTIVE_STATUSES.has(initialMeetingStatus)) {
        setPageState(
          initialMeetingStatus === "PENDING" ||
            initialMeetingStatus === "QUEUED"
            ? "queued"
            : "processing",
        );
      }

      let currentJob = null;
      let jobLoadError = "";
      let resultsRequest = null;
      if (currentMeeting.activeJobId) {
        const isFirstJobRequest = !requestedJobIdsRef.current.has(
          currentMeeting.activeJobId,
        );
        if (isFirstJobRequest) setJobLoading(true);
        try {
          currentJob = await api.get(`/jobs/${currentMeeting.activeJobId}`);
          if (isCancelled()) return;
          requestedJobIdsRef.current.add(currentMeeting.activeJobId);
        } catch (error) {
          requestedJobIdsRef.current.add(currentMeeting.activeJobId);
          // If meeting itself is terminal, its state still provides a definitive result.
          if (
            !COMPLETE_STATUSES.has(
              String(currentMeeting.status || "").toUpperCase(),
            ) &&
            !FAILURE_STATUSES.has(
              String(currentMeeting.status || "").toUpperCase(),
            )
          ) {
            jobLoadError = apiMessage(
              error,
              "Không thể tải trạng thái Audio AI.",
            );
          }
        }
      }
      setJob(currentJob);
      setJobLoading(false);
      setLoadError(jobLoadError);

      const meetingStatus = String(currentMeeting.status || "").toUpperCase();
      const jobStatus = String(currentJob?.status || "").toUpperCase();
      const status = jobStatus || meetingStatus;

      const resultsJobId = currentJob?.id || currentMeeting.activeJobId;
      if (!resultsJobId) {
        resultsSnapshotRef.current = null;
        setResults(null);
        setResultsError("");
        setResultsLoading(false);
      } else {
        const hasCurrentResults =
          resultsSnapshotRef.current?.jobId === resultsJobId;
        setResultsLoading(!hasCurrentResults);
        try {
          resultsRequest = api.get(
            `/meetings/${id}/jobs/${resultsJobId}/results`,
          );
          const resultPayload = await resultsRequest;
          if (isCancelled()) return;
          if (
            resultPayload?.meetingId !== id ||
            resultPayload?.jobId !== resultsJobId
          ) {
            throw new Error(
              "API trả kết quả không thuộc cuộc họp hoặc Job hiện tại.",
            );
          }
          const mappedResults = mapMeetingResults(resultPayload);
          resultsSnapshotRef.current = mappedResults;
          setResults(mappedResults);
          setResultsError("");
        } catch (error) {
          if (isCancelled()) return;
          resultsSnapshotRef.current = null;
          setResults(null);
          setResultsError(
            apiMessage(error, "Không thể tải kết quả AI của cuộc họp."),
          );
        } finally {
          if (!isCancelled()) setResultsLoading(false);
        }
      }

      if (
        FAILURE_STATUSES.has(status) ||
        (!jobStatus && FAILURE_STATUSES.has(meetingStatus))
      ) {
        setResults(null);
        setResultsLoading(false);
        setSpeakers([]);
        setSpeakersMeetingId(id);
        setSpeakerError("");
        setPageState("failed");
        return;
      }

      if (
        COMPLETE_STATUSES.has(status) ||
        (!jobStatus && COMPLETE_STATUSES.has(meetingStatus))
      ) {
        setPageState("completed-loading-speakers");
        setSpeakerLoading(true);
        setResultsLoading(true);
        const resultsJobId = currentJob?.id || currentMeeting.activeJobId;
        const [speakerOutcome, resultsOutcome] = await Promise.allSettled([
          api.get(`/meetings/${id}/speakers`),
          resultsJobId
            ? resultsRequest || api.get(`/meetings/${id}/jobs/${resultsJobId}/results`)
            : Promise.reject(
                new Error("Không tìm thấy Processing Job của cuộc họp."),
              ),
        ]);
        if (isCancelled()) return;
        if (speakerOutcome.status === "fulfilled") {
          setSpeakers(
            groupSegments(
              Array.isArray(speakerOutcome.value) ? speakerOutcome.value : [],
            ),
          );
          setSpeakersMeetingId(id);
          setSpeakerError("");
        } else {
          setSpeakers([]);
          setSpeakersMeetingId(id);
          setSpeakerError(
            apiMessage(
              speakerOutcome.reason,
              "Không thể tải kết quả người nói.",
            ),
          );
        }
        if (resultsOutcome.status === "fulfilled") {
          setResults(resultsOutcome.value);
          setResultsError("");
        } else {
          setResults(null);
          setResultsError(
            apiMessage(
              resultsOutcome.reason,
              "Không thể tải transcript/OCR của cuộc họp.",
            ),
          );
        }
        setPageState("completed");
        setSpeakerLoading(false);
        setResultsLoading(false);
        return;
      }

      setResults(null);
      setResultsError("");
      setResultsLoading(false);
      setSpeakers([]);
      setSpeakersMeetingId(null);
      setSpeakerError("");
      if (status === "PAUSED" || meetingStatus === "PAUSED") {
        setPageState("paused");
        return;
      }
      if (ACTIVE_STATUSES.has(status) || ACTIVE_STATUSES.has(meetingStatus)) {
        const resolved = status || meetingStatus;
        setPageState(
          resolved === "PAUSE_REQUESTED"
            ? "pause-requested"
            : resolved === "CANCEL_REQUESTED"
              ? "cancel-requested"
              : resolved === "PENDING" || resolved === "QUEUED"
                ? "queued"
                : "processing",
        );
        return;
      }
      throw new Error(
        `Trạng thái cuộc họp không được hỗ trợ: ${status || "không xác định"}`,
      );
    },
    [id],
  );

  useEffect(() => {
    let cancelled = false;
    const isNewMeeting = activeMeetingIdRef.current !== id;
    activeMeetingIdRef.current = id;
    if (isNewMeeting) {
      progressSequenceRef.current.clear();
      setMeeting(null);
      setMeetingId(null);
      setMeetingLoading(true);
      setMeetingError("");
      setJob(null);
      setJobLoading(false);
      setSpeakers([]);
      setResults(null);
      setResultsError("");
      setResultsLoading(false);
      setSpeakersMeetingId(null);
      setSpeakerLoading(false);
      setPageState("loading");
      setLoadError("");
      setSpeakerError("");
      resultsSnapshotRef.current = null;
      setResults(null);
      setResultsLoading(false);
      setResultsError("");
      requestedJobIdsRef.current.clear();
    }

    const load = async () => {
      try {
        await refresh(() => cancelled);
      } catch (error) {
        if (cancelled) return;
        setMeetingLoading(false);
        setMeetingError(
          apiMessage(
            error,
            error?.message || "Không thể tải thông tin cuộc họp.",
          ),
        );
        setPageState("error");
        setJobLoading(false);
        setSpeakerLoading(false);
      }
    };
    load();
    return () => {
      cancelled = true;
    };
  }, [id, refreshGeneration, refresh]);

  const progressJobId = job?.id || meeting?.activeJobId;
  useEffect(() => {
    if (!progressJobId) return undefined;
    let cancelled = false;
    let refreshQueued = false;
    const syncSnapshot = async () => {
      try {
        const snapshot = await api.get(`/jobs/${progressJobId}/snapshot`);
        if (cancelled) return;
        const progress = acceptJobProgressMessage(
          progressSequenceRef.current, snapshot, id, progressJobId,
        );
        if (!progress) return;
        setJob((current) => ({
          ...(current?.id === progressJobId ? current : {}),
          ...progress,
          id: progress.jobId,
          stage: progress.currentStage,
        }));
        if (COMPLETE_STATUSES.has(String(progress.status || "").toUpperCase())
            || FAILURE_STATUSES.has(String(progress.status || "").toUpperCase())) {
          if (!refreshQueued) {
            refreshQueued = true;
            setRefreshGeneration((generation) => generation + 1);
          }
        }
      } catch {
        // The existing meeting/job snapshot remains visible until the next reconnect.
      }
    };
    void syncSnapshot();
    const unsubscribe = subscribeToJobProgress(
      progressJobId,
      (event) => {
        const progress = acceptJobProgressMessage(
          progressSequenceRef.current, event, id, progressJobId,
        );
        if (!progress) return;
        setJob((current) => ({
          ...(current?.id === progressJobId ? current : {}),
          ...progress,
          id: progress.jobId,
          stage: progress.currentStage,
        }));
        const status = String(progress.status || "").toUpperCase();
        if (COMPLETE_STATUSES.has(status) || FAILURE_STATUSES.has(status)) {
          if (!refreshQueued) {
            refreshQueued = true;
            setRefreshGeneration((generation) => generation + 1);
          }
        }
      },
      (connected) => {
        if (connected) void syncSnapshot();
      },
    );
    return () => {
      cancelled = true;
      unsubscribe();
    };
  }, [id, progressJobId]);

  const handleRetry = async () => {
    if (!job?.id || retrying) return;
    setRetrying(true);
    setSpeakers([]);
    setResults(null);
    setResultsError("");
    setSpeakersMeetingId(null);
    resultsSnapshotRef.current = null;
    setResults(null);
    setResultsLoading(false);
    setResultsError("");
    setPageState("processing");
    try {
      await api.post(`/jobs/${job.id}/retry`);
      setJob((current) =>
        current
          ? { ...current, status: "RETRYING", errorMessage: null }
          : current,
      );
      setLoadError("");
      setRefreshGeneration((generation) => generation + 1);
    } catch (error) {
      setPageState("failed");
      setLoadError(apiMessage(error, "Không thể gửi yêu cầu thử lại."));
    } finally {
      setRetrying(false);
    }
  };

  const handleStartProcessing = async () => {
    if (!id || startingProcess) return;
    setStartingProcess(true);
    setLoadError("");
    try {
      const createdJob = await startMeetingProcessing(id);
      setJob(createdJob);
      setPageState("queued");
      setRefreshGeneration((generation) => generation + 1);
    } catch (error) {
      setLoadError(apiMessage(error, "Không thể bắt đầu xử lý cuộc họp."));
    } finally {
      setStartingProcess(false);
    }
  };

  const handleLifecycleAction = async (action, nextStatus) => {
    if (!job?.id || lifecycleAction) return;
    setLifecycleAction(true);
    try {
      await action(job.id);
      setJob((current) =>
        current ? { ...current, status: nextStatus } : current,
      );
      setPageState(
        nextStatus === "PAUSED"
          ? "paused"
          : nextStatus === "PAUSE_REQUESTED"
            ? "pause-requested"
            : nextStatus === "CANCEL_REQUESTED"
              ? "cancel-requested"
              : "queued",
      );
      setRefreshGeneration((generation) => generation + 1);
    } catch (error) {
      setLoadError(apiMessage(error, "Không thể cập nhật trạng thái xử lý."));
    } finally {
      setLifecycleAction(false);
    }
  };

  const handleSaveSpeakers = async (updatedSpeakers) => {
    if (speakersMeetingId !== id)
      throw new Error("Dữ liệu người nói không thuộc cuộc họp hiện tại.");
    const refreshSpeakerAndResultData = async () => {
      const [speakerResponse, resultPayload] = await Promise.all([
        api.get(`/meetings/${id}/speakers`),
        job?.id
          ? api.get(`/meetings/${id}/jobs/${job.id}/results`)
          : Promise.resolve(null),
      ]);
      const nextSpeakers = groupSegments(
        Array.isArray(speakerResponse) ? speakerResponse : [],
      );
      setSpeakers(nextSpeakers);
      setSpeakersMeetingId(id);
      if (resultPayload?.meetingId === id && resultPayload?.jobId === job.id) {
        const mappedResults = mapMeetingResults(resultPayload);
        resultsSnapshotRef.current = mappedResults;
        setResults(mappedResults);
      }
    };
    try {
      for (const speaker of updatedSpeakers) {
        const nextName = speaker.name?.trim();
        const currentName = speaker.currentName || speaker.nameAtLoad || "";
        if (nextName && nextName !== currentName) {
          await renameSpeakerApi(id, {
            speakerId: speaker.speakerId || speaker.id,
            speakerLabel: speaker.originalLabel,
            newName: nextName,
          });
        }
      }
      await refreshSpeakerAndResultData();
    } catch (error) {
      // If a multi-speaker save partially reached the server, refresh from server
      // truth before showing the failure; never present an optimistic success.
      await refreshSpeakerAndResultData().catch(() => {});
      throw error;
    }
  };

  const persistReview = useCallback(async (summaryText, actionItems, reviewChanges = {}) => {
    const current = resultsSnapshotRef.current;
    const currentJobId = job?.id || meeting?.activeJobId;
    if (meetingId !== id || meeting?.id !== id || !current || current.meetingId !== id || current.jobId !== currentJobId) {
      throw new Error("Kết quả AI hiện tại không khớp Meeting/Job để lưu review.");
    }
    if (!COMPLETE_STATUSES.has(String(job?.status || current.jobStatus || "").toUpperCase())) {
      throw new Error("Chỉ có thể lưu review cho Job hiện hành đã hoàn thành.");
    }

    if (saveReviewInFlightRef.current) {
      throw new Error("Đang lưu review, vui lòng chờ thao tác hiện tại hoàn tất.");
    }
    saveReviewInFlightRef.current = true;
    setReviewRefreshWarning("");
    try {
      await saveMeetingReview(id, currentJobId, {
        summary: summaryText,
        actionItems,
        newActionItems: reviewChanges.newActionItems,
        removedActionItemIds: reviewChanges.removedActionItemIds,
        transcriptCorrections: reviewChanges.transcriptCorrections,
      });
    } catch (error) {
      saveReviewInFlightRef.current = false;
      throw new Error(formatReviewSaveError(error, "Không thể lưu review lên máy chủ."));
    }

    const updatedItems = new Map(actionItems.map((item) => [String(item.id), item]));
    const createdItems = (reviewChanges.newActionItems || []).map((item, index) => ({
      id: null,
      title: item.title,
      assigneeName: item.assigneeName ?? null,
      dueDate: item.dueDate ?? null,
      deadlineRaw: item.deadlineRaw ?? null,
      sourceTranscriptId: null,
      sourceRefs: [],
      status: 'OPEN',
      reviewDisposition: 'INCLUDED',
      createdByReview: true,
      pendingSyncAfterSave: true,
      _localKey: `review-created-${Date.now()}-${index}`,
    }));
    const nextActionItems = current.actionItems.map((item) => {
      if (reviewChanges.removedActionItemIds?.includes(item.id)) {
        return { ...item, reviewDisposition: 'EXCLUDED' };
      }
      const update = updatedItems.get(String(item.id));
      if (!update) return item;
      return {
        ...item,
        title: update.title,
        ...(Object.hasOwn(update, "assigneeName") ? { assigneeName: update.assigneeName } : {}),
        ...(Object.hasOwn(update, "dueDate") ? { dueDate: update.dueDate } : {}),
        ...(Object.hasOwn(update, "deadlineRaw") ? { deadlineRaw: update.deadlineRaw } : {}),
      };
    });
    const correctionById = new Map((reviewChanges.transcriptCorrections || [])
      .map((item) => [String(item.id), item.textContent]));
    const locallyUpdated = {
      ...current,
      summary: { ...current.summary, executiveSummary: summaryText.trim() },
      actionItems: [...nextActionItems, ...createdItems],
      transcripts: current.transcripts.map((item) => {
        const textContent = correctionById.get(String(item.id));
        return textContent === undefined ? item : {
          ...item,
          textContent,
          originalAiText: item.originalAiText ?? item.textContent,
          humanCorrected: true,
        };
      }),
    };
    resultsSnapshotRef.current = locallyUpdated;
    setResults(locallyUpdated);

    try {
      const refreshed = await api.get(`/meetings/${id}/jobs/${currentJobId}/results`);
      if (refreshed?.meetingId !== id || refreshed?.jobId !== currentJobId) {
        throw new Error("Kết quả tải lại không khớp Meeting/Job.");
      }
      const mapped = mapMeetingResults(refreshed);
      resultsSnapshotRef.current = mapped;
      setResults(mapped);
    } catch {
      setReviewRefreshWarning("Backend đã xác nhận lưu review (HTTP 204), nhưng chưa tải lại được ID mới nhất. Không gửi tạo trùng — hãy bấm tải lại để đồng bộ ID.");
    } finally {
      saveReviewInFlightRef.current = false;
    }
    return true;
  }, [id, meetingId, meeting?.id, meeting?.activeJobId, job?.id, job?.status]);

  const handleSaveReviewedSummary = useCallback(async (summaryText) => {
    const current = resultsSnapshotRef.current;
    if (!current?.summary?.executiveSummary?.trim()) {
      throw new Error("Cuộc họp chưa có Summary AI đã lưu. Không thể tạo Review-Save hoặc xuất báo cáo cho đến khi Summary khả dụng.");
    }
    await persistReview(summaryText, []);
    setReviewSummaryDirty(false);
  }, [persistReview]);

  const handleSaveExportReview = useCallback(async (draft = null) => {
    const current = resultsSnapshotRef.current;
    const savedSummary = current?.summary?.executiveSummary;
    if (!savedSummary?.trim()) {
      throw new Error("Cuộc họp chưa có Summary AI đã lưu. Không thể tạo Review-Save hoặc xuất báo cáo cho đến khi Summary khả dụng.");
    }
    if (reviewSummaryDirty || reviewTasksDirty || reviewTranscriptDirty) {
      throw new Error("Có thay đổi chưa lưu trong tab Review. Hãy lưu các thay đổi đó trước khi xác nhận snapshot.");
    }
    const summary = draft?.summary ?? savedSummary;
    const currentIncluded = (current.actionItems || []).filter((item) => item.reviewDisposition !== "EXCLUDED");
    const actionItems = draft?.actionItems
      ? buildReviewSaveActionItems(currentIncluded, draft.actionItems)
      : [];
    await persistReview(summary, actionItems);
    await getMeetingExportPreview(id);
    return true;
  }, [id, persistReview, reviewSummaryDirty, reviewTasksDirty, reviewTranscriptDirty]);

  const handleSaveTranscriptCorrection = useCallback(async (transcriptCorrections) => {
    const current = resultsSnapshotRef.current;
    if (!current?.summary?.executiveSummary) {
      throw new Error("Không có Summary đã lưu để xác nhận cùng transcript review.");
    }
    const currentIds = new Set((current.transcripts || []).map((item) => String(item.id)));
    if (transcriptCorrections.some((item) => !currentIds.has(String(item.id)))) {
      throw new Error("Transcript correction không thuộc Meeting/Job hiện tại.");
    }
    await persistReview(current.summary.executiveSummary, [], { transcriptCorrections });
    setReviewTranscriptDirty(false);
  }, [persistReview]);

  const handleSaveReviewedTasks = useCallback(async (draftTasks) => {
    const current = resultsSnapshotRef.current;
    if (!current || !Array.isArray(current.actionItems)) {
      throw new Error("Không có Action Items từ Backend để review.");
    }
    const hasPendingSync = current.actionItems.some((item) => item.pendingSyncAfterSave && item.id == null);
    if (hasPendingSync) {
      const currentJobId = job?.id || meeting?.activeJobId;
      try {
        const refreshed = await api.get(`/meetings/${id}/jobs/${currentJobId}/results`);
        if (refreshed?.meetingId === id && refreshed?.jobId === currentJobId) {
          const mapped = mapMeetingResults(refreshed);
          resultsSnapshotRef.current = mapped;
          setResults(mapped);
          setReviewRefreshWarning("");
        }
      } catch {
        throw new Error("Các công việc vừa tạo đã được lưu trên Backend nhưng chưa đồng bộ được ID do lỗi mạng. Vui lòng thử tải lại kết quả trước khi lưu tiếp để tránh tạo trùng.");
      }
    }
    const latest = resultsSnapshotRef.current;
    const changes = buildReviewTaskChanges(latest.actionItems, draftTasks);
    await persistReview(latest.summary?.executiveSummary || "", changes.actionItems, {
      newActionItems: changes.newActionItems,
      removedActionItemIds: changes.removedActionItemIds,
    });
    setReviewTasksDirty(false);
  }, [id, job?.id, meeting?.activeJobId, persistReview]);

  const isCurrentMeeting = meetingId === id && meeting?.id === id;
  const currentSpeakers =
    isCurrentMeeting && speakersMeetingId === id ? speakers : [];
  const displayState =
    meetingLoading || !isCurrentMeeting
      ? "loading"
      : meetingError
        ? "error"
        : pageState;
  const currentLlmStatus =
    results?.jobId === job?.id ? results?.llmStatus : null;
  const enrichmentStatus =
    currentLlmStatus === "FAILED" || job?.errorCode === "AI_ENRICHMENT_FAILED"
      ? "enrichment_failed"
      : currentLlmStatus === "DISABLED" ||
          job?.errorCode === "AI_ENRICHMENT_DISABLED"
        ? "enrichment_disabled"
        : null;
  const aiStatus =
    displayState === "completed"
      ? enrichmentStatus ||
        (speakerError
          ? "completed"
          : currentSpeakers.length === 0
            ? "empty"
            : "completed")
      : displayState === "completed-loading-speakers"
        ? enrichmentStatus || "completed"
        : displayState === "failed"
          ? "failed"
          : displayState === "paused"
            ? "paused"
            : displayState === "pause-requested"
              ? "pause-requested"
              : displayState === "cancel-requested"
                ? "cancel-requested"
                : displayState === "error"
                  ? "error"
                  : displayState === "unprocessed"
                    ? "unprocessed"
                    : displayState === "queued"
                      ? "queued"
                      : "processing";
  const fileName = isCurrentMeeting
    ? meeting.fileName || meeting.title || "Cuộc họp"
    : "Cuộc họp";
  const fileType =
    isCurrentMeeting &&
    (meeting.mimeType?.startsWith("audio/") ||
      /\.(mp3|wav|m4a|flac|ogg)$/i.test(meeting.fileName || ""))
      ? "audio"
      : "video";
  const failureMessage =
    job?.errorMessage &&
    !/(?:\n|\r|Traceback|Exception:|Error:|\bat\s+[\w.$]+\()/i.test(
      job.errorMessage,
    )
      ? job.errorMessage
      : `Xử lý âm thanh thất bại${job?.errorCode ? ` (${job.errorCode})` : ""}.`;

  useEffect(() => {
    const subtitle = meetingError
      ? "Không thể tải thông tin cuộc họp."
      : !isCurrentMeeting || displayState === "loading"
        ? "Đang tải thông tin cuộc họp…"
        : "Transcript và phân tích AI của cuộc họp.";
    setPageHeader({
      title: isCurrentMeeting
        ? fileName
        : meetingError
          ? "Không thể tải cuộc họp"
          : "Đang tải cuộc họp…",
      subtitle,
    });
  }, [displayState, fileName, isCurrentMeeting, meetingError, setPageHeader]);

  return (
    <div className="meeting-details-page w-full min-w-0 min-h-0 font-sans flex flex-col">
      <div className="meeting-detail-toolbar mb-3 flex min-w-0 shrink-0 items-center justify-between gap-3 border-b border-[#1b2742] pb-3">
        <div className="meeting-detail-heading flex min-w-0 items-center gap-3">
          <button
            type="button"
            onClick={() => navigate("/history")}
            className="flex items-center justify-center w-8 h-8 rounded-lg bg-[#141d33] border border-[#233357] text-slate-300 hover:text-white hover:bg-[#1a2642] transition shadow-sm shrink-0"
            title="Quay lại danh sách cuộc họp"
          >
            <svg
              width="16"
              height="16"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              strokeWidth="2.5"
              strokeLinecap="round"
              strokeLinejoin="round"
            >
              <path d="M15 18l-6-6 6-6" />
            </svg>
          </button>
        </div>
        <div className="meeting-detail-toolbar-actions flex min-w-0 items-center justify-end gap-2">
          {isCurrentMeeting && (
            <MeetingVideoPlayer
              meetingId={meeting?.id}
              fileName={meeting?.fileName || meeting?.title}
              mimeType={meeting?.mimeType}
              fileType={fileType}
              mediaRef={mediaRef}
              durationSeconds={meeting?.durationSeconds}
            />
          )}
          <button
            type="button"
            onClick={() => setIsExportModalOpen(true)}
            disabled={!isCurrentMeeting}
            className="flex h-9 shrink-0 items-center gap-1.5 rounded-lg border border-[#243b6b] bg-[#13203d] px-3 text-xs font-semibold text-[#38bdf8] transition hover:bg-[#1a2b52] hover:text-white disabled:cursor-not-allowed disabled:opacity-40"
            aria-label="Xuất tài liệu cuộc họp"
          >
            Xuất tài liệu
          </button>
          <button
            type="button"
            onClick={() => setShareMeeting(meeting)}
            disabled={!isCurrentMeeting}
            className="meeting-share-button flex h-9 shrink-0 items-center gap-2 rounded-lg border border-[#2a3b60] bg-[#141d33] px-3 text-xs font-semibold text-slate-200 transition hover:border-sky-400/60 hover:bg-[#1a2642] disabled:cursor-not-allowed disabled:opacity-40"
            aria-label="Chia sẻ cuộc họp"
          >
            <svg
              width="15"
              height="15"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              strokeWidth="1.8"
              strokeLinecap="round"
              strokeLinejoin="round"
              aria-hidden="true"
            >
              <circle cx="18" cy="5" r="3" />
              <circle cx="6" cy="12" r="3" />
              <circle cx="18" cy="19" r="3" />
              <path d="m8.7 10.7 6.6-4.4M8.7 13.3l6.6 4.4" />
            </svg>
            <span>Chia sẻ</span>
          </button>
        </div>
      </div>
      {displayState === "loading" && (
        <p role="status" className="text-sm text-slate-400 mb-4 shrink-0">
          Đang tải cuộc họp…
        </p>
      )}
      {displayState === "error" && (
        <p role="alert" className="text-sm text-red-300 mb-4 shrink-0">
          {meetingError || "Không thể tải thông tin cuộc họp."}
        </p>
      )}
      {isCurrentMeeting && loadError && (
        <p role="alert" className="text-sm text-amber-200 mb-4 shrink-0">
          {loadError}
        </p>
      )}
      {isCurrentMeeting && displayState !== "loading" && (
        <MeetingDetail
          key={id}
          meeting={meeting}
          mediaRef={mediaRef}
          jobId={job?.id || meeting?.activeJobId}
          jobStatus={job?.status || meeting?.status}
          fileType={fileType}
          progressPercent={job?.progressPercent}
          currentStage={job?.currentStage || job?.stage}
          speakers={currentSpeakers}
          aiStatus={aiStatus}
          jobLoading={jobLoading}
          aiError={displayState === "failed" ? failureMessage : ""}
          speakerError={speakerError}
          speakerLoading={speakerLoading}
          results={results}
          resultsLoading={resultsLoading}
          resultsError={resultsError}
          onRetry={displayState === "failed" ? handleRetry : undefined}
          onPause={
            job &&
            ["PROCESSING", "RUNNING", "RETRYING", "QUEUED"].includes(
              String(job.status).toUpperCase(),
            )
              ? () => handleLifecycleAction(pauseJob, "PAUSE_REQUESTED")
              : undefined
          }
          onResume={
            displayState === "paused"
              ? () => handleLifecycleAction(resumeJob, "QUEUED")
              : undefined
          }
          onCancel={
            job &&
            ![
              "COMPLETED",
              "FAILED",
              "DLQ",
              "CANCELLED",
              "CANCEL_REQUESTED",
            ].includes(String(job.status).toUpperCase())
              ? () => handleLifecycleAction(cancelJob, "CANCEL_REQUESTED")
              : undefined
          }
          lifecycleAction={lifecycleAction}
          onStartProcessing={
            displayState === "unprocessed" ? handleStartProcessing : undefined
          }
          startingProcess={startingProcess}
          retrying={retrying}
          reviewRefreshWarning={reviewRefreshWarning}
          onSaveSummary={
            displayState === "completed" && results?.meetingId === id && results?.jobId === (job?.id || meeting?.activeJobId)
              ? handleSaveReviewedSummary
              : undefined
          }
          onSaveTranscriptCorrection={
            displayState === "completed" && results?.summary?.executiveSummary
              && results?.meetingId === id && results?.jobId === (job?.id || meeting?.activeJobId)
              ? handleSaveTranscriptCorrection
              : undefined
          }
          onTranscriptDraftChange={setReviewTranscriptDirty}
          onSummaryDraftChange={setReviewSummaryDirty}
          onSaveTasks={
            displayState === "completed" && results?.meetingId === id && results?.jobId === (job?.id || meeting?.activeJobId)
              ? handleSaveReviewedTasks
              : undefined
          }
          onTasksDraftChange={setReviewTasksDirty}
          onSaveSpeakers={
            displayState === "completed" && !speakerError
              ? handleSaveSpeakers
              : undefined
          }
        />
      )}
      {shareMeeting && (
        <Suspense fallback={null}>
          <ShareMeetingModal
            meeting={shareMeeting}
            isOwner={shareMeeting?.isOwner !== false}
            onClose={() => setShareMeeting(null)}
          />
        </Suspense>
      )}
      {isExportModalOpen && (
        <Suspense fallback={null}>
          <ExportModal
            isOpen={isExportModalOpen}
            onClose={() => setIsExportModalOpen(false)}
            meeting={meeting || { id, fileName, title: fileName }}
            speakers={currentSpeakers}
            speakerNameMap={Object.fromEntries(currentSpeakers.map((speaker) => [speaker.id, speaker.name]))}
            summaryList={results?.summary?.executiveSummary
              ? [{ heading: "Executive Summary", content: results.summary.executiveSummary }]
              : []}
            tasks={(results?.actionItems || []).filter((task) => task.reviewDisposition !== 'EXCLUDED').map((task) => ({
              id: task.id,
              content: task.title,
              assignee: task.assigneeName || "",
              dueDate: task.dueDate || "",
              deadlineRaw: task.deadlineRaw || "",
              responsible: "",
              deadline: task.dueDate || task.deadlineRaw || "",
            }))}
            ocrSlides={[]}
            transcripts={results?.transcripts || []}
            hasUnsavedReviewChanges={reviewSummaryDirty || reviewTasksDirty || reviewTranscriptDirty}
            onConfirmReviewSave={handleSaveExportReview}
            onSaveReview={handleSaveExportReview}
            defaultAuthorName={user?.name || ""}
            serverBacked
          />
        </Suspense>
      )}
    </div>
  );
}
