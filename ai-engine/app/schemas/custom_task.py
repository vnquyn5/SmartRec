"""Bounded, internal-only structured contracts for custom meeting reports."""

from typing import Literal
from uuid import UUID

from pydantic import Field, StrictStr, model_validator

from app.schemas.local_llm import ContractModel


class CustomEvidence(ContractModel):
    source_type: Literal["TRANSCRIPT", "SLIDE_OCR", "SUMMARY"] = Field(alias="sourceType")
    source_id: UUID = Field(alias="sourceId")
    speaker_id: UUID | None = Field(default=None, alias="speakerId")
    start_time_ms: int = Field(default=0, ge=0, alias="startTimeMs")
    end_time_ms: int = Field(default=0, ge=0, alias="endTimeMs")
    text: StrictStr = Field(min_length=1, max_length=12000)


class TemplateFieldCandidate(ContractModel):
    field_id: StrictStr = Field(alias="fieldId", min_length=1, max_length=160)
    label: StrictStr = Field(min_length=1, max_length=240)
    location: StrictStr = Field(min_length=1, max_length=240)
    field_type: Literal["PLACEHOLDER", "BLANK_PARAGRAPH", "BLANK_TABLE_CELL"] = Field(alias="fieldType")
    section: StrictStr = Field(default="", max_length=160)


class CustomTaskRequest(ContractModel):
    contract_version: Literal["smartrec.custom-task.v1"] = Field(alias="contractVersion")
    request_id: UUID = Field(alias="requestId")
    job_id: UUID = Field(alias="jobId")
    meeting_id: UUID = Field(alias="meetingId")
    task_type: Literal["CUSTOM_REPORT", "TEMPLATE_MAPPING"] = Field(alias="taskType")
    user_prompt: StrictStr = Field(alias="userPrompt", min_length=1, max_length=3000)
    evidence: list[CustomEvidence] = Field(min_length=1, max_length=80)
    template_fields: list[TemplateFieldCandidate] | None = Field(default=None, alias="templateFields", max_length=100)
    model_config_version: StrictStr | None = Field(default=None, alias="modelConfigVersion", max_length=80)
    model_identifier: StrictStr | None = Field(default=None, alias="modelIdentifier", max_length=120)

    @model_validator(mode="after")
    def validate_task_payload(self):
        if self.task_type == "TEMPLATE_MAPPING":
            if not self.template_fields:
                raise ValueError("templateFields are required for template mapping")
            identifiers = [item.field_id for item in self.template_fields]
            if len(set(identifiers)) != len(identifiers):
                raise ValueError("template field identifiers must be unique and nonblank")
        elif self.template_fields is not None:
            raise ValueError("templateFields are only accepted for template mapping")
        return self


class GroundedSection(ContractModel):
    heading: StrictStr = Field(min_length=1, max_length=160)
    content: StrictStr = Field(min_length=1, max_length=4000)
    source_refs: list[StrictStr] = Field(min_length=1, max_length=20, alias="sourceRefs")


class CustomReportResult(ContractModel):
    schema_version: Literal["smartrec.custom-report.v1"] = Field(alias="schemaVersion")
    sections: list[GroundedSection] = Field(min_length=1, max_length=20)
    missing_information: list[StrictStr] = Field(default_factory=list, max_length=30, alias="missingInformation")


class TemplateFieldMapping(ContractModel):
    field_id: StrictStr = Field(alias="fieldId", min_length=1, max_length=160)
    value: StrictStr | None = Field(default=None, max_length=2000)
    status: Literal["MAPPED", "MISSING", "AMBIGUOUS", "NEEDS_CONFIRMATION"]
    source_refs: list[StrictStr] = Field(default_factory=list, max_length=20, alias="sourceRefs")

    @model_validator(mode="after")
    def validate_value_provenance(self):
        if self.status == "MAPPED" and (not self.value or not self.source_refs):
            raise ValueError("mapped fields require a value and source references")
        if self.status == "MISSING" and (self.value is not None or self.source_refs):
            raise ValueError("missing fields cannot contain values or source references")
        return self


class TemplateMappingResult(ContractModel):
    schema_version: Literal["smartrec.template-mapping.v1"] = Field(alias="schemaVersion")
    mappings: list[TemplateFieldMapping] = Field(max_length=100)
    missing_information: list[StrictStr] = Field(default_factory=list, max_length=30, alias="missingInformation")

    @model_validator(mode="after")
    def validate_unique_fields(self):
        identifiers = [item.field_id for item in self.mappings]
        if len(set(identifiers)) != len(identifiers):
            raise ValueError("duplicate field mapping")
        return self


class CustomTaskResponse(ContractModel):
    contract_version: Literal["smartrec.custom-task.v1"] = Field(alias="contractVersion")
    request_id: UUID = Field(alias="requestId")
    job_id: UUID = Field(alias="jobId")
    meeting_id: UUID = Field(alias="meetingId")
    task_type: Literal["CUSTOM_REPORT", "TEMPLATE_MAPPING"] = Field(alias="taskType")
    provider: Literal["LOCAL"] = "LOCAL"
    model_identifier: StrictStr = Field(alias="modelIdentifier")
    model_config_version: StrictStr = Field(alias="modelConfigVersion")
    status: Literal["SUCCESS"] = "SUCCESS"
    result: dict
    token_metadata: dict = Field(alias="tokenMetadata")
    processing_time_ms: int = Field(alias="processingTimeMs", ge=0)
