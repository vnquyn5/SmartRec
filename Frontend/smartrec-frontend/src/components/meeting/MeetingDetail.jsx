import React, { useCallback, useMemo, useRef } from 'react';
import MeetingTabs from './MeetingTabs';
import TranscriptPanel from './TranscriptPanel';
import MeetingSearchBar from './MeetingSearchBar';
import {
  formatTranscriptTime,
  mapTranscriptResults,
  seekMediaToSeconds,
  seekMediaWithoutPlayback,
} from './transcriptData';

export default function MeetingDetail({
  meeting,
  jobId,
  jobStatus,
  progressPercent,
  currentStage,
  fileType = 'video',
  mediaRef: suppliedMediaRef,
  speakers = [],
  onSaveSpeakers,
  onSaveSummary,
  onSaveTranscriptCorrection,
  onTranscriptDraftChange,
  onSummaryDraftChange,
  onSaveTasks,
  onTasksDraftChange,
  aiStatus = 'processing',
  jobLoading,
  aiError,
  onRetry,
  onPause,
  onResume,
  onCancel,
  lifecycleAction,
  onStartProcessing,
  startingProcess,
  retrying,
  speakerError,
  speakerLoading,
  reviewRefreshWarning = "",
  results,
  resultsLoading,
  resultsError
}) {
  const localMediaRef = useRef(null);
  const mediaRef = suppliedMediaRef || localMediaRef;
  const transcriptPanelRef = useRef(null);
  const seekToSegment = useCallback((startTime) => {
    seekMediaToSeconds(mediaRef.current, startTime);
  }, []);
  const seekToEvidence = useCallback((startTime) => {
    seekMediaWithoutPlayback(mediaRef.current, startTime);
  }, []);
  const navigateToEvidence = useCallback((transcriptId) => {
    transcriptPanelRef.current?.navigateToEvidence(transcriptId);
  }, []);

  const searchTranscripts = useMemo(
    () => mapTranscriptResults(results || { transcripts: [] }).map((segment) => ({
      id: segment.id,
      text: segment.text,
      speakerName: segment.speaker,
      timeStart: formatTranscriptTime(segment.startTimeMs),
      seconds: segment.startTimeMs / 1000,
    })),
    [results],
  );
  const searchTasks = useMemo(() => {
    const transcriptById = new Map(searchTranscripts.map((item) => [String(item.id), item]));
    return (results?.actionItems || []).filter((task) => task.reviewDisposition !== 'EXCLUDED').flatMap((task) => {
      const transcript = transcriptById.get(String(task.sourceTranscriptId));
      if (!transcript) return [];
      return [{
        id: task.id,
        content: task.title,
        assignee: task.assigneeName || '',
        timestamp: transcript.timeStart,
        seconds: transcript.seconds,
      }];
    });
  }, [results, searchTranscripts]);

  return (
    <div className="w-full min-w-0 flex-1 min-h-0 flex flex-col gap-3">
      {reviewRefreshWarning && (
        <p role="status" className="rounded-lg border border-amber-500/30 bg-amber-950/20 px-3 py-2 text-xs text-amber-200">
          {reviewRefreshWarning}
        </p>
      )}
      <div className="w-full flex items-center justify-between gap-4 shrink-0">
        <MeetingSearchBar
          transcripts={searchTranscripts}
          tasks={searchTasks}
          slides={[]}
          onSeek={seekToSegment}
          className="max-w-2xl"
        />
      </div>

      <div className="meeting-detail-columns grid w-full min-w-0 flex-1 min-h-0 grid-cols-1 gap-4 xl:grid-cols-[0.9fr_1.1fr] xl:overflow-hidden">
        <div className="w-full min-w-0 min-h-[520px] xl:min-h-0 xl:h-full flex flex-col overflow-hidden">
          <TranscriptPanel
            ref={transcriptPanelRef}
            meetingId={meeting?.id}
            jobId={jobId}
            jobStatus={jobStatus || aiStatus}
            mediaRef={mediaRef}
            onSeek={seekToSegment}
            onEvidenceSeek={seekToEvidence}
            results={results}
            resultsLoading={resultsLoading}
            resultsError={resultsError}
            onSaveTranscriptCorrection={onSaveTranscriptCorrection}
            onTranscriptDraftChange={onTranscriptDraftChange}
          />
        </div>

        <div className="w-full min-w-0 min-h-[520px] xl:min-h-0 xl:h-full flex flex-col overflow-hidden">
          <MeetingTabs
            fileType={fileType}
            meetingId={meeting?.id}
            enableReviewHistory
            speakers={speakers}
            mediaRef={mediaRef}
            onSeekSegment={seekToSegment}
            onEvidenceClick={navigateToEvidence}
            onSaveSpeakers={onSaveSpeakers}
            onSaveSummary={onSaveSummary}
            onSummaryDraftChange={onSummaryDraftChange}
            onSaveTasks={onSaveTasks}
            onTasksDraftChange={onTasksDraftChange}
            aiStatus={aiStatus}
            progressPercent={progressPercent}
            currentStage={currentStage}
            jobLoading={jobLoading}
            speakerError={speakerError}
            speakerLoading={speakerLoading}
            results={results}
            resultsLoading={resultsLoading}
            resultsError={resultsError}
            aiError={aiError}
            onRetry={onRetry}
            onPause={onPause}
            onResume={onResume}
            onCancel={onCancel}
            lifecycleAction={lifecycleAction}
            onStartProcessing={onStartProcessing}
            startingProcess={startingProcess}
            retrying={retrying}
          />
        </div>
      </div>
    </div>
  );
}
