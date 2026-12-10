package com.example.smartrec.model.dto;

import java.time.Instant;
import java.util.UUID;

/** Persisted telemetry row for the owner-scoped AI usage dashboard. */
public record AiUsageDashboardEntry(
        UUID id,
        UUID jobId,
        UUID meetingId,
        String meetingTitle,
        String modelName,
        String modelVersion,
        String promptVersion,
        String modelConfigVersion,
        String provider,
        String taskType,
        Long inputTokens,
        Long outputTokens,
        Long totalTokens,
        Long processingTimeMs,
        Long cpuUsage,
        Long ramUsage,
        Long vramUsage,
        String status,
        Boolean fallbackUsed,
        Double estimatedCost,
        String errorCode,
        Instant createdAt) {}
