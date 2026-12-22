package com.example.smartrec.service.impl;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import com.example.smartrec.entity.ObjectAuditLog;
import com.example.smartrec.entity.ObjectRegistry;
import com.example.smartrec.entity.Transcript;
import com.example.smartrec.entity.MeetingSlide;
import com.example.smartrec.entity.User;
import com.example.smartrec.enums.ArtifactType;
import com.example.smartrec.enums.ObjectState;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.InternalLLMContracts.CustomTaskEvidence;
import com.example.smartrec.model.dto.InternalLLMContracts.CustomTaskRequest;
import com.example.smartrec.model.dto.InternalLLMContracts.CustomTaskResponse;
import com.example.smartrec.model.dto.InternalLLMContracts.TemplateFieldCandidate;
import com.example.smartrec.model.dto.SmartExporterContracts.ApprovedField;
import com.example.smartrec.model.dto.SmartExporterContracts.ApprovedTemplateExportRequest;
import com.example.smartrec.model.dto.SmartExporterContracts.CustomReportResponse;
import com.example.smartrec.model.dto.SmartExporterContracts.ReportSection;
import com.example.smartrec.model.dto.SmartExporterContracts.RenameTemplateRequest;
import com.example.smartrec.model.dto.SmartExporterContracts.TemplateAnalysisResponse;
import com.example.smartrec.model.dto.SmartExporterContracts.TemplateField;
import com.example.smartrec.model.dto.SmartExporterContracts.TemplateFieldMapping;
import com.example.smartrec.model.dto.SmartExporterContracts.TemplateStructureElement;
import com.example.smartrec.model.dto.SmartExporterContracts.TemplateMappingResponse;
import com.example.smartrec.model.dto.SmartExporterContracts.TemplateSummary;
import com.example.smartrec.repository.MeetingSlideRepository;
import com.example.smartrec.repository.ObjectAuditLogRepository;
import com.example.smartrec.repository.ObjectRegistryRepository;
import com.example.smartrec.repository.TranscriptRepository;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.service.LocalLLMAdapterClient;
import com.example.smartrec.service.MeetingService;
import com.example.smartrec.service.MinioService;
import com.example.smartrec.service.SmartExporterService;
import com.example.smartrec.service.WordExporterService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class SmartExporterServiceImpl implements SmartExporterService {
    private static final Logger log = LoggerFactory.getLogger(SmartExporterServiceImpl.class);
    private static final String TEMPLATE_MIME =
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    private static final int MAX_PROMPT_LENGTH = 3000;
    private static final int MAX_CONTEXT_CHARS = 24000;
    private static final int MAX_CONTEXT_ITEMS = 60;
    private static final int MAX_ITEM_CHARS = 1800;
    private static final Pattern SAFE_NAME = Pattern.compile("[\\p{L}\\p{N} ._()\\-]{1,100}");

    private final MeetingService meetingService;
    private final ReviewedMeetingReportReader reportReader;
    private final ObjectRegistryRepository registryRepository;
    private final ObjectAuditLogRepository auditLogRepository;
    private final MinioService minioService;
    private final UserRepository userRepository;
    private final TranscriptRepository transcriptRepository;
    private final MeetingSlideRepository slideRepository;
    private final DocxTemplateDocumentService docxDocumentService;
    private final WordExporterService wordExporterService;
    private final LocalLLMAdapterClient localLLMAdapterClient;
    private final ObjectMapper objectMapper;

    @Value("${smartrec.export.template-max-upload-bytes:10485760}")
    private long maxUploadBytes;

    @Override
    public CustomReportResponse generateCustomReport(UUID meetingId, String prompt) {
        if (prompt == null || prompt.isBlank() || prompt.strip().length() > MAX_PROMPT_LENGTH) {
            throw badRequest("CUSTOM_REPORT_PROMPT_INVALID", "Yêu cầu báo cáo phải có từ 1 đến 3000 ký tự");
        }
        var report = reportReader.read(meetingId, "CUSTOM_REPORT");
        List<CustomTaskEvidence> evidence = buildEvidence(report);
        CustomTaskResponse generated = infer(report.reviewedJobId(), meetingId, "CUSTOM_REPORT", prompt.strip(),
                evidence, null);
        requireResponse(generated, report.reviewedJobId(), meetingId, "CUSTOM_REPORT");
        JsonNode result = generated.result();
        List<ReportSection> sections = new ArrayList<>();
        for (JsonNode item : result.path("sections")) {
            List<String> sourceRefs = textArray(item.path("sourceRefs"));
            sections.add(new ReportSection(item.path("heading").asText(), item.path("content").asText(), sourceRefs));
        }
        if (sections.isEmpty() || sections.stream().anyMatch(section ->
                section.heading().isBlank() || section.content().isBlank()
                        || section.sourceRefs().isEmpty()
                        || section.sourceRefs().stream().anyMatch(ref -> !allowedRefs(evidence).contains(ref)))) {
            throw upstreamInvalid();
        }
        return new CustomReportResponse(meetingId, report.reviewedJobId(), "DRAFT_REQUIRES_USER_CONFIRMATION",
                List.copyOf(sections), textArray(result.path("missingInformation")),
                generated.modelIdentifier(), generated.modelConfigVersion());
    }

    @Override
    public List<TemplateSummary> listTemplates(UUID meetingId) {
        User owner = requireMeetingOwner(meetingId);
        return registryRepository.findTop100ByOwnerIdAndArtifactTypeAndStateOrderByCreatedAtDesc(
                        owner.getId(), ArtifactType.USER_TEMPLATE, ObjectState.READY)
                .stream().map(this::toTemplateSummary).toList();
    }

    @Override
    @Transactional
    public TemplateSummary uploadTemplate(UUID meetingId, MultipartFile file, String name) {
        User owner = requireMeetingOwner(meetingId);
        String displayName = validateName(name);
        if (file == null || file.isEmpty() || file.getSize() > maxUploadBytes) {
            throw badRequest("TEMPLATE_UPLOAD_SIZE_INVALID", "DOCX phải có kích thước từ 1 đến 10 MB");
        }
        String originalName = safeOriginalName(file.getOriginalFilename());
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException ex) {
            throw badRequest("TEMPLATE_UPLOAD_INVALID", "Không thể đọc tệp biểu mẫu");
        }
        DocxTemplateDocumentService.Analysis analysis = docxDocumentService.analyze(bytes, originalName, maxUploadBytes);
        if (analysis.fields().isEmpty() && analysis.actionItemTable() == null) {
            throw badRequest("TEMPLATE_STRUCTURE_UNSUPPORTED", "DOCX chưa có trường hoặc bảng được hỗ trợ để điền");
        }

        UUID id = UUID.randomUUID();
        String objectKey = "user-templates/" + owner.getId() + "/" + id + ".docx";
        ObjectRegistry registry = ObjectRegistry.builder()
                .bucket(minioService.getBucketName())
                .objectKey(objectKey)
                .artifactType(ArtifactType.USER_TEMPLATE)
                .state(ObjectState.PENDING)
                .ownerId(owner.getId())
                .meetingId(null)
                .jobId(null)
                .metadata(writeMetadata(displayName, originalName))
                .build();
        registry = registryRepository.saveAndFlush(registry);
        audit(registry, null, ObjectState.PENDING, owner.getId(), "USER_TEMPLATE_UPLOAD_STARTED");
        registry.setState(ObjectState.UPLOADING);
        registryRepository.saveAndFlush(registry);
        audit(registry, ObjectState.PENDING, ObjectState.UPLOADING, owner.getId(), "USER_TEMPLATE_UPLOAD_IN_PROGRESS");
        boolean stored = false;
        try {
            minioService.upLoad(file, objectKey);
            stored = true;
            if (!minioService.objectExists(objectKey) || minioService.getObjectSize(objectKey) != bytes.length) {
                throw new IllegalStateException("stored template size mismatch");
            }
            registry.setSizeBytes((long) bytes.length);
            registry.setChecksum(sha256(bytes));
            registry.setMimeType(TEMPLATE_MIME);
            registry.setState(ObjectState.READY);
            registry = registryRepository.saveAndFlush(registry);
            audit(registry, ObjectState.UPLOADING, ObjectState.READY, owner.getId(), "USER_TEMPLATE_READY");
        } catch (Exception ex) {
            if (stored) {
                try { minioService.delete(objectKey); } catch (Exception ignored) { /* Registry transaction remains fail-closed. */ }
            }
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "TEMPLATE_STORAGE_UNAVAILABLE",
                    "Không thể lưu biểu mẫu vào kho lưu trữ");
        }
        return toTemplateSummary(registry);
    }

    @Override
    @Transactional
    public TemplateSummary renameTemplate(UUID meetingId, UUID templateId, RenameTemplateRequest request) {
        User owner = requireMeetingOwner(meetingId);
        ObjectRegistry template = requireTemplate(owner.getId(), templateId);
        String name = validateName(request == null ? null : request.name());
        Map<String, Object> metadata = readMetadata(template.getMetadata());
        metadata.put("name", name);
        template.setMetadata(writeMetadata(metadata));
        template = registryRepository.saveAndFlush(template);
        audit(template, ObjectState.READY, ObjectState.READY, owner.getId(), "USER_TEMPLATE_RENAMED");
        return toTemplateSummary(template);
    }

    @Override
    @Transactional
    public void deleteTemplate(UUID meetingId, UUID templateId) {
        User owner = requireMeetingOwner(meetingId);
        ObjectRegistry template = requireTemplate(owner.getId(), templateId);
        template.setState(ObjectState.MARKED_FOR_DELETION);
        template.setDeletedAt(Instant.now());
        registryRepository.saveAndFlush(template);
        audit(template, ObjectState.READY, ObjectState.MARKED_FOR_DELETION, owner.getId(), "USER_TEMPLATE_DELETED");
        try {
            minioService.delete(template.getObjectKey());
        } catch (Exception ex) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "TEMPLATE_STORAGE_UNAVAILABLE",
                    "Không thể xóa biểu mẫu khỏi kho lưu trữ");
        }
    }

    @Override
    public TemplateAnalysisResponse analyzeTemplate(UUID meetingId, UUID templateId) {
        User owner = requireMeetingOwner(meetingId);
        ObjectRegistry template = requireTemplate(owner.getId(), templateId);
        byte[] bytes = loadTemplate(template);
        DocxTemplateDocumentService.Analysis analysis = docxDocumentService.analyze(
                bytes, metadataValue(template, "originalFileName"), maxUploadBytes);
        return new TemplateAnalysisResponse(templateId, toFields(analysis.fields()),
                analysis.structure().stream().map(item -> new TemplateStructureElement(item.elementType(),
                        item.location(), item.text(), item.heading())).toList(),
                analysis.actionItemTable() != null, analysis.warnings());
    }

    @Override
    public TemplateMappingResponse mapTemplate(UUID meetingId, UUID templateId) {
        var report = reportReader.read(meetingId, "TEMPLATE_MAPPING");
        User owner = currentUser();
        ObjectRegistry template = requireTemplate(owner.getId(), templateId);
        DocxTemplateDocumentService.Analysis analysis = docxDocumentService.analyze(
                loadTemplate(template), metadataValue(template, "originalFileName"), maxUploadBytes);
        List<TemplateFieldCandidate> candidates = analysis.fields().stream()
                .map(field -> new TemplateFieldCandidate(field.fieldId(), field.label(), field.location(),
                        field.fieldType(), field.section()))
                .toList();
        if (candidates.isEmpty()) {
            return new TemplateMappingResponse(templateId, report.reviewedJobId(), List.of(),
                    analysis.actionItemTable() == null ? List.of("NO_SUPPORTED_FILLABLE_FIELDS") : List.of(),
                    null, null);
        }
        List<CustomTaskEvidence> evidence = buildEvidence(report);
        CustomTaskResponse generated = infer(report.reviewedJobId(), meetingId, "TEMPLATE_MAPPING",
                "Map each listed form field to supported meeting evidence. Do not fill unsupported fields.",
                evidence, candidates);
        requireResponse(generated, report.reviewedJobId(), meetingId, "TEMPLATE_MAPPING");
        JsonNode result = generated.result();
        List<TemplateFieldMapping> mappings = validateMappingResult(
                result, candidates, Set.copyOf(allowedRefs(evidence)));
        return new TemplateMappingResponse(templateId, report.reviewedJobId(), List.copyOf(mappings),
                textArray(result.path("missingInformation")), generated.modelIdentifier(), generated.modelConfigVersion());
    }

    static List<TemplateFieldMapping> validateMappingResult(JsonNode result,
            List<TemplateFieldCandidate> candidates, Set<String> allowedSourceRefs) {
        if (result == null || !"smartrec.template-mapping.v1".equals(result.path("schemaVersion").asText())
                || !result.path("mappings").isArray() || candidates == null || allowedSourceRefs == null) {
            throw upstreamInvalid();
        }
        Set<String> expectedFieldIds = new java.util.HashSet<>();
        candidates.forEach(candidate -> expectedFieldIds.add(candidate.fieldId()));
        if (expectedFieldIds.size() != candidates.size()) throw upstreamInvalid();

        List<TemplateFieldMapping> mappings = new ArrayList<>();
        Set<String> returnedFieldIds = new java.util.HashSet<>();
        for (JsonNode item : result.path("mappings")) {
            JsonNode fieldIdNode = item.path("fieldId");
            JsonNode statusNode = item.path("status");
            JsonNode refsNode = item.path("sourceRefs");
            JsonNode valueNode = item.path("value");
            if (!item.isObject() || !fieldIdNode.isTextual() || !statusNode.isTextual()
                    || !refsNode.isArray()) throw upstreamInvalid();

            String fieldId = fieldIdNode.asText();
            String status = statusNode.asText();
            if (!expectedFieldIds.contains(fieldId) || !returnedFieldIds.add(fieldId)) throw upstreamInvalid();
            List<String> refs = new ArrayList<>();
            for (JsonNode ref : refsNode) {
                if (!ref.isTextual() || !allowedSourceRefs.contains(ref.asText())) throw upstreamInvalid();
                refs.add(ref.asText());
            }
            if (refs.size() != new java.util.HashSet<>(refs).size()) throw upstreamInvalid();

            String value;
            if (valueNode.isNull() || valueNode.isMissingNode()) value = null;
            else if (valueNode.isTextual() && valueNode.asText().length() <= 2000) value = valueNode.asText();
            else throw upstreamInvalid();
            boolean validStatus = switch (status) {
                case "MAPPED" -> value != null && !value.isBlank() && !refs.isEmpty();
                case "MISSING" -> value == null && refs.isEmpty();
                case "AMBIGUOUS", "NEEDS_CONFIRMATION" -> true;
                default -> false;
            };
            if (!validStatus) throw upstreamInvalid();
            mappings.add(new TemplateFieldMapping(fieldId, value, status, List.copyOf(refs)));
        }
        if (mappings.size() != expectedFieldIds.size() || !returnedFieldIds.equals(expectedFieldIds)) {
            throw upstreamInvalid();
        }
        return List.copyOf(mappings);
    }

    @Override
    public MeetingService.MeetingDownloadFile exportTemplate(UUID meetingId, UUID templateId,
            ApprovedTemplateExportRequest request) {
        var report = reportReader.read(meetingId, "TEMPLATE_EXPORT");
        User owner = currentUser();
        ObjectRegistry template = requireTemplate(owner.getId(), templateId);
        byte[] original = loadTemplate(template);
        String fileName = metadataValue(template, "originalFileName");
        Map<String, String> approved = new LinkedHashMap<>();
        if (request != null && request.fields() != null) {
            for (ApprovedField field : request.fields()) {
                if (approved.putIfAbsent(field.fieldId(), field.value()) != null) {
                    throw badRequest("TEMPLATE_FIELD_DUPLICATE", "Trường biểu mẫu bị lặp");
                }
            }
        }
        byte[] content = docxDocumentService.fill(original, fileName, maxUploadBytes, approved,
                report.actionItems(), wordExporterService);
        String templateName = metadataValue(template, "name");
        String safeName = safeDownloadName(templateName, meetingId);
        return new MeetingService.MeetingDownloadFile(safeName, TEMPLATE_MIME,
                (long) content.length, new java.io.ByteArrayInputStream(content));
    }

    private CustomTaskResponse infer(UUID jobId, UUID meetingId, String type, String prompt,
            List<CustomTaskEvidence> evidence, List<TemplateFieldCandidate> fields) {
        UUID requestId = UUID.randomUUID();
        try {
            CustomTaskResponse response = localLLMAdapterClient.generateCustomTask(new CustomTaskRequest(
                    "smartrec.custom-task.v1", requestId, jobId, meetingId, type, prompt,
                    evidence, fields, null, null));
            if (response == null || !requestId.equals(response.requestId())) throw upstreamInvalid();
            return response;
        } catch (LocalLLMAdapterClient.AdapterException ex) {
            log.warn("AI Engine custom-task failed: taskType={} requestId={} upstreamStatus={} code={}",
                    type, requestId, ex.getUpstreamStatus(), ex.getCode());
            HttpStatus status = "LOCAL_ADAPTER_UNAVAILABLE".equals(ex.getCode())
                    || "AI_ENGINE_UNAVAILABLE".equals(ex.getCode())
                    ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.BAD_GATEWAY;
            throw new BusinessException(status, "CUSTOM_AI_TASK_FAILED", "Không thể hoàn thành yêu cầu AI nội bộ");
        } catch (BusinessException ex) {
            log.warn("AI Engine custom-task rejected response: taskType={} requestId={} status={} code={}",
                    type, requestId, ex.getStatus().value(), ex.getCode());
            throw ex;
        }
    }

    private List<CustomTaskEvidence> buildEvidence(ReviewedMeetingReportReader.ReviewedMeetingReport report) {
        if (report.reviewedJobId() == null || report.summaryId() == null) {
            throw new BusinessException(HttpStatus.CONFLICT, "REVIEW_CONTEXT_UNAVAILABLE",
                    "Không thể tạo báo cáo nếu thiếu phiên bản Review-Save");
        }
        List<CustomTaskEvidence> items = new ArrayList<>();
        StringBuilder summaryText = new StringBuilder("Human-reviewed summary: ")
                .append(report.executiveSummary());
        summaryText.append("\nHuman-reviewed action items: ");
        for (var action : report.actionItems()) {
            summaryText.append("\n- ").append(action.title()).append(" | assignee=")
                    .append(action.assigneeName()).append(" | deadline=").append(action.deadline());
        }
        if (report.structuredSummary() != null && !report.structuredSummary().isNull()) {
            summaryText.append("\nAI structured output (not human-reviewed): ")
                    .append(report.structuredSummary());
        }
        items.add(new CustomTaskEvidence("SUMMARY", report.summaryId(), null, 0L, 0L,
                truncate(summaryText.toString(), 10000)));

        List<Transcript> transcripts = transcriptRepository.findByProcessingJobIdOrderByStartTimeMsAsc(
                report.reviewedJobId()).stream().filter(item -> {
                    if (!report.meetingId().equals(item.getMeetingId())) {
                        throw new BusinessException(HttpStatus.CONFLICT, "REPORT_CONTEXT_SCOPE_MISMATCH",
                                "Dữ liệu transcript không thuộc cùng cuộc họp");
                    }
                    return true;
                }).toList();
        List<MeetingSlide> slides = slideRepository.findByMeetingIdAndJobIdOrderByTimestampMsAsc(
                report.meetingId(), report.reviewedJobId()).stream()
                .filter(item -> item.getOcrText() != null && !item.getOcrText().isBlank()).toList();
        int maxSourceItems = MAX_CONTEXT_ITEMS - 1;
        List<Transcript> sampledTranscripts = evenlySample(transcripts, Math.min(36, maxSourceItems));
        List<MeetingSlide> sampledSlides = evenlySample(slides, Math.max(0, maxSourceItems - sampledTranscripts.size()));
        int remaining = MAX_CONTEXT_CHARS - items.get(0).text().length();
        for (Transcript transcript : sampledTranscripts) {
            if (remaining < 100) break;
            String text = truncate(transcript.getTextContent(), Math.min(MAX_ITEM_CHARS, remaining));
            if (text.isBlank()) continue;
            items.add(new CustomTaskEvidence("TRANSCRIPT", transcript.getId(), transcript.getSpeakerId(),
                    Math.max(0L, transcript.getStartTimeMs()), Math.max(transcript.getStartTimeMs(), transcript.getEndTimeMs()), text));
            remaining -= text.length();
        }
        for (MeetingSlide slide : sampledSlides) {
            if (remaining < 100 || items.size() >= MAX_CONTEXT_ITEMS) break;
            String text = truncate(slide.getOcrText(), Math.min(MAX_ITEM_CHARS, remaining));
            if (text.isBlank()) continue;
            items.add(new CustomTaskEvidence("SLIDE_OCR", slide.getSlideId(), null,
                    Math.max(0L, slide.getTimestampMs()), Math.max(0L, slide.getTimestampMs()), text));
            remaining -= text.length();
        }
        return List.copyOf(items);
    }

    private static <T> List<T> evenlySample(List<T> values, int limit) {
        if (limit <= 0 || values.isEmpty()) return List.of();
        if (values.size() <= limit) return values;
        List<T> selected = new ArrayList<>(limit);
        for (int index = 0; index < limit; index++) {
            int sourceIndex = (int) Math.floor((double) index * (values.size() - 1) / Math.max(1, limit - 1));
            selected.add(values.get(sourceIndex));
        }
        return selected.stream().distinct().toList();
    }

    private static String truncate(String value, int max) {
        if (value == null) return "";
        if (value.length() <= max) return value;
        return value.substring(0, Math.max(0, max - 14)) + " [TRUNCATED]";
    }

    private static List<String> allowedRefs(List<CustomTaskEvidence> evidence) {
        List<CustomTaskEvidence> ordered = evidence.stream()
                .sorted(Comparator.comparing(CustomTaskEvidence::startTimeMs)
                        .thenComparing(item -> item.sourceId().toString()))
                .toList();
        List<String> refs = new ArrayList<>(ordered.size());
        for (int index = 0; index < ordered.size(); index++) refs.add("S" + (index + 1));
        return List.copyOf(refs);
    }

    private void requireResponse(CustomTaskResponse response, UUID jobId, UUID meetingId, String taskType) {
        if (response == null || !"smartrec.custom-task.v1".equals(response.contractVersion())
                || !Objects.equals(response.jobId(), jobId) || !Objects.equals(response.meetingId(), meetingId)
                || !Objects.equals(response.taskType(), taskType) || !"LOCAL".equals(response.provider())
                || !"SUCCESS".equals(response.status()) || response.result() == null
                || response.modelIdentifier() == null || response.modelConfigVersion() == null) {
            throw upstreamInvalid();
        }
    }

    private User requireMeetingOwner(UUID meetingId) {
        meetingService.getMeeting(meetingId);
        return currentUser();
    }

    private User currentUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication.getAuthorities().stream().anyMatch(authority -> "ROLE_GUEST".equals(authority.getAuthority()))) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Yêu cầu đăng nhập chủ sở hữu");
        }
        String identifier = authentication.getName();
        return userRepository.findByEmailOrPhone(identifier, identifier).orElseThrow(() ->
                new BusinessException(HttpStatus.UNAUTHORIZED, "USER_NOT_FOUND", "Không tìm thấy người dùng đăng nhập"));
    }

    private ObjectRegistry requireTemplate(UUID ownerId, UUID templateId) {
        ObjectRegistry template = registryRepository.findById(templateId)
                .filter(item -> ownerId.equals(item.getOwnerId())
                        && item.getArtifactType() == ArtifactType.USER_TEMPLATE
                        && item.getState() == ObjectState.READY)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND,
                        "USER_TEMPLATE_NOT_FOUND", "Không tìm thấy biểu mẫu của người dùng"));
        return template;
    }

    private byte[] loadTemplate(ObjectRegistry template) {
        if (!Objects.equals(template.getBucket(), minioService.getBucketName())
                || template.getSizeBytes() == null || template.getSizeBytes() <= 0
                || template.getSizeBytes() > maxUploadBytes) {
            throw new BusinessException(HttpStatus.CONFLICT, "USER_TEMPLATE_STORAGE_INVALID",
                    "Metadata của biểu mẫu không hợp lệ");
        }
        try (InputStream input = minioService.getObject(template.getObjectKey())) {
            byte[] bytes = input.readNBytes((int) maxUploadBytes + 1);
            if (bytes.length != template.getSizeBytes() || bytes.length > maxUploadBytes
                    || !sha256(bytes).equals(template.getChecksum())) {
                throw new BusinessException(HttpStatus.CONFLICT, "USER_TEMPLATE_INTEGRITY_FAILED",
                        "Không thể xác minh tính toàn vẹn của biểu mẫu");
            }
            return bytes;
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "TEMPLATE_STORAGE_UNAVAILABLE",
                    "Không thể đọc biểu mẫu từ kho lưu trữ");
        }
    }

    private TemplateSummary toTemplateSummary(ObjectRegistry registry) {
        Map<String, Object> metadata = readMetadata(registry.getMetadata());
        return new TemplateSummary(registry.getId(), Objects.toString(metadata.get("name"), "Biểu mẫu"),
                Objects.toString(metadata.get("originalFileName"), "template.docx"),
                registry.getSizeBytes() == null ? 0 : registry.getSizeBytes(),
                registry.getCreatedAt());
    }

    private List<TemplateField> toFields(List<DocxTemplateDocumentService.Field> fields) {
        return fields.stream().map(item -> new TemplateField(item.fieldId(), item.label(),
                item.location(), item.fieldType(), item.section())).toList();
    }

    private Map<String, Object> readMetadata(String raw) {
        if (raw == null || raw.isBlank()) return new LinkedHashMap<>();
        try { return new LinkedHashMap<>(objectMapper.readValue(raw, new TypeReference<Map<String, Object>>() {})); }
        catch (IOException ex) { throw new BusinessException(HttpStatus.CONFLICT,
                "USER_TEMPLATE_METADATA_INVALID", "Metadata của biểu mẫu không hợp lệ"); }
    }

    private String writeMetadata(String name, String originalName) {
        return writeMetadata(Map.of("name", name, "originalFileName", originalName));
    }

    private String writeMetadata(Map<String, Object> metadata) {
        try { return objectMapper.writeValueAsString(metadata); }
        catch (IOException ex) { throw new IllegalStateException("Template metadata serialization failed", ex); }
    }

    private String metadataValue(ObjectRegistry template, String key) {
        return Objects.toString(readMetadata(template.getMetadata()).get(key), "template.docx");
    }

    private void audit(ObjectRegistry registry, ObjectState from, ObjectState to, UUID actor, String reason) {
        auditLogRepository.save(ObjectAuditLog.builder().objectId(registry.getId()).fromState(from)
                .toState(to).performedBy(actor).reason(reason).contextMetadata("{\"scope\":\"user-template\"}")
                .build());
    }

    private static String validateName(String value) {
        if (value == null || !SAFE_NAME.matcher(value.strip()).matches()) {
            throw badRequest("TEMPLATE_NAME_INVALID", "Tên biểu mẫu chỉ được dài tối đa 100 ký tự");
        }
        return value.strip();
    }

    private static String safeOriginalName(String value) {
        String basename = value == null ? "template.docx" : value.replace('\\', '/');
        basename = basename.substring(basename.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}]", "_");
        if (!basename.toLowerCase().endsWith(".docx") || basename.length() > 180) {
            throw badRequest("TEMPLATE_DOCX_INVALID", "Tên tệp biểu mẫu phải có đuôi .docx");
        }
        return basename;
    }

    private static String safeDownloadName(String displayName, UUID meetingId) {
        String safe = (displayName == null ? "template" : displayName).replaceAll("[^\\p{L}\\p{N}._-]+", "_");
        return "meeting-" + meetingId.toString().substring(0, 8) + "-" + safe + ".docx";
    }

    private static String sha256(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException("SHA-256 unavailable", ex); }
    }

    private static List<String> textArray(JsonNode node) {
        if (node == null || !node.isArray()) return List.of();
        List<String> values = new ArrayList<>();
        node.forEach(item -> { if (item.isTextual()) values.add(item.asText()); });
        return List.copyOf(values);
    }

    private static BusinessException badRequest(String code, String message) {
        return new BusinessException(HttpStatus.BAD_REQUEST, code, message);
    }

    private static BusinessException upstreamInvalid() {
        return new BusinessException(HttpStatus.BAD_GATEWAY, "CUSTOM_AI_RESULT_INVALID",
                "AI Engine trả về nội dung không hợp lệ");
    }
}
