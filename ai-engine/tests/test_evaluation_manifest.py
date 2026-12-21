import json
from pathlib import Path

import pytest
from pydantic import ValidationError

from benchmarks.evaluation_manifest import DatasetManifest, load_dataset_manifest


FIXTURE_DIR = Path(__file__).parent / "fixtures" / "evaluation"


def test_synthetic_manifest_and_local_references_load_without_network():
    manifest, samples = load_dataset_manifest(FIXTURE_DIR / "synthetic_dataset_manifest.json")

    assert manifest.dataset_id == "smartrec.synthetic.llm-evaluation"
    assert len(manifest.samples) == 2
    assert set(samples) == {"SYN-LLM-001", "SYN-LLM-002"}
    assert samples["SYN-LLM-001"]["input"]["allowed_source_refs"] == ["S1", "S2"]
    assert samples["SYN-LLM-001"]["ground_truth"]["action_items"][0]["assignee"] == "Minh"


def _base_manifest():
    return {
        "manifest_schema": "smartrec.evaluation.dataset.v1",
        "dataset_id": "fixture",
        "dataset_version": "1",
        "description": "synthetic",
        "samples": [{
            "sample_id": "s1",
            "input_type": "LLM_CONTEXT",
            "input_artifact": "input.json#s1",
            "ground_truth_artifact": "labels.json#s1",
            "source_provenance": "synthetic",
            "annotation_status": "SYNTHETIC_EXPECTED",
            "ground_truth_kinds": ["ACTION_ITEMS"],
            "data_usage_permission": "SYNTHETIC_FIXTURE",
            "external_provider_approved": False,
            "metrics": ["ACTION_ITEM_PRF"],
        }],
    }


def test_manifest_rejects_duplicate_ids_missing_ground_truth_and_bad_checksums():
    duplicate = _base_manifest()
    duplicate["samples"].append(dict(duplicate["samples"][0]))
    with pytest.raises(ValidationError, match="sample_id values must be unique"):
        DatasetManifest.model_validate(duplicate)

    missing_id = _base_manifest()
    del missing_id["samples"][0]["sample_id"]
    with pytest.raises(ValidationError, match="sample_id"):
        DatasetManifest.model_validate(missing_id)

    missing_ground_truth = _base_manifest()
    missing_ground_truth["samples"][0]["ground_truth_artifact"] = None
    with pytest.raises(ValidationError, match="ground_truth_artifact is required"):
        DatasetManifest.model_validate(missing_ground_truth)

    invalid_checksum = _base_manifest()
    invalid_checksum["samples"][0]["artifact_checksum"] = "sha256:not-a-checksum"
    with pytest.raises(ValidationError, match="artifact_checksum"):
        DatasetManifest.model_validate(invalid_checksum)


def test_manifest_rejects_metric_input_mismatch_and_undeclared_annotation():
    wrong_input = _base_manifest()
    wrong_input["samples"][0]["input_type"] = "OCR_TEXT"
    with pytest.raises(ValidationError, match="incompatible with input_type"):
        DatasetManifest.model_validate(wrong_input)

    no_annotation = _base_manifest()
    no_annotation["samples"][0]["annotation_status"] = "NONE"
    with pytest.raises(ValidationError, match="conflicts with declared ground truth"):
        DatasetManifest.model_validate(no_annotation)

    human_review_only = _base_manifest()
    human_review_only["samples"][0]["annotation_status"] = "HUMAN_REVIEWED"
    with pytest.raises(ValidationError, match="requires validated ground truth"):
        DatasetManifest.model_validate(human_review_only)

    unapproved_external = _base_manifest()
    unapproved_external["samples"][0]["external_provider_approved"] = True
    with pytest.raises(ValidationError, match="external provider approval requires"):
        DatasetManifest.model_validate(unapproved_external)


def test_manifest_resolver_rejects_path_traversal(tmp_path):
    (tmp_path / "manifest.json").write_text(json.dumps({
        **_base_manifest(),
        "samples": [{**_base_manifest()["samples"][0], "input_artifact": "../outside.json#s1"}],
    }))
    with pytest.raises(ValueError, match="stay inside"):
        load_dataset_manifest(tmp_path / "manifest.json")


def test_manifest_verifies_checksum_only_when_explicitly_supplied(tmp_path):
    (tmp_path / "input.json").write_text('{"samples":{"s1":{"text":"synthetic"}}}')
    (tmp_path / "labels.json").write_text('{"samples":{"s1":{"action_items":[]}}}')
    manifest = _base_manifest()
    manifest["samples"][0]["input_artifact"] = "input.json#s1"
    manifest["samples"][0]["ground_truth_artifact"] = "labels.json#s1"
    manifest["samples"][0]["artifact_checksum"] = "sha256:" + ("0" * 64)
    manifest_path = tmp_path / "manifest.json"
    manifest_path.write_text(json.dumps(manifest))
    with pytest.raises(ValueError, match="checksum mismatch"):
        load_dataset_manifest(manifest_path)
