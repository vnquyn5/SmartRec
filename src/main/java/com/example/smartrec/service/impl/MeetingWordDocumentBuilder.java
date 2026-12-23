package com.example.smartrec.service.impl;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.poi.wp.usermodel.HeaderFooterType;
import org.apache.poi.xwpf.usermodel.Borders;
import org.apache.poi.xwpf.usermodel.ParagraphAlignment;
import org.apache.poi.xwpf.usermodel.TableRowAlign;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFHeader;
import org.apache.poi.xwpf.usermodel.XWPFFooter;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.apache.poi.xwpf.usermodel.XWPFTable.XWPFBorderType;
import org.apache.poi.xwpf.usermodel.XWPFTableCell.XWPFVertAlign;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTBody;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPageMar;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPageSz;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRow;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STJc;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTblWidth;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.service.impl.ReviewedMeetingReportReader.ReviewedActionItem;
import com.example.smartrec.service.impl.ReviewedMeetingReportReader.ReviewedMeetingReport;
import com.example.smartrec.service.impl.ReviewedMeetingReportReader.ReviewedSpeaker;

/** Builds the formal Vietnamese minutes from review-confirmed data without inventing meeting facts. */
@Component
public class MeetingWordDocumentBuilder {
    private static final String FONT = "Times New Roman";
    private static final ZoneId REPORT_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final int BODY_FONT_SIZE = 12;
    private static final int HEADER_FONT_SIZE = 10;

    public byte[] build(ReviewedMeetingReport report, String summaryText) {
        try (XWPFDocument document = new XWPFDocument(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            configurePage(document);
            addHeader(document, HeaderFooterType.FIRST, report, false);
            addHeader(document, HeaderFooterType.DEFAULT, report, true);
            addFooter(document, HeaderFooterType.FIRST);
            addFooter(document, HeaderFooterType.DEFAULT);

            addTitle(document, report.title());
            addSectionLine(document, "I. Ngày lập biên bản:", createdAtText(report.createdAt()));
            addSectionHeading(document, "III. Thành phần:");
            addParticipants(document, report.speakers());
            addSectionHeading(document, "IV. Nội dung:");
            addStructuredSummary(document, report, summaryText);
            addSectionHeading(document, "V. Phân công công việc (Action Items):");
            addActionTable(document, report.actionItems());

            document.write(output);
            return output.toByteArray();
        } catch (IOException | RuntimeException ex) {
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "MEETING_WORD_EXPORT_FAILED",
                    "Không thể tạo tệp Word biên bản cuộc họp");
        }
    }

    private static void configurePage(XWPFDocument document) {
        CTBody body = document.getDocument().getBody();
        CTSectPr section = body.isSetSectPr() ? body.getSectPr() : body.addNewSectPr();
        CTPageSz size = section.isSetPgSz() ? section.getPgSz() : section.addNewPgSz();
        size.setW(BigInteger.valueOf(11906)); // A4 width in twentieths of a point.
        size.setH(BigInteger.valueOf(16838)); // A4 height in twentieths of a point.
        CTPageMar margins = section.isSetPgMar() ? section.getPgMar() : section.addNewPgMar();
        margins.setTop(BigInteger.valueOf(1134));
        margins.setBottom(BigInteger.valueOf(1134));
        margins.setLeft(BigInteger.valueOf(1417));
        margins.setRight(BigInteger.valueOf(1134));
        margins.setHeader(BigInteger.valueOf(360));
        margins.setFooter(BigInteger.valueOf(360));
        if (!section.isSetTitlePg()) section.addNewTitlePg();
    }

    private static void addHeader(XWPFDocument document, HeaderFooterType type,
            ReviewedMeetingReport report, boolean includePageNumber) {
        XWPFHeader header = document.createHeader(type);
        if (includePageNumber) {
            XWPFParagraph pageNumber = header.getParagraphArray(0);
            if (pageNumber == null) pageNumber = header.createParagraph();
            pageNumber.setAlignment(ParagraphAlignment.CENTER);
            pageNumber.setSpacingAfter(40);
            addRun(pageNumber, "Trang ", false, false, HEADER_FONT_SIZE, null);
            var field = pageNumber.getCTP().addNewFldSimple();
            field.setInstr("PAGE");
            field.setDirty(true);
            var fieldRun = field.addNewR();
            var runProperties = fieldRun.addNewRPr();
            var fonts = runProperties.addNewRFonts();
            fonts.setAscii(FONT);
            fonts.setHAnsi(FONT);
            runProperties.addNewSz().setVal(BigInteger.valueOf(HEADER_FONT_SIZE * 2L));
            fieldRun.addNewT().setStringValue("2");
        }

        XWPFTable table = header.createTable(3, 2);
        table.setWidth("100%");
        table.setTableAlignment(TableRowAlign.CENTER);
        table.setCellMargins(20, 80, 20, 80);
        table.removeBorders();
        XWPFParagraph organization = setCellParagraph(table.getRow(0).getCell(0), "SMARTREC AI WORKSPACE",
                ParagraphAlignment.CENTER, true, false, HEADER_FONT_SIZE);
        addShortRuleBelow(organization, 700);
        setCellParagraph(table.getRow(0).getCell(1), "CỘNG HÒA XÃ HỘI CHỦ NGHĨA VIỆT NAM",
                ParagraphAlignment.CENTER, true, false, HEADER_FONT_SIZE);
        setCellParagraph(table.getRow(1).getCell(0), "Số: ........../BBH-SR", ParagraphAlignment.CENTER,
                false, false, HEADER_FONT_SIZE);
        XWPFParagraph motto = setCellParagraph(table.getRow(1).getCell(1), "Độc lập – Tự do – Hạnh phúc",
                ParagraphAlignment.CENTER, true, true, HEADER_FONT_SIZE);
        addShortRuleBelow(motto, 700);
        addCirculationBox(table.getRow(2).getCell(0));
        setCellParagraph(table.getRow(2).getCell(1), headerDateText(report.createdAt()),
                ParagraphAlignment.CENTER, false, true, HEADER_FONT_SIZE);
    }

    private static void addFooter(XWPFDocument document, HeaderFooterType type) {
        XWPFFooter footer = document.createFooter(type);
        XWPFTable table = footer.createTable(1, 2);
        table.setWidth("100%");
        table.setTableAlignment(TableRowAlign.CENTER);
        table.setCellMargins(40, 80, 20, 80);
        table.removeBorders();
        setCellParagraph(table.getRow(0).getCell(0), "Nơi nhận:", ParagraphAlignment.LEFT,
                true, false, BODY_FONT_SIZE);
        XWPFParagraph copy = table.getRow(0).getCell(0).addParagraph();
        addRun(copy, "- Như trên;", false, false, BODY_FONT_SIZE, null);
        copy.createRun().addBreak();
        addRun(copy, "- Lưu: VT.", false, false, BODY_FONT_SIZE, null);
        XWPFTableCell signerCell = table.getRow(0).getCell(1);
        setCellParagraph(signerCell, "NGƯỜI LẬP BIÊN BẢN", ParagraphAlignment.CENTER,
                true, false, BODY_FONT_SIZE);
        XWPFParagraph signatureSpace = signerCell.addParagraph();
        signatureSpace.setAlignment(ParagraphAlignment.CENTER);
        signatureSpace.setSpacingAfter(900);
        addRun(signatureSpace, " ", false, false, BODY_FONT_SIZE, null);
    }

    private static void addTitle(XWPFDocument document, String meetingTitle) {
        XWPFParagraph title = document.createParagraph();
        title.setAlignment(ParagraphAlignment.CENTER);
        title.setSpacingBefore(240);
        title.setSpacingAfter(80);
        addRun(title, "BIÊN BẢN CUỘC HỌP", true, false, 16, null);
        XWPFParagraph subject = document.createParagraph();
        subject.setAlignment(ParagraphAlignment.CENTER);
        subject.setSpacingAfter(180);
        subject.setIndentationLeft(3000);
        subject.setIndentationRight(3000);
        addRun(subject, "V/v " + stripMediaExtension(nonBlank(meetingTitle, "................................")),
                false, true, BODY_FONT_SIZE, null);
        subject.setBorderBottom(Borders.SINGLE);
    }

    private static void addSectionLine(XWPFDocument document, String label, String value) {
        XWPFParagraph paragraph = document.createParagraph();
        paragraph.setSpacingBetween(1.15);
        addRun(paragraph, label + " ", true, false, BODY_FONT_SIZE, null);
        addRun(paragraph, value, false, false, BODY_FONT_SIZE, null);
    }

    private static void addSectionHeading(XWPFDocument document, String heading) {
        XWPFParagraph paragraph = document.createParagraph();
        paragraph.setSpacingBefore(100);
        paragraph.setSpacingAfter(40);
        paragraph.setSpacingBetween(1.15);
        addRun(paragraph, heading, true, false, BODY_FONT_SIZE, null);
    }

    private static void addParticipants(XWPFDocument document, List<ReviewedSpeaker> speakers) {
        if (speakers == null || speakers.isEmpty()) {
            XWPFParagraph paragraph = document.createParagraph();
            paragraph.setIndentationLeft(360);
            addRun(paragraph, "Không có thông tin Speaker được nhận diện.", false, false, BODY_FONT_SIZE, null);
            return;
        }
        for (ReviewedSpeaker speaker : speakers) {
            XWPFParagraph paragraph = document.createParagraph();
            paragraph.setIndentationLeft(360);
            paragraph.setSpacingBetween(1.15);
            addRun(paragraph, "- " + nonBlank(speaker.displayName(), "") + ";",
                    false, false, BODY_FONT_SIZE, null);
        }
    }

    private static void addStructuredSummary(XWPFDocument document, ReviewedMeetingReport report, String summaryText) {
        JsonNode root = report.structuredSummary() == null ? null : report.structuredSummary().path("meetingSummary");
        String executiveSummary = textValue(root == null ? null : root.path("executive_summary"));
        if (executiveSummary.isBlank()) executiveSummary = nonBlank(summaryText, "");
        if (!executiveSummary.isBlank()) addSummaryLine(document, "Tóm tắt tổng quan:", executiveSummary);

        List<JsonNode> points = arrayValues(root == null ? null : root.path("key_points"));
        addKeyPointGroup(document, "Trao đổi:", points, "DISCUSSION");
        addKeyPointGroup(document, "Đề xuất:", points, "PROPOSAL");
        List<String> otherPoints = points.stream()
                .filter(item -> !"DISCUSSION".equals(kindValue(item)) && !"PROPOSAL".equals(kindValue(item)))
                .map(MeetingWordDocumentBuilder::textValue).filter(value -> !value.isBlank()).toList();
        addSummaryItems(document, "Điểm chính:", otherPoints);

        addSummaryItems(document, "Quyết định đã chốt:", textValues(root == null ? null : root.path("decisions")));
        addSummaryItems(document, "Vướng mắc chưa giải quyết:", textValues(root == null ? null : root.path("open_issues")));
        addSummaryItems(document, "Bước tiếp theo:", textValues(root == null ? null : root.path("next_steps")));
        List<String> conflicts = textValues(root == null ? null : root.path("conflicts"));
        if (!conflicts.isEmpty()) addSummaryItems(document, "Nội dung còn mâu thuẫn:", conflicts);
    }

    private static void addKeyPointGroup(XWPFDocument document, String label, List<JsonNode> points, String kind) {
        List<String> values = points.stream().filter(item -> kind.equals(kindValue(item)))
                .map(MeetingWordDocumentBuilder::textValue).filter(value -> !value.isBlank()).toList();
        addSummaryItems(document, label, values);
    }

    private static void addSummaryLine(XWPFDocument document, String label, String value) {
        XWPFParagraph paragraph = document.createParagraph();
        paragraph.setAlignment(ParagraphAlignment.BOTH);
        paragraph.setFirstLineIndent(360);
        paragraph.setSpacingBetween(1.15);
        addRun(paragraph, label + " ", true, false, BODY_FONT_SIZE, null);
        addRun(paragraph, value, false, false, BODY_FONT_SIZE, null);
    }

    private static void addSummaryItems(XWPFDocument document, String label, List<String> values) {
        if (values.isEmpty()) return;
        XWPFParagraph heading = document.createParagraph();
        heading.setSpacingBefore(40);
        addRun(heading, label, true, false, BODY_FONT_SIZE, null);
        for (String value : values) {
            XWPFParagraph item = document.createParagraph();
            item.setIndentationLeft(360);
            item.setSpacingBetween(1.1);
            addRun(item, "- " + value, false, false, BODY_FONT_SIZE, null);
        }
    }

    private static List<JsonNode> arrayValues(JsonNode node) {
        if (node == null || !node.isArray()) return List.of();
        java.util.ArrayList<JsonNode> values = new java.util.ArrayList<>();
        node.forEach(values::add);
        return values;
    }

    private static List<String> textValues(JsonNode node) {
        return arrayValues(node).stream().map(MeetingWordDocumentBuilder::textValue)
                .filter(value -> !value.isBlank()).toList();
    }

    private static String textValue(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return "";
        if (node.isTextual()) return node.asText().strip();
        if (node.isObject()) return textValue(node.path("text"));
        return "";
    }

    private static String kindValue(JsonNode node) {
        return node != null && node.isObject() ? node.path("kind").asText("").toUpperCase(Locale.ROOT) : "";
    }

    private static void addShortRuleBelow(XWPFParagraph paragraph, int indent) {
        paragraph.setBorderBottom(Borders.SINGLE);
        paragraph.setIndentationLeft(indent);
        paragraph.setIndentationRight(indent);
    }

    private static void addCirculationBox(XWPFTableCell cell) {
        XWPFParagraph anchor = cell.getParagraphs().get(0);
        var cursor = cell.getCTTc().newCursor();
        cursor.toFirstChild();
        XWPFTable box = cell.insertNewTbl(cursor);
        cursor.dispose();
        if (box.getCTTbl().getTblPr() == null) box.getCTTbl().addNewTblPr();
        if (!box.getCTTbl().getTblPr().isSetTblW()) box.getCTTbl().getTblPr().addNewTblW();
        if (box.getCTTbl().sizeOfTrArray() == 0) {
            CTRow row = box.getCTTbl().addNewTr();
            var nestedCell = row.addNewTc();
            var cellProperties = nestedCell.addNewTcPr();
            cellProperties.addNewTcW().setW(BigInteger.valueOf(2400));
            cellProperties.getTcW().setType(STTblWidth.DXA);
            var paragraph = nestedCell.addNewP();
            paragraph.addNewPPr().addNewJc().setVal(STJc.CENTER);
            var run = paragraph.addNewR();
            var runProperties = run.addNewRPr();
            var fonts = runProperties.addNewRFonts();
            fonts.setAscii(FONT);
            fonts.setHAnsi(FONT);
            runProperties.addNewSz().setVal(BigInteger.valueOf(HEADER_FONT_SIZE * 2L));
            run.addNewT().setStringValue("Lưu hành nội bộ");
        }
        box.setWidth("60%");
        box.setTableAlignment(TableRowAlign.CENTER);
        box.setCellMargins(0, 50, 0, 50);
        box.setTopBorder(XWPFBorderType.SINGLE, 4, 0, "000000");
        box.setBottomBorder(XWPFBorderType.SINGLE, 4, 0, "000000");
        box.setLeftBorder(XWPFBorderType.SINGLE, 4, 0, "000000");
        box.setRightBorder(XWPFBorderType.SINGLE, 4, 0, "000000");
        box.setInsideHBorder(XWPFBorderType.SINGLE, 4, 0, "000000");
        box.setInsideVBorder(XWPFBorderType.SINGLE, 4, 0, "000000");
        anchor.setSpacingBefore(0);
        anchor.setSpacingAfter(0);
    }

    private static void addActionTable(XWPFDocument document, List<ReviewedActionItem> items) {
        XWPFTable table = document.createTable(1, 5);
        table.setWidth("100%");
        table.setTableAlignment(TableRowAlign.CENTER);
        table.setCellMargins(70, 80, 70, 80);
        table.setTopBorder(XWPFBorderType.SINGLE, 6, 0, "64748B");
        table.setBottomBorder(XWPFBorderType.SINGLE, 6, 0, "64748B");
        table.setLeftBorder(XWPFBorderType.SINGLE, 6, 0, "64748B");
        table.setRightBorder(XWPFBorderType.SINGLE, 6, 0, "64748B");
        table.setInsideHBorder(XWPFBorderType.SINGLE, 6, 0, "64748B");
        table.setInsideVBorder(XWPFBorderType.SINGLE, 6, 0, "64748B");

        String[] headings = { "STT", "Nội dung công việc", "Người phụ trách", "Hạn hoàn thành", "Trạng thái" };
        for (int column = 0; column < headings.length; column++) {
            XWPFTableCell cell = table.getRow(0).getCell(column);
            cell.setColor("DCE6F1");
            cell.setVerticalAlignment(XWPFVertAlign.CENTER);
            setCellParagraph(cell, headings[column], column == 0 || column > 2
                    ? ParagraphAlignment.CENTER : ParagraphAlignment.LEFT, true, false, BODY_FONT_SIZE);
        }

        if (items == null || items.isEmpty()) {
            addActionRow(table, "", "Không có Action Item được xác nhận.", "", "", "");
            return;
        }
        for (int index = 0; index < items.size(); index++) {
            ReviewedActionItem item = items.get(index);
            addActionRow(table, Integer.toString(index + 1), item.title(),
                    nonBlank(item.assigneeName(), "Chưa có thông tin"),
                    formatDeadline(item.dueDate(), item.deadlineRaw()), formatStatus(item.status()));
        }
    }

    private static void addActionRow(XWPFTable table, String number, String title,
            String assignee, String deadline, String status) {
        XWPFTableRow row = table.createRow();
        String[] values = { number, title, assignee, deadline, status };
        for (int column = 0; column < values.length; column++) {
            XWPFTableCell cell = row.getCell(column);
            cell.setVerticalAlignment(XWPFVertAlign.CENTER);
            setCellParagraph(cell, values[column], column == 0 || column > 2
                    ? ParagraphAlignment.CENTER : ParagraphAlignment.LEFT, false, false, BODY_FONT_SIZE);
        }
    }

    private static XWPFParagraph setCellParagraph(XWPFTableCell cell, String text,
            ParagraphAlignment alignment, boolean bold, boolean italic, int fontSize) {
        XWPFParagraph paragraph = cell.getParagraphs().isEmpty() ? cell.addParagraph() : cell.getParagraphs().get(0);
        for (int index = paragraph.getRuns().size() - 1; index >= 0; index--) paragraph.removeRun(index);
        paragraph.setAlignment(alignment);
        paragraph.setSpacingBetween(1.0);
        addRun(paragraph, text, bold, italic, fontSize, null);
        return paragraph;
    }

    private static void addRun(XWPFParagraph paragraph, String text, boolean bold,
            boolean italic, int fontSize, String color) {
        XWPFRun run = paragraph.createRun();
        run.setFontFamily(FONT);
        run.setFontSize(fontSize);
        run.setBold(bold);
        run.setItalic(italic);
        if (color != null) run.setColor(color);
        run.setText(text == null ? "" : text);
    }

    private static String createdAtText(Instant createdAt) {
        String date = formatDate(createdAt);
        return date.isEmpty() ? "................................" : "Ngày tạo hồ sơ: " + date;
    }

    private static String headerDateText(Instant createdAt) {
        String date = formatDate(createdAt);
        return date.isEmpty() ? "..........., ngày .... tháng .... năm ...."
                : "..........., ngày " + date.substring(0, 2) + " tháng " + date.substring(3, 5)
                        + " năm " + date.substring(6);
    }

    private static String formatDate(Instant instant) {
        return instant == null ? "" : DATE_FORMAT.withZone(REPORT_ZONE).format(instant);
    }

    private static String stripMediaExtension(String value) {
        return value.replaceFirst("(?i)\\.(mp3|m4a|wav|mp4|mkv|webm|aac|ogg|flac)$", "");
    }

    private static String formatDeadline(String dueDate, String deadlineRaw) {
        if (dueDate != null && !dueDate.isBlank()) {
            try {
                return DATE_FORMAT.withZone(REPORT_ZONE).format(Instant.parse(dueDate));
            } catch (DateTimeParseException ignored) {
                return dueDate;
            }
        }
        return nonBlank(deadlineRaw, "—");
    }

    private static String formatStatus(String status) {
        if (status == null || status.isBlank()) return "Chưa xác định";
        return switch (status.toUpperCase(Locale.ROOT)) {
            case "OPEN" -> "Chưa thực hiện";
            case "IN_PROGRESS" -> "Đang thực hiện";
            case "COMPLETED", "DONE" -> "Hoàn thành";
            case "CANCELLED" -> "Đã hủy";
            default -> status;
        };
    }

    private static String nonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
