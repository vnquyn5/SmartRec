package com.example.smartrec.service.impl;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.smartrec.entity.Meeting;
import com.example.smartrec.entity.MeetingStatus;
import com.example.smartrec.entity.MediaFile;
import com.example.smartrec.entity.MediaFileStatus;
import com.example.smartrec.entity.User;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.exception.MinioOperationException;
import com.example.smartrec.exception.ResourceNotFoundException;
import com.example.smartrec.model.dto.MeetingFilterRequest;
import com.example.smartrec.model.dto.MeetingResponseDTO;
import com.example.smartrec.model.dto.MeetingPlaybackResponse;
import com.example.smartrec.model.dto.PageResponse;
import com.example.smartrec.model.dto.PresignedAccessTokenResponse;
import com.example.smartrec.model.dto.RenameFileRequest;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.smartrec.repository.MediaFileRepository;
import com.example.smartrec.repository.MeetingRepository;
import com.example.smartrec.repository.FolderRepository;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.service.MeetingService;
import com.example.smartrec.service.MinioService;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class MeetingServiceImpl implements MeetingService {
    private static final Logger log = LoggerFactory.getLogger(MeetingServiceImpl.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final UUID NO_FOLDER_FILTER = new UUID(0L, 0L);
    private static final int DEFAULT_PAGE = 0;
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 100;

    private final MeetingRepository meetingRepository;
    private final FolderRepository folderRepository;
    private final MediaFileRepository mediaFileRepository;
    private final UserRepository userRepository;
    private final MinioService minioService;

    @Value("${minio.playback-url-expiry-seconds:900}")
    private int playbackUrlExpirySeconds;

    @Value("${minio.presign-min-expiry-seconds:60}")
    private int presignMinExpirySeconds;

    @Value("${minio.presign-max-expiry-seconds:3600}")
    private int presignMaxExpirySeconds;

    @Value("${smartrec.file-access.token-secret:${jwt.secret:}}")
    private String fileAccessTokenSecret;

    @Value("${trash.retention-days:30}")
    private long trashRetentionDays;

    @Override
    public PageResponse<MeetingResponseDTO> findMeetings(MeetingFilterRequest request) {
        User currentUser = getCurrentUser();
        int page = request.getPage() == null ? DEFAULT_PAGE : request.getPage();
        int size = request.getSize() == null ? DEFAULT_SIZE : request.getSize();
        if (page < 0 || size < 1 || size > MAX_SIZE) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_PAGINATION",
                    "page phải lớn hơn hoặc bằng 0 và size phải trong khoảng 1-100");
        }

        MeetingStatus status = parseStatus(request.getStatus());
        String keyword = request.getKeyword();
        if (keyword != null) {
            keyword = keyword.trim();
            if (keyword.isEmpty()) {
                keyword = null;
            }
        }
        Pageable pageable = PageRequest.of(page, size, parseSort(request.getSort()));
        UUID folderId = NO_FOLDER_FILTER;
        int folderMode = 0;
        String requestedFolder = request.getFolderId();
        if (requestedFolder != null && !requestedFolder.isBlank()) {
            if ("root".equalsIgnoreCase(requestedFolder.trim())) {
                folderMode = 1;
            } else {
                try {
                    folderId = UUID.fromString(requestedFolder.trim());
                } catch (IllegalArgumentException invalidFolderId) {
                    throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_FOLDER_ID", "Mã thư mục không hợp lệ");
                }
                if (folderRepository.findByIdAndUserId(folderId, currentUser.getId()).isEmpty()) {
                    throw new BusinessException(HttpStatus.NOT_FOUND, "FOLDER_NOT_FOUND", "Không tìm thấy thư mục");
                }
                folderMode = 2;
            }
        }
        Page<MeetingResponseDTO> meetings = meetingRepository.searchMeetings(
                currentUser.getId(), folderId, folderMode, status, keyword, pageable);

        return new PageResponse<>(
                meetings.getContent(),
                meetings.getNumber(),
                meetings.getSize(),
                meetings.getTotalElements(),
                meetings.getTotalPages());
    }

    @Override
    @Transactional
    public void deleteMeeting(UUID meetingId) {
        User currentUser = getCurrentUser();
        Meeting meeting = getMeetingForUser(meetingId, currentUser);
        MediaFile mediaFile = getMediaFile(meeting);

        if (MediaFileStatus.TRASHED.equals(mediaFile.getStatus())) {
            throw new BusinessException(HttpStatus.CONFLICT, "MEDIA_ALREADY_TRASHED",
                    "File đã nằm trong thùng rác");
        }

        Instant now = Instant.now();
        mediaFile.setPrevious_status(mediaFile.getStatus());
        mediaFile.setStatus(MediaFileStatus.TRASHED);
        mediaFile.setDeleted_at(now);
        mediaFile.setPurge_at(now.plusSeconds(trashRetentionDays * 24 * 60 * 60));
        mediaFile.setDeleted_by(currentUser.getId());
        mediaFileRepository.save(mediaFile);
    }

    @Override
    @Transactional(readOnly = true)
    public MeetingResponseDTO getMeeting(UUID meetingId) {
        User currentUser = getCurrentUser();
        return toResponse(getMeetingForUser(meetingId, currentUser));
    }

    @Override
    @Transactional(readOnly = true)
    public MeetingDownloadFile getDownloadFile(UUID meetingId) {
        User currentUser = getCurrentUser();
        Meeting meeting = getMeetingForUser(meetingId, currentUser);
        MediaFile mediaFile = getUploadedMediaFile(meeting, currentUser.getId());

        try {
            InputStream inputStream = minioService.getObject(mediaFile.getObject_key());
            log.info("[file-access] action=DIRECT_DOWNLOAD meetingId={} userId={}", meetingId, currentUser.getId());
            return new MeetingDownloadFile(
                    mediaFile.getOriginal_name(),
                    mediaFile.getMime_type(),
                    mediaFile.getFile_size_bytes(),
                    inputStream);
        } catch (Exception ex) {
            throw new MinioOperationException("Không thể tải file từ MinIO", ex);
        }
    }

    @Override
    @Transactional(readOnly = true)
    public MeetingPlaybackResponse getPlaybackUrl(UUID meetingId) {
        User currentUser = getCurrentUser();
        Meeting meeting = getMeetingForUser(meetingId, currentUser);
        if (playbackUrlExpirySeconds < 1 || playbackUrlExpirySeconds > 604800) {
            throw new IllegalStateException("Playback URL expiry must be between 1 and 604800 seconds");
        }
        MediaFile mediaFile = getUploadedMediaFile(meeting, currentUser.getId());

        try {
            String url = minioService.presignGetObject(mediaFile.getObject_key(), playbackUrlExpirySeconds);
            log.info("[file-access] action=PRESIGN_PLAYBACK meetingId={} userId={} expiresIn={}",
                    meetingId, currentUser.getId(), playbackUrlExpirySeconds);
            return new MeetingPlaybackResponse(url, playbackUrlExpirySeconds);
        } catch (Exception ex) {
            throw new MinioOperationException("Không thể tạo đường dẫn phát file từ MinIO", ex);
        }
    }

    @Override
    @Transactional(readOnly = true)
    public MeetingPlaybackResponse getDownloadUrl(UUID meetingId, Integer ttlSeconds) {
        User currentUser = getCurrentUser();
        Meeting meeting = getMeetingForUser(meetingId, currentUser);
        int ttl = resolveTtlSeconds(ttlSeconds);
        MediaFile mediaFile = getUploadedMediaFile(meeting, currentUser.getId());

        try {
            String url = minioService.presignDownloadObject(
                    mediaFile.getObject_key(), ttl, mediaFile.getOriginal_name());
            log.info("[file-access] action=PRESIGN_DOWNLOAD meetingId={} userId={} expiresIn={}",
                    meetingId, currentUser.getId(), ttl);
            return new MeetingPlaybackResponse(url, ttl);
        } catch (Exception ex) {
            throw new MinioOperationException("Không thể tạo đường dẫn tải file từ MinIO", ex);
        }
    }

    @Override
    @Transactional(readOnly = true)
    public PresignedAccessTokenResponse createAccessToken(UUID meetingId, Integer ttlSeconds, String purpose) {
        User currentUser = getCurrentUser();
        Meeting meeting = getMeetingForUser(meetingId, currentUser);
        String normalizedPurpose = normalizeAccessPurpose(purpose);
        int ttl = resolveTtlSeconds(ttlSeconds);
        MediaFile mediaFile = getUploadedMediaFile(meeting, currentUser.getId());

        long nowEpoch = Instant.now().getEpochSecond();
        long expEpoch = nowEpoch + ttl;
        String jti = UUID.randomUUID().toString();

        Map<String, Object> payload = Map.of(
                "jti", jti,
                "meetingId", meetingId.toString(),
                "userId", currentUser.getId().toString(),
                "objectKey", mediaFile.getObject_key(),
                "purpose", normalizedPurpose,
                "iat", nowEpoch,
                "exp", expEpoch);

        String token = signAccessPayload(payload);
        log.info("[file-access] action=ISSUE_ACCESS_TOKEN meetingId={} userId={} purpose={} jti={} expiresIn={}",
                meetingId, currentUser.getId(), normalizedPurpose, jti, ttl);
        return new PresignedAccessTokenResponse(
                token,
                "/api/v1/meetings/files/access?token=" + token,
                normalizedPurpose,
                ttl,
                Instant.ofEpochSecond(expEpoch));
    }

    @Override
    @Transactional(readOnly = true)
    public MeetingAccessFile accessFileByToken(String token) {
        if (token == null || token.isBlank()) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "INVALID_ACCESS_TOKEN",
                    "Thiếu token truy cập file");
        }
        if (token.length() > 8192) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "INVALID_ACCESS_TOKEN",
                    "Token truy cập file không hợp lệ");
        }
        Map<String, Object> claims = verifyAndParseAccessToken(token);
        UUID meetingId = parseUuidClaim(claims, "meetingId");
        UUID tokenUserId = parseUuidClaim(claims, "userId");
        String tokenObjectKey = stringClaim(claims, "objectKey");
        String purpose = stringClaim(claims, "purpose");
        String jti = stringClaim(claims, "jti");
        if (tokenObjectKey.isBlank() || jti.isBlank()
                || (!"DOWNLOAD".equals(purpose) && !"PLAYBACK".equals(purpose))) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "INVALID_ACCESS_TOKEN",
                    "Token truy cập file không hợp lệ");
        }

        long exp = ((Number) claims.get("exp")).longValue();
        if (Instant.now().getEpochSecond() >= exp) {
            log.warn("[file-access] action=TOKEN_EXPIRED meetingId={} userId={} jti={}", meetingId, tokenUserId, jti);
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "ACCESS_TOKEN_EXPIRED",
                    "Liên kết truy cập tạm thời đã hết hạn");
        }

        Meeting meeting = meetingRepository.findById(meetingId)
                .orElseThrow(() -> new ResourceNotFoundException("MEETING_NOT_FOUND", "Không tìm thấy cuộc họp"));
        if (meeting.getWorkspace_id() == null || !meeting.getWorkspace_id().equals(tokenUserId)) {
            log.warn("[file-access] action=TOKEN_OWNERSHIP_DENIED meetingId={} tokenUserId={} jti={}",
                    meetingId, tokenUserId, jti);
            throw new BusinessException(HttpStatus.FORBIDDEN, "MEETING_ACCESS_DENIED",
                    "Bạn không có quyền truy cập cuộc họp này");
        }

        MediaFile mediaFile = getUploadedMediaFile(meeting, tokenUserId);
        if (!mediaFile.getObject_key().equals(tokenObjectKey)) {
            log.warn("[file-access] action=TOKEN_OBJECT_MISMATCH meetingId={} userId={} jti={}",
                    meetingId, tokenUserId, jti);
            throw new BusinessException(HttpStatus.FORBIDDEN, "ACCESS_TOKEN_MISMATCH",
                    "Token không khớp với file cuộc họp hiện tại");
        }

        try {
            InputStream inputStream = minioService.getObject(mediaFile.getObject_key());
            log.info("[file-access] action=TOKEN_ACCESS_GRANTED meetingId={} userId={} purpose={} jti={}",
                    meetingId, tokenUserId, purpose, jti);
            return new MeetingAccessFile(
                    mediaFile.getOriginal_name(),
                    mediaFile.getMime_type(),
                    mediaFile.getFile_size_bytes(),
                    inputStream,
                    "PLAYBACK".equals(purpose));
        } catch (Exception ex) {
            throw new MinioOperationException("Không thể tải file từ MinIO", ex);
        }
    }

    @Override
    @Transactional(readOnly = true)
    public void writeMeetingsZip(List<UUID> meetingIds, OutputStream outputStream) {
        if (meetingIds == null || meetingIds.isEmpty()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "EMPTY_DOWNLOAD_SELECTION",
                    "Vui lòng chọn ít nhất một file để tải xuống");
        }

        User currentUser = getCurrentUser();
        try (ZipOutputStream zipOutputStream = new ZipOutputStream(outputStream)) {
            Set<String> usedEntryNames = new HashSet<>();
            for (UUID meetingId : meetingIds) {
                Meeting meeting = getMeetingForUser(meetingId, currentUser);
                MediaFile mediaFile = getUploadedMediaFile(meeting, currentUser.getId());
                String entryName = buildUniqueZipEntryName(usedEntryNames, mediaFile.getOriginal_name());

                ZipEntry entry = new ZipEntry(entryName);
                zipOutputStream.putNextEntry(entry);
                try (InputStream inputStream = minioService.getObject(mediaFile.getObject_key())) {
                    inputStream.transferTo(zipOutputStream);
                }
                zipOutputStream.closeEntry();
            }
            zipOutputStream.finish();
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new MinioOperationException("Không thể tạo file ZIP tải xuống", ex);
        }
    }

        @Override
        @Transactional
        public MeetingResponseDTO renameMeeting(UUID meetingId, RenameFileRequest request) {
        User currentUser = getCurrentUser();
        Meeting meeting = getMeetingForUser(meetingId, currentUser);

        String fileName = request == null || request.getFileName() == null
            ? ""
            : request.getFileName().trim();
        if (fileName.isBlank() || fileName.length() > 500
            || !fileName.matches("[A-Za-z0-9._-]+")
            || !(fileName.toLowerCase().endsWith(".mp3")
                || fileName.toLowerCase().endsWith(".mp4")
                || fileName.toLowerCase().endsWith(".m4a")
                || fileName.toLowerCase().endsWith(".mkv"))) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_FILENAME", "Tên file không hợp lệ");
        }

        MediaFile mediaFile = getMediaFile(meeting);
        mediaFile.setOriginal_name(fileName);
        mediaFileRepository.save(mediaFile);
        return toResponse(meeting);
        }

    private Meeting getMeetingForUser(UUID meetingId, User currentUser) {
        Meeting meeting = meetingRepository.findById(meetingId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "MEETING_NOT_FOUND", "Không tìm thấy cuộc họp"));
        if (!meeting.getWorkspace_id().equals(currentUser.getId())) {
            log.warn("[file-access] action=OWNERSHIP_DENIED meetingId={} userId={}", meetingId, currentUser.getId());
            throw new BusinessException(HttpStatus.FORBIDDEN, "MEETING_ACCESS_DENIED",
                    "Bạn không có quyền truy cập cuộc họp này");
        }
        return meeting;
    }

    private MediaFile getUploadedMediaFile(Meeting meeting, UUID userId) {
        MediaFile mediaFile = getMediaFile(meeting);
        if (!MediaFileStatus.UPLOADED.equals(mediaFile.getStatus())) {
            throw new ResourceNotFoundException(
                    "MEDIA_FILE_UNAVAILABLE", "File cuộc họp hiện không khả dụng");
        }
        if (!minioService.objectExists(mediaFile.getObject_key())) {
            log.warn("[file-access] action=OBJECT_REVOKED_OR_MISSING meetingId={} userId={}",
                    meeting.getId(), userId);
            throw new ResourceNotFoundException(
                    "MEDIA_OBJECT_NOT_FOUND", "File cuộc họp không còn tồn tại trên hệ thống lưu trữ");
        }
        return mediaFile;
    }

    private int resolveTtlSeconds(Integer requestedTtl) {
        int minTtl = presignMinExpirySeconds > 0 ? presignMinExpirySeconds : 60;
        int maxTtl = presignMaxExpirySeconds >= minTtl ? presignMaxExpirySeconds : 3600;
        int effectiveTtl = requestedTtl != null ? requestedTtl : (playbackUrlExpirySeconds > 0 ? playbackUrlExpirySeconds : 900);
        if (effectiveTtl < minTtl || effectiveTtl > maxTtl) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_PRESIGN_TTL",
                    "TTL phải nằm trong khoảng " + minTtl + " đến " + maxTtl + " giây");
        }
        return effectiveTtl;
    }

    private String normalizeAccessPurpose(String purpose) {
        String normalized = (purpose == null || purpose.isBlank()) ? "DOWNLOAD" : purpose.trim().toUpperCase();
        if (!"DOWNLOAD".equals(normalized) && !"PLAYBACK".equals(normalized)) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_ACCESS_PURPOSE",
                    "purpose chỉ hỗ trợ DOWNLOAD hoặc PLAYBACK");
        }
        return normalized;
    }

    private String signAccessPayload(Map<String, Object> payload) {
        String secret = requireFileAccessSecret();
        try {
            byte[] payloadBytes = OBJECT_MAPPER.writeValueAsBytes(payload);
            String encodedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadBytes);
            byte[] signature = hmacSha256(encodedPayload.getBytes(StandardCharsets.UTF_8), secret);
            String encodedSignature = Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
            return encodedPayload + "." + encodedSignature;
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Không thể ký token truy cập file", ex);
        }
    }

    private Map<String, Object> verifyAndParseAccessToken(String token) {
        String secret = requireFileAccessSecret();
        String[] parts = token.split("\\.");
        if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "INVALID_ACCESS_TOKEN",
                    "Token truy cập file không hợp lệ");
        }
        try {
            byte[] expectedSig = hmacSha256(parts[0].getBytes(StandardCharsets.UTF_8), secret);
            byte[] actualSig = Base64.getUrlDecoder().decode(parts[1]);
            if (!MessageDigest.isEqual(expectedSig, actualSig)) {
                log.warn("[file-access] action=INVALID_TOKEN_SIGNATURE");
                throw new BusinessException(HttpStatus.UNAUTHORIZED, "INVALID_ACCESS_TOKEN",
                        "Chữ ký token truy cập file không hợp lệ");
            }
            byte[] payloadBytes = Base64.getUrlDecoder().decode(parts[0]);
            Map<String, Object> claims = OBJECT_MAPPER.readValue(payloadBytes, new TypeReference<>() {});
            if (!(claims.get("exp") instanceof Number expiry)
                    || !(claims.get("iat") instanceof Number issuedAt)) {
                throw new BusinessException(HttpStatus.UNAUTHORIZED, "INVALID_ACCESS_TOKEN",
                        "Token thiếu thông tin thời hạn");
            }
            long expiryEpoch = expiry.longValue();
            long issuedAtEpoch = issuedAt.longValue();
            if (expiryEpoch <= issuedAtEpoch
                    || issuedAtEpoch > Instant.now().plusSeconds(60).getEpochSecond()) {
                throw new BusinessException(HttpStatus.UNAUTHORIZED, "INVALID_ACCESS_TOKEN",
                        "Thời hạn token truy cập file không hợp lệ");
            }
            return claims;
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "INVALID_ACCESS_TOKEN",
                    "Token truy cập file không hợp lệ");
        }
    }

    private String stringClaim(Map<String, Object> claims, String key) {
        Object value = claims.get(key);
        if (!(value instanceof String stringValue)) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "INVALID_ACCESS_TOKEN",
                    "Token thiếu trường " + key);
        }
        return stringValue;
    }

    private UUID parseUuidClaim(Map<String, Object> claims, String key) {
        Object value = claims.get(key);
        if (value == null) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "INVALID_ACCESS_TOKEN",
                    "Token thiếu trường " + key);
        }
        try {
            return UUID.fromString(value.toString());
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "INVALID_ACCESS_TOKEN",
                    "Token chứa định danh không hợp lệ: " + key);
        }
    }

    private byte[] hmacSha256(byte[] data, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(data);
    }

    private String requireFileAccessSecret() {
        if (fileAccessTokenSecret == null
                || fileAccessTokenSecret.isBlank()
                || fileAccessTokenSecret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "FILE_ACCESS_TOKEN_UNAVAILABLE",
                    "Temporary file access is not configured");
        }
        return fileAccessTokenSecret;
    }

    private MediaFile getMediaFile(Meeting meeting) {
        MediaFile mediaFile = mediaFileRepository.findById(meeting.getMedia_file_id())
                .orElseThrow(() -> new ResourceNotFoundException(
                        "MEDIA_FILE_NOT_FOUND", "Không tìm thấy file của cuộc họp"));
        if (MediaFileStatus.TRASHED.equals(mediaFile.getStatus())) {
            throw new ResourceNotFoundException(
                    "MEDIA_FILE_IN_TRASH", "File của cuộc họp đang nằm trong thùng rác");
        }
        return mediaFile;
    }

    private String buildUniqueZipEntryName(Set<String> usedEntryNames, String originalName) {
        String safeName = originalName == null || originalName.isBlank() ? "meeting-file" : originalName;
        if (usedEntryNames.add(safeName)) {
            return safeName;
        }

        int dotIndex = safeName.lastIndexOf('.');
        String baseName = dotIndex > 0 ? safeName.substring(0, dotIndex) : safeName;
        String extension = dotIndex > 0 ? safeName.substring(dotIndex) : "";
        int copyIndex = 2;
        String candidate;
        do {
            candidate = baseName + " (" + copyIndex + ")" + extension;
            copyIndex++;
        } while (!usedEntryNames.add(candidate));
        return candidate;
    }

    private MeetingResponseDTO toResponse(Meeting meeting) {
        MediaFile mediaFile = mediaFileRepository.findById(meeting.getMedia_file_id())
                .filter(item -> !MediaFileStatus.TRASHED.equals(item.getStatus()))
                .orElse(null);
        return new MeetingResponseDTO(
                meeting.getId(),
                meeting.getTitle(),
                meeting.getStatus(),
                meeting.getMedia_file_id(),
                mediaFile == null ? null : mediaFile.getOriginal_name(),
                mediaFile == null ? null : mediaFile.getMime_type(),
                mediaFile == null ? null : mediaFile.getFile_size_bytes(),
                mediaFile == null ? null : mediaFile.getDuration_seconds(),
                meeting.getCreated_at(),
                meeting.getUpdated_at(),
                meeting.getActive_job_id());
    }

    private MeetingStatus parseStatus(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return MeetingStatus.valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_MEETING_STATUS",
                    "status phải là UNPROCESSED, PENDING, PROCESSING, COMPLETED hoặc FAILED");
        }
    }

    private Sort parseSort(String value) {
        String sortValue = value == null || value.isBlank() ? "created_at,desc" : value.trim();
        String[] parts = sortValue.split(",", -1);
        String property = parts[0];
        if (!property.equals("created_at") && !property.equals("updated_at")
                && !property.equals("title") && !property.equals("status")) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_SORT", "Trường sort không được hỗ trợ");
        }
        Sort.Direction direction = parts.length > 1 && parts[1].equalsIgnoreCase("asc")
                ? Sort.Direction.ASC
                : Sort.Direction.DESC;
        return Sort.by(direction, property);
    }

    private User getCurrentUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Yêu cầu đăng nhập");
        }
        String identifier = authentication.getName();
        return userRepository.findByEmail(identifier)
                .or(() -> userRepository.findByPhone(identifier))
                .orElseThrow(() -> new BusinessException(
                        HttpStatus.UNAUTHORIZED, "USER_NOT_FOUND", "Không tìm thấy người dùng đăng nhập"));
    }
}
