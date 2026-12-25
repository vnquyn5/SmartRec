package com.example.smartrec.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;

class MeetingWordDocumentBuilderTest {
    private final MeetingWordDocumentBuilder builder = new MeetingWordDocumentBuilder();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void rendersFormalHeaderParticipantsAndStructuredSummaryWithoutInventingMeetingFacts() throws Exception {
        var structured = objectMapper.readTree("""
                {"meetingSummary":{
                  "executive_summary":"Đã rà soát tiến độ dự án.",
                  "key_points":[
                    {"kind":"DISCUSSION","text":"Tiến độ đang đúng kế hoạch."},
                    {"kind":"PROPOSAL","text":"Tăng tần suất kiểm thử."}],
                  "decisions":[{"text":"Dùng PostgreSQL."}],
                  "open_issues":[{"text":"Chưa chốt ngày nghiệm thu."}],
                  "next_steps":[{"text":"Gửi kế hoạch cập nhật."}],
                  "conflicts":[{"text":"Hai nhóm đang nêu thời hạn khác nhau."}]}}
                """);
        var report = new ReviewedMeetingReportReader.ReviewedMeetingReport(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "Quarterly review.mp4",
                Instant.parse("2026-12-23T03:00:00Z"), "Fallback summary", structured,
                List.of(new ReviewedMeetingReportReader.ReviewedSpeaker(UUID.randomUUID(), "An"),
                        new ReviewedMeetingReportReader.ReviewedSpeaker(UUID.randomUUID(), "Bình")),
                List.of());

        byte[] bytes = builder.build(report, "Fallback summary");

        try (XWPFDocument document = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            List<String> body = document.getParagraphs().stream().map(paragraph -> paragraph.getText()).toList();
            assertThat(body).contains("III. Thành phần:", "- An;", "- Bình;", "IV. Nội dung:");
            assertThat(body).contains("V/v Quarterly review", "Tóm tắt tổng quan: Đã rà soát tiến độ dự án.");
            assertThat(body).contains("Trao đổi:", "- Tiến độ đang đúng kế hoạch.", "Đề xuất:",
                    "- Tăng tần suất kiểm thử.", "Quyết định đã chốt:", "- Dùng PostgreSQL.",
                    "Vướng mắc chưa giải quyết:", "- Chưa chốt ngày nghiệm thu.",
                    "Bước tiếp theo:", "- Gửi kế hoạch cập nhật.", "Nội dung còn mâu thuẫn:",
                    "- Hai nhóm đang nêu thời hạn khác nhau.");
            assertThat(body).noneMatch(text -> text.contains("Địa điểm") || text.contains("Giờ họp")
                    || text.contains("Lập biên bản"));

            var circulationCell = document.getHeaderList().get(0).getTables().get(0).getRow(2).getCell(0);
            assertThat(circulationCell.getTables()).hasSize(1);
            assertThat(circulationCell.getTables().get(0).getRow(0).getCell(0).getText())
                    .isEqualTo("Lưu hành nội bộ");
            assertThat(circulationCell.getTables().get(0).getCTTbl().xmlText()).contains("000000");
        }
    }

    @Test
    void nullAndEmptyStructuredSummaryAreSafeAndDoNotRenderNullText() throws Exception {
        var report = new ReviewedMeetingReportReader.ReviewedMeetingReport(
                UUID.randomUUID(), "planning", null, "Meeting title", List.of());

        byte[] bytes = builder.build(report, null);

        try (XWPFDocument document = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            assertThat(document.getParagraphs().stream().map(paragraph -> paragraph.getText()).toList())
                    .contains("IV. Nội dung:")
                    .doesNotContain("null", "Tóm tắt tổng quan:");
        }
    }
}
