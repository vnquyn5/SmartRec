package com.example.smartrec.model.dto;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;

public final class InternalLLMContracts {
    public static final String VERSION = "smartrec.local-llm.v1";
    public static final String SUMMARY_SCHEMA_VERSION = "smartrec.ai.meeting-summary.v1";

    private InternalLLMContracts() {}

    public record ContextEvidence(
            String sourceType,
            UUID sourceId,
            UUID speakerId,
            Long startTimeMs,
            Long endTimeMs,
            String text) {}

    public record PrepareRequest(
            String contractVersion,
            UUID requestId,
            UUID jobId,
            UUID meetingId,
            String taskType,
            List<ContextEvidence> evidence,
            String promptVersion,
            String modelConfigVersion,
            String modelIdentifier,
            String promptIdentifier,
            String promptTemplate,
            Map<String, String> promptVariables,
            String promptSchemaVersion) {
        public PrepareRequest(
                String contractVersion, UUID requestId, UUID jobId, UUID meetingId, String taskType,
                List<ContextEvidence> evidence) {
            this(contractVersion, requestId, jobId, meetingId, taskType, evidence,
                    null, null, null, null, null, null, null);
        }

        public PrepareRequest(
                String contractVersion, UUID requestId, UUID jobId, UUID meetingId, String taskType,
                List<ContextEvidence> evidence, String promptVersion, String modelConfigVersion,
                String modelIdentifier) {
            this(contractVersion, requestId, jobId, meetingId, taskType, evidence, promptVersion,
                    modelConfigVersion, modelIdentifier, null, null, null, null);
        }
    }

    public record PrepareResponse(
            String contractVersion,
            UUID requestId,
            UUID jobId,
            UUID meetingId,
            String taskType,
            String systemPrompt,
            String fallbackSystemPrompt,
            String prompt,
            List<String> allowedSourceRefs,
            String schemaVersion,
            String promptVersion,
            String modelConfigVersion,
            String modelIdentifier) {}

    public record GenerateRequest(
            String contractVersion,
            UUID requestId,
            UUID jobId,
            UUID meetingId,
            String taskType,
            String systemPrompt,
            String prompt,
            List<String> allowedSourceRefs,
            List<ContextEvidence> evidence,
            double temperature,
            int maxTokens,
            String promptVersion,
            String modelConfigVersion,
            String modelIdentifier) {
        public GenerateRequest(
                String contractVersion, UUID requestId, UUID jobId, UUID meetingId, String taskType,
                String systemPrompt, String prompt, List<String> allowedSourceRefs,
                List<ContextEvidence> evidence, double temperature, int maxTokens) {
            this(contractVersion, requestId, jobId, meetingId, taskType, systemPrompt, prompt,
                    allowedSourceRefs, evidence, temperature, maxTokens, null, null, null);
        }
    }

    public record TokenMetadata(
            Long inputTokens,
            Long outputTokens,
            Long totalTokens,
            String source) {}

    public record GenerateResponse(
            String contractVersion,
            UUID requestId,
            UUID jobId,
            UUID meetingId,
            String taskType,
            String provider,
            String modelIdentifier,
            String status,
            JsonNode result,
            TokenMetadata tokenMetadata,
            Long processingTimeMs,
            String promptVersion,
            String modelConfigVersion,
            JsonNode explainability) {
        public GenerateResponse(String contractVersion, UUID requestId, UUID jobId, UUID meetingId,
                String taskType, String provider, String modelIdentifier, String status, JsonNode result,
                TokenMetadata tokenMetadata, Long processingTimeMs, String promptVersion,
                String modelConfigVersion) {
            this(contractVersion, requestId, jobId, meetingId, taskType, provider, modelIdentifier,
                    status, result, tokenMetadata, processingTimeMs, promptVersion, modelConfigVersion, null);
        }
    }

    public record ValidateRequest(
            String contractVersion,
            UUID requestId,
            UUID jobId,
            UUID meetingId,
            String taskType,
            String rawOutput,
            List<String> allowedSourceRefs,
            List<ContextEvidence> evidence,
            String promptVersion) {}

    public record ValidateResponse(
            String contractVersion,
            UUID requestId,
            UUID jobId,
            UUID meetingId,
            String taskType,
            JsonNode result,
            JsonNode explainability) {
        public ValidateResponse(String contractVersion, UUID requestId, UUID jobId, UUID meetingId,
                String taskType, JsonNode result) {
            this(contractVersion, requestId, jobId, meetingId, taskType, result, null);
        }
    }

    public record ModelConfigReloadRequest(
            String configurationVersion,
            String modelIdentifier) {}

    public record ModelConfigReloadResponse(
            String status,
            String configurationVersion,
            String modelIdentifier,
            String scope) {}

    public record PromptTestRequest(
            String promptVersion,
            String promptIdentifier,
            String promptTemplate,
            Map<String, String> promptVariables,
            String promptSchemaVersion,
            List<ContextEvidence> evidence,
            String modelOutput) {}

    public record PromptTestResponse(
            String promptIdentifier,
            String promptVersion,
            String renderedPrompt,
            String schemaVersion,
            boolean valid,
            String failureCode,
            JsonNode result) {}

    /** Dedicated internal contract; user-authored request text never controls the trusted system prompt. */
    public record CustomTaskRequest(
            String contractVersion,
            UUID requestId,
            UUID jobId,
            UUID meetingId,
            String taskType,
            String userPrompt,
            List<CustomTaskEvidence> evidence,
            List<TemplateFieldCandidate> templateFields,
            String modelConfigVersion,
            String modelIdentifier) {}

    public record CustomTaskEvidence(
            String sourceType,
            UUID sourceId,
            UUID speakerId,
            Long startTimeMs,
            Long endTimeMs,
            String text) {}

    public record TemplateFieldCandidate(
            String fieldId,
            String label,
            String location,
            String fieldType,
            String section) {}

    public record CustomTaskResponse(
            String contractVersion,
            UUID requestId,
            UUID jobId,
            UUID meetingId,
            String taskType,
            String provider,
            String modelIdentifier,
            String modelConfigVersion,
            String status,
            JsonNode result,
            TokenMetadata tokenMetadata,
            Long processingTimeMs) {}
}
