package com.example.smartrec.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.InternalLLMContracts.TemplateFieldCandidate;
import com.fasterxml.jackson.databind.ObjectMapper;

class SmartExporterMappingContractTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<TemplateFieldCandidate> fields = List.of(
            new TemplateFieldCandidate("field-1", "Meeting title", "paragraph 1", "BLANK_PARAGRAPH", "Overview"));

    @Test
    void acceptsOnlyGroundedMappingForEveryKnownField() throws Exception {
        var result = mapper.readTree("""
                {"schemaVersion":"smartrec.template-mapping.v1","mappings":[
                  {"fieldId":"field-1","value":"Quarterly review","status":"MAPPED","sourceRefs":["S1"]}
                ],"missingInformation":[]}
                """);

        var mappings = SmartExporterServiceImpl.validateMappingResult(result, fields, Set.of("S1"));

        assertThat(mappings).hasSize(1);
        assertThat(mappings.get(0).fieldId()).isEqualTo("field-1");
        assertThat(mappings.get(0).value()).isEqualTo("Quarterly review");
    }

    @Test
    void rejectsUnknownDuplicateUnreferencedAndInvalidStatusMappings() throws Exception {
        var unknownField = mapper.readTree("""
                {"schemaVersion":"smartrec.template-mapping.v1","mappings":[
                  {"fieldId":"other","value":"x","status":"MAPPED","sourceRefs":["S1"]}
                ]}
                """);
        var duplicateField = mapper.readTree("""
                {"schemaVersion":"smartrec.template-mapping.v1","mappings":[
                  {"fieldId":"field-1","value":"x","status":"MAPPED","sourceRefs":["S1"]},
                  {"fieldId":"field-1","value":"y","status":"MAPPED","sourceRefs":["S1"]}
                ]}
                """);
        var unknownReference = mapper.readTree("""
                {"schemaVersion":"smartrec.template-mapping.v1","mappings":[
                  {"fieldId":"field-1","value":"x","status":"MAPPED","sourceRefs":["S2"]}
                ]}
                """);
        var inconsistentMissing = mapper.readTree("""
                {"schemaVersion":"smartrec.template-mapping.v1","mappings":[
                  {"fieldId":"field-1","value":"invented","status":"MISSING","sourceRefs":[]}
                ]}
                """);

        assertThatThrownBy(() -> SmartExporterServiceImpl.validateMappingResult(unknownField, fields, Set.of("S1")))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> SmartExporterServiceImpl.validateMappingResult(duplicateField, fields, Set.of("S1")))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> SmartExporterServiceImpl.validateMappingResult(unknownReference, fields, Set.of("S1")))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> SmartExporterServiceImpl.validateMappingResult(inconsistentMissing, fields, Set.of("S1")))
                .isInstanceOf(BusinessException.class);
    }
}
