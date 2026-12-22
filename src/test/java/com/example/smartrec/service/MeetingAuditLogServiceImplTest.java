package com.example.smartrec.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import jakarta.persistence.EntityManager;

import com.example.smartrec.entity.Job;
import com.example.smartrec.entity.MeetingAuditLog;
import com.example.smartrec.entity.Summary;
import com.example.smartrec.entity.Transcript;
import com.example.smartrec.entity.User;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.repository.ActionItemRepository;
import com.example.smartrec.repository.JobRepository;
import com.example.smartrec.repository.MeetingAuditLogRepository;
import com.example.smartrec.repository.SummaryRepository;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.service.impl.MeetingAuditLogServiceImpl;

@ExtendWith(MockitoExtension.class)
class MeetingAuditLogServiceImplTest {
    private static final String PRINCIPAL = "reviewer@example.invalid";

    @Mock MeetingService meetings;
    @Mock UserRepository users;
    @Mock JobRepository jobs;
    @Mock SummaryRepository summaries;
    @Mock ActionItemRepository items;
    @Mock MeetingAuditLogRepository audits;
    @Mock EntityManager entityManager;
    @Mock Summary summary;
    @Mock Runnable saveReview;
    @InjectMocks MeetingAuditLogServiceImpl service;

    @BeforeEach
    void markWriteTransactionActive() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
        TransactionSynchronizationManager.clear();
    }

    @Test
    void invalidInputNeverCallsSaveOrRepositories() {
        assertThatThrownBy(() -> service.auditReviewSave(null, UUID.randomUUID(), Set.of(), saveReview))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getCode()).isEqualTo("VALIDATION_ERROR"));
        verifyNoInteractions(meetings, users, jobs, summaries, items, audits, saveReview);
    }

    @Test
    void requiresAnActiveTransactionBeforeAccessingRepositories() {
        TransactionSynchronizationManager.setActualTransactionActive(false);

        assertThatThrownBy(() -> service.auditReviewSave(
                UUID.randomUUID(), UUID.randomUUID(), Set.of(), saveReview))
                .isInstanceOf(IllegalTransactionStateException.class);

        verifyNoInteractions(meetings, users, jobs, summaries, items, audits, saveReview);
    }

    @Test
    void unchangedSummaryStillWritesSnapshotMarkerWithoutFieldDiffs() {
        UUID meetingId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(PRINCIPAL, null, List.of()));
        when(users.findByEmail(PRINCIPAL)).thenReturn(Optional.of(User.builder().id(UUID.randomUUID()).build()));
        when(jobs.findByIdForUpdate(jobId)).thenReturn(Optional.of(Job.builder().id(jobId).meetingId(meetingId).build()));
        when(summaries.findByProcessingJobId(jobId)).thenReturn(Optional.of(summary));
        when(summary.getId()).thenReturn(UUID.randomUUID());
        when(summary.getMeetingId()).thenReturn(meetingId);
        when(summary.getExecutiveSummary()).thenReturn("Same stored text");
        service.auditReviewSave(meetingId, jobId, Set.of(), saveReview);
        verify(saveReview).run();
        verify(audits, never()).saveAll(anyList());
        ArgumentCaptor<MeetingAuditLog> marker = ArgumentCaptor.forClass(MeetingAuditLog.class);
        verify(audits).save(marker.capture());
        assertThat(marker.getValue().getMeetingId()).isEqualTo(meetingId);
        assertThat(marker.getValue().getJobId()).isEqualTo(jobId);
        assertThat(marker.getValue().getEventType()).isEqualTo("HUMAN_REVIEW_SAVE");
        assertThat(marker.getValue().getEntityType()).isEqualTo("REVIEW_SNAPSHOT");
        assertThat(marker.getValue().getFieldName()).isEqualTo("sha256");
        assertThat(marker.getValue().getNewValue()).matches("[0-9a-f]{64}");
    }

    @Test
    void reviewHistoryDoesNotExposeSnapshotMarkers() {
        UUID meetingId = UUID.randomUUID();
        MeetingAuditLog marker = new MeetingAuditLog();
        marker.setMeetingId(meetingId);
        marker.setEventType("HUMAN_REVIEW_SAVE");
        marker.setEntityType("REVIEW_SNAPSHOT");
        marker.setFieldName("sha256");
        MeetingAuditLog fieldChange = new MeetingAuditLog();
        fieldChange.setMeetingId(meetingId);
        fieldChange.setEventType("HUMAN_REVIEW_SAVE");
        fieldChange.setEntityType("SUMMARY");
        fieldChange.setFieldName("executiveSummary");
        when(audits.findByMeetingIdOrderByCreatedAtDescIdDesc(meetingId)).thenReturn(List.of(marker, fieldChange));

        var history = service.getReviewHistory(meetingId);

        assertThat(history).singleElement().satisfies(entry ->
                assertThat(entry.entityType()).isEqualTo("SUMMARY"));
    }

    @Test
    void transcriptOnlyReviewWritesTranscriptDiffAndSnapshotMarker() {
        UUID meetingId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID transcriptId = UUID.randomUUID();
        Transcript transcript = new Transcript();
        transcript.setId(transcriptId);
        transcript.setMeetingId(meetingId);
        transcript.setProcessingJobId(jobId);
        transcript.setTextContent("Original transcript");
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(PRINCIPAL, null, List.of()));
        when(users.findByEmail(PRINCIPAL)).thenReturn(Optional.of(User.builder().id(UUID.randomUUID()).build()));
        when(jobs.findByIdForUpdate(jobId))
                .thenReturn(Optional.of(Job.builder().id(jobId).meetingId(meetingId).build()));
        when(summaries.findByProcessingJobId(jobId)).thenReturn(Optional.of(summary));
        when(summary.getId()).thenReturn(UUID.randomUUID());
        when(summary.getMeetingId()).thenReturn(meetingId);
        when(summary.getExecutiveSummary()).thenReturn("Same stored text");
        when(entityManager.find(Transcript.class, transcriptId)).thenReturn(transcript);

        service.auditReviewSave(meetingId, jobId, Set.of(), Set.of(transcriptId), Set.of(), Set.of(),
                () -> transcript.setTextContent("Corrected transcript"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MeetingAuditLog>> diffRows = ArgumentCaptor.forClass(List.class);
        verify(audits).saveAll(diffRows.capture());
        assertThat(diffRows.getValue()).singleElement().satisfies(row -> {
            assertThat(row.getEntityType()).isEqualTo("TRANSCRIPT");
            assertThat(row.getFieldName()).isEqualTo("textContent");
            assertThat(row.getOldValue()).isEqualTo("Original transcript");
            assertThat(row.getNewValue()).isEqualTo("Corrected transcript");
        });
        verify(audits).save(org.mockito.ArgumentMatchers.argThat(marker ->
                "REVIEW_SNAPSHOT".equals(marker.getEntityType())
                        && "sha256".equals(marker.getFieldName())
                        && marker.getNewValue() != null));
    }
}
