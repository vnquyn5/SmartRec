package com.example.smartrec.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import com.example.smartrec.model.dto.ArtifactRegistrationRequest;
import com.example.smartrec.model.dto.ArtifactRegistrationResponse;
import com.example.smartrec.service.ArtifactRegistryService;

@ExtendWith(MockitoExtension.class)
class InternalArtifactRegistryControllerTest {
    @Mock private ArtifactRegistryService registryService;

    private InternalArtifactRegistryController controller;
    private final UUID executionId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        controller = new InternalArtifactRegistryController(registryService);
        ReflectionTestUtils.setField(controller, "configuredInternalToken", "worker-secret");
    }

    @Test
    void exactInternalTokenForwardsExecutionFencedRegistration() {
        ArtifactRegistrationResponse response = new ArtifactRegistrationResponse(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "smartrec-media",
                "key", "a".repeat(64), 10L, "application/json");
        ArtifactRegistrationRequest request = anyRequest();
        when(registryService.register(executionId, request)).thenReturn(response);

        var result = controller.register("worker-secret", executionId, request);

        assertEquals(HttpStatus.OK, result.getStatusCode());
        assertEquals(response, result.getBody());
        verify(registryService).register(executionId, request);
    }

    @Test
    void invalidOrMissingInternalTokenFailsClosed() {
        ArtifactRegistrationRequest request = anyRequest();

        var result = controller.register("wrong-secret", executionId, request);

        assertEquals(HttpStatus.UNAUTHORIZED, result.getStatusCode());
        verify(registryService, never()).register(any(), any());
    }

    private ArtifactRegistrationRequest anyRequest() {
        return new ArtifactRegistrationRequest(UUID.randomUUID(), UUID.randomUUID(),
                "ai-output-v1:" + "a".repeat(64), "OCR", "normalized-ocr", "paddleocr", "3.7.0",
                java.util.List.of("b".repeat(64)), "1", null, java.util.List.of(), "c".repeat(64),
                "smartrec-media", "key", 10L, "application/json");
    }
}
