package com.example.smartrec.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpServerErrorException;

import com.example.smartrec.entity.Job;
import com.example.smartrec.entity.JobDispatchOutbox;
import com.example.smartrec.enums.JobStatus;
import com.example.smartrec.repository.JobDispatchOutboxRepository;
import com.example.smartrec.repository.JobRepository;
import com.example.smartrec.service.impl.JobDispatchOutboxDispatcher;

class JobDispatchOutboxDispatcherTest {
    private final JobDispatchOutboxRepository outboxRepository = org.mockito.Mockito.mock(JobDispatchOutboxRepository.class);
    private final JobRepository jobRepository = org.mockito.Mockito.mock(JobRepository.class);
    private final JobQueueService jobQueueService = org.mockito.Mockito.mock(JobQueueService.class);
    private final JobDispatchOutboxDispatcher dispatcher = new JobDispatchOutboxDispatcher(
            outboxRepository, jobRepository, jobQueueService);

    @Test
    void enqueueFailureRemainsDurableAndSchedulesAnotherAttempt() {
        UUID jobId = UUID.randomUUID();
        Job job = Job.builder().id(jobId).status(JobStatus.QUEUED).build();
        JobDispatchOutbox event = JobDispatchOutbox.builder().jobId(jobId).availableAt(Instant.now())
                .createdAt(Instant.now()).build();
        when(outboxRepository.findTop100ByDispatchedAtIsNullAndAvailableAtLessThanEqualOrderByCreatedAtAsc(any()))
                .thenReturn(List.of(event));
        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        // Body giả lập cố tình chứa transcript/token để kiểm tra log và outbox không lưu dữ liệu này.
        String sensitiveResponse = "transcript=private text token=private-token";
        HttpServerErrorException failure = HttpServerErrorException.create(
                HttpStatus.BAD_GATEWAY, "Bad Gateway", HttpHeaders.EMPTY,
                sensitiveResponse.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        doThrow(failure).when(jobQueueService).enqueueJob(jobId);

        Logger logger = (Logger) LoggerFactory.getLogger(JobDispatchOutboxDispatcher.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            dispatcher.dispatchPending();
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }

        assertEquals(1, event.getAttemptCount());
        assertEquals("type=BadGateway, httpStatus=502", event.getLastError());
        org.junit.jupiter.api.Assertions.assertTrue(event.getAvailableAt().isAfter(Instant.now()));
        verify(outboxRepository).save(event);
        verify(jobQueueService).enqueueJob(jobId);

        String logged = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .collect(Collectors.joining("\n"));
        assertTrue(logged.contains(jobId.toString()));
        assertTrue(logged.contains("httpStatus=502"));
        assertTrue(appender.list.stream().anyMatch(eventLog -> eventLog.getLevel() == Level.ERROR));
        assertFalse(logged.contains(sensitiveResponse));
        assertFalse(appender.list.stream().anyMatch(eventLog -> eventLog.getThrowableProxy() != null));
    }

    @Test
    void orphanedQueuedJobGetsAReconciliationOutboxRecord() {
        UUID jobId = UUID.randomUUID();
        Job job = Job.builder().id(jobId).status(JobStatus.QUEUED)
                .createdAt(Instant.now().minusSeconds(300)).updatedAt(Instant.now().minusSeconds(300)).build();
        when(jobRepository.findByStatusInOrderByUpdatedAtAsc(List.of(JobStatus.PENDING, JobStatus.QUEUED),
                PageRequest.of(0, 100))).thenReturn(new PageImpl<>(List.of(job)));
        when(jobRepository.findByIdForUpdate(jobId)).thenReturn(Optional.of(job));
        when(outboxRepository.existsByJobIdAndDispatchedAtIsNull(jobId)).thenReturn(false);
        when(outboxRepository.findTopByJobIdOrderByCreatedAtDesc(jobId)).thenReturn(Optional.empty());

        dispatcher.reconcileOrphanedQueuedJobs();

        verify(outboxRepository).save(any(JobDispatchOutbox.class));
        verify(jobRepository).save(job);
    }
}
