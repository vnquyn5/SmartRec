package com.example.smartrec.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Collections;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;

import com.example.smartrec.entity.MediaFile;
import com.example.smartrec.entity.MediaFileStatus;
import com.example.smartrec.entity.Meeting;
import com.example.smartrec.entity.PendingMediaUpload;
import com.example.smartrec.entity.UploadSession;
import com.example.smartrec.entity.User;
import com.example.smartrec.enums.StorageCleanupTaskType;
import com.example.smartrec.enums.UploadSessionStatus;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.MinioObjectSummary;
import com.example.smartrec.model.dto.PageResponse;
import com.example.smartrec.model.dto.AdminStorageObjectResponse;
import com.example.smartrec.model.dto.StorageCleanupResponse;
import com.example.smartrec.model.dto.StorageOverviewResponse;
import com.example.smartrec.repository.MediaFileRepository;
import com.example.smartrec.repository.MeetingRepository;
import com.example.smartrec.repository.JobRepository;
import com.example.smartrec.repository.ObjectRegistryRepository;
import com.example.smartrec.repository.PendingMediaUploadRepository;
import com.example.smartrec.repository.UploadSessionRepository;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.service.impl.AdminStorageServiceImpl;
import com.example.smartrec.service.impl.TrashServiceImpl;

@ExtendWith(MockitoExtension.class)
class AdminStorageServiceTest {
    @Mock private MediaFileRepository mediaFileRepository;
    @Mock private PendingMediaUploadRepository pendingUploadRepository;
    @Mock private UploadSessionRepository uploadSessionRepository;
    @Mock private MeetingRepository meetingRepository;
    @Mock private JobRepository jobRepository;
    @Mock private ObjectRegistryRepository objectRegistryRepository;
    @Mock private JdbcTemplate jdbcTemplate;
    @Mock private UserRepository userRepository;
    @Mock private MinioService minioService;
    @Mock private TrashService trashService;
    @Mock private ChunkMergeAsyncService chunkMergeAsyncService;
    @Mock private UploadSessionRedisService uploadSessionRedisService;

    private AdminStorageServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new AdminStorageServiceImpl(
                mediaFileRepository,
                pendingUploadRepository,
                uploadSessionRepository,
                meetingRepository,
                userRepository,
                minioService,
                trashService,
                chunkMergeAsyncService,
                uploadSessionRedisService);
    }

    @Test
    void getOverview_computesMetricsAndDetectsMinioOrphans_ignoringActiveUploadChunks() throws Exception {
        Instant now = Instant.now();
        UUID activeSessionId = UUID.randomUUID();
        UUID cancelledSessionId = UUID.randomUUID();

        MediaFile uploadedAudio = MediaFile.builder()
                .id(UUID.randomUUID())
                .workspace_id(UUID.randomUUID())
                .uploaded_by(UUID.randomUUID())
                .original_name("weekly-sync.mp3")
                .object_key("media/weekly-sync.mp3")
                .mime_type("audio/mpeg")
                .file_size_bytes(2_000_000L)
                .status(MediaFileStatus.UPLOADED)
                .created_at(now)
                .build();

        MediaFile expiredTrash = MediaFile.builder()
                .id(UUID.randomUUID())
                .workspace_id(UUID.randomUUID())
                .uploaded_by(UUID.randomUUID())
                .original_name("old-recording.mp4")
                .object_key("media/old-recording.mp4")
                .mime_type("video/mp4")
                .file_size_bytes(5_000_000L)
                .status(MediaFileStatus.TRASHED)
                .purge_at(now.minus(1, ChronoUnit.HOURS))
                .created_at(now)
                .build();

        PendingMediaUpload stalePending = PendingMediaUpload.builder()
                .id(UUID.randomUUID())
                .userId(UUID.randomUUID())
                .objectKey("pending/stale.wav")
                .fileName("stale.wav")
                .fileSizeBytes(1_200_000L)
                .mimeType("audio/wav")
                .status("PENDING")
                .expiresAt(now.minus(2, ChronoUnit.HOURS))
                .build();

        UploadSession activeSession = UploadSession.builder()
                .id(activeSessionId)
                .userId(UUID.randomUUID())
                .totalChunks(10)
                .status(UploadSessionStatus.UPLOADING)
                .build();

        UploadSession cancelledSession = UploadSession.builder()
                .id(cancelledSessionId)
                .userId(UUID.randomUUID())
                .totalChunks(4)
                .status(UploadSessionStatus.CANCELLED)
                .build();

        when(mediaFileRepository.findAll()).thenReturn(List.of(uploadedAudio, expiredTrash));
        when(pendingUploadRepository.findAll()).thenReturn(List.of(stalePending));
        when(uploadSessionRepository.findAll()).thenReturn(List.of(activeSession, cancelledSession));
        when(minioService.getBucketName()).thenReturn("smartrec-media");
        when(minioService.isBucketHealthy()).thenReturn(true);
        when(minioService.listObjectsSummary(anyInt())).thenReturn(List.of(
                new MinioObjectSummary("media/weekly-sync.mp3", 2_000_000L, now, "e1"),
                new MinioObjectSummary("pending/stale.wav", 1_200_000L, now, "e2"),
                new MinioObjectSummary("tmp/" + activeSessionId + "/chunk_0", 512_000L, now, "e3"),
                new MinioObjectSummary("orphan/dangling-ghost.mkv", 3_500_000L, now, "e4")
        ));

        StorageOverviewResponse overview = service.getOverview();

        assertEquals("smartrec-media", overview.bucketName());
        assertTrue(overview.minioConnected());
        assertTrue(overview.bucketHealthy());
        assertEquals(2L, overview.totalFiles());
        assertEquals(7_000_000L, overview.totalSizeBytes());
        assertEquals(1L, overview.uploadedFiles());
        assertEquals(1L, overview.trashedFiles());
        assertEquals(1L, overview.expiredTrashCount());
        assertEquals(1L, overview.pendingUploadsCount());
        assertEquals(1L, overview.stalePendingUploadsCount());
        assertEquals(1L, overview.activeUploadSessionsCount());
        assertEquals(1L, overview.cancelledUploadSessionsCount());
        assertEquals(4L, overview.minioObjectCount());
        assertTrue(overview.minioInventoryComplete());
        assertEquals(5000, overview.minioScanLimit());
        assertEquals(1L, overview.orphanObjectCount());
        assertEquals(3_500_000L, overview.orphanTotalSizeBytes());
    }

    @Test
    void getOverview_degradesGracefullyWhenMinioUnavailable() {
        when(mediaFileRepository.findAll()).thenReturn(List.of());
        when(pendingUploadRepository.findAll()).thenReturn(List.of());
        when(uploadSessionRepository.findAll()).thenReturn(List.of());
        when(minioService.getBucketName()).thenReturn("smartrec-media");
        when(minioService.isBucketHealthy()).thenReturn(false);

        StorageOverviewResponse overview = service.getOverview();

        assertFalse(overview.minioConnected());
        assertFalse(overview.bucketHealthy());
        assertFalse(overview.minioInventoryComplete());
        assertNotNull(overview.minioWarning());
        assertEquals(0L, overview.orphanObjectCount());
    }

    @Test
    void getOverview_marksInventoryIncompleteWhenBoundedScanReachesLimit() throws Exception {
        when(mediaFileRepository.findAll()).thenReturn(List.of());
        when(pendingUploadRepository.findAll()).thenReturn(List.of());
        when(uploadSessionRepository.findAll()).thenReturn(List.of());
        when(minioService.getBucketName()).thenReturn("smartrec-media");
        when(minioService.isBucketHealthy()).thenReturn(true);
        MinioObjectSummary sample = new MinioObjectSummary("media/sample", 1L, Instant.now(), "etag");
        when(minioService.listObjectsSummary(5000)).thenReturn(Collections.nCopies(5000, sample));

        StorageOverviewResponse overview = service.getOverview();

        assertFalse(overview.minioInventoryComplete());
        assertEquals(5000, overview.minioScanLimit());
        assertEquals(5000L, overview.minioObjectCount());
    }

    @Test
    void getOverview_redactsMinioExceptionMessageFromOperationalContract() throws Exception {
        when(mediaFileRepository.findAll()).thenReturn(List.of());
        when(pendingUploadRepository.findAll()).thenReturn(List.of());
        when(uploadSessionRepository.findAll()).thenReturn(List.of());
        when(minioService.getBucketName()).thenReturn("smartrec-media");
        when(minioService.isBucketHealthy()).thenReturn(true);
        when(minioService.listObjectsSummary(5000)).thenThrow(new Exception("token=secret-value"));

        StorageOverviewResponse overview = service.getOverview();

        assertFalse(overview.minioConnected());
        assertFalse(overview.minioInventoryComplete());
        assertEquals("Storage inventory is unavailable.", overview.minioWarning());
        assertFalse(overview.minioWarning().contains("secret-value"));
    }

    @Test
    void listObjects_returnsPagedObjectsWithBatchUploaderLookupAndLinkedMeetingFlag() {
        UUID userId = UUID.randomUUID();
        UUID mediaId = UUID.randomUUID();
        MediaFile mf = MediaFile.builder()
                .id(mediaId)
                .workspace_id(UUID.randomUUID())
                .uploaded_by(userId)
                .original_name("board-meeting.mp4")
                .object_key("media/board-meeting.mp4")
                .mime_type("video/mp4")
                .file_size_bytes(10_485_760L)
                .status(MediaFileStatus.UPLOADED)
                .created_at(Instant.now())
                .build();

        when(mediaFileRepository.adminSearchStorageObjects(eq("UPLOADED"), eq("board"), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(mf)));
        when(userRepository.findAllById(any())).thenReturn(List.of(
                User.builder().id(userId).full_name("Minh Nguyen").email("minh@smartrec.vn").build()));
        when(meetingRepository.findLinkedMediaFileIds(any())).thenReturn(List.of(mediaId));

        PageResponse<AdminStorageObjectResponse> page = service.listObjects(
                "UPLOADED", "board", "file_size_bytes,desc", 0, 10);

        assertEquals(1, page.getContent().size());
        AdminStorageObjectResponse item = page.getContent().get(0);
        assertEquals("Minh Nguyen", item.uploaderName());
        assertEquals("minh@smartrec.vn", item.uploaderEmail());
        assertTrue(item.hasLinkedMeeting());
    }

    @Test
    void deleteStorageObjectBlocksLinkedMeetingWithoutForceAndDelegatesForceToPurgeGuard() {
        UUID mediaId = UUID.randomUUID();
        MediaFile mf = MediaFile.builder()
                .id(mediaId)
                .object_key("media/linked.mp3")
                .status(MediaFileStatus.UPLOADED)
                .file_size_bytes(1024L)
                .build();

        when(mediaFileRepository.findById(mediaId)).thenReturn(Optional.of(mf));
        when(meetingRepository.findByMediaFileId(mediaId)).thenReturn(Optional.of(new Meeting()));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.deleteStorageObject(mediaId, false));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals("MEDIA_LINKED_TO_MEETING", ex.getCode());
        verify(trashService, never()).deleteMinioThenDatabase(any());

        service.deleteStorageObject(mediaId, true);
        verify(trashService).deleteMinioThenDatabase(mf);
    }

    @Test
    void forceDeleteUsesDatabaseCheckedTrashPurgePath() throws Exception {
        UUID mediaId = UUID.randomUUID();
        MediaFile mf = MediaFile.builder()
                .id(mediaId)
                .object_key("media/linked.mp3")
                .status(MediaFileStatus.TRASHED)
                .purge_at(Instant.now().minus(1, ChronoUnit.DAYS))
                .file_size_bytes(1024L)
                .build();
        when(mediaFileRepository.findById(mediaId)).thenReturn(Optional.of(mf));
        when(meetingRepository.findByMediaFileId(mediaId)).thenReturn(Optional.empty());
        when(jobRepository.findByMediaFileId(mediaId)).thenReturn(List.of());
        when(mediaFileRepository.findAllByObjectKey(mf.getObject_key())).thenReturn(List.of(mf));
        when(objectRegistryRepository.existsByObjectKey(mf.getObject_key())).thenReturn(false);
        TrashServiceImpl guardedTrashService = new TrashServiceImpl(
                mediaFileRepository, meetingRepository, userRepository, minioService,
                jobRepository, objectRegistryRepository, jdbcTemplate);
        AdminStorageServiceImpl guardedService = new AdminStorageServiceImpl(
                mediaFileRepository,
                pendingUploadRepository,
                uploadSessionRepository,
                meetingRepository,
                userRepository,
                minioService,
                guardedTrashService,
                chunkMergeAsyncService,
                uploadSessionRedisService);

        guardedService.deleteStorageObject(mediaId, true);

        verify(minioService).delete("media/linked.mp3");
        verify(mediaFileRepository).delete(mf);
    }

    @Test
    void directOrphanDeletionIsBlockedBeforeReferenceScanOrMinioAccess() {
        BusinessException error = assertThrows(
                BusinessException.class,
                () -> service.deleteOrphanObjects(List.of("possibly-shared/artifact.json")));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatus());
        assertEquals("ORPHAN_CLEANUP_POLICY_UNAVAILABLE", error.getCode());
        verifyNoInteractions(minioService, mediaFileRepository, pendingUploadRepository, uploadSessionRepository);
    }

    @Test
    void scheduledOrphanCleanupIsReportedBlockedWithoutScanningOrDeleting() {
        StorageCleanupResponse response = service.runCleanup(StorageCleanupTaskType.ORPHAN_MINIO_OBJECTS);

        assertEquals(StorageCleanupTaskType.ORPHAN_MINIO_OBJECTS, response.taskType());
        assertEquals(0, response.processedCount());
        assertEquals(0, response.deletedCount());
        assertEquals(1, response.failedCount());
        assertEquals(List.of("ORPHAN_CLEANUP_POLICY_UNAVAILABLE"), response.errors());
        verifyNoInteractions(minioService, mediaFileRepository, pendingUploadRepository, uploadSessionRepository);
    }

    @Test
    void expiredPendingUploadCleanupQuerySerializesWithUploadConfirmation() throws Exception {
        Method query = PendingMediaUploadRepository.class.getMethod(
                "findTop100ByStatusAndExpiresAtBeforeOrderByExpiresAtAsc", String.class, Instant.class);

        var lock = query.getAnnotation(org.springframework.data.jpa.repository.Lock.class);

        assertNotNull(lock);
        assertEquals(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE, lock.value());
    }

    @Test
    void runCleanup_allSafeKeepsOtherCleanupAndBlocksOrphanDeletion() throws Exception {
        MediaFile expiredTrash = MediaFile.builder()
                .id(UUID.randomUUID())
                .object_key("trash/expired.mp3")
                .file_size_bytes(1000L)
                .status(MediaFileStatus.TRASHED)
                .build();
        PendingMediaUpload stalePending = PendingMediaUpload.builder()
                .id(UUID.randomUUID())
                .objectKey("pending/old.mp3")
                .fileSizeBytes(2000L)
                .status("PENDING")
                .build();
        UploadSession cancelledSession = UploadSession.builder()
                .id(UUID.randomUUID())
                .totalChunks(3)
                .status(UploadSessionStatus.CANCELLED)
                .build();

        when(mediaFileRepository.findExpiredTrash(eq(MediaFileStatus.TRASHED), any(Instant.class)))
                .thenReturn(List.of(expiredTrash));
        when(pendingUploadRepository.findTop100ByStatusAndExpiresAtBeforeOrderByExpiresAtAsc(
                eq("PENDING"), any(Instant.class)))
                .thenReturn(List.of(stalePending));
        when(minioService.objectExists("pending/old.mp3")).thenReturn(true);
        when(uploadSessionRepository.findTop100ByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(
                eq(UploadSessionStatus.CANCELLED), any(Instant.class)))
                .thenReturn(List.of(cancelledSession));
        when(chunkMergeAsyncService.cleanupCancelledSession(cancelledSession.getId(), 3)).thenReturn(true);

        StorageCleanupResponse response = service.runCleanup(StorageCleanupTaskType.ALL_SAFE);

        assertEquals(StorageCleanupTaskType.ALL_SAFE, response.taskType());
        assertEquals(3, response.processedCount());
        assertEquals(3, response.deletedCount());
        assertEquals(1, response.failedCount());
        assertEquals(3000L, response.freedBytes());
        assertTrue(response.errors().contains("ORPHAN_CLEANUP_POLICY_UNAVAILABLE"));
        verify(trashService).deleteMinioThenDatabase(expiredTrash);
        verify(minioService).delete("pending/old.mp3");
        verify(uploadSessionRedisService).delete(cancelledSession.getId());
        verify(uploadSessionRepository).delete(cancelledSession);
        verify(minioService, never()).delete("orphan/stale.tmp");
    }
}
