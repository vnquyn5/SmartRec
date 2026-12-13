"""Validate a bounded storage test plan without contacting any service."""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path
from urllib.parse import urlsplit


MAX_REQUESTS = 1_000
MAX_CONCURRENCY = 10
MAX_DURATION_SECONDS = 600
MAX_REQUEST_TIMEOUT_SECONDS = 30
MAX_SYNTHETIC_BYTES = 100 * 1024 * 1024

ALLOWED_ENVIRONMENTS = {"test", "staging"}
ALLOWED_SCENARIOS = {
    "concurrent_upload_download",
    "duplicate_upload",
    "storage_metadata_only",
    "soft_delete_restore",
    "worker_interruption_mock",
    "storage_unavailable_mock",
    "long_running_soak_mock",
    "dry_run_cleanup_mock",
}
REQUIRED_STOP_CONDITIONS = {
    "integrity_mismatch",
    "error_rate_exceeded",
    "target_scope_mismatch",
}
PRODUCTION_LABEL = re.compile(r"(^|[-_])prod(uction)?($|[-_])", re.IGNORECASE)
REQUIRED_KEYS = {
    "environment",
    "target_url",
    "target_scope_verified",
    "namespace",
    "synthetic_data_only",
    "max_requests",
    "max_concurrency",
    "max_duration_seconds",
    "request_timeout_seconds",
    "max_synthetic_bytes",
    "stop_conditions",
    "scenarios",
    "physical_delete_enabled",
    "automatic_cleanup_enabled",
}


def validate_plan(plan: object) -> list[str]:
    """Return validation errors; this function performs no I/O beyond parsing input."""
    if not isinstance(plan, dict):
        return ["plan must be a JSON object"]

    errors: list[str] = []
    missing = REQUIRED_KEYS - plan.keys()
    if missing:
        errors.append("missing required fields: " + ", ".join(sorted(missing)))
    extra = plan.keys() - REQUIRED_KEYS
    if extra:
        errors.append("unsupported fields: " + ", ".join(sorted(extra)))

    environment = plan.get("environment")
    if environment not in ALLOWED_ENVIRONMENTS:
        errors.append("environment must be explicitly set to test or staging")

    target_url = plan.get("target_url")
    try:
        parsed = urlsplit(target_url) if isinstance(target_url, str) else None
    except ValueError:
        parsed = None
    if parsed is None or parsed.scheme not in {"http", "https"} or not parsed.hostname:
        errors.append("target_url must be an explicit HTTP(S) URL")
    elif parsed.username or parsed.password or parsed.query or parsed.fragment:
        errors.append("target_url must not contain credentials, query parameters, or a fragment")
    elif any(PRODUCTION_LABEL.search(label) for label in parsed.hostname.split(".")):
        errors.append("production-like target hosts are rejected")

    if plan.get("target_scope_verified") is not True:
        errors.append("an explicit test-only target scope confirmation is required")

    namespace = plan.get("namespace")
    if not isinstance(namespace, str) or not re.fullmatch(r"wp05d-test-[a-z0-9-]{1,40}", namespace):
        errors.append("namespace must use the wp05d-test- prefix")

    if plan.get("synthetic_data_only") is not True:
        errors.append("only synthetic, non-sensitive data is allowed")

    for field, maximum in (
        ("max_requests", MAX_REQUESTS),
        ("max_concurrency", MAX_CONCURRENCY),
        ("max_duration_seconds", MAX_DURATION_SECONDS),
        ("request_timeout_seconds", MAX_REQUEST_TIMEOUT_SECONDS),
        ("max_synthetic_bytes", MAX_SYNTHETIC_BYTES),
    ):
        value = plan.get(field)
        if isinstance(value, bool) or not isinstance(value, int) or value < 1 or value > maximum:
            errors.append(f"{field} must be an integer between 1 and {maximum}")

    requests = plan.get("max_requests")
    concurrency = plan.get("max_concurrency")
    if isinstance(requests, int) and isinstance(concurrency, int) and concurrency > requests:
        errors.append("max_concurrency must not exceed max_requests")

    stop_conditions = plan.get("stop_conditions")
    if not isinstance(stop_conditions, list) or not REQUIRED_STOP_CONDITIONS.issubset(stop_conditions):
        errors.append("stop_conditions must include integrity, error-rate, and target-scope guards")

    scenarios = plan.get("scenarios")
    if (
        not isinstance(scenarios, list)
        or not scenarios
        or any(not isinstance(item, str) or item not in ALLOWED_SCENARIOS for item in scenarios)
    ):
        errors.append("scenarios must be a non-empty list of supported bounded scenarios")

    if plan.get("physical_delete_enabled") is not False:
        errors.append("physical deletion must remain disabled")
    if plan.get("automatic_cleanup_enabled") is not False:
        errors.append("automatic cleanup must remain disabled")

    return errors


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--plan", required=True, type=Path, help="JSON plan to validate")
    args = parser.parse_args(argv)

    try:
        plan = json.loads(args.plan.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        print(f"Invalid plan file: {type(exc).__name__}", file=sys.stderr)
        return 2

    errors = validate_plan(plan)
    if errors:
        for error in errors:
            print(f"BLOCKED: {error}", file=sys.stderr)
        return 1

    print("Plan valid. Validation only; no network, storage, database, or cleanup operation was run.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
