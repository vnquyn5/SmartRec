package com.example.smartrec.model.dto;

import java.util.List;
import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/** Internal worker request. Owner identity is intentionally resolved from the Job. */
public record ArtifactRegistrationRequest(
        @NotNull UUID meetingId,
        @NotNull UUID jobId,
        @NotBlank @Pattern(regexp = "ai-output-v1:[0-9a-f]{64}") String idempotencyKey,
        @NotBlank @Pattern(regexp = "[A-Z_]{1,32}") String stage,
        @NotBlank @Pattern(regexp = "[a-z0-9][a-z0-9._-]{0,79}") String outputRole,
        @NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._/-]{0,119}") String model,
        @NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._/-]{0,79}") String modelVersion,
        @NotEmpty @Size(max = 32) List<@NotBlank @Pattern(regexp = "[0-9a-f]{64}") String> inputIdentities,
        @NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._-]{0,39}") String revision,
        @Pattern(regexp = "[0-9a-fA-F-]{36}") String outputIdentity,
        @NotNull @Size(max = 1) List<@NotNull UUID> parentArtifactIds,
        @NotBlank @Pattern(regexp = "[0-9a-f]{64}") String sha256,
        @NotBlank @Size(max = 100) String bucket,
        @NotBlank @Size(max = 1000) String objectKey,
        @NotNull @Positive @Max(MAX_ARTIFACT_SIZE_BYTES) Long sizeBytes,
        @NotBlank @Size(max = 100) String mimeType) {

    /** Reuses the existing 2 GiB upload limit for streamed artifact verification. */
    public static final long MAX_ARTIFACT_SIZE_BYTES = 2L * 1024 * 1024 * 1024;
}
