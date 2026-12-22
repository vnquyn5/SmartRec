package com.example.smartrec.service.impl;

import java.io.ByteArrayInputStream;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.service.MeetingService.MeetingDownloadFile;
import com.example.smartrec.service.MeetingWordExportService;
import com.example.smartrec.service.impl.ReviewedMeetingReportReader.ReviewedMeetingReport;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class MeetingWordExportServiceImpl implements MeetingWordExportService {
    private static final String DOCX_MIME_TYPE =
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    private static final int MAX_CONFIRMED_DRAFT_LENGTH = 12000;

    private final ReviewedMeetingReportReader reportReader;
    private final MeetingWordDocumentBuilder documentBuilder;

    @Override
    public MeetingDownloadFile exportWord(UUID meetingId) {
        return exportWord(meetingId, null);
    }

    @Override
    public MeetingDownloadFile exportWord(UUID meetingId, String confirmedDraft) {
        if (confirmedDraft != null && (confirmedDraft.isBlank()
                || confirmedDraft.length() > MAX_CONFIRMED_DRAFT_LENGTH
                || !confirmedDraft.codePoints().allMatch(MeetingWordExportServiceImpl::isXmlCharacter))) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "CUSTOM_REPORT_CONTENT_INVALID",
                    "Nội dung báo cáo đã xác nhận không hợp lệ");
        }
        // The shared reader verifies the REVIEW_SNAPSHOT marker and SHA-256 before any DOCX is generated.
        ReviewedMeetingReport report = reportReader.read(meetingId, "MEETING_WORD_EXPORT");
        String summary = confirmedDraft == null ? report.executiveSummary() : confirmedDraft;
        byte[] content = documentBuilder.build(report, summary);
        return new MeetingDownloadFile("meeting-report-" + meetingId + ".docx",
                DOCX_MIME_TYPE, (long) content.length, new ByteArrayInputStream(content));
    }

    private static boolean isXmlCharacter(int codePoint) {
        return codePoint == '\t' || codePoint == '\n' || codePoint == '\r'
                || (codePoint >= 0x20 && codePoint <= 0xD7FF)
                || (codePoint >= 0xE000 && codePoint <= 0xFFFD)
                || (codePoint >= 0x10000 && codePoint <= 0x10FFFF);
    }
}
