"""Versioned internal contract for local LLM inference."""

from typing import Any, Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, StrictStr, model_validator

from app.schemas.meeting_summary import MeetingSummary


class ContractModel(BaseModel):
    model_config = ConfigDict(extra="forbid", populate_by_name=True)


class ContextEvidence(ContractModel):
    source_type: Literal["TRANSCRIPT", "SLIDE_OCR"] = Field(alias="sourceType")
    source_id: UUID = Field(alias="sourceId")
    speaker_id: UUID | None = Field(default=None, alias="speakerId")
    start_time_ms: int = Field(ge=0, alias="startTimeMs")
    end_time_ms: int = Field(ge=0, alias="endTimeMs")
    text: StrictStr = Field(min_length=1)

    @model_validator(mode="after")
    def validate_range(self):
        if self.end_time_ms < self.start_time_ms:
            raise ValueError("endTimeMs must not precede startTimeMs")
        if not self.text.strip():
            raise ValueError("evidence text must not be blank")
        return self

    @property
    def source_ref(self) -> str:
        return f"{self.source_type}:{self.source_id}"


class PrepareInferenceRequest(ContractModel):
    contract_version: Literal["smartrec.local-llm.v1"] = Field(alias="contractVersion")
    request_id: UUID = Field(alias="requestId")
    job_id: UUID = Field(alias="jobId")
    meeting_id: UUID = Field(alias="meetingId")
    task_type: Literal["MEETING_ANALYSIS"] = Field(alias="taskType")
    evidence: list[ContextEvidence] = Field(min_length=1)
    prompt_version: StrictStr | None = Field(default=None, alias="promptVersion")
    model_config_version: StrictStr | None = Field(default=None, alias="modelConfigVersion")
    model_identifier: StrictStr | None = Field(default=None, alias="modelIdentifier")
    prompt_identifier: StrictStr | None = Field(default=None, alias="promptIdentifier")
    prompt_template: StrictStr | None = Field(default=None, alias="promptTemplate")
    prompt_variables: dict[StrictStr, StrictStr] | None = Field(default=None, alias="promptVariables")
    prompt_schema_version: StrictStr | None = Field(default=None, alias="promptSchemaVersion")

    @model_validator(mode="after")
    def validate_prompt_release(self):
        release_fields = (
            self.prompt_identifier,
            self.prompt_template,
            self.prompt_variables,
            self.prompt_schema_version,
        )
        if any(value is not None for value in release_fields):
            if any(value is None for value in release_fields) or not self.prompt_version:
                raise ValueError("custom prompt release fields must be complete and versioned")
        return self


class PrepareInferenceResponse(ContractModel):
    contract_version: Literal["smartrec.local-llm.v1"] = Field(alias="contractVersion")
    request_id: UUID = Field(alias="requestId")
    job_id: UUID = Field(alias="jobId")
    meeting_id: UUID = Field(alias="meetingId")
    task_type: Literal["MEETING_ANALYSIS"] = Field(alias="taskType")
    system_prompt: StrictStr = Field(alias="systemPrompt")
    fallback_system_prompt: StrictStr = Field(alias="fallbackSystemPrompt")
    prompt: StrictStr
    allowed_source_refs: list[StrictStr] = Field(alias="allowedSourceRefs")
    schema_version: Literal["smartrec.ai.meeting-summary.v1"] = Field(alias="schemaVersion")
    prompt_version: StrictStr = Field(alias="promptVersion")
    model_config_version: StrictStr = Field(alias="modelConfigVersion")
    model_identifier: StrictStr | None = Field(alias="modelIdentifier")


class LocalInferenceRequest(ContractModel):
    contract_version: Literal["smartrec.local-llm.v1"] = Field(alias="contractVersion")
    request_id: UUID = Field(alias="requestId")
    job_id: UUID = Field(alias="jobId")
    meeting_id: UUID = Field(alias="meetingId")
    task_type: Literal["MEETING_ANALYSIS"] = Field(alias="taskType")
    system_prompt: StrictStr = Field(alias="systemPrompt", min_length=1)
    prompt: StrictStr = Field(min_length=1)
    allowed_source_refs: list[StrictStr] = Field(alias="allowedSourceRefs", min_length=1)
    evidence: list[ContextEvidence] = Field(min_length=1)
    temperature: float = Field(default=0.1, ge=0.0, le=2.0)
    max_tokens: int = Field(default=2048, alias="maxTokens", ge=1, le=8192)
    prompt_version: StrictStr | None = Field(default=None, alias="promptVersion")
    model_config_version: StrictStr | None = Field(default=None, alias="modelConfigVersion")
    model_identifier: StrictStr | None = Field(default=None, alias="modelIdentifier")


class ValidateInferenceRequest(ContractModel):
    contract_version: Literal["smartrec.local-llm.v1"] = Field(alias="contractVersion")
    request_id: UUID = Field(alias="requestId")
    job_id: UUID = Field(alias="jobId")
    meeting_id: UUID = Field(alias="meetingId")
    task_type: Literal["MEETING_ANALYSIS"] = Field(alias="taskType")
    raw_output: StrictStr = Field(alias="rawOutput", min_length=1)
    allowed_source_refs: list[StrictStr] = Field(alias="allowedSourceRefs", min_length=1)
    evidence: list[ContextEvidence] = Field(min_length=1)
    prompt_version: StrictStr | None = Field(default=None, alias="promptVersion")


class TokenMetadata(ContractModel):
    input_tokens: int | None = Field(default=None, alias="inputTokens", ge=0)
    output_tokens: int | None = Field(default=None, alias="outputTokens", ge=0)
    total_tokens: int | None = Field(default=None, alias="totalTokens", ge=0)
    source: Literal["ollama_metadata", "unavailable"] = "unavailable"


class LocalInferenceResponse(ContractModel):
    contract_version: Literal["smartrec.local-llm.v1"] = Field(alias="contractVersion")
    request_id: UUID = Field(alias="requestId")
    job_id: UUID = Field(alias="jobId")
    meeting_id: UUID = Field(alias="meetingId")
    task_type: Literal["MEETING_ANALYSIS"] = Field(alias="taskType")
    provider: Literal["LOCAL"] = "LOCAL"
    model_identifier: StrictStr = Field(alias="modelIdentifier")
    status: Literal["SUCCESS"] = "SUCCESS"
    result: MeetingSummary
    token_metadata: TokenMetadata = Field(alias="tokenMetadata")
    processing_time_ms: int = Field(alias="processingTimeMs", ge=0)
    prompt_version: StrictStr = Field(alias="promptVersion")
    model_config_version: StrictStr = Field(alias="modelConfigVersion")
    explainability: dict[str, Any] | None = None


class ValidatedInferenceResponse(ContractModel):
    contract_version: Literal["smartrec.local-llm.v1"] = Field(alias="contractVersion")
    request_id: UUID = Field(alias="requestId")
    job_id: UUID = Field(alias="jobId")
    meeting_id: UUID = Field(alias="meetingId")
    task_type: Literal["MEETING_ANALYSIS"] = Field(alias="taskType")
    result: MeetingSummary
    explainability: dict[str, Any] | None = None


class ModelConfigReloadRequest(ContractModel):
    configuration_version: StrictStr = Field(alias="configurationVersion", min_length=1, max_length=80)
    model_identifier: StrictStr = Field(alias="modelIdentifier", min_length=1, max_length=120)


class ModelConfigReloadResponse(ContractModel):
    status: Literal["reloaded"]
    configuration_version: StrictStr = Field(alias="configurationVersion")
    model_identifier: StrictStr = Field(alias="modelIdentifier")
    scope: Literal["process_local", "shared_redis"]


class PromptTestRequest(ContractModel):
    prompt_version: StrictStr | None = Field(default=None, alias="promptVersion")
    prompt_identifier: StrictStr | None = Field(default=None, alias="promptIdentifier")
    prompt_template: StrictStr | None = Field(default=None, alias="promptTemplate")
    prompt_variables: dict[StrictStr, StrictStr] | None = Field(default=None, alias="promptVariables")
    prompt_schema_version: StrictStr | None = Field(default=None, alias="promptSchemaVersion")
    evidence: list[ContextEvidence] = Field(min_length=1)
    model_output: StrictStr = Field(alias="modelOutput", min_length=1)

    @model_validator(mode="after")
    def validate_prompt_release(self):
        release_fields = (
            self.prompt_identifier,
            self.prompt_template,
            self.prompt_variables,
            self.prompt_schema_version,
        )
        if any(value is not None for value in release_fields):
            if any(value is None for value in release_fields) or not self.prompt_version:
                raise ValueError("custom prompt release fields must be complete and versioned")
        return self


class PromptTestResponse(ContractModel):
    prompt_identifier: StrictStr = Field(alias="promptIdentifier")
    prompt_version: StrictStr = Field(alias="promptVersion")
    schema_version: StrictStr = Field(alias="schemaVersion")
    rendered_prompt: StrictStr = Field(alias="renderedPrompt")
    valid: bool
    failure_code: StrictStr | None = Field(alias="failureCode")
    result: MeetingSummary | None
