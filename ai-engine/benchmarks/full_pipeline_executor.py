"""Bounded SmartRec API benchmark client with mock-default execution gates.

The live application path is present for a future independently authorized
staging run. Current repository preflight has no trusted target/data approval
verifier, so REAL mode returns BLOCKED before credentials or transport are used.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import mimetypes
import re
import subprocess
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Literal, Mapping, Protocol
from urllib.parse import urlsplit
from uuid import uuid4

import requests

from benchmarks.evaluation_manifest import DatasetManifest, load_dataset_manifest
from benchmarks.evaluation_preflight import check_real_execution_preflight
from benchmarks.evaluation_report import (
    build_report,
    full_pipeline_result_to_run,
    write_csv_report,
    write_report,
)
from benchmarks.full_pipeline_results import (
    BackendStageEvidence,
    CreatedResource,
    FullPipelineResultArtifact,
    JobConfigurationEvidence,
    PipelineSampleResult,
    PersistedResultInventory,
    ProviderOutcomeEvidence,
    StageResult,
    ingest_full_pipeline_results,
)


MAX_SAMPLES = 50
MAX_TOTAL_REQUESTS = 5_000
MAX_RUN_DURATION_SECONDS = 3_600
MAX_REQUEST_TIMEOUT_SECONDS = 30
MAX_POLL_ATTEMPTS = 60
MAX_POLL_INTERVAL_SECONDS = 5
MAX_MEDIA_BYTES_PER_SAMPLE = 100 * 1024 * 1024
MAX_TOTAL_MEDIA_BYTES = 500 * 1024 * 1024
MAX_RESPONSE_BYTES = 2 * 1024 * 1024
TERMINAL_SUCCESS = {"COMPLETED"}
TERMINAL_FAILURE = {"FAILED", "DLQ"}
TERMINAL_CANCELLED = {"CANCELLED"}
PENDING_STATES = {
    "PENDING", "QUEUED", "RUNNING", "PROCESSING", "RETRYING",
    "PAUSE_REQUESTED", "PAUSED", "CANCEL_REQUESTED",
}
JOB_ID = re.compile(r"^[0-9a-fA-F-]{36}$")
SAFE_CODE = re.compile(r"^[A-Z0-9_]{1,80}$")
BACKEND_STAGES = {"FFMPEG", "WEBRTC", "PYANNOTE", "OUTPUT"}
BACKEND_STAGE_STATUSES = {
    "PENDING", "PROCESSING", "RETRYING", "PAUSED", "CANCELLED", "SUCCESS", "FAILED", "SKIPPED",
}


class ExecutionBlocked(RuntimeError):
    """Raised when the requested mode is not authorized by current contracts."""


class TransportFailure(RuntimeError):
    def __init__(self, code: str, *, ambiguous: bool):
        super().__init__(code)
        self.code = code
        self.ambiguous = ambiguous


@dataclass(frozen=True)
class ApiResponse:
    status_code: int
    body: Mapping[str, Any] = field(default_factory=dict)
    headers: Mapping[str, str] = field(default_factory=dict)


class ApplicationTransport(Protocol):
    is_mock: bool

    def request(
        self,
        method: str,
        path: str,
        *,
        headers: Mapping[str, str],
        json_body: Mapping[str, Any] | None,
        upload_path: Path | None,
        form_fields: Mapping[str, str] | None,
        timeout_seconds: float,
    ) -> ApiResponse: ...

    def upload_presigned_url(
        self,
        upload_url: str,
        upload_path: Path,
        *,
        content_type: str,
        timeout_seconds: float,
    ) -> ApiResponse: ...


class CredentialProvider(Protocol):
    is_mock: bool

    def login_credentials(self) -> Mapping[str, str]: ...


class RequestsApplicationTransport:
    """HTTP implementation: fixed origin, no environment proxy, no redirects."""

    is_mock = False

    def __init__(self, base_url: str, *, allowed_upload_origins: tuple[str, ...] = ()):
        parsed = _parse_base_url(base_url)
        if parsed is None:
            raise ValueError("backend base URL must be an explicit HTTP(S) origin ending in /api/v1")
        self.base_url = base_url.rstrip("/")
        self._origin = (parsed.scheme.lower(), parsed.hostname.lower(), parsed.port)
        self._allowed_upload_origins = set()
        for configured_origin in allowed_upload_origins:
            origin = _parse_https_origin(configured_origin)
            if origin is None:
                raise ValueError("upload origins must be explicit HTTPS origins")
            self._allowed_upload_origins.add(origin)
        self._session = requests.Session()
        self._session.trust_env = False
        self._session.proxies.clear()

    def request(
        self,
        method: str,
        path: str,
        *,
        headers: Mapping[str, str],
        json_body: Mapping[str, Any] | None,
        upload_path: Path | None,
        form_fields: Mapping[str, str] | None,
        timeout_seconds: float,
    ) -> ApiResponse:
        if not path.startswith("/") or ".." in path.split("/"):
            raise TransportFailure("API_PATH_INVALID", ambiguous=False)
        url = self.base_url + path
        parsed = urlsplit(url)
        origin = (parsed.scheme.lower(), (parsed.hostname or "").lower(), parsed.port)
        if origin != self._origin or parsed.query or parsed.fragment:
            raise TransportFailure("API_TARGET_ORIGIN_MISMATCH", ambiguous=False)

        handle = upload_path.open("rb") if upload_path is not None else None
        files = {"file": (upload_path.name, handle, "application/octet-stream")} if handle else None
        try:
            try:
                response = self._session.request(
                    method,
                    url,
                    headers=dict(headers),
                    json=json_body,
                    data=dict(form_fields) if form_fields else None,
                    files=files,
                    timeout=(min(5.0, timeout_seconds), timeout_seconds),
                    allow_redirects=False,
                    stream=True,
                )
            except requests.RequestException as exc:
                raise TransportFailure(
                    "HTTP_TRANSPORT_FAILED",
                    ambiguous=method.upper() not in {"GET", "HEAD", "OPTIONS"},
                ) from exc

            if 300 <= response.status_code < 400:
                response.close()
                raise TransportFailure(
                    "REDIRECT_REJECTED",
                    ambiguous=method.upper() not in {"GET", "HEAD", "OPTIONS"},
                )
            chunks: list[bytes] = []
            total = 0
            try:
                for chunk in response.iter_content(chunk_size=64 * 1024):
                    if not chunk:
                        continue
                    total += len(chunk)
                    if total > MAX_RESPONSE_BYTES:
                        raise TransportFailure(
                            "HTTP_RESPONSE_TOO_LARGE",
                            ambiguous=method.upper() not in {"GET", "HEAD", "OPTIONS"},
                        )
                    chunks.append(chunk)
                body_bytes = b"".join(chunks)
                if not body_bytes:
                    body: Mapping[str, Any] = {}
                else:
                    try:
                        parsed_body = json.loads(body_bytes)
                    except (UnicodeDecodeError, json.JSONDecodeError):
                        parsed_body = {}
                    body = parsed_body if isinstance(parsed_body, dict) else {}
                return ApiResponse(
                    response.status_code,
                    body,
                    {key.lower(): value for key, value in response.headers.items()},
                )
            finally:
                response.close()
        finally:
            if handle:
                handle.close()

    def upload_presigned_url(
        self,
        upload_url: str,
        upload_path: Path,
        *,
        content_type: str,
        timeout_seconds: float,
    ) -> ApiResponse:
        # A presigned URL is a credential. Keep it in memory only, and only
        # send it to a separately configured HTTPS origin without redirects.
        try:
            parsed = urlsplit(upload_url)
            origin = (parsed.scheme.lower(), (parsed.hostname or "").lower(), parsed.port)
        except (AttributeError, ValueError):
            raise TransportFailure("PRESIGNED_UPLOAD_URL_INVALID", ambiguous=False) from None
        if (parsed.scheme.lower() != "https" or not parsed.hostname
                or parsed.username or parsed.password or parsed.fragment
                or origin not in self._allowed_upload_origins):
            raise TransportFailure("PRESIGNED_UPLOAD_TARGET_NOT_ALLOWLISTED", ambiguous=False)

        try:
            with upload_path.open("rb") as handle:
                try:
                    response = self._session.request(
                        "PUT",
                        upload_url,
                        headers={"Content-Type": content_type},
                        data=handle,
                        timeout=(min(5.0, timeout_seconds), timeout_seconds),
                        allow_redirects=False,
                        stream=True,
                    )
                except requests.RequestException:
                    raise TransportFailure("PRESIGNED_UPLOAD_TRANSPORT_FAILED", ambiguous=True) from None
                if 300 <= response.status_code < 400:
                    response.close()
                    raise TransportFailure("PRESIGNED_UPLOAD_REDIRECT_REJECTED", ambiguous=True)
                if not 200 <= response.status_code < 300:
                    status = response.status_code
                    response.close()
                    raise TransportFailure(
                        f"PRESIGNED_UPLOAD_HTTP_{status}", ambiguous=status >= 500,
                    )
                total = 0
                try:
                    for chunk in response.iter_content(chunk_size=64 * 1024):
                        total += len(chunk)
                        if total > MAX_RESPONSE_BYTES:
                            raise TransportFailure("PRESIGNED_UPLOAD_RESPONSE_TOO_LARGE", ambiguous=True)
                    return ApiResponse(response.status_code, {})
                finally:
                    response.close()
        except OSError:
            raise TransportFailure("MEDIA_READ_FAILED", ambiguous=False) from None


@dataclass(frozen=True)
class ExecutorConfig:
    mode: Literal["DRY_RUN", "MOCK", "REAL"] = "DRY_RUN"
    backend_base_url: str | None = None
    provider: str = "LOCAL"
    provider_endpoint: str = ""
    model_identifier: str = ""
    model_config_version: str = ""
    prompt_identifier: str = ""
    prompt_version: str = ""
    prompt_release_fingerprint: str = ""
    max_samples: int = MAX_SAMPLES
    max_total_requests: int = MAX_TOTAL_REQUESTS
    max_run_duration_seconds: int = MAX_RUN_DURATION_SECONDS
    request_timeout_seconds: int = MAX_REQUEST_TIMEOUT_SECONDS
    max_poll_attempts: int = MAX_POLL_ATTEMPTS
    poll_interval_seconds: float = 1.0
    output_dir: Path | None = None

    def validate(self) -> None:
        for field_name, value, maximum in (
            ("max_samples", self.max_samples, MAX_SAMPLES),
            ("max_total_requests", self.max_total_requests, MAX_TOTAL_REQUESTS),
            ("max_run_duration_seconds", self.max_run_duration_seconds, MAX_RUN_DURATION_SECONDS),
            ("request_timeout_seconds", self.request_timeout_seconds, MAX_REQUEST_TIMEOUT_SECONDS),
            ("max_poll_attempts", self.max_poll_attempts, MAX_POLL_ATTEMPTS),
        ):
            if type(value) is not int or not 1 <= value <= maximum:
                raise ValueError(f"{field_name} must be an integer between 1 and {maximum}")
        if (isinstance(self.poll_interval_seconds, bool)
                or not isinstance(self.poll_interval_seconds, (float, int))
                or not 0 <= self.poll_interval_seconds <= MAX_POLL_INTERVAL_SECONDS):
            raise ValueError("poll_interval_seconds is outside the bounded range")
        if self.output_dir is not None:
            if not isinstance(self.output_dir, Path) or not self.output_dir.is_absolute():
                raise ValueError("output_dir must be an absolute Path")


@dataclass(frozen=True)
class ExecutionOutcome:
    status: str
    run_id: str
    blockers: tuple[str, ...] = ()
    transport_request_count: int = 0
    result_artifact_path: Path | None = None
    report_paths: tuple[Path, ...] = ()
    artifact: FullPipelineResultArtifact | None = None


def _parse_base_url(value: str | None):
    if not isinstance(value, str) or not value.strip():
        return None
    try:
        parsed = urlsplit(value)
    except ValueError:
        return None
    try:
        _ = parsed.port
    except ValueError:
        return None
    if (parsed.scheme not in {"https", "http"} or not parsed.hostname
            or parsed.username or parsed.password or parsed.query or parsed.fragment
            or not parsed.path.rstrip("/").endswith("/api/v1")):
        return None
    labels = parsed.hostname.lower().split(".")
    if any(label in {"prod", "production"} for label in labels):
        return None
    return parsed


def _parse_https_origin(value: str | None):
    if not isinstance(value, str) or not value.strip():
        return None
    try:
        parsed = urlsplit(value)
        port = parsed.port
    except ValueError:
        return None
    if (parsed.scheme.lower() != "https" or not parsed.hostname
            or parsed.username or parsed.password or parsed.path not in {"", "/"}
            or parsed.query or parsed.fragment):
        return None
    return parsed.scheme.lower(), parsed.hostname.lower(), port


def _source_metadata() -> tuple[str, bool | None]:
    root = Path(__file__).resolve().parents[2]
    try:
        revision = subprocess.check_output(
            ["git", "-C", str(root), "rev-parse", "HEAD"],
            text=True,
            stderr=subprocess.DEVNULL,
            timeout=2,
        ).strip()
        status = subprocess.check_output(
            ["git", "-C", str(root), "status", "--porcelain"],
            text=True,
            stderr=subprocess.DEVNULL,
            timeout=2,
        )
    except (OSError, subprocess.SubprocessError) as exc:
        raise ExecutionBlocked("SOURCE_REVISION_UNAVAILABLE") from exc
    if not re.fullmatch(r"[0-9a-f]{40,64}", revision):
        raise ExecutionBlocked("SOURCE_REVISION_INVALID")
    return revision, not status.strip()


def _fingerprint(value: Any) -> str:
    encoded = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)
    return "sha256:" + hashlib.sha256(encoded.encode("utf-8")).hexdigest()


def _safe_code(value: Any, fallback: str) -> str:
    text = str(value or "")
    return text if SAFE_CODE.fullmatch(text) else fallback


def _optional_contract_text(value: Any, maximum: int) -> str | None:
    if not isinstance(value, str) or len(value) > maximum or any(ord(char) < 32 for char in value):
        return None
    return value


def _result_contract_evidence(results: Mapping[str, Any]) -> dict[str, Any]:
    """Copy only bounded, non-payload provenance from the authorized results response."""
    raw_inventory = results.get("resultInventory")
    inventory = None
    if isinstance(raw_inventory, Mapping):
        transcripts = results.get("transcripts")
        action_items = results.get("actionItems")
        transcript_count = len(transcripts) if isinstance(transcripts, list) else None
        action_item_count = len(action_items) if isinstance(action_items, list) else None
        summary_present = isinstance(results.get("summary"), Mapping)
        if (raw_inventory.get("summaryPresent") is summary_present
                and raw_inventory.get("transcriptCount") == transcript_count
                and raw_inventory.get("actionItemCount") == action_item_count
                and transcript_count is not None and action_item_count is not None):
            inventory = PersistedResultInventory(
                summary_present=summary_present,
                transcript_count=transcript_count,
                action_item_count=action_item_count,
            )

    raw_pins = results.get("configurationPins")
    configuration = None
    if isinstance(raw_pins, Mapping):
        configuration = JobConfigurationEvidence(
            prompt_version=_optional_contract_text(raw_pins.get("promptVersion"), 120),
            model_config_version=_optional_contract_text(raw_pins.get("modelConfigVersion"), 100),
            model_identifier=_optional_contract_text(raw_pins.get("modelIdentifier"), 255),
        )

    backend_stages = []
    raw_stages = results.get("stageOutcomes")
    if isinstance(raw_stages, list):
        for item in raw_stages[:16]:
            if not isinstance(item, Mapping):
                continue
            stage = item.get("stage")
            status = item.get("status")
            if (not isinstance(stage, str) or stage not in BACKEND_STAGES
                    or not isinstance(status, str) or status not in BACKEND_STAGE_STATUSES):
                continue
            retry_count = item.get("retryCount")
            if not isinstance(retry_count, int) or isinstance(retry_count, bool) or retry_count < 0:
                retry_count = None
            backend_stages.append(BackendStageEvidence(
                stage=stage,
                status=status,
                retry_count=retry_count,
                error_code=_safe_code(item.get("errorCode"), "") or None,
                started_at=_optional_contract_text(item.get("startedAt"), 64),
                completed_at=_optional_contract_text(item.get("completedAt"), 64),
            ))

    provider_outcomes = []
    raw_providers = results.get("providerOutcomes")
    if isinstance(raw_providers, list):
        for item in raw_providers[:100]:
            if not isinstance(item, Mapping):
                continue
            raw_provider = item.get("provider")
            provider = raw_provider if isinstance(raw_provider, str) and raw_provider in {"LOCAL", "GEMINI"} else None
            raw_status = item.get("status")
            status = raw_status if isinstance(raw_status, str) and raw_status in {"success", "failed"} else None
            fallback_used = item.get("fallbackUsed")
            if not isinstance(fallback_used, bool):
                fallback_used = None
            provider_outcomes.append(ProviderOutcomeEvidence(
                task_type=_optional_contract_text(item.get("taskType"), 100),
                provider=provider,
                model_name=_optional_contract_text(item.get("modelName"), 255),
                model_version=_optional_contract_text(item.get("modelVersion"), 100),
                prompt_version=_optional_contract_text(item.get("promptVersion"), 120),
                model_config_version=_optional_contract_text(item.get("modelConfigVersion"), 100),
                status=status,
                error_code=_safe_code(item.get("errorCode"), "") or None,
                fallback_used=fallback_used,
            ))

    return {
        "persisted_result_inventory": inventory,
        "job_configuration": configuration,
        "backend_stage_outcomes": backend_stages,
        "provider_outcomes": provider_outcomes,
    }


def _uuid_or_none(value: Any) -> str | None:
    if not isinstance(value, str) or not JOB_ID.fullmatch(value):
        return None
    try:
        from uuid import UUID

        return str(UUID(value))
    except ValueError:
        return None


def _required_stages(input_type: str) -> list[str]:
    stages = [
        "MEDIA_PREPROCESSING", "ASR", "DIARIZATION", "CONTEXT_PREPARATION",
        "LLM", "STRUCTURED_VALIDATION", "ARTIFACT_PUBLICATION",
    ]
    if input_type == "VIDEO_MEDIA":
        stages.insert(4, "OCR")
    return stages


def _unknown_stages(input_type: str, code: str) -> list[StageResult]:
    return [StageResult(stage=stage, outcome="UNKNOWN", failure_code=code)
            for stage in _required_stages(input_type)]


def _blocked_sample(sample, input_data: Mapping[str, Any], code: str) -> PipelineSampleResult:
    return PipelineSampleResult(
        sample_id=sample.sample_id,
        input_fingerprint=_fingerprint(input_data),
        outcome="BLOCKED",
        failure_code=code,
        pipeline_version=None,
        stages=_unknown_stages(sample.input_type, code),
    )


class FullPipelineExecutor:
    """Execute the application's upload/process/read-results flow through injected transport."""

    def __init__(
        self,
        *,
        transport: ApplicationTransport | None = None,
        credential_provider: CredentialProvider | None = None,
        monotonic=time.monotonic,
        sleep=time.sleep,
    ):
        self.transport = transport
        self.credential_provider = credential_provider
        self._monotonic = monotonic
        self._sleep = sleep
        self._request_count = 0

    def run(self, manifest_path: str | Path, config: ExecutorConfig) -> ExecutionOutcome:
        config.validate()
        run_id = str(uuid4())
        if config.mode == "DRY_RUN":
            report_paths: tuple[Path, ...] = ()
            blockers = ("DRY_RUN_DOES_NOT_CONTACT_APPLICATION_OR_LOAD_MEDIA",)
            if config.output_dir is not None:
                try:
                    report_paths = self._write_preflight_report(run_id, config, "DRY_RUN_NO_NETWORK", blockers)
                except OSError:
                    blockers += ("PREFLIGHT_REPORT_WRITE_FAILED",)
            return ExecutionOutcome(
                status="DRY_RUN_NO_NETWORK",
                run_id=run_id,
                blockers=blockers,
                report_paths=report_paths,
            )
        if config.mode == "REAL":
            return self._blocked_real(manifest_path, config, run_id)
        if config.mode != "MOCK":
            return ExecutionOutcome("BLOCKED", run_id, ("EXECUTION_MODE_INVALID",))
        if self.transport is None or getattr(self.transport, "is_mock", False) is not True:
            return ExecutionOutcome("BLOCKED", run_id, ("MOCK_TRANSPORT_REQUIRED",))
        if (self.credential_provider is None
                or getattr(self.credential_provider, "is_mock", False) is not True):
            return ExecutionOutcome("BLOCKED", run_id, ("MOCK_CREDENTIAL_PROVIDER_REQUIRED",))
        if _parse_base_url(config.backend_base_url) is None:
            return ExecutionOutcome("BLOCKED", run_id, ("BACKEND_TARGET_INVALID",))
        if config.output_dir is None:
            return ExecutionOutcome("BLOCKED", run_id, ("EXPLICIT_OUTPUT_DIRECTORY_REQUIRED",))

        try:
            manifest_file = Path(manifest_path).resolve(strict=True)
            manifest = DatasetManifest.model_validate_json(manifest_file.read_text(encoding="utf-8"))
            if len(manifest.samples) > config.max_samples:
                raise ExecutionBlocked("SAMPLE_COUNT_EXCEEDS_BOUND")
            if any(sample.data_usage_permission != "SYNTHETIC_FIXTURE"
                   or sample.source_provenance != "SYNTHETIC_TEST_FIXTURE"
                   for sample in manifest.samples):
                raise ExecutionBlocked("MOCK_MODE_REQUIRES_SYNTHETIC_FIXTURE_DATA")
            manifest, loaded_samples = load_dataset_manifest(manifest_file)
            self._validate_synthetic_media(manifest_file, manifest, loaded_samples)
        except ExecutionBlocked as exc:
            return ExecutionOutcome("BLOCKED", run_id, (str(exc),))
        except Exception as exc:
            return ExecutionOutcome("BLOCKED", run_id, (f"DATASET_INVALID_{type(exc).__name__.upper()}",))

        self._request_count = 0
        started = self._monotonic()
        deadline = started + config.max_run_duration_seconds
        results: list[PipelineSampleResult] = []
        created_resources: list[CreatedResource] = []
        token: str | None = None
        stop_code: str | None = None

        try:
            token = self._login(config, deadline)
        except (TransportFailure, ApiFailure) as exc:
            stop_code = exc.code

        for sample_index, sample in enumerate(manifest.samples):
            sample_data = loaded_samples[sample.sample_id]
            if stop_code:
                results.append(_blocked_sample(sample, sample_data["input"], stop_code))
                continue
            try:
                result, resources = self._execute_sample(
                    config,
                    manifest_file.parent,
                    sample,
                    sample_data["input"],
                    token or "",
                    deadline,
                    created_resources,
                )
            except (TransportFailure, ApiFailure) as exc:
                code = exc.code
                if exc.ambiguous:
                    code = "AMBIGUOUS_MUTATION_OUTCOME"
                result = PipelineSampleResult(
                    sample_id=sample.sample_id,
                    input_fingerprint=_fingerprint(sample_data["input"]),
                    outcome="UNKNOWN" if code == "AMBIGUOUS_MUTATION_OUTCOME" else "FAILED",
                    failure_code=code,
                    pipeline_version=None,
                    stages=_unknown_stages(sample.input_type, code),
                )
                resources = []
            except ExecutionBlocked as exc:
                result = _blocked_sample(sample, sample_data["input"], str(exc))
                resources = []
            results.append(result)
            created_resources.extend(resources)
            if (sample_index < len(manifest.samples) - 1
                    and (self._request_count >= config.max_total_requests or self._monotonic() >= deadline)):
                stop_code = "RUN_REQUEST_OR_DURATION_BOUND_REACHED"

        try:
            source_revision, source_tree_clean = _source_metadata()
        except ExecutionBlocked as exc:
            return ExecutionOutcome("BLOCKED", run_id, (str(exc),), self._request_count)

        artifact = FullPipelineResultArtifact(
            result_schema="smartrec.evaluation.full-pipeline-result.v1",
            run_id=run_id,
            dataset_id=manifest.dataset_id,
            dataset_version=manifest.dataset_version,
            execution_mode="MOCK_FIXTURE",
            runtime_environment="TEST_FIXTURE",
            provider="UNKNOWN",
            model_identifier=None,
            model_version=None,
            model_weight_sha256=None,
            model_config_version=None,
            provenance_status="UNAVAILABLE",
            source_revision=source_revision,
            source_tree_clean=source_tree_clean,
            pipeline_version=None,
            model_config_fingerprint=None,
            prompt_identifier=None,
            prompt_version=None,
            prompt_release_fingerprint=None,
            schema_version=None,
            results=results,
            created_resources=created_resources,
        )
        try:
            result_path, report_paths = self._write_and_ingest(
                manifest_file, artifact, config.output_dir,
            )
        except (OSError, ValueError) as exc:
            return ExecutionOutcome(
                "MOCK_EXECUTION_REPORT_FAILED",
                run_id,
                (f"REPORT_WRITE_OR_INGEST_{type(exc).__name__.upper()}",),
                self._request_count,
                artifact=artifact,
            )
        return ExecutionOutcome(
            "MOCK_EXECUTION",
            run_id,
            ((stop_code,) if stop_code else ()),
            self._request_count,
            result_path,
            report_paths,
            artifact,
        )

    def _blocked_real(self, manifest_path: str | Path, config: ExecutorConfig, run_id: str) -> ExecutionOutcome:
        preflight = check_real_execution_preflight(
            manifest_path,
            execution_mode="REAL",
            provider=config.provider,
            model_identifier=config.model_identifier,
            model_config_version=config.model_config_version,
            prompt_identifier=config.prompt_identifier,
            prompt_version=config.prompt_version,
            prompt_release_fingerprint=config.prompt_release_fingerprint,
            endpoint=config.provider_endpoint,
            max_requests=config.max_samples,
            timeout_seconds=config.request_timeout_seconds,
            output_dir=config.output_dir if config.output_dir is not None else "",
        )
        blockers = list(preflight.blockers)
        if _parse_base_url(config.backend_base_url) is None:
            blockers.append("APPLICATION_TARGET_SYNTAX_INVALID")
        blockers.extend((
            "APPLICATION_TARGET_APPROVAL_UNVERIFIED",
            "FULL_PIPELINE_PROVIDER_AND_PROMPT_PINNING_UNAVAILABLE",
        ))
        report_paths: tuple[Path, ...] = ()
        try:
            report_paths = self._write_preflight_report(run_id, config, "BLOCKED", tuple(blockers))
        except OSError:
            blockers.append("PREFLIGHT_REPORT_WRITE_FAILED")
        return ExecutionOutcome(
            status="BLOCKED",
            run_id=run_id,
            blockers=tuple(dict.fromkeys(blockers)),
            transport_request_count=0,
            report_paths=report_paths,
        )

    @staticmethod
    def _write_preflight_report(run_id, config, status, blockers):
        if config.output_dir is None:
            return ()
        destination = config.output_dir.resolve(strict=False)
        destination.mkdir(parents=True, exist_ok=True)
        json_path = destination / f"full_pipeline_preflight_{run_id}.json"
        markdown_path = destination / f"full_pipeline_preflight_{run_id}.md"
        if json_path.exists() or markdown_path.exists():
            raise FileExistsError("preflight report already exists; choose a new output directory")
        payload = {
            "report_kind": "FULL_PIPELINE_PREFLIGHT",
            "run_id": run_id,
            "status": status,
            "execution_mode": config.mode,
            "media_loaded": False,
            "provider_calls": 0,
            "transport_request_count": 0,
            "blockers": list(blockers),
        }
        with json_path.open("x", encoding="utf-8", newline="") as handle:
            json.dump(payload, handle, ensure_ascii=False, indent=2, allow_nan=False)
            handle.write("\n")
        with markdown_path.open("x", encoding="utf-8", newline="") as handle:
            handle.write("# SmartRec Full-Pipeline Preflight\n\n")
            handle.write(f"**Status:** `{status}`\n\n")
            handle.write("No media was loaded and no provider or application endpoint was called.\n\n")
            handle.write("## Blockers\n\n")
            for blocker in blockers:
                handle.write(f"- `{blocker}`\n")
        return json_path, markdown_path

    @staticmethod
    def _validate_synthetic_media(manifest_path, manifest, loaded_samples) -> None:
        root = Path(manifest_path).parent
        total_bytes = 0
        for sample in manifest.samples:
            if sample.input_type not in {"AUDIO_MEDIA", "VIDEO_MEDIA"}:
                raise ExecutionBlocked("FULL_PIPELINE_MEDIA_SAMPLE_REQUIRED")
            input_data = loaded_samples[sample.sample_id]["input"]
            reference = input_data.get("media_artifact")
            checksum = input_data.get("media_sha256")
            if not isinstance(reference, str) or not reference:
                raise ExecutionBlocked("MEDIA_REFERENCE_MISSING")
            relative = Path(reference)
            if relative.is_absolute() or ".." in relative.parts:
                raise ExecutionBlocked("MEDIA_REFERENCE_OUTSIDE_DATASET")
            current = root
            for part in relative.parts:
                current = current / part
                if current.is_symlink():
                    raise ExecutionBlocked("MEDIA_SYMLINK_FORBIDDEN")
            media_path = current.resolve(strict=True)
            if root.resolve(strict=True) not in media_path.parents or not media_path.is_file():
                raise ExecutionBlocked("MEDIA_FILE_OUTSIDE_DATASET")
            size = media_path.stat().st_size
            if size < 1 or size > MAX_MEDIA_BYTES_PER_SAMPLE:
                raise ExecutionBlocked("MEDIA_SIZE_OUT_OF_BOUNDS")
            total_bytes += size
            if total_bytes > MAX_TOTAL_MEDIA_BYTES:
                raise ExecutionBlocked("DATASET_MEDIA_BYTES_EXCEED_BOUND")
            expected = checksum.removeprefix("sha256:") if isinstance(checksum, str) else ""
            digest = hashlib.sha256()
            with media_path.open("rb") as handle:
                for chunk in iter(lambda: handle.read(1024 * 1024), b""):
                    digest.update(chunk)
            if not re.fullmatch(r"[0-9a-f]{64}", expected) or digest.hexdigest() != expected:
                raise ExecutionBlocked("MEDIA_CHECKSUM_MISMATCH")

    def _api(
        self,
        config: ExecutorConfig,
        method: str,
        path: str,
        token: str,
        deadline: float,
        *,
        json_body: Mapping[str, Any] | None = None,
        upload_path: Path | None = None,
        form_fields: Mapping[str, str] | None = None,
        mutation: bool = False,
    ) -> ApiResponse:
        if self._monotonic() >= deadline:
            raise ExecutionBlocked("RUN_DURATION_BOUND_REACHED")
        if self._request_count >= config.max_total_requests:
            raise ExecutionBlocked("REQUEST_COUNT_BOUND_REACHED")
        remaining = deadline - self._monotonic()
        timeout = min(float(config.request_timeout_seconds), remaining)
        if timeout <= 0:
            raise ExecutionBlocked("RUN_DURATION_BOUND_REACHED")
        headers = {"Accept": "application/json"}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        self._request_count += 1
        try:
            response = self.transport.request(
                method,
                path,
                headers=headers,
                json_body=json_body,
                upload_path=upload_path,
                form_fields=form_fields,
                timeout_seconds=timeout,
            )
        except (TransportFailure, ApiFailure):
            raise
        except Exception:
            raise TransportFailure(
                "HTTP_TRANSPORT_FAILED",
                ambiguous=mutation and method.upper() not in {"GET", "HEAD", "OPTIONS"},
            ) from None
        if 300 <= response.status_code < 400:
            raise ApiFailure("REDIRECT_REJECTED", ambiguous=mutation)
        if not 200 <= response.status_code < 300:
            raise ApiFailure(
                f"HTTP_{response.status_code}",
                ambiguous=mutation and response.status_code >= 500,
            )
        if not isinstance(response.body, Mapping):
            raise ApiFailure("API_RESPONSE_SCHEMA_INVALID", ambiguous=mutation)
        return response

    def _login(self, config: ExecutorConfig, deadline: float) -> str:
        try:
            credentials = self.credential_provider.login_credentials()
        except Exception:
            raise ApiFailure("CREDENTIAL_PROVIDER_FAILED", ambiguous=False) from None
        if not isinstance(credentials, Mapping):
            raise ApiFailure("CREDENTIAL_PROVIDER_RESPONSE_INVALID", ambiguous=False)
        email = credentials.get("email")
        password = credentials.get("passWord")
        if not isinstance(email, str) or not email or not isinstance(password, str) or not password:
            raise ApiFailure("MOCK_LOGIN_CREDENTIALS_INVALID", ambiguous=False)
        response = self._api(
            config, "POST", "/api/auth/login", "", deadline,
            json_body={"email": email, "passWord": password},
        )
        token = response.body.get("accessToken")
        if not isinstance(token, str) or not token:
            raise ApiFailure("LOGIN_ACCESS_TOKEN_MISSING", ambiguous=False)
        return token

    def _execute_sample(
        self, config, manifest_root, sample, input_data, token, deadline, created_resources,
    ):
        media_reference = input_data.get("media_artifact")
        relative = Path(media_reference)
        media_path = (manifest_root / relative).resolve(strict=True)
        digest = input_data["media_sha256"].removeprefix("sha256:")
        file_name = re.sub(r"[^A-Za-z0-9._-]", "_", media_path.name)[:120] or f"{sample.sample_id}.media"
        file_size = media_path.stat().st_size

        duplicate = self._api(
            config, "POST", "/upload/check-duplicate", token, deadline,
            json_body={
                "fileName": file_name,
                "fileSize": file_size,
                "checksumSha256": digest,
            },
        ).body
        if duplicate.get("exists") is True:
            return self._skipped_duplicate(sample, input_data), []
        if duplicate.get("possibleDuplicate") is True or duplicate.get("requireFullChecksum") is True:
            raise ApiFailure("DUPLICATE_CHECK_UNRESOLVED", ambiguous=False)

        mime_type = mimetypes.guess_type(file_name)[0] or "application/octet-stream"
        try:
            pending_response = self._api(
                config, "POST", "/upload/presign", token, deadline,
                json_body={
                    "fileName": file_name,
                    "fileSize": file_size,
                    "mimeType": mime_type,
                    "title": f"Synthetic benchmark {sample.sample_id}",
                },
                mutation=True,
            )
        except (TransportFailure, ApiFailure) as exc:
            if exc.ambiguous:
                created_resources.append(CreatedResource(
                    sample_id=sample.sample_id,
                    resource_type="PENDING_UPLOAD",
                    resource_id=None,
                    state="OUTCOME_UNKNOWN",
                ))
            raise
        pending = pending_response.body
        object_key = pending.get("objectKey")
        upload_url = pending.get("uploadUrl")
        expires_in = pending.get("expiresIn")
        if (not isinstance(object_key, str) or not object_key or len(object_key) > 512
                or "://" in object_key or "\n" in object_key
                or not isinstance(upload_url, str) or not upload_url
                or type(expires_in) is not int or expires_in <= 0):
            created_resources.append(CreatedResource(
                sample_id=sample.sample_id,
                resource_type="PENDING_UPLOAD",
                resource_id=None,
                state="OUTCOME_UNKNOWN",
            ))
            raise ApiFailure("PENDING_UPLOAD_RESPONSE_INVALID", ambiguous=True)
        pending_resource = CreatedResource(
            sample_id=sample.sample_id,
            resource_type="PENDING_UPLOAD",
            resource_id=object_key,
            state="CREATED",
        )
        created_resources.append(pending_resource)

        if self._monotonic() >= deadline:
            pending_resource.state = "OUTCOME_UNKNOWN"
            raise ExecutionBlocked("RUN_DURATION_BOUND_REACHED")
        if self._request_count >= config.max_total_requests:
            pending_resource.state = "OUTCOME_UNKNOWN"
            raise ExecutionBlocked("REQUEST_COUNT_BOUND_REACHED")
        remaining = deadline - self._monotonic()
        timeout = min(float(config.request_timeout_seconds), remaining)
        if timeout <= 0:
            pending_resource.state = "OUTCOME_UNKNOWN"
            raise ExecutionBlocked("RUN_DURATION_BOUND_REACHED")
        self._request_count += 1
        try:
            uploaded = self.transport.upload_presigned_url(
                upload_url,
                media_path,
                content_type=mime_type,
                timeout_seconds=timeout,
            )
        except TransportFailure as exc:
            if exc.ambiguous:
                pending_resource.state = "OUTCOME_UNKNOWN"
            raise ApiFailure(exc.code, ambiguous=exc.ambiguous) from None
        except Exception:
            pending_resource.state = "OUTCOME_UNKNOWN"
            raise TransportFailure("PRESIGNED_UPLOAD_TRANSPORT_FAILED", ambiguous=True) from None
        if not 200 <= uploaded.status_code < 300:
            pending_resource.state = "OUTCOME_UNKNOWN" if uploaded.status_code >= 500 else "CREATED"
            raise ApiFailure(
                f"PRESIGNED_UPLOAD_HTTP_{uploaded.status_code}",
                ambiguous=uploaded.status_code >= 500,
            )

        complete_body = {
            "objectKey": object_key,
            "fileName": file_name,
            "fileSize": file_size,
            "mimeType": mime_type,
            "title": f"Synthetic benchmark {sample.sample_id}",
            "checksumSha256": digest,
        }
        try:
            completed = self._api(
                config, "POST", "/upload/complete", token, deadline,
                json_body=complete_body,
                mutation=True,
            ).body
        except (TransportFailure, ApiFailure) as exc:
            # The pending object key is already recorded for manual reconciliation.
            if exc.ambiguous:
                pending_resource.state = "OUTCOME_UNKNOWN"
            raise
        media_file_id = _uuid_or_none(completed.get("id"))
        meeting_id = _uuid_or_none(completed.get("meetingId"))
        if media_file_id is None or meeting_id is None:
            pending_resource.state = "OUTCOME_UNKNOWN"
            created_resources.extend((
                CreatedResource(sample_id=sample.sample_id, resource_type="MEDIA_FILE",
                                resource_id=None, state="OUTCOME_UNKNOWN"),
                CreatedResource(sample_id=sample.sample_id, resource_type="MEETING",
                                resource_id=None, state="OUTCOME_UNKNOWN"),
            ))
            raise ApiFailure("UPLOAD_COMPLETION_IDENTITY_MISSING", ambiguous=True)
        pending_resource.state = "CONFIRMED"
        confirmed_object_key = completed.get("object_key") or completed.get("objectKey")
        if (isinstance(confirmed_object_key, str) and confirmed_object_key
                and len(confirmed_object_key) <= 512 and "://" not in confirmed_object_key
                and "\n" not in confirmed_object_key):
            created_resources.append(CreatedResource(
                sample_id=sample.sample_id,
                resource_type="OBJECT",
                resource_id=confirmed_object_key,
                state="CREATED",
            ))
        else:
            created_resources.append(CreatedResource(
                sample_id=sample.sample_id,
                resource_type="OBJECT",
                resource_id=None,
                state="OUTCOME_UNKNOWN",
            ))
        created_resources.extend((
            CreatedResource(sample_id=sample.sample_id, resource_type="MEDIA_FILE",
                            resource_id=media_file_id, state="CREATED"),
            CreatedResource(sample_id=sample.sample_id, resource_type="MEETING",
                            resource_id=meeting_id, state="CREATED"),
        ))

        try:
            processing = self._api(
                config, "POST", f"/meetings/{meeting_id}/process", token, deadline,
                mutation=True,
            ).body
        except (TransportFailure, ApiFailure) as exc:
            if exc.ambiguous:
                created_resources.append(CreatedResource(
                    sample_id=sample.sample_id, resource_type="JOB", resource_id=None,
                    state="OUTCOME_UNKNOWN",
                ))
            raise
        job_id = _uuid_or_none(processing.get("id"))
        processing_meeting = _uuid_or_none(processing.get("meetingId"))
        if job_id is None or processing_meeting != meeting_id:
            created_resources.append(CreatedResource(
                sample_id=sample.sample_id, resource_type="JOB", resource_id=None,
                state="OUTCOME_UNKNOWN",
            ))
            raise ApiFailure("JOB_CREATION_IDENTITY_INVALID", ambiguous=True)
        created_resources.append(CreatedResource(
            sample_id=sample.sample_id, resource_type="JOB", resource_id=job_id, state="CREATED",
        ))

        observed_status = str(processing.get("status") or "UNKNOWN").upper()
        latest_job = processing
        for poll_number in range(config.max_poll_attempts):
            if observed_status in TERMINAL_SUCCESS | TERMINAL_FAILURE | TERMINAL_CANCELLED:
                break
            if observed_status not in PENDING_STATES and observed_status != "UNKNOWN":
                return self._sample_result(
                    sample, input_data, "UNKNOWN", "JOB_STATUS_UNRECOGNIZED",
                    meeting_id, media_file_id, job_id, observed_status,
                ), []
            if poll_number and config.poll_interval_seconds:
                remaining = deadline - self._monotonic()
                if remaining <= 0:
                    return self._sample_result(
                        sample, input_data, "TIMEOUT", "RUN_DURATION_BOUND_REACHED",
                        meeting_id, media_file_id, job_id, observed_status,
                    ), []
                self._sleep(min(config.poll_interval_seconds, remaining))
            job = self._api(
                config, "GET", f"/jobs/{job_id}", token, deadline,
            ).body
            if _uuid_or_none(job.get("id")) != job_id or _uuid_or_none(job.get("meetingId")) != meeting_id:
                return self._sample_result(
                    sample, input_data, "UNKNOWN", "JOB_MEETING_RELATIONSHIP_MISMATCH",
                    meeting_id, media_file_id, job_id, "UNKNOWN",
                ), []
            latest_job = job
            observed_status = str(job.get("status") or "UNKNOWN").upper()
            if observed_status == "UNKNOWN":
                return self._sample_result(
                    sample, input_data, "UNKNOWN", "JOB_STATUS_UNAVAILABLE",
                    meeting_id, media_file_id, job_id, observed_status,
                ), []

        if observed_status not in TERMINAL_SUCCESS | TERMINAL_FAILURE | TERMINAL_CANCELLED:
            return self._sample_result(
                sample, input_data, "TIMEOUT", "JOB_POLLING_LIMIT_REACHED",
                meeting_id, media_file_id, job_id, observed_status,
            ), []
        results = None
        try:
            results = self._api(
                config, "GET", f"/meetings/{meeting_id}/jobs/{job_id}/results", token, deadline,
            ).body
        except (TransportFailure, ApiFailure, ExecutionBlocked):
            # Preserve the already-observed terminal Job outcome if optional result evidence is unavailable.
            results = None

        components = []
        result_evidence = {}
        if results is not None and (
                _uuid_or_none(results.get("meetingId")) != meeting_id
                or _uuid_or_none(results.get("jobId")) != job_id):
            return self._sample_result(
                sample, input_data, "UNKNOWN", "RESULT_MEETING_JOB_RELATIONSHIP_MISMATCH",
                meeting_id, media_file_id, job_id, observed_status,
            ), []

        if results is not None:
            if isinstance(results.get("transcripts"), list):
                components.append("TRANSCRIPTS")
            if isinstance(results.get("summary"), Mapping):
                components.append("SUMMARY")
            if isinstance(results.get("actionItems"), list):
                components.append("ACTION_ITEMS")
            result_evidence = _result_contract_evidence(results)

        if observed_status in TERMINAL_FAILURE:
            return self._sample_result(
                sample, input_data, "FAILED",
                _safe_code(latest_job.get("errorCode"), "JOB_FAILED"),
                meeting_id, media_file_id, job_id, observed_status,
                components=components,
                llm_status=results.get("llmStatus") if results else None,
                llm_provider=results.get("llmProvider") if results else None,
                result_evidence=result_evidence,
            ), []
        if observed_status in TERMINAL_CANCELLED:
            return self._sample_result(
                sample, input_data, "CANCELLED", "JOB_CANCELLED",
                meeting_id, media_file_id, job_id, observed_status,
                components=components,
                llm_status=results.get("llmStatus") if results else None,
                llm_provider=results.get("llmProvider") if results else None,
                result_evidence=result_evidence,
            ), []
        if results is None:
            return self._sample_result(
                sample, input_data, "UNKNOWN", "RESULT_EVIDENCE_UNAVAILABLE",
                meeting_id, media_file_id, job_id, observed_status,
            ), []

        result_job_status = str(results.get("jobStatus") or "UNKNOWN").upper()
        if result_job_status != "COMPLETED":
            return self._sample_result(
                sample, input_data, "UNKNOWN", "RESULT_JOB_STATUS_NOT_COMPLETED",
                meeting_id, media_file_id, job_id, result_job_status,
                components=components,
                llm_status=results.get("llmStatus"),
                llm_provider=results.get("llmProvider"),
                result_evidence=result_evidence,
            ), []
        return self._sample_result(
            sample,
            input_data,
            "UNKNOWN",
            "AI_PIPELINE_STAGE_OUTCOMES_NOT_EXPOSED_BY_API",
            meeting_id,
            media_file_id,
            job_id,
            observed_status,
            components=components,
            llm_status=results.get("llmStatus"),
            llm_provider=results.get("llmProvider"),
            result_evidence=result_evidence,
        ), []

    @staticmethod
    def _skipped_duplicate(sample, input_data):
        stages = [StageResult(stage=stage, outcome="SKIPPED", skip_reason="EXACT_DUPLICATE_NOT_REPROCESSED")
                  for stage in _required_stages(sample.input_type)]
        return PipelineSampleResult(
            sample_id=sample.sample_id,
            input_fingerprint=_fingerprint(input_data),
            outcome="SKIPPED",
            skip_reason="EXACT_DUPLICATE_NOT_REPROCESSED",
            pipeline_version=None,
            stages=stages,
        )

    @staticmethod
    def _sample_result(
        sample, input_data, outcome, failure_code, meeting_id, media_file_id, job_id,
        observed_status, *, components=None, llm_status=None, llm_provider=None, result_evidence=None,
    ):
        return PipelineSampleResult(
            sample_id=sample.sample_id,
            input_fingerprint=_fingerprint(input_data),
            outcome=outcome,
            failure_code=failure_code,
            meeting_id=meeting_id,
            media_file_id=media_file_id,
            job_id=job_id,
            observed_job_status=observed_status,
            result_components=components or [],
            llm_status=_safe_code(llm_status, "UNKNOWN"),
            llm_provider=_safe_code(llm_provider, "UNKNOWN"),
            **(result_evidence or {}),
            pipeline_version=None,
            stages=_unknown_stages(sample.input_type, "AI_PIPELINE_STAGE_OUTCOMES_NOT_EXPOSED_BY_API"),
        )

    @staticmethod
    def _write_and_ingest(manifest_file, artifact, output_dir):
        destination = output_dir.resolve(strict=False)
        destination.mkdir(parents=True, exist_ok=True)
        result_path = destination / f"full_pipeline_result_{artifact.run_id}.json"
        if result_path.exists():
            raise FileExistsError("result artifact already exists; choose a new run id or output directory")
        payload = artifact.model_dump(mode="json")
        with result_path.open("x", encoding="utf-8", newline="") as handle:
            json.dump(payload, handle, ensure_ascii=False, indent=2, allow_nan=False)
            handle.write("\n")
        validated = ingest_full_pipeline_results(manifest_file, result_path)
        run = full_pipeline_result_to_run(validated.model_dump(mode="json"))
        report = build_report(run)
        json_path, markdown_path = write_report(report, destination)
        csv_path = write_csv_report(report, destination)
        return result_path, (json_path, markdown_path, csv_path)


class ApiFailure(RuntimeError):
    def __init__(self, code: str, *, ambiguous: bool):
        super().__init__(code)
        self.code = code
        self.ambiguous = ambiguous


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", required=True, type=Path)
    parser.add_argument("--output-dir", required=True, type=Path)
    parser.add_argument("--mode", choices=("DRY_RUN", "REAL"), default="DRY_RUN")
    parser.add_argument("--backend-base-url")
    parser.add_argument("--provider", choices=("LOCAL", "GEMINI"), default="LOCAL")
    args = parser.parse_args(argv)
    config = ExecutorConfig(
        mode=args.mode,
        backend_base_url=args.backend_base_url,
        provider=args.provider,
        output_dir=args.output_dir,
    )
    outcome = FullPipelineExecutor().run(args.manifest, config)
    print(json.dumps({
        "status": outcome.status,
        "run_id": outcome.run_id,
        "blockers": list(outcome.blockers),
        "transport_request_count": outcome.transport_request_count,
    }, indent=2))
    return 0 if outcome.status == "DRY_RUN_NO_NETWORK" else 2


if __name__ == "__main__":
    raise SystemExit(main())
