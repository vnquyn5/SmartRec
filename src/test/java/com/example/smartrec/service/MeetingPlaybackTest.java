package com.example.smartrec.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import com.example.smartrec.entity.Meeting;
import com.example.smartrec.entity.MediaFile;
import com.example.smartrec.entity.MediaFileStatus;
import com.example.smartrec.entity.User;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.exception.MinioOperationException;
import com.example.smartrec.model.dto.MeetingPlaybackResponse;
import com.example.smartrec.model.dto.PresignedAccessTokenResponse;
import com.example.smartrec.service.MeetingService.MeetingAccessFile;
import com.example.smartrec.repository.MediaFileRepository;
import com.example.smartrec.repository.MeetingRepository;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.service.impl.MeetingServiceImpl;

@ExtendWith(MockitoExtension.class)
class MeetingPlaybackTest {
    @Mock private MeetingRepository meetingRepository;
    @Mock private MediaFileRepository mediaFileRepository;
    @Mock private UserRepository userRepository;
    @Mock private MinioService minioService;
    @InjectMocks private MeetingServiceImpl meetingService;

    private final UUID userId = UUID.randomUUID();
    private final UUID meetingId = UUID.randomUUID();
    private final UUID mediaId = UUID.randomUUID();
    private final UUID ownerId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        SecurityContextHolder.getContext().setAuthentication(
                new TestingAuthenticationToken("alice@example.com", null, List.of(() -> "USER")));
        ReflectionTestUtils.setField(meetingService, "playbackUrlExpirySeconds", 900);
        ReflectionTestUtils.setField(meetingService, "presignMinExpirySeconds", 60);
        ReflectionTestUtils.setField(meetingService, "presignMaxExpirySeconds", 3600);
        ReflectionTestUtils.setField(meetingService, "fileAccessTokenSecret", "test-file-access-secret-key-256bit");
        lenient().when(userRepository.findByEmail("alice@example.com"))
                .thenReturn(Optional.of(User.builder().id(userId).email("alice@example.com").build()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void createsShortLivedUrlForOwnedMeetingWithUploadedMedia() throws Exception {
        givenOwnedMeeting(MediaFileStatus.UPLOADED);
        when(minioService.objectExists("recordings/source.mp4")).thenReturn(true);
        when(minioService.presignGetObject("recordings/source.mp4", 900))
                .thenReturn("https://minio.example/signed?signature=secret");

        MeetingPlaybackResponse response = meetingService.getPlaybackUrl(meetingId);

        assertEquals("https://minio.example/signed?signature=secret", response.url());
        assertEquals(900, response.expiresIn());
        verify(minioService).presignGetObject("recordings/source.mp4", 900);
    }

    @Test
    void rejectsMeetingOwnedByAnotherUserBeforeSigning() throws Exception {
        Meeting meeting = Meeting.builder()
                .id(meetingId).workspace_id(ownerId).media_file_id(mediaId).build();
        when(meetingRepository.findById(meetingId)).thenReturn(Optional.of(meeting));

        BusinessException error = assertThrows(BusinessException.class,
                () -> meetingService.getPlaybackUrl(meetingId));

        assertEquals(HttpStatus.FORBIDDEN, error.getStatus());
        verify(minioService, never()).presignGetObject(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void rejectsMissingMeeting() throws Exception {
        when(meetingRepository.findById(meetingId)).thenReturn(Optional.empty());

        BusinessException error = assertThrows(BusinessException.class,
                () -> meetingService.getPlaybackUrl(meetingId));

        assertEquals(HttpStatus.NOT_FOUND, error.getStatus());
        verify(minioService, never()).presignGetObject(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void rejectsUnauthenticatedRequestBeforeLookingUpMeeting() throws Exception {
        SecurityContextHolder.clearContext();

        BusinessException error = assertThrows(BusinessException.class,
                () -> meetingService.getPlaybackUrl(meetingId));

        assertEquals(HttpStatus.UNAUTHORIZED, error.getStatus());
        verify(meetingRepository, never()).findById(meetingId);
        verify(minioService, never()).presignGetObject(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void doesNotSignTrashedPurgedOrIntegrityFailedMedia() throws Exception {
        for (String status : List.of(MediaFileStatus.TRASHED, MediaFileStatus.PURGED, MediaFileStatus.INTEGRITY_FAILED)) {
            givenOwnedMeeting(status);

            BusinessException error = assertThrows(BusinessException.class,
                    () -> meetingService.getPlaybackUrl(meetingId));

            assertEquals(HttpStatus.NOT_FOUND, error.getStatus());
        }
        verify(minioService, never()).presignGetObject(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void wrapsMinioSigningFailureWithoutExposingDetails() throws Exception {
        givenOwnedMeeting(MediaFileStatus.UPLOADED);
        when(minioService.objectExists("recordings/source.mp4")).thenReturn(true);
        when(minioService.presignGetObject("recordings/source.mp4", 900))
                .thenThrow(new IllegalStateException("MinIO signing failure"));

        MinioOperationException error = assertThrows(MinioOperationException.class,
                () -> meetingService.getPlaybackUrl(meetingId));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatus());
        assertTrue(!error.getMessage().contains("recordings/source.mp4"));
    }

    @Test
    void rejectsRevokedMinioObjectBeforeSigning() throws Exception {
        givenOwnedMeeting(MediaFileStatus.UPLOADED);
        when(minioService.objectExists("recordings/source.mp4")).thenReturn(false);

        BusinessException error = assertThrows(BusinessException.class,
                () -> meetingService.getPlaybackUrl(meetingId));

        assertEquals(HttpStatus.NOT_FOUND, error.getStatus());
        assertEquals("MEDIA_OBJECT_NOT_FOUND", error.getCode());
        verify(minioService, never()).presignGetObject(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void createsPresignedDownloadUrlWithBoundedTtl() throws Exception {
        givenOwnedMeeting(MediaFileStatus.UPLOADED);
        when(minioService.objectExists("recordings/source.mp4")).thenReturn(true);
        when(minioService.presignDownloadObject("recordings/source.mp4", 300, "meeting.mp4"))
                .thenReturn("https://minio.example/signed-download?X-Amz-Expires=300");

        MeetingPlaybackResponse response = meetingService.getDownloadUrl(meetingId, 300);

        assertEquals("https://minio.example/signed-download?X-Amz-Expires=300", response.url());
        assertEquals(300, response.expiresIn());
    }

    @Test
    void rejectsOutOfRangeTtlForDownloadUrlAndAccessToken() throws Exception {
        givenOwnedMeeting(MediaFileStatus.UPLOADED);

        BusinessException tooShort = assertThrows(BusinessException.class,
                () -> meetingService.getDownloadUrl(meetingId, 10));
        BusinessException tooLong = assertThrows(BusinessException.class,
                () -> meetingService.createAccessToken(meetingId, 7200, "DOWNLOAD"));

        assertEquals(HttpStatus.BAD_REQUEST, tooShort.getStatus());
        assertEquals("INVALID_PRESIGN_TTL", tooShort.getCode());
        assertEquals(HttpStatus.BAD_REQUEST, tooLong.getStatus());
        assertEquals("INVALID_PRESIGN_TTL", tooLong.getCode());
        verify(minioService, never()).presignDownloadObject(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void refusesToIssueTemporaryAccessTokenWithoutDedicatedStrongSecret() throws Exception {
        givenOwnedMeeting(MediaFileStatus.UPLOADED);
        when(minioService.objectExists("recordings/source.mp4")).thenReturn(true);
        ReflectionTestUtils.setField(meetingService, "fileAccessTokenSecret", "short-secret");

        BusinessException error = assertThrows(BusinessException.class,
                () -> meetingService.createAccessToken(meetingId, 120, "DOWNLOAD"));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatus());
        assertEquals("FILE_ACCESS_TOKEN_UNAVAILABLE", error.getCode());
    }

    @Test
    void fileAccessSecretConfigurationCannotFallBackToJwtSecret() throws Exception {
        Field secretField = MeetingServiceImpl.class.getDeclaredField("fileAccessTokenSecret");

        assertEquals("${smartrec.file-access.token-secret:}", secretField.getAnnotation(Value.class).value());
    }

    @Test
    void issuesAndVerifiesTemporaryAccessTokenAndBlocksTamperedOrExpiredTokens() throws Exception {
        givenOwnedMeeting(MediaFileStatus.UPLOADED);
        when(minioService.objectExists("recordings/source.mp4")).thenReturn(true);
        when(minioService.getObject("recordings/source.mp4"))
                .thenReturn(new ByteArrayInputStream("audio-bytes".getBytes(StandardCharsets.UTF_8)));

        PresignedAccessTokenResponse issued = meetingService.createAccessToken(meetingId, 120, "DOWNLOAD");
        assertEquals("DOWNLOAD", issued.purpose());
        assertEquals(120, issued.expiresIn());
        assertTrue(issued.accessUrl().startsWith("/api/v1/meetings/files/access?token="));

        // Valid token works even without SecurityContext (e.g., direct temporary link)
        SecurityContextHolder.clearContext();
        MeetingAccessFile accessed = meetingService.accessFileByToken(issued.token());
        assertEquals("meeting.mp4", accessed.fileName());
        assertEquals(false, accessed.inline());
        assertEquals("audio-bytes", new String(accessed.inputStream().readAllBytes(), StandardCharsets.UTF_8));

        // Tampered token is rejected
        String tampered = issued.token().substring(0, issued.token().length() - 2) + "XX";
        BusinessException tamperedErr = assertThrows(BusinessException.class,
                () -> meetingService.accessFileByToken(tampered));
        assertEquals(HttpStatus.UNAUTHORIZED, tamperedErr.getStatus());
        assertEquals("INVALID_ACCESS_TOKEN", tamperedErr.getCode());

        // Blank token is rejected
        BusinessException blankErr = assertThrows(BusinessException.class,
                () -> meetingService.accessFileByToken(" "));
        assertEquals(HttpStatus.UNAUTHORIZED, blankErr.getStatus());
    }

    @Test
    void rejectsExpiredOrRevokedAccessToken() throws Exception {
        givenOwnedMeeting(MediaFileStatus.UPLOADED);
        when(minioService.objectExists("recordings/source.mp4")).thenReturn(true);

        // Issue valid token then revoke object in MinIO
        PresignedAccessTokenResponse issued = meetingService.createAccessToken(meetingId, 120, "PLAYBACK");
        when(minioService.objectExists("recordings/source.mp4")).thenReturn(false);

        BusinessException revokedErr = assertThrows(BusinessException.class,
                () -> meetingService.accessFileByToken(issued.token()));
        assertEquals(HttpStatus.NOT_FOUND, revokedErr.getStatus());
        assertEquals("MEDIA_OBJECT_NOT_FOUND", revokedErr.getCode());

        // Expired token test using reflection to sign an already-expired payload
        String expiredToken = ReflectionTestUtils.invokeMethod(
                meetingService,
                "signAccessPayload",
                java.util.Map.of(
                        "jti", UUID.randomUUID().toString(),
                        "meetingId", meetingId.toString(),
                        "userId", userId.toString(),
                        "objectKey", "recordings/source.mp4",
                        "purpose", "DOWNLOAD",
                        "iat", 1000L,
                        "exp", 1060L));
        BusinessException expiredErr = assertThrows(BusinessException.class,
                () -> meetingService.accessFileByToken(expiredToken));
        assertEquals(HttpStatus.UNAUTHORIZED, expiredErr.getStatus());
        assertEquals("ACCESS_TOKEN_EXPIRED", expiredErr.getCode());
    }

    @Test
    void rejectsTemporaryTokenAfterMeetingOwnershipChanges() throws Exception {
        givenOwnedMeeting(MediaFileStatus.UPLOADED);
        when(minioService.objectExists("recordings/source.mp4")).thenReturn(true);
        PresignedAccessTokenResponse issued = meetingService.createAccessToken(meetingId, 120, "DOWNLOAD");

        Meeting meetingNowOwnedBySomeoneElse = Meeting.builder()
                .id(meetingId).workspace_id(ownerId).media_file_id(mediaId).build();
        when(meetingRepository.findById(meetingId)).thenReturn(Optional.of(meetingNowOwnedBySomeoneElse));
        SecurityContextHolder.clearContext();

        BusinessException error = assertThrows(BusinessException.class,
                () -> meetingService.accessFileByToken(issued.token()));

        assertEquals(HttpStatus.FORBIDDEN, error.getStatus());
        assertEquals("MEETING_ACCESS_DENIED", error.getCode());
        verify(minioService, never()).getObject(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void rejectsSignedTokenBoundToDifferentObjectKeyOrPurpose() throws Exception {
        givenOwnedMeeting(MediaFileStatus.UPLOADED);
        when(minioService.objectExists("recordings/source.mp4")).thenReturn(true);
        long now = java.time.Instant.now().getEpochSecond();
        java.util.Map<String, Object> claims = new java.util.HashMap<>();
        claims.put("jti", UUID.randomUUID().toString());
        claims.put("meetingId", meetingId.toString());
        claims.put("userId", userId.toString());
        claims.put("objectKey", "recordings/other-owner-file.mp4");
        claims.put("purpose", "DOWNLOAD");
        claims.put("iat", now);
        claims.put("exp", now + 120);
        String mismatchedObjectToken = ReflectionTestUtils.invokeMethod(
                meetingService, "signAccessPayload", claims);

        BusinessException mismatch = assertThrows(
                BusinessException.class,
                () -> meetingService.accessFileByToken(mismatchedObjectToken));
        assertEquals("ACCESS_TOKEN_MISMATCH", mismatch.getCode());
        verify(minioService, never()).getObject(org.mockito.ArgumentMatchers.anyString());

        claims.put("objectKey", "recordings/source.mp4");
        claims.put("purpose", "ADMIN");
        String invalidPurposeToken = ReflectionTestUtils.invokeMethod(
                meetingService, "signAccessPayload", claims);
        BusinessException invalidPurpose = assertThrows(
                BusinessException.class,
                () -> meetingService.accessFileByToken(invalidPurposeToken));
        assertEquals("INVALID_ACCESS_TOKEN", invalidPurpose.getCode());
        verify(minioService, never()).getObject(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void redemptionFailsClosedWhenDedicatedSecretIsUnavailable() throws Exception {
        givenOwnedMeeting(MediaFileStatus.UPLOADED);
        when(minioService.objectExists("recordings/source.mp4")).thenReturn(true);
        PresignedAccessTokenResponse issued = meetingService.createAccessToken(meetingId, 120, "DOWNLOAD");
        ReflectionTestUtils.setField(meetingService, "fileAccessTokenSecret", "");

        BusinessException error = assertThrows(
                BusinessException.class,
                () -> meetingService.accessFileByToken(issued.token()));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatus());
        assertEquals("FILE_ACCESS_TOKEN_UNAVAILABLE", error.getCode());
        verify(minioService, never()).getObject(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void rejectsEmptyZipSelectionAndUnavailableMediaOnDownload() {
        BusinessException emptyErr = assertThrows(BusinessException.class,
                () -> meetingService.writeMeetingsZip(List.of(), new ByteArrayOutputStream()));
        assertEquals(HttpStatus.BAD_REQUEST, emptyErr.getStatus());
        assertEquals("EMPTY_DOWNLOAD_SELECTION", emptyErr.getCode());

        givenOwnedMeeting(MediaFileStatus.PURGED);
        BusinessException purgedErr = assertThrows(BusinessException.class,
                () -> meetingService.getDownloadFile(meetingId));
        assertEquals(HttpStatus.NOT_FOUND, purgedErr.getStatus());
    }

    private void givenOwnedMeeting(String mediaStatus) {
        Meeting meeting = Meeting.builder()
                .id(meetingId).workspace_id(userId).media_file_id(mediaId).build();
        MediaFile mediaFile = MediaFile.builder()
                .id(mediaId).status(mediaStatus).original_name("meeting.mp4").mime_type("video/mp4")
                .file_size_bytes(11L).object_key("recordings/source.mp4").build();
        when(meetingRepository.findById(meetingId)).thenReturn(Optional.of(meeting));
        lenient().when(mediaFileRepository.findById(mediaId)).thenReturn(Optional.of(mediaFile));
    }
}
