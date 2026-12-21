package com.example.smartrec.controller;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.smartrec.model.dto.ArtifactRegistrationRequest;
import com.example.smartrec.model.dto.ArtifactRegistrationResponse;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.service.ArtifactRegistryService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

/** Internal worker publication only; this is not an Object Registry management API. */
@RestController
@RequestMapping("/internal/artifacts")
@RequiredArgsConstructor
public class InternalArtifactRegistryController {
    private static final Logger log = LoggerFactory.getLogger(InternalArtifactRegistryController.class);
    private final ArtifactRegistryService registryService;

    @Value("${smartrec.internal-token:}")
    private String configuredInternalToken;

    @PostMapping("/register")
    public ResponseEntity<ArtifactRegistrationResponse> register(
            @RequestHeader(value = "X-Internal-Token", required = false) String token,
            @RequestHeader(value = "X-Execution-Id", required = false) UUID executionId,
            @Valid @RequestBody ArtifactRegistrationRequest request) {
        long startedNanos = System.nanoTime();
        if (token == null || token.isBlank() || configuredInternalToken == null || configuredInternalToken.isBlank()
                || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                        configuredInternalToken.getBytes(StandardCharsets.UTF_8))) {
            log.warn("artifact_registration_backend_outcome outcome=rejected reason=invalid_internal_auth");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        try {
            ArtifactRegistrationResponse response = registryService.register(executionId, request);
            long durationMs = (System.nanoTime() - startedNanos) / 1_000_000;
            log.info("artifact_registration_backend_outcome outcome={} jobId={} meetingId={} artifactId={} durationMs={}",
                    response.registrationOutcome(), response.jobId(), response.meetingId(),
                    response.artifactId(), durationMs);
            return ResponseEntity.ok(response);
        } catch (BusinessException exception) {
            long durationMs = (System.nanoTime() - startedNanos) / 1_000_000;
            log.warn("artifact_registration_backend_outcome outcome=rejected jobId={} meetingId={} code={} durationMs={}",
                    request.jobId(), request.meetingId(), exception.getCode(), durationMs);
            throw exception;
        } catch (RuntimeException exception) {
            long durationMs = (System.nanoTime() - startedNanos) / 1_000_000;
            log.error("artifact_registration_backend_outcome outcome=unknown jobId={} meetingId={} errorType={} durationMs={}",
                    request.jobId(), request.meetingId(), exception.getClass().getSimpleName(), durationMs);
            throw exception;
        }
    }
}
