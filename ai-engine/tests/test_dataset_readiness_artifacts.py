import json
from pathlib import Path


REPORTS = Path(__file__).parents[1] / "reports"


def test_poc_inventory_remains_metadata_only_and_ineligible():
    inventory = json.loads((REPORTS / "benchmark_candidate_inventory.json").read_text())

    candidates = inventory["candidates"]
    assert len(candidates) == inventory["candidate_file_count"] == 11
    assert len({item["candidate_id"] for item in candidates}) == len(candidates)
    assert sum(item["size_bytes"] for item in candidates) == inventory["media_bytes_total"]
    assert inventory["unique_meeting_count"] is None
    assert inventory["requirement"] == {
        "eligible_meeting_video_count": 50,
        "eligible_count": 0,
        "gap": 50,
    }
    assert all(item["candidate_status"] == "CANDIDATE_UNVERIFIED" for item in candidates)
    assert all(item["benchmark_eligibility"] == "EXCLUDED" for item in candidates)
    assert all(item["internal_benchmark_approval"] == "UNKNOWN" for item in candidates)
    assert all(item["external_provider_approval"] == "UNKNOWN" for item in candidates)
    assert all(item["training_approval"] == "UNKNOWN" for item in candidates)
    assert all(item["ground_truth_status"] == "GROUND_TRUTH_PENDING" for item in candidates)
    assert all(item["media_checksum_status"] == "NOT_COMPUTED_UNAPPROVED" for item in candidates)


def test_annotation_template_contains_no_labels_or_approval():
    template = json.loads((REPORTS / "templates/evaluation_ground_truth_template.json").read_text())

    assert template["sample_id"] is None
    assert template["annotation_status"] == "NONE"
    assert template["ground_truth_kinds"] == []
    assert set(template["approvals"].values()) - {None} == {"UNKNOWN"}
    assert template["transcript"]["reference_text"] is None
    assert template["speaker_annotations"]["segments"] == []
    assert template["ocr_annotations"]["frames"] == []
    assert all(value is None for value in template["summary_review"]["ratings"].values())
    assert template["action_items"] == []
