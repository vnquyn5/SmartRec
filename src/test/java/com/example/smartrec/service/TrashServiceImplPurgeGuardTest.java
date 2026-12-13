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

import com.example.smartrec.entity.MediaFile;
import com.example.smartrec.entity.MediaFileStatus;
import com.example.smartrec.entity.User;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.repository.MediaFileRepository;
import com.example.smartrec.repository.MeetingRepository;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.service.impl.TrashServiceImpl;

@ExtendWith(MockitoExtension.class)
class TrashServiceImplPurgeGuardTest {
    @Mock private MediaFileRepository mediaFileRepository;
    @Mock private MeetingRepository meetingRepository;
    @Mock private UserRepository userRepository;
    @Mock private MinioService minioService;

    private TrashServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new TrashServiceImpl(mediaFileRepository, meetingRepository, userRepository, minioService);
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void expiredTrashStillCannotBePhysicallyPurgedWhileProtectionContractsAreUnknown() throws Exception {
        MediaFile expiredTrash = MediaFile.builder()
                .id(UUID.randomUUID())
                .object_key("synthetic/expired-media.mp4")
                .status(MediaFileStatus.TRASHED)
                .purge_at(Instant.parse("2020-01-01T00:00:00Z"))
                .build();

        BusinessException error = assertThrows(
                BusinessException.class,
                () -> service.deleteMinioThenDatabase(expiredTrash));

        assertEquals(HttpStatus.CONFLICT, error.getStatus());
        assertEquals("PURGE_ELIGIBILITY_UNKNOWN", error.getCode());
        verify(minioService, never()).delete(org.mockito.ArgumentMatchers.anyString());
        verify(meetingRepository, never()).delete(org.mockito.ArgumentMatchers.any());
        verify(mediaFileRepository, never()).delete(org.mockito.ArgumentMatchers.any(MediaFile.class));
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
}
