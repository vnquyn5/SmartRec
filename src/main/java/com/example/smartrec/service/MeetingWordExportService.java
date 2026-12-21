package com.example.smartrec.service;

import java.util.UUID;

import com.example.smartrec.service.MeetingService.MeetingDownloadFile;

/** Tạo báo cáo Word từ dữ liệu Meeting có thể đối chiếu với Review-Save đã lưu. */
public interface MeetingWordExportService {
    MeetingDownloadFile exportWord(UUID meetingId);

    /** Renders an ephemeral user-confirmed draft without persisting over canonical review data. */
    MeetingDownloadFile exportWord(UUID meetingId, String confirmedDraft);
}
