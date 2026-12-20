import React, { forwardRef, useCallback, useEffect, useImperativeHandle, useMemo, useRef, useState } from 'react';
import {
  appendTranscriptEditHistory,
  loadTranscriptEditHistory,
} from '../../services/meetingReviewService';
import {
  filterTranscriptSegments,
  formatTranscriptTime,
  findActiveTranscriptSegment,
  isTranscriptScrollKey,
  mapTranscriptResults,
  scrollTranscriptRowNearTop,
  shouldAutoScrollTranscriptSegment,
  subscribeTranscriptMedia,
} from './transcriptData';

const ACTIVE = new Set(['PENDING', 'QUEUED', 'RUNNING', 'PROCESSING', 'RETRYING', 'PAUSE_REQUESTED', 'CANCEL_REQUESTED']);

const TranscriptPanel = forwardRef(function TranscriptPanel({ meetingId, jobId, jobStatus, mediaRef, onSeek, onEvidenceSeek, results, resultsLoading = false, resultsError = '', onSaveTranscriptCorrection, onTranscriptDraftChange }, ref) {
  const [searchTerm, setSearchTerm] = useState('');
  const [selectedSpeaker, setSelectedSpeaker] = useState('All');
  const segments = useMemo(() => mapTranscriptResults(results || { transcripts: [] }), [results]);
  const loading = resultsLoading;
  const error = resultsError;
  const [copyFeedback, setCopyFeedback] = useState('');
  const [activeSegmentId, setActiveSegmentId] = useState(null);
  const [evidenceNavigationVersion, setEvidenceNavigationVersion] = useState(0);
  const [isPlaying, setIsPlaying] = useState(false);
  const [autoFollow, setAutoFollow] = useState(true);
  const [transcriptDrafts, setTranscriptDrafts] = useState({});
  const [transcriptSaveErrors, setTranscriptSaveErrors] = useState({});
  const [savingTranscriptId, setSavingTranscriptId] = useState(null);
  const [originalOpen, setOriginalOpen] = useState({});
  const [historyOpen, setHistoryOpen] = useState({});
  const [transcriptHistory, setTranscriptHistory] = useState(() => loadTranscriptEditHistory(meetingId));
  const [pendingRestore, setPendingRestore] = useState(null); // { segment, targetText, label }
  const scrollContainerRef = useRef(null);
  const segmentNodesRef = useRef(new Map());
  const lastAutoScrolledSegmentIdRef = useRef(null);
  const isPlayingRef = useRef(false);
  const status = String(jobStatus || '').toUpperCase();
  const effectiveStatus = status;
  const canEditTranscript = typeof onSaveTranscriptCorrection === 'function'
    && ['COMPLETED', 'SUCCESS', 'SUCCEEDED'].includes(status);

  const dirtyTranscriptIds = useMemo(() => segments
    .filter((segment) => Object.hasOwn(transcriptDrafts, String(segment.id))
      && transcriptDrafts[String(segment.id)] !== segment.text)
    .map((segment) => segment.id), [segments, transcriptDrafts]);

  useEffect(() => {
    onTranscriptDraftChange?.(dirtyTranscriptIds.length > 0);
  }, [dirtyTranscriptIds, onTranscriptDraftChange]);

  useEffect(() => {
    setTranscriptDrafts({});
    setTranscriptSaveErrors({});
    setPendingRestore(null);
    setTranscriptHistory(loadTranscriptEditHistory(meetingId));
    setOriginalOpen({});
  }, [meetingId, jobId]);

  useEffect(() => {
    setTranscriptDrafts((current) => {
      const next = { ...current };
      const segmentById = new Map(segments.map((segment) => [String(segment.id), segment]));
      Object.entries(next).forEach(([id, value]) => {
        if (segmentById.get(id)?.text === value) delete next[id];
      });
      return next;
    });
  }, [segments]);

  useEffect(() => {
    setActiveSegmentId(null);
    lastAutoScrolledSegmentIdRef.current = null;
  }, [meetingId, jobId]);

  const updateActiveSegment = useCallback((nextId) => {
    setActiveSegmentId((currentId) => currentId === nextId ? currentId : nextId);
  }, []);
  const updatePlaying = useCallback((nextPlaying) => {
    const playing = Boolean(nextPlaying);
    if (playing && !isPlayingRef.current) setAutoFollow(true);
    isPlayingRef.current = playing;
    setIsPlaying((current) => current === playing ? current : playing);
  }, []);

  useEffect(() => {
    if (!segments.length || !mediaRef?.current) {
      setActiveSegmentId(null);
      isPlayingRef.current = false;
      setIsPlaying(false);
      return undefined;
    }
    return subscribeTranscriptMedia(mediaRef.current, segments, updateActiveSegment, updatePlaying);
  }, [mediaRef, segments, updateActiveSegment, updatePlaying]);

  const speakers = useMemo(() => {
    const byId = new Map();
    segments.forEach((segment) => {
      if (segment.speakerFilterKey != null && !byId.has(segment.speakerFilterKey)) {
        byId.set(segment.speakerFilterKey, segment.speaker);
      }
    });
    return [...byId.entries()].map(([id, name]) => ({ id, name }));
  }, [segments]);
  const filtered = useMemo(
    () => filterTranscriptSegments(segments, searchTerm, selectedSpeaker),
    [segments, searchTerm, selectedSpeaker],
  );

  useEffect(() => {
    if (!isPlaying || activeSegmentId == null) return;
    if (!filtered.some((segment) => segment.id === activeSegmentId)) {
      setSearchTerm('');
      setSelectedSpeaker('All');
    }
  }, [activeSegmentId, filtered, isPlaying]);

  const scrollActiveSegmentIntoView = useCallback((segmentId = activeSegmentId) => {
    const container = scrollContainerRef.current;
    if (segmentId == null) return;
    const row = segmentNodesRef.current.get(segmentId);
    if (!container || !row) {
      lastAutoScrolledSegmentIdRef.current = null;
      return;
    }
    if (!shouldAutoScrollTranscriptSegment(lastAutoScrolledSegmentIdRef, segmentId)) return;
    const prefersReducedMotion = window.matchMedia?.('(prefers-reduced-motion: reduce)')?.matches === true;
    scrollTranscriptRowNearTop(container, row, prefersReducedMotion ? 'auto' : 'smooth');
  }, [activeSegmentId]);

  useEffect(() => {
    if (autoFollow && activeSegmentId != null) scrollActiveSegmentIntoView();
  }, [activeSegmentId, autoFollow, filtered, evidenceNavigationVersion, scrollActiveSegmentIntoView]);

  useImperativeHandle(ref, () => ({
    navigateToEvidence(transcriptId) {
      const segment = segments.find((item) => String(item.id) === String(transcriptId));
      if (!segment) return false;
      lastAutoScrolledSegmentIdRef.current = null;
      setSearchTerm('');
      setSelectedSpeaker('All');
      setAutoFollow(true);
      updateActiveSegment(segment.id);
      setEvidenceNavigationVersion((version) => version + 1);
      onEvidenceSeek?.(segment.startTimeMs / 1000);
      return true;
    },
  }), [segments, onEvidenceSeek, updateActiveSegment]);

  const suspendAutoFollow = () => {
    if (isPlayingRef.current) return;
    lastAutoScrolledSegmentIdRef.current = null;
    setAutoFollow(false);
  };

  const handleAutoFollowToggle = () => {
    if (isPlayingRef.current) return;
    const resume = !autoFollow;
    setAutoFollow(resume);
    if (!resume) return;
    lastAutoScrolledSegmentIdRef.current = null;
    const media = mediaRef?.current;
    const currentId = media
      ? findActiveTranscriptSegment(segments, media.currentTime)
      : activeSegmentId;
    if (currentId != null) {
      updateActiveSegment(currentId);
      scrollActiveSegmentIntoView(currentId);
    }
  };

  const handleSegmentClick = (segment) => {
    lastAutoScrolledSegmentIdRef.current = null;
    setAutoFollow(true);
    updateActiveSegment(segment.id);
    scrollActiveSegmentIntoView(segment.id);
    onSeek?.(segment.startTimeMs / 1000);
  };

  const handleCopyAll = async () => {
    const fullText = segments
      .map((segment) => `[${formatTranscriptTime(segment.startTimeMs)}] ${segment.speaker}:\n${segment.text}`)
      .join('\n\n');
    try {
      await navigator.clipboard.writeText(fullText);
      setCopyFeedback('Copied');
    } catch {
      setCopyFeedback('Copy unavailable');
    }
    window.setTimeout(() => setCopyFeedback(''), 2000);
  };

  const saveTranscriptCorrection = async (segment) => {
    const id = String(segment.id);
    const textContent = String(transcriptDrafts[id] ?? segment.text).trim();
    if (!textContent || textContent === segment.text || savingTranscriptId) return;
    setSavingTranscriptId(id);
    setTranscriptSaveErrors((current) => ({ ...current, [id]: '' }));
    try {
      await onSaveTranscriptCorrection([{ id: segment.id, textContent }]);
      setTranscriptHistory(
        appendTranscriptEditHistory(meetingId, id, {
          previousText: segment.text,
          nextText: textContent,
          action: 'EDIT',
        }),
      );
      setTranscriptDrafts((current) => {
        const next = { ...current };
        delete next[id];
        return next;
      });
    } catch (saveError) {
      setTranscriptSaveErrors((current) => ({
        ...current,
        [id]: saveError?.message || 'Không thể lưu chỉnh sửa transcript lên Backend.',
      }));
    } finally {
      setSavingTranscriptId(null);
    }
  };

  const confirmRestoreTranscript = async () => {
    if (!pendingRestore || savingTranscriptId) return;
    const { segment, targetText } = pendingRestore;
    const id = String(segment.id);
    const cleanText = String(targetText || '').trim();
    if (!cleanText || cleanText === segment.text) {
      setPendingRestore(null);
      return;
    }
    setSavingTranscriptId(id);
    setTranscriptSaveErrors((current) => ({ ...current, [id]: '' }));
    try {
      await onSaveTranscriptCorrection([{ id: segment.id, textContent: cleanText }]);
      setTranscriptHistory(
        appendTranscriptEditHistory(meetingId, id, {
          previousText: segment.text,
          nextText: cleanText,
          action: 'RESTORE',
        }),
      );
      setPendingRestore(null);
    } catch (saveError) {
      setTranscriptSaveErrors((current) => ({
        ...current,
        [id]: saveError?.message || 'Không thể khôi phục phiên bản transcript.',
      }));
    } finally {
      setSavingTranscriptId(null);
    }
  };

  return (
    <section aria-label="Transcript" className="w-full min-h-[240px] xl:min-h-0 xl:flex-1 xl:h-auto bg-[#090f1d] border border-[#1b2640] rounded-2xl flex flex-col overflow-hidden shadow-xl">
      <div className="px-5 py-3.5 border-b border-[#18233c] flex items-center justify-between gap-3">
        <h2 className="text-xs font-bold text-slate-300 tracking-wider uppercase">TRANSCRIPT</h2>
        <div className="flex items-center gap-2">
          <button
            type="button"
            onClick={handleAutoFollowToggle}
            aria-pressed={autoFollow || isPlaying}
            aria-label={isPlaying ? 'Auto-follow đang bật khi media phát' : `Auto-follow ${autoFollow ? 'On' : 'Off'}`}
            title={isPlaying ? 'Transcript sẽ theo đoạn đang phát' : undefined}
            disabled={isPlaying}
            className="px-2.5 py-1 bg-[#141d33] text-slate-300 border border-[#233357] rounded-lg text-[11px] font-medium hover:text-white focus-visible:outline focus-visible:outline-2 focus-visible:outline-[#38bdf8] disabled:cursor-default disabled:text-sky-300"
          >
            Auto-follow {autoFollow || isPlaying ? 'On' : 'Off'}
          </button>
          <button
            type="button"
            onClick={handleCopyAll}
            disabled={!segments.length}
            className="px-3 py-1 bg-[#141d33] text-slate-300 border border-[#233357] rounded-lg text-xs font-medium disabled:opacity-40 focus-visible:outline focus-visible:outline-2 focus-visible:outline-[#38bdf8]"
          >
            {copyFeedback || 'Copy All'}
          </button>
        </div>
      </div>
      <div className="px-4 py-2.5 border-b border-[#141e33] bg-[#0c1324] flex gap-2">
        <input
          aria-label="Search transcript"
          type="search"
          value={searchTerm}
          onChange={(event) => setSearchTerm(event.target.value)}
          placeholder="Search transcript..."
          className="flex-1 bg-[#11192e] border border-[#223152] rounded-xl px-3 py-1.5 text-xs text-slate-200 focus-visible:outline focus-visible:outline-2 focus-visible:outline-[#38bdf8]"
        />
        <select
          aria-label="Filter speaker"
          value={selectedSpeaker}
          onChange={(event) => setSelectedSpeaker(event.target.value)}
          className="bg-[#11192e] border border-[#223152] rounded-xl px-2.5 py-1.5 text-xs text-slate-300 max-w-[160px] focus-visible:outline focus-visible:outline-2 focus-visible:outline-[#38bdf8]"
        >
          <option value="All">All Speakers</option>
          {speakers.map((speaker) => <option key={speaker.id} value={speaker.id}>{speaker.name}</option>)}
        </select>
      </div>
      <div
        ref={scrollContainerRef}
        onWheel={suspendAutoFollow}
        onTouchStart={suspendAutoFollow}
        onPointerDown={suspendAutoFollow}
        onMouseDown={suspendAutoFollow}
        onKeyDown={(event) => { if (isTranscriptScrollKey(event)) suspendAutoFollow(); }}
        role="region"
        aria-label="Transcript segments"
        tabIndex={0}
        className="flex-1 min-h-0 overflow-y-auto p-4 space-y-3 overscroll-contain focus-visible:outline focus-visible:outline-2 focus-visible:outline-inset focus-visible:outline-[#38bdf8]"
      >
        {loading && <p role="status" className="text-sm text-slate-400 text-center py-8">Đang tải transcript…</p>}
        {!loading && error && <p role="alert" className="text-sm text-amber-200 text-center py-8">{error}</p>}
        {!loading && !error && !jobId && <p className="text-sm text-slate-400 text-center py-8">Cuộc họp chưa có Job xử lý.</p>}
        {!loading && !error && jobId && ACTIVE.has(effectiveStatus) && segments.length === 0 && <p role="status" className="text-sm text-slate-400 text-center py-8">Đang xử lý. Transcript sẽ tự cập nhật khi có kết quả.</p>}
        {!loading && !error && jobId && !ACTIVE.has(effectiveStatus) && segments.length === 0 && <p className="text-sm text-slate-400 text-center py-8">Job đã hoàn tất nhưng không có transcript.</p>}
        {!loading && !error && filtered.length === 0 && segments.length > 0 && <p className="text-sm text-slate-400 text-center py-8">Không có câu thoại khớp bộ lọc.</p>}
        {filtered.map((segment) => {
          const isActive = activeSegmentId === segment.id;
          const timestamp = formatTranscriptTime(segment.startTimeMs);
          return (
            <article
              key={segment.id}
              ref={(node) => {
                if (node) segmentNodesRef.current.set(segment.id, node);
                else segmentNodesRef.current.delete(segment.id);
              }}
              className={`w-full text-left p-3 rounded-xl border transition ${
                isActive
                  ? 'bg-[#101b33] border-[#2563eb] shadow-md'
                  : 'hover:bg-[#0e162a] border-transparent'
              }`}
            >
              <button type="button" onClick={() => handleSegmentClick(segment)}
                aria-current={isActive ? 'true' : undefined}
                aria-label={`Seek to ${timestamp}. ${segment.speaker}: ${segment.text}`}
                className="flex w-full items-center gap-2 mb-1.5 text-left focus-visible:outline focus-visible:outline-2 focus-visible:outline-[#38bdf8]">
                <span className="font-mono font-semibold text-[#38bdf8] text-[11px]">{timestamp}</span>
                <span className="font-bold text-slate-200 text-xs">{segment.speaker}</span>
                {segment.attributionStatus === 'CROSS_SPEAKER_BOUNDARY' && (
                  <span className="rounded border border-amber-400/40 px-1.5 py-0.5 text-[9px] font-semibold text-amber-200"
                    title="Đoạn transcript đi qua ranh giới speaker; chưa thể gán một người nói duy nhất.">
                    CROSS_SPEAKER_BOUNDARY
                  </span>
                )}
                {segment.attributionStatus === 'UNRESOLVED' && (
                  <span className="rounded border border-slate-500/40 px-1.5 py-0.5 text-[9px] text-slate-300">
                    Attribution unavailable
                  </span>
                )}
                {segment.humanCorrected ? (
                  <span className="rounded border border-emerald-500/40 bg-emerald-950/40 px-1.5 py-0.5 text-[9px] font-semibold text-emerald-300">
                    Người dùng đã sửa
                  </span>
                ) : (
                  <span className="rounded border border-slate-600/50 bg-slate-800/60 px-1.5 py-0.5 text-[9px] font-medium text-slate-300">
                    Bản gốc AI
                  </span>
                )}
                {isActive && isPlaying && <span className="text-[10px] font-semibold text-sky-300">▶ Đang phát</span>}
                {isActive && !isPlaying && <span className="text-[10px] font-semibold text-sky-300">Đang chọn</span>}
              </button>
              {canEditTranscript && Object.hasOwn(transcriptDrafts, String(segment.id)) ? (
                <textarea
                  value={transcriptDrafts[String(segment.id)]}
                  onChange={(event) => setTranscriptDrafts((current) => ({
                    ...current, [String(segment.id)]: event.target.value,
                  }))}
                  rows={3}
                  aria-label={`Chỉnh sửa transcript ${timestamp}`}
                  className="w-full rounded-lg border border-[#31517e] bg-[#080e1d] p-2 text-xs leading-relaxed text-slate-200 focus:outline-none focus:border-[#38bdf8]"
                />
              ) : (
                <p className="whitespace-pre-wrap text-slate-300 text-[12px] leading-relaxed pl-1">{segment.text}</p>
              )}
              <div className="mt-2 flex flex-wrap items-center justify-between gap-2 pl-1">
                <span className="text-[10px] text-slate-500">
                  {segment.confidenceScore == null
                    ? 'Transcription confidence unavailable'
                    : `${segment.humanCorrected ? 'Original AI calibrated confidence' : 'Calibrated transcription confidence'}: ${segment.confidenceScore}`}
                  {segment.humanCorrected ? ' · Human corrected' : ''}
                </span>
                <div className="flex items-center gap-2">
                  {segment.humanCorrected && segment.originalAiText != null && (
                    <button type="button" onClick={() => setOriginalOpen((current) => ({
                      ...current, [String(segment.id)]: !current[String(segment.id)],
                    }))} className="text-[10px] text-sky-300 hover:text-white">
                      {originalOpen[String(segment.id)] ? 'Ẩn bản gốc AI' : 'Xem bản gốc AI'}
                    </button>
                  )}
                  {canEditTranscript && segment.humanCorrected && segment.originalAiText != null && segment.originalAiText !== segment.text && (
                    <button
                      type="button"
                      onClick={() => setPendingRestore({
                        segment,
                        targetText: segment.originalAiText,
                        label: 'Bản gốc AI',
                      })}
                      disabled={savingTranscriptId === String(segment.id)}
                      className="text-[10px] text-amber-300 hover:text-amber-200 disabled:opacity-50"
                    >
                      Khôi phục bản gốc AI
                    </button>
                  )}
                  {Array.isArray(transcriptHistory[String(segment.id)]) && transcriptHistory[String(segment.id)].length > 0 && (
                    <button
                      type="button"
                      onClick={() => setHistoryOpen((current) => ({
                        ...current, [String(segment.id)]: !current[String(segment.id)],
                      }))}
                      className="text-[10px] text-violet-300 hover:text-white"
                    >
                      {historyOpen[String(segment.id)]
                        ? 'Ẩn lịch sử sửa'
                        : `Lịch sử sửa (${transcriptHistory[String(segment.id)].length})`}
                    </button>
                  )}
                  {canEditTranscript && !Object.hasOwn(transcriptDrafts, String(segment.id)) && (
                    <button type="button" onClick={() => setTranscriptDrafts((current) => ({
                      ...current, [String(segment.id)]: segment.text,
                    }))} className="text-[10px] text-sky-300 hover:text-white">Sửa transcript</button>
                  )}
                  {canEditTranscript && Object.hasOwn(transcriptDrafts, String(segment.id)) && (
                    <>
                      <button type="button" onClick={() => setTranscriptDrafts((current) => {
                        const next = { ...current }; delete next[String(segment.id)]; return next;
                      })} disabled={savingTranscriptId === String(segment.id)} className="text-[10px] text-slate-400 hover:text-white">Hủy</button>
                      <button type="button" onClick={() => saveTranscriptCorrection(segment)}
                        disabled={savingTranscriptId === String(segment.id)
                          || !String(transcriptDrafts[String(segment.id)] || '').trim()
                          || transcriptDrafts[String(segment.id)] === segment.text}
                        className="rounded bg-blue-600 px-2 py-1 text-[10px] font-semibold text-white disabled:opacity-50">
                        {savingTranscriptId === String(segment.id) ? 'Đang lưu…' : 'Lưu chỉnh sửa'}
                      </button>
                    </>
                  )}
                </div>
              </div>
              {originalOpen[String(segment.id)] && (
                <p className="mt-2 rounded border border-[#263653] bg-[#080e1d] p-2 text-[11px] text-slate-400">
                  Bản gốc AI: {segment.originalAiText}
                </p>
              )}
              {historyOpen[String(segment.id)] && Array.isArray(transcriptHistory[String(segment.id)]) && (
                <div className="mt-2 space-y-1.5 rounded border border-[#263653] bg-[#080e1d] p-2.5 text-[11px]">
                  <div className="text-[10px] font-semibold uppercase tracking-wider text-violet-300">
                    Các phiên bản trước đó (Audit Log được giữ nguyên)
                  </div>
                  {transcriptHistory[String(segment.id)].map((ver) => (
                    <div key={ver.versionId} className="flex items-start justify-between gap-2 border-t border-[#18233c] pt-1.5">
                      <div className="min-w-0 flex-1">
                        <span className="text-[10px] text-slate-500">
                          {ver.action === 'RESTORE' ? 'Trước khi khôi phục' : 'Trước khi sửa'} · {new Date(ver.savedAt).toLocaleString()}
                        </span>
                        <p className="mt-0.5 text-slate-300 whitespace-pre-wrap">{ver.previousText}</p>
                      </div>
                      {canEditTranscript && ver.previousText && ver.previousText !== segment.text && (
                        <button
                          type="button"
                          onClick={() => setPendingRestore({
                            segment,
                            targetText: ver.previousText,
                            label: `phiên bản lúc ${new Date(ver.savedAt).toLocaleTimeString()}`,
                          })}
                          className="shrink-0 rounded border border-amber-500/40 bg-amber-950/30 px-2 py-0.5 text-[10px] font-semibold text-amber-200 hover:bg-amber-900/40"
                        >
                          Khôi phục
                        </button>
                      )}
                    </div>
                  ))}
                </div>
              )}
              {pendingRestore && String(pendingRestore.segment.id) === String(segment.id) && (
                <div
                  role="alertdialog"
                  aria-label="Xác nhận khôi phục transcript"
                  className="mt-2 rounded-lg border border-amber-500/40 bg-amber-950/30 p-2.5 text-[11px] text-amber-100"
                >
                  <p className="font-semibold">
                    Xác nhận khôi phục đoạn transcript này về {pendingRestore.label}?
                  </p>
                  <p className="mt-1 text-[10px] text-amber-200/80">
                    Thao tác này sẽ lưu nội dung mới lên Backend và ghi nhận thêm một mục trong Audit Log (không xóa lịch sử kiểm toán cũ).
                  </p>
                  <div className="mt-2 flex items-center gap-2">
                    <button
                      type="button"
                      onClick={confirmRestoreTranscript}
                      disabled={savingTranscriptId === String(segment.id)}
                      className="rounded bg-amber-500 px-2.5 py-1 text-[10px] font-semibold text-slate-950 hover:bg-amber-400 disabled:opacity-50"
                    >
                      {savingTranscriptId === String(segment.id) ? 'Đang khôi phục…' : 'Xác nhận khôi phục'}
                    </button>
                    <button
                      type="button"
                      onClick={() => setPendingRestore(null)}
                      disabled={savingTranscriptId === String(segment.id)}
                      className="rounded border border-slate-600 px-2.5 py-1 text-[10px] text-slate-300 hover:text-white"
                    >
                      Hủy
                    </button>
                  </div>
                </div>
              )}
              {transcriptSaveErrors[String(segment.id)] && (
                <p role="alert" className="mt-2 text-[11px] text-rose-300">{transcriptSaveErrors[String(segment.id)]}</p>
              )}
            </article>
          );
        })}
      </div>
    </section>
  );
});

export default TranscriptPanel;
