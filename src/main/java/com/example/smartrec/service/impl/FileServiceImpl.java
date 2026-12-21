package com.example.smartrec.service.impl;

import java.time.LocalDate;
import java.time.Instant;
import java.io.InputStream;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import com.example.smartrec.entity.MediaFile;
import com.example.smartrec.entity.MediaFileStatus;
import com.example.smartrec.entity.Meeting;
import com.example.smartrec.entity.MeetingStatus;
import com.example.smartrec.entity.PendingMediaUpload;
import com.example.smartrec.entity.User;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.FileUploadResponse;
import com.example.smartrec.model.dto.PendingSimpleUploadResponse;
import com.example.smartrec.model.dto.SimpleUploadCompleteRequest;
import com.example.smartrec.model.dto.SimpleUploadPresignRequest;
import com.example.smartrec.model.dto.SimpleUploadPresignResponse;
import com.example.smartrec.model.dto.UploadDuplicateCheckRequest;
import com.example.smartrec.model.dto.UploadDuplicateCheckResponse;
import com.example.smartrec.repository.MediaFileRepository;
import com.example.smartrec.repository.MeetingRepository;
import com.example.smartrec.repository.PendingMediaUploadRepository;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.service.FileService;
import com.example.smartrec.service.FileChecksumService;
import com.example.smartrec.service.MinioService;
import com.example.smartrec.util.MediaUploadPolicy;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class FileServiceImpl implements FileService {
    private static final int CURRENT_FINGERPRINT_VERSION = 2;
    private static final Logger log = LoggerFactory.getLogger(FileServiceImpl.class);
    private static final ReentrantLock[] SIMPLE_CONFIRM_LOCKS = createConfirmationLocks();

    private static final long MAX_FILE_SIZE = 2L * 1024 * 1024 * 1024;
    private static final int SIMPLE_UPLOAD_PRESIGN_EXPIRES_SECONDS = 20 * 60;
    

    private static ReentrantLock[] createConfirmationLocks() {
        ReentrantLock[] locks = new ReentrantLock[64];
        for (int index = 0; index < locks.length; index++) locks[index] = new ReentrantLock();
        return locks;
    }

    private final MediaFileRepository mediaFileRepository;
    private final MeetingRepository meetingRepository;
    private final PendingMediaUploadRepository pendingUploadRepository;
    private final UserRepository userRepository;
    private final MinioService minioService;
    private final FileChecksumService fileChecksumService;
    @Qualifier("applicationTaskExecutor")
    private final TaskExecutor applicationTaskExecutor;
    @Override
    @Transactional
    public PendingSimpleUploadResponse upLoadFile(MultipartFile file, String title) {
        long totalStartNanos = System.nanoTime();
        validateFile(file);
        String originalName = file.getOriginalFilename();
        String safeFileName = sanitizeFileName(originalName);

        User user = getCurrentUser();
        String objectKey = buildUniquePendingObjectKey(user, safeFileName);
        log.info(
                "[simple-upload] prepared fileName={}, safeFileName={}, sizeBytes={}, contentType={}, userId={}, workspaceId={}, objectKey={}",
                originalName,
                safeFileName,
                file.getSize(),
                file.getContentType(),
                user.getId(),
                user.getId(),
                objectKey);

        try {
            long minioStartNanos = System.nanoTime();
            log.info("[simple-upload] MinIO upload start objectKey={}, sizeBytes={}", objectKey, file.getSize());
            minioService.upLoad(file, objectKey);
            log.info("[simple-upload] MinIO upload finish objectKey={}, elapsedMs={}", objectKey,
                    elapsedMs(minioStartNanos));
        } catch (Exception e) {
            log.error("[simple-upload] MinIO upload failed objectKey={}", objectKey, e);
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "ERR_MINIO_UNAVAILABLE",
                    "Không thể kết nối hoặc upload file lên MinIO");
        }

        String mimeType = normalizeMimeType(file.getContentType());
        try {
            pendingUploadRepository.save(PendingMediaUpload.builder()
                    .userId(user.getId()).objectKey(objectKey).fileName(safeFileName).fileSizeBytes(file.getSize())
                    .mimeType(mimeType).title(title).expiresAt(Instant.now().plusSeconds(24 * 60 * 60)).build());
        } catch (RuntimeException databaseError) {
            try {
                minioService.delete(objectKey);
            } catch (Exception cleanupError) {
                log.warn("[simple-upload] pending record failure cleanup failed objectKey={}", objectKey, cleanupError);
            }
            throw databaseError;
        }
        PendingSimpleUploadResponse response = new PendingSimpleUploadResponse(
                objectKey, safeFileName, file.getSize(), mimeType, title, null, null, null);
        log.info("[simple-upload] temporary upload finished objectKey={}, totalMs={}",
                objectKey, elapsedMs(totalStartNanos));
        return response;
    }

    @Override
    public SimpleUploadPresignResponse presignSimpleUpload(SimpleUploadPresignRequest request) {
        if (request == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Upload request không được null");
        }
        validateSimpleUploadMetadata(request.getFileName(), request.getFileSize(), request.getMimeType());

        User user = getCurrentUser();
        String safeFileName = sanitizeFileName(request.getFileName());
        String objectKey = buildUniquePendingObjectKey(user, safeFileName);
        pendingUploadRepository.saveAndFlush(PendingMediaUpload.builder()
                .userId(user.getId()).objectKey(objectKey).fileName(safeFileName)
                .fileSizeBytes(request.getFileSize()).mimeType(normalizeMimeType(request.getMimeType()))
                .title(request.getTitle()).expiresAt(Instant.now().plusSeconds(24 * 60 * 60)).build());

        try {
            String uploadUrl = minioService.presignPutObject(objectKey, SIMPLE_UPLOAD_PRESIGN_EXPIRES_SECONDS);
            log.info("[simple-upload] presigned PUT URL issued objectKey={}, sizeBytes={}, expiresIn={}",
                    objectKey, request.getFileSize(), SIMPLE_UPLOAD_PRESIGN_EXPIRES_SECONDS);
            return new SimpleUploadPresignResponse(uploadUrl, objectKey, SIMPLE_UPLOAD_PRESIGN_EXPIRES_SECONDS);
        } catch (Exception e) {
            log.error("[simple-upload] failed to presign PUT URL objectKey={}", objectKey, e);
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "ERR_MINIO_UNAVAILABLE",
                    "Không thể tạo URL upload lên MinIO");
        }
    }

    @Override
    public PendingSimpleUploadResponse prepareSimpleUpload(SimpleUploadCompleteRequest request) {
        if (request == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Upload request không được null");
        }
        validateSimpleUploadMetadata(request.getFileName(), request.getFileSize(), request.getMimeType());
        User user = getCurrentUser();
        validatePendingObjectKey(request.getObjectKey(), user, request.getFileName());
        PendingMediaUpload pending = getPendingUpload(request.getObjectKey(), user);
        ensurePendingMetadataMatches(pending, request);
        ensurePendingState(pending);
        verifyPendingObject(request.getObjectKey(), request.getFileName(), request.getFileSize());
        return new PendingSimpleUploadResponse(request.getObjectKey(), sanitizeFileName(request.getFileName()),
                request.getFileSize(), normalizeMimeType(request.getMimeType()), request.getTitle(),
                request.getQuickFingerprint(), request.getFingerprintVersion(), request.getChecksumSha256());
    }

    @Override
    @Transactional
    public void discardPendingSimpleUpload(String objectKey) {
        User user = getCurrentUser();
        validatePendingObjectKey(objectKey, user, null);
        PendingMediaUpload pending = pendingUploadRepository.findByObjectKeyAndUserIdForUpdate(objectKey, user.getId())
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "PENDING_UPLOAD_NOT_FOUND",
                        "Không tìm thấy tệp đang chờ lưu"));
        if (!"PENDING".equals(pending.getStatus())) return;
        try {
            if (minioService.objectExists(objectKey)) minioService.delete(objectKey);
            pending.setStatus("CANCELLED");
            pendingUploadRepository.save(pending);
        } catch (Exception error) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "ERR_PENDING_UPLOAD_CLEANUP",
                    "Không thể xóa tệp đang chờ lưu. Vui lòng thử lại.");
        }
    }

    @Override
    public UploadDuplicateCheckResponse checkDuplicate(UploadDuplicateCheckRequest request) {
        if (request == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Upload request không được null");
        }
        validateUploadFileIdentity(request.getFileName(), request.getFileSize());

        User user = getCurrentUser();
        String checksumSha256 = normalizeHex(request.getChecksumSha256(), 64, "checksumSha256");
        if (checksumSha256 != null) {
            List<MediaFile> exactMatches = mediaFileRepository.findActiveByUserAndChecksumSha256(
                    user.getId(),
                    checksumSha256);
            if (!exactMatches.isEmpty()) {
                return toDuplicateResponse(exactMatches.get(0));
            }

            return UploadDuplicateCheckResponse.noDuplicate();
        }

        String quickFingerprint = normalizeHex(request.getQuickFingerprint(), 64, "quickFingerprint");
        if (quickFingerprint != null) {
            int fingerprintVersion = request.getFingerprintVersion() == null
                    ? CURRENT_FINGERPRINT_VERSION : request.getFingerprintVersion();
            List<MediaFile> candidates = mediaFileRepository.findActiveByUserAndQuickFingerprintVersion(
                    user.getId(),
                    quickFingerprint,
                    fingerprintVersion);
            if (!candidates.isEmpty()) {
                return toDuplicateResponse(candidates.get(0));
            }
            return UploadDuplicateCheckResponse.noDuplicate();
        }

        return UploadDuplicateCheckResponse.noDuplicate();
    }

    @Override
    @Transactional
    public FileUploadResponse completeSimpleUpload(SimpleUploadCompleteRequest request) {
        CompleteTiming timing = new CompleteTiming(
                request == null ? null : request.getObjectKey(),
                request == null ? null : request.getFileSize());
        boolean logAfterTransaction = TransactionSynchronizationManager.isSynchronizationActive();
        if (logAfterTransaction) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    timing.logAfterTransactionCompletion();
                }
            });
        }
        String lockKey = request == null ? "invalid-request" : String.valueOf(request.getObjectKey());
        ReentrantLock confirmationLock = SIMPLE_CONFIRM_LOCKS[Math.floorMod(lockKey.hashCode(), SIMPLE_CONFIRM_LOCKS.length)];
        confirmationLock.lock();
        boolean unlockAfterTransaction = false;
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    confirmationLock.unlock();
                }
            });
            unlockAfterTransaction = true;
        }
        try {
            long validateStartNanos = System.nanoTime();
            if (request == null) {
                throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Upload request không được null");
            }
            validateSimpleUploadMetadata(request.getFileName(), request.getFileSize(), request.getMimeType());

            User user = getCurrentUser();
            UUID userId = user.getId();
            UUID workspaceId = userId;
            String safeFileName = sanitizeFileName(request.getFileName());
            String confirmedObjectKey = buildConfirmedObjectKey(user, request.getObjectKey(), safeFileName);
            log.info(
                    "[simple-upload] confirm received objectKey={}, fileName={}, safeFileName={}, requestFileSize={}, mimeType={}, titlePresent={}, userId={}, workspaceId={}",
                    request.getObjectKey(), request.getFileName(), safeFileName,
                    request.getFileSize(), request.getMimeType(),
                    request.getTitle() != null && !request.getTitle().isBlank(), userId, workspaceId);
            validatePendingObjectKey(request.getObjectKey(), user, safeFileName);
            PendingMediaUpload pending = pendingUploadRepository
                    .findByObjectKeyAndUserIdForUpdate(request.getObjectKey(), userId)
                    .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "PENDING_UPLOAD_NOT_FOUND",
                            "Không tìm thấy tệp tải lên đang chờ lưu"));
            ensurePendingMetadataMatches(pending, request);
            timing.validateObjectMs = elapsedMs(validateStartNanos);

            long quickFingerprintStartNanos = System.nanoTime();
            String quickFingerprint = normalizeHex(request.getQuickFingerprint(), 64, "quickFingerprint");
            int fingerprintVersion = request.getFingerprintVersion() == null
                    ? CURRENT_FINGERPRINT_VERSION : request.getFingerprintVersion();
            if (quickFingerprint != null && fingerprintVersion != CURRENT_FINGERPRINT_VERSION) {
                throw new BusinessException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_FINGERPRINT_VERSION",
                        "Fingerprint version không được hỗ trợ");
            }
            timing.quickFingerprintMs = elapsedMs(quickFingerprintStartNanos);

            long idempotencyStartNanos = System.nanoTime();
            FileUploadResponse existing = findExistingUploadResponse(
                    confirmedObjectKey, userId, quickFingerprint, fingerprintVersion);
            timing.idempotencyLookupMs = elapsedMs(idempotencyStartNanos);
            timing.databaseMs += timing.idempotencyLookupMs;
            if (existing != null) {
                return existing;
            }
            ensurePendingState(pending);

            long statStartNanos = System.nanoTime();
            String verificationObjectKey = minioService.objectExists(request.getObjectKey())
                    ? request.getObjectKey() : confirmedObjectKey;
            verifyPendingObject(verificationObjectKey, request.getFileName(), request.getFileSize());
            timing.minioStatMs = elapsedMs(statStartNanos);
            timing.verifyObjectMs = elapsedMs(statStartNanos);

            String suppliedChecksum = normalizeHex(request.getChecksumSha256(), 64, "checksumSha256");
            String checksumSha256 = suppliedChecksum;
            if (checksumSha256 == null) {
                long shaStartNanos = System.nanoTime();
                timing.minioFullObjectStreams = 1;
                checksumSha256 = fileChecksumService.calculateSha256(verificationObjectKey);
                timing.sha256Ms = elapsedMs(shaStartNanos);
            }

            long duplicateStartNanos = System.nanoTime();
            List<MediaFile> checksumDuplicates = mediaFileRepository.findActiveByUserAndChecksumSha256(
                    userId, checksumSha256);
            timing.duplicateCheckMs = elapsedMs(duplicateStartNanos);
            timing.databaseMs += timing.duplicateCheckMs;
            if (!checksumDuplicates.isEmpty()) {
                MediaFile existingByChecksum = checksumDuplicates.get(0);
                deleteUploadedDuplicateObject(verificationObjectKey, existingByChecksum.getObject_key());
                throw new BusinessException(
                        HttpStatus.CONFLICT,
                        "FILE_ALREADY_EXISTS",
                        "File đã có trong hệ thống: " + existingByChecksum.getOriginal_name());
            }

            if (!verificationObjectKey.equals(confirmedObjectKey)) {
                try {
                    minioService.composeObjects(confirmedObjectKey, List.of(verificationObjectKey));
                    if (minioService.getObjectSize(confirmedObjectKey) != request.getFileSize()) {
                        minioService.delete(confirmedObjectKey);
                        throw new BusinessException(HttpStatus.BAD_REQUEST, "OBJECT_SIZE_MISMATCH",
                                "Kích thước tệp sau khi xác nhận không khớp");
                    }
                    minioService.delete(verificationObjectKey);
                } catch (BusinessException error) {
                    throw error;
                } catch (Exception error) {
                    throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "ERR_PENDING_UPLOAD_CONFIRM",
                            "Không thể chuyển tệp sang danh sách cuộc họp");
                }
            }

            FileUploadResponse response = createUploadRecords(
                    workspaceId,
                    userId,
                    safeFileName,
                    confirmedObjectKey,
                    normalizeMimeType(request.getMimeType()),
                    request.getFileSize(),
                    request.getTitle(),
                    checksumSha256,
                    quickFingerprint,
                    timing);
            pending.setStatus("CONFIRMED");
            pendingUploadRepository.save(pending);
            if (suppliedChecksum != null) {
                UUID mediaFileId = response.getId();
                String finalChecksum = suppliedChecksum;
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        applicationTaskExecutor.execute(() -> verifyClientChecksumAsync(
                                mediaFileId, confirmedObjectKey, finalChecksum));
                    }
                });
            }
            return response;
        } finally {
            if (logAfterTransaction) {
                timing.markServiceExit();
            } else {
                timing.logSummary();
            }
            if (!unlockAfterTransaction) confirmationLock.unlock();
        }
    }

    private void verifyClientChecksumAsync(UUID mediaFileId, String objectKey, String clientChecksum) {
        MediaFile currentMediaFile = mediaFileRepository.findById(mediaFileId).orElse(null);
        if (currentMediaFile == null) return;
        long startedAt = System.nanoTime();
        try {
            String serverChecksum = fileChecksumService.calculateSha256(objectKey);
            List<MediaFile> duplicateRows = mediaFileRepository.findActiveByUserAndChecksumSha256ExcludingId(
                    currentMediaFile.getUploaded_by(),
                    serverChecksum,
                    mediaFileId);
            if (serverChecksum.equalsIgnoreCase(clientChecksum) && duplicateRows.isEmpty()) {
                log.info("[single-upload] background checksum verified mediaFileId={}, objectKey={}, backgroundSha256Ms={}",
                        mediaFileId, objectKey, elapsedMs(startedAt));
                return;
            }
            mediaFileRepository.findById(mediaFileId).ifPresent(mediaFile -> {
                mediaFile.setChecksumSha256(null);
                mediaFile.setQuickFingerprint(null);
                mediaFile.setStatus(MediaFileStatus.INTEGRITY_FAILED);
                mediaFileRepository.save(mediaFile);
                meetingRepository.findByMediaFileId(mediaFileId).ifPresent(meeting -> {
                    meeting.setStatus(MeetingStatus.FAILED);
                    meetingRepository.save(meeting);
                });
                if (!duplicateRows.isEmpty()) {
                    deleteUploadedDuplicateObject(objectKey, duplicateRows.get(0).getObject_key());
                }
            });
            log.error("[single-upload] background checksum validation failed mediaFileId={}, objectKey={}, clientChecksum={}, serverChecksum={}, duplicateMediaFileId={}, backgroundSha256Ms={}",
                    mediaFileId, objectKey, clientChecksum, serverChecksum,
                    duplicateRows.isEmpty() ? null : duplicateRows.get(0).getId(), elapsedMs(startedAt));
        } catch (Exception e) {
            currentMediaFile.setChecksumSha256(null);
            currentMediaFile.setQuickFingerprint(null);
            currentMediaFile.setStatus(MediaFileStatus.INTEGRITY_FAILED);
            mediaFileRepository.save(currentMediaFile);
            log.error("[single-upload] background checksum verification failed mediaFileId={}, objectKey={}, backgroundSha256Ms={}",
                    mediaFileId, objectKey, elapsedMs(startedAt), e);
        }
    }

    private static final class CompleteTiming {
        private final long completeStartNanos = System.nanoTime();
        private final long completeStartEpochMs = System.currentTimeMillis();
        private final String objectKey;
        private final Long fileSize;
        private long validateObjectMs;
        private long idempotencyLookupMs;
        private long minioStatMs;
        private long verifyObjectMs;
        private long durationProbeMs;
        private long quickFingerprintMs;
        private long sha256Ms;
        private long duplicateCheckMs;
        private int minioFullObjectStreams;
        private long mediaFileSaveMs;
        private long meetingSaveMs;
        private long databaseMs;
        private long serviceExitNanos;
        private boolean summaryLogged;

        private CompleteTiming(String objectKey, Long fileSize) {
            this.objectKey = objectKey;
            this.fileSize = fileSize;
        }

        private void logSummary() {
            if (summaryLogged) return;
            summaryLogged = true;
            long totalCompleteMs = elapsedMs(completeStartNanos);
            long measuredMs = validateObjectMs + minioStatMs + quickFingerprintMs + sha256Ms + databaseMs;
            long otherMs = Math.max(0, totalCompleteMs - measuredMs);
            log.info("[single-complete] summary completeStartEpochMs={} objectKey={} fileSize={} statObjectMs={} verifyObjectMs={} sha256Ms={} minioFullObjectStreams={} duplicateQueryMs={} durationProbeMs={} mediaFileSaveMs={} meetingSaveMs={} databaseMs={} totalMs={} validateObjectMs={} idempotencyLookupMs={} quickFingerprintMs={} duplicateCheckMs={} otherMs={}",
                    completeStartEpochMs, objectKey, fileSize, minioStatMs, verifyObjectMs, sha256Ms,
                    minioFullObjectStreams, duplicateCheckMs, durationProbeMs,
                    mediaFileSaveMs, meetingSaveMs, databaseMs, totalCompleteMs,
                    validateObjectMs, idempotencyLookupMs, quickFingerprintMs, duplicateCheckMs, otherMs);
        }

        private void markServiceExit() {
            serviceExitNanos = System.nanoTime();
        }

        private void logAfterTransactionCompletion() {
            if (serviceExitNanos != 0) {
                long transactionCompletionMs = (System.nanoTime() - serviceExitNanos) / 1_000_000;
                databaseMs += transactionCompletionMs;
            }
            logSummary();
        }
    }

    private FileUploadResponse createUploadRecords(
            UUID workspaceId,
            UUID userId,
            String safeFileName,
            String objectKey,
            String mimeType,
            Long fileSize,
            String title,
            String checksumSha256,
            String quickFingerprint) {
        return createUploadRecords(
                workspaceId, userId, safeFileName, objectKey, mimeType, fileSize,
                title, checksumSha256, quickFingerprint, null);
    }

    private FileUploadResponse createUploadRecords(
            UUID workspaceId,
            UUID userId,
            String safeFileName,
            String objectKey,
            String mimeType,
            Long fileSize,
            String title,
            String checksumSha256,
            String quickFingerprint,
            CompleteTiming timing) {
        log.info(
                "[simple-upload] create records start objectKey={}, originalName={}, fileSizeBytes={}, mimeType={}, status={}, uploadedBy={}, workspaceId={}",
                objectKey,
                safeFileName,
                fileSize,
                normalizeMimeType(mimeType),
                MediaFileStatus.UPLOADED,
                userId,
                workspaceId);

        MediaFile mediaFile = MediaFile.builder()
                .workspace_id(workspaceId)
                .uploaded_by(userId)
                .original_name(safeFileName)
                .object_key(objectKey)
                .mime_type(normalizeMimeType(mimeType))
                .file_size_bytes(fileSize)
                .checksumSha256(checksumSha256)
                .quickFingerprint(quickFingerprint)
                .fingerprintVersion(quickFingerprint == null ? null : CURRENT_FINGERPRINT_VERSION)
                .status(MediaFileStatus.UPLOADED)
                .build();
        MediaFile savedMediaFile;
        long mediaFileSaveStartNanos = System.nanoTime();
        try {
            savedMediaFile = mediaFileRepository.saveAndFlush(mediaFile);
            log.info("[simple-upload] MediaFile DB save success mediaFileId={}, objectKey={}, elapsedMs={}",
                    savedMediaFile.getId(), objectKey, elapsedMs(mediaFileSaveStartNanos));
        } catch (DataAccessException e) {
            MediaFile existingDuplicate = findChecksumDuplicate(userId, checksumSha256);
            if (existingDuplicate != null) {
                deleteUploadedDuplicateObject(objectKey, existingDuplicate.getObject_key());
                throw new BusinessException(
                        HttpStatus.CONFLICT,
                        "FILE_ALREADY_EXISTS",
                        "File đã có trong hệ thống: " + existingDuplicate.getOriginal_name());
            }
            log.error(
                    "[simple-upload] MediaFile DB save failed objectKey={}, originalName={}, fileSizeBytes={}, mimeType={}, status={}, uploadedBy={}, workspaceId={}",
                    objectKey,
                    safeFileName,
                    fileSize,
                    normalizeMimeType(mimeType),
                    MediaFileStatus.UPLOADED,
                    userId,
                    workspaceId,
                    e);
            throw e;
        } finally {
            if (timing != null) {
                timing.mediaFileSaveMs = elapsedMs(mediaFileSaveStartNanos);
                timing.databaseMs += timing.mediaFileSaveMs;
            }
        }

        long meetingSaveStartNanos = System.nanoTime();
        Meeting meeting = Meeting.builder()
                .workspace_id(workspaceId)
                .media_file_id(savedMediaFile.getId())
                .title(title == null || title.isBlank() ? safeFileName : title)
                .status(MeetingStatus.UNPROCESSED)
                .build();
        Meeting savedMeeting;
        try {
            savedMeeting = meetingRepository.saveAndFlush(meeting);
            log.info("[simple-upload] Meeting DB save success meetingId={}, mediaFileId={}, workspaceId={}, title={}, status={}, elapsedMs={}",
                    savedMeeting.getId(),
                    savedMediaFile.getId(),
                    workspaceId,
                    meeting.getTitle(),
                    MeetingStatus.UNPROCESSED,
                    elapsedMs(meetingSaveStartNanos));
        } catch (DataAccessException e) {
            log.error(
                    "[simple-upload] Meeting DB save failed mediaFileId={}, workspaceId={}, title={}, status={}",
                    savedMediaFile.getId(),
                    workspaceId,
                    meeting.getTitle(),
                    MeetingStatus.UNPROCESSED,
                    e);
            throw e;
        } finally {
            if (timing != null) {
                timing.meetingSaveMs = elapsedMs(meetingSaveStartNanos);
                timing.databaseMs += timing.meetingSaveMs;
            }
        }

        return toFileUploadResponse(savedMediaFile, savedMeeting);
    }

    private void deleteUploadedDuplicateObject(String uploadedObjectKey, String existingObjectKey) {
        if (uploadedObjectKey == null || uploadedObjectKey.equals(existingObjectKey)) {
            return;
        }
        try {
            minioService.delete(uploadedObjectKey);
        } catch (Exception e) {
            log.warn("[simple-upload] could not delete duplicate uploaded object objectKey={}", uploadedObjectKey, e);
        }
    }

    private MediaFile findChecksumDuplicate(UUID userId, String checksumSha256) {
        if (checksumSha256 == null || checksumSha256.isBlank()) {
            return null;
        }
        List<MediaFile> duplicates = mediaFileRepository.findActiveByUserAndChecksumSha256(userId, checksumSha256);
        return duplicates.isEmpty() ? null : duplicates.get(0);
    }

    private FileUploadResponse findExistingUploadResponse(
            String objectKey, UUID userId, String quickFingerprint, int fingerprintVersion) {
        List<MediaFile> mediaFiles = mediaFileRepository.findAllByObjectKey(objectKey);
        if (mediaFiles.isEmpty()) {
            log.info("[simple-upload] complete idempotency lookup miss objectKey={}", objectKey);
            return null;
        }

        log.info("[simple-upload] complete idempotency lookup hit objectKey={}, mediaFileCount={}",
                objectKey, mediaFiles.size());
        MediaFile mediaFile = mediaFiles.stream()
                .filter(item -> userId.equals(item.getUploaded_by()))
                .findFirst()
                .orElseThrow(() -> new BusinessException(HttpStatus.FORBIDDEN, "INVALID_OBJECT_KEY",
                        "Object key không thuộc người dùng hiện tại"));

        // An older/recovered completion may omit metadata. Only fill missing
        // fields; never replace an existing fingerprint or its version.
        if (quickFingerprint != null) {
            boolean changed = false;
            if (mediaFile.getQuickFingerprint() == null
                    && (mediaFile.getFingerprintVersion() == null
                        || mediaFile.getFingerprintVersion() == fingerprintVersion)) {
                mediaFile.setQuickFingerprint(quickFingerprint);
                changed = true;
            }
            if (mediaFile.getFingerprintVersion() == null
                    && quickFingerprint.equals(mediaFile.getQuickFingerprint())) {
                mediaFile.setFingerprintVersion(fingerprintVersion);
                changed = true;
            }
            if (changed) mediaFileRepository.save(mediaFile);
        }

        Meeting meeting = meetingRepository.findByMediaFileId(mediaFile.getId())
                .orElseGet(() -> {
                    long meetingSaveStartNanos = System.nanoTime();
                    log.warn("[simple-upload] complete repairing missing Meeting for mediaFileId={}, objectKey={}",
                            mediaFile.getId(), objectKey);
                    Meeting repairedMeeting = meetingRepository.saveAndFlush(Meeting.builder()
                            .workspace_id(mediaFile.getWorkspace_id())
                            .media_file_id(mediaFile.getId())
                            .title(mediaFile.getOriginal_name())
                            .status(MeetingStatus.UNPROCESSED)
                            .build());
                    log.info("[simple-upload] complete repaired Meeting meetingId={}, mediaFileId={}, elapsedMs={}",
                            repairedMeeting.getId(), mediaFile.getId(), elapsedMs(meetingSaveStartNanos));
                    return repairedMeeting;
                });
        return toFileUploadResponse(mediaFile, meeting);
    }

    private FileUploadResponse toFileUploadResponse(MediaFile mediaFile, Meeting meeting) {
        return new FileUploadResponse(
                mediaFile.getId(),
                meeting.getId(),
                mediaFile.getOriginal_name(),
                mediaFile.getObject_key(),
                mediaFile.getMime_type(),
                mediaFile.getFile_size_bytes(),
                mediaFile.getDuration_seconds(),
                mediaFile.getStatus(),
                meeting.getStatus().name());
    }

    private void validateFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "ERR_FILE_EMPTY", "File không được để trống ");
        }
        validateSimpleUploadMetadata(file.getOriginalFilename(), file.getSize(), file.getContentType());
        try (InputStream input = file.getInputStream()) {
            if (!MediaUploadPolicy.hasSupportedSignature(file.getOriginalFilename(), input.readNBytes(16))) {
                throw new BusinessException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "ERR_INVALID_FILE_CONTENT",
                        "Nội dung tệp không khớp với phần mở rộng được hỗ trợ");
            }
        } catch (BusinessException error) {
            throw error;
        } catch (Exception error) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "ERR_INVALID_FILE_CONTENT",
                    "Không thể xác minh định dạng tệp");
        }
    }

    private void validateSimpleUploadMetadata(String fileName, Long fileSize, String mimeType) {
        validateUploadFileIdentity(fileName, fileSize);
        if (fileSize > MAX_FILE_SIZE) {
            throw new BusinessException(HttpStatus.PAYLOAD_TOO_LARGE, "ERR_FILE_TOO_LARGE", "File không vượt quá 2GB");
        }
        if (!MediaUploadPolicy.isMimeTypeCompatible(fileName, mimeType)) {
            throw new BusinessException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "ERR_INVALID_FILE_TYPE",
                    "MIME type không khớp với định dạng tệp được hỗ trợ");
        }
    }

    private UploadDuplicateCheckResponse toDuplicateResponse(MediaFile existing) {
        return UploadDuplicateCheckResponse.exactDuplicate(
                existing.getId(),
                existing.getOriginal_name(),
                existing.getFile_size_bytes(),
                existing.getObject_key());
    }

    private String normalizeHex(String value, int expectedLength, String fieldName) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().toLowerCase();
        if (normalized.length() != expectedLength || !normalized.matches("[0-9a-f]+")) {
            throw new BusinessException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_" + fieldName.toUpperCase(),
                    fieldName + " không hợp lệ");
        }
        return normalized;
    }

    private void validateUploadFileIdentity(String fileName, Long fileSize) {
        if (fileSize == null || fileSize <= 0) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "ERR_FILE_EMPTY", "File không được để trống ");
        }
        if (fileName == null || fileName.isBlank()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "ERR_INVALID_FILENAME", "Tên file không hợp lệ");
        }
        if (!MediaUploadPolicy.isSupportedExtension(fileName)) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "ERR_INVALID_FILE_TYPE",
                    "Chỉ hỗ trợ tệp .mp4, .mkv, .mp3, .m4a");
        }
    }

    private boolean isObjectSignatureValid(String objectKey, String fileName) {
        try (InputStream input = minioService.getObject(objectKey)) {
            return MediaUploadPolicy.hasSupportedSignature(fileName, input.readNBytes(16));
        } catch (Exception error) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "ERR_INVALID_FILE_CONTENT",
                    "Không thể xác minh định dạng tệp đã tải lên");
        }
    }

    private long verifyPendingObject(String objectKey, String fileName, Long expectedSize) {
        if (!minioService.objectExists(objectKey)) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "OBJECT_NOT_FOUND",
                    "Không tìm thấy tệp tải lên đang chờ lưu");
        }
        long actualSize;
        try {
            actualSize = minioService.getObjectSize(objectKey);
        } catch (Exception error) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "OBJECT_NOT_FOUND",
                    "Không thể kiểm tra tệp tải lên đang chờ lưu");
        }
        if (expectedSize != null && actualSize != expectedSize) {
            discardInvalidTemporaryObject(objectKey);
            throw new BusinessException(HttpStatus.BAD_REQUEST, "OBJECT_SIZE_MISMATCH",
                    "Kích thước tệp không khớp metadata upload");
        }
        if (!isObjectSignatureValid(objectKey, fileName)) {
            discardInvalidTemporaryObject(objectKey);
            throw new BusinessException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "ERR_INVALID_FILE_CONTENT",
                    "Nội dung tệp không khớp với định dạng được hỗ trợ");
        }
        return actualSize;
    }

    private void discardInvalidTemporaryObject(String objectKey) {
        if (objectKey == null || !objectKey.startsWith("tmp/pending/")) return;
        try {
            minioService.delete(objectKey);
        } catch (Exception cleanupError) {
            log.warn("[simple-upload] rejected pending object cleanup failed objectKey={}", objectKey, cleanupError);
        }
    }

    private String buildUniquePendingObjectKey(User user, String safeFileName) {
        return "tmp/pending/" + user.getId() + "/" + UUID.randomUUID() + "_" + safeFileName;
    }

    private String buildConfirmedObjectKey(User user, String pendingObjectKey, String safeFileName) {
        String leafName = pendingObjectKey.substring(pendingObjectKey.lastIndexOf('/') + 1);
        int separator = leafName.indexOf('_');
        try {
            UUID uploadId = UUID.fromString(leafName.substring(0, separator));
            return user.getId() + "/meetings/" + uploadId + "_" + safeFileName;
        } catch (RuntimeException error) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_OBJECT_KEY",
                    "Mã tệp tải lên không hợp lệ");
        }
    }

    private String buildUserObjectPrefix(User user) {
        String accountName = sanitizeAccountName(user.getFull_name());
        LocalDate now = LocalDate.now();
        return accountName
                + "/"
                + String.format("%02d", now.getMonthValue())
                + "-" + now.getYear()
                + "/";
    }

    private void validatePendingObjectKey(String objectKey, User user, String fileName) {
        if (!isValidPendingObjectKey(objectKey, user, fileName)) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "INVALID_OBJECT_KEY",
                    "Tệp tải lên không thuộc người dùng hiện tại");
        }
    }

    private PendingMediaUpload getPendingUpload(String objectKey, User user) {
        return pendingUploadRepository.findByObjectKeyAndUserId(objectKey, user.getId())
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "PENDING_UPLOAD_NOT_FOUND",
                        "Không tìm thấy tệp tải lên đang chờ lưu"));
    }

    private void ensurePendingMetadataMatches(PendingMediaUpload pending, SimpleUploadCompleteRequest request) {
        boolean matches = pending.getFileSizeBytes().equals(request.getFileSize())
                && pending.getFileName().equals(sanitizeFileName(request.getFileName()))
                && pending.getMimeType().equalsIgnoreCase(normalizeMimeType(request.getMimeType()))
                && java.util.Objects.equals(pending.getTitle(), request.getTitle());
        if (!matches) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "PENDING_UPLOAD_METADATA_MISMATCH",
                    "Thông tin tệp không khớp với upload tạm đã được cấp");
        }
    }

    private void ensurePendingState(PendingMediaUpload pending) {
        if ("CONFIRMED".equals(pending.getStatus())) {
            throw new BusinessException(HttpStatus.CONFLICT, "PENDING_UPLOAD_ALREADY_CONFIRMED",
                    "Tệp này đã được xác nhận lưu");
        }
        if (!"PENDING".equals(pending.getStatus()) || pending.getExpiresAt().isBefore(Instant.now())) {
            throw new BusinessException(HttpStatus.CONFLICT, "PENDING_UPLOAD_NOT_ACTIVE",
                    "Tệp tải lên đã bị hủy hoặc hết hạn");
        }
    }

    private boolean isValidPendingObjectKey(String objectKey, User user, String fileName) {
        if (objectKey == null || objectKey.isBlank() || user == null || user.getId() == null) return false;
        String prefix = "tmp/pending/" + user.getId() + "/";
        if (!objectKey.startsWith(prefix)) return false;
        String leafName = objectKey.substring(prefix.length());
        if (leafName.isBlank() || leafName.contains("/")) return false;
        int separator = leafName.indexOf('_');
        if (separator <= 0) return false;
        try {
            UUID.fromString(leafName.substring(0, separator));
        } catch (IllegalArgumentException error) {
            return false;
        }
        return fileName == null || leafName.endsWith("_" + sanitizeFileName(fileName));
    }

    private String normalizeMimeType(String mimeType) {
        return mimeType == null || mimeType.isBlank() ? "application/octet-stream" : mimeType;
    }

    private String sanitizeFileName(String fileName) {
        return fileName
                .replace("\\", "_")
                .replace("/", "_")
                .replace("..", "_")
                .replaceAll(
                        "[^a-zA-Z0-9._-]",
                        "_");
    }

    private String sanitizeAccountName(String accountName) {
        if (accountName == null || accountName.isBlank()) {
            return "unknown_user";
        }

        return accountName.trim().replaceAll("[\\\\/:*?\"<>|]", "");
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
                        HttpStatus.UNAUTHORIZED,
                        "USER_NOT_FOUND",
                        "Không tìm thấy người dùng đăng nhập"));
    }

    private static long elapsedMs(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000;
    }
}
