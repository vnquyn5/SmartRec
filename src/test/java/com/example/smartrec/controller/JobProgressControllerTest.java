package com.example.smartrec.controller;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.JobSnapshotDTO;
import com.example.smartrec.service.JobProgressAccessService;
import com.example.smartrec.service.JobProgressService;
import java.security.Principal;

class JobProgressControllerTest {
    private final JobProgressService progressService = mock(JobProgressService.class);
    private final JobProgressAccessService accessService = mock(JobProgressAccessService.class);
    private final JobProgressController controller =
            new JobProgressController(progressService, accessService);

    @Test
    void snapshotChecksCurrentUserMeetingAccessBeforeReturningProgress() {
        UUID jobId = UUID.randomUUID();
        Principal principal = () -> "owner@example.test";
        JobSnapshotDTO snapshot = new JobSnapshotDTO();
        when(progressService.getSnapshot(jobId)).thenReturn(snapshot);

        assertSame(snapshot, controller.getSnapshot(jobId, principal).getBody());

        verify(accessService).assertCanReadJob(jobId, principal.getName());
        verify(progressService).getSnapshot(jobId);
    }

    @Test
    void deniedMeetingAccessNeverReadsJobSnapshot() {
        UUID jobId = UUID.randomUUID();
        Principal principal = () -> "owner@example.test";
        doThrow(new BusinessException(org.springframework.http.HttpStatus.FORBIDDEN,
                "MEETING_ACCESS_DENIED", "Meeting management access denied"))
                .when(accessService).assertCanReadJob(jobId, principal.getName());

        assertThrows(BusinessException.class, () -> controller.getSnapshot(jobId, principal));

        verify(accessService).assertCanReadJob(jobId, principal.getName());
        verifyNoInteractions(progressService);
    }
}
