package com.example.smartrec.service;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.smartrec.entity.Job;
import com.example.smartrec.entity.MediaFile;
import com.example.smartrec.entity.MediaFileStatus;
import com.example.smartrec.entity.Meeting;
import com.example.smartrec.entity.ObjectAuditLog;
import com.example.smartrec.entity.ObjectRegistry;
import com.example.smartrec.enums.ArtifactType;
import com.example.smartrec.enums.JobStatus;
import com.example.smartrec.enums.ObjectState;
import com.example.smartrec.enums.PipelineStage;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.ArtifactRegistrationRequest;
import com.example.smartrec.model.dto.ArtifactRegistrationResponse;
import com.example.smartrec.repository.JobRepository;
import com.example.smartrec.repository.MediaFileRepository;
import com.example.smartrec.repository.MeetingRepository;
import com.example.smartrec.repository.ObjectAuditLogRepository;
import com.example.smartrec.repository.ObjectRegistryRepository;
import com.example.smartrec.service.MinioService;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

/** Trusted Job-scoped registration only; this service provides no management or delete operation. */
@Service
@RequiredArgsConstructor
public class ArtifactRegistryService {
    private static final Pattern SAFE_SEGMENT = Pattern.compile("[A-Za-z0-9._-]{1,255}");
    private final ObjectRegistryRepository registryRepository;
    private final ObjectAuditLogRepository auditLogRepository;
    private final JobRepository jobRepository;
    private final MeetingRepository meetingRepository;
    private final MediaFileRepository mediaFileRepository;
    private final MinioService minioService;
    private final ObjectMapper objectMapper;

    @Value("${minio.bucket-name:smartrec-media}")
    private String mediaBucket;

    @Transactional
    public ArtifactRegistrationResponse register(
            UUID executionId, ArtifactRegistrationRequest request) {
        validateRequest(request);

        // Lock the existing Job row to serialize artifact retries for this execution.
        Job job = jobRepository.findByIdForUpdate(request.jobId())
                .orElseThrow(() -> failure(HttpStatus.NOT_FOUND, "ARTIFACT_JOB_NOT_FOUND"));
        Meeting meeting = meetingRepository.findByIdForUpdate(request.meetingId())
                .orElseThrow(() -> failure(HttpStatus.NOT_FOUND, "ARTIFACT_MEETING_NOT_FOUND"));
        MediaFile media = mediaFileRepository.findById(job.getMediaFileId())
                .orElseThrow(() -> failure(HttpStatus.CONFLICT, "ARTIFACT_JOB_MEDIA_MISSING"));
        UUID ownerId = requireTrustedOwner(job, meeting, media, executionId, request);

        ObjectState objectState = ObjectState.READY;
        String metadata = safeMetadata(request);
        String expectedIntentKey = computeIntentKey(request);
        if (!expectedIntentKey.equals(request.idempotencyKey())) {
            throw failure(HttpStatus.BAD_REQUEST, "ARTIFACT_IDEMPOTENCY_KEY_MISMATCH");
        }

        verifyUploadedObject(request);

        var byIntent = registryRepository.findByArtifactIntentKey(expectedIntentKey);
        if (byIntent.isPresent()) {
            return existingOrConflict(byIntent.get(), request, ownerId, metadata, objectState);
        }
        var byStorageKey = registryRepository.findByBucketAndObjectKey(request.bucket(), request.objectKey());
        if (byStorageKey.isPresent()) {
            return existingOrConflict(byStorageKey.get(), request, ownerId, metadata, objectState);
        }

        UUID parentObjectId = resolveParent(request, ownerId);
        ObjectRegistry object = ObjectRegistry.builder()
                .bucket(request.bucket())
                .objectKey(request.objectKey())
                .sizeBytes(request.sizeBytes())
                .checksum(request.sha256())
                .mimeType(request.mimeType())
                .artifactType(artifactType(request.outputRole()))
                .state(objectState)
                .ownerId(ownerId)
                .meetingId(meeting.getId())
                .jobId(job.getId())
                .parentObjectId(parentObjectId)
                .artifactIntentKey(expectedIntentKey)
                .metadata(metadata)
                .build();
        ObjectRegistry saved = registryRepository.saveAndFlush(object);
        auditLogRepository.save(ObjectAuditLog.builder()
                .objectId(saved.getId())
                .fromState(null)
                .toState(objectState)
                .performedBy(null)
                .reason("AI_ARTIFACT_REGISTERED")
                .contextMetadata(metadata)
                .build());
        return toResponse(saved, ArtifactRegistrationResponse.RegistrationOutcome.REGISTERED);
    }

    private UUID requireTrustedOwner(
            Job job, Meeting meeting, MediaFile media, UUID executionId, ArtifactRegistrationRequest request) {
        Instant now = Instant.now();
        if (!request.meetingId().equals(job.getMeetingId())
                || !meeting.getId().equals(job.getMeetingId())
                || !meeting.getMedia_file_id().equals(job.getMediaFileId())
                || !meeting.getWorkspace_id().equals(media.getUploaded_by())
                || !meeting.getWorkspace_id().equals(media.getWorkspace_id())
                || !MediaFileStatus.UPLOADED.equals(media.getStatus())
                || executionId == null || !executionId.equals(job.getExecutionId())
                || job.getLeaseExpiresAt() == null || !job.getLeaseExpiresAt().isAfter(now)
                || (job.getStatus() != JobStatus.RUNNING && job.getStatus() != JobStatus.PROCESSING)
                || job.getCurrentStage() != PipelineStage.OUTPUT
                || !job.getId().equals(meeting.getActive_job_id())) {
            throw failure(HttpStatus.CONFLICT, "ARTIFACT_JOB_OWNERSHIP_OR_LEASE_INVALID");
        }
        return media.getUploaded_by();
    }

    private void validateRequest(ArtifactRegistrationRequest request) {
        if (request == null || request.meetingId() == null || request.jobId() == null
                || request.inputIdentities() == null || request.parentArtifactIds() == null) {
            throw failure(HttpStatus.BAD_REQUEST, "ARTIFACT_REGISTRATION_INVALID");
        }
        if (request.sizeBytes() == null || request.sizeBytes() <= 0
                || request.sizeBytes() > ArtifactRegistrationRequest.MAX_ARTIFACT_SIZE_BYTES) {
            throw failure(HttpStatus.PAYLOAD_TOO_LARGE, "ARTIFACT_SIZE_LIMIT_EXCEEDED");
        }
        if (!"OCR".equals(request.stage())) {
            throw failure(HttpStatus.BAD_REQUEST, "ARTIFACT_STAGE_UNSUPPORTED");
        }
        boolean normalizedOcr = request.outputIdentity() == null
                && "normalized-ocr".equals(request.outputRole())
                && "paddleocr".equals(request.model())
                && "application/json".equals(request.mimeType())
                && request.objectKey().matches(".*/ocr\\.postprocessed\\.[0-9a-f]{64}\\.json")
                && request.objectKey().endsWith("." + request.sha256() + ".json");
        boolean keyframe = "keyframe-image".equals(request.outputRole())
                && request.outputIdentity() != null
                && "ffmpeg-opencv-keyframe".equals(request.model())
                && "image/jpeg".equals(request.mimeType())
                && request.objectKey().matches(".*/ocr/[0-9a-fA-F-]{36}-[0-9a-f]{64}\\.jpg")
                && request.objectKey().contains("/" + request.outputIdentity() + "-" + request.sha256() + ".jpg");
        if (!normalizedOcr && !keyframe) {
            throw failure(HttpStatus.BAD_REQUEST, "ARTIFACT_TYPE_OR_KEY_INVALID");
        }
        if (request.parentArtifactIds().size() > 1) {
            throw failure(HttpStatus.BAD_REQUEST, "ARTIFACT_LINEAGE_UNSUPPORTED");
        }
        String prefix = "meetings/" + request.meetingId() + "/jobs/" + request.jobId() + "/";
        if (!mediaBucket.equals(request.bucket()) || !request.objectKey().startsWith(prefix)
                || request.objectKey().contains("\\")
                || java.util.Arrays.stream(request.objectKey().split("/", -1))
                        .anyMatch(part -> part.isBlank() || part.equals(".") || part.equals("..")
                                || !SAFE_SEGMENT.matcher(part).matches())
                || request.objectKey().chars().anyMatch(Character::isISOControl)) {
            throw failure(HttpStatus.BAD_REQUEST, "ARTIFACT_STORAGE_SCOPE_INVALID");
        }
    }

    private void verifyUploadedObject(ArtifactRegistrationRequest request) {
        try (InputStream input = minioService.getObject(request.bucket(), request.objectKey())) {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[16 * 1024];
            long actualSize = 0;
            int read;
            while (true) {
                long remaining = request.sizeBytes() - actualSize;
                int readLimit = (int) Math.min(buffer.length, remaining + 1);
                read = input.read(buffer, 0, readLimit);
                if (read == -1) break;
                if (read > remaining) {
                    throw failure(HttpStatus.CONFLICT, "ARTIFACT_OBJECT_INTEGRITY_MISMATCH");
                }
                digest.update(buffer, 0, read);
                actualSize = Math.addExact(actualSize, read);
            }
            String actualSha = HexFormat.of().formatHex(digest.digest());
            if (actualSize != request.sizeBytes() || !actualSha.equals(request.sha256())) {
                throw failure(HttpStatus.CONFLICT, "ARTIFACT_OBJECT_INTEGRITY_MISMATCH");
            }
        } catch (BusinessException error) {
            throw error;
        } catch (Exception error) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "ARTIFACT_STORAGE_VERIFY_FAILED",
                    "Uploaded artifact could not be verified");
        }
    }

    private UUID resolveParent(ArtifactRegistrationRequest request, UUID ownerId) {
        if (request.parentArtifactIds().isEmpty()) return null;
        UUID parentId = request.parentArtifactIds().get(0);
        ObjectRegistry parent = registryRepository.findById(parentId)
                .orElseThrow(() -> failure(HttpStatus.CONFLICT, "ARTIFACT_PARENT_NOT_FOUND"));
        if (!ownerId.equals(parent.getOwnerId()) || !request.meetingId().equals(parent.getMeetingId())
                || !request.jobId().equals(parent.getJobId()) || parent.getState() != ObjectState.READY) {
            throw failure(HttpStatus.CONFLICT, "ARTIFACT_PARENT_SCOPE_MISMATCH");
        }
        return parentId;
    }

    private ArtifactRegistrationResponse existingOrConflict(
            ObjectRegistry existing, ArtifactRegistrationRequest request, UUID ownerId,
            String metadata, ObjectState state) {
        if (existing.getArtifactIntentKey() == null
                || !existing.getArtifactIntentKey().equals(request.idempotencyKey())
                || !existing.getBucket().equals(request.bucket())
                || !existing.getObjectKey().equals(request.objectKey())
                || !Objects.equals(existing.getOwnerId(), ownerId)
                || !Objects.equals(existing.getMeetingId(), request.meetingId())
                || !Objects.equals(existing.getJobId(), request.jobId())
                || existing.getState() != state
                || !existing.getArtifactType().equals(artifactType(request.outputRole()))
                || !java.util.Objects.equals(existing.getSizeBytes(), request.sizeBytes())
                || !java.util.Objects.equals(existing.getChecksum(), request.sha256())
                || !java.util.Objects.equals(existing.getMimeType(), request.mimeType())
                || !java.util.Objects.equals(existing.getMetadata(), metadata)) {
            throw failure(HttpStatus.CONFLICT, "ARTIFACT_IDENTITY_CONFLICT");
        }
        return toResponse(existing, ArtifactRegistrationResponse.RegistrationOutcome.IDEMPOTENT_REPLAY);
    }

    private String safeMetadata(ArtifactRegistrationRequest request) {
        Map<String, Object> metadata = new TreeMap<>();
        metadata.put("stage", request.stage());
        metadata.put("outputRole", request.outputRole());
        metadata.put("model", request.model());
        metadata.put("modelVersion", request.modelVersion());
        metadata.put("revision", request.revision());
        metadata.put("outputIdentity", request.outputIdentity());
        metadata.put("inputIdentities", request.inputIdentities().stream().distinct().sorted().toList());
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (Exception error) {
            throw failure(HttpStatus.BAD_REQUEST, "ARTIFACT_METADATA_INVALID");
        }
    }

    private String computeIntentKey(ArtifactRegistrationRequest request) {
        Map<String, Object> intent = new TreeMap<>();
        intent.put("content_sha256", request.sha256());
        intent.put("input_identities", request.inputIdentities().stream().distinct().sorted().toList());
        intent.put("job_id", request.jobId().toString());
        intent.put("meeting_id", request.meetingId().toString());
        intent.put("model", request.model());
        intent.put("model_version", request.modelVersion());
        intent.put("output_identity", request.outputIdentity());
        intent.put("output_role", request.outputRole());
        intent.put("owner_reference", null);
        intent.put("parent_artifact_ids", request.parentArtifactIds().stream()
                .map(UUID::toString).distinct().sorted().toList());
        intent.put("revision", request.revision());
        intent.put("stage", request.stage());
        try {
            byte[] canonical = objectMapper.writeValueAsString(intent).getBytes(StandardCharsets.UTF_8);
            return "ai-output-v1:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (Exception error) {
            throw failure(HttpStatus.BAD_REQUEST, "ARTIFACT_IDEMPOTENCY_KEY_INVALID");
        }
    }

    private ArtifactType artifactType(String outputRole) {
        return switch (outputRole) {
            case "normalized-ocr" -> ArtifactType.OCR_RESULT;
            case "keyframe-image" -> ArtifactType.KEYFRAME_IMAGE;
            default -> throw failure(HttpStatus.BAD_REQUEST, "ARTIFACT_TYPE_UNSUPPORTED");
        };
    }

    private ArtifactRegistrationResponse toResponse(
            ObjectRegistry object, ArtifactRegistrationResponse.RegistrationOutcome outcome) {
        return new ArtifactRegistrationResponse(object.getId(), object.getMeetingId(), object.getJobId(),
                object.getBucket(), object.getObjectKey(), object.getChecksum(), object.getSizeBytes(),
                object.getMimeType(), outcome);
    }

    private BusinessException failure(HttpStatus status, String code) {
        return new BusinessException(status, code, "Artifact registry rejected the request");
    }
}
