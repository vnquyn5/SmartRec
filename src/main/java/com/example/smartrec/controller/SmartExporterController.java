package com.example.smartrec.controller;

import java.util.List;
import java.util.UUID;

import org.springframework.core.io.InputStreamResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.example.smartrec.model.dto.SmartExporterContracts.ApprovedTemplateExportRequest;
import com.example.smartrec.model.dto.SmartExporterContracts.ConfirmedReportExportRequest;
import com.example.smartrec.model.dto.SmartExporterContracts.CustomReportRequest;
import com.example.smartrec.model.dto.SmartExporterContracts.CustomReportResponse;
import com.example.smartrec.model.dto.SmartExporterContracts.RenameTemplateRequest;
import com.example.smartrec.model.dto.SmartExporterContracts.TemplateAnalysisResponse;
import com.example.smartrec.model.dto.SmartExporterContracts.TemplateMappingResponse;
import com.example.smartrec.model.dto.SmartExporterContracts.TemplateSummary;
import com.example.smartrec.service.MeetingService.MeetingDownloadFile;
import com.example.smartrec.service.MeetingWordExportService;
import com.example.smartrec.service.SmartExporterService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RestController
@Validated
@RequestMapping("/meetings/{meetingId}/export")
@RequiredArgsConstructor
public class SmartExporterController {
    private final SmartExporterService smartExporterService;
    private final MeetingWordExportService meetingWordExportService;

    @PostMapping("/custom-report")
    public ResponseEntity<CustomReportResponse> customReport(@PathVariable UUID meetingId,
            @Valid @RequestBody CustomReportRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(smartExporterService.generateCustomReport(meetingId, request.prompt()));
    }

    @PostMapping("/custom-word")
    public ResponseEntity<InputStreamResource> exportConfirmedCustomReport(@PathVariable UUID meetingId,
            @Valid @RequestBody ConfirmedReportExportRequest request) {
        return binary(meetingWordExportService.exportWord(meetingId, request.content()));
    }

    @GetMapping("/templates")
    public ResponseEntity<List<TemplateSummary>> listTemplates(@PathVariable UUID meetingId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(smartExporterService.listTemplates(meetingId));
    }

    @PostMapping(value = "/templates", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<TemplateSummary> uploadTemplate(@PathVariable UUID meetingId,
            @RequestPart("file") MultipartFile file, @RequestParam("name") String name) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(smartExporterService.uploadTemplate(meetingId, file, name));
    }

    @PatchMapping("/templates/{templateId}")
    public ResponseEntity<TemplateSummary> renameTemplate(@PathVariable UUID meetingId,
            @PathVariable UUID templateId, @Valid @RequestBody RenameTemplateRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(smartExporterService.renameTemplate(meetingId, templateId, request));
    }

    @DeleteMapping("/templates/{templateId}")
    public ResponseEntity<Void> deleteTemplate(@PathVariable UUID meetingId, @PathVariable UUID templateId) {
        smartExporterService.deleteTemplate(meetingId, templateId);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping("/templates/{templateId}/analysis")
    public ResponseEntity<TemplateAnalysisResponse> analyzeTemplate(@PathVariable UUID meetingId,
            @PathVariable UUID templateId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(smartExporterService.analyzeTemplate(meetingId, templateId));
    }

    @PostMapping("/templates/{templateId}/mapping")
    public ResponseEntity<TemplateMappingResponse> mapTemplate(@PathVariable UUID meetingId,
            @PathVariable UUID templateId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(smartExporterService.mapTemplate(meetingId, templateId));
    }

    @PostMapping("/templates/{templateId}/docx")
    public ResponseEntity<InputStreamResource> exportTemplate(@PathVariable UUID meetingId,
            @PathVariable UUID templateId, @Valid @RequestBody ApprovedTemplateExportRequest request) {
        return binary(smartExporterService.exportTemplate(meetingId, templateId, request));
    }

    private static ResponseEntity<InputStreamResource> binary(MeetingDownloadFile file) {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(file.mimeType()))
                .contentLength(file.fileSizeBytes()).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(file.fileName()).build().toString())
                .body(new InputStreamResource(file.inputStream()));
    }
}
