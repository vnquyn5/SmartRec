import {
  Suspense,
  lazy,
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import { useNavigate } from "react-router-dom";
import Pagination from "../../components/common/Pagination.jsx";
import {
  DownloadIcon,
  EyeIcon,
  FilterIcon,
  FolderPlusIcon,
  MoveIcon,
  PauseIcon,
  PencilIcon,
  PlayIcon,
  RefreshIcon,
  SearchIcon,
  ShareIcon,
  TrashIcon,
} from "../../components/common/icons.jsx";
import MeetingStatusBadge from "../../components/meeting/MeetingStatusBadge.jsx";
import { MEETING_STATUS, MEETING_STATUS_CONFIG } from "../../types/meeting.js";

const DeleteMeetingModal = lazy(
  () => import("../../components/meeting/DeleteMeetingModal.jsx"),
);
const ShareMeetingModal = lazy(
  () => import("../../components/meeting/ShareMeetingModal.jsx"),
);
import {
  deleteMeeting,
  downloadMeeting,
  downloadMeetings,
  getAllMeetings,
  pauseJob,
  resumeJob,
  cancelJob,
  retryJob,
  renameMeeting as renameMeetingApi,
  startMeetingProcessing,
} from "../../services/meetingService.js";
import { softDeleteMediaFile } from "../../services/trashService.js";
import { api } from "../../lib/http/client.js";
import { subscribeToJobProgress } from "../../services/jobProgressSocket.js";
import {
  acceptJobProgressMessage,
  mergeWorkspaceJobProgress,
} from "../../services/jobProgressState.js";
import {
  createFolder,
  getFolders,
  moveMeetingsToFolder,
  renameFolder as renameFolderApi,
} from "../../services/folderService.js";
import {
  getDateInputLimits,
  getMeetingDateRange,
  matchesMeetingDateRange,
} from "../../utils/meetingDateFilter.js";
import "./FileManagerPage.css";

const PAGE_SIZE = 10;
const EMPTY_PAGE = {
  content: [],
  pageNumber: 0,
  pageSize: 10,
  totalElements: 0,
  totalPages: 0,
  first: true,
  last: true,
};
const ACTIVE_MEETING_STATUSES = new Set([
  "PENDING",
  "QUEUED",
  "RUNNING",
  "PROCESSING",
  "RETRYING",
  "PAUSE_REQUESTED",
  "CANCEL_REQUESTED",
]);
const TERMINAL_JOB_STATUSES = new Set([
  "COMPLETED",
  "SUCCESS",
  "SUCCEEDED",
  "FAILED",
  "DLQ",
  "CANCELLED",
]);
const isMeetingActive = (meeting) =>
  ACTIVE_MEETING_STATUSES.has(
    String(meeting?.status || "")
      .trim()
      .toUpperCase(),
  );

const formatDate = (value) =>
  value
    ? new Intl.DateTimeFormat("vi-VN", {
        dateStyle: "medium",
        timeStyle: "short",
      }).format(new Date(value))
    : "--";
const shortId = (value) => (value ? `${value.slice(0, 8)}...` : "--");
const getExtension = (value) => {
  const lastDot = value.lastIndexOf(".");
  return lastDot > 0 ? value.slice(lastDot) : "";
};
const getBaseName = (value) =>
  value.slice(0, value.length - getExtension(value).length);
const splitDisplayFileName = (value) => {
  const name = value || "File không tên";
  const extension = getExtension(name);
  return {
    name,
    baseName: extension ? name.slice(0, -extension.length) : name,
    extension,
  };
};
const formatBytes = (value) => {
  if (!value) return "0 B";
  if (value >= 1024 ** 3) return `${(value / 1024 ** 3).toFixed(2)} GB`;
  if (value >= 1024 ** 2) return `${(value / 1024 ** 2).toFixed(1)} MB`;
  return `${(value / 1024).toFixed(1)} KB`;
};
const formatZipTimestamp = () => {
  const now = new Date();
  const pad = (value) => String(value).padStart(2, "0");
  return `${now.getFullYear()}${pad(now.getMonth() + 1)}${pad(now.getDate())}-${pad(now.getHours())}${pad(now.getMinutes())}`;
};

const triggerBlobDownload = (blob, fileName) => {
  const url = window.URL.createObjectURL(blob);
  const link = document.createElement("a");
  link.href = url;
  link.download = fileName;
  document.body.appendChild(link);
  link.click();
  link.remove();
  window.URL.revokeObjectURL(url);
};

export default function FileManagerPage() {
  const [data, setData] = useState(EMPTY_PAGE);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const [keyword, setKeyword] = useState("");
  const [status, setStatus] = useState("");
  const [dateFilter, setDateFilter] = useState("last30");
  const [customStartDate, setCustomStartDate] = useState("");
  const [customEndDate, setCustomEndDate] = useState("");
  const [page, setPage] = useState(0);
  const [selectedMeeting, setSelectedMeeting] = useState(null);
  const [bulkDeleteOpen, setBulkDeleteOpen] = useState(false);
  const [isDeleting, setIsDeleting] = useState(false);
  const [isBulkDeleting, setIsBulkDeleting] = useState(false);
  const [isDownloading, setIsDownloading] = useState(false);
  const [selectedIds, setSelectedIds] = useState(new Set());
  const [actionMessage, setActionMessage] = useState("");
  const [renameMeeting, setRenameMeeting] = useState(null);
  const [renameBaseName, setRenameBaseName] = useState("");
  const [renameError, setRenameError] = useState("");
  const [isRenaming, setIsRenaming] = useState(false);
  const [infoMeeting, setInfoMeeting] = useState(null);
  const [shareMeeting, setShareMeeting] = useState(null);
  const [processMeeting, setProcessMeeting] = useState(null);
  const [isStartingProcess, setIsStartingProcess] = useState(false);
  const [processError, setProcessError] = useState("");
  const [folders, setFolders] = useState([]);
  const [folderLoading, setFolderLoading] = useState(false);
  const [currentFolderId, setCurrentFolderId] = useState(null);
  const [folderDialog, setFolderDialog] = useState(null);
  const [folderName, setFolderName] = useState("");
  const [folderError, setFolderError] = useState("");
  const [isSavingFolder, setIsSavingFolder] = useState(false);
  const [moveDialogOpen, setMoveDialogOpen] = useState(false);
  const [moveTargetId, setMoveTargetId] = useState("root");
  const [expandedMoveFolderIds, setExpandedMoveFolderIds] = useState(new Set());
  const [isMoving, setIsMoving] = useState(false);
  const [lifecycleJobId, setLifecycleJobId] = useState(null);
  const lifecycleActionInFlightRef = useRef(false);
  const selectAllRef = useRef(null);
  const inFlightRequestsRef = useRef(new Map());
  const activeQueryKeyRef = useRef("");
  const terminalJobIdsRef = useRef(new Set());
  const progressSequenceRef = useRef(new Map());
  const navigate = useNavigate();
  const currentFolder =
    folders.find((folder) => folder.id === currentFolderId) || null;
  const childFolders = folders
    .filter((folder) => (folder.parentId || null) === currentFolderId)
    .sort((a, b) => a.name.localeCompare(b.name, "vi"));
  const folderPath = (() => {
    const path = [];
    let folder = currentFolder;
    while (folder) {
      path.unshift(folder);
      folder = folders.find((item) => item.id === folder.parentId) || null;
    }
    return path;
  })();

  const now = new Date();
  const localDate = now.toDateString();
  const dateInputLimits = getDateInputLimits(now);
  const dateRange = useMemo(
    () =>
      getMeetingDateRange({
        filter: dateFilter,
        startDate: customStartDate,
        endDate: customEndDate,
        now: new Date(),
      }),
    [customEndDate, customStartDate, dateFilter, localDate],
  );
  const dateFilteredMeetings = useMemo(
    () =>
      data.content.filter((meeting) =>
        matchesMeetingDateRange(meeting, dateRange),
      ),
    [data.content, dateRange],
  );
  const filteredTotalElements = dateFilteredMeetings.length;
  const filteredTotalPages = Math.ceil(filteredTotalElements / PAGE_SIZE);
  const currentPage = Math.min(page, Math.max(filteredTotalPages - 1, 0));
  const visibleMeetings = dateFilteredMeetings.slice(
    currentPage * PAGE_SIZE,
    (currentPage + 1) * PAGE_SIZE,
  );

  useEffect(() => {
    if (!loading && page !== currentPage) setPage(currentPage);
  }, [currentPage, loading, page]);

  const normalizedKeyword = keyword.trim();
  const queryKey = JSON.stringify([status, normalizedKeyword, currentFolderId]);
  activeQueryKeyRef.current = queryKey;

  const loadMeetings = useCallback(
    async ({ background = false } = {}) => {
      const requestKey = JSON.stringify([
        status,
        keyword.trim(),
        currentFolderId,
      ]);
      const existingRequest = inFlightRequestsRef.current.get(requestKey);
      if (existingRequest) {
        if (!background) {
          setLoading(true);
          setError("");
          try {
            return await existingRequest;
          } finally {
            if (activeQueryKeyRef.current === requestKey) setLoading(false);
          }
        }
        return existingRequest;
      }

      if (!background) {
        setLoading(true);
        setError("");
      }

      const request = (async () => {
        try {
          const nextData = await getAllMeetings({
            size: 100,
            status,
            keyword: keyword.trim(),
            folderId: currentFolderId || "root",
          });
          if (activeQueryKeyRef.current === requestKey) setData(nextData);
          return nextData;
        } catch (requestError) {
          if (!background && activeQueryKeyRef.current === requestKey) {
            setError(requestError?.message || "Không thể tải danh sách file.");
          }
          return null;
        } finally {
          if (inFlightRequestsRef.current.get(requestKey) === request) {
            inFlightRequestsRef.current.delete(requestKey);
          }
          if (!background && activeQueryKeyRef.current === requestKey) {
            setLoading(false);
          }
        }
      })();

      inFlightRequestsRef.current.set(requestKey, request);
      return request;
    },
    [currentFolderId, keyword, status],
  );

  useEffect(() => {
    const timer = window.setTimeout(loadMeetings, keyword ? 300 : 0);
    return () => window.clearTimeout(timer);
  }, [loadMeetings, keyword]);

  const loadFolders = useCallback(async () => {
    setFolderLoading(true);
    try {
      setFolders(await getFolders());
    } catch (requestError) {
      setError(
        requestError?.response?.data?.message ||
          requestError?.message ||
          "Không thể tải danh sách thư mục.",
      );
    } finally {
      setFolderLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadFolders();
  }, [loadFolders]);

  const activeJobs = data.content
    .filter(
      (meeting) =>
        isMeetingActive(meeting) &&
        meeting.activeJobId &&
        !terminalJobIdsRef.current.has(meeting.activeJobId),
    )
    .map((meeting) => ({ meetingId: meeting.id, jobId: meeting.activeJobId }));
  const activeJobsKey = JSON.stringify(activeJobs);

  useEffect(() => {
    const jobsToSubscribe = JSON.parse(activeJobsKey);
    if (loading || jobsToSubscribe.length === 0) return undefined;
    let cancelled = false;
    const applyProgress = ({ meetingId, jobId, message }) => {
      if (cancelled) return;
      const progress = acceptJobProgressMessage(
        progressSequenceRef.current,
        message,
        meetingId,
        jobId,
      );
      if (!progress) return;
      const jobStatus = String(progress.status || "")
        .trim()
        .toUpperCase();
      if (TERMINAL_JOB_STATUSES.has(jobStatus)) {
        const wasTerminal = terminalJobIdsRef.current.has(jobId);
        terminalJobIdsRef.current.add(jobId);
        if (!wasTerminal) void loadMeetings({ background: true });
      } else if (
        ACTIVE_MEETING_STATUSES.has(jobStatus) ||
        jobStatus === "PAUSED"
      ) {
        terminalJobIdsRef.current.delete(jobId);
      }
      setData((currentData) => ({
        ...currentData,
        content: currentData.content.map((meeting) =>
          mergeWorkspaceJobProgress(meeting, progress),
        ),
      }));
    };
    const unsubscribers = jobsToSubscribe.map(({ meetingId, jobId }) => {
      const syncSnapshot = async () => {
        try {
          const snapshot = await api.get(`/jobs/${jobId}/snapshot`);
          if (
            cancelled ||
            snapshot?.jobId !== jobId ||
            snapshot?.meetingId !== meetingId
          )
            return;
          applyProgress({
            meetingId,
            jobId,
            message: snapshot,
          });
        } catch {
          // A fresh snapshot is requested after the next successful reconnect.
        }
      };
      void syncSnapshot();
      return subscribeToJobProgress(
        jobId,
        (event) => {
          applyProgress({
            meetingId,
            jobId,
            message: event,
          });
        },
        (connected) => {
          if (connected) void syncSnapshot();
        },
      );
    });
    return () => {
      cancelled = true;
      unsubscribers.forEach((unsubscribe) => unsubscribe());
    };
  }, [activeJobsKey, loadMeetings, loading]);

  useEffect(() => {
    const refreshWhenVisible = () => {
      if (document.visibilityState !== "hidden")
        void loadMeetings({ background: true });
    };
    window.addEventListener("focus", refreshWhenVisible);
    return () => {
      window.removeEventListener("focus", refreshWhenVisible);
    };
  }, [loadMeetings]);

  useEffect(() => {
    const visibleIdSet = new Set(
      dateFilteredMeetings.map((meeting) => meeting.id),
    );
    setSelectedIds((currentIds) => {
      const nextIds = new Set(
        Array.from(currentIds).filter((id) => visibleIdSet.has(id)),
      );
      return nextIds.size === currentIds.size ? currentIds : nextIds;
    });
  }, [dateFilteredMeetings]);
  const handleSearchChange = (event) => {
    setKeyword(event.target.value);
    setPage(0);
    setSelectedIds(new Set());
  };
  const handleStatusChange = (event) => {
    setStatus(event.target.value);
    setPage(0);
    setSelectedIds(new Set());
  };
  const handleDateFilterChange = (event) => {
    setDateFilter(event.target.value);
    setPage(0);
    setSelectedIds(new Set());
  };
  const handleCustomStartDateChange = (event) => {
    setCustomStartDate(event.target.value);
    setPage(0);
    setSelectedIds(new Set());
  };
  const handleCustomEndDateChange = (event) => {
    setCustomEndDate(event.target.value);
    setPage(0);
    setSelectedIds(new Set());
  };

  const toggleMeeting = (meetingId) => {
    setSelectedIds((currentIds) => {
      const nextIds = new Set(currentIds);
      if (nextIds.has(meetingId)) nextIds.delete(meetingId);
      else nextIds.add(meetingId);
      return nextIds;
    });
  };

  const visibleIds = visibleMeetings.map((meeting) => meeting.id);
  const selectedMeetings = dateFilteredMeetings.filter((meeting) =>
    selectedIds.has(meeting.id),
  );
  const selectedCount = selectedMeetings.length;
  const someVisibleSelected = visibleIds.some((id) => selectedIds.has(id));
  const allVisibleSelected =
    visibleIds.length > 0 && visibleIds.every((id) => selectedIds.has(id));

  useEffect(() => {
    if (selectAllRef.current) {
      selectAllRef.current.indeterminate =
        someVisibleSelected && !allVisibleSelected;
    }
  }, [allVisibleSelected, someVisibleSelected]);

  const toggleAllVisible = () => {
    setSelectedIds((currentIds) => {
      const nextIds = new Set(currentIds);
      if (allVisibleSelected) visibleIds.forEach((id) => nextIds.delete(id));
      else visibleIds.forEach((id) => nextIds.add(id));
      return nextIds;
    });
  };

  const openCreateFolder = () => {
    setFolderName("");
    setFolderError("");
    setFolderDialog({
      mode: "create",
      folderId: null,
      parentId: currentFolderId,
    });
  };

  const openRenameFolder = (folder) => {
    setFolderName(folder.name);
    setFolderError("");
    setFolderDialog({ mode: "rename", folderId: folder.id });
  };

  const submitFolder = async (event) => {
    event.preventDefault();
    const name = folderName.trim();
    if (!name) {
      setFolderError("Vui lòng nhập tên thư mục.");
      return;
    }
    if (name.length > 100) {
      setFolderError("Tên thư mục tối đa 100 ký tự.");
      return;
    }
    setIsSavingFolder(true);
    setFolderError("");
    try {
      if (folderDialog.mode === "create") {
        const created = await createFolder(name, folderDialog.parentId);
        await loadFolders();
        setActionMessage(`Đã tạo thư mục “${created.name}”.`);
      } else {
        const updated = await renameFolderApi(folderDialog.folderId, name);
        await loadFolders();
        setActionMessage(`Đã đổi tên thư mục thành “${updated.name}”.`);
      }
      setFolderDialog(null);
    } catch (requestError) {
      setFolderError(
        requestError?.response?.data?.message ||
          requestError?.message ||
          "Không thể lưu thư mục. Vui lòng thử lại.",
      );
    } finally {
      setIsSavingFolder(false);
    }
  };

  const openMoveSelected = () => {
    setMoveTargetId("root");
    setExpandedMoveFolderIds(new Set());
    setMoveDialogOpen(true);
  };

  const folderPathLabel = (folderId) => {
    const path = [];
    let folder = folders.find((item) => item.id === folderId);
    while (folder) {
      path.unshift(folder.name);
      folder = folders.find((item) => item.id === folder.parentId);
    }
    return path.length ? `Thư mục gốc / ${path.join(" / ")}` : "Thư mục gốc";
  };

  const renderMoveTree = (parentId = null, depth = 0) =>
    folders
      .filter((folder) => (folder.parentId || null) === parentId)
      .sort((a, b) => a.name.localeCompare(b.name, "vi"))
      .map((folder) => {
        const children = folders.some((item) => item.parentId === folder.id);
        const expanded = expandedMoveFolderIds.has(folder.id);
        return (
          <div key={folder.id}>
            <div
              className="flex items-center gap-1"
              style={{ paddingLeft: `${depth * 16}px` }}
            >
              {children ? (
                <button
                  type="button"
                  aria-label={
                    expanded ? `Thu gọn ${folder.name}` : `Mở ${folder.name}`
                  }
                  onClick={() =>
                    setExpandedMoveFolderIds((current) => {
                      const next = new Set(current);
                      if (next.has(folder.id)) next.delete(folder.id);
                      else next.add(folder.id);
                      return next;
                    })
                  }
                  className="h-7 w-7 rounded text-slate-400 hover:bg-white/5"
                >
                  {expanded ? "▾" : "▸"}
                </button>
              ) : (
                <span className="w-7" />
              )}
              <button
                type="button"
                onClick={() => setMoveTargetId(folder.id)}
                className={`min-w-0 flex-1 truncate rounded px-2 py-1.5 text-left text-sm ${moveTargetId === folder.id ? "bg-blue-500/15 text-blue-200" : "text-slate-300 hover:bg-white/5"}`}
              >
                📁 {folder.name}
              </button>
            </div>
            {children && expanded && renderMoveTree(folder.id, depth + 1)}
          </div>
        );
      });

  const confirmMoveSelected = async () => {
    if (selectedIds.size === 0 || isMoving) return;
    setIsMoving(true);
    setError("");
    try {
      const folderId = moveTargetId === "root" ? null : moveTargetId;
      const result = await moveMeetingsToFolder(
        Array.from(selectedIds),
        folderId,
      );
      setMoveDialogOpen(false);
      setSelectedIds(new Set());
      setActionMessage(
        `Đã di chuyển ${result.movedCount} tệp${folderId ? " vào thư mục" : " về thư mục gốc"}.`,
      );
      await loadMeetings();
    } catch (requestError) {
      setError(
        requestError?.response?.data?.message ||
          requestError?.message ||
          "Không thể di chuyển các tệp đã chọn.",
      );
    } finally {
      setIsMoving(false);
    }
  };

  const openRename = (meeting) => {
    const currentName = meeting.fileName || meeting.title || "File cuộc họp";
    setRenameMeeting(meeting);
    setRenameBaseName(getBaseName(currentName));
    setRenameError("");
  };

  const handleRename = async () => {
    const nextBaseName = renameBaseName.trim();
    if (!renameMeeting) return;
    if (!nextBaseName) {
      setRenameError("Vui lòng nhập tên file.");
      return;
    }

    const currentName =
      renameMeeting.fileName || renameMeeting.title || "File cuộc họp";
    const nextName = `${nextBaseName}${getExtension(currentName)}`;
    setIsRenaming(true);
    setRenameError("");
    try {
      const updatedMeeting = await renameMeetingApi(renameMeeting.id, nextName);
      setData((currentData) => ({
        ...currentData,
        content: currentData.content.map((meeting) =>
          meeting.id === renameMeeting.id ? updatedMeeting : meeting,
        ),
      }));
      setRenameMeeting(null);
      setActionMessage(
        `Đã đổi tên tệp thành “${updatedMeeting.fileName || nextName}”.`,
      );
    } catch (requestError) {
      setRenameError(
        requestError?.message ||
          "Không thể cập nhật tên file. Vui lòng thử lại.",
      );
    } finally {
      setIsRenaming(false);
    }
  };

  const handleDownload = (meeting) => {
    handleDownloadSelected([meeting]);
  };

  const confirmStartProcessing = async () => {
    if (!processMeeting || isStartingProcess) return;
    setIsStartingProcess(true);
    setProcessError("");
    try {
      const job = await startMeetingProcessing(processMeeting.id);
      const jobStatus = String(job?.status || "QUEUED")
        .trim()
        .toUpperCase();
      if (job?.id) terminalJobIdsRef.current.delete(job.id);
      setData((currentData) => ({
        ...currentData,
        content: currentData.content.map((meeting) =>
          meeting.id === processMeeting.id
            ? {
                ...meeting,
                status: ACTIVE_MEETING_STATUSES.has(jobStatus)
                  ? jobStatus
                  : "PROCESSING",
                activeJobId: job?.id ?? meeting.activeJobId,
              }
            : meeting,
        ),
      }));
      setProcessMeeting(null);
    } catch (requestError) {
      setProcessError(
        requestError?.message || "Không thể bắt đầu xử lý cuộc họp.",
      );
    } finally {
      setIsStartingProcess(false);
    }
  };

  const runLifecycleAction = async (meeting, action, nextStatus) => {
    const jobId = meeting.activeJobId;
    if (!jobId || lifecycleActionInFlightRef.current) return;
    lifecycleActionInFlightRef.current = true;
    setLifecycleJobId(jobId);
    setActionMessage("");
    try {
      await action(jobId);
      setData((current) => ({
        ...current,
        content: current.content.map((item) =>
          item.id === meeting.id ? { ...item, status: nextStatus } : item,
        ),
      }));
      if (nextStatus === "RETRYING" || nextStatus === "QUEUED")
        terminalJobIdsRef.current.delete(jobId);
    } catch (actionError) {
      setActionMessage(
        actionError?.response?.data?.message ||
          "Không thể cập nhật trạng thái xử lý.",
      );
    } finally {
      lifecycleActionInFlightRef.current = false;
      setLifecycleJobId(null);
    }
  };

  const handleResume = (meeting) => {
    if (String(meeting.status || "").toUpperCase() !== "PAUSED") return;
    runLifecycleAction(meeting, resumeJob, "QUEUED");
  };

  const handleDownloadSelected = async (meetings = selectedMeetings) => {
    if (meetings.length === 0 || isDownloading) return;
    setIsDownloading(true);
    setActionMessage("");
    setError("");
    try {
      if (meetings.length === 1) {
        const meeting = meetings[0];
        const blob = await downloadMeeting(meeting.id);
        triggerBlobDownload(
          blob,
          meeting.fileName || meeting.title || "meeting-file",
        );
      } else {
        const blob = await downloadMeetings(
          meetings.map((meeting) => meeting.id),
        );
        triggerBlobDownload(blob, `smartrec-files-${formatZipTimestamp()}.zip`);
      }
    } catch (requestError) {
      setError(requestError?.message || "Không thể tải xuống file đã chọn.");
    } finally {
      setIsDownloading(false);
    }
  };

  const openShare = (meeting) => {
    setShareMeeting(meeting);
  };

  const openMeetingDetail = (meeting) => {
    navigate(`/meeting/${meeting.id}`, {
      state: { meeting, from: "/history" },
    });
  };

  const visibleBytes = dateFilteredMeetings.reduce(
    (total, meeting) => total + (Number(meeting.fileSizeBytes) || 0),
    0,
  );

  const handleDelete = async () => {
    if (!selectedMeeting) return;
    setIsDeleting(true);
    setError("");
    try {
      if (selectedMeeting.mediaFileId) {
        await softDeleteMediaFile(selectedMeeting.mediaFileId);
      } else {
        await deleteMeeting(selectedMeeting.id);
      }
      const deletedMeetingId = selectedMeeting.id;
      setSelectedMeeting(null);
      setSelectedIds((currentIds) => {
        const nextIds = new Set(currentIds);
        nextIds.delete(deletedMeetingId);
        return nextIds;
      });
      setData((currentData) => ({
        ...currentData,
        content: currentData.content.filter(
          (meeting) => meeting.id !== deletedMeetingId,
        ),
      }));
      setActionMessage("File đã được chuyển vào Thùng rác.");
    } catch (requestError) {
      setError(requestError?.message || "Không thể chuyển file vào Thùng rác.");
    } finally {
      setIsDeleting(false);
    }
  };

  const handleBulkDelete = async () => {
    if (selectedMeetings.length === 0) return;
    setIsBulkDeleting(true);
    setError("");
    try {
      for (const meeting of selectedMeetings) {
        if (meeting.mediaFileId) {
          await softDeleteMediaFile(meeting.mediaFileId);
        } else {
          await deleteMeeting(meeting.id);
        }
      }
      const deletedIds = new Set(selectedMeetings.map((meeting) => meeting.id));
      setBulkDeleteOpen(false);
      setSelectedIds(new Set());
      setData((currentData) => ({
        ...currentData,
        content: currentData.content.filter(
          (meeting) => !deletedIds.has(meeting.id),
        ),
      }));
      setActionMessage(
        `${selectedMeetings.length} file đã được chuyển vào Thùng rác.`,
      );
    } catch (requestError) {
      setError(
        requestError?.message ||
          "Không thể chuyển các file đã chọn vào Thùng rác.",
      );
    } finally {
      setIsBulkDeleting(false);
    }
  };

  return (
    <>
      <div className="history-page">
        <section className="history-folder-section overflow-hidden rounded-xl border border-white/5 bg-[#101624] px-3 py-2.5">
          <nav
            aria-label="Đường dẫn thư mục"
            className="flex min-w-0 flex-wrap items-center gap-1 text-[13px]"
          >
            <button
              type="button"
              onClick={() => {
                setCurrentFolderId(null);
                setPage(0);
                setSelectedIds(new Set());
              }}
              className={`rounded px-2 py-1 ${currentFolderId ? "text-blue-300 hover:bg-white/5" : "font-semibold text-white"}`}
            >
              Thư mục gốc
            </button>
            {folderPath.map((folder, index) => (
              <span key={folder.id} className="flex min-w-0 items-center gap-1">
                <span className="text-slate-600">/</span>
                <button
                  type="button"
                  onClick={() => {
                    setCurrentFolderId(folder.id);
                    setPage(0);
                    setSelectedIds(new Set());
                  }}
                  className={`max-w-48 truncate rounded px-2 py-1 ${index === folderPath.length - 1 ? "font-semibold text-white" : "text-blue-300 hover:bg-white/5"}`}
                >
                  {folder.name}
                </button>
              </span>
            ))}
          </nav>
          {folderLoading ? (
            <p className="px-2 py-2 text-xs text-slate-500">
              Đang tải thư mục...
            </p>
          ) : childFolders.length === 0 ? (
            <p className="px-2 py-2 text-xs text-slate-500">
              {currentFolderId
                ? "Thư mục này chưa có thư mục con."
                : "Chưa có thư mục. Tạo thư mục để sắp xếp các cuộc họp."}
            </p>
          ) : (
            <div className="mt-1 grid grid-cols-1 gap-2 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4">
              {childFolders.map((folder) => (
                <div
                  key={folder.id}
                  className="flex h-10 min-w-0 items-center gap-1 rounded-lg border border-white/5 bg-[#171d31] px-2.5 transition hover:border-white/10 hover:bg-[#1b2338]"
                >
                  <button
                    type="button"
                    onClick={() => {
                      setCurrentFolderId(folder.id);
                      setPage(0);
                      setSelectedIds(new Set());
                    }}
                    className="flex min-w-0 flex-1 items-center gap-2 text-left text-[13px] text-slate-200 hover:text-white"
                  >
                    <span
                      aria-hidden="true"
                      className="shrink-0 text-[16px] text-amber-300"
                    >
                      📁
                    </span>
                    <span className="truncate" title={folder.name}>
                      {folder.name}
                    </span>
                  </button>
                  <button
                    type="button"
                    title="Đổi tên thư mục"
                    aria-label={`Đổi tên thư mục ${folder.name}`}
                    onClick={() => openRenameFolder(folder)}
                    className="shrink-0 rounded p-1 text-slate-500 hover:bg-white/5 hover:text-blue-300"
                  >
                    <PencilIcon />
                  </button>
                </div>
              ))}
            </div>
          )}
        </section>
        <section className="history-stats-section grid gap-3 md:grid-cols-3">
          <div className="flex min-h-[104px] items-center gap-4 rounded-xl border border-white/5 bg-[#101624] px-4 py-3.5">
            <span className="flex h-9 w-9 items-center justify-center rounded-lg bg-blue-500/10 text-blue-400">
              ▰
            </span>
            <div>
              <p className="text-[11px] text-slate-500">Tổng số file</p>
              <strong className="mt-1 block text-xl text-white">
                {filteredTotalElements}
              </strong>
            </div>
            <span className="ml-auto self-start rounded bg-emerald-500/10 px-1.5 py-0.5 text-[9px] font-bold text-emerald-400">
              +9%
            </span>
          </div>
          <div className="flex min-h-[104px] items-center gap-4 rounded-xl border border-white/5 bg-[#101624] px-4 py-3.5">
            <span className="flex h-9 w-9 items-center justify-center rounded-lg bg-cyan-500/10 text-cyan-400">
              ▤
            </span>
            <div>
              <p className="text-[11px] text-slate-500">Dung lượng đã dùng</p>
              <strong className="mt-1 block text-xl text-white">
                {formatBytes(visibleBytes)}{" "}
                <span className="text-xs font-normal text-slate-500">
                  / 50GB
                </span>
              </strong>
            </div>
          </div>
          <div className="flex min-h-[104px] items-center gap-4 rounded-xl border border-white/5 bg-[#101624] px-4 py-3.5">
            <span className="flex h-9 w-9 items-center justify-center rounded-lg bg-indigo-500/10 text-indigo-400">
              ϟ
            </span>
            <div>
              <p className="text-[11px] text-slate-500">Đang xử lý AI</p>
              <strong className="mt-1 block text-xl text-white">
                {dateFilteredMeetings.filter(isMeetingActive).length}
              </strong>
              <span className="text-[10px] text-slate-600">
                trong kết quả lọc
              </span>
            </div>
            <span className="ml-auto self-start rounded bg-emerald-500/10 px-1.5 py-0.5 text-[9px] font-bold text-emerald-400">
              +
              {
                dateFilteredMeetings.filter(
                  (meeting) => meeting.status === MEETING_STATUS.FAILED,
                ).length
              }
            </span>
          </div>
        </section>
        <section className="history-table-panel rounded-xl border border-white/5 bg-[#101624] shadow-xl shadow-black/10">
          <div className="flex flex-col gap-3 border-b border-white/5 p-4 sm:flex-row sm:items-center sm:justify-between">
            <div className="relative w-full sm:max-w-[235px]">
              <SearchIcon className="pointer-events-none absolute left-3 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-slate-600" />
              <input
                value={keyword}
                onChange={handleSearchChange}
                placeholder="Tìm kiếm file..."
                className="w-full rounded-lg border border-slate-800 bg-[#171d31] py-2 pl-9 pr-3 text-xs text-white outline-none transition placeholder:text-slate-600 focus:border-blue-500/60"
              />
            </div>
            <div className="history-toolbar-actions flex flex-wrap items-center gap-2">
              {selectedCount > 0 && (
                <>
                  <button
                    type="button"
                    onClick={() => setBulkDeleteOpen(true)}
                    disabled={isBulkDeleting}
                    className="inline-flex items-center gap-1.5 rounded-lg border border-red-500/25 bg-red-500/10 px-2.5 py-2 text-[11px] font-semibold text-red-300 transition hover:bg-red-500/20 hover:text-white disabled:cursor-not-allowed disabled:opacity-50"
                  >
                    <TrashIcon />
                    Xoá ({selectedCount})
                  </button>
                  <button
                    type="button"
                    onClick={() => handleDownloadSelected()}
                    disabled={isDownloading}
                    className="inline-flex items-center gap-1.5 rounded-lg border border-slate-800 bg-[#171d31] px-2.5 py-2 text-[11px] font-semibold text-slate-300 transition hover:border-blue-500/50 hover:text-white disabled:cursor-not-allowed disabled:opacity-50"
                  >
                    <DownloadIcon />
                    {isDownloading
                      ? "Đang tải..."
                      : `Tải xuống (${selectedCount})`}
                  </button>
                </>
              )}
              <button
                type="button"
                onClick={() => navigate("/upload")}
                className="inline-flex items-center gap-1.5 rounded-lg border border-blue-500/20 bg-blue-500/10 px-3 py-2 text-[11px] font-semibold text-blue-400 transition hover:bg-blue-500/20 hover:text-white"
              >
                <svg
                  className="w-3.5 h-3.5"
                  fill="none"
                  stroke="currentColor"
                  viewBox="0 0 24 24"
                >
                  <path
                    strokeLinecap="round"
                    strokeLinejoin="round"
                    strokeWidth="2"
                    d="M7 16a4 4 0 01-.88-7.903A5 5 0 1115.9 6L16 6a5 5 0 011 9.9M15 13l-3-3m0 0l-3 3m3-3v12"
                  />
                </svg>
                Tải lên file
              </button>
              <button
                type="button"
                onClick={openCreateFolder}
                className="inline-flex items-center gap-1.5 rounded-lg border border-slate-800 bg-[#171d31] px-2.5 py-2 text-[11px] font-medium text-slate-300 transition hover:border-blue-500/50 hover:text-white"
              >
                <FolderPlusIcon />
                Tạo thư mục
              </button>
              <button
                type="button"
                disabled={selectedIds.size === 0}
                onClick={openMoveSelected}
                className="inline-flex items-center gap-1.5 rounded-lg border border-slate-800 bg-[#171d31] px-2.5 py-2 text-[11px] font-medium text-slate-300 transition hover:border-blue-500/50 hover:text-white disabled:cursor-not-allowed disabled:opacity-40"
              >
                <MoveIcon />
                Di chuyển{selectedIds.size > 0 && ` (${selectedIds.size})`}
              </button>
              <FilterIcon className="h-3.5 w-3.5 text-slate-600" />
              <select
                value={status}
                onChange={handleStatusChange}
                aria-label="Lọc theo trạng thái"
                className="rounded-lg border border-slate-800 bg-[#171d31] px-2.5 py-2 text-[11px] text-slate-400 outline-none focus:border-blue-500/60"
              >
                <option value="">Tất cả trạng thái</option>
                {Object.entries(MEETING_STATUS_CONFIG).map(
                  ([value, config]) => (
                    <option key={value} value={value}>
                      {config.label}
                    </option>
                  ),
                )}
              </select>
              <select
                value={dateFilter}
                onChange={handleDateFilterChange}
                aria-label="Lọc theo thời gian"
                className="rounded-lg border border-slate-800 bg-[#171d31] px-2.5 py-2 text-[11px] text-slate-400 outline-none focus:border-blue-500/60"
              >
                <option value="all">Tất cả thời gian</option>
                <option value="today">Hôm nay</option>
                <option value="last7">7 ngày gần nhất</option>
                <option value="last30">30 ngày gần nhất</option>
                <option value="custom">Tùy chọn khoảng ngày</option>
              </select>
              {dateFilter === "custom" && (
                <div className="flex flex-wrap items-center gap-2">
                  <label className="sr-only" htmlFor="history-date-start">
                    Từ ngày
                  </label>
                  <input
                    id="history-date-start"
                    type="date"
                    value={customStartDate}
                    min={dateInputLimits.min}
                    max={customEndDate || dateInputLimits.max}
                    onChange={handleCustomStartDateChange}
                    aria-label="Ngày bắt đầu"
                    className="min-w-0 rounded-lg border border-slate-800 bg-[#171d31] px-2 py-2 text-[11px] text-slate-300 outline-none focus:border-blue-500/60"
                  />
                  <span className="text-[11px] text-slate-600">đến</span>
                  <label className="sr-only" htmlFor="history-date-end">
                    Đến ngày
                  </label>
                  <input
                    id="history-date-end"
                    type="date"
                    value={customEndDate}
                    min={customStartDate || dateInputLimits.min}
                    max={dateInputLimits.max}
                    onChange={handleCustomEndDateChange}
                    aria-label="Ngày kết thúc"
                    className="min-w-0 rounded-lg border border-slate-800 bg-[#171d31] px-2 py-2 text-[11px] text-slate-300 outline-none focus:border-blue-500/60"
                  />
                </div>
              )}
              <button
                type="button"
                title="Tải lại"
                onClick={() => loadMeetings()}
                className="rounded-lg border border-slate-800 p-2 text-slate-500 transition hover:border-slate-600 hover:text-white"
              >
                <RefreshIcon className="h-3.5 w-3.5" />
              </button>
            </div>
          </div>
          {dateFilter === "custom" && dateRange.error && (
            <p className="px-4 pb-3 text-xs text-amber-300" role="status">
              {dateRange.error}
            </p>
          )}
          {actionMessage && (
            <div className="mx-4 mb-3 flex items-center justify-between rounded-lg border border-blue-500/20 bg-blue-500/10 px-3 py-2 text-xs text-blue-200">
              <span>{actionMessage}</span>
              <button
                type="button"
                onClick={() => setActionMessage("")}
                className="ml-3 text-blue-300 hover:text-white"
                aria-label="Đóng thông báo"
              >
                ×
              </button>
            </div>
          )}
          {error && (
            <div className="mx-4 mt-4 rounded-xl border border-red-500/20 bg-red-500/10 px-4 py-3 text-sm text-red-300">
              {error}
            </div>
          )}
          <div className="overflow-x-auto">
            <table className="w-full min-w-[1040px] table-fixed text-left text-sm">
              <thead className="border-y border-white/5 bg-white/[0.015] text-[10px] uppercase tracking-wide text-slate-600">
                <tr>
                  <th className="w-12 px-4 py-3">
                    <input
                      ref={selectAllRef}
                      type="checkbox"
                      checked={allVisibleSelected}
                      onChange={toggleAllVisible}
                      aria-label="Chọn tất cả tệp trên trang"
                      className="h-3.5 w-3.5 rounded border-slate-700 bg-slate-900 accent-blue-500"
                    />
                  </th>
                  <th className="px-5 py-3 font-medium">File</th>
                  <th className="w-28 px-5 py-3 font-medium">Kích thước</th>
                  <th className="w-64 px-5 py-3 font-medium">Ngày tải lên</th>
                  <th className="w-36 px-5 py-3 font-medium">Trạng thái</th>
                  <th className="w-44 px-5 py-3 text-right font-medium">
                    Hành động
                  </th>
                </tr>
              </thead>
              <tbody className="divide-y divide-white/5">
                {loading
                  ? Array.from({ length: 5 }, (_, index) => (
                      <tr key={index}>
                        <td colSpan="6" className="px-5 py-5">
                          <div className="h-4 animate-pulse rounded bg-slate-800" />
                        </td>
                      </tr>
                    ))
                  : visibleMeetings.map((meeting) => {
                      const fileName = meeting.fileName || meeting.title;
                      const displayFile = splitDisplayFileName(fileName);

                      return (
                        <tr
                          key={meeting.id}
                          onClick={() => openMeetingDetail(meeting)}
                          className="cursor-pointer transition hover:bg-blue-500/[0.03]"
                        >
                          <td className="px-4 py-3">
                            <input
                              type="checkbox"
                              checked={selectedIds.has(meeting.id)}
                              onClick={(event) => event.stopPropagation()}
                              onChange={() => toggleMeeting(meeting.id)}
                              aria-label={`Chọn ${displayFile.name}`}
                              className="h-3.5 w-3.5 rounded border-slate-700 bg-slate-900 accent-blue-500"
                            />
                          </td>
                          <td className="max-w-0 px-4 py-3 font-medium text-slate-200">
                            <div className="flex min-w-0 items-center gap-2.5">
                              <span className="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-blue-500/10 text-blue-400">
                                ▰
                              </span>
                              <div className="min-w-0 flex-1">
                                <div
                                  className="flex min-w-0 items-center"
                                  title={displayFile.name}
                                >
                                  <span className="min-w-0 truncate">
                                    {displayFile.baseName}
                                  </span>
                                  {displayFile.extension && (
                                    <span className="shrink-0 text-slate-400">
                                      {displayFile.extension}
                                    </span>
                                  )}
                                </div>
                                <div className="mt-0.5 truncate font-mono text-[10px] text-slate-600">
                                  {shortId(meeting.mediaFileId)}
                                </div>
                              </div>
                            </div>
                          </td>
                          <td className="whitespace-nowrap px-4 py-3 text-slate-500">
                            {meeting.fileSizeBytes
                              ? `${(meeting.fileSizeBytes / 1024 / 1024).toFixed(1)} MB`
                              : "--"}
                          </td>
                          <td className="truncate whitespace-nowrap px-5 py-3 text-slate-500">
                            {formatDate(meeting.createdAt)}
                          </td>
                          <td className="px-4 py-3">
                            <div className="flex flex-col items-start gap-1">
                              <MeetingStatusBadge status={meeting.status} />
                              {meeting.progressPercent != null &&
                                Number.isFinite(
                                  Number(meeting.progressPercent),
                                ) && (
                                  <span className="text-[10px] text-slate-500">
                                    {meeting.currentStage
                                      ? `${meeting.currentStage} · `
                                      : "Tiến độ · "}
                                    {Math.max(
                                      0,
                                      Math.min(
                                        100,
                                        Number(meeting.progressPercent),
                                      ),
                                    )}
                                    %
                                  </span>
                                )}
                            </div>
                          </td>
                          <td className="px-4 py-3">
                            <div className="flex justify-end gap-1">
                              <button
                                type="button"
                                title="Xem"
                                aria-label="Xem cuộc họp"
                                onClick={(event) => {
                                  event.stopPropagation();
                                  openMeetingDetail(meeting);
                                }}
                                className="rounded p-1.5 text-slate-600 transition hover:bg-white/5 hover:text-slate-200"
                              >
                                <EyeIcon />
                              </button>
                              <button
                                type="button"
                                title="Tải xuống"
                                aria-label="Tải xuống cuộc họp"
                                onClick={(event) => {
                                  event.stopPropagation();
                                  handleDownload(meeting);
                                }}
                                className="rounded p-1.5 text-slate-600 transition hover:bg-white/5 hover:text-slate-200"
                              >
                                <DownloadIcon />
                              </button>
                              {ACTIVE_MEETING_STATUSES.has(
                                String(meeting.status).toUpperCase(),
                              ) &&
                                ![
                                  "PAUSE_REQUESTED",
                                  "CANCEL_REQUESTED",
                                ].includes(
                                  String(meeting.status).toUpperCase(),
                                ) && (
                                  <>
                                    <button
                                      type="button"
                                      title="Tạm dừng xử lý"
                                      aria-label="Tạm dừng xử lý"
                                      disabled={
                                        lifecycleJobId === meeting.activeJobId
                                      }
                                      onClick={(event) => {
                                        event.stopPropagation();
                                        void runLifecycleAction(
                                          meeting,
                                          pauseJob,
                                          "PAUSE_REQUESTED",
                                        );
                                      }}
                                      className="rounded p-1.5 text-slate-600 transition hover:bg-white/5 hover:text-slate-200 disabled:cursor-not-allowed disabled:opacity-30"
                                    >
                                      <PauseIcon className="h-4 w-4" />
                                    </button>
                                    <button
                                      type="button"
                                      title="Hủy xử lý"
                                      aria-label="Hủy xử lý"
                                      disabled={
                                        lifecycleJobId === meeting.activeJobId
                                      }
                                      onClick={(event) => {
                                        event.stopPropagation();
                                        void runLifecycleAction(
                                          meeting,
                                          cancelJob,
                                          "CANCEL_REQUESTED",
                                        );
                                      }}
                                      className="rounded p-1.5 text-slate-600 transition hover:bg-white/5 hover:text-slate-200 disabled:cursor-not-allowed disabled:opacity-30"
                                    >
                                      <span
                                        aria-hidden="true"
                                        className="block h-4 w-4 text-center text-base leading-4"
                                      >
                                        ×
                                      </span>
                                    </button>
                                  </>
                                )}
                              {meeting.status === "PAUSE_REQUESTED" && (
                                <>
                                  <button
                                    type="button"
                                    title="Đang tạm dừng"
                                    aria-label="Tiếp tục xử lý (đang tạm dừng)"
                                    disabled
                                    className="rounded p-1.5 text-slate-600 transition hover:bg-white/5 hover:text-slate-200 disabled:cursor-not-allowed disabled:opacity-30"
                                  >
                                    <PlayIcon className="h-4 w-4" />
                                  </button>
                                  <button
                                    type="button"
                                    title="Hủy xử lý"
                                    aria-label="Hủy xử lý"
                                    disabled={
                                      lifecycleJobId === meeting.activeJobId
                                    }
                                    onClick={(event) => {
                                      event.stopPropagation();
                                      void runLifecycleAction(
                                        meeting,
                                        cancelJob,
                                        "CANCEL_REQUESTED",
                                      );
                                    }}
                                    className="rounded p-1.5 text-slate-600 transition hover:bg-white/5 hover:text-slate-200 disabled:cursor-not-allowed disabled:opacity-30"
                                  >
                                    <span
                                      aria-hidden="true"
                                      className="block h-4 w-4 text-center text-base leading-4"
                                    >
                                      ×
                                    </span>
                                  </button>
                                </>
                              )}
                              {meeting.status === "CANCEL_REQUESTED" && (
                                <button
                                  type="button"
                                  title="Đang hủy"
                                  aria-label="Đang hủy xử lý"
                                  disabled
                                  className="rounded p-1.5 text-slate-600 transition hover:bg-white/5 hover:text-slate-200 disabled:cursor-not-allowed disabled:opacity-30"
                                >
                                  <span
                                    aria-hidden="true"
                                    className="block h-4 w-4 text-center text-base leading-4"
                                  >
                                    ×
                                  </span>
                                </button>
                              )}
                              {meeting.status === "PAUSED" && (
                                <>
                                  <button
                                    type="button"
                                    title="Tiếp tục xử lý"
                                    aria-label="Tiếp tục xử lý"
                                    disabled={
                                      !meeting.activeJobId ||
                                      lifecycleJobId === meeting.activeJobId
                                    }
                                    onClick={(event) => {
                                      event.stopPropagation();
                                      void handleResume(meeting);
                                    }}
                                    className="rounded p-1.5 text-slate-600 transition hover:bg-white/5 hover:text-slate-200 disabled:cursor-not-allowed disabled:opacity-30"
                                  >
                                    <PlayIcon className="h-4 w-4" />
                                  </button>
                                  <button
                                    type="button"
                                    title="Hủy xử lý"
                                    aria-label="Hủy xử lý"
                                    disabled={
                                      lifecycleJobId === meeting.activeJobId
                                    }
                                    onClick={(event) => {
                                      event.stopPropagation();
                                      void runLifecycleAction(
                                        meeting,
                                        cancelJob,
                                        "CANCEL_REQUESTED",
                                      );
                                    }}
                                    className="rounded p-1.5 text-slate-600 transition hover:bg-white/5 hover:text-slate-200 disabled:cursor-not-allowed disabled:opacity-30"
                                  >
                                    <span
                                      aria-hidden="true"
                                      className="block h-4 w-4 text-center text-base leading-4"
                                    >
                                      ×
                                    </span>
                                  </button>
                                </>
                              )}
                              {["FAILED", "DLQ", "CANCELLED"].includes(
                                String(meeting.status).toUpperCase(),
                              ) && (
                                <button
                                  type="button"
                                  title="Thử xử lý lại"
                                  aria-label="Thử xử lý lại"
                                  disabled={
                                    lifecycleJobId === meeting.activeJobId
                                  }
                                  onClick={(event) => {
                                    event.stopPropagation();
                                    void runLifecycleAction(
                                      meeting,
                                      retryJob,
                                      "RETRYING",
                                    );
                                  }}
                                  className="rounded p-1.5 text-slate-600 transition hover:bg-blue-500/10 hover:text-blue-300 disabled:cursor-not-allowed disabled:opacity-30"
                                >
                                  <RefreshIcon />
                                </button>
                              )}
                              {String(meeting.status).toUpperCase() ===
                                "COMPLETED" && (
                                <button
                                  type="button"
                                  title="Chia sẻ"
                                  aria-label="Chia sẻ cuộc họp"
                                  onClick={(event) => {
                                    event.stopPropagation();
                                    openShare(meeting);
                                  }}
                                  className="rounded p-1.5 text-slate-600 transition hover:bg-white/5 hover:text-slate-200"
                                >
                                  <ShareIcon />
                                </button>
                              )}
                              {[
                                "COMPLETED",
                                "FAILED",
                                "DLQ",
                                "CANCELLED",
                                "UNPROCESSED",
                              ].includes(
                                String(meeting.status).toUpperCase(),
                              ) && (
                                <button
                                  type="button"
                                  title="Xóa file"
                                  aria-label="Xóa file"
                                  onClick={(event) => {
                                    event.stopPropagation();
                                    setSelectedMeeting(meeting);
                                  }}
                                  className="rounded p-1.5 text-slate-600 transition hover:bg-red-500/10 hover:text-red-300"
                                >
                                  <TrashIcon />
                                </button>
                              )}
                              <button
                                type="button"
                                title="Đổi tên tệp"
                                aria-label="Đổi tên tệp"
                                onClick={(event) => {
                                  event.stopPropagation();
                                  openRename(meeting);
                                }}
                                className="rounded p-1.5 text-slate-600 transition hover:bg-blue-500/10 hover:text-blue-300"
                              >
                                <PencilIcon />
                              </button>
                              {meeting.status === "UNPROCESSED" && (
                                <button
                                  type="button"
                                  title={
                                    meeting.status === "UNPROCESSED"
                                      ? "Xử lý AI"
                                      : "Chỉ khả dụng khi chưa xử lý"
                                  }
                                  aria-label="Xử lý AI"
                                  disabled={isStartingProcess}
                                  onClick={(event) => {
                                    event.stopPropagation();
                                    setProcessError("");
                                    setProcessMeeting(meeting);
                                  }}
                                  className="rounded p-1.5 text-slate-600 transition hover:bg-emerald-500/10 hover:text-emerald-300 disabled:cursor-not-allowed disabled:opacity-30"
                                >
                                  <PlayIcon />
                                </button>
                              )}
                            </div>
                          </td>
                        </tr>
                      );
                    })}
                {!loading && visibleMeetings.length === 0 && (
                  <tr>
                    <td
                      colSpan="6"
                      className="px-5 py-16 text-center text-sm text-slate-500"
                    >
                      {dateFilter === "custom" && dateRange.error
                        ? "Chọn khoảng ngày hợp lệ để xem cuộc họp."
                        : "Không tìm thấy cuộc họp phù hợp."}
                    </td>
                  </tr>
                )}
              </tbody>
            </table>
          </div>
          <div className="history-pagination">
            <Pagination
              currentPage={currentPage}
              totalPages={filteredTotalPages}
              totalElements={filteredTotalElements}
              pageSize={PAGE_SIZE}
              itemLabel="cuộc họp"
              loading={loading}
              onPageChange={setPage}
            />
          </div>
        </section>
      </div>
      {selectedMeeting && (
        <Suspense fallback={null}>
          <DeleteMeetingModal
            open={Boolean(selectedMeeting)}
            title={selectedMeeting?.fileName || selectedMeeting?.title}
            message="File sẽ được chuyển vào Thùng rác và tự động xoá vĩnh viễn sau 30 ngày."
            description="Bạn có thể khôi phục file trong trang Thùng rác trước khi hết hạn."
            loading={isDeleting}
            onClose={() => setSelectedMeeting(null)}
            onConfirm={handleDelete}
          />
        </Suspense>
      )}
      {bulkDeleteOpen && (
        <Suspense fallback={null}>
          <DeleteMeetingModal
            open={bulkDeleteOpen}
            title={`${selectedCount} file đã chọn`}
            message={`${selectedCount} file đã chọn sẽ được chuyển vào Thùng rác và tự động xoá vĩnh viễn sau 30 ngày.`}
            description="Bạn có thể khôi phục các file này trong trang Thùng rác trước khi hết hạn."
            loading={isBulkDeleting}
            onClose={() => setBulkDeleteOpen(false)}
            onConfirm={handleBulkDelete}
          />
        </Suspense>
      )}
      {infoMeeting && (
        <div
          className="fixed inset-0 z-50 flex items-center justify-center bg-slate-950/70 p-4 backdrop-blur-sm"
          role="presentation"
          onMouseDown={(event) =>
            event.target === event.currentTarget && setInfoMeeting(null)
          }
        >
          <div
            className="w-full max-w-lg rounded-2xl border border-white/10 bg-[#101624] p-6 shadow-2xl shadow-black/50"
            role="dialog"
            aria-modal="true"
            aria-labelledby="meeting-info-title"
          >
            <div className="flex items-start justify-between gap-4">
              <div>
                <p className="text-xs uppercase tracking-wide text-slate-500">
                  Thông tin lưu trong CSDL
                </p>
                <h2
                  id="meeting-info-title"
                  className="mt-1 break-words text-lg font-bold text-white"
                >
                  {infoMeeting.fileName || infoMeeting.title || "File cuộc họp"}
                </h2>
              </div>
              <button
                type="button"
                onClick={() => setInfoMeeting(null)}
                className="text-xl leading-none text-slate-500 hover:text-white"
                aria-label="Đóng"
              >
                ×
              </button>
            </div>
            <dl className="mt-5 grid gap-3 text-sm sm:grid-cols-2">
              <div>
                <dt className="text-xs text-slate-500">Meeting ID</dt>
                <dd className="mt-1 break-all font-mono text-slate-200">
                  {infoMeeting.id || "--"}
                </dd>
              </div>
              <div>
                <dt className="text-xs text-slate-500">Media file ID</dt>
                <dd className="mt-1 break-all font-mono text-slate-200">
                  {infoMeeting.mediaFileId || "--"}
                </dd>
              </div>
              <div>
                <dt className="text-xs text-slate-500">Trạng thái</dt>
                <dd className="mt-1">
                  <MeetingStatusBadge status={infoMeeting.status} />
                </dd>
              </div>
              <div>
                <dt className="text-xs text-slate-500">MIME type</dt>
                <dd className="mt-1 text-slate-200">
                  {infoMeeting.mimeType || "--"}
                </dd>
              </div>
              <div>
                <dt className="text-xs text-slate-500">Dung lượng</dt>
                <dd className="mt-1 text-slate-200">
                  {formatBytes(Number(infoMeeting.fileSizeBytes) || 0)}
                </dd>
              </div>
              <div>
                <dt className="text-xs text-slate-500">Thời lượng</dt>
                <dd className="mt-1 text-slate-200">
                  {infoMeeting.durationSeconds
                    ? `${infoMeeting.durationSeconds}s`
                    : "--"}
                </dd>
              </div>
              <div>
                <dt className="text-xs text-slate-500">Ngày tạo</dt>
                <dd className="mt-1 text-slate-200">
                  {formatDate(infoMeeting.createdAt)}
                </dd>
              </div>
              <div>
                <dt className="text-xs text-slate-500">Cập nhật</dt>
                <dd className="mt-1 text-slate-200">
                  {formatDate(infoMeeting.updatedAt)}
                </dd>
              </div>
            </dl>
            <div className="mt-6 flex justify-end">
              <button
                type="button"
                onClick={() => setInfoMeeting(null)}
                className="rounded-lg bg-blue-500 px-4 py-2 text-sm font-semibold text-white hover:bg-blue-400"
              >
                Đóng
              </button>
            </div>
          </div>
        </div>
      )}
      {shareMeeting && (
        <Suspense fallback={null}>
          <ShareMeetingModal
            meeting={shareMeeting}
            onClose={() => setShareMeeting(null)}
          />
        </Suspense>
      )}
      {renameMeeting && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-slate-950/70 p-4 backdrop-blur-sm">
          <div
            className="w-full max-w-md rounded-2xl border border-white/10 bg-[#101624] p-6 shadow-2xl shadow-black/50"
            role="dialog"
            aria-modal="true"
            aria-labelledby="rename-meeting-title"
          >
            <h2
              id="rename-meeting-title"
              className="text-lg font-bold text-white"
            >
              Đổi tên tệp
            </h2>
            <p className="mt-1 text-xs text-slate-500">
              Phần mở rộng tệp được giữ nguyên để tránh làm hỏng file.
            </p>
            <div className="mt-5 flex items-center rounded-lg border border-slate-700 bg-[#171d31] focus-within:border-blue-500/60">
              <input
                autoFocus
                value={renameBaseName}
                onChange={(event) => setRenameBaseName(event.target.value)}
                onKeyDown={(event) => event.key === "Enter" && handleRename()}
                className="min-w-0 flex-1 bg-transparent px-3 py-2.5 text-sm text-white outline-none"
                aria-label="Tên mới của tệp"
              />
              <span className="border-l border-slate-700 px-3 py-2.5 text-sm text-slate-500">
                {getExtension(
                  renameMeeting.fileName || renameMeeting.title || "",
                )}
              </span>
            </div>
            <div className="mt-6 flex justify-end gap-2">
              <button
                type="button"
                onClick={() => {
                  if (!isRenaming) {
                    setRenameMeeting(null);
                    setRenameError("");
                  }
                }}
                disabled={isRenaming}
                className="rounded-lg border border-slate-700 px-4 py-2 text-sm font-semibold text-slate-300 transition hover:border-slate-500"
              >
                Hủy
              </button>
              <button
                type="button"
                disabled={!renameBaseName.trim() || isRenaming}
                onClick={handleRename}
                className="rounded-lg bg-blue-500 px-4 py-2 text-sm font-semibold text-white transition hover:bg-blue-400 disabled:cursor-not-allowed disabled:opacity-50"
              >
                {isRenaming ? "Đang lưu..." : "Lưu tên"}
              </button>
            </div>
            {renameError && (
              <p className="mt-3 text-xs text-red-300" role="alert">
                {renameError}
              </p>
            )}
          </div>
        </div>
      )}
      {folderDialog && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-slate-950/70 p-4 backdrop-blur-sm">
          <form
            onSubmit={submitFolder}
            className="w-full max-w-md rounded-2xl border border-white/10 bg-[#101624] p-6 shadow-2xl shadow-black/50"
            role="dialog"
            aria-modal="true"
            aria-labelledby="folder-dialog-title"
          >
            <h2
              id="folder-dialog-title"
              className="text-lg font-bold text-white"
            >
              {folderDialog.mode === "create"
                ? "Tạo thư mục"
                : "Đổi tên thư mục"}
            </h2>
            <p className="mt-1 text-xs text-slate-500">
              Tên tối đa 100 ký tự. Tên không được trùng trong cùng thư mục.
            </p>
            {folderDialog.mode === "create" && (
              <p className="mt-1 text-xs text-slate-400">
                Vị trí:{" "}
                {folderDialog.parentId
                  ? folderPathLabel(folderDialog.parentId)
                  : "Thư mục gốc"}
              </p>
            )}
            <input
              autoFocus
              value={folderName}
              maxLength={100}
              onChange={(event) => setFolderName(event.target.value)}
              placeholder="Tên thư mục"
              aria-label="Tên thư mục"
              className="mt-5 w-full rounded-lg border border-slate-700 bg-[#171d31] px-3 py-2.5 text-sm text-white outline-none focus:border-blue-500/60"
            />
            {folderError && (
              <p role="alert" className="mt-3 text-xs text-red-300">
                {folderError}
              </p>
            )}
            <div className="mt-6 flex justify-end gap-2">
              <button
                type="button"
                disabled={isSavingFolder}
                onClick={() => setFolderDialog(null)}
                className="rounded-lg border border-slate-700 px-4 py-2 text-sm font-semibold text-slate-300 hover:border-slate-500 disabled:opacity-50"
              >
                Hủy
              </button>
              <button
                type="submit"
                disabled={isSavingFolder}
                className="rounded-lg bg-blue-500 px-4 py-2 text-sm font-semibold text-white hover:bg-blue-400 disabled:opacity-50"
              >
                {isSavingFolder
                  ? "Đang lưu..."
                  : folderDialog.mode === "create"
                    ? "Tạo"
                    : "Lưu"}
              </button>
            </div>
          </form>
        </div>
      )}
      {moveDialogOpen && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-slate-950/70 p-4 backdrop-blur-sm">
          <div
            className="w-full max-w-md rounded-2xl border border-white/10 bg-[#101624] p-6 shadow-2xl shadow-black/50"
            role="dialog"
            aria-modal="true"
            aria-labelledby="move-meetings-title"
          >
            <h2
              id="move-meetings-title"
              className="text-lg font-bold text-white"
            >
              Di chuyển {selectedIds.size} tệp
            </h2>
            <p className="mt-1 text-xs text-slate-500">
              Chọn thư mục đích hoặc đưa tệp về thư mục gốc.
            </p>
            <div className="mt-4 max-h-72 overflow-y-auto rounded-lg border border-slate-700 bg-[#171d31] p-2">
              <button
                type="button"
                onClick={() => setMoveTargetId("root")}
                className={`mb-1 w-full rounded px-2 py-1.5 text-left text-sm ${moveTargetId === "root" ? "bg-blue-500/15 text-blue-200" : "text-slate-300 hover:bg-white/5"}`}
              >
                ⌂ Thư mục gốc
              </button>
              {renderMoveTree()}
            </div>
            <p className="mt-2 truncate text-xs text-slate-400">
              Đích:{" "}
              {moveTargetId === "root"
                ? "Thư mục gốc"
                : folderPathLabel(moveTargetId)}
            </p>
            <div className="mt-6 flex justify-end gap-2">
              <button
                type="button"
                disabled={isMoving}
                onClick={() => setMoveDialogOpen(false)}
                className="rounded-lg border border-slate-700 px-4 py-2 text-sm font-semibold text-slate-300 hover:border-slate-500 disabled:opacity-50"
              >
                Hủy
              </button>
              <button
                type="button"
                disabled={isMoving || selectedIds.size === 0}
                onClick={confirmMoveSelected}
                className="rounded-lg bg-blue-500 px-4 py-2 text-sm font-semibold text-white hover:bg-blue-400 disabled:opacity-50"
              >
                {isMoving ? "Đang di chuyển..." : "Xác nhận"}
              </button>
            </div>
          </div>
        </div>
      )}
      {processMeeting && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-slate-950/70 p-4 backdrop-blur-sm">
          <div
            className="w-full max-w-md rounded-2xl border border-white/10 bg-[#101624] p-6 shadow-2xl shadow-black/50"
            role="dialog"
            aria-modal="true"
            aria-labelledby="process-meeting-title"
          >
            <h2
              id="process-meeting-title"
              className="text-lg font-bold text-white"
            >
              Xử lý cuộc họp
            </h2>
            <p className="mt-2 text-sm text-slate-300">
              Bạn muốn xử lý cuộc họp này bây giờ?
            </p>
            {processError && (
              <p role="alert" className="mt-3 text-sm text-red-300">
                {processError}
              </p>
            )}
            <div className="mt-6 flex justify-end gap-2">
              <button
                type="button"
                disabled={isStartingProcess}
                onClick={() => {
                  setProcessMeeting(null);
                  setProcessError("");
                }}
                className="rounded-lg border border-slate-700 px-4 py-2 text-sm font-semibold text-slate-300 hover:border-slate-500 disabled:opacity-50"
              >
                Để sau
              </button>
              <button
                type="button"
                disabled={isStartingProcess}
                onClick={confirmStartProcessing}
                className="rounded-lg bg-blue-500 px-4 py-2 text-sm font-semibold text-white hover:bg-blue-400 disabled:opacity-50"
              >
                {isStartingProcess ? "Đang bắt đầu…" : "Xử lý"}
              </button>
            </div>
          </div>
        </div>
      )}
    </>
  );
}
