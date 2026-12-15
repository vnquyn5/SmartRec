package com.example.smartrec.model.dto;

import java.time.Instant;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import com.example.smartrec.enums.JobStatus;
import com.fasterxml.jackson.databind.JsonNode;

public record MeetingResultsResponse(
        UUID meetingId,
        UUID jobId,
        JobStatus jobStatus,
        List<TranscriptResult> transcripts,
        SummaryResult summary,
        List<ActionItemResult> actionItems,
        String llmStatus,
        String llmFailureCode,
        Boolean llmFallbackUsed,
        String llmProvider,
        PersistedResultInventory resultInventory,
        JobConfigurationPins configurationPins,
        List<StageOutcome> stageOutcomes,
        List<ProviderOutcome> providerOutcomes) {

    public record PersistedResultInventory(
            boolean summaryPresent,
            int transcriptCount,
            int actionItemCount) {}

    public record JobConfigurationPins(
            String promptVersion,
            String modelConfigVersion,
            String modelIdentifier) {}

    /** Persisted Backend pipeline stages only; this is not a claim about AI sub-stages. */
    public record StageOutcome(
            String stage,
            String status,
            Integer retryCount,
            String errorCode,
            Instant startedAt,
            Instant completedAt) {}

    /** Persisted provider metadata; prompt bodies, tokens, and raw error messages are excluded. */
    public record ProviderOutcome(
            String taskType,
            String provider,
            String modelName,
            String modelVersion,
            String promptVersion,
            String modelConfigVersion,
            String status,
            String errorCode,
            Boolean fallbackUsed) {}

    public record TranscriptResult(
            UUID id,
            UUID speakerId,
            String speakerLabel,
            String attributionStatus,
            Long startTimeMs,
            Long endTimeMs,
            String textContent,
            BigDecimal confidenceScore,
            UUID meetingId,
            UUID jobId,
            String originalAiText,
            boolean humanCorrected) {
        public TranscriptResult(UUID id, UUID speakerId, String speakerLabel, String attributionStatus,
                Long startTimeMs, Long endTimeMs, String textContent, BigDecimal confidenceScore,
                UUID meetingId, UUID jobId) {
            this(id, speakerId, speakerLabel, attributionStatus, startTimeMs, endTimeMs, textContent,
                    confidenceScore, meetingId, jobId, null, false);
        }
    }

    public record SummaryResult(String executiveSummary, JsonNode details) {}

    public record ActionItemResult(
            UUID id,
            String title,
            String assigneeName,
            UUID assigneeSpeakerId,
            String assignmentProvenance,
            String status,
            Instant dueDate,
            String deadlineRaw,
            UUID sourceTranscriptId,
            List<String> sourceRefs,
            String reviewDisposition,
            boolean createdByReview) {
        public ActionItemResult(UUID id, String title, String assigneeName, UUID assigneeSpeakerId,
                String assignmentProvenance, String status, Instant dueDate, String deadlineRaw,
                UUID sourceTranscriptId, List<String> sourceRefs) {
            this(id, title, assigneeName, assigneeSpeakerId, assignmentProvenance, status, dueDate,
                    deadlineRaw, sourceTranscriptId, sourceRefs, "INCLUDED", false);
        }
    }
}
