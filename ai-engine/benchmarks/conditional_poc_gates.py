"""Readiness checks for conditional ASR/LoRA work; never starts training."""

from __future__ import annotations

import math
from typing import Any


def _valid_rate(value: Any) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value) and 0 <= value <= 1


def evaluate_asr_adaptation_gate(evidence: dict[str, Any]) -> dict[str, Any]:
    """Return NOT_TRIGGERED/BLOCKED/READY_FOR_SEPARATE_APPROVAL from explicit evidence."""
    required = ("baseline_wer", "target_wer", "sample_count", "representative_dataset",
                "pretrained_optimization_evaluated", "data_use_approved")
    missing = [key for key in required if key not in evidence or evidence[key] is None]
    if missing:
        return {"status": "CONDITIONAL_NOT_TRIGGERED", "missing_evidence": missing,
                "training_started": False}
    if not _valid_rate(evidence["baseline_wer"]) or not _valid_rate(evidence["target_wer"]):
        return {"status": "BLOCKED", "reason": "INVALID_WER_OR_TARGET", "training_started": False}
    if type(evidence["sample_count"]) is not int or evidence["sample_count"] <= 0:
        return {"status": "BLOCKED", "reason": "NO_EVALUABLE_SAMPLES", "training_started": False}
    if evidence["data_use_approved"] is not True:
        return {"status": "BLOCKED", "reason": "DATA_USE_NOT_APPROVED", "training_started": False}
    if evidence["representative_dataset"] is not True:
        return {"status": "CONDITIONAL_NOT_TRIGGERED", "reason": "DATASET_NOT_REPRESENTATIVE",
                "training_started": False}
    if evidence["pretrained_optimization_evaluated"] is not True:
        return {"status": "CONDITIONAL_NOT_TRIGGERED", "reason": "PRETRAINED_OPTIMIZATION_NOT_EVALUATED",
                "training_started": False}
    if evidence["baseline_wer"] <= evidence["target_wer"]:
        return {"status": "CONDITIONAL_NOT_TRIGGERED", "reason": "BASELINE_MEETS_TARGET",
                "training_started": False}
    if evidence.get("training_approved") is not True:
        return {"status": "BLOCKED", "reason": "TRAINING_APPROVAL_REQUIRED", "training_started": False}
    return {"status": "ELIGIBLE_FOR_SEPARATE_POC", "training_started": False,
            "reason": "ELIGIBILITY_EVIDENCE_COMPLETE"}


def evaluate_lora_readiness_gate(evidence: dict[str, Any]) -> dict[str, Any]:
    required = ("ground_truth_count", "task_precision", "task_recall", "target_precision",
                "target_recall", "prompt_context_optimization_evaluated", "data_use_approved")
    missing = [key for key in required if key not in evidence or evidence[key] is None]
    if missing:
        return {"status": "CONDITIONAL_NOT_TRIGGERED", "missing_evidence": missing,
                "training_started": False}
    if type(evidence["ground_truth_count"]) is not int or evidence["ground_truth_count"] <= 0:
        return {"status": "BLOCKED", "reason": "GROUND_TRUTH_REQUIRED", "training_started": False}
    rates = ("task_precision", "task_recall", "target_precision", "target_recall")
    if any(not _valid_rate(evidence[key]) for key in rates):
        return {"status": "BLOCKED", "reason": "INVALID_TASK_METRICS_OR_TARGETS", "training_started": False}
    if evidence["data_use_approved"] is not True:
        return {"status": "BLOCKED", "reason": "DATA_USE_NOT_APPROVED", "training_started": False}
    if evidence["prompt_context_optimization_evaluated"] is not True:
        return {"status": "CONDITIONAL_NOT_TRIGGERED", "reason": "PROMPT_CONTEXT_OPTIMIZATION_NOT_EVALUATED",
                "training_started": False}
    quality_meets_target = (evidence["task_precision"] >= evidence["target_precision"]
                            and evidence["task_recall"] >= evidence["target_recall"])
    if quality_meets_target:
        return {"status": "CONDITIONAL_NOT_TRIGGERED", "reason": "BASELINE_MEETS_TARGET",
                "training_started": False}
    if evidence.get("training_approved") is not True:
        return {"status": "BLOCKED", "reason": "TRAINING_APPROVAL_REQUIRED", "training_started": False}
    return {"status": "ELIGIBLE_FOR_SEPARATE_POC", "training_started": False,
            "reason": "ELIGIBILITY_EVIDENCE_COMPLETE"}
