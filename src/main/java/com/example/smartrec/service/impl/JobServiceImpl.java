package com.example.smartrec.service.impl;

import org.springframework.stereotype.Service;
import org.springframework.context.ApplicationEventPublisher;

import com.example.smartrec.entity.Meeting;
import com.example.smartrec.entity.MeetingStatus;
import com.example.smartrec.repository.MeetingRepository;
import com.example.smartrec.entity.Job;
import com.example.smartrec.entity.JobStage;
import com.example.smartrec.entity.JobDispatchOutbox;
import com.example.smartrec.entity.MediaFile;
import com.example.smartrec.entity.MediaFileStatus;
import com.example.smartrec.entity.SpeakerSegment;
import com.example.smartrec.enums.JobStageStatus;
import com.example.smartrec.enums.JobStatus;
import com.example.smartrec.enums.PipelineStage;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.CreateJobRequest;
import com.example.smartrec.model.dto.JobResponse;
import com.example.smartrec.model.event.JobDispatchRequestedEvent;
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
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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
    private final SpeakerSegmentRepository speakerSegmentRepository;
    private final MeetingRepository meetingRepository;
    private final MeetingService meetingService;
    private final AIResultService aiResultService;
    private final JobProgressService jobProgressService;
    private final ApplicationEventPublisher eventPublisher;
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
                if (syncMeetingStatus(meeting, job)) {
                    jobProgressService.publishProgress(job.getId());
                }
            });
            logAfterCommit(() -> log.info("job_create_reused_existing jobId={} status={} stage={}",
                    job.getId(), job.getStatus(), job.getCurrentStage()));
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
        enqueueJob(job.getId());
        jobProgressService.publishProgress(job.getId());
        logAfterCommit(() -> log.info("job_created jobId={} status={} stage={}",
                job.getId(), job.getStatus(), job.getCurrentStage()));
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
                .aiPromptVersion(job.getAiPromptVersion())
                .aiModelConfigVersion(job.getAiModelConfigVersion())
                .aiModelIdentifier(job.getAiModelIdentifier())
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
        Job job = jobRepository.findByIdForUpdate(jobId).orElseGet(() -> findJob(jobId));
        if (job.getStatus() == JobStatus.DLQ) { // Kiem tra job hien tai co phai la DLQ khong
            log.info("job_processing_skipped jobId={} reason=DLQ", job.getId());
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
        JobStatus previousStatus = job.getStatus();
        stateMachine.transition(job, JobStatus.PROCESSING);
        jobRepository.save(job);
        boolean meetingChanged = markMeetingProcessing(job);
        if (previousStatus != job.getStatus()) {
            JobStatus status = job.getStatus();
            PipelineStage stage = job.getCurrentStage();
            logAfterCommit(() -> log.info("job_status_changed jobId={} previousStatus={} status={} stage={}",
                    jobId, previousStatus, status, stage));
        }
        if (previousStatus != job.getStatus() || meetingChanged) jobProgressService.publishProgress(jobId);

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
        boolean workspaceLost = "WORKSPACE_LOST".equals(job.getErrorCode());
        JobStage retryStage;
        if (workspaceLost) {
            MediaFile sourceMedia = mediaFileRepository.findById(job.getMediaFileId()).orElse(null);
            if (sourceMedia == null || sourceMedia.getDeleted_at() != null
                    || !MediaFileStatus.UPLOADED.equals(sourceMedia.getStatus())
                    || sourceMedia.getObject_key() == null || sourceMedia.getObject_key().isBlank()) {
                throw new BusinessException(HttpStatus.CONFLICT, "WORKSPACE_REPROCESS_SOURCE_UNAVAILABLE",
                        "Không thể chạy lại từ đầu vì media gốc không còn khả dụng");
            }
            retryStage = stages.stream()
                    .filter(stage -> stage.getStage() == PipelineStage.FFMPEG)
                    .findFirst()
                    .orElseThrow(() -> new BusinessException(HttpStatus.CONFLICT, "NO_RETRYABLE_STAGE",
                            "Job không có stage FFMPEG để chạy lại từ đầu"));
        } else {
            retryStage = stages.stream()
                    .filter(stage -> stage.getStatus() != JobStageStatus.SUCCESS)
                    .findFirst()
                    .orElseThrow(() -> new BusinessException(HttpStatus.CONFLICT, "NO_RETRYABLE_STAGE",
                            "Job không còn stage nào cần xử lý lại"));
        }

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

        // Preserve successful checkpoints for an ordinary retry. A WORKSPACE_LOST
        // retry is an explicit owner action and must restart every stage because
        // the Worker checkpoints are local files, not durable Backend state.
        stages.forEach(stage -> {
            if (workspaceLost) {
                stateMachine.resetStageForFullReprocess(stage);
            } else if (stage.getStatus() != JobStageStatus.SUCCESS) {
                stateMachine.transition(stage, JobStageStatus.PENDING);
            }
            if (workspaceLost || stage.getStatus() != JobStageStatus.SUCCESS) {
                stage.setRetryCount(0);
                stage.setStartedAt(null);
                stage.setCompletedAt(null);
                stage.setErrorCode(null);
                stage.setErrorMessage(null);
            }
        });
        jobStageRepository.saveAll(stages);
        job.setCurrentStage(retryStage.getStage());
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
        jobProgressService.publishProgress(job.getId());
        logAfterCommit(() -> log.info("job_manual_retry_requested jobId={} stage={} retryCount={}",
                job.getId(), retryStage.getStage(), job.getRetryCount()));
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
        jobProgressService.publishProgress(jobId);
        JobStatus status = job.getStatus();
        logAfterCommit(() -> log.info("job_pause_requested jobId={} status={}", jobId, status));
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
        jobProgressService.publishProgress(jobId);
        JobStatus status = job.getStatus();
        logAfterCommit(() -> log.info("job_cancel_requested jobId={} status={}", jobId, status));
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
        jobProgressService.publishProgress(jobId);
        updateMeetingLifecycle(job, MeetingStatus.PENDING);
        enqueueJob(jobId);
        logAfterCommit(() -> log.info("job_resumed jobId={} status={} stage={}",
                jobId, job.getStatus(), job.getCurrentStage()));
    }

    @Override
    @Transactional
    public WorkerJobControlResponse workerHeartbeat(UUID jobId, UUID executionId) {
        Job job = jobRepository.findByIdForUpdate(jobId).orElseGet(() -> findJob(jobId));
        if (executionId == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "EXECUTION_ID_REQUIRED", "Worker executionId không được để trống");
        }
        JobStatus previousStatus = job.getStatus();
        Instant now = Instant.now();
        boolean terminal = Set.of(JobStatus.COMPLETED, JobStatus.FAILED, JobStatus.DLQ, JobStatus.CANCELLED,
                JobStatus.PAUSED)
                .contains(job.getStatus());
        if (terminal) return workerControl(job, false);

        boolean sameExecution = executionId.equals(job.getExecutionId());
        boolean liveLease = hasLiveLease(job, now);
        boolean meetingChanged = false;
        boolean awaitingPauseOrCancel = Set.of(JobStatus.PAUSE_REQUESTED, JobStatus.CANCEL_REQUESTED)
                .contains(job.getStatus());
        // Only the current, still-leased worker may observe and acknowledge a
        // pending stop request. An expired lease must be recovered by watchdog,
        // never claimed by a replacement execution.
        if (awaitingPauseOrCancel && (!sameExecution || !liveLease)) {
            return workerControl(job, false);
        }
        if (sameExecution && job.getExecutionId() != null && !liveLease) {
            return workerControl(job, false);
        }
        // A replacement execution can claim only after the old lease has expired.
        boolean leaseExpired = !liveLease;
        if (!sameExecution && job.getExecutionId() != null && !leaseExpired) {
            return workerControl(job, false);
        }
        job.setExecutionId(executionId);
        job.setLeaseExpiresAt(now.plusSeconds(heartbeatTimeoutSeconds));
        job.setLastHeartbeatAt(now);
        if (Set.of(JobStatus.QUEUED, JobStatus.PENDING, JobStatus.RETRYING).contains(job.getStatus())) {
            stateMachine.transition(job, JobStatus.PROCESSING);
            meetingChanged = updateMeetingLifecycle(job, MeetingStatus.PROCESSING);
        }
        jobRepository.save(job);
        if (previousStatus != job.getStatus() || meetingChanged) jobProgressService.publishProgress(jobId);
        return workerControl(job, true);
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
            JobStatus previousStatus = job.getStatus();
            PipelineStage staleStage = job.getCurrentStage();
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
            jobProgressService.publishProgress(job.getId());
            JobStatus recoveredStatus = job.getStatus();
            logAfterCommit(() -> log.warn(
                    "job_worker_lease_expired jobId={} previousStatus={} status={} stage={}",
                    job.getId(), previousStatus, recoveredStatus, staleStage));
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

    private boolean updateMeetingLifecycle(Job job, MeetingStatus status) {
        if (job.getMeetingId() == null) return false;
        Meeting meeting = meetingRepository.findById(job.getMeetingId()).orElse(null);
        if (meeting == null) return false;
        boolean changed = meeting.getStatus() != status
                || !java.util.Objects.equals(meeting.getActive_job_id(), job.getId());
        if (changed) {
            meeting.setActive_job_id(job.getId());
            meeting.setStatus(status);
            meetingRepository.save(meeting);
        }
        return changed;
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
                .aiPromptVersion(job.getAiPromptVersion())
                .aiModelConfigVersion(job.getAiModelConfigVersion())
                .aiModelIdentifier(job.getAiModelIdentifier())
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
            log.warn("job_callback_rejected jobId={} stage={} code=TERMINAL_JOB_CALLBACK",
                    jobId, request.getStage());
            throw new BusinessException(HttpStatus.CONFLICT, "TERMINAL_JOB_CALLBACK",
                    "Không nhận callback cho Job đã kết thúc");
        }
        if (!ownsExecution(job, request.getExecutionId())) {
            log.warn("job_callback_rejected jobId={} stage={} code=STALE_EXECUTION_CALLBACK",
                    jobId, request.getStage());
            throw new BusinessException(HttpStatus.CONFLICT, "STALE_EXECUTION_CALLBACK",
                    "Callback không thuộc execution lease hiện tại của Job");
        }
        if (job.getMeetingId() != null) {
            Meeting meeting = meetingRepository.findById(job.getMeetingId()).orElse(null);
            if (meeting != null && meeting.getActive_job_id() != null
                    && !jobId.equals(meeting.getActive_job_id())) {
                log.warn("job_callback_rejected jobId={} stage={} code=STALE_JOB_CALLBACK",
                        jobId, request.getStage());
                throw new BusinessException(HttpStatus.CONFLICT, "STALE_JOB_CALLBACK",
                        "Callback thuộc về Job không còn active của Meeting");
            }
        }
        JobStatus statusBeforeCallback = job.getStatus();
        PipelineStage stageBeforeCallback = job.getCurrentStage();
        JobStageStatus stageStatusBeforeCallback = jobStage.getStatus();
        boolean meetingStateChanged = false;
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
            jobProgressService.publishProgress(jobId);
            logAfterCommit(() -> log.info(
                    "job_callback_applied jobId={} stage={} callbackStatus={} jobStatus={} outcome=cancelled",
                    jobId, request.getStage(), request.getStatus(), job.getStatus()));
            return;
        }

        // Idempotency: Nếu stage này đã hoàn thành thành công từ trước, bỏ qua xử lý lại
        if (jobStage.getStatus() == JobStageStatus.SUCCESS) {
            return;
        }

        if (job.getCurrentStage() != request.getStage()) {
            log.warn("job_callback_rejected jobId={} stage={} code=INVALID_STAGE",
                    jobId, request.getStage());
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
            meetingStateChanged |= markMeetingProcessing(job);
            if (job.getStatus() == JobStatus.PAUSE_REQUESTED) {
                meetingStateChanged |= updateMeetingLifecycle(job, MeetingStatus.PAUSE_REQUESTED);
            }
            if (job.getStatus() == JobStatus.CANCEL_REQUESTED) {
                meetingStateChanged |= updateMeetingLifecycle(job, MeetingStatus.CANCEL_REQUESTED);
            }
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
            meetingStateChanged |= updateMeetingLifecycle(job, MeetingStatus.PAUSED);
        } else if (request.getStatus() == JobStageStatus.CANCELLED) {
            if (job.getStatus() != JobStatus.CANCEL_REQUESTED && job.getStatus() != JobStatus.CANCELLED) {
                throw new BusinessException(HttpStatus.CONFLICT, "CANCEL_NOT_REQUESTED", "Job chưa có yêu cầu hủy");
            }
            stateMachine.transition(jobStage, JobStageStatus.CANCELLED);
            jobStage.setCompletedAt(Instant.now());
            stateMachine.transition(job, JobStatus.CANCELLED);
            job.setLeaseExpiresAt(null);
            markDownstreamStagesSkipped(job, jobStage);
            meetingStateChanged |= updateMeetingLifecycle(job, MeetingStatus.CANCELLED);
        }

        jobStageRepository.save(jobStage);

        if (request.getStatus() == JobStageStatus.FAILED || job.getStatus() == JobStatus.COMPLETED) {
            job.setLeaseExpiresAt(null);
        }

        jobRepository.save(job);
        if (statusBeforeCallback != job.getStatus()
                || stageBeforeCallback != job.getCurrentStage()
                || stageStatusBeforeCallback != jobStage.getStatus()
                || meetingStateChanged) {
            jobProgressService.publishProgress(jobId);
            JobStatus callbackJobStatus = job.getStatus();
            JobStageStatus callbackStageStatus = jobStage.getStatus();
            logAfterCommit(() -> log.info(
                    "job_callback_applied jobId={} stage={} callbackStatus={} stageStatus={} jobStatus={}",
                    jobId, request.getStage(), request.getStatus(), callbackStageStatus, callbackJobStatus));
        }

    }

    private void enqueueJob(UUID jobId) {
        Instant now = Instant.now();
        UUID outboxId = UUID.randomUUID();
        outboxRepository.save(JobDispatchOutbox.builder()
                .id(outboxId)
                .jobId(jobId)
                .attemptCount(0)
                .availableAt(now)
                .createdAt(now)
                .build());
        eventPublisher.publishEvent(new JobDispatchRequestedEvent(outboxId));
    }

    private void logAfterCommit(Runnable event) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            event.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                event.run();
            }
        });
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

    private boolean markMeetingProcessing(Job job) {
        return updateMeetingLifecycle(job, MeetingStatus.PROCESSING);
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

    private boolean syncMeetingStatus(Meeting meeting, Job job) {
        MeetingStatus status = switch (job.getStatus()) {
            case COMPLETED -> MeetingStatus.COMPLETED;
            case DLQ, FAILED -> MeetingStatus.FAILED;
            case PENDING, QUEUED -> MeetingStatus.PENDING;
            case PROCESSING, RETRYING, RUNNING -> MeetingStatus.PROCESSING;
            case PAUSE_REQUESTED -> MeetingStatus.PAUSE_REQUESTED;
            case PAUSED -> MeetingStatus.PAUSED;
            case CANCEL_REQUESTED -> MeetingStatus.CANCEL_REQUESTED;
            case CANCELLED -> MeetingStatus.CANCELLED;
        };
        boolean changed = meeting.getStatus() != status
                || !java.util.Objects.equals(meeting.getActive_job_id(), job.getId());
        if (changed) {
            meeting.setActive_job_id(job.getId());
            meeting.setStatus(status);
            meetingRepository.save(meeting);
        }
        return changed;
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
