package com.example.smartrec.service;

import java.util.List;
import java.util.UUID;

import org.springframework.web.multipart.MultipartFile;

import com.example.smartrec.model.dto.SmartExporterContracts.ApprovedTemplateExportRequest;
import com.example.smartrec.model.dto.SmartExporterContracts.CustomReportResponse;
import com.example.smartrec.model.dto.SmartExporterContracts.RenameTemplateRequest;
import com.example.smartrec.model.dto.SmartExporterContracts.TemplateAnalysisResponse;
import com.example.smartrec.model.dto.SmartExporterContracts.TemplateMappingResponse;
import com.example.smartrec.model.dto.SmartExporterContracts.TemplateSummary;
import com.example.smartrec.service.MeetingService.MeetingDownloadFile;

public interface SmartExporterService {
    CustomReportResponse generateCustomReport(UUID meetingId, String prompt);
    List<TemplateSummary> listTemplates(UUID meetingId);
    TemplateSummary uploadTemplate(UUID meetingId, MultipartFile file, String name);
    TemplateSummary renameTemplate(UUID meetingId, UUID templateId, RenameTemplateRequest request);
    void deleteTemplate(UUID meetingId, UUID templateId);
    TemplateAnalysisResponse analyzeTemplate(UUID meetingId, UUID templateId);
    TemplateMappingResponse mapTemplate(UUID meetingId, UUID templateId);
    MeetingDownloadFile exportTemplate(UUID meetingId, UUID templateId, ApprovedTemplateExportRequest request);
}
