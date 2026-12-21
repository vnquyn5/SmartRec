package com.example.smartrec.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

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
import com.fasterxml.jackson.databind.ObjectMapper;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ArtifactRegistryServiceTest {
    @Mock private ObjectRegistryRepository registryRepository;
    @Mock private ObjectAuditLogRepository auditLogRepository;
    @Mock private JobRepository jobRepository;
    @Mock private MeetingRepository meetingRepository;
    @Mock private MediaFileRepository mediaFileRepository;
    @Mock private MinioService minioService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private ArtifactRegistryService service;
    private UUID meetingId;
    private UUID jobId;
    private UUID mediaId;
    private UUID ownerId;
    private UUID executionId;
    private byte[] bytes;
    private ArtifactRegistrationRequest request;

    @BeforeEach
    void setUp() throws Exception {
        service = new ArtifactRegistryService(registryRepository, auditLogRepository, jobRepository,
                meetingRepository, mediaFileRepository, minioService, objectMapper);
        ReflectionTestUtils.setField(service, "mediaBucket", "smartrec-media");
        meetingId = UUID.randomUUID();
        jobId = UUID.randomUUID();
        mediaId = UUID.randomUUID();
        ownerId = UUID.randomUUID();
        executionId = UUID.randomUUID();
        bytes = "verified OCR".getBytes(StandardCharsets.UTF_8);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        String key = "meetings/" + meetingId + "/jobs/" + jobId
                + "/ocr/ocr.postprocessed." + digest + ".json";
        request = new ArtifactRegistrationRequest(meetingId, jobId, idempotencyKey(digest), "OCR",
                "normalized-ocr", "paddleocr", "3.7.0", List.of(digest), "1", null,
                List.of(), digest, "smartrec-media", key, (long) bytes.length, "application/json");

        Job job = Job.builder().id(jobId).meetingId(meetingId).mediaFileId(mediaId)
                .executionId(executionId).leaseExpiresAt(Instant.now().plusSeconds(60))
                .status(JobStatus.RUNNING).currentStage(PipelineStage.OUTPUT).build();
        Meeting meeting = Meeting.builder().id(meetingId).workspace_id(ownerId).media_file_id(mediaId)
                .active_job_id(jobId).build();
        MediaFile media = MediaFile.builder().id(mediaId).workspace_id(ownerId).uploaded_by(ownerId)
                .status(MediaFileStatus.UPLOADED).build();
        when(jobRepository.findByIdForUpdate(jobId)).thenReturn(Optional.of(job));
        when(meetingRepository.findByIdForUpdate(meetingId)).thenReturn(Optional.of(meeting));
        when(mediaFileRepository.findById(mediaId)).thenReturn(Optional.of(media));
        when(minioService.getObject("smartrec-media", key))
                .thenAnswer(invocation -> new ByteArrayInputStream(bytes));
        when(registryRepository.findByArtifactIntentKey(request.idempotencyKey())).thenReturn(Optional.empty());
        when(registryRepository.findByBucketAndObjectKey("smartrec-media", key)).thenReturn(Optional.empty());
        when(registryRepository.saveAndFlush(any(ObjectRegistry.class))).thenAnswer(invocation -> {
            ObjectRegistry saved = invocation.getArgument(0);
            saved.setId(UUID.randomUUID());
            return saved;
        });
    }

    @Test
    void registersOnlyVerifiedJobOwnedArtifactAndWritesAudit() {
        var response = service.register(executionId, request);

        assertEquals(meetingId, response.meetingId());
        assertEquals(jobId, response.jobId());
        assertEquals(ArtifactRegistrationResponse.RegistrationOutcome.REGISTERED,
                response.registrationOutcome());
        ArgumentCaptor<ObjectRegistry> objectCaptor = ArgumentCaptor.forClass(ObjectRegistry.class);
        verify(registryRepository).saveAndFlush(objectCaptor.capture());
        ObjectRegistry stored = objectCaptor.getValue();
        assertEquals(ownerId, stored.getOwnerId());
        assertEquals(ObjectState.READY, stored.getState());
        assertEquals(request.idempotencyKey(), stored.getArtifactIntentKey());
        ArgumentCaptor<ObjectAuditLog> auditCaptor = ArgumentCaptor.forClass(ObjectAuditLog.class);
        verify(auditLogRepository).save(auditCaptor.capture());
        assertEquals("AI_ARTIFACT_REGISTERED", auditCaptor.getValue().getReason());
        assertEquals(null, auditCaptor.getValue().getPerformedBy());
    }

    @Test
    void repeatedRegistrationWithSameIntentReturnsExistingArtifactWithoutDuplicateAudit() throws Exception {
        UUID artifactId = UUID.randomUUID();
        ObjectRegistry existing = ObjectRegistry.builder()
                .id(artifactId)
                .bucket(request.bucket())
                .objectKey(request.objectKey())
                .sizeBytes(request.sizeBytes())
                .checksum(request.sha256())
                .mimeType(request.mimeType())
                .artifactType(ArtifactType.OCR_RESULT)
                .state(ObjectState.READY)
                .ownerId(ownerId)
                .meetingId(meetingId)
                .jobId(jobId)
                .artifactIntentKey(request.idempotencyKey())
                .metadata(metadataFor(request))
                .build();
        when(registryRepository.findByArtifactIntentKey(request.idempotencyKey()))
                .thenReturn(Optional.of(existing));

        var retry = service.register(executionId, request);

        assertEquals(artifactId, retry.artifactId());
        assertEquals(ArtifactRegistrationResponse.RegistrationOutcome.IDEMPOTENT_REPLAY,
                retry.registrationOutcome());
        verify(registryRepository, never()).saveAndFlush(any());
        verify(auditLogRepository, never()).save(any(ObjectAuditLog.class));
    }

    @Test
    void rejectsWorkspaceAndUploaderMismatchBeforeReadingStorage() throws Exception {
        UUID foreignWorkspace = UUID.randomUUID();
        when(meetingRepository.findByIdForUpdate(meetingId)).thenReturn(Optional.of(
                Meeting.builder().id(meetingId).workspace_id(foreignWorkspace).media_file_id(mediaId)
                        .active_job_id(jobId).build()));

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.register(executionId, request));

        assertEquals("ARTIFACT_JOB_OWNERSHIP_OR_LEASE_INVALID", error.getCode());
        verify(minioService, never()).getObject(any(), any());
        verify(registryRepository, never()).saveAndFlush(any());
    }

    @Test
    void rejectsStaleExecutionLeaseBeforeRegistering() {
        when(jobRepository.findByIdForUpdate(jobId)).thenReturn(Optional.of(Job.builder()
                .id(jobId).meetingId(meetingId).mediaFileId(mediaId).executionId(UUID.randomUUID())
                .leaseExpiresAt(Instant.now().plusSeconds(60)).status(JobStatus.RUNNING)
                .currentStage(PipelineStage.OUTPUT).build()));

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.register(executionId, request));

        assertEquals(HttpStatus.CONFLICT, error.getStatus());
        verify(registryRepository, never()).saveAndFlush(any());
    }

    @Test
    void rejectsBytesThatDoNotMatchDeclaredChecksumAndSize() throws Exception {
        when(minioService.getObject("smartrec-media", request.objectKey()))
                .thenReturn(new ByteArrayInputStream("tampered".getBytes(StandardCharsets.UTF_8)));

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.register(executionId, request));

        assertEquals("ARTIFACT_OBJECT_INTEGRITY_MISMATCH", error.getCode());
        verify(registryRepository, never()).saveAndFlush(any());
    }

    @Test
    void rejectsOversizedArtifactBeforeReadingStorage() throws Exception {
        long tooLarge = ArtifactRegistrationRequest.MAX_ARTIFACT_SIZE_BYTES + 1;
        ArtifactRegistrationRequest oversized = new ArtifactRegistrationRequest(
                request.meetingId(), request.jobId(), request.idempotencyKey(), request.stage(),
                request.outputRole(), request.model(), request.modelVersion(), request.inputIdentities(),
                request.revision(), request.outputIdentity(), request.parentArtifactIds(), request.sha256(),
                request.bucket(), request.objectKey(), tooLarge, request.mimeType());

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.register(executionId, oversized));

        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, error.getStatus());
        assertEquals("ARTIFACT_SIZE_LIMIT_EXCEEDED", error.getCode());
        verify(minioService, never()).getObject(any(), any());
        verify(registryRepository, never()).saveAndFlush(any());
    }

    @Test
    void stopsVerificationAfterDeclaredSizePlusOneByte() throws Exception {
        ByteArrayInputStream oversizedStream = new ByteArrayInputStream(new byte[1024 * 1024]);
        when(minioService.getObject("smartrec-media", request.objectKey())).thenReturn(oversizedStream);

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.register(executionId, request));

        assertEquals("ARTIFACT_OBJECT_INTEGRITY_MISMATCH", error.getCode());
        assertEquals(1024 * 1024 - bytes.length - 1, oversizedStream.available());
        verify(registryRepository, never()).saveAndFlush(any());
    }

    private String idempotencyKey(String digest) throws Exception {
        Map<String, Object> intent = new TreeMap<>();
        intent.put("content_sha256", digest);
        intent.put("input_identities", List.of(digest));
        intent.put("job_id", jobId.toString());
        intent.put("meeting_id", meetingId.toString());
        intent.put("model", "paddleocr");
        intent.put("model_version", "3.7.0");
        intent.put("output_identity", null);
        intent.put("output_role", "normalized-ocr");
        intent.put("owner_reference", null);
        intent.put("parent_artifact_ids", List.of());
        intent.put("revision", "1");
        intent.put("stage", "OCR");
        String canonical = objectMapper.writeValueAsString(intent);
        return "ai-output-v1:" + HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
    }

    private String metadataFor(ArtifactRegistrationRequest value) throws Exception {
        Map<String, Object> metadata = new TreeMap<>();
        metadata.put("inputIdentities", value.inputIdentities().stream().distinct().sorted().toList());
        metadata.put("model", value.model());
        metadata.put("modelVersion", value.modelVersion());
        metadata.put("outputIdentity", value.outputIdentity());
        metadata.put("outputRole", value.outputRole());
        metadata.put("revision", value.revision());
        metadata.put("stage", value.stage());
        return objectMapper.writeValueAsString(metadata);
    }
}
