package com.example.smartrec.service.impl;

import java.util.UUID;

import org.springframework.stereotype.Service;

import com.example.smartrec.model.dto.MeetingReportPreviewResponse;
import com.example.smartrec.service.MeetingReportPreviewService;

import lombok.RequiredArgsConstructor;

/** Reuses the same ownership and Review-Save checks as the binary export services. */
@Service
@RequiredArgsConstructor
public class MeetingReportPreviewServiceImpl implements MeetingReportPreviewService {
    private final ReviewedMeetingReportReader reportReader;

    @Override
    public MeetingReportPreviewResponse getPreview(UUID meetingId) {
        var report = reportReader.read(meetingId, "MEETING_REPORT_PREVIEW");
        var actionItems = report.actionItems().stream()
                .map(item -> new MeetingReportPreviewResponse.ActionItem(
                        item.title(), item.assigneeName(), item.deadline(), item.status()))
                .toList();
        return new MeetingReportPreviewResponse(report.meetingId(), report.title(), report.createdAt(),
                report.executiveSummary(), actionItems);
    }
}
