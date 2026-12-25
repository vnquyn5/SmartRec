package com.example.smartrec.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import com.example.smartrec.entity.Job;
import com.example.smartrec.entity.MediaFile;
import com.example.smartrec.entity.MediaFileStatus;
import com.example.smartrec.entity.Meeting;
import com.example.smartrec.entity.User;
import com.example.smartrec.enums.JobStatus;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.repository.JobRepository;
import com.example.smartrec.repository.MediaFileRepository;
import com.example.smartrec.repository.MeetingRepository;
import com.example.smartrec.repository.ObjectRegistryRepository;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.service.impl.TrashServiceImpl;

@ExtendWith(MockitoExtension.class)
class TrashServiceImplPurgeGuardTest {
    @Mock private MediaFileRepository mediaFileRepository;
    @Mock private MeetingRepository meetingRepository;
    @Mock private UserRepository userRepository;
    @Mock private MinioService minioService;
    @Mock private JobRepository jobRepository;
    @Mock private ObjectRegistryRepository objectRegistryRepository;
    @Mock private JdbcTemplate jdbcTemplate;

    private TrashServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new TrashServiceImpl(mediaFileRepository, meetingRepository, userRepository, minioService,
                jobRepository, objectRegistryRepository, jdbcTemplate);
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void expiredTrashCanBePurgedWhenDatabaseProtectionChecksAreClear() throws Exception {
        MediaFile expiredTrash = MediaFile.builder()
                .id(UUID.randomUUID())
                .object_key("synthetic/expired-media.mp4")
                .status(MediaFileStatus.TRASHED)
                .purge_at(Instant.parse("2020-01-01T00:00:00Z"))
                .build();
        when(meetingRepository.findByMediaFileId(expiredTrash.getId())).thenReturn(Optional.empty());
        when(jobRepository.findByMediaFileId(expiredTrash.getId())).thenReturn(List.of());
        when(mediaFileRepository.findAllByObjectKey(expiredTrash.getObject_key())).thenReturn(List.of(expiredTrash));
        when(objectRegistryRepository.existsByObjectKey(expiredTrash.getObject_key())).thenReturn(false);

        service.deleteMinioThenDatabase(expiredTrash);

        verify(minioService).delete("synthetic/expired-media.mp4");
        verify(meetingRepository, never()).delete(org.mockito.ArgumentMatchers.any());
        verify(mediaFileRepository).delete(expiredTrash);
    }

    @Test
    void nonTrashedMediaCannotUseThePhysicalPurgePath() throws Exception {
        MediaFile uploaded = MediaFile.builder()
                .id(UUID.randomUUID())
                .object_key("synthetic/uploaded-media.mp4")
                .status(MediaFileStatus.UPLOADED)
                .purge_at(Instant.parse("2020-01-01T00:00:00Z"))
                .build();

        BusinessException error = assertThrows(
                BusinessException.class,
                () -> service.deleteMinioThenDatabase(uploaded));

        assertEquals(HttpStatus.CONFLICT, error.getStatus());
        verify(minioService, never()).delete(org.mockito.ArgumentMatchers.anyString());
        verify(meetingRepository, never()).delete(org.mockito.ArgumentMatchers.any());
        verify(mediaFileRepository, never()).delete(org.mockito.ArgumentMatchers.any(MediaFile.class));
    }

    @Test
    void restoreRetainsMediaIdentityAndDoesNotRestartJobsOrDeleteArtifacts() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID mediaId = UUID.randomUUID();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "owner@example.test", "fixture", List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        User owner = new User();
        owner.setId(ownerId);
        when(userRepository.findByEmail("owner@example.test")).thenReturn(Optional.of(owner));
        MediaFile trashed = MediaFile.builder()
                .id(mediaId)
                .workspace_id(ownerId)
                .uploaded_by(ownerId)
                .original_name("synthetic-review-source.mp4")
                .object_key("synthetic/review-source.mp4")
                .mime_type("video/mp4")
                .file_size_bytes(123L)
                .status(MediaFileStatus.TRASHED)
                .previous_status(MediaFileStatus.UPLOADED)
                .deleted_at(Instant.parse("2026-01-01T00:00:00Z"))
                .purge_at(Instant.parse("2026-01-31T00:00:00Z"))
                .deleted_by(ownerId)
                .build();
        when(mediaFileRepository.findById(mediaId)).thenReturn(Optional.of(trashed));
        when(mediaFileRepository.save(trashed)).thenReturn(trashed);
        when(minioService.objectExists("synthetic/review-source.mp4")).thenReturn(true);

        var response = service.restore(mediaId);

        assertEquals(mediaId, response.getId());
        assertEquals(MediaFileStatus.UPLOADED, response.getStatus());
        assertNull(trashed.getPrevious_status());
        assertNull(trashed.getDeleted_at());
        assertNull(trashed.getPurge_at());
        assertNull(trashed.getDeleted_by());
        verify(mediaFileRepository).save(trashed);
        verify(minioService).objectExists("synthetic/review-source.mp4");
        verify(minioService, never()).delete(org.mockito.ArgumentMatchers.anyString());
        verifyNoInteractions(meetingRepository);
    }

    @Test
    void restoreDoesNotMutateRecordsWhenOriginalObjectCannotBeVerified() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID mediaId = UUID.randomUUID();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "owner@example.test", "fixture", List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        User owner = new User();
        owner.setId(ownerId);
        when(userRepository.findByEmail("owner@example.test")).thenReturn(Optional.of(owner));
        MediaFile trashed = MediaFile.builder()
                .id(mediaId)
                .workspace_id(ownerId)
                .uploaded_by(ownerId)
                .object_key("synthetic/missing-source.mp4")
                .status(MediaFileStatus.TRASHED)
                .previous_status(MediaFileStatus.UPLOADED)
                .deleted_at(Instant.parse("2026-01-01T00:00:00Z"))
                .purge_at(Instant.parse("2026-01-31T00:00:00Z"))
                .deleted_by(ownerId)
                .build();
        when(mediaFileRepository.findById(mediaId)).thenReturn(Optional.of(trashed));
        when(minioService.objectExists("synthetic/missing-source.mp4")).thenReturn(false);

        BusinessException error = assertThrows(BusinessException.class, () -> service.restore(mediaId));

        assertEquals("MEDIA_OBJECT_UNAVAILABLE", error.getCode());
        assertEquals(MediaFileStatus.TRASHED, trashed.getStatus());
        assertEquals(MediaFileStatus.UPLOADED, trashed.getPrevious_status());
        assertEquals(Instant.parse("2026-01-01T00:00:00Z"), trashed.getDeleted_at());
        assertEquals(Instant.parse("2026-01-31T00:00:00Z"), trashed.getPurge_at());
        verify(mediaFileRepository, never()).save(trashed);
        verify(minioService).objectExists("synthetic/missing-source.mp4");
        verify(minioService, never()).delete(org.mockito.ArgumentMatchers.anyString());
        verifyNoInteractions(meetingRepository);
    }

    @Test
    void restoreKeepsExistingUploaderOwnershipCheck() {
        UUID authenticatedOwnerId = UUID.randomUUID();
        UUID differentUploaderId = UUID.randomUUID();
        UUID mediaId = UUID.randomUUID();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "owner@example.test", "fixture", List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        User owner = new User();
        owner.setId(authenticatedOwnerId);
        when(userRepository.findByEmail("owner@example.test")).thenReturn(Optional.of(owner));
        MediaFile trashed = MediaFile.builder()
                .id(mediaId)
                .uploaded_by(differentUploaderId)
                .object_key("synthetic/other-owner.mp4")
                .status(MediaFileStatus.TRASHED)
                .build();
        when(mediaFileRepository.findById(mediaId)).thenReturn(Optional.of(trashed));

        BusinessException error = assertThrows(BusinessException.class, () -> service.restore(mediaId));

        assertEquals(HttpStatus.NOT_FOUND, error.getStatus());
        verify(minioService, never()).objectExists(org.mockito.ArgumentMatchers.anyString());
        verify(mediaFileRepository, never()).save(org.mockito.ArgumentMatchers.any(MediaFile.class));
        verifyNoInteractions(meetingRepository);
    }

    @Test
    void permanentDeletePurgesTrashedFileWithoutWaitingForRetention() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID mediaId = UUID.randomUUID();
        UUID meetingId = UUID.randomUUID();
        authenticateAs(ownerId);
        MediaFile trashed = MediaFile.builder()
                .id(mediaId)
                .uploaded_by(ownerId)
                .object_key("synthetic/manual-delete.mp4")
                .status(MediaFileStatus.TRASHED)
                .purge_at(Instant.now().plusSeconds(86400))
                .build();
        Meeting meeting = Meeting.builder().id(meetingId).workspace_id(ownerId).media_file_id(mediaId).build();
        when(mediaFileRepository.findById(mediaId)).thenReturn(Optional.of(trashed));
        when(meetingRepository.findByMediaFileId(mediaId)).thenReturn(Optional.of(meeting));
        when(jobRepository.findByMediaFileId(mediaId)).thenReturn(List.of());
        when(jobRepository.findByMeetingId(meetingId)).thenReturn(List.of());
        when(mediaFileRepository.findAllByObjectKey(trashed.getObject_key())).thenReturn(List.of(trashed));
        when(objectRegistryRepository.existsByObjectKey(trashed.getObject_key())).thenReturn(false);

        service.permanentDelete(mediaId);

        verify(minioService).delete("synthetic/manual-delete.mp4");
        verify(meetingRepository).delete(meeting);
        verify(mediaFileRepository).delete(trashed);
    }

    @Test
    void permanentDeleteBlocksWhenMeetingHasQueuedJob() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID mediaId = UUID.randomUUID();
        UUID meetingId = UUID.randomUUID();
        authenticateAs(ownerId);
        MediaFile trashed = MediaFile.builder()
                .id(mediaId)
                .uploaded_by(ownerId)
                .object_key("synthetic/active-job.mp4")
                .status(MediaFileStatus.TRASHED)
                .build();
        Meeting meeting = Meeting.builder().id(meetingId).workspace_id(ownerId).media_file_id(mediaId).build();
        Job queued = Job.builder().id(UUID.randomUUID()).meetingId(meetingId).mediaFileId(mediaId)
                .status(JobStatus.QUEUED).build();
        when(userRepository.findByEmail("owner@example.test")).thenReturn(Optional.of(user(ownerId)));
        when(mediaFileRepository.findById(mediaId)).thenReturn(Optional.of(trashed));
        when(meetingRepository.findByMediaFileId(mediaId)).thenReturn(Optional.of(meeting));
        when(jobRepository.findByMediaFileId(mediaId)).thenReturn(List.of(queued));
        when(jobRepository.findByMeetingId(meetingId)).thenReturn(List.of(queued));

        BusinessException error = assertThrows(BusinessException.class, () -> service.permanentDelete(mediaId));

        assertEquals(HttpStatus.CONFLICT, error.getStatus());
        assertEquals("MEDIA_ACTIVE_JOB_PROTECTED", error.getCode());
        verify(minioService, never()).delete(org.mockito.ArgumentMatchers.anyString());
        verify(mediaFileRepository, never()).delete(org.mockito.ArgumentMatchers.any(MediaFile.class));
        verify(meetingRepository, never()).delete(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void permanentDeleteRejectsNonOwnerWithoutTouchingRelatedRecords() {
        UUID ownerId = UUID.randomUUID();
        UUID uploaderId = UUID.randomUUID();
        UUID mediaId = UUID.randomUUID();
        authenticateAs(ownerId);
        MediaFile trashed = MediaFile.builder().id(mediaId).uploaded_by(uploaderId)
                .object_key("synthetic/another-owner.mp4").status(MediaFileStatus.TRASHED).build();
        when(mediaFileRepository.findById(mediaId)).thenReturn(Optional.of(trashed));

        BusinessException error = assertThrows(BusinessException.class, () -> service.permanentDelete(mediaId));

        assertEquals(HttpStatus.NOT_FOUND, error.getStatus());
        assertEquals("MEDIA_NOT_FOUND", error.getCode());
        verifyNoInteractions(meetingRepository, jobRepository, objectRegistryRepository, minioService);
        verify(mediaFileRepository, never()).delete(org.mockito.ArgumentMatchers.any(MediaFile.class));
    }

    @Test
    void permanentDeleteKeepsMeetingWhenObjectRegistryStillReferencesIt() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID mediaId = UUID.randomUUID();
        UUID meetingId = UUID.randomUUID();
        authenticateAs(ownerId);
        MediaFile trashed = MediaFile.builder().id(mediaId).uploaded_by(ownerId)
                .object_key("synthetic/registered-meeting.mp4").status(MediaFileStatus.TRASHED).build();
        Meeting meeting = Meeting.builder().id(meetingId).workspace_id(ownerId).media_file_id(mediaId).build();
        when(mediaFileRepository.findById(mediaId)).thenReturn(Optional.of(trashed));
        when(meetingRepository.findByMediaFileId(mediaId)).thenReturn(Optional.of(meeting));
        when(jobRepository.findByMediaFileId(mediaId)).thenReturn(List.of());
        when(jobRepository.findByMeetingId(meetingId)).thenReturn(List.of());
        when(mediaFileRepository.findAllByObjectKey(trashed.getObject_key())).thenReturn(List.of(trashed));
        when(objectRegistryRepository.existsByObjectKey(trashed.getObject_key())).thenReturn(false);
        when(objectRegistryRepository.existsByMeetingId(meetingId)).thenReturn(true);

        BusinessException error = assertThrows(BusinessException.class, () -> service.permanentDelete(mediaId));

        assertEquals("MEDIA_OBJECT_REGISTRY_PROTECTED", error.getCode());
        verify(minioService, never()).delete(org.mockito.ArgumentMatchers.anyString());
        verify(mediaFileRepository, never()).delete(org.mockito.ArgumentMatchers.any(MediaFile.class));
        verify(meetingRepository, never()).delete(org.mockito.ArgumentMatchers.any(Meeting.class));
    }

    private void authenticateAs(UUID ownerId) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "owner@example.test", "fixture", List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        when(userRepository.findByEmail("owner@example.test")).thenReturn(Optional.of(user(ownerId)));
    }

    private User user(UUID id) {
        User owner = new User();
        owner.setId(id);
        return owner;
    }
}
