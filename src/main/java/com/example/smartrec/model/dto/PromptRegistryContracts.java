package com.example.smartrec.model.dto;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import com.example.smartrec.model.dto.InternalLLMContracts.ContextEvidence;

public final class PromptRegistryContracts {
    private PromptRegistryContracts() {}

    public record DraftRequest(
            String promptIdentifier,
            String promptVersion,
            String promptContent,
            Map<String, String> variables,
            String outputSchemaVersion) {}

    public record TestRequest(
            Map<String, Object> variables,
            String modelOutput) {}

    public record PromptTestInput(
            java.util.List<ContextEvidence> evidence,
            String modelOutput) {}

    public record PromptVersionResponse(
            UUID id,
            String promptIdentifier,
            String promptVersion,
            String promptContent,
            Map<String, String> variables,
            String outputSchemaVersion,
            String lifecycleStatus,
            boolean active,
            Instant createdAt,
            Instant publishedAt) {}

    public record PromptTestResponse(
            String promptIdentifier,
            String promptVersion,
            String renderedPrompt,
            String schemaVersion,
            boolean rendered) {}
}
