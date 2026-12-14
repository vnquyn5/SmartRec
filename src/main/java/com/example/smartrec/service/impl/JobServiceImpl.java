package com.example.smartrec.service.impl;

import org.springframework.stereotype.Service;

import com.example.smartrec.entity.Meeting;
import com.example.smartrec.entity.MeetingStatus;
import com.example.smartrec.repository.MeetingRepository;
import com.example.smartrec.entity.Job;
import com.example.smartrec.entity.JobStage;
import com.example.smartrec.entity.JobDispatchOutbox;
import com.example.smartrec.entity.MediaFile;
import com.example.smartrec.entity.MediaFileStatus;
import com.example.smartrec.service.storage.MediaStorage;
import com.example.smartrec.entity.SpeakerSegment;
import com.example.smartrec.enums.JobStageStatus;
import com.example.smartrec.enums.JobStatus;
import com.example.smartrec.enums.PipelineStage;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.CreateJobRequest;
import com.example.smartrec.model.dto.JobResponse;
import com.example.smartrec.model.dto.SpeakerSegmentResponse;
import com.example.smartrec.model.dto.WorkerCallbackRequest;
import com.example.smartrec.model.dto.WorkerJobControlResponse;
import com.example.smartrec.repository.JobRepository;
import com.example.smartrec.repository.JobDispatchOutboxRepository;
import com.example.smartrec.repository.JobStageRepository;
import com.example.smartrec.repository.MediaFileRepository;
import com.example.smartrec.repository.SpeakerSegmentRepository;
import com.example.smartrec.service.JobService;
import com.example.smartrec.service.JobStateMachine;
import com.example.smartrec.service.MeetingService;
import com.example.smartrec.service.AIResultService;
import com.example.smartrec.service.JobProgressService;

import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.Set;
import org.springframework.data.domain.PageRequest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class JobServiceImpl implements JobService {
    private static final Set<String> AI_ENRICHMENT_OUTCOMES = Set.of(
            "AI_ENRICHMENT_FAILED", "AI_ENRICHMENT_DISABLED");
    private final JobRepository jobRepository;
    private final JobStateMachine stateMachine = new JobStateMachine();
    private final JobDispatchOutboxRepository outboxRepository;
    private final JobStageRepository jobStageRepository;
    private final MediaFileRepository mediaFileRepository;
    private final MediaStorage mediaStorage;
    private final SpeakerSegmentRepository speakerSegmentRepository;
    private final MeetingRepository meetingRepository;
    private final MeetingService meetingService;
    private final AIResultService aiResultService;
    /** Tạo event từ trạng thái Job đã lưu; listener gửi event ra WebSocket sau commit. */
    private final JobProgressService jobProgressService;
    @Value("${job.max-retry:5}") // doc cau hinh trong yml
    private int maxRetry;
    @Value("${job.heartbeat-timeout-seconds:90}")
    private long heartbeatTimeoutSeconds;

    @Override
    @Transactional
    public JobResponse createJob(CreateJobRequest request) {

        if (request == null || request.getMediaFileId() == null) {
            throw new BusinessException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    "mediaFileId không được để trống");
        }

        var existingJob = jobRepository.findFirstByMediaFileIdOrderByCreatedAtDesc(request.getMediaFileId());
        if (existingJob.isPresent()) {
            Job job = existingJob.get();
            meetingRepository.findByMediaFileId(request.getMediaFileId()).ifPresent(meeting -> {
                syncMeetingStatus(meeting, job);
            });
            log.info("job_create_reused_existing jobId={} status={} stage={}",
                    job.getId(), job.getStatus(), job.getCurrentStage());
            return toResponse(job);
        }

        Meeting meeting = meetingRepository.findByMediaFileId(request.getMediaFileId())
                .orElseThrow(() -> new BusinessException(
                        HttpStatus.NOT_FOUND,
                        "MEETING_NOT_FOUND",
                        "Không tìm thấy cuộc họp liên kết với mediaFileId: " + request.getMediaFileId()));

        Instant now = Instant.now();
        Job job = Job.builder()
                .mediaFileId(request.getMediaFileId())
                .meetingId(meeting.getId())
                .status(JobStatus.PENDING)
                .currentStage(PipelineStage.FFMPEG)
                .retryCount(0)
                .createdAt(now)
                .updatedAt(now)
                .build();

        stateMachine.transition(job, JobStatus.QUEUED);
        job.setUpdatedAt(Instant.now());
        jobRepository.save(job);
        meeting.setActive_job_id(job.getId());
        meeting.setStatus(MeetingStatus.PROCESSING);
        meetingRepository.save(meeting);

        for (PipelineStage stage : PipelineStage.values()) {
            JobStage jobStage = JobStage.builder()
                    .jobId(job.getId())
                    .stage(stage)
                    .status(JobStageStatus.PENDING)
                    .retryCount(0)
                    .createdAt(Instant.now())
                    .build();

            jobStageRepository.save(jobStage);
        }

        // cap nhat job sang queue
        stateMachine.transition(job, JobStatus.QUEUED);
        jobRepository.save(job);
        // Dùng ID do JPA sinh; đây cũng là ID được lưu vào outbox và gửi sang AI Engine.
        log.info("job_created jobId={} status={} stage={}", job.getId(), job.getStatus(), job.getCurrentStage());
        enqueueJob(job.getId());
        // Phát event khởi tạo trong cùng transaction với Job/stage/outbox; listener chỉ gửi sau khi toàn bộ commit.
        jobProgressService.publishProgress(job.getId());
        return toResponse(job);
    }

    @Override
    @Transactional(readOnly = true)
    public JobResponse getJob(UUID jobId) {
        Job job = findJob(jobId);
        String objectKey = mediaFileRepository.findById(job.getMediaFileId())
                .map(MediaFile::getObject_key)
                .orElse(null);

        return JobResponse.builder()
                .id(job.getId())
                .meetingId(job.getMeetingId())
                .mediaFileId(job.getMediaFileId())
                .objectKey(objectKey)
                .status(job.getStatus())
                .stage(job.getCurrentStage())
                .retryCount(job.getRetryCount())
                .errorCode(job.getErrorCode())
                .errorMessage(job.getErrorMessage())
                .failedAt(job.getFailedAt())
                .lastRetryAt(job.getLastRetryAt())
                .createdAt(job.getCreatedAt())
                .updatedAt(job.getUpdatedAt())
                .lastHeartbeatAt(job.getLastHeartbeatAt())
                .build();
    }

    @Override
    @Transactional(readOnly = true)
    public JobResponse getJobForCurrentUser(UUID jobId) {
        Job job = findJob(jobId);
        meetingService.getMeeting(job.getMeetingId());
        return getJob(jobId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<JobResponse> getDLQJob() { // chuyen doi 1 doi tuong entity thanh 1 doi tuong response de tra ve cho
                                           // client
        return jobRepository.findByStatus(JobStatus.DLQ).stream().map(this::toResponse).toList();

    }

    @Override
    @Transactional(readOnly = true)
    public List<JobResponse> getDLQJobsForCurrentUser() {
        return jobRepository.findByStatus(JobStatus.DLQ).stream()
                .filter(job -> {
                    try {
                        meetingService.getMeeting(job.getMeetingId());
                        return true;
                    } catch (BusinessException deniedOrMissing) {
                        return false;
                    }
                })
                .map(this::toResponse)
                .toList();
    }

    @Override
    @Transactional
    public void processJob(UUID jobId) {
        Job job = findJob(jobId);
        if (job.getStatus() == JobStatus.DLQ) { // Kiem tra job hien tai co phai la DLQ khong
            log.warn("job_processing_skipped jobId={} reason=DLQ", job.getId());
            return;
        }

        if (job.getStatus() == JobStatus.COMPLETED) {
            log.info("job_processing_skipped jobId={} reason=already_completed", job.getId());
            return;
        }
        // Job đã có stage hiện tại
        if (job.getCurrentStage() == null) {
            log.warn("job_processing_skipped jobId={} reason=missing_current_stage", job.getId());
            return;
        }
        // Lưu trạng thái cũ để lệnh processJob lặp lại không tạo event trùng nếu Job đã PROCESSING.
        JobStatus previousStatus = job.getStatus();
        stateMachine.transition(job, JobStatus.PROCESSING);
        jobRepository.save(job);
        markMeetingProcessing(job);
        if (previousStatus != job.getStatus()) {
            log.info("job_status_changed jobId={} previousStatus={} status={} stage={}",
                    job.getId(), previousStatus, job.getStatus(), job.getCurrentStage());
        }
        // Chỉ phát khi lệnh này thực sự đổi status; heartbeat/call retry lặp không làm sequence nhảy vô ích.
        if (previousStatus != job.getStatus()) jobProgressService.publishProgress(job.getId());

    }

    @Override
    @Transactional
    public void manualRetry(UUID jobId) {
        Job job = jobRepository.findByIdForUpdate(jobId).orElseGet(() -> findJob(jobId));

        if (Set.of(JobStatus.QUEUED, JobStatus.PROCESSING, JobStatus.RUNNING, JobStatus.RETRYING,
                JobStatus.PAUSE_REQUESTED, JobStatus.PAUSED, JobStatus.CANCEL_REQUESTED).contains(job.getStatus())) {
            return;
        }
        if (!Set.of(JobStatus.DLQ, JobStatus.FAILED, JobStatus.CANCELLED).contains(job.getStatus())) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_JOB_STATUS",
                    "Chỉ Job FAILED, DLQ hoặc CANCELLED mới được retry thủ công");
        }
        List<JobStage> stages = jobStageRepository.findByJobIdOrderByStageAsc(jobId);
        JobStage failedStage = stages.stream()
                .filter(stage -> stage.getStatus() != JobStageStatus.SUCCESS)
                .findFirst()
                .orElseThrow(() -> new BusinessException(HttpStatus.CONFLICT, "NO_RETRYABLE_STAGE",
                        "Job không còn stage nào cần xử lý lại"));

        Meeting meeting = meetingRepository.findById(job.getMeetingId()).orElse(null);
        if (meeting != null && meeting.getActive_job_id() != null && !jobId.equals(meeting.getActive_job_id())) {
            Job activeJob = jobRepository.findById(meeting.getActive_job_id()).orElse(null);
            if (activeJob != null && Set.of(JobStatus.PENDING, JobStatus.QUEUED, JobStatus.PROCESSING,
                    JobStatus.RUNNING, JobStatus.RETRYING, JobStatus.PAUSE_REQUESTED, JobStatus.PAUSED,
                    JobStatus.CANCEL_REQUESTED).contains(activeJob.getStatus())) {
                throw new BusinessException(HttpStatus.CONFLICT, "ACTIVE_JOB_EXISTS",
                        "Cuộc họp đang có một Job khác chưa kết thúc");
            }
        }

        // Giữ nguyên stage SUCCESS làm checkpoint; worker sẽ nhận danh sách checkpoint qua control response.
        stages.forEach(stage -> {
            if (stage.getStatus() != JobStageStatus.SUCCESS) {
                stateMachine.transition(stage, JobStageStatus.PENDING);
                stage.setRetryCount(0);
                stage.setStartedAt(null);
                stage.setCompletedAt(null);
                stage.setErrorCode(null);
                stage.setErrorMessage(null);
            }
        });
        jobStageRepository.saveAll(stages);
        job.setCurrentStage(failedStage.getStage());
        stateMachine.transition(job, JobStatus.RETRYING);
        job.setRetryCount(0);
        job.setLastRetryAt(Instant.now());
        job.setErrorCode(null);
        job.setErrorMessage(null);
        job.setFailedAt(null);
        job.setLastHeartbeatAt(null);
        job.setExecutionId(null);
        job.setLeaseExpiresAt(null);
        job.setCancelRequestedAt(null);
        job.setPauseRequestedAt(null);
        if (meeting != null) {
            meeting.setActive_job_id(job.getId());
            meeting.setStatus(MeetingStatus.PROCESSING);
            meetingRepository.save(meeting);
        }

        jobRepository.save(job);

        enqueueJob(job.getId());
        // Job đã được reset và enqueue lại; gửi event để client thấy trạng thái RETRYING cùng stage sẽ chạy lại.
        // Event chỉ ra broker sau khi transaction lưu Job/stage/outbox commit thành công.
        jobProgressService.publishProgress(job.getId());

        log.info("job_manual_retry_requested jobId={} stage={} retryCount={}",
                job.getId(), failedStage.getStage(), job.getRetryCount());
    }

    @Override
    @Transactional
    public void manualRetryForCurrentUser(UUID jobId) {
        Job job = findJob(jobId);
        meetingService.getMeeting(job.getMeetingId());
        manualRetry(jobId);
    }

    @Override
    @Transactional
    public void pauseForCurrentUser(UUID jobId) {
        Job job = jobRepository.findByIdForUpdate(jobId).orElseGet(() -> findJob(jobId));
        meetingService.getMeeting(job.getMeetingId());
        if (job.getStatus() == JobStatus.PAUSE_REQUESTED || job.getStatus() == JobStatus.PAUSED) return;
        if (!Set.of(JobStatus.PENDING, JobStatus.QUEUED, JobStatus.PROCESSING, JobStatus.RUNNING, JobStatus.RETRYING)
                .contains(job.getStatus())) {
            throw new BusinessException(HttpStatus.CONFLICT, "INVALID_JOB_STATUS", "Job không thể tạm dừng ở trạng thái hiện tại");
        }
        Instant now = Instant.now();
        job.setPauseRequestedAt(now);
        if (Set.of(JobStatus.PENDING, JobStatus.QUEUED).contains(job.getStatus()) && !hasLiveLease(job, now)) {
            stateMachine.transition(job, JobStatus.PAUSED);
            job.setExecutionId(null);
            job.setLeaseExpiresAt(null);
            jobStageRepository.findByJobIdAndStage(jobId, job.getCurrentStage()).ifPresent(stage -> {
                stateMachine.transition(stage, JobStageStatus.PAUSED);
                jobStageRepository.save(stage);
            });
            updateMeetingLifecycle(job, MeetingStatus.PAUSED);
        } else {
            stateMachine.transition(job, JobStatus.PAUSE_REQUESTED);
            updateMeetingLifecycle(job, MeetingStatus.PAUSE_REQUESTED);
        }
        jobRepository.save(job);
        // Báo cả hai nhánh: PAUSE_REQUESTED khi worker cần phản hồi, hoặc PAUSED tức thời khi chưa có lease sống.
        log.info("job_pause_requested jobId={} status={}", job.getId(), job.getStatus());
        jobProgressService.publishProgress(job.getId());
    }

    @Override
    @Transactional
    public void cancelForCurrentUser(UUID jobId) {
        Job job = jobRepository.findByIdForUpdate(jobId).orElseGet(() -> findJob(jobId));
        meetingService.getMeeting(job.getMeetingId());
        if (job.getStatus() == JobStatus.CANCEL_REQUESTED || job.getStatus() == JobStatus.CANCELLED) return;
        if (!Set.of(JobStatus.PENDING, JobStatus.QUEUED, JobStatus.PROCESSING, JobStatus.RUNNING, JobStatus.RETRYING,
                JobStatus.PAUSE_REQUESTED, JobStatus.PAUSED).contains(job.getStatus())) {
            throw new BusinessException(HttpStatus.CONFLICT, "INVALID_JOB_STATUS", "Job không thể hủy ở trạng thái hiện tại");
        }
        Instant now = Instant.now();
        job.setCancelRequestedAt(now);
        if (job.getStatus() == JobStatus.PAUSED
                || Set.of(JobStatus.PENDING, JobStatus.QUEUED, JobStatus.PAUSE_REQUESTED).contains(job.getStatus())
                        && !hasLiveLease(job, now)) {
            completeCancellation(job, now);
        } else {
            stateMachine.transition(job, JobStatus.CANCEL_REQUESTED);
            updateMeetingLifecycle(job, MeetingStatus.CANCEL_REQUESTED);
        }
        jobRepository.save(job);
        // Báo CANCEL_REQUESTED để worker/client biết lệnh đang chờ, hoặc CANCELLED nếu có thể chốt ngay.
        log.info("job_cancel_requested jobId={} status={}", job.getId(), job.getStatus());
        jobProgressService.publishProgress(job.getId());
    }

    @Override
    @Transactional
    public void resumeForCurrentUser(UUID jobId) {
        Job job = jobRepository.findByIdForUpdate(jobId).orElseGet(() -> findJob(jobId));
        meetingService.getMeeting(job.getMeetingId());
        if (Set.of(JobStatus.QUEUED, JobStatus.PROCESSING, JobStatus.RUNNING, JobStatus.RETRYING).contains(job.getStatus())) return;
        if (job.getStatus() != JobStatus.PAUSED) {
            throw new BusinessException(HttpStatus.CONFLICT, "INVALID_JOB_STATUS", "Chỉ Job PAUSED mới được tiếp tục");
        }
        jobStageRepository.findByJobIdAndStage(jobId, job.getCurrentStage()).ifPresent(stage -> {
            stateMachine.transition(stage, JobStageStatus.PENDING);
            stage.setCompletedAt(null);
            stage.setErrorCode(null);
            stage.setErrorMessage(null);
            jobStageRepository.save(stage);
        });
        stateMachine.transition(job, JobStatus.QUEUED);
        job.setLastHeartbeatAt(null);
        job.setLeaseExpiresAt(null);
        job.setPauseRequestedAt(null);
        job.setCancelRequestedAt(null);
        jobRepository.save(job);
        updateMeetingLifecycle(job, MeetingStatus.PENDING);
        enqueueJob(jobId);
        log.info("job_resumed jobId={} status={} stage={}", job.getId(), job.getStatus(), job.getCurrentStage());
        // Resume reset stage hiện tại và enqueue lại Job; sequence mới giúp client vượt qua snapshot PAUSED cũ.
        jobProgressService.publishProgress(jobId);
    }

    @Override
    @Transactional
    public WorkerJobControlResponse workerHeartbeat(UUID jobId, UUID executionId) {
        return workerHeartbeat(jobId, executionId, false, false);
    }

    @Override
    @Transactional
    public WorkerJobControlResponse workerHeartbeat(UUID jobId, UUID executionId, boolean requestMediaDownload) {
        return workerHeartbeat(jobId, executionId, true, requestMediaDownload);
    }

    private WorkerJobControlResponse workerHeartbeat(UUID jobId, UUID executionId, boolean routingSupported,
            boolean requestMediaDownload) {
        Job job = jobRepository.findByIdForUpdate(jobId).orElseGet(() -> findJob(jobId));
        if (executionId == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "EXECUTION_ID_REQUIRED", "Worker executionId không được để trống");
        }
        Instant now = Instant.now();
        boolean terminal = Set.of(JobStatus.COMPLETED, JobStatus.FAILED, JobStatus.DLQ, JobStatus.CANCELLED,
                JobStatus.PAUSED)
                .contains(job.getStatus());
        if (terminal) return workerControl(job, false);

        boolean sameExecution = executionId.equals(job.getExecutionId());
        boolean liveLease = hasLiveLease(job, now);
        boolean awaitingPauseOrCancel = Set.of(JobStatus.PAUSE_REQUESTED, JobStatus.CANCEL_REQUESTED)
                .contains(job.getStatus());
        // Chỉ execution hiện tại với lease còn hạn mới được nhận/acknowledge yêu cầu pause hoặc cancel.
        // Lease hết hạn phải do watchdog thu hồi; execution mới không được nhận nhầm lệnh dừng của worker cũ.
        if (awaitingPauseOrCancel && (!sameExecution || !liveLease)) {
            return workerControl(job, false);
        }
        if (sameExecution && job.getExecutionId() != null && !liveLease) {
            return workerControl(job, false);
        }
        // Execution thay thế chỉ được claim Job sau khi lease của execution trước đã hết hạn.
        boolean leaseExpired = !liveLease;
        if (!sameExecution && job.getExecutionId() != null && !leaseExpired) {
            return workerControl(job, false);
        }
        MediaFile media = mediaFileRepository.findById(job.getMediaFileId()).orElse(null);
        String location = media == null ? null : media.getStorageLocation();
        if (location != null && (!routingSupported || !MediaFileStatus.UPLOADED.equals(media.getStatus()))) {
            return workerControl(job, false);
        }
        job.setExecutionId(executionId);
        job.setLeaseExpiresAt(now.plusSeconds(heartbeatTimeoutSeconds));
        job.setLastHeartbeatAt(now);
        JobStatus previousStatus = job.getStatus();
        if (Set.of(JobStatus.QUEUED, JobStatus.PENDING, JobStatus.RETRYING).contains(job.getStatus())) {
            stateMachine.transition(job, JobStatus.PROCESSING);
            updateMeetingLifecycle(job, MeetingStatus.PROCESSING);
        }
        jobRepository.save(job);
        // Heartbeat thường xuyên chỉ gia hạn lease; chỉ phát event khi nó thật sự chuyển Job sang PROCESSING.
        if (previousStatus != job.getStatus()) jobProgressService.publishProgress(job.getId());
        WorkerJobControlResponse response = workerControl(job, true);
        response.setStorageLocation(location);
        if (location != null && requestMediaDownload && !awaitingPauseOrCancel) {
            long secondsLeft = java.time.Duration.between(Instant.now(), job.getLeaseExpiresAt()).toSeconds();
            if (secondsLeft <= 1) {
                throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,
                        "MEDIA_LEASE_TOO_SHORT", "Execution lease is too short for media download");
            }
            int ttl = (int) Math.min(60, secondsLeft - 1);
            String url = mediaStorage.workerDownload(media, ttl);
            if (Instant.now().plusSeconds(ttl).isAfter(job.getLeaseExpiresAt())) {
                throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,
                        "MEDIA_LEASE_TOO_SHORT", "Execution lease expired during media authorization");
            }
            response.setMediaDownloadUrl(url);
        }
        return response;
    }

    private WorkerJobControlResponse workerControl(Job job, boolean executionAllowed) {
        String objectKey = mediaFileRepository.findById(job.getMediaFileId()).map(MediaFile::getObject_key).orElse(null);
        List<PipelineStage> successfulStages = jobStageRepository.findByJobIdOrderByStageAsc(job.getId()).stream()
                .filter(stage -> stage.getStatus() == JobStageStatus.SUCCESS).map(JobStage::getStage).toList();
        return WorkerJobControlResponse.builder().jobId(job.getId()).meetingId(job.getMeetingId()).objectKey(objectKey)
                .status(job.getStatus()).currentStage(job.getCurrentStage()).successfulStages(successfulStages)
                .executionAllowed(executionAllowed).build();
    }

    private boolean hasLiveLease(Job job, Instant now) {
        return job.getExecutionId() != null && job.getLeaseExpiresAt() != null
                && job.getLeaseExpiresAt().isAfter(now);
    }

    private void completeCancellation(Job job, Instant now) {
        stateMachine.transition(job, JobStatus.CANCELLED);
        job.setExecutionId(null);
        job.setLeaseExpiresAt(null);
        JobStage currentStage = job.getCurrentStage() == null ? null
                : jobStageRepository.findByJobIdAndStage(job.getId(), job.getCurrentStage()).orElse(null);
        if (currentStage != null) {
            stateMachine.transition(currentStage, JobStageStatus.CANCELLED);
            currentStage.setCompletedAt(now);
            jobStageRepository.save(currentStage);
            markDownstreamStagesSkipped(job, currentStage);
        }
        updateMeetingLifecycle(job, MeetingStatus.CANCELLED);
    }

    @Override
    @Transactional
    public void markStaleJobsFailed() {
        Instant now = Instant.now();
        Instant cutoff = now.minusSeconds(heartbeatTimeoutSeconds);
        List<JobStatus> monitored = List.of(
                JobStatus.PROCESSING,
                JobStatus.RUNNING,
                JobStatus.RETRYING,
                JobStatus.PAUSE_REQUESTED,
                JobStatus.CANCEL_REQUESTED);
        for (UUID candidateId : jobRepository.findIdsByStatusInOrderByUpdatedAtAsc(monitored, PageRequest.of(0, 100))) {
            Job job = jobRepository.findByIdForUpdate(candidateId).orElse(null);
            if (job == null || !monitored.contains(job.getStatus()) || !isWorkerLeaseStale(job, cutoff, now)) continue;
            if (job.getStatus() == JobStatus.CANCEL_REQUESTED) {
                completeCancellation(job, now);
                job.setErrorCode("CANCEL_RECOVERED_AFTER_WORKER_LOST");
                job.setErrorMessage("Cancellation was finalized after the execution lease expired.");
            } else if (job.getStatus() == JobStatus.PAUSE_REQUESTED) {
                stateMachine.transition(job, JobStatus.PAUSED);
                job.setExecutionId(null);
                job.setLeaseExpiresAt(null);
                if (job.getCurrentStage() != null) {
                    jobStageRepository.findByJobIdAndStage(job.getId(), job.getCurrentStage()).ifPresent(stage -> {
                        stateMachine.transition(stage, JobStageStatus.PAUSED);
                        stage.setErrorCode(null);
                        stage.setErrorMessage(null);
                        jobStageRepository.save(stage);
                    });
                }
                updateMeetingLifecycle(job, MeetingStatus.PAUSED);
            } else {
                stateMachine.transition(job, JobStatus.FAILED);
                job.setErrorCode("WORKER_LOST");
                job.setErrorMessage("AI worker heartbeat timed out; worker may have stopped unexpectedly.");
                job.setFailedAt(now);
                job.setExecutionId(null);
                job.setLeaseExpiresAt(null);
                if (job.getCurrentStage() != null) {
                    jobStageRepository.findByJobIdAndStage(job.getId(), job.getCurrentStage()).ifPresent(stage -> {
                        stateMachine.transition(stage, JobStageStatus.FAILED);
                        stage.setErrorCode("WORKER_LOST");
                        stage.setErrorMessage(job.getErrorMessage());
                        stage.setCompletedAt(now);
                        jobStageRepository.save(stage);
                        markDownstreamStagesSkipped(job, stage);
                    });
                }
                markMeetingFailed(job);
            }
            jobRepository.save(job);
            log.warn("job_worker_lease_expired jobId={} status={} stage={}",
                    job.getId(), job.getStatus(), job.getCurrentStage());
            // Watchdog đã chốt PAUSED/CANCELLED/FAILED sau lease timeout; client cần event dù worker không callback.
            jobProgressService.publishProgress(job.getId());
        }
    }

    private boolean isWorkerLeaseStale(Job job, Instant fallbackCutoff, Instant now) {
        if (job.getExecutionId() != null && job.getLeaseExpiresAt() != null) {
            return !job.getLeaseExpiresAt().isAfter(now);
        }
        Instant lastSeen = job.getLastHeartbeatAt() != null ? job.getLastHeartbeatAt()
                : job.getUpdatedAt() != null ? job.getUpdatedAt() : job.getCreatedAt();
        return lastSeen != null && lastSeen.isBefore(fallbackCutoff);
    }

    private void updateMeetingLifecycle(Job job, MeetingStatus status) {
        meetingRepository.findById(job.getMeetingId()).ifPresent(meeting -> {
            meeting.setActive_job_id(job.getId());
            meeting.setStatus(status);
            meetingRepository.save(meeting);
        });
    }

    // private void processMedia(UUID jobId){
    // Job job = findJob(jobId);
    // if(job.getStatus() == JobStatus.DLQ){
    // return;
    // }
    // if(job.getStatus() == JobStatus.COMPLETED){
    // return;
    // }
    // stateMachine.transition(job, JobStatus.PROCESSING);
    // jobRepository.save(job);
    // }

    private Job findJob(UUID jobId) {
        if (jobId == null) {

            throw new BusinessException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_JOB_ID",
                    "jobId không được để trống");
        }
        return jobRepository.findById(jobId)
                .orElseThrow(() -> new BusinessException(
                        HttpStatus.NOT_FOUND,
                        "JOB_NOT_FOUND",
                        "Không tìm thấy Job: " + jobId));
    }

    private JobResponse toResponse(Job job) {

        return JobResponse.builder()
                .id(job.getId())
                .mediaFileId(job.getMediaFileId())
                .status(job.getStatus())
                .retryCount(job.getRetryCount())
                .errorCode(job.getErrorCode())
                .errorMessage(job.getErrorMessage())
                .failedAt(job.getFailedAt())
                .lastRetryAt(job.getLastRetryAt())
                .createdAt(job.getCreatedAt())
                .updatedAt(job.getUpdatedAt())
                .build();
    }

    @Override
    @Transactional
    public void handleWorkerCallback(UUID jobId, WorkerCallbackRequest request) {
        Job job = jobRepository.findByIdForUpdate(jobId).orElseGet(() -> findJob(jobId));
        if (request == null || request.getStage() == null || request.getStatus() == null) {
            throw new BusinessException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_CALLBACK",
                    "Stage không được để trống");
        }
        if (!Set.of(JobStageStatus.PROCESSING, JobStageStatus.SUCCESS, JobStageStatus.FAILED,
                JobStageStatus.PAUSED, JobStageStatus.CANCELLED).contains(request.getStatus())) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_CALLBACK_STATUS",
                    "Callback status không hợp lệ cho Worker");
        }
        if (request.getExecutionId() == null || !request.getExecutionId().equals(job.getExecutionId())) {
            throw new BusinessException(HttpStatus.CONFLICT, "STALE_EXECUTION_CALLBACK",
                    "Callback thiếu execution ID hợp lệ hoặc không thuộc execution hiện tại của Job");
        }
        if (request.getAiResult() != null) {
            var aiResult = request.getAiResult();

            if (request.getStage() != PipelineStage.OUTPUT
                    || !jobId.equals(aiResult.getJobId())
                    || !java.util.Objects.equals(
                            job.getMeetingId(), aiResult.getMeetingId())) {
                throw new BusinessException(
                        HttpStatus.BAD_REQUEST,
                        "INVALID_AI_RESULT_CALLBACK",
                        "AI Result khong khop Job, Meeting hoac Stage");
            }

            boolean aiSuccess = "SUCCESS".equalsIgnoreCase(aiResult.getStatus());
            boolean aiFailed = "FAILED".equalsIgnoreCase(aiResult.getStatus());

            if ((!aiSuccess && !aiFailed)
                    || (aiSuccess && request.getStatus() != JobStageStatus.SUCCESS)
                    || (aiFailed && request.getStatus() != JobStageStatus.FAILED)) {
                throw new BusinessException(
                        HttpStatus.BAD_REQUEST,
                        "AI_STATUS_MISMATCH",
                        "Trang thai AI Result va callback khong khop");
            }

            if (aiFailed && (request.getErrorCode() == null
                    || request.getErrorCode().isBlank())) {
                request.setErrorCode("AI_PROCESSING_FAILED");
            }
        }
        boolean outputSuccess = request.getStage() == PipelineStage.OUTPUT
                && request.getStatus() == JobStageStatus.SUCCESS;
        if (outputSuccess && request.getAiResult() != null
                && isAiEnrichmentOutcome(request.getErrorCode())) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "AI_STATUS_MISMATCH",
                    "Successful AI result cannot carry an enrichment failure marker");
        }
        if (outputSuccess && request.getAiResult() == null
                && isAiEnrichmentOutcome(request.getErrorCode())) {
            job.setErrorCode(request.getErrorCode());
            String diagnosticCode = request.getErrorMessage();
            job.setErrorMessage("AI_ENRICHMENT_DISABLED".equals(request.getErrorCode())
                    ? "Core processing completed; AI enrichment is disabled."
                    : "Core processing completed, but AI enrichment failed."
                            + (diagnosticCode != null && diagnosticCode.matches("[A-Z][A-Z0-9_]{1,63}")
                                    ? " Code: " + diagnosticCode : ""));
        }

        JobStage jobStage = jobStageRepository.findByJobIdAndStage(jobId, request.getStage())
                .orElseThrow(() -> new BusinessException(
                        HttpStatus.NOT_FOUND,
                        "JOB_STAGE_NOT_FOUND",
                        "Không tìm thấy Job Stage"));
        if (isIdempotentCallback(job, jobStage, request)) return;

        if (Set.of(JobStatus.COMPLETED, JobStatus.DLQ, JobStatus.CANCELLED, JobStatus.PAUSED, JobStatus.FAILED)
                .contains(job.getStatus())) {
            throw new BusinessException(HttpStatus.CONFLICT, "TERMINAL_JOB_CALLBACK",
                    "Không nhận callback cho Job đã kết thúc");
        }
        if (!ownsExecution(job, request.getExecutionId())) {
            throw new BusinessException(HttpStatus.CONFLICT, "STALE_EXECUTION_CALLBACK",
                    "Callback không thuộc execution lease hiện tại của Job");
        }
        if (job.getMeetingId() != null) {
            Meeting meeting = meetingRepository.findById(job.getMeetingId()).orElse(null);
            if (meeting != null && meeting.getActive_job_id() != null
                    && !jobId.equals(meeting.getActive_job_id())) {
                throw new BusinessException(HttpStatus.CONFLICT, "STALE_JOB_CALLBACK",
                        "Callback thuộc về Job không còn active của Meeting");
            }
        }
        // Chụp ba giá trị hiển thị trước khi áp dụng callback để chỉ phát event nếu dữ liệu thực sự đổi.
        JobStatus previousStatus = job.getStatus();
        PipelineStage previousStage = job.getCurrentStage();
        JobStageStatus previousStageStatus = jobStage.getStatus();
        if (request.getStatus() == JobStageStatus.SUCCESS && job.getStatus() == JobStatus.CANCEL_REQUESTED) {
            Instant now = Instant.now();
            stateMachine.transition(jobStage, JobStageStatus.CANCELLED);
            jobStage.setCompletedAt(now);
            stateMachine.transition(job, JobStatus.CANCELLED);
            job.setLeaseExpiresAt(null);
            markDownstreamStagesSkipped(job, jobStage);
            updateMeetingLifecycle(job, MeetingStatus.CANCELLED);
            jobStageRepository.save(jobStage);
            jobRepository.save(job);
            // Worker báo SUCCESS sau khi user đã cancel: cancellation thắng, không hồi sinh Job thành công.
            // Lưu trạng thái cuối rồi phát một event để client hội tụ về CANCELLED.
            jobProgressService.publishProgress(job.getId());
            return;
        }

        // Idempotency: Nếu stage này đã hoàn thành thành công từ trước, bỏ qua xử lý lại
        if (jobStage.getStatus() == JobStageStatus.SUCCESS) {
            return;
        }

        if (job.getCurrentStage() != request.getStage()) {
            throw new BusinessException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_STAGE",
                    "Callback không đúng stage hiện tại của Job");
        }

        if (request.getStatus() == JobStageStatus.PROCESSING) {
            if (job.getStatus() != JobStatus.PAUSE_REQUESTED && job.getStatus() != JobStatus.CANCEL_REQUESTED) {
                stateMachine.transition(job, JobStatus.PROCESSING);
            }

            stateMachine.transition(jobStage, JobStageStatus.PROCESSING);
            if (jobStage.getStartedAt() == null) {
                jobStage.setStartedAt(Instant.now());
            }
            markMeetingProcessing(job);
            if (job.getStatus() == JobStatus.PAUSE_REQUESTED) updateMeetingLifecycle(job, MeetingStatus.PAUSE_REQUESTED);
            if (job.getStatus() == JobStatus.CANCEL_REQUESTED) updateMeetingLifecycle(job, MeetingStatus.CANCEL_REQUESTED);
        } else if (request.getStatus() == JobStageStatus.SUCCESS) {

            if (request.getStage() == PipelineStage.OUTPUT
                    && request.getAiResult() != null) {
                aiResultService.saveAIResult(request.getAiResult());
            }

            stateMachine.transition(jobStage, JobStageStatus.SUCCESS);
            jobStage.setCompletedAt(Instant.now());

            if (request.getStage() == PipelineStage.OUTPUT
                    && (request.getAiResult() == null
                            || request.getSegments() != null)) {
                if (job.getMeetingId() != null) {
                    speakerSegmentRepository.deleteByMeetingId(job.getMeetingId());
                }
                List<SpeakerSegment> segmentsToSave = (request.getSegments() == null ? List.<SpeakerSegmentResponse>of() : request.getSegments()).stream()
                        .filter(seg -> seg != null && seg.getStartTime() != null && seg.getEndTime() != null
                                && seg.getEndTime() > seg.getStartTime() && seg.getStartTime() >= 0)
                        .filter(seg -> seg.getSpeakerLabel() != null && !seg.getSpeakerLabel().isBlank())
                        .map(seg -> SpeakerSegment.builder()
                                .meetingId(job.getMeetingId())
                                .speakerLabel(seg.getSpeakerLabel().trim())
                                .startTime(seg.getStartTime())
                                .endTime(seg.getEndTime())
                                .build())
                        .toList();
                if (!segmentsToSave.isEmpty()) {
                    speakerSegmentRepository.saveAll(segmentsToSave);
                }
            }

            moveToNextStage(job, jobStage);
        } else if (request.getStatus() == JobStageStatus.FAILED) {

            handleStageFailure(
                    job,
                    jobStage,
                    request);
        } else if (request.getStatus() == JobStageStatus.PAUSED) {
            if (job.getStatus() != JobStatus.PAUSE_REQUESTED && job.getStatus() != JobStatus.PAUSED) {
                throw new BusinessException(HttpStatus.CONFLICT, "PAUSE_NOT_REQUESTED", "Job chưa có yêu cầu tạm dừng");
            }
            stateMachine.transition(jobStage, JobStageStatus.PAUSED);
            stateMachine.transition(job, JobStatus.PAUSED);
            job.setExecutionId(null);
            job.setLeaseExpiresAt(null);
            updateMeetingLifecycle(job, MeetingStatus.PAUSED);
        } else if (request.getStatus() == JobStageStatus.CANCELLED) {
            if (job.getStatus() != JobStatus.CANCEL_REQUESTED && job.getStatus() != JobStatus.CANCELLED) {
                throw new BusinessException(HttpStatus.CONFLICT, "CANCEL_NOT_REQUESTED", "Job chưa có yêu cầu hủy");
            }
            stateMachine.transition(jobStage, JobStageStatus.CANCELLED);
            jobStage.setCompletedAt(Instant.now());
            stateMachine.transition(job, JobStatus.CANCELLED);
            job.setLeaseExpiresAt(null);
            markDownstreamStagesSkipped(job, jobStage);
            updateMeetingLifecycle(job, MeetingStatus.CANCELLED);
        }

        jobStageRepository.save(jobStage);

        if (request.getStatus() == JobStageStatus.FAILED || job.getStatus() == JobStatus.COMPLETED) {
            job.setLeaseExpiresAt(null);
        }

        jobRepository.save(job);

        // Callback có thể được gửi lặp: chỉ tăng sequence nếu status Job, stage hiện tại hoặc status stage đã đổi.
        // Các lần heartbeat/callback lặp không đổi trạng thái không phát event mới để tránh tiến độ giả và spam.
        if (previousStatus != job.getStatus()
                || previousStage != job.getCurrentStage()
                || previousStageStatus != jobStage.getStatus()) {
            // errorMessage từ Worker có thể chứa nội dung đầu vào; log chỉ giữ ID, stage và trạng thái.
            if (request.getStatus() == JobStageStatus.FAILED) {
                log.warn("job_callback_failed jobId={} stage={} callbackStatus={} stageStatus={} jobStatus={} reason=worker_reported_failure",
                        job.getId(), request.getStage(), request.getStatus(), jobStage.getStatus(),
                        job.getStatus());
            } else {
                log.info("job_callback_applied jobId={} stage={} callbackStatus={} stageStatus={} jobStatus={}",
                        job.getId(), request.getStage(), request.getStatus(), jobStage.getStatus(),
                        job.getStatus());
            }
            jobProgressService.publishProgress(job.getId());
        }

    }

    private void enqueueJob(UUID jobId) {
        Instant now = Instant.now();
        // Outbox phát cùng Job ID sau khi transaction commit; DEBUG hỗ trợ lần theo lần enqueue.
        outboxRepository.save(JobDispatchOutbox.builder()
                .jobId(jobId)
                .attemptCount(0)
                .availableAt(now)
                .createdAt(now)
                .build());
        log.debug("job_dispatch_recorded jobId={}", jobId);
    }

    private boolean ownsExecution(Job job, UUID executionId) {
        return executionId != null && job.getExecutionId() != null && job.getExecutionId().equals(executionId)
                && job.getLeaseExpiresAt() != null
                && job.getLeaseExpiresAt().isAfter(Instant.now());
    }

    private boolean isIdempotentCallback(Job job, JobStage stage, WorkerCallbackRequest request) {
        if (!request.getExecutionId().equals(job.getExecutionId())) return false;
        return (job.getStatus() == JobStatus.CANCELLED && request.getStatus() == JobStageStatus.CANCELLED
                    && stage.getStatus() == JobStageStatus.CANCELLED)
                || (job.getStatus() == JobStatus.PAUSED && request.getStatus() == JobStageStatus.PAUSED
                    && job.getCurrentStage() == request.getStage() && stage.getStatus() == JobStageStatus.PAUSED)
                || (job.getStatus() == JobStatus.COMPLETED && request.getStage() == PipelineStage.OUTPUT
                    && request.getStatus() == JobStageStatus.SUCCESS && stage.getStatus() == JobStageStatus.SUCCESS)
                || ((job.getStatus() == JobStatus.FAILED || job.getStatus() == JobStatus.DLQ)
                    && request.getStatus() == JobStageStatus.FAILED && stage.getStatus() == JobStageStatus.FAILED)
                || (job.getStatus() == JobStatus.RETRYING && stage.getStatus() == JobStageStatus.RETRYING
                    && request.getStatus() == JobStageStatus.FAILED);
    }

    private boolean isAiEnrichmentOutcome(String errorCode) {
        return errorCode != null && AI_ENRICHMENT_OUTCOMES.contains(errorCode);
    }

    private void markMeetingProcessing(Job job) {
        if (job.getMeetingId() != null) {
            meetingRepository.findById(job.getMeetingId()).ifPresent(meeting -> {
                meeting.setActive_job_id(job.getId());
                meeting.setStatus(MeetingStatus.PROCESSING);
                meetingRepository.save(meeting);
            });
        }
    }

    private void markMeetingFailed(Job job) {
        if (job.getMeetingId() != null) {
            meetingRepository.findById(job.getMeetingId()).ifPresent(meeting -> {
                meeting.setActive_job_id(job.getId());
                meeting.setStatus(MeetingStatus.FAILED);
                meetingRepository.save(meeting);
            });
        }
    }

    private void syncMeetingStatus(Meeting meeting, Job job) {
        meeting.setActive_job_id(job.getId());
        meeting.setStatus(switch (job.getStatus()) {
            case COMPLETED -> MeetingStatus.COMPLETED;
            case DLQ, FAILED -> MeetingStatus.FAILED;
            case PENDING, QUEUED -> MeetingStatus.PENDING;
            case PROCESSING, RETRYING, RUNNING -> MeetingStatus.PROCESSING;
            case PAUSE_REQUESTED -> MeetingStatus.PAUSE_REQUESTED;
            case PAUSED -> MeetingStatus.PAUSED;
            case CANCEL_REQUESTED -> MeetingStatus.CANCEL_REQUESTED;
            case CANCELLED -> MeetingStatus.CANCELLED;
        });
        meetingRepository.save(meeting);
    }

    private void moveToNextStage(Job job, JobStage currentStage) {
        // lay het cac gia tri enum PipelineStage va dua vao 1 bang
        PipelineStage[] stages = PipelineStage.values();
        // lay vt hien tai cua stage trong enum . ordinal() trả về index bắt đầu từ 0
        int index = currentStage.getStage().ordinal();
        if (index == stages.length - 1) {
            stateMachine.transition(job, JobStatus.COMPLETED);
            job.setCurrentStage(null);
            if (job.getMeetingId() != null) {
                meetingRepository.findById(job.getMeetingId()).ifPresent(meeting -> {
                    meeting.setStatus(MeetingStatus.COMPLETED);
                    meetingRepository.save(meeting);
                });
            }
            return;
        }
        // lay stage tieo theo
        PipelineStage nextStage = stages[index + 1];
        if (job.getStatus() != JobStatus.PAUSE_REQUESTED && job.getStatus() != JobStatus.CANCEL_REQUESTED) {
            stateMachine.transition(job, JobStatus.QUEUED);
        }
        job.setCurrentStage(nextStage);
    }

    private void handleStageFailure(
            Job job,
            JobStage jobStage,
            WorkerCallbackRequest request) {

        String errorCode = request.getErrorCode() == null || request.getErrorCode().isBlank()
                ? "STAGE_PROCESSING_ERROR"
                : request.getErrorCode();
        stateMachine.transition(jobStage, JobStageStatus.FAILED);
        jobStage.setErrorCode(errorCode);
        jobStage.setErrorMessage(request.getErrorMessage());

        stateMachine.transition(job, JobStatus.FAILED);
        job.setErrorCode(errorCode);
        job.setErrorMessage(request.getErrorMessage());
        job.setFailedAt(Instant.now());

        if (isNonRetryableProcessingError(errorCode)) {
            markDownstreamStagesSkipped(job, jobStage);
            markMeetingFailed(job);
            return;
        }

        jobStageRepository.save(jobStage);
        jobRepository.save(job);

        if (jobStage.getRetryCount() < maxRetry) {
            jobStage.setRetryCount(jobStage.getRetryCount() + 1);
            stateMachine.transition(jobStage, JobStageStatus.RETRYING);

            stateMachine.transition(job, JobStatus.RETRYING);
            job.setRetryCount((job.getRetryCount() == null ? 0 : job.getRetryCount()) + 1);
            job.setLastRetryAt(Instant.now());
            job.setExecutionId(null);
            job.setLeaseExpiresAt(null);

            jobStageRepository.save(jobStage);
            jobRepository.save(job);
            enqueueJob(job.getId());

        } else {
            stateMachine.transition(job, JobStatus.DLQ);
            jobRepository.save(job);
            markMeetingFailed(job);
        }
    }

    private void markDownstreamStagesSkipped(Job job, JobStage failedStage) {
        List<JobStage> stages = jobStageRepository.findByJobIdOrderByStageAsc(job.getId());
        if (stages == null) {
            return;
        }
        for (JobStage stage : stages) {
            if (stage.getStage().ordinal() > failedStage.getStage().ordinal()
                    && stage.getStatus() == JobStageStatus.PENDING) {
                stateMachine.transition(stage, JobStageStatus.SKIPPED);
                stage.setErrorCode(failedStage.getErrorCode());
                stage.setErrorMessage("Skipped because stage " + failedStage.getStage() + " failed");
                stage.setCompletedAt(Instant.now());
                jobStageRepository.save(stage);
            }
        }
    }

    private boolean isNonRetryableProcessingError(String errorCode) {
        return switch (errorCode) {
            case "NO_SPEECH_DETECTED", "INVALID_AUDIO", "UNSUPPORTED_FORMAT", "AUDIO_EMPTY",
                "AUDIO_CORRUPTED", "VALIDATION_ERROR", "WORKSPACE_LOST",
                "STORAGE_ERROR" -> true;
            default -> false;
        };
    }

}
