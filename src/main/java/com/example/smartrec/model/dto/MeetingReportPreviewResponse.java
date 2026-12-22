package com.example.smartrec.model.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Minimal preview of persisted, review-confirmed meeting report content. */
public record MeetingReportPreviewResponse(
        UUID meetingId,
        UUID reviewedJobId,
        String title,
        Instant createdAt,
        String executiveSummary,
        List<ActionItem> actionItems) {

    public record ActionItem(UUID id, String title, String assigneeName, String deadline,
            String dueDate, String deadlineRaw, String status) {}
}
