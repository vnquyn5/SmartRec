package com.example.smartrec.service.impl;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRow;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.example.smartrec.exception.BusinessException;

/** Bounded DOCX parser and field writer. The model only receives this allow-listed structure. */
@Service
public class DocxTemplateDocumentService {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([A-Za-z0-9_.-]{1,80})}}" );
    private static final Pattern BLANK = Pattern.compile("_{3,}|\\.{4,}");
    private static final Pattern LABEL_VALUE = Pattern.compile("^(.{1,180}?)(?:\\s*[:：])\\s*$");
    private static final int MAX_ENTRIES = 1500;
    private static final int MAX_EXPANDED_BYTES = 30 * 1024 * 1024;
    private static final int MAX_ENTRY_BYTES = 8 * 1024 * 1024;
    private static final long MAX_COMPRESSION_RATIO = 100;

    public Analysis analyze(byte[] bytes, String fileName, long maxUploadBytes) {
        validatePackage(bytes, fileName, maxUploadBytes);
        try (XWPFDocument document = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            List<Field> fields = new ArrayList<>();
            List<StructureElement> structure = new ArrayList<>();
            Set<String> fieldIds = new HashSet<>();
            int paragraphIndex = 0;
            int tableIndex = 0;
            String currentSection = "";
            for (IBodyElement bodyElement : document.getBodyElements()) {
                if (bodyElement instanceof XWPFParagraph paragraph) {
                    String text = compactText(paragraph.getText());
                    boolean heading = isHeading(paragraph, text);
                    if (heading) currentSection = truncateText(text, 160);
                    if (!text.isBlank() && structure.size() < 250) {
                        structure.add(new StructureElement(heading ? "HEADING" : "PARAGRAPH",
                                "paragraph " + paragraphIndex, truncateText(text, 300), heading));
                    }
                    collectParagraphFields(paragraph, paragraphIndex, "P:" + paragraphIndex, "paragraph " + paragraphIndex,
                            currentSection, fields, fieldIds);
                    paragraphIndex++;
                } else if (bodyElement instanceof XWPFTable table) {
                    collectTableFields(table, tableIndex, currentSection, fields, fieldIds);
                    for (int rowIndex = 0; rowIndex < table.getRows().size() && structure.size() < 250; rowIndex++) {
                        var row = table.getRow(rowIndex);
                        for (int cellIndex = 0; cellIndex < row.getTableCells().size() && structure.size() < 250; cellIndex++) {
                            String cellText = compactText(row.getCell(cellIndex).getText());
                            structure.add(new StructureElement("TABLE_CELL",
                                    "table " + tableIndex + " row " + rowIndex + " cell " + cellIndex,
                                    truncateText(cellText, 300), false));
                        }
                    }
                    tableIndex++;
                }
            }
            if (fields.size() > 100) {
                throw badRequest("TEMPLATE_TOO_COMPLEX", "MVP hỗ trợ tối đa 100 trường điền trong mỗi DOCX");
            }
            ActionItemTable actionTable = findActionItemTable(document);
            List<String> warnings = new ArrayList<>();
            if (fields.isEmpty() && actionTable == null) warnings.add("NO_SUPPORTED_FILLABLE_FIELDS");
            if (structure.size() >= 250) warnings.add("STRUCTURE_PREVIEW_TRUNCATED");
            return new Analysis(List.copyOf(fields), actionTable, List.copyOf(warnings), List.copyOf(structure));
        } catch (IOException | RuntimeException ex) {
            throw invalidDocx();
        }
    }

    public byte[] fill(byte[] original, String fileName, long maxUploadBytes,
            Map<String, String> approvedValues, List<ReviewedMeetingReportReader.ReviewedActionItem> actionItems,
            com.example.smartrec.service.WordExporterService placeholderExporter) {
        Analysis analysis = analyze(original, fileName, maxUploadBytes);
        Map<String, String> values = approvedValues == null ? Map.of() : Map.copyOf(approvedValues);
        Map<String, Field> byId = new HashMap<>();
        analysis.fields().forEach(field -> byId.put(field.fieldId(), field));
        if (values.keySet().stream().anyMatch(id -> !byId.containsKey(id))) {
            throw badRequest("TEMPLATE_FIELD_INVALID", "Trường điền không thuộc biểu mẫu đã phân tích");
        }

        for (Map.Entry<String, String> entry : values.entrySet()) {
            validateApprovedValue(entry.getValue());
        }

        byte[] staged = replaceNonPlaceholderTargets(original, byId, values);
        // Existing Word exporter handles placeholders across split Word runs and headers/footers.
        Map<String, String> replacements = new HashMap<>();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            Field field = byId.get(entry.getKey());
            replacements.put(field.type() == FieldType.PLACEHOLDER ? field.marker() : token(field.fieldId()),
                    entry.getValue());
        }
        if (replacements.isEmpty() && analysis.actionItemTable() == null) return staged;

        // A temporary Resource keeps the original document immutable while reusing the tested run-safe writer.
        org.springframework.core.io.ByteArrayResource resource = new org.springframework.core.io.ByteArrayResource(staged) {
            @Override public String getFilename() { return "approved-template.docx"; }
        };
        byte[] content = replacements.isEmpty()
                ? staged
                : placeholderExporter.exportWord(new com.example.smartrec.model.dto.WordExportRequest(
                        resource, replacements)).content();
        if (analysis.actionItemTable() != null) {
            content = fillActionItemTable(content, analysis.actionItemTable(), actionItems);
        }
        return content;
    }

    private static byte[] replaceNonPlaceholderTargets(byte[] original, Map<String, Field> fields,
            Map<String, String> values) {
        if (values.isEmpty() || values.entrySet().stream().allMatch(entry ->
                fields.get(entry.getKey()).type() == FieldType.PLACEHOLDER)) return original;
        try (XWPFDocument document = new XWPFDocument(new ByteArrayInputStream(original))) {
            for (Map.Entry<String, String> entry : values.entrySet()) {
                Field field = fields.get(entry.getKey());
                if (field.type() == FieldType.PLACEHOLDER) continue;
                XWPFParagraph paragraph = locateParagraph(document, field);
                if (paragraph == null) throw badRequest("TEMPLATE_FIELD_INVALID", "Trường biểu mẫu không còn tồn tại");
                String marker = field.marker();
                if (field.type() == FieldType.BLANK_TABLE_CELL && marker.isEmpty()) {
                    var cell = locateCell(document, field);
                    if (cell == null) throw badRequest("TEMPLATE_FIELD_INVALID", "Ô biểu mẫu không còn tồn tại");
                    XWPFTable table = document.getTables().get(field.tableIndex());
                    XWPFRun styleSource = findTemplateRun(table, field.rowIndex(), field.cellIndex());
                    setCellText(cell, "{{" + tokenFor(entry.getKey()) + "}}", styleSource);
                } else {
                    replaceMarker(paragraph, marker, token(entry.getKey()), markerOccurrence(field.fieldId()));
                }
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            document.write(output);
            return output.toByteArray();
        } catch (IOException | RuntimeException ex) {
            if (ex instanceof BusinessException businessException) throw businessException;
            throw invalidDocx();
        }
    }

    private static String tokenFor(String fieldId) {
        return "SMARTREC_FIELD_" + UUID.nameUUIDFromBytes(fieldId.getBytes(StandardCharsets.UTF_8))
                .toString().replace("-", "");
    }

    private static String token(String fieldId) { return "{{" + tokenFor(fieldId) + "}}"; }

    private static int markerOccurrence(String fieldId) {
        Matcher matcher = Pattern.compile(":B:(\\d+)$").matcher(fieldId);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
    }

    private static void replaceMarker(XWPFParagraph paragraph, String marker, String replacement, int occurrence) {
        String fullText = paragraph.getText();
        int start = -1;
        int from = 0;
        for (int current = 0; current <= occurrence; current++) {
            start = fullText.indexOf(marker, from);
            if (start < 0) throw badRequest("TEMPLATE_FIELD_AMBIGUOUS", "Không thể xác định vị trí trường biểu mẫu");
            from = start + marker.length();
        }
        List<XWPFRun> runs = paragraph.getRuns();
        String combined = runs.stream().map(run -> run.getText(0) == null ? "" : run.getText(0)).reduce("", String::concat);
        int runStart = 0;
        int runEnd = 0;
        String prefix = "";
        String suffix = "";
        int matchEnd = start + marker.length();
        for (int i = 0; i < runs.size(); i++) {
            String text = runs.get(i).getText(0) == null ? "" : runs.get(i).getText(0);
            int end = runStart + text.length();
            if (start >= runStart && start <= end) prefix = text.substring(0, Math.max(0, start - runStart));
            if (matchEnd >= runStart && matchEnd <= end) {
                suffix = text.substring(Math.max(0, matchEnd - runStart));
                runEnd = i;
                break;
            }
            runStart = end;
        }
        if (runs.isEmpty() || !combined.contains(marker)) {
            throw badRequest("TEMPLATE_FIELD_INVALID", "Trường biểu mẫu không còn tồn tại");
        }
        int firstRun = 0;
        runStart = 0;
        for (int i = 0; i < runs.size(); i++) {
            String text = runs.get(i).getText(0) == null ? "" : runs.get(i).getText(0);
            if (start < runStart + text.length()) { firstRun = i; break; }
            runStart += text.length();
        }
        for (int i = firstRun; i <= runEnd; i++) {
            String text = runs.get(i).getText(0) == null ? "" : runs.get(i).getText(0);
            if (i == firstRun && i == runEnd) runs.get(i).setText(prefix + replacement + suffix, 0);
            else if (i == firstRun) runs.get(i).setText(prefix + replacement, 0);
            else if (i == runEnd) runs.get(i).setText(suffix, 0);
            else runs.get(i).setText("", 0);
        }
    }

    private static XWPFParagraph locateParagraph(XWPFDocument doc, Field field) {
        if (field.tableIndex() < 0) {
            return field.paragraphIndex() < doc.getParagraphs().size()
                    ? doc.getParagraphs().get(field.paragraphIndex()) : null;
        }
        XWPFTableCell cell = locateCell(doc, field);
        return cell == null || field.nestedParagraphIndex() < 0
                || field.nestedParagraphIndex() >= cell.getParagraphs().size()
                ? null : cell.getParagraphs().get(field.nestedParagraphIndex());
    }

    private static XWPFTableCell locateCell(XWPFDocument doc, Field field) {
        if (field.tableIndex() < 0 || field.tableIndex() >= doc.getTables().size()) return null;
        XWPFTable table = doc.getTables().get(field.tableIndex());
        if (field.rowIndex() >= table.getRows().size()) return null;
        XWPFTableRow row = table.getRow(field.rowIndex());
        return field.cellIndex() >= row.getTableCells().size() ? null : row.getCell(field.cellIndex());
    }

    private static byte[] fillActionItemTable(byte[] source, ActionItemTable descriptor,
            List<ReviewedMeetingReportReader.ReviewedActionItem> items) {
        if (items == null || items.isEmpty()) return source;
        try (XWPFDocument document = new XWPFDocument(new ByteArrayInputStream(source))) {
            if (descriptor.tableIndex() >= document.getTables().size()) return source;
            XWPFTable table = document.getTables().get(descriptor.tableIndex());
            int headerRow = descriptor.headerRow();
            int templateRow = headerRow + 1;
            XWPFTableRow rowTemplate;
            if (templateRow < table.getRows().size()) {
                rowTemplate = table.getRow(templateRow);
                if (rowTemplate.getTableCells().stream().anyMatch(cell -> !cell.getText().isBlank())) {
                    throw badRequest("ACTION_TABLE_UNSUPPORTED", "Bảng công việc có dữ liệu mẫu cố định");
                }
            } else {
                rowTemplate = copyRow(table, table.getRow(headerRow));
                clearHeaderFormatting(rowTemplate);
                for (int column = 0; column < rowTemplate.getTableCells().size(); column++) {
                    XWPFTableCell cell = rowTemplate.getCell(column);
                    setCellText(cell, "", findTemplateRun(table, templateRow, column));
                }
                templateRow = table.getRows().size() - 1;
            }
            CTRow emptyRowTemplate = (CTRow) rowTemplate.getCtRow().copy();
            for (int index = 0; index < items.size(); index++) {
                XWPFTableRow row;
                if (index == 0) row = table.getRow(templateRow);
                else row = copyRow(table, emptyRowTemplate);
                for (Map.Entry<Integer, String> column : descriptor.columns().entrySet()) {
                    if (column.getKey() >= row.getTableCells().size()) continue;
                    XWPFTableCell cell = row.getCell(column.getKey());
                    String value = switch (column.getValue()) {
                        case "TITLE" -> items.get(index).title();
                        case "ASSIGNEE" -> items.get(index).assigneeName();
                        case "DEADLINE" -> items.get(index).deadline();
                        case "STATUS" -> items.get(index).status();
                        default -> "";
                    };
                    setCellText(cell, value, findTemplateRun(table, table.getRows().indexOf(row), column.getKey()));
                }
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            document.write(output);
            return output.toByteArray();
        } catch (IOException | RuntimeException ex) {
            if (ex instanceof BusinessException businessException) throw businessException;
            throw invalidDocx();
        }
    }

    private static void setCellText(XWPFTableCell cell, String value, XWPFRun templateRun) {
        XWPFParagraph paragraph = cell.getParagraphs().isEmpty() ? cell.addParagraph() : cell.getParagraphs().get(0);
        List<XWPFRun> runs = paragraph.getRuns();
        org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRPr templateProperties =
                templateRun != null && templateRun.getCTR().isSetRPr()
                        ? (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRPr) templateRun.getCTR().getRPr().copy()
                        : null;
        XWPFRun first = runs.isEmpty() ? paragraph.createRun() : runs.get(0);
        for (int index = runs.size() - 1; index > 0; index--) paragraph.removeRun(index);
        if (templateProperties != null) first.getCTR().setRPr(templateProperties);
        while (first.getCTR().sizeOfTArray() > 1) first.getCTR().removeT(1);
        if (first.getCTR().sizeOfTArray() == 0) first.setText(value == null ? "" : value);
        else first.setText(value == null ? "" : value, 0);
    }

    private static XWPFRun findTemplateRun(XWPFTable table, int rowIndex, int cellIndex) {
        XWPFTableCell target = table.getRow(rowIndex).getCell(cellIndex);
        XWPFRun styled = firstStyledRun(target);
        if (styled != null) return styled;

        XWPFTableRow row = table.getRow(rowIndex);
        for (int distance = 1; distance < row.getTableCells().size(); distance++) {
            for (int candidate : new int[] { cellIndex - distance, cellIndex + distance }) {
                if (candidate >= 0 && candidate < row.getTableCells().size()) {
                    styled = firstStyledRun(row.getCell(candidate));
                    if (styled != null) return styled;
                }
            }
        }

        for (int distance = 1; distance < table.getRows().size(); distance++) {
            for (int candidate : new int[] { rowIndex - distance, rowIndex + distance }) {
                if (candidate >= 0 && candidate < table.getRows().size()
                        && cellIndex < table.getRow(candidate).getTableCells().size()) {
                    styled = firstStyledRun(table.getRow(candidate).getCell(cellIndex));
                    if (styled != null) return styled;
                }
            }
        }
        XWPFRun any = firstRun(target);
        if (any != null) return any;
        for (int column = 0; column < row.getTableCells().size(); column++) {
            any = firstRun(row.getCell(column));
            if (any != null) return any;
        }
        return null;
    }

    private static XWPFRun firstStyledRun(XWPFTableCell cell) {
        for (XWPFParagraph paragraph : cell.getParagraphs()) {
            for (XWPFRun run : paragraph.getRuns()) {
                if (run.getCTR().isSetRPr()) return run;
            }
        }
        return null;
    }

    private static XWPFRun firstRun(XWPFTableCell cell) {
        for (XWPFParagraph paragraph : cell.getParagraphs()) {
            if (!paragraph.getRuns().isEmpty()) return paragraph.getRuns().get(0);
        }
        return null;
    }

    private static void clearHeaderFormatting(XWPFTableRow row) {
        for (XWPFTableCell cell : row.getTableCells()) {
            if (cell.getCTTc().getTcPr() != null && cell.getCTTc().getTcPr().isSetShd()) {
                cell.getCTTc().getTcPr().unsetShd();
            }
            for (XWPFParagraph paragraph : cell.getParagraphs()) {
                for (XWPFRun run : paragraph.getRuns()) {
                    if (run.getCTR().isSetRPr()) {
                        while (run.getCTR().getRPr().sizeOfBArray() > 0) run.getCTR().getRPr().removeB(0);
                    }
                }
            }
        }
    }

    private static XWPFTableRow copyRow(XWPFTable table, XWPFTableRow source) {
        return copyRow(table, (CTRow) source.getCtRow().copy());
    }

    private static XWPFTableRow copyRow(XWPFTable table, CTRow source) {
        XWPFTableRow copy = new XWPFTableRow((CTRow) source.copy(), table);
        table.addRow(copy);
        return copy;
    }

    private static void collectParagraphFields(XWPFParagraph paragraph, int paragraphIndex,
            String location, String place, String section,
            List<Field> output, Set<String> ids) {
        collectTextFields(paragraph.getText(), location, place, section,
                paragraphIndex, -1, -1, -1, -1, output, ids);
    }

    private static void collectTableFields(XWPFTable table, int tableIndex, String section,
            List<Field> output, Set<String> ids) {
        for (int rowIndex = 0; rowIndex < table.getRows().size(); rowIndex++) {
            XWPFTableRow row = table.getRow(rowIndex);
            for (int cellIndex = 0; cellIndex < row.getTableCells().size(); cellIndex++) {
                XWPFTableCell cell = row.getCell(cellIndex);
                for (int paragraphIndex = 0; paragraphIndex < cell.getParagraphs().size(); paragraphIndex++) {
                    String location = "T:" + tableIndex + ":R:" + rowIndex + ":C:" + cellIndex + ":P:" + paragraphIndex;
                    collectTextFields(cell.getParagraphs().get(paragraphIndex).getText(), location,
                            "table " + tableIndex + " row " + rowIndex + " cell " + cellIndex,
                            section, -1, paragraphIndex, tableIndex, rowIndex, cellIndex, output, ids);
                }
                if (cell.getText().isBlank() && cellIndex > 0) {
                    String label = row.getCell(cellIndex - 1).getText().strip();
                    if (!label.isBlank() && !isActionTableHeader(row)) {
                        String id = "T:" + tableIndex + ":R:" + rowIndex + ":C:" + cellIndex;
                        addField(output, ids, new Field(id, trimLabel(label),
                                "table " + tableIndex + " row " + rowIndex + " cell " + cellIndex,
                                section, FieldType.BLANK_TABLE_CELL, "", -1, paragraphIndexSafe(cell),
                                tableIndex, rowIndex, cellIndex));
                    }
                }
            }
        }
    }

    private static int paragraphIndexSafe(XWPFTableCell cell) { return Math.max(0, cell.getParagraphs().size() - 1); }

    private static void collectTextFields(String text, String location, String place, String section,
            int topParagraphIndex, int cellParagraphIndex, int tableIndex,
            int rowIndex, int cellIndex, List<Field> output, Set<String> ids) {
        if (text == null || text.isBlank()) return;
        Matcher placeholders = PLACEHOLDER.matcher(text);
        while (placeholders.find()) {
            String token = placeholders.group();
            String id = "PH:" + placeholders.group(1);
            addField(output, ids, new Field(id, placeholders.group(1).replace('_', ' '), location,
                    section, FieldType.PLACEHOLDER, token, topParagraphIndex, cellParagraphIndex,
                    tableIndex, rowIndex, cellIndex));
        }
        Matcher blanks = BLANK.matcher(text);
        int markerIndex = 0;
        while (blanks.find()) {
            String prefix = text.substring(0, blanks.start()).stripTrailing();
            Matcher label = LABEL_VALUE.matcher(prefix);
            String labelText = label.matches() ? trimLabel(label.group(1)) : "Trường biểu mẫu " + (markerIndex + 1);
            String id = location + ":B:" + markerIndex++;
            addField(output, ids, new Field(id, labelText, place, section, FieldType.BLANK_PARAGRAPH,
                    blanks.group(), topParagraphIndex, cellParagraphIndex,
                    tableIndex, rowIndex, cellIndex));
        }
    }

    private static boolean isHeading(XWPFParagraph paragraph, String text) {
        String style = paragraph.getStyle();
        return style != null && (style.toLowerCase(Locale.ROOT).startsWith("heading")
                || "title".equalsIgnoreCase(style));
    }

    private static String compactText(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").strip();
    }

    private static String truncateText(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static ActionItemTable findActionItemTable(XWPFDocument document) {
        int index = 0;
        for (IBodyElement element : document.getBodyElements()) {
            if (!(element instanceof XWPFTable table)) continue;
            for (int row = 0; row < Math.min(2, table.getRows().size()); row++) {
                if (isActionTableHeader(table.getRow(row))) {
                    Map<Integer, String> columns = new HashMap<>();
                    List<XWPFTableCell> cells = table.getRow(row).getTableCells();
                    for (int col = 0; col < cells.size(); col++) {
                        String text = cells.get(col).getText().toLowerCase(Locale.ROOT);
                        if (text.matches(".*(công việc|nhiệm vụ|task|nội dung).*")) columns.put(col, "TITLE");
                        else if (text.matches(".*(phụ trách|người thực hiện|assignee|owner).*")) columns.put(col, "ASSIGNEE");
                        else if (text.matches(".*(hạn|deadline|due date).*")) columns.put(col, "DEADLINE");
                        else if (text.matches(".*(trạng thái|status).*")) columns.put(col, "STATUS");
                    }
                    if (columns.containsValue("TITLE") && columns.size() >= 2) return new ActionItemTable(index, row, Map.copyOf(columns));
                }
            }
            index++;
        }
        return null;
    }

    private static boolean isActionTableHeader(XWPFTableRow row) {
        String text = row.getTableCells().stream().map(XWPFTableCell::getText)
                .reduce("", (left, right) -> left + " " + right).toLowerCase(Locale.ROOT);
        return text.matches(".*(công việc|nhiệm vụ|task|nội dung).*")
                && text.matches(".*(phụ trách|người thực hiện|assignee|owner).*");
    }

    private static String trimLabel(String value) { return value.replaceAll("[:：\\s]+$", "").strip(); }

    private static void addField(List<Field> output, Set<String> ids, Field field) {
        if (ids.add(field.fieldId())) output.add(field);
    }

    private static void validateApprovedValue(String value) {
        if (value == null || value.length() > 2000 || value.codePoints().anyMatch(code ->
                code == 0 || (code < 0x20 && code != '\n' && code != '\r' && code != '\t'))) {
            throw badRequest("TEMPLATE_VALUE_INVALID", "Nội dung điền biểu mẫu không hợp lệ");
        }
    }

    private static void validatePackage(byte[] bytes, String fileName, long maxUploadBytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > maxUploadBytes
                || fileName == null || !fileName.toLowerCase(Locale.ROOT).endsWith(".docx")
                || fileName.toLowerCase(Locale.ROOT).endsWith(".docm")) throw invalidDocx();
        boolean contentTypes = false;
        boolean document = false;
        int entryCount = 0;
        long totalBytes = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            byte[] buffer = new byte[8192];
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (++entryCount > MAX_ENTRIES || unsafePath(name)) throw invalidDocx();
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.equals("[content_types].xml")) contentTypes = true;
                if (lower.equals("word/document.xml")) document = true;
                if (lower.contains("vbaproject") || lower.contains("/activex/")
                        || lower.contains("/embeddings/") || lower.endsWith(".bin")
                        || lower.contains("macrosenabled")) throw invalidDocx();
                ByteArrayOutputStream entryBytes = lower.endsWith(".rels")
                        ? new ByteArrayOutputStream() : null;
                long entrySize = 0;
                int read;
                while ((read = zip.read(buffer)) != -1) {
                    entrySize += read;
                    totalBytes += read;
                    if (entrySize > MAX_ENTRY_BYTES || totalBytes > MAX_EXPANDED_BYTES) throw invalidDocx();
                    if (entryBytes != null) entryBytes.write(buffer, 0, read);
                }
                long compressed = entry.getCompressedSize();
                if (compressed > 0 && entrySize > compressed * MAX_COMPRESSION_RATIO) throw invalidDocx();
                if (entryBytes != null && Pattern.compile("TargetMode\\s*=\\s*['\\\"]External['\\\"]",
                        Pattern.CASE_INSENSITIVE).matcher(entryBytes.toString(StandardCharsets.UTF_8)).find()) {
                    throw invalidDocx();
                }
                zip.closeEntry();
            }
        } catch (IOException ex) {
            throw invalidDocx();
        }
        if (!contentTypes || !document) throw invalidDocx();
        String beginning = new String(bytes, 0, Math.min(bytes.length, 4), StandardCharsets.ISO_8859_1);
        if (beginning.startsWith("PK")) return;
        throw invalidDocx();
    }

    private static boolean unsafePath(String name) {
        if (name == null || name.isBlank() || name.startsWith("/") || name.startsWith("\\")
                || name.contains("\\") || name.matches("^[A-Za-z]:.*")) return true;
        for (String part : name.split("/")) if ("..".equals(part) || ".".equals(part)) return true;
        return false;
    }

    private static BusinessException badRequest(String code, String message) {
        return new BusinessException(HttpStatus.BAD_REQUEST, code, message);
    }

    private static BusinessException invalidDocx() {
        return badRequest("TEMPLATE_DOCX_INVALID",
                "Tệp DOCX không hợp lệ hoặc vượt giới hạn an toàn (macro, liên kết ngoài, đường dẫn ZIP hoặc kích thước giải nén)");
    }

    public enum FieldType { PLACEHOLDER, BLANK_PARAGRAPH, BLANK_TABLE_CELL }
    public record Field(String fieldId, String label, String location, String section, FieldType type, String marker,
            int paragraphIndex, int nestedParagraphIndex, int tableIndex, int rowIndex, int cellIndex) {
        String fieldType() { return type.name(); }
    }
    public record ActionItemTable(int tableIndex, int headerRow, Map<Integer, String> columns) {}
    public record StructureElement(String elementType, String location, String text, boolean heading) {}
    public record Analysis(List<Field> fields, ActionItemTable actionItemTable, List<String> warnings,
            List<StructureElement> structure) {}
}
