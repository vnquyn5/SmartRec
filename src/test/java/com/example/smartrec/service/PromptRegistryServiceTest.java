package com.example.smartrec.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.example.smartrec.entity.PromptRegistryEntry;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.PromptRegistryContracts.DraftRequest;
import com.example.smartrec.repository.PromptRegistryRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

@ExtendWith(MockitoExtension.class)
class PromptRegistryServiceTest {
    @Mock
    private PromptRegistryRepository repository;
    private PromptRegistryService service;

    @BeforeEach
    void setUp() {
        service = new PromptRegistryService(repository, new ObjectMapper());
    }

    @Test
    void publishedVersionIsImmutable() {
        PromptRegistryEntry entry = entry("PUBLISHED");
        when(repository.findByPromptIdentifierAndPromptVersion("meeting-summary", "v1"))
                .thenReturn(Optional.of(entry));

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.updateDraft("meeting-summary", "v1", request("Changed {{evidence}}")));

        assertEquals("PUBLISHED_PROMPT_IMMUTABLE", error.getCode());
        verify(repository, never()).save(any());
    }

    @Test
    void publishTransitionsDraftWithoutActivatingIt() {
        PromptRegistryEntry entry = entry("DRAFT");
        when(repository.findByPromptIdentifierAndPromptVersion("meeting-summary", "v1"))
                .thenReturn(Optional.of(entry));
        when(repository.save(entry)).thenReturn(entry);

        var published = service.publish("meeting-summary", "v1");

        assertEquals("PUBLISHED", published.lifecycleStatus());
        assertEquals(false, published.active());
        assertEquals(PromptRegistryService.SUMMARY_SCHEMA_VERSION, published.outputSchemaVersion());
    }

    @Test
    void rendererRequiresExactManifestBindingsAndTypes() {
        PromptRegistryEntry entry = entry("DRAFT");
        when(repository.findByPromptIdentifierAndPromptVersion("meeting-summary", "v1"))
                .thenReturn(Optional.of(entry));

        assertEquals("Evidence=verified", service.render("meeting-summary", "v1", Map.of("evidence", "verified")));
        BusinessException error = assertThrows(BusinessException.class,
                () -> service.render("meeting-summary", "v1", Map.of("evidence", 12)));
        assertEquals("PROMPT_VARIABLE_TYPE_INVALID", error.getCode());
    }

    @Test
    void executionResolverReturnsOnlyCompatiblePublishedRelease() {
        PromptRegistryEntry entry = entry("PUBLISHED");
        entry.setPromptContent("Evidence={{evidence_blocks}}");
        entry.setVariablesJson("{\"evidence_blocks\":\"array\"}");
        when(repository.findFirstByPromptIdentifierAndActiveTrue("meeting-summary"))
                .thenReturn(Optional.of(entry));

        var release = service.resolveForExecution(null).orElseThrow();

        assertEquals("v1", release.promptVersion());
        assertEquals("PUBLISHED", release.lifecycleStatus());
        verify(repository).findFirstByPromptIdentifierAndActiveTrue("meeting-summary");
    }

    @Test
    void executionResolverFailsClosedOnIncompatibleActiveRelease() {
        PromptRegistryEntry entry = entry("PUBLISHED");
        when(repository.findFirstByPromptIdentifierAndActiveTrue("meeting-summary"))
                .thenReturn(Optional.of(entry));

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.resolveForExecution(null));

        assertEquals("PROMPT_RUNTIME_CONTRACT_UNSUPPORTED", error.getCode());
    }

    @Test
    void rollbackReactivatesOnlyAnExistingPublishedVersion() {
        PromptRegistryEntry entry = entry("PUBLISHED");
        entry.setActive(false);
        when(repository.findByPromptIdentifierAndPromptVersion("meeting-summary", "v1"))
                .thenReturn(Optional.of(entry));
        when(repository.save(entry)).thenReturn(entry);

        var rolledBack = service.rollback("meeting-summary", "v1");

        assertEquals(true, rolledBack.active());
        verify(repository).clearActiveForIdentifier("meeting-summary");
        verify(repository).save(entry);
    }

    private PromptRegistryEntry entry(String status) {
        PromptRegistryEntry entry = new PromptRegistryEntry();
        entry.setId(UUID.randomUUID());
        entry.setPromptIdentifier("meeting-summary");
        entry.setPromptVersion("v1");
        entry.setPromptContent("Evidence={{evidence}}");
        entry.setVariablesJson("{\"evidence\":\"string\"}");
        entry.setOutputSchemaVersion(PromptRegistryService.SUMMARY_SCHEMA_VERSION);
        entry.setLifecycleStatus(status);
        entry.setCreatedAt(Instant.parse("2026-12-10T00:00:00Z"));
        return entry;
    }

    private DraftRequest request(String content) {
        return new DraftRequest("meeting-summary", "v1", content, Map.of("evidence", "string"),
                PromptRegistryService.SUMMARY_SCHEMA_VERSION);
    }
}
