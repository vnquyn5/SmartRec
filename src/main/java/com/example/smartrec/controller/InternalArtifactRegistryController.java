package com.example.smartrec.controller;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.smartrec.model.dto.ArtifactRegistrationRequest;
import com.example.smartrec.model.dto.ArtifactRegistrationResponse;
import com.example.smartrec.service.ArtifactRegistryService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

/** Internal worker publication only; this is not an Object Registry management API. */
@RestController
@RequestMapping("/internal/artifacts")
@RequiredArgsConstructor
public class InternalArtifactRegistryController {
    private final ArtifactRegistryService registryService;

    @Value("${smartrec.internal-token:}")
    private String configuredInternalToken;

    @PostMapping("/register")
    public ResponseEntity<ArtifactRegistrationResponse> register(
            @RequestHeader(value = "X-Internal-Token", required = false) String token,
            @RequestHeader(value = "X-Execution-Id", required = false) UUID executionId,
            @Valid @RequestBody ArtifactRegistrationRequest request) {
        if (token == null || token.isBlank() || configuredInternalToken == null || configuredInternalToken.isBlank()
                || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                        configuredInternalToken.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return ResponseEntity.ok(registryService.register(executionId, request));
    }
}
