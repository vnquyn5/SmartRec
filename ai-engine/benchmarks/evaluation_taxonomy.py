"""Evaluation error labels that separate observed symptoms from root causes."""

from __future__ import annotations

from dataclasses import asdict, dataclass
from typing import Any, Literal, Mapping


FailureCategory = Literal[
    "ASR_TRANSCRIPTION",
    "CODE_SWITCHING_OR_GLOSSARY",
    "SPEAKER_ATTRIBUTION",
    "OCR_DETECTION",
    "OCR_RECOGNITION",
    "MISSING_ACTION_ITEMS",
    "ASSIGNEE_OR_DEADLINE",
    "INVALID_JSON_OR_SCHEMA",
    "UNSUPPORTED_CLAIM",
    "MISSING_OR_INVALID_EVIDENCE",
    "CONTEXT_TRUNCATION",
    "PROMPT_MODEL_COMPATIBILITY",
    "RUNTIME_OR_API",
    "MISSING_TELEMETRY",
]

CauseStatus = Literal["OBSERVED", "SUSPECTED", "VERIFIED"]


@dataclass(frozen=True)
class ErrorObservation:
    sample_id: str
    category: FailureCategory
    observed_symptom: str
    evidence_references: tuple[str, ...] = ()
    suspected_cause: str | None = None
    verified_cause: str | None = None
    verification_method: str | None = None

    @property
    def cause_status(self) -> CauseStatus:
        if self.verified_cause and self.verification_method:
            return "VERIFIED"
        if self.suspected_cause:
            return "SUSPECTED"
        return "OBSERVED"

    def to_dict(self) -> dict:
        result = asdict(self)
        result["cause_status"] = self.cause_status
        # A partial root-cause claim is intentionally omitted from reports.
        if self.cause_status != "VERIFIED":
            result["verified_cause"] = None
            result["verification_method"] = None
        return result


_TOOL_FAILURE_MAP: dict[str, tuple[FailureCategory, str]] = {
    "INVALID_JSON": ("INVALID_JSON_OR_SCHEMA", "Model output was not valid JSON."),
    "SCHEMA_INVALID": ("INVALID_JSON_OR_SCHEMA", "Model output did not satisfy the output schema."),
    "UNKNOWN_SOURCE_REFERENCE": ("MISSING_OR_INVALID_EVIDENCE", "Output cited a reference outside the supplied allowlist."),
    "REAL_ADAPTERS_DISABLED": ("RUNTIME_OR_API", "A non-mock adapter was blocked by the WP-04 runner."),
    "SYNTHETIC_TIMEOUT": ("RUNTIME_OR_API", "The mock adapter returned its configured timeout fixture."),
    "ADAPTER_ERROR": ("RUNTIME_OR_API", "The injected adapter raised an unclassified error."),
    "SUMMARY_SCHEMA_VALIDATION": ("INVALID_JSON_OR_SCHEMA", "Output failed the existing SmartRec summary contract."),
}


def classify_runner_failure(sample_id: str, code: str) -> ErrorObservation | None:
    """Map only directly observed runner outcomes; do not infer upstream causes."""
    match = _TOOL_FAILURE_MAP.get(code)
    if not match:
        return None
    category, symptom = match
    return ErrorObservation(sample_id=sample_id, category=category, observed_symptom=symptom)


def classify_metric_observations(sample_id: str, metrics: Mapping[str, Mapping[str, Any]]) -> list[ErrorObservation]:
    """Create symptom labels from measured output mismatches, without causal inference."""
    observations: list[ErrorObservation] = []
    action = metrics.get("ACTION_ITEM_PRF", {})
    details = action.get("details", {}) if isinstance(action, Mapping) else {}
    missing = details.get("false_negative", 0)
    if isinstance(missing, int) and not isinstance(missing, bool) and missing > 0:
        observations.append(ErrorObservation(
            sample_id=sample_id,
            category="MISSING_ACTION_ITEMS",
            observed_symptom=f"{missing} reference Action Item(s) were not matched.",
        ))
    refs = metrics.get("EVIDENCE_REF_VALIDITY", {})
    ref_details = refs.get("details", {}) if isinstance(refs, Mapping) else {}
    invalid_refs = ref_details.get("invalid_references", [])
    if invalid_refs:
        observations.append(ErrorObservation(
            sample_id=sample_id,
            category="MISSING_OR_INVALID_EVIDENCE",
            observed_symptom=f"{len(invalid_refs)} evidence reference(s) were outside the allowlist.",
        ))
    return observations
