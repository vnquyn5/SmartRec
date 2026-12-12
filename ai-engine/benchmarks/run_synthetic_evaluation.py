"""Run the deterministic mock A/B fixture; this command cannot call a model."""

from __future__ import annotations

import argparse
import json
from pathlib import Path

from app.schemas.meeting_summary import SCHEMA_VERSION
from app.services.meeting_summary_prompt import PROMPT_VERSION
from benchmarks.evaluation_report import build_report, write_report
from benchmarks.evaluation_runner import EvaluationArm, run_ab_evaluation
from benchmarks.mock_adapters import FixedOutputMockAdapter


def _summary(summary: str, ref: str, actions: list[dict]) -> str:
    return json.dumps({
        "schema_version": SCHEMA_VERSION,
        "executive_summary": summary,
        "executive_summary_refs": [ref],
        "key_points": [],
        "decisions": [],
        "action_items": actions,
        "open_issues": [],
        "next_steps": [],
        "conflicts": [],
    }, ensure_ascii=False)


def build_mock_arms() -> list[EvaluationArm]:
    local_config = "mock-local-config.synthetic-1"
    gemini_config = "mock-gemini-config.synthetic-1"
    local = FixedOutputMockAdapter(
        "LOCAL", "mock-qwen-fixture", local_config,
        {
            "SYN-LLM-001": _summary(
                "Minh will prepare the deployment checklist.", "S1", [{
                    "title": "Prepare deployment checklist", "assignee": "Minh",
                    "deadline": "2026-12-15", "deadline_raw": None, "source_refs": ["S1"],
                }],
            ),
            "SYN-LLM-002": _summary(
                "Lan will review the accessibility findings.", "S1", [],
            ),
        },
    )
    gemini = FixedOutputMockAdapter(
        "GEMINI", "mock-gemini-fixture", gemini_config,
        {
            "SYN-LLM-001": _summary(
                "Minh will prepare a deployment checklist.", "S1", [{
                    "title": "Prepare deployment checklists", "assignee": "Minh",
                    "deadline": "2026-12-15", "deadline_raw": None, "source_refs": ["S1"],
                }],
            ),
        },
        {"SYN-LLM-002": ("PROVIDER_FAILURE", "SYNTHETIC_TIMEOUT")},
    )
    return [
        EvaluationArm("LOCAL", local.model_identifier, None, local_config, local),
        EvaluationArm("GEMINI", gemini.model_identifier, None, gemini_config, gemini),
    ]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--manifest",
        type=Path,
        default=Path(__file__).resolve().parents[1] / "tests/fixtures/evaluation/synthetic_dataset_manifest.json",
        help="Synthetic-only manifest path (no real-provider mode exists).",
    )
    parser.add_argument("--output-dir", type=Path, required=True,
                        help="Explicit directory for MOCK JSON/Markdown reports.")
    args = parser.parse_args()
    run = run_ab_evaluation(
        args.manifest,
        build_mock_arms(),
        prompt_identifier="meeting-summary",
        prompt_version=PROMPT_VERSION,
    )
    json_path, markdown_path = write_report(build_report(run), args.output_dir)
    print(json.dumps({"status": "MOCK_EVALUATION", "json_report": str(json_path),
                      "markdown_report": str(markdown_path)}, ensure_ascii=False))


if __name__ == "__main__":
    main()
