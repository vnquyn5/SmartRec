package com.example.smartrec.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.example.smartrec.entity.ActionItem;
import com.example.smartrec.entity.Job;
import com.example.smartrec.entity.Meeting;
import com.example.smartrec.entity.Summary;
import com.example.smartrec.entity.Transcript;
import com.example.smartrec.enums.JobStatus;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.MeetingReviewSaveRequest;
import com.example.smartrec.repository.ActionItemRepository;
import com.example.smartrec.repository.SummaryRepository;
import com.example.smartrec.repository.TranscriptRepository;
import com.example.smartrec.service.impl.MeetingReviewServiceImpl;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

@ExtendWith(MockitoExtension.class)
class MeetingReviewServiceImplTest {
    private static final UUID MEETING_ID = UUID.randomUUID();
    private static final UUID JOB_ID = UUID.randomUUID();
    private static final UUID ITEM_ID = UUID.randomUUID();
    private static final UUID REMOVED_ID = UUID.randomUUID();
    private static final UUID TRANSCRIPT_ID = UUID.randomUUID();

    @Mock private MeetingAuditLogService auditService;
    @Mock private SummaryRepository summaries;
    @Mock private ActionItemRepository actionItems;
    @Mock private TranscriptRepository transcripts;
    @Mock private EntityManager entityManager;
    @InjectMocks private MeetingReviewServiceImpl service;

    @Test
    void persistsCorrectionsAndHumanTasksWithoutInventingEvidence() {
        Summary summary = new Summary();
        summary.setMeetingId(MEETING_ID);
        summary.setProcessingJobId(JOB_ID);
        summary.setExecutiveSummary("AI summary");
        ActionItem existing = actionItem(ITEM_ID, "AI action");
        Transcript transcript = new Transcript();
        transcript.setId(TRANSCRIPT_ID);
        transcript.setMeetingId(MEETING_ID);
        transcript.setProcessingJobId(JOB_ID);
        transcript.setTextContent("Original AI words");
        transcript.setStartTimeMs(100L);
        transcript.setEndTimeMs(300L);
        transcript.setAttributionStatus("ATTRIBUTED");

        Meeting meeting = new Meeting();
        meeting.setId(MEETING_ID);
        meeting.setActive_job_id(JOB_ID);
        Job job = Job.builder().id(JOB_ID).meetingId(MEETING_ID).status(JobStatus.COMPLETED).build();
        when(entityManager.find(Meeting.class, MEETING_ID)).thenReturn(meeting);
        when(entityManager.find(Job.class, JOB_ID)).thenReturn(job);
        when(summaries.findByProcessingJobId(JOB_ID)).thenReturn(Optional.of(summary));
        when(actionItems.findAllById(Set.of(ITEM_ID))).thenReturn(List.of(existing));
        when(transcripts.findAllById(Set.of(TRANSCRIPT_ID))).thenReturn(List.of(transcript));
        doAnswer(invocation -> {
            List<ActionItem> saved = invocation.getArgument(0);
            saved.forEach(item -> item.setId(UUID.randomUUID()));
            return saved;
        }).when(actionItems).saveAll(any());
        doAnswer(invocation -> {
            ((Runnable) invocation.getArgument(6)).run();
            return null;
        }).when(auditService).auditReviewSave(eq(MEETING_ID), eq(JOB_ID), anySet(), anySet(), anySet(), anySet(), any());

        MeetingReviewSaveRequest request = requestWithNewTaskAndTranscriptCorrection();
        service.saveReview(MEETING_ID, request);

        assertThat(summary.getExecutiveSummary()).isEqualTo("Reviewed summary");
        assertThat(existing.getTaskName()).isEqualTo("Reviewed action");
        assertThat(existing.getDueDate()).isEqualTo(Instant.parse("2026-12-11T00:00:00Z"));
        assertThat(transcript.getTextContent()).isEqualTo("Corrected words");
        assertThat(transcript.getStartTimeMs()).isEqualTo(100L);
        assertThat(transcript.getEndTimeMs()).isEqualTo(300L);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ActionItem>> createdCaptor = ArgumentCaptor.forClass(List.class);
        verify(actionItems).saveAll(createdCaptor.capture());
        ActionItem created = createdCaptor.getValue().get(0);
        assertThat(created.getId()).isNotNull();
        assertThat(created.getMeetingId()).isEqualTo(MEETING_ID);
        assertThat(created.getProcessingJobId()).isEqualTo(JOB_ID);
        assertThat(created.getTaskName()).isEqualTo("Human task");
        assertThat(created.getAssigneeName()).isEqualTo("Reviewer");
        assertThat(created.getStatus()).isEqualTo("OPEN");
        assertThat(created.isVerified()).isFalse();
        assertThat(created.getSourceTranscriptId()).isNull();
        assertThat(created.getSourceRefs()).isNull();
        assertThat(created.getAssigneeSpeakerId()).isNull();
        assertThat(created.getAssigneeUserId()).isNull();

        ArgumentCaptor<Set<UUID>> updatedIds = ArgumentCaptor.forClass(Set.class);
        ArgumentCaptor<Set<UUID>> transcriptIds = ArgumentCaptor.forClass(Set.class);
        ArgumentCaptor<Set<UUID>> createdIds = ArgumentCaptor.forClass(Set.class);
        ArgumentCaptor<Set<UUID>> removedIds = ArgumentCaptor.forClass(Set.class);
        verify(auditService).auditReviewSave(eq(MEETING_ID), eq(JOB_ID), updatedIds.capture(),
                transcriptIds.capture(), createdIds.capture(), removedIds.capture(), any());
        assertThat(updatedIds.getValue()).containsExactly(ITEM_ID);
        assertThat(transcriptIds.getValue()).containsExactly(TRANSCRIPT_ID);
        assertThat(createdIds.getValue()).containsExactly(created.getId());
        assertThat(removedIds.getValue()).containsExactly(REMOVED_ID);
        verify(entityManager).refresh(meeting, LockModeType.PESSIMISTIC_WRITE);
    }

    @Test
    void rejectsInvalidNewTaskBeforeOpeningAuditTransaction() {
        MeetingReviewSaveRequest request = requestWithNewTaskAndTranscriptCorrection();
        request.getNewActionItems().get(0).setTitle("  ");

        assertThrows(BusinessException.class, () -> service.saveReview(MEETING_ID, request));
        verifyNoInteractions(auditService, summaries, actionItems, transcripts, entityManager);
    }

    private MeetingReviewSaveRequest requestWithNewTaskAndTranscriptCorrection() {
        var factory = JsonNodeFactory.instance;
        MeetingReviewSaveRequest request = new MeetingReviewSaveRequest();
        request.setJobId(JOB_ID);
        var summary = new MeetingReviewSaveRequest.SummaryDraft();
        summary.setExecutiveSummary("Reviewed summary");
        request.setSummary(summary);

        var update = new MeetingReviewSaveRequest.TaskDraft();
        update.setId(ITEM_ID);
        update.setTitle("Reviewed action");
        update.setDueDate(factory.textNode("2026-12-11T07:00:00+07:00"));
        request.setActionItems(List.of(update));

        var created = new MeetingReviewSaveRequest.NewTaskDraft();
        created.setTitle("Human task");
        created.setAssigneeName(factory.textNode("Reviewer"));
        created.setDeadlineRaw(factory.textNode("next week"));
        request.setNewActionItems(List.of(created));
        request.setRemovedActionItemIds(List.of(REMOVED_ID));

        var correction = new MeetingReviewSaveRequest.TranscriptCorrection();
        correction.setId(TRANSCRIPT_ID);
        correction.setTextContent("Corrected words");
        request.setTranscriptCorrections(List.of(correction));
        return request;
    }

    private ActionItem actionItem(UUID id, String title) {
        ActionItem item = new ActionItem();
        item.setId(id);
        item.setMeetingId(MEETING_ID);
        item.setProcessingJobId(JOB_ID);
        item.setTaskName(title);
        item.setDueDate(Instant.parse("2026-12-01T00:00:00Z"));
        item.setStatus("OPEN");
        item.setVerified(false);
        return item;
    }
}
