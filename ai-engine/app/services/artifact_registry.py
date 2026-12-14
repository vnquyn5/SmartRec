"""Job-scoped artifact registration contracts and the trusted Backend adapter."""

import hashlib
import json
import logging
import re
import time
from dataclasses import asdict, dataclass, replace
from typing import Callable, Protocol
from urllib.parse import urlsplit, urlunsplit

import requests

logger = logging.getLogger("smartrec.artifact_registry")


class RegistryBlockedError(RuntimeError):
    pass


class RegistryRejectedError(RegistryBlockedError):
    """A permanent Backend contract/auth response; never retry as success."""
    pass


@dataclass(frozen=True)
class ArtifactIntent:
    meeting_id: str
    job_id: str
    stage: str
    output_role: str
    model: str
    model_version: str
    input_identities: tuple[str, ...]
    content_sha256: str
    revision: str = "1"
    parent_artifact_ids: tuple[str, ...] = ()
    owner_reference: str | None = None
    output_identity: str | None = None

    def __post_init__(self):
        for name in ("meeting_id", "job_id", "stage", "output_role", "model", "model_version", "revision"):
            if not isinstance(getattr(self, name), str) or not getattr(self, name).strip():
                raise ValueError(f"Missing artifact intent field: {name}")
        if len(self.content_sha256) != 64 or any(c not in "0123456789abcdef" for c in self.content_sha256):
            raise ValueError("content_sha256 must be a lowercase SHA-256 digest")
        if not self.input_identities:
            raise ValueError("Stable input identities are required")
        for values in (self.input_identities, self.parent_artifact_ids):
            if not isinstance(values, tuple) or any(not isinstance(v, str) or not v.strip() for v in values):
                raise ValueError("Identities must be a tuple of non-empty strings")

    @property
    def idempotency_key(self) -> str:
        """Same logical output -> same key; no execution UUID or attempt number.

        Input identities should be role-qualified. Order is irrelevant, but
        changed bytes/model/version/revision/job/role create a distinct key.
        Uniqueness still requires a real registry guarantee.
        """
        value = asdict(self)
        value["input_identities"] = sorted(set(self.input_identities))
        value["parent_artifact_ids"] = sorted(set(self.parent_artifact_ids))
        encoded = json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
        return "ai-output-v1:" + hashlib.sha256(encoded.encode("utf-8")).hexdigest()


@dataclass(frozen=True)
class UploadedObject:
    """Caller-supplied storage ACK; this module never allocates a key/uploads."""
    bucket: str
    object_key: str
    sha256: str
    size_bytes: int | None = None
    mime_type: str | None = None


@dataclass(frozen=True)
class ArtifactReference:
    """An ID received from a real adapter ACK (or explicitly a test fake)."""
    artifact_id: str
    meeting_id: str
    job_id: str
    object: UploadedObject
    registration_outcome: str | None = None


class RegistryPort(Protocol):
    def register(self, intent: ArtifactIntent, uploaded: UploadedObject) -> ArtifactReference: ...
    def resolve(self, artifact_id: str) -> ArtifactReference: ...
    def update_status(self, artifact_id: str, backend_status: str) -> None: ...
    def record_lineage(self, artifact_id: str, parent_artifact_ids: tuple[str, ...]) -> None: ...


class BackendArtifactRegistry:
    """Internal-token adapter for the Job-scoped Backend registration contract."""

    def __init__(self, backend_base_url: str, internal_token: str, execution_id: str,
                 *, timeout_sec: float = 10.0, max_attempts: int = 3, http_client=None):
        parsed = urlsplit((backend_base_url or "").strip())
        if (parsed.scheme not in {"http", "https"} or not parsed.hostname
                or parsed.username is not None or parsed.password is not None
                or parsed.query or parsed.fragment or parsed.path.rstrip("/") not in {"", "/api/v1"}):
            raise ValueError("Invalid Backend base URL for artifact registration")
        if not internal_token or not internal_token.strip() or not execution_id:
            raise RegistryBlockedError("Backend artifact registration credentials are unavailable")
        self.url = urlunsplit((parsed.scheme, parsed.netloc,
                               parsed.path.rstrip("/") + "/internal/artifacts/register", "", ""))
        self.internal_token = internal_token
        self.execution_id = str(execution_id)
        self.timeout_sec = timeout_sec
        self.max_attempts = max(1, min(max_attempts, 3))
        self.http_client = http_client or requests

    def register(self, intent: ArtifactIntent, uploaded: UploadedObject) -> ArtifactReference:
        if uploaded.size_bytes is None or uploaded.size_bytes <= 0 or not uploaded.mime_type:
            raise RegistryRejectedError("Uploaded object is missing verified size or MIME metadata")
        if intent.owner_reference is not None:
            raise RegistryRejectedError("Client-supplied owner references are not accepted")
        payload = {
            "meetingId": intent.meeting_id,
            "jobId": intent.job_id,
            "idempotencyKey": intent.idempotency_key,
            "stage": intent.stage,
            "outputRole": intent.output_role,
            "model": intent.model,
            "modelVersion": intent.model_version,
            "inputIdentities": list(intent.input_identities),
            "revision": intent.revision,
            "outputIdentity": intent.output_identity,
            "parentArtifactIds": list(intent.parent_artifact_ids),
            "sha256": uploaded.sha256,
            "bucket": uploaded.bucket,
            "objectKey": uploaded.object_key,
            "sizeBytes": uploaded.size_bytes,
            "mimeType": uploaded.mime_type,
        }
        headers = {
            "Content-Type": "application/json",
            "X-Internal-Token": self.internal_token,
            "X-Execution-Id": self.execution_id,
        }
        safe_job_id = intent.job_id if re.fullmatch(
            r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}",
            intent.job_id,
        ) else "unknown"
        safe_role = intent.output_role if intent.output_role in {"normalized-ocr", "keyframe-image"} else "other"
        for attempt in range(self.max_attempts):
            started = time.monotonic()
            try:
                response = self.http_client.post(
                    self.url, json=payload, headers=headers, timeout=self.timeout_sec)
                if 200 <= response.status_code < 300:
                    try:
                        ack = self._parse_ack(response, intent, uploaded)
                    except RegistryRejectedError:
                        logger.warning(
                            "artifact_registration_ack_rejected job_id=%s role=%s http_status=%s attempt=%s",
                            safe_job_id, safe_role, response.status_code, attempt + 1,
                        )
                        raise
                    logger.info(
                        "artifact_registration_ack job_id=%s role=%s outcome=%s attempt=%s duration_ms=%s",
                        safe_job_id, safe_role, ack.registration_outcome,
                        attempt + 1, max(0, int((time.monotonic() - started) * 1000)),
                    )
                    return ack
                if 400 <= response.status_code < 500 and response.status_code not in {408, 429}:
                    logger.warning(
                        "artifact_registration_rejected job_id=%s role=%s http_status=%s attempt=%s duration_ms=%s",
                        safe_job_id, safe_role, response.status_code, attempt + 1,
                        max(0, int((time.monotonic() - started) * 1000)),
                    )
                    raise RegistryRejectedError(
                        f"Backend rejected artifact registration (HTTP {response.status_code})")
                logger.warning(
                    "artifact_registration_transient_http_failure job_id=%s role=%s http_status=%s attempt=%s duration_ms=%s",
                    safe_job_id, safe_role, response.status_code, attempt + 1,
                    max(0, int((time.monotonic() - started) * 1000)),
                )
            except RegistryRejectedError:
                raise
            except requests.RequestException as exc:
                logger.warning(
                    "artifact_registration_transport_failure job_id=%s role=%s error_type=%s attempt=%s duration_ms=%s",
                    safe_job_id, safe_role, type(exc).__name__, attempt + 1,
                    max(0, int((time.monotonic() - started) * 1000)),
                )
            if attempt + 1 < self.max_attempts:
                time.sleep(min(2 ** attempt, 5))
        logger.error(
            "artifact_registration_ack_unknown job_id=%s role=%s attempts=%s",
            safe_job_id, safe_role, self.max_attempts,
        )
        raise TimeoutError("Backend artifact registration did not acknowledge the artifact")

    def _parse_ack(self, response, intent: ArtifactIntent, uploaded: UploadedObject) -> ArtifactReference:
        try:
            body = response.json()
            ack = ArtifactReference(
                str(body["artifactId"]), str(body["meetingId"]), str(body["jobId"]),
                UploadedObject(
                    str(body["bucket"]), str(body["objectKey"]), str(body["sha256"]),
                    int(body["sizeBytes"]), str(body["mimeType"])),
                str(body["registrationOutcome"]))
        except (AttributeError, KeyError, TypeError, ValueError) as exc:
            raise RegistryRejectedError("Backend artifact acknowledgement is malformed") from exc
        if (not ack.artifact_id or ack.meeting_id != intent.meeting_id or ack.job_id != intent.job_id
                or ack.object != uploaded
                or ack.registration_outcome not in {"REGISTERED", "IDEMPOTENT_REPLAY"}):
            raise RegistryRejectedError("Backend artifact acknowledgement does not match the request")
        return ack

    def resolve(self, artifact_id: str) -> ArtifactReference:
        raise RegistryRejectedError("Artifact resolution is not exposed by the current Backend contract")

    def update_status(self, artifact_id: str, backend_status: str) -> None:
        raise RegistryRejectedError("Artifact lifecycle mutation is blocked pending policy and authority")

    def record_lineage(self, artifact_id: str, parent_artifact_ids: tuple[str, ...]) -> None:
        raise RegistryRejectedError("Artifact lineage mutation is not exposed by the current Backend contract")


class BlockedRegistry:
    """Fail closed without network I/O. Never install a fake in the worker."""
    def _blocked(self, *args, **kwargs):
        raise RegistryBlockedError("BLOCKED BY BE: registry contract/adapter is not available")

    register = resolve = update_status = record_lineage = _blocked


@dataclass(frozen=True)
class PublicationCheckpoint:
    """Local recovery facts, NOT Backend lifecycle status values.

    The owner must durably save checkpoints before retry/worker cleanup. These
    are not marked persisted, and are never sent through the job callback.
    """
    intent: ArtifactIntent
    uploaded: UploadedObject | None = None
    registry_ack: ArtifactReference | None = None
    lineage_ack: bool = False
    reconciliation_required: bool = False
    last_error: str | None = None
    attempted_bucket: str | None = None
    attempted_object_key: str | None = None

    def to_dict(self) -> dict:
        return asdict(self)

    @classmethod
    def from_dict(cls, value: dict) -> "PublicationCheckpoint":
        intent = dict(value["intent"])
        for name in ("input_identities", "parent_artifact_ids"):
            intent[name] = tuple(intent.get(name, ()))
        uploaded = UploadedObject(**value["uploaded"]) if value.get("uploaded") else None
        reference = value.get("registry_ack")
        ack = None
        if reference:
            ack = ArtifactReference(**{**reference, "object": UploadedObject(**reference["object"])})
        state = cls(ArtifactIntent(**intent), uploaded, ack, value.get("lineage_ack", False),
                    value.get("reconciliation_required", False), value.get("last_error"),
                    value.get("attempted_bucket"), value.get("attempted_object_key"))
        _validate_checkpoint(state)
        return state

    def upload_succeeded(self, uploaded: UploadedObject) -> "PublicationCheckpoint":
        if self.registry_ack or self.uploaded:
            raise ValueError("Do not overwrite an acknowledged output; replay its checkpoint")
        if self.attempted_object_key is not None and (
            uploaded.bucket, uploaded.object_key
        ) != (self.attempted_bucket, self.attempted_object_key):
            raise ValueError("Reconcile the original upload before reallocating its object key")
        result = replace(self, uploaded=uploaded, last_error=None, reconciliation_required=False)
        _validate_checkpoint(result)
        return result

    def upload_failed(self, reason: str, *, bucket: str, object_key: str) -> "PublicationCheckpoint":
        # A timeout may have written bytes. Keep the intent for reconciliation;
        # do not infer absence, reallocate a key, or delete a potentially used object.
        if self.uploaded or self.registry_ack:
            raise ValueError("Cannot replace an acknowledged upload with failure")
        if not bucket or not object_key:
            raise ValueError("Retain the attempted bucket/key for reconciliation")
        if (self.attempted_bucket is not None or self.attempted_object_key is not None) and (
            bucket, object_key
        ) != (self.attempted_bucket, self.attempted_object_key):
            raise ValueError("Reconcile the original upload before changing its bucket or object key")
        return replace(self, last_error=reason, reconciliation_required=True,
                       attempted_bucket=bucket, attempted_object_key=object_key)


def _validate_checkpoint(state: PublicationCheckpoint) -> None:
    if state.uploaded:
        if not state.uploaded.bucket or not state.uploaded.object_key:
            raise ValueError("Storage ACK needs bucket and object key")
        if state.uploaded.sha256 != state.intent.content_sha256:
            raise ValueError("Uploaded content differs from artifact intent")
        if state.uploaded.size_bytes is not None and state.uploaded.size_bytes < 0:
            raise ValueError("Storage ACK size must be non-negative")
    if state.registry_ack:
        ack = state.registry_ack
        if (not ack.artifact_id or ack.object != state.uploaded or
            (ack.meeting_id, ack.job_id) != (state.intent.meeting_id, state.intent.job_id)):
            raise ValueError("Registry ACK does not match uploaded output/scope")
    if state.lineage_ack and state.registry_ack is None:
        raise ValueError("Lineage cannot be acknowledged before registration")


def register_uploaded_output(
    state: PublicationCheckpoint, registry: RegistryPort,
    save_checkpoint: Callable[[PublicationCheckpoint], None],
) -> PublicationCheckpoint:
    """Explicit internal coordinator; exercised only with fakes until BE exists.

    Requires a prior upload ACK. Checkpoint persistence must succeed before any
    registry call. On timeout/failure retain the object and replay the same key;
    no destructive compensation. This is NOT an exactly-once guarantee.
    """
    _validate_checkpoint(state)
    if state.uploaded is None:
        raise ValueError("Cannot register an output without a storage ACK")
    save_checkpoint(state)
    try:
        if state.registry_ack is None:
            ack = registry.register(state.intent, state.uploaded)
            if not isinstance(ack, ArtifactReference):
                raise ValueError("Registry did not acknowledge an artifact reference")
            candidate = replace(state, registry_ack=ack)
            _validate_checkpoint(candidate)
            state = candidate
            save_checkpoint(state)
        if not state.lineage_ack:
            if state.intent.parent_artifact_ids:
                registry.record_lineage(state.registry_ack.artifact_id, state.intent.parent_artifact_ids)
            state = replace(state, lineage_ack=True)
        state = replace(state, reconciliation_required=False, last_error=None)
    except RegistryRejectedError:
        # Preserve the uploaded checkpoint, but do not downgrade a permanent
        # auth/scope/identity rejection into a retryable success-like state.
        raise
    except Exception as exc:
        # Registration/lineage may have committed before a timeout. Never claim
        # rollback or remove shared source/output objects on this ambiguous path.
        state = replace(state, reconciliation_required=True,
                        last_error=f"{type(exc).__name__}: {exc}")
    save_checkpoint(state)
    return state
