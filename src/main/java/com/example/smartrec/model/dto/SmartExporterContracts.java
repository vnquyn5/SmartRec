package com.example.smartrec.model.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public final class SmartExporterContracts {
    private SmartExporterContracts() {}

    public record CustomReportRequest(@NotBlank @Size(max = 3000) String prompt) {}

    public record ConfirmedReportExportRequest(@NotBlank @Size(max = 12000) String content) {}

    public record ReportSection(String heading, String content, List<String> sourceRefs) {}

    public record CustomReportResponse(
            UUID meetingId,
            UUID jobId,
            String status,
            List<ReportSection> sections,
            List<String> missingInformation,
            String modelIdentifier,
            String modelConfigVersion) {}

    public record TemplateSummary(UUID id, String name, String originalFileName, long sizeBytes, Instant createdAt) {}

    public record TemplateField(String fieldId, String label, String location, String fieldType, String section) {}

    public record TemplateStructureElement(String elementType, String location, String text, boolean heading) {}

    public record TemplateAnalysisResponse(
            UUID templateId,
            List<TemplateField> fields,
            List<TemplateStructureElement> structure,
            boolean actionItemTableSupported,
            List<String> warnings) {}

    public record TemplateFieldMapping(
            String fieldId,
            String value,
            String status,
            List<String> sourceRefs) {}

    public record TemplateMappingResponse(
            UUID templateId,
            UUID jobId,
            List<TemplateFieldMapping> mappings,
            List<String> missingInformation,
            String modelIdentifier,
            String modelConfigVersion) {}

    public record ApprovedTemplateExportRequest(
            @NotNull @Size(max = 100) List<@Valid ApprovedField> fields) {}

    public record ApprovedField(
            @NotBlank @Size(max = 160) String fieldId,
            @NotNull @Size(max = 2000) String value) {}

    public record RenameTemplateRequest(@NotBlank @Size(max = 100) String name) {}
}
