package com.example.smartrec.repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.example.smartrec.entity.Job;
import com.example.smartrec.enums.JobStatus;

public interface JobRepository extends JpaRepository<Job,UUID> {

    /** Scalar lease snapshot, deliberately bypassing the request's managed Job instance. */
    interface ExecutionLeaseView {
        UUID getJobId();
        UUID getMeetingId();
        UUID getExecutionId();
        Instant getLeaseExpiresAt();
        JobStatus getStatus();
        String getAiPromptVersion();
        String getAiModelConfigVersion();
        String getAiModelIdentifier();
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    @Query("select j.id as jobId, j.meetingId as meetingId, j.executionId as executionId, "
            + "j.leaseExpiresAt as leaseExpiresAt, j.status as status, "
            + "j.aiPromptVersion as aiPromptVersion, j.aiModelConfigVersion as aiModelConfigVersion, "
            + "j.aiModelIdentifier as aiModelIdentifier from Job j where j.id = :id")
    Optional<ExecutionLeaseView> findExecutionLeaseById(@Param("id") UUID id);

    @Modifying
    @Transactional
    @Query("update Job j set j.aiPromptVersion = :promptVersion, "
            + "j.aiModelConfigVersion = :modelConfigVersion, j.aiModelIdentifier = :modelIdentifier "
            + "where j.id = :jobId and j.executionId = :executionId "
            + "and j.leaseExpiresAt > CURRENT_TIMESTAMP "
            + "and j.aiPromptVersion is null and j.aiModelConfigVersion is null "
            + "and j.aiModelIdentifier is null")
    int pinAiConfigurationIfAbsent(
            @Param("jobId") UUID jobId,
            @Param("executionId") UUID executionId,
            @Param("promptVersion") String promptVersion,
            @Param("modelConfigVersion") String modelConfigVersion,
            @Param("modelIdentifier") String modelIdentifier);

    List<Job>findByStatus(JobStatus status);

    boolean existsByMeetingIdAndStatusIn(UUID meetingId, Collection<JobStatus> statuses);

    List<Job> findByMediaFileId(UUID mediaFileId);

    List<Job> findByMeetingId(UUID meetingId);

    Optional<Job> findFirstByMediaFileIdOrderByCreatedAtDesc(UUID mediaFileId);

    List<Job> findByStatusIn(List<JobStatus> statuses);

    Page<Job> findByStatusInOrderByUpdatedAtAsc(List<JobStatus> statuses, Pageable pageable);

    @Query("select j.id from Job j where j.status in :statuses order by j.updatedAt asc")
    List<UUID> findIdsByStatusInOrderByUpdatedAtAsc(
            @Param("statuses") List<JobStatus> statuses, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from Job j where j.id = :id")
    Optional<Job> findByIdForUpdate(@Param("id") UUID id);
    
} 
