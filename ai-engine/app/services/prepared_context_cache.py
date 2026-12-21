"""Bounded process-local cache for deterministic prepared meeting prompts.

This cache stores rendered user prompts only. Callers must authenticate and
validate current evidence and run current security checks before lookup.
"""

from __future__ import annotations

from collections import OrderedDict
from dataclasses import dataclass
import hashlib
import json
import math
import threading
import time
from typing import Any, Callable, Iterable

from app.services.prompt_registry import PromptManifest


CACHE_FORMAT_VERSION = "smartrec.prepared-context.v1"
RENDERER_CONTRACT_VERSION = "smartrec.prompt-renderer.v1"
DEFAULT_MAX_ENTRIES = 64
DEFAULT_MAX_ENTRY_BYTES = 256 * 1024
DEFAULT_MAX_TOTAL_BYTES = 4 * 1024 * 1024
DEFAULT_TTL_SECONDS = 60.0
MAX_CACHE_INPUT_BYTES = 512 * 1024


@dataclass(frozen=True)
class PreparedContextIdentity:
    key: str
    meeting_id: str
    job_id: str
    task_type: str
    prompt_identifier: str
    prompt_version: str
    schema_version: str
    renderer_version: str = RENDERER_CONTRACT_VERSION
    cache_format_version: str = CACHE_FORMAT_VERSION


@dataclass(frozen=True)
class PreparedContext:
    prompt: str
    manifest: PromptManifest


@dataclass(frozen=True)
class CacheLookup:
    status: str
    value: PreparedContext | None = None


@dataclass(frozen=True)
class CacheStore:
    status: str
    evicted: int = 0


@dataclass(frozen=True)
class _Entry:
    identity: PreparedContextIdentity
    value: PreparedContext
    size_bytes: int
    value_digest: str
    expires_at: float


def _fingerprint_evidence_blocks(blocks: Iterable[dict[str, Any]]) -> str | None:
    """Hash only values used by the renderer, preserving their established order."""
    digest = hashlib.sha256()
    total_bytes = 0
    try:
        for block in blocks:
            for field in ("source_ref", "source_type", "text"):
                value = block[field]
                if not isinstance(value, str):
                    return None
                if len(value) > MAX_CACHE_INPUT_BYTES:
                    return None
                encoded = value.encode("utf-8")
                total_bytes += len(encoded)
                if total_bytes > MAX_CACHE_INPUT_BYTES:
                    return None
                digest.update(len(encoded).to_bytes(8, "big"))
                digest.update(encoded)
    except (KeyError, TypeError, UnicodeError, OverflowError):
        return None
    return digest.hexdigest()


def build_prepared_context_identity(
    *,
    meeting_id: Any,
    job_id: Any,
    task_type: str,
    evidence_blocks: Iterable[dict[str, Any]],
    prompt_identifier: str | None,
    prompt_version: str | None,
    prompt_template: str | None,
    prompt_variables: dict[str, str] | None,
    schema_version: str,
    default_prompt_identifier: str,
    default_prompt_version: str,
) -> tuple[PreparedContextIdentity | None, str | None]:
    """Build a deterministic identity, or explain why this request must bypass."""
    scope_values = (meeting_id, job_id)
    if any(value is None or not str(value).strip() for value in scope_values):
        return None, "missing_scope"

    evidence_fingerprint = _fingerprint_evidence_blocks(evidence_blocks)
    if evidence_fingerprint is None:
        return None, "uncacheable_input"

    effective_identifier = (
        default_prompt_identifier if prompt_identifier is None else prompt_identifier
    )
    effective_version = default_prompt_version if prompt_version is None else prompt_version
    if any(
        not isinstance(value, str) or len(value) > 128
        for value in (task_type, effective_identifier, effective_version, schema_version)
    ):
        return None, "uncacheable_identity"
    template_fingerprint = None
    if prompt_template is not None:
        if len(prompt_template) > MAX_CACHE_INPUT_BYTES:
            return None, "uncacheable_prompt"
        try:
            template_payload = prompt_template.encode("utf-8")
        except UnicodeError:
            return None, "uncacheable_prompt"
        if len(template_payload) > MAX_CACHE_INPUT_BYTES:
            return None, "uncacheable_prompt"
        template_fingerprint = hashlib.sha256(template_payload).hexdigest()

    variables_fingerprint = None
    if prompt_variables is not None:
        if (
            not isinstance(prompt_variables, dict)
            or any(
                not isinstance(key, str)
                or not isinstance(value, str)
                or len(key) + len(value) > MAX_CACHE_INPUT_BYTES
                for key, value in prompt_variables.items()
            )
            or sum(len(key) + len(value) for key, value in prompt_variables.items())
            > MAX_CACHE_INPUT_BYTES
        ):
            return None, "uncacheable_prompt"
        try:
            variables_payload = json.dumps(
                prompt_variables, ensure_ascii=False, sort_keys=True, separators=(",", ":")
            ).encode("utf-8")
            if len(variables_payload) > MAX_CACHE_INPUT_BYTES:
                return None, "uncacheable_prompt"
            variables_fingerprint = hashlib.sha256(variables_payload).hexdigest()
        except (TypeError, ValueError, UnicodeError):
            return None, "uncacheable_prompt"

    identity_fields = {
        "cache_format_version": CACHE_FORMAT_VERSION,
        "renderer_version": RENDERER_CONTRACT_VERSION,
        "meeting_id": str(meeting_id),
        "job_id": str(job_id),
        "task_type": task_type,
        "evidence_fingerprint": evidence_fingerprint,
        "prompt_identifier": effective_identifier,
        "prompt_version": effective_version,
        "template_fingerprint": template_fingerprint,
        "variables_fingerprint": variables_fingerprint,
        "schema_version": schema_version,
    }
    try:
        serialized = json.dumps(
            identity_fields, ensure_ascii=True, sort_keys=True, separators=(",", ":")
        ).encode("ascii")
    except (TypeError, ValueError, UnicodeError):
        return None, "uncacheable_identity"

    identity = PreparedContextIdentity(
        key=hashlib.sha256(serialized).hexdigest(),
        meeting_id=str(meeting_id),
        job_id=str(job_id),
        task_type=task_type,
        prompt_identifier=effective_identifier,
        prompt_version=effective_version,
        schema_version=schema_version,
        renderer_version=RENDERER_CONTRACT_VERSION,
        cache_format_version=CACHE_FORMAT_VERSION,
    )
    return identity, None


class PreparedContextCache:
    """Thread-safe LRU/TTL cache with strict entry and total memory bounds."""

    def __init__(
        self,
        *,
        enabled: bool = True,
        max_entries: int = DEFAULT_MAX_ENTRIES,
        max_entry_bytes: int = DEFAULT_MAX_ENTRY_BYTES,
        max_total_bytes: int = DEFAULT_MAX_TOTAL_BYTES,
        ttl_seconds: float = DEFAULT_TTL_SECONDS,
        clock: Callable[[], float] = time.monotonic,
    ):
        if max_entries < 1 or max_entry_bytes < 1 or max_total_bytes < 1 or ttl_seconds <= 0:
            raise ValueError("cache limits must be positive")
        self.enabled = enabled
        self.max_entries = max_entries
        self.max_entry_bytes = max_entry_bytes
        self.max_total_bytes = max_total_bytes
        self.ttl_seconds = ttl_seconds
        self._clock = clock
        self._entries: OrderedDict[str, _Entry] = OrderedDict()
        self._total_bytes = 0
        self._lock = threading.RLock()

    def lookup(self, identity: PreparedContextIdentity) -> CacheLookup:
        if not self.enabled:
            return CacheLookup("disabled")
        with self._lock:
            entry = self._entries.get(identity.key)
            if entry is None:
                self._remove_expired(self._clock())
                return CacheLookup("miss")
            if not isinstance(entry, _Entry):
                self._remove(identity.key)
                self._remove_expired(self._clock())
                return CacheLookup("invalid")
            if (
                isinstance(entry.expires_at, bool)
                or not isinstance(entry.expires_at, (int, float))
                or not math.isfinite(entry.expires_at)
            ):
                self._remove(identity.key)
                self._remove_expired(self._clock())
                return CacheLookup("invalid")
            now = self._clock()
            if entry.expires_at <= now:
                self._remove(identity.key)
                self._remove_expired(now)
                return CacheLookup("expired")
            self._remove_expired(now)
            if not self._is_compatible(entry, identity):
                self._remove(identity.key)
                return CacheLookup("invalid")
            self._entries.move_to_end(identity.key)
            return CacheLookup("hit", entry.value)

    def store(
        self,
        identity: PreparedContextIdentity,
        prompt: str,
        manifest: PromptManifest,
    ) -> CacheStore:
        if not self.enabled:
            return CacheStore("disabled")
        if not isinstance(prompt, str):
            return CacheStore("invalid")
        try:
            size_bytes = len(prompt.encode("utf-8"))
        except UnicodeError:
            return CacheStore("invalid")
        if size_bytes > self.max_entry_bytes or size_bytes > self.max_total_bytes:
            return CacheStore("oversized")
        value = PreparedContext(prompt=prompt, manifest=manifest)
        if not self._manifest_matches(manifest, identity):
            return CacheStore("invalid")
        value_digest = hashlib.sha256(prompt.encode("utf-8")).hexdigest()

        with self._lock:
            now = self._clock()
            self._remove_expired(now)
            self._remove(identity.key)
            evicted = 0
            while self._entries and (
                len(self._entries) >= self.max_entries
                or self._total_bytes + size_bytes > self.max_total_bytes
            ):
                oldest_key = next(iter(self._entries))
                self._remove(oldest_key)
                evicted += 1
            self._entries[identity.key] = _Entry(
                identity=identity,
                value=value,
                size_bytes=size_bytes,
                value_digest=value_digest,
                expires_at=now + self.ttl_seconds,
            )
            self._total_bytes += size_bytes
            return CacheStore("stored", evicted=evicted)

    def clear(self) -> None:
        """Clear local entries; exposed for lifecycle control and isolated tests."""
        with self._lock:
            self._entries.clear()
            self._total_bytes = 0

    def _is_compatible(self, entry: Any, expected: PreparedContextIdentity) -> bool:
        if not isinstance(entry, _Entry) or entry.identity != expected:
            return False
        value = entry.value
        try:
            prompt_size = len(value.prompt.encode("utf-8")) if (
                isinstance(value, PreparedContext) and isinstance(value.prompt, str)
            ) else -1
        except UnicodeError:
            return False
        return (
            isinstance(value, PreparedContext)
            and isinstance(value.prompt, str)
            and isinstance(entry.size_bytes, int)
            and not isinstance(entry.size_bytes, bool)
            and prompt_size == entry.size_bytes
            and isinstance(entry.value_digest, str)
            and hashlib.sha256(value.prompt.encode("utf-8")).hexdigest() == entry.value_digest
            and entry.size_bytes <= self.max_entry_bytes
            and self._manifest_matches(value.manifest, expected)
        )

    @staticmethod
    def _manifest_matches(manifest: Any, identity: PreparedContextIdentity) -> bool:
        return (
            isinstance(manifest, PromptManifest)
            and manifest.identifier == identity.prompt_identifier
            and manifest.version == identity.prompt_version
            and manifest.schema_version == identity.schema_version
            and manifest.required_variables == ("evidence_blocks",)
            and manifest.published is True
        )

    def _remove(self, key: str) -> None:
        entry = self._entries.pop(key, None)
        if isinstance(entry, _Entry):
            if isinstance(entry.size_bytes, int) and not isinstance(entry.size_bytes, bool):
                self._total_bytes = max(0, self._total_bytes - entry.size_bytes)
            else:
                self._total_bytes = sum(
                    current.size_bytes
                    for current in self._entries.values()
                    if isinstance(current, _Entry)
                    and isinstance(current.size_bytes, int)
                    and not isinstance(current.size_bytes, bool)
                )

    def _remove_expired(self, now: float) -> None:
        for key, entry in tuple(self._entries.items()):
            expires_at = getattr(entry, "expires_at", None)
            if (
                not isinstance(entry, _Entry)
                or isinstance(expires_at, bool)
                or not isinstance(expires_at, (int, float))
                or not math.isfinite(expires_at)
                or expires_at <= now
            ):
                self._remove(key)
