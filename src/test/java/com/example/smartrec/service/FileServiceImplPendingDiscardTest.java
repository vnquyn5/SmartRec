package com.example.smartrec.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.task.TaskExecutor;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.example.smartrec.entity.PendingMediaUpload;
import com.example.smartrec.entity.User;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.repository.MediaFileRepository;
import com.example.smartrec.repository.MeetingRepository;
import com.example.smartrec.repository.PendingMediaUploadRepository;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.service.impl.FileServiceImpl;

@ExtendWith(MockitoExtension.class)
class FileServiceImplPendingDiscardTest {
    @Mock MediaFileRepository mediaFileRepository;
    @Mock MeetingRepository meetingRepository;
    @Mock PendingMediaUploadRepository pendingUploadRepository;
    @Mock UserRepository userRepository;
    @Mock MinioService minioService;
    @Mock FileChecksumService fileChecksumService;
    @Mock TaskExecutor applicationTaskExecutor;
    @InjectMocks FileServiceImpl service;

    private User user;

    @BeforeEach
    void setUp() {
        user = User.builder().id(UUID.randomUUID()).email("alice@example.com").full_name("Alice").build();
        SecurityContextHolder.getContext().setAuthentication(
                new TestingAuthenticationToken(user.getEmail(), null, "ROLE_USER"));
        when(userRepository.findByEmail(user.getEmail())).thenReturn(Optional.of(user));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void discardsOnlyOwnerPendingUploadUsingTheConfirmationLock() throws Exception {
        String objectKey = pendingObjectKey(user.getId());
        PendingMediaUpload pending = pendingUpload(user.getId(), objectKey, "PENDING");
        when(pendingUploadRepository.findByObjectKeyAndUserIdForUpdate(objectKey, user.getId()))
                .thenReturn(Optional.of(pending));
        when(minioService.objectExists(objectKey)).thenReturn(true);

        service.discardPendingSimpleUpload(objectKey);

        assertEquals("CANCELLED", pending.getStatus());
        verify(minioService).delete(objectKey);
        verify(pendingUploadRepository).save(pending);
        verify(pendingUploadRepository).findByObjectKeyAndUserIdForUpdate(objectKey, user.getId());
        verify(pendingUploadRepository, never()).findByObjectKeyAndUserId(objectKey, user.getId());
    }

    @Test
    void leavesConfirmedUploadAndItsObjectUntouched() {
        String objectKey = pendingObjectKey(user.getId());
        PendingMediaUpload confirmed = pendingUpload(user.getId(), objectKey, "CONFIRMED");
        when(pendingUploadRepository.findByObjectKeyAndUserIdForUpdate(objectKey, user.getId()))
                .thenReturn(Optional.of(confirmed));

        service.discardPendingSimpleUpload(objectKey);

        assertEquals("CONFIRMED", confirmed.getStatus());
        verifyNoInteractions(minioService);
        verify(pendingUploadRepository, never()).save(confirmed);
    }

    @Test
    void rejectsAnotherUsersPendingObjectBeforeRepositoryOrMinioAccess() {
        String objectKey = pendingObjectKey(UUID.randomUUID());

        assertThrows(BusinessException.class, () -> service.discardPendingSimpleUpload(objectKey));

        verifyNoInteractions(pendingUploadRepository, minioService);
    }

    private static PendingMediaUpload pendingUpload(UUID userId, String objectKey, String status) {
        return PendingMediaUpload.builder().userId(userId).objectKey(objectKey).fileName("clip.mp3")
                .fileSizeBytes(128L).mimeType("audio/mpeg").status(status).expiresAt(Instant.now().plusSeconds(3600))
                .build();
    }

    private static String pendingObjectKey(UUID userId) {
        return "tmp/pending/" + userId + "/" + UUID.randomUUID() + "_clip.mp3";
    }
}
