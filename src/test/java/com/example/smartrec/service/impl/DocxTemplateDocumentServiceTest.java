package com.example.smartrec.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.HexFormat;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;

import com.example.smartrec.exception.BusinessException;

class DocxTemplateDocumentServiceTest {
    private final DocxTemplateDocumentService service = new DocxTemplateDocumentService();
    private final WordExporterServiceImpl wordExporter = new WordExporterServiceImpl();
    private static final long MAX_BYTES = 10 * 1024 * 1024;

    @Test
    void paragraphFieldsAndPlaceholdersAreFilledWithoutChangingOriginalTemplate() throws Exception {
        byte[] original = docx(document -> {
            document.createParagraph().createRun().setText("BOARD MEETING MINUTES");
            document.createParagraph().createRun().setText("Meeting title: ________");
            document.createParagraph().createRun().setText("Meeting date: {{MEETING_DATE}}");
        });
        String before = sha256(original);
        var analysis = service.analyze(original, "paragraph-form.docx", MAX_BYTES);

        assertThat(analysis.fields()).extracting(DocxTemplateDocumentService.Field::fieldId)
                .containsExactly("P:1:B:0", "PH:MEETING_DATE");
        byte[] output = service.fill(original, "paragraph-form.docx", MAX_BYTES,
                Map.of("P:1:B:0", "Quarterly review", "PH:MEETING_DATE", "2026-12-17"),
                List.of(), wordExporter);

        try (XWPFDocument result = new XWPFDocument(new java.io.ByteArrayInputStream(output))) {
            assertThat(result.getParagraphs()).extracting(paragraph -> paragraph.getText())
                    .containsExactly("BOARD MEETING MINUTES", "Meeting title: Quarterly review", "Meeting date: 2026-12-17");
        }
        assertThat(sha256(original)).isEqualTo(before);
    }

    @Test
    void standardLabelTablesAndReviewedActionRowsAreFilledFromStructuredSources() throws Exception {
        byte[] original = docx(document -> {
            XWPFTable details = document.createTable(1, 2);
            details.getRow(0).getCell(0).setText("Meeting title:");
            XWPFTable tasks = document.createTable(2, 4);
            tasks.getRow(0).getCell(0).setText("Task");
            tasks.getRow(0).getCell(1).setText("Assignee");
            tasks.getRow(0).getCell(2).setText("Deadline");
            tasks.getRow(0).getCell(3).setText("Notes");
            tasks.getRow(1).getCell(0).getParagraphs().get(0).createRun().setItalic(true);
        });
        var analysis = service.analyze(original, "table-form.docx", MAX_BYTES);
        assertThat(analysis.fields()).extracting(DocxTemplateDocumentService.Field::fieldId)
                .containsExactly("T:0:R:0:C:1");
        assertThat(analysis.actionItemTable()).isNotNull();

        byte[] output = service.fill(original, "table-form.docx", MAX_BYTES,
                Map.of("T:0:R:0:C:1", "Quarterly review"),
                List.of(
                        new ReviewedMeetingReportReader.ReviewedActionItem(
                                "Send the approved minutes", "An", "2026-12-20", "", "OPEN"),
                        new ReviewedMeetingReportReader.ReviewedActionItem(
                                "Confirm the venue", "Binh", "2026-12-22", "", "OPEN")), wordExporter);

        try (XWPFDocument result = new XWPFDocument(new java.io.ByteArrayInputStream(output))) {
            assertThat(result.getTables().get(0).getRow(0).getCell(1).getText()).isEqualTo("Quarterly review");
            assertThat(result.getTables().get(1).getRow(1).getCell(0).getText()).isEqualTo("Send the approved minutes");
            assertThat(result.getTables().get(1).getRow(1).getCell(1).getText()).isEqualTo("An");
            assertThat(result.getTables().get(1).getRow(1).getCell(2).getText()).isEqualTo("2026-12-20");
            assertThat(result.getTables().get(1).getRow(1).getCell(0).getParagraphs().get(0)
                    .getRuns().get(0).isItalic()).isTrue();
            assertThat(result.getTables().get(1).getRow(2).getCell(0).getText()).isEqualTo("Confirm the venue");
            assertThat(result.getTables().get(1).getRow(2).getCell(1).getText()).isEqualTo("Binh");
            assertThat(result.getTables().get(1).getRow(2).getCell(2).getText()).isEqualTo("2026-12-22");
            assertThat(result.getTables().get(1).getRow(2).getCell(3).getText()).isBlank();
            assertThat(result.getTables().get(1).getRow(2).getCell(0).getParagraphs().get(0)
                    .getRuns().get(0).isItalic()).isTrue();
        }
    }

    @Test
    void headingAndBlankFieldTemplateWithoutSmartRecPlaceholdersIsSupported() throws Exception {
        byte[] original = docx(document -> {
            var heading = document.createParagraph();
            heading.setStyle("Heading1");
            heading.createRun().setText("CUSTOMER BOARD RECORD");
            document.createParagraph().createRun().setText("Chair: __________");
            document.createParagraph().createRun().setText("Location: __________");
        });
        var analysis = service.analyze(original, "unmarked-form.docx", MAX_BYTES);
        assertThat(analysis.fields()).extracting(DocxTemplateDocumentService.Field::label)
                .containsExactly("Chair", "Location");

        byte[] output = service.fill(original, "unmarked-form.docx", MAX_BYTES,
                Map.of("P:1:B:0", "Linh", "P:2:B:0", "Hanoi"), List.of(), wordExporter);
        try (XWPFDocument result = new XWPFDocument(new java.io.ByteArrayInputStream(output))) {
            assertThat(result.getParagraphs()).extracting(paragraph -> paragraph.getText())
                    .containsExactly("CUSTOMER BOARD RECORD", "Chair: Linh", "Location: Hanoi");
            assertThat(result.getParagraphs().get(0).getStyle()).isEqualTo("Heading1");
        }
        assertThat(new String(original, 0, 2, StandardCharsets.ISO_8859_1)).isEqualTo("PK");
    }

    @Test
    void malformedAndForeignFieldPathsAreRejected() throws Exception {
        assertThatThrownBy(() -> service.analyze("not a docx".getBytes(StandardCharsets.UTF_8),
                "wrong.docx", MAX_BYTES)).isInstanceOf(BusinessException.class);
        byte[] original = docx(document -> document.createParagraph().createRun().setText("Chair: _____"));
        assertThatThrownBy(() -> service.fill(original, "form.docx", MAX_BYTES,
                Map.of("P:999:B:0", "value"), List.of(), wordExporter))
                .isInstanceOf(BusinessException.class);
    }

    private static byte[] docx(DocxWriter writer) throws Exception {
        try (XWPFDocument document = new XWPFDocument(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            writer.write(document);
            document.write(output);
            return output.toByteArray();
        }
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @FunctionalInterface
    private interface DocxWriter { void write(XWPFDocument document); }
}
