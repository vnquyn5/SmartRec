from benchmarks.conditional_poc_gates import (
    evaluate_asr_adaptation_gate,
    evaluate_lora_readiness_gate,
)


def test_asr_adaptation_remains_conditional_without_baseline_and_approval():
    assert evaluate_asr_adaptation_gate({}) == {
        "status": "CONDITIONAL_NOT_TRIGGERED",
        "missing_evidence": ["baseline_wer", "target_wer", "sample_count", "representative_dataset",
                             "pretrained_optimization_evaluated", "data_use_approved"],
        "training_started": False,
    }
    eligible = evaluate_asr_adaptation_gate({
        "baseline_wer": 0.4,
        "target_wer": 0.2,
        "sample_count": 50,
        "representative_dataset": True,
        "pretrained_optimization_evaluated": True,
        "data_use_approved": True,
        "training_approved": True,
    })
    assert eligible["status"] == "ELIGIBLE_FOR_SEPARATE_POC"
    assert eligible["training_started"] is False


def test_lora_gate_requires_ground_truth_permission_and_failed_baseline():
    missing = evaluate_lora_readiness_gate({})
    assert missing["status"] == "CONDITIONAL_NOT_TRIGGERED"
    assert "ground_truth_count" in missing["missing_evidence"]
    blocked = evaluate_lora_readiness_gate({
        "ground_truth_count": 30,
        "task_precision": 0.4,
        "task_recall": 0.4,
        "target_precision": 0.8,
        "target_recall": 0.8,
        "prompt_context_optimization_evaluated": True,
        "data_use_approved": False,
        "training_approved": True,
    })
    assert blocked["status"] == "BLOCKED"
    assert blocked["reason"] == "DATA_USE_NOT_APPROVED"
    assert blocked["training_started"] is False
