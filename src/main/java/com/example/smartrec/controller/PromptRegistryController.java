package com.example.smartrec.controller;

import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.example.smartrec.model.dto.PromptRegistryContracts.DraftRequest;
import com.example.smartrec.model.dto.PromptRegistryContracts.PromptVersionResponse;
import com.example.smartrec.model.dto.InternalLLMContracts.PromptTestRequest;
import com.example.smartrec.model.dto.InternalLLMContracts.PromptTestResponse;
import com.example.smartrec.model.dto.PromptRegistryContracts.PromptTestInput;
import com.example.smartrec.model.dto.PromptRegistryContracts.TestRequest;
import com.example.smartrec.service.LocalLLMAdapterClient;
import com.example.smartrec.service.PromptRegistryService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

/** Admin contract is intentionally denied by SecurityConfig until authority is defined. */
@RestController
@RequestMapping("/admin/prompts")
@RequiredArgsConstructor
public class PromptRegistryController {
    private final PromptRegistryService promptRegistryService;
    private final LocalLLMAdapterClient localLLMAdapterClient;

    @GetMapping
    public List<PromptVersionResponse> list() {
        return promptRegistryService.list();
    }

    @PostMapping("/drafts")
    @ResponseStatus(HttpStatus.CREATED)
    public PromptVersionResponse createDraft(@Valid @RequestBody DraftRequest request) {
        return promptRegistryService.createDraft(request);
    }

    @PutMapping("/{identifier}/versions/{version}")
    public PromptVersionResponse updateDraft(
            @PathVariable String identifier,
            @PathVariable String version,
            @Valid @RequestBody DraftRequest request) {
        return promptRegistryService.updateDraft(identifier, version, request);
    }

    @PostMapping("/{identifier}/versions/{version}/publish")
    public PromptVersionResponse publish(@PathVariable String identifier, @PathVariable String version) {
        return promptRegistryService.publish(identifier, version);
    }

    @PostMapping("/{identifier}/versions/{version}/activate")
    public PromptVersionResponse activate(@PathVariable String identifier, @PathVariable String version) {
        return promptRegistryService.activate(identifier, version);
    }

    @PostMapping("/{identifier}/versions/{version}/rollback")
    public PromptVersionResponse rollback(@PathVariable String identifier, @PathVariable String version) {
        return promptRegistryService.rollback(identifier, version);
    }

    @PostMapping("/{identifier}/versions/{version}/render")
    public Map<String, String> render(
            @PathVariable String identifier,
            @PathVariable String version,
            @RequestBody TestRequest request) {
        return Map.of("renderedPrompt", promptRegistryService.render(identifier, version, request.variables()));
    }

    @PostMapping("/{identifier}/versions/{version}/test")
    public PromptTestResponse test(
            @PathVariable String identifier,
            @PathVariable String version,
            @RequestBody PromptTestInput request) {
        PromptVersionResponse prompt = promptRegistryService.versionForTesting(identifier, version);
        return localLLMAdapterClient.testPrompt(new PromptTestRequest(
                prompt.promptVersion(), prompt.promptIdentifier(), prompt.promptContent(), prompt.variables(),
                prompt.outputSchemaVersion(), request.evidence(), request.modelOutput()));
    }
}
