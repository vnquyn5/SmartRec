package com.example.smartrec.model.dto;

import java.time.Instant;
import java.util.UUID;

/** Owner-scoped, read-only view of an existing Meeting Audit Trail row. */
public record MeetingReviewHistoryEntry(
        UUID id,
        UUID jobId,
        String eventType,
        String entityType,
        UUID entityId,
        String fieldName,
        String oldValue,
        String newValue,
        UUID actorId,
        Instant createdAt) {}
