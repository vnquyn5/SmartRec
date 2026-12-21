package com.example.smartrec.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.smartrec.entity.PromptRegistryEntry;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.PromptRegistryContracts.DraftRequest;
import com.example.smartrec.model.dto.PromptRegistryContracts.PromptVersionResponse;
import com.example.smartrec.repository.PromptRegistryRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

/** Persistence lifecycle for immutable prompt releases in the existing BE registry table. */
@Service
@RequiredArgsConstructor
public class PromptRegistryService {
    public static final String SUMMARY_SCHEMA_VERSION = "smartrec.ai.meeting-summary.v1";
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z0-9][a-z0-9._-]{0,159}");
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,79}");
    private static final String BASELINE_PROMPT_VERSION = "smartrec.enterprise-summary-prompt.v6";

    private final PromptRegistryRepository repository;
    private final ObjectMapper objectMapper;

    @Transactional(readOnly = true)
    public List<PromptVersionResponse> list() {
        return repository.findAllByOrderByPromptIdentifierAscCreatedAtDesc().stream()
                .map(this::toResponse)
                .toList();
    }

    @Transactional
    public PromptVersionResponse createDraft(DraftRequest request) {
        validateDraft(request);
        if (repository.existsByPromptIdentifierAndPromptVersion(
                request.promptIdentifier(), request.promptVersion())) {
            throw conflict("PROMPT_VERSION_EXISTS", "Prompt identifier/version already exists");
        }
        PromptRegistryEntry entry = new PromptRegistryEntry();
        entry.setId(UUID.randomUUID());
        entry.setPromptIdentifier(request.promptIdentifier());
        entry.setPromptVersion(request.promptVersion());
        entry.setPromptContent(request.promptContent());
        entry.setVariablesJson(writeVariables(request.variables()));
        entry.setOutputSchemaVersion(request.outputSchemaVersion());
        entry.setLifecycleStatus("DRAFT");
        entry.setActive(false);
        entry.setCreatedAt(java.time.Instant.now());
        return toResponse(repository.save(entry));
    }

    @Transactional
    public PromptVersionResponse updateDraft(String identifier, String version, DraftRequest request) {
        PromptRegistryEntry entry = requireVersion(identifier, version);
        if (!"DRAFT".equals(entry.getLifecycleStatus())) {
            throw conflict("PUBLISHED_PROMPT_IMMUTABLE", "Published prompt versions cannot be edited");
        }
        if (request == null) {
            throw badRequest("PROMPT_DRAFT_INVALID", "Prompt draft request is required");
        }
        DraftRequest normalized = new DraftRequest(
                identifier, version, request.promptContent(), request.variables(), request.outputSchemaVersion());
        validateDraft(normalized);
        entry.setPromptContent(normalized.promptContent());
        entry.setVariablesJson(writeVariables(normalized.variables()));
        entry.setOutputSchemaVersion(normalized.outputSchemaVersion());
        return toResponse(repository.save(entry));
    }

    @Transactional
    public PromptVersionResponse publish(String identifier, String version) {
        PromptRegistryEntry entry = requireVersion(identifier, version);
        if ("PUBLISHED".equals(entry.getLifecycleStatus())) {
            return toResponse(entry);
        }
        validateStoredDraft(entry);
        entry.setLifecycleStatus("PUBLISHED");
        entry.setPublishedAt(java.time.Instant.now());
        return toResponse(repository.save(entry));
    }

    @Transactional
    public PromptVersionResponse activate(String identifier, String version) {
        PromptRegistryEntry entry = requirePublished(identifier, version);
        validateStoredDraft(entry);
        if (entry.isActive()) {
            return toResponse(entry);
        }
        repository.clearActiveForIdentifier(identifier);
        entry.setActive(true);
        return toResponse(repository.save(entry));
    }

    /** Rollback changes the active pointer to a prior immutable published version. */
    @Transactional
    public PromptVersionResponse rollback(String identifier, String version) {
        return activate(identifier, version);
    }

    @Transactional(readOnly = true)
    public PromptVersionResponse active(String identifier) {
        return repository.findFirstByPromptIdentifierAndActiveTrue(identifier)
                .map(this::toResponse)
                .orElseThrow(() -> notFound("ACTIVE_PROMPT_NOT_FOUND", "No active prompt version exists"));
    }

    /**
     * Resolve the active immutable release for a new job, or the exact release already
     * pinned to a retry. An empty result means the AI Engine's code-backed baseline.
     */
    @Transactional(readOnly = true)
    public Optional<PromptVersionResponse> resolveForExecution(String pinnedVersion) {
        if (pinnedVersion == null || pinnedVersion.isBlank()) {
            return repository.findFirstByPromptIdentifierAndActiveTrue("meeting-summary")
                    .map(this::requirePublishedEntry)
                    .map(this::validatePublishedRelease)
                    .map(this::toResponse)
                    .map(this::requireRuntimeCompatible);
        }
        if (BASELINE_PROMPT_VERSION.equals(pinnedVersion)) {
            return Optional.empty();
        }
        PromptRegistryEntry entry = requirePublished("meeting-summary", pinnedVersion);
        validateStoredDraft(entry);
        return Optional.of(requireRuntimeCompatible(toResponse(entry)));
    }

    private PromptRegistryEntry validatePublishedRelease(PromptRegistryEntry entry) {
        validateStoredDraft(entry);
        return entry;
    }

    private PromptVersionResponse requireRuntimeCompatible(PromptVersionResponse release) {
        if (!SUMMARY_SCHEMA_VERSION.equals(release.outputSchemaVersion())
                || !Map.of("evidence_blocks", "array").equals(release.variables())) {
            throw conflict("PROMPT_RUNTIME_CONTRACT_UNSUPPORTED",
                    "Published meeting summary prompt does not match the supported runtime contract");
        }
        return release;
    }

    /** Render-only validation. Inference output validation remains in the AI Engine's Pydantic path. */
    @Transactional(readOnly = true)
    public String render(String identifier, String version, Map<String, Object> values) {
        PromptRegistryEntry entry = requireVersion(identifier, version);
        return renderTemplate(entry.getPromptContent(), readVariables(entry.getVariablesJson()), values);
    }

    @Transactional(readOnly = true)
    public PromptVersionResponse versionForTesting(String identifier, String version) {
        PromptRegistryEntry entry = requireVersion(identifier, version);
        validateStoredDraft(entry);
        return toResponse(entry);
    }

    private PromptRegistryEntry requireVersion(String identifier, String version) {
        return repository.findByPromptIdentifierAndPromptVersion(identifier, version)
                .orElseThrow(() -> notFound("PROMPT_VERSION_NOT_FOUND", "Prompt version was not found"));
    }

    private PromptRegistryEntry requirePublished(String identifier, String version) {
        PromptRegistryEntry entry = requireVersion(identifier, version);
        if (!"PUBLISHED".equals(entry.getLifecycleStatus())) {
            throw conflict("PROMPT_VERSION_NOT_PUBLISHED", "Only a published prompt can be activated");
        }
        return entry;
    }

    private PromptRegistryEntry requirePublishedEntry(PromptRegistryEntry entry) {
        if (!"PUBLISHED".equals(entry.getLifecycleStatus())) {
            throw conflict("ACTIVE_PROMPT_NOT_PUBLISHED", "Active prompt version is not published");
        }
        return entry;
    }

    private void validateDraft(DraftRequest request) {
        if (request == null || request.promptIdentifier() == null
                || !IDENTIFIER.matcher(request.promptIdentifier()).matches()) {
            throw badRequest("PROMPT_IDENTIFIER_INVALID", "Prompt identifier is invalid");
        }
        if (request.promptVersion() == null || !VERSION.matcher(request.promptVersion()).matches()) {
            throw badRequest("PROMPT_VERSION_INVALID", "Prompt version is invalid");
        }
        if (request.promptContent() == null || request.promptContent().isBlank()
                || request.promptContent().length() > 100_000) {
            throw badRequest("PROMPT_CONTENT_INVALID", "Prompt content must be nonempty and at most 100 KB");
        }
        if (!SUMMARY_SCHEMA_VERSION.equals(request.outputSchemaVersion())) {
            throw badRequest("PROMPT_SCHEMA_INCOMPATIBLE", "Unsupported meeting summary schema version");
        }
        if (request.variables() == null || request.variables().isEmpty()) {
            throw badRequest("PROMPT_VARIABLES_INVALID", "At least one variable manifest is required");
        }
        for (var variable : request.variables().entrySet()) {
            if (variable.getKey() == null || !variable.getKey().matches("[A-Za-z][A-Za-z0-9_]{0,63}")
                    || !List.of("string", "number", "boolean", "object", "array").contains(variable.getValue())) {
                throw badRequest("PROMPT_VARIABLES_INVALID", "Variable names or types are invalid");
            }
        }
        extractPlaceholders(request.promptContent(), request.variables());
    }

    private void validateStoredDraft(PromptRegistryEntry entry) {
        validateDraft(new DraftRequest(
                entry.getPromptIdentifier(), entry.getPromptVersion(), entry.getPromptContent(),
                readVariables(entry.getVariablesJson()), entry.getOutputSchemaVersion()));
    }

    private String renderTemplate(
            String template, Map<String, String> manifest, Map<String, Object> values) {
        if (values == null || !values.keySet().equals(manifest.keySet())) {
            throw badRequest("PROMPT_VARIABLE_BINDING_INVALID", "Variable bindings must match the manifest");
        }
        String rendered = template;
        for (var variable : manifest.entrySet()) {
            Object value = values.get(variable.getKey());
            if (!matchesType(value, variable.getValue())) {
                throw badRequest("PROMPT_VARIABLE_TYPE_INVALID", variable.getKey());
            }
            String replacement = variable.getValue().equals("string")
                    ? (String) value : writeJson(value);
            rendered = rendered.replace("{{" + variable.getKey() + "}}", replacement);
        }
        if (rendered.contains("{{") || rendered.contains("}}")) {
            throw badRequest("PROMPT_VARIABLES_UNBOUND", "Prompt contains an unbound placeholder");
        }
        return rendered;
    }

    private boolean matchesType(Object value, String type) {
        return switch (type) {
            case "string" -> value instanceof String;
            case "number" -> value instanceof Number;
            case "boolean" -> value instanceof Boolean;
            case "object" -> value instanceof Map<?, ?>;
            case "array" -> value instanceof List<?>;
            default -> false;
        };
    }

    private List<String> extractPlaceholders(String content, Map<String, String> manifest) {
        Matcher matcher = Pattern.compile("\\{\\{([A-Za-z][A-Za-z0-9_]*)}}").matcher(content);
        List<String> names = new ArrayList<>();
        while (matcher.find()) {
            String name = matcher.group(1);
            if (!manifest.containsKey(name)) {
                throw badRequest("PROMPT_VARIABLES_UNKNOWN", name);
            }
            names.add(name);
        }
        for (String name : manifest.keySet()) {
            if (!names.contains(name)) {
                throw badRequest("PROMPT_VARIABLES_UNUSED", name);
            }
        }
        return names;
    }

    private String writeVariables(Map<String, String> variables) {
        return writeJson(variables);
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw badRequest("PROMPT_VARIABLES_INVALID", "Prompt variables could not be serialized");
        }
    }

    private Map<String, String> readVariables(String variablesJson) {
        if (variablesJson == null || variablesJson.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(variablesJson, new TypeReference<LinkedHashMap<String, String>>() {});
        } catch (Exception ex) {
            throw badRequest("PROMPT_VARIABLES_INVALID", "Stored prompt variable manifest is invalid");
        }
    }

    private PromptVersionResponse toResponse(PromptRegistryEntry entry) {
        return new PromptVersionResponse(
                entry.getId(), entry.getPromptIdentifier(), entry.getPromptVersion(), entry.getPromptContent(),
                readVariables(entry.getVariablesJson()), entry.getOutputSchemaVersion(), entry.getLifecycleStatus(),
                entry.isActive(), entry.getCreatedAt(), entry.getPublishedAt());
    }

    private BusinessException badRequest(String code, String message) {
        return new BusinessException(HttpStatus.BAD_REQUEST, code, message);
    }

    private BusinessException conflict(String code, String message) {
        return new BusinessException(HttpStatus.CONFLICT, code, message);
    }

    private BusinessException notFound(String code, String message) {
        return new BusinessException(HttpStatus.NOT_FOUND, code, message);
    }
}
