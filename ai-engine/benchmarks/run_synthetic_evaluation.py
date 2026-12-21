"""Run the mock A/B fixture or an explicitly authorized Local-only fixture."""

from __future__ import annotations

import argparse
import json
from pathlib import Path

from app.core.config import settings
from app.schemas.meeting_summary import SCHEMA_VERSION
from app.services.meeting_summary_prompt import PROMPT_VERSION
from benchmarks.evaluation_preflight import check_local_synthetic_preflight
from benchmarks.evaluation_report import build_report, write_csv_report, write_report
from benchmarks.evaluation_runner import (
    EvaluationArm,
    run_ab_evaluation,
    run_local_synthetic_evaluation,
)
from benchmarks.local_llm_evaluation_adapter import (
    SUPPORTED_EVALUATION_MODELS,
    frozen_config_for_request,
    LocalLLMEvaluationAdapter,
)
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
    parser.add_argument("--mode", choices=("MOCK", "LOCAL_SYNTHETIC"), default="MOCK",
                        help="MOCK is the default; Local execution is limited to the pinned synthetic fixture.")
    parser.add_argument(
        "--manifest",
        type=Path,
        default=None,
        help="Explicit manifest path for LOCAL_SYNTHETIC mode; MOCK mode uses the repository fixture by default.",
    )
    parser.add_argument("--output-dir", type=Path, required=True,
                        help="Explicit output directory for JSON/Markdown/CSV reports.")
    parser.add_argument("--endpoint", help="Approved loopback endpoint; required for LOCAL_SYNTHETIC mode.")
    parser.add_argument("--model", choices=sorted(SUPPORTED_EVALUATION_MODELS),
                        help="Explicit Qwen model identifier for LOCAL_SYNTHETIC mode.")
    parser.add_argument("--model-config-version", help="Explicit frozen model configuration version.")
    parser.add_argument("--prompt-version", help="Explicit frozen Prompt Registry release.")
    parser.add_argument("--request-bound", type=int, help="Maximum request count for the pinned fixture.")
    parser.add_argument("--timeout-seconds", type=float, help="Bounded per-call timeout for Local execution.")
    parser.add_argument("--temperature", type=float, help="Explicit frozen inference temperature.")
    parser.add_argument("--max-tokens", type=int, help="Explicit frozen output-token bound.")
    parser.add_argument("--dry-run", action="store_true",
                        help="Check Local synthetic execution readiness without calling a provider.")
    args = parser.parse_args()

    default_manifest = Path(__file__).resolve().parents[1] / "tests/fixtures/evaluation/synthetic_dataset_manifest.json"
    if args.mode == "MOCK":
        run = run_ab_evaluation(
            args.manifest or default_manifest,
            build_mock_arms(),
            prompt_identifier="meeting-summary",
            prompt_version=PROMPT_VERSION,
        )
        report = build_report(run)
        json_path, markdown_path = write_report(report, args.output_dir)
        csv_path = write_csv_report(report, args.output_dir)
        print(json.dumps({
            "status": "MOCK_EVALUATION",
            "provider_invocations": run["provider_invocations"],
            "json_report": str(json_path),
            "markdown_report": str(markdown_path),
            "csv_report": str(csv_path),
        }, ensure_ascii=False))
        return

    required = {
        "--manifest": args.manifest,
        "--endpoint": args.endpoint,
        "--model": args.model,
        "--model-config-version": args.model_config_version,
        "--prompt-version": args.prompt_version,
        "--request-bound": args.request_bound,
        "--timeout-seconds": args.timeout_seconds,
        "--temperature": args.temperature,
        "--max-tokens": args.max_tokens,
    }
    missing = [name for name, value in required.items() if value is None]
    if missing:
        parser.error("LOCAL_SYNTHETIC mode requires: " + ", ".join(missing))

    frozen_config = frozen_config_for_request(
        model_identifier=args.model,
        prompt_identifier="meeting-summary",
        prompt_version=args.prompt_version,
        output_schema_version=SCHEMA_VERSION,
        prompt_template=None,
        prompt_variables=None,
        endpoint=args.endpoint,
        inference_parameters={"temperature": args.temperature, "max_tokens": args.max_tokens},
        timeout_seconds=args.timeout_seconds,
        connect_timeout_seconds=settings.local_llm_connect_timeout_seconds,
    )
    if frozen_config.model_config_version != args.model_config_version:
        parser.error("--model-config-version does not match the selected model identity")

    preflight = check_local_synthetic_preflight(
        args.manifest,
        execution_mode=args.mode,
        model_identifier=args.model,
        model_config_version=args.model_config_version,
        prompt_identifier="meeting-summary",
        prompt_version=args.prompt_version,
        prompt_schema_version=SCHEMA_VERSION,
        prompt_release_fingerprint=frozen_config.prompt_release_fingerprint,
        endpoint=args.endpoint,
        inference_parameters=frozen_config.inference_parameters,
        request_bound=args.request_bound,
        timeout_seconds=args.timeout_seconds,
        connect_timeout_seconds=frozen_config.connect_timeout_seconds,
        output_dir=args.output_dir,
    )
    if preflight.status != "READY":
        print(json.dumps({"status": "BLOCKED", "blockers": list(preflight.blockers)}, ensure_ascii=False))
        raise SystemExit(2)
    if args.dry_run:
        print(json.dumps({
            "status": "READY_FOR_LOCAL_SYNTHETIC_EXECUTION",
            "provider": "LOCAL",
            "dataset_id": preflight.dataset_id,
            "dataset_version": preflight.dataset_version,
            "sample_count": preflight.checked_sample_count,
            "provider_call": "NOT_RUN",
            "report_output_dir": str(args.output_dir),
        }, ensure_ascii=False))
        return

    adapter = LocalLLMEvaluationAdapter(frozen_config)
    arm = EvaluationArm(
        "LOCAL",
        frozen_config.model_identifier,
        None,
        frozen_config.model_config_version,
        adapter,
        frozen_config.inference_parameters,
    )
    run = run_local_synthetic_evaluation(
        args.manifest,
        arm,
        execution_mode=args.mode,
        prompt_identifier="meeting-summary",
        prompt_version=args.prompt_version,
        prompt_schema_version=SCHEMA_VERSION,
        request_bound=args.request_bound,
        timeout_seconds=args.timeout_seconds,
        output_dir=args.output_dir,
    )
    report = build_report(run)
    json_path, markdown_path = write_report(report, args.output_dir)
    csv_path = write_csv_report(report, args.output_dir)
    print(json.dumps({
        "status": run["report_status"],
        "run_id": run["run_id"],
        "provider_invocations": run["provider_invocations"],
        "paired_ab_comparison": run["paired_ab_comparison"],
        "json_report": str(json_path),
        "markdown_report": str(markdown_path),
        "csv_report": str(csv_path),
    }, ensure_ascii=False))


if __name__ == "__main__":
    main()
