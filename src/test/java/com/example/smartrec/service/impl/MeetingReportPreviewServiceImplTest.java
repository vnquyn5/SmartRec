package com.example.smartrec.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class MeetingReportPreviewServiceImplTest {
    @Mock ReviewedMeetingReportReader reportReader;

    @Test
    void returnsOnlyThePersistedReviewReportFieldsFromTheSharedReader() {
        UUID meetingId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-11-25T09:30:00Z");
        when(reportReader.read(meetingId, "MEETING_REPORT_PREVIEW"))
                .thenReturn(new ReviewedMeetingReportReader.ReviewedMeetingReport(meetingId, "Planning", createdAt,
                        "Approved summary", List.of(new ReviewedMeetingReportReader.ReviewedActionItem(
                                "Send minutes", "An", "2026-12-10", "", "OPEN"))));

        var result = new MeetingReportPreviewServiceImpl(reportReader).getPreview(meetingId);

        assertThat(result.meetingId()).isEqualTo(meetingId);
        assertThat(result.title()).isEqualTo("Planning");
        assertThat(result.createdAt()).isEqualTo(createdAt);
        assertThat(result.executiveSummary()).isEqualTo("Approved summary");
        assertThat(result.actionItems()).containsExactly(
                new com.example.smartrec.model.dto.MeetingReportPreviewResponse.ActionItem(
                        "Send minutes", "An", "2026-12-10", "OPEN"));
        verify(reportReader).read(meetingId, "MEETING_REPORT_PREVIEW");
    }
}
