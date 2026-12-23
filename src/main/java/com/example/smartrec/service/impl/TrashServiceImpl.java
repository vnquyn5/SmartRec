package com.example.smartrec.service.impl;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.smartrec.entity.Job;
import com.example.smartrec.entity.MediaFile;
import com.example.smartrec.entity.MediaFileStatus;
import com.example.smartrec.entity.Meeting;
import com.example.smartrec.entity.User;
import com.example.smartrec.enums.JobStatus;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.exception.MinioOperationException;
import com.example.smartrec.model.dto.PageResponse;
import com.example.smartrec.model.dto.TrashFilterRequest;
import com.example.smartrec.model.dto.TrashMediaFileResponse;
import com.example.smartrec.repository.MediaFileRepository;
import com.example.smartrec.repository.MeetingRepository;
import com.example.smartrec.repository.JobRepository;
import com.example.smartrec.repository.ObjectRegistryRepository;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.service.MinioService;
import com.example.smartrec.service.PurgeEligibilityEvaluator;
import com.example.smartrec.service.TrashService;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class TrashServiceImpl implements TrashService {
    private static final int DEFAULT_PAGE = 0;
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 100;
    private static final List<JobStatus> ACTIVE_JOB_STATUSES = List.of(
            JobStatus.PENDING, JobStatus.QUEUED, JobStatus.RUNNING, JobStatus.PROCESSING,
            JobStatus.RETRYING, JobStatus.PAUSE_REQUESTED, JobStatus.PAUSED, JobStatus.CANCEL_REQUESTED);

    private final MediaFileRepository mediaFileRepository;
    private final MeetingRepository meetingRepository;
    private final UserRepository userRepository;
    private final MinioService minioService;
    private final JobRepository jobRepository;
    private final ObjectRegistryRepository objectRegistryRepository;
    private final JdbcTemplate jdbcTemplate;

    @Value("${trash.retention-days:30}")
    private long retentionDays;

    @Override
    @Transactional(readOnly = true)
    public PageResponse<TrashMediaFileResponse> findTrash(TrashFilterRequest request) {
        User currentUser = getCurrentUser();
        int page = request.getPage() == null ? DEFAULT_PAGE : request.getPage();
        int size = request.getSize() == null ? DEFAULT_SIZE : request.getSize();
        if (page < 0 || size < 1 || size > MAX_SIZE) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_PAGINATION",
                    "page phải lớn hơn hoặc bằng 0 và size phải trong khoảng 1-100");
        }

        String keyword = request.getKeyword();
        if (keyword != null) {
            keyword = keyword.trim();
            if (keyword.isEmpty()) {
                keyword = null;
            }
        }

        Pageable pageable = PageRequest.of(page, size, parseSort(request.getSort()));
        Page<MediaFile> trashPage = mediaFileRepository.searchTrash(currentUser.getId(), keyword, Instant.now(),
                pageable);
        return new PageResponse<>(
                trashPage.getContent().stream().map(this::toResponse).toList(),
                trashPage.getNumber(),
                trashPage.getSize(),
                trashPage.getTotalElements(),
                trashPage.getTotalPages());
    }

    @Override
    @Transactional
    public TrashMediaFileResponse moveToTrash(UUID mediaFileId) {
        User currentUser = getCurrentUser();
        MediaFile mediaFile = getMediaFileForUser(mediaFileId, currentUser);
        if (MediaFileStatus.TRASHED.equals(mediaFile.getStatus())) {
            throw new BusinessException(HttpStatus.CONFLICT, "MEDIA_ALREADY_TRASHED",
                    "File đã nằm trong thùng rác");
        }

        Instant now = Instant.now();
        mediaFile.setPrevious_status(mediaFile.getStatus());
        mediaFile.setStatus(MediaFileStatus.TRASHED);
        mediaFile.setDeleted_at(now);
        mediaFile.setPurge_at(now.plusSeconds(retentionDays * 24 * 60 * 60));
        mediaFile.setDeleted_by(currentUser.getId());
        return toResponse(mediaFileRepository.save(mediaFile));
    }

    @Override
    @Transactional
    public TrashMediaFileResponse restore(UUID mediaFileId) {
        User currentUser = getCurrentUser();
        MediaFile mediaFile = getMediaFileForUser(mediaFileId, currentUser);
        if (!MediaFileStatus.TRASHED.equals(mediaFile.getStatus())) {
            throw new BusinessException(HttpStatus.CONFLICT, "MEDIA_NOT_IN_TRASH",
                    "File không nằm trong thùng rác");
        }
        if (mediaFile.getObject_key() == null || mediaFile.getObject_key().isBlank()
                || !minioService.objectExists(mediaFile.getObject_key())) {
            throw new BusinessException(
                    HttpStatus.CONFLICT,
                    "MEDIA_OBJECT_UNAVAILABLE",
                    "Không thể khôi phục khi object gốc chưa được xác minh là có thể truy cập");
        }

        String restoredStatus = mediaFile.getPrevious_status();
        if (restoredStatus == null || restoredStatus.isBlank() || MediaFileStatus.TRASHED.equals(restoredStatus)
                || MediaFileStatus.PURGED.equals(restoredStatus)) {
            restoredStatus = MediaFileStatus.UPLOADED;
        }

        mediaFile.setStatus(restoredStatus);
        mediaFile.setPrevious_status(null);
        mediaFile.setDeleted_at(null);
        mediaFile.setPurge_at(null);
        mediaFile.setDeleted_by(null);
        return toResponse(mediaFileRepository.save(mediaFile));
    }

    @Override
    @Transactional
    public void permanentDelete(UUID mediaFileId) {
        User currentUser = getCurrentUser();
        MediaFile mediaFile = getMediaFileForUser(mediaFileId, currentUser);
        if (!MediaFileStatus.TRASHED.equals(mediaFile.getStatus())) {
            throw new BusinessException(HttpStatus.CONFLICT, "MEDIA_NOT_IN_TRASH",
                    "Chỉ có thể xóa vĩnh viễn file đang ở thùng rác");
        }
        Meeting meeting = meetingRepository.findByMediaFileId(mediaFileId).orElse(null);
        assertMeetingOwner(meeting, currentUser);
        List<Job> jobs = findJobsForDeletion(mediaFile, meeting);
        assertNoActiveJobs(meeting, jobs);
        assertNoSharedSourceObject(mediaFile);
        assertNoRegisteredMeetingObjects(meeting, jobs);
        deleteStorageAndDatabase(mediaFile, meeting);
    }

    @Transactional
    public void deleteMinioThenDatabase(MediaFile mediaFile) {
        Meeting meeting = mediaFile == null || mediaFile.getId() == null
                ? null : meetingRepository.findByMediaFileId(mediaFile.getId()).orElse(null);
        List<Job> jobs = mediaFile == null
                ? List.of() : findJobsForDeletion(mediaFile, meeting);
        PurgeEligibilityEvaluator.Evaluation eligibility = PurgeEligibilityEvaluator.evaluate(
                Instant.now(),
                mediaFile != null && MediaFileStatus.TRASHED.equals(mediaFile.getStatus()),
                mediaFile == null ? null : mediaFile.getPurge_at(),
                // The current schema has no legal-hold field or table.
                PurgeEligibilityEvaluator.ProtectionState.CLEAR,
                activeJobState(meeting, jobs),
                sharedObjectState(mediaFile));
        if (eligibility.status() != PurgeEligibilityEvaluator.Status.ELIGIBLE) {
            String code = switch (eligibility.reason()) {
                case RETENTION_UNKNOWN -> "PURGE_RETENTION_UNVERIFIED";
                case LEGAL_HOLD_UNKNOWN, ACTIVE_JOB_UNKNOWN, OBJECT_REFERENCES_UNKNOWN -> "PURGE_PROTECTION_UNVERIFIED";
                default -> "PURGE_BLOCKED";
            };
            throw new BusinessException(
                    HttpStatus.CONFLICT,
                    code,
                    "Purge bị chặn do retention, active Job hoặc object reference: "
                            + eligibility.reason().name());
        }
        assertNoRegisteredMeetingObjects(meeting, jobs);
        deleteStorageAndDatabase(mediaFile, meeting);
    }

    private void assertMeetingOwner(Meeting meeting, User currentUser) {
        if (meeting != null && !currentUser.getId().equals(meeting.getWorkspace_id())) {
            throw new BusinessException(HttpStatus.CONFLICT, "MEDIA_MEETING_SCOPE_MISMATCH",
                    "Cuộc họp liên kết không thuộc workspace của chủ sở hữu file; dữ liệu được giữ nguyên");
        }
    }

    private List<Job> findJobsForDeletion(MediaFile mediaFile, Meeting meeting) {
        List<Job> jobs = new ArrayList<>(jobRepository.findByMediaFileId(mediaFile.getId()));
        if (meeting != null) {
            List<Job> meetingJobs = jobRepository.findByMeetingId(meeting.getId());
            boolean mismatchedJob = jobs.stream().anyMatch(job -> !meeting.getId().equals(job.getMeetingId()))
                    || meetingJobs.stream().anyMatch(job -> !mediaFile.getId().equals(job.getMediaFileId()));
            if (mismatchedJob) {
                throw new BusinessException(HttpStatus.CONFLICT, "MEDIA_JOB_SCOPE_MISMATCH",
                        "Có Processing Job liên kết sai file/cuộc họp; dữ liệu được giữ nguyên");
            }
            for (Job job : meetingJobs) {
                if (jobs.stream().noneMatch(existing -> existing.getId().equals(job.getId()))) jobs.add(job);
            }
        } else if (jobs.stream().anyMatch(job -> job.getMeetingId() != null)) {
            throw new BusinessException(HttpStatus.CONFLICT, "MEDIA_JOB_SCOPE_MISMATCH",
                    "File còn Processing Job trỏ tới cuộc họp khác hoặc đã mất; dữ liệu được giữ nguyên");
        }
        return jobs;
    }

    private void assertNoActiveJobs(Meeting meeting, List<Job> jobs) {
        if (activeJobState(meeting, jobs) == PurgeEligibilityEvaluator.ProtectionState.PROTECTED) {
            throw new BusinessException(HttpStatus.CONFLICT, "MEDIA_ACTIVE_JOB_PROTECTED",
                    "Không thể xóa file khi cuộc họp còn tác vụ AI đang chờ hoặc chạy");
        }
    }

    private PurgeEligibilityEvaluator.ProtectionState activeJobState(Meeting meeting, List<Job> jobs) {
        boolean active = jobs != null && jobs.stream().anyMatch(job -> ACTIVE_JOB_STATUSES.contains(job.getStatus()));
        if (!active && meeting != null) {
            active = jobRepository.existsByMeetingIdAndStatusIn(meeting.getId(), ACTIVE_JOB_STATUSES);
        }
        return active ? PurgeEligibilityEvaluator.ProtectionState.PROTECTED
                : PurgeEligibilityEvaluator.ProtectionState.CLEAR;
    }

    private void assertNoSharedSourceObject(MediaFile mediaFile) {
        PurgeEligibilityEvaluator.ProtectionState shared = sharedObjectState(mediaFile);
        if (shared == PurgeEligibilityEvaluator.ProtectionState.PROTECTED) {
            throw new BusinessException(HttpStatus.CONFLICT, "MEDIA_SHARED_OBJECT_PROTECTED",
                    "Object còn được tham chiếu từ file khác hoặc object_registry; dữ liệu được giữ nguyên");
        }
        if (shared != PurgeEligibilityEvaluator.ProtectionState.CLEAR) {
            throw new BusinessException(HttpStatus.CONFLICT, "PURGE_PROTECTION_UNVERIFIED",
                    "Không xác minh được object reference; dữ liệu được giữ nguyên");
        }
    }

    private PurgeEligibilityEvaluator.ProtectionState sharedObjectState(MediaFile mediaFile) {
        if (mediaFile == null || mediaFile.getId() == null
                || mediaFile.getObject_key() == null || mediaFile.getObject_key().isBlank()) {
            return PurgeEligibilityEvaluator.ProtectionState.UNKNOWN;
        }
        List<MediaFile> sameObject = mediaFileRepository.findAllByObjectKey(mediaFile.getObject_key());
        if (sameObject == null || sameObject.stream().noneMatch(file -> mediaFile.getId().equals(file.getId()))) {
            return PurgeEligibilityEvaluator.ProtectionState.UNKNOWN;
        }
        boolean shared = sameObject.stream().anyMatch(file -> !mediaFile.getId().equals(file.getId()))
                || objectRegistryRepository.existsByObjectKey(mediaFile.getObject_key());
        return shared ? PurgeEligibilityEvaluator.ProtectionState.PROTECTED
                : PurgeEligibilityEvaluator.ProtectionState.CLEAR;
    }

    private void assertNoRegisteredMeetingObjects(Meeting meeting, List<Job> jobs) {
        boolean hasMeetingObjects = meeting != null && objectRegistryRepository.existsByMeetingId(meeting.getId());
        boolean hasJobObjects = jobs != null && !jobs.isEmpty()
                && objectRegistryRepository.existsByJobIdIn(jobs.stream().map(Job::getId).toList());
        if (hasMeetingObjects || hasJobObjects) {
            throw new BusinessException(HttpStatus.CONFLICT, "MEDIA_OBJECT_REGISTRY_PROTECTED",
                    "Cuộc họp còn object_registry liên kết; file và bản ghi registry được giữ nguyên");
        }
    }

    private void deleteStorageAndDatabase(MediaFile mediaFile, Meeting meeting) {
        if (mediaFile.getObject_key() == null || mediaFile.getObject_key().isBlank()) {
            throw new BusinessException(HttpStatus.CONFLICT, "MEDIA_OBJECT_KEY_MISSING",
                    "Không thể xóa file khi thiếu object key; bản ghi được giữ nguyên");
        }
        UUID meetingId = meeting == null ? null : meeting.getId();
        List<String> dependentObjectKeys = meetingId == null ? List.of() : findDependentObjectKeys(meetingId);
        deleteDependentRecords(mediaFile.getId(), meetingId);
        if (meeting != null) meetingRepository.delete(meeting);
        mediaFileRepository.delete(mediaFile);
        mediaFileRepository.flush();

        try {
            Set<String> objectKeys = new LinkedHashSet<>();
            objectKeys.add(mediaFile.getObject_key());
            for (String objectKey : dependentObjectKeys) {
                if (objectKey != null && !objectKey.isBlank() && !objectKey.equals(mediaFile.getObject_key())
                        && !hasOtherReferenceToDerivedObject(objectKey, mediaFile.getId(), meetingId)) {
                    objectKeys.add(objectKey);
                }
            }
            for (String objectKey : objectKeys) minioService.delete(objectKey);
        } catch (Exception ex) {
            throw new MinioOperationException("MINIO_DELETE_FAILED",
                    "Không thể xóa object trên MinIO; thao tác DB được rollback", ex);
        }
    }

    private List<String> findDependentObjectKeys(UUID meetingId) {
        return jdbcTemplate.query("""
                select image_object_key from slide_keyframes where meeting_id = ?
                union
                select object_key from meeting_slides where meeting_id = ?
                """, (result, row) -> result.getString(1), meetingId, meetingId);
    }

    private boolean hasOtherReferenceToDerivedObject(String objectKey, UUID mediaFileId, UUID meetingId) {
        if (objectRegistryRepository.existsByObjectKey(objectKey)) return true;
        Boolean otherReference = jdbcTemplate.queryForObject("""
                select exists(select 1 from media_file where object_key = ? and id <> ?)
                    or exists(select 1 from slide_keyframes where image_object_key = ? and meeting_id <> ?)
                    or exists(select 1 from meeting_slides where object_key = ? and meeting_id <> ?)
                """, Boolean.class, objectKey, mediaFileId, objectKey, meetingId, objectKey, meetingId);
        return Boolean.TRUE.equals(otherReference);
    }

    private void deleteDependentRecords(UUID mediaFileId, UUID meetingId) {
        String jobPredicate = "media_file_id = ?"
                + (meetingId == null ? "" : " and meeting_id = ?");
        String jobIds = "select id from processing_jobs where " + jobPredicate;
        Object[] jobScope = meetingId == null ? new Object[] { mediaFileId }
                : new Object[] { mediaFileId, meetingId };

        deleteMeetingAndJobRows("action_items", "meeting_id", "processing_job_id", jobIds, jobScope, meetingId);
        deleteMeetingAndJobRows("transcripts", "meeting_id", "processing_job_id", jobIds, jobScope, meetingId);
        if (meetingId != null) {
            jdbcTemplate.update("delete from speaker_segments where meeting_id = ?", meetingId);
            jdbcTemplate.update("delete from ocr_results where keyframe_id in "
                    + "(select id from slide_keyframes where meeting_id = ?)", meetingId);
        }
        deleteMeetingAndJobRows("meeting_slides", "meeting_id", "job_id", jobIds, jobScope, meetingId);
        if (meetingId != null) {
            jdbcTemplate.update("delete from slide_keyframes where meeting_id = ?", meetingId);
            jdbcTemplate.update("delete from speakers where meeting_id = ?", meetingId);
        }
        deleteMeetingAndJobRows("meeting_summaries", "meeting_id", "processing_job_id", jobIds, jobScope, meetingId);
        if (meetingId != null) jdbcTemplate.update("delete from context_payloads where meeting_id = ?", meetingId);
        deleteMeetingAndJobRows("meeting_audit_logs", "meeting_id", "job_id", jobIds, jobScope, meetingId);
        deleteMeetingAndJobRows("ai_usage", "meeting_id", "job_id", jobIds, jobScope, meetingId);
        if (meetingId != null) {
            jdbcTemplate.update("delete from share_link_audits where share_link_id in "
                    + "(select id from public_share_links where meeting_id = ?)", meetingId);
            jdbcTemplate.update("delete from public_share_links where meeting_id = ?", meetingId);
            jdbcTemplate.update("update meetings set active_job_id = null where id = ?", meetingId);
        }
        jdbcTemplate.update("delete from job_dispatch_outbox where job_id in (" + jobIds + ")", jobScope);
        jdbcTemplate.update("delete from job_stages where job_id in (" + jobIds + ")", jobScope);
        jdbcTemplate.update("delete from processing_jobs where " + jobPredicate, jobScope);
    }

    private void deleteMeetingAndJobRows(String table, String meetingColumn, String jobColumn,
            String jobIds, Object[] jobScope, UUID meetingId) {
        if (meetingId == null) {
            jdbcTemplate.update("delete from " + table + " where " + jobColumn + " in (" + jobIds + ")", jobScope);
            return;
        }
        Object[] params = new Object[jobScope.length + 1];
        params[0] = meetingId;
        System.arraycopy(jobScope, 0, params, 1, jobScope.length);
        jdbcTemplate.update("delete from " + table + " where " + meetingColumn + " = ? or " + jobColumn
                + " in (" + jobIds + ")", params);
    }

    private MediaFile getMediaFileForUser(UUID mediaFileId, User currentUser) {
        return mediaFileRepository.findById(mediaFileId)
                .filter(mediaFile -> mediaFile.getUploaded_by().equals(currentUser.getId()))
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "MEDIA_NOT_FOUND",
                        "Không tìm thấy file hoặc bạn không có quyền truy cập"));
    }

    private TrashMediaFileResponse toResponse(MediaFile mediaFile) {
        Instant now = Instant.now();
        Instant purgeAt = mediaFile.getPurge_at();
        long daysRemaining = purgeAt == null ? retentionDays
                : Math.max(0, Duration.between(now, purgeAt).toDays() + 1);
        return new TrashMediaFileResponse(
                mediaFile.getId(),
                mediaFile.getOriginal_name(),
                mediaFile.getObject_key(),
                mediaFile.getFile_size_bytes(),
                mediaFile.getMime_type(),
                mediaFile.getStatus(),
                mediaFile.getPrevious_status(),
                mediaFile.getDeleted_at(),
                purgeAt,
                daysRemaining);
    }

    private Sort parseSort(String value) {
        String sortValue = value == null || value.isBlank() ? "deleted_at,desc" : value.trim();
        String[] parts = sortValue.split(",", -1);
        String property = parts[0];
        if (!property.equals("deleted_at") && !property.equals("purge_at")
                && !property.equals("original_name") && !property.equals("file_size_bytes")) {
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
