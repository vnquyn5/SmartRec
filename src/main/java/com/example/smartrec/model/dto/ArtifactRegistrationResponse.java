package com.example.smartrec.model.dto;

import java.util.UUID;

public record ArtifactRegistrationResponse(
        UUID artifactId,
        UUID meetingId,
        UUID jobId,
        String bucket,
        String objectKey,
        String sha256,
        Long sizeBytes,
        String mimeType,
        RegistrationOutcome registrationOutcome) {

    public enum RegistrationOutcome {
        REGISTERED,
        IDEMPOTENT_REPLAY
    }
}
