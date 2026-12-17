package com.example.smartrec.service;

import java.util.UUID;

import com.example.smartrec.model.dto.MeetingReportPreviewResponse;

public interface MeetingReportPreviewService {
    MeetingReportPreviewResponse getPreview(UUID meetingId);
}
