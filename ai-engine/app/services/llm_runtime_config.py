"""Atomic LLM selection with shared Redis propagation and pinned job recovery.

The existing JSON model registry validates eligible model metadata. Redis
stores the active selector across FastAPI processes; configuration versions
identify model tags, never model weight checksums.
"""

import hashlib
import json
import re
from dataclasses import dataclass
from threading import RLock

from app.core.model_registry import ModelRegistry, ModelRegistryError
from app.core.config import settings


SUPPORTED_RELOAD_MODELS = frozenset({
    "qwen2.5:7b-instruct-q4_K_M",
    "qwen2.5:3b-instruct-q4_K_M",
})
EXISTING_MODEL_VALIDATION = re.compile(r"qwen2\.5:(?:3b|7b)(?:-[a-zA-Z0-9._]+)*")


class RuntimeConfigError(ValueError):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


class RuntimeConfigStoreError(RuntimeError):
    pass


@dataclass(frozen=True)
class LLMRuntimeConfig:
    model_identifier: str | None
    configuration_version: str
    source: str


class RedisRuntimeConfigStore:
    """Shared active selector stored as one atomic value in existing Redis."""

    KEY = "smartrec:ai:model-config:active:v1"

    def __init__(self):
        self._client = None

    def _redis(self):
        if self._client is None:
            import redis

            self._client = redis.Redis(
                host=settings.redis_host,
                port=settings.redis_port,
                password=settings.redis_password or None,
                decode_responses=True,
                socket_connect_timeout=1.0,
                socket_timeout=1.0,
            )
        return self._client

    def read(self) -> dict | None:
        import redis

        try:
            serialized = self._redis().get(self.KEY)
        except redis.RedisError as exc:
            raise RuntimeConfigStoreError("shared model configuration store is unavailable") from exc
        if serialized is None:
            return None
        try:
            payload = json.loads(serialized)
        except (TypeError, json.JSONDecodeError) as exc:
            raise RuntimeConfigStoreError("shared model configuration is malformed") from exc
        if not isinstance(payload, dict):
            raise RuntimeConfigStoreError("shared model configuration is malformed")
        return payload

    def write(self, configuration: LLMRuntimeConfig) -> None:
        import redis

        payload = json.dumps({
            "model_identifier": configuration.model_identifier,
            "configuration_version": configuration.configuration_version,
        }, separators=(",", ":"))
        try:
            self._redis().set(self.KEY, payload)
        except redis.RedisError as exc:
            raise RuntimeConfigStoreError("shared model configuration store is unavailable") from exc


def configuration_version_for(model_identifier: str) -> str:
    """Hash config identity only; this is not a model weight/checksum digest."""
    digest = hashlib.sha256(model_identifier.encode("utf-8")).hexdigest()[:16]
    return f"local-llm-config-{digest}"


class AtomicLLMRuntimeConfig:
    def __init__(self, shared_store=None):
        self._lock = RLock()
        self._active: LLMRuntimeConfig | None = None
        self._shared_store = shared_store

    @property
    def scope(self) -> str:
        return "shared_redis" if self._shared_store is not None else "process_local"

    def active(self) -> LLMRuntimeConfig:
        if self._shared_store is not None:
            try:
                payload = self._shared_store.read()
            except RuntimeConfigStoreError as exc:
                raise RuntimeConfigError("MODEL_CONFIG_STORE_UNAVAILABLE", str(exc)) from exc
            if payload is not None:
                model_identifier = payload.get("model_identifier")
                version = payload.get("configuration_version")
                if (not isinstance(model_identifier, str)
                        or model_identifier not in SUPPORTED_RELOAD_MODELS
                        or version != configuration_version_for(model_identifier)):
                    raise RuntimeConfigError("MODEL_CONFIG_STORE_INVALID", "Shared model configuration is invalid")
                active = LLMRuntimeConfig(model_identifier, version, "redis_shared")
                with self._lock:
                    self._active = active
                return active
        with self._lock:
            if self._active is not None:
                if self._shared_store is not None and self._active.source == "redis_shared":
                    raise RuntimeConfigError(
                        "MODEL_CONFIG_STORE_MISSING", "Previously active shared model configuration is missing"
                    )
                return self._active
            configured = settings.local_llm_model
            version = (
                configuration_version_for(configured)
                if isinstance(configured, str) and configured
                else "environment-unconfigured"
            )
            return LLMRuntimeConfig(configured, version, "environment")

    def reload(self, model_identifier: str, configuration_version: str) -> LLMRuntimeConfig:
        if model_identifier not in SUPPORTED_RELOAD_MODELS:
            raise RuntimeConfigError("MODEL_NOT_SUPPORTED", "Model is not in the approved Qwen set")
        if not _registered_for_meeting_summary(model_identifier):
            raise RuntimeConfigError("MODEL_NOT_REGISTERED", "Model is not enabled in the existing model registry")
        expected_version = configuration_version_for(model_identifier)
        if not isinstance(configuration_version, str) or configuration_version != expected_version:
            raise RuntimeConfigError("CONFIGURATION_VERSION_MISMATCH", "Configuration version does not match model identity")

        candidate = LLMRuntimeConfig(model_identifier, expected_version, "internal_reload")
        with self._lock:
            # Persist the complete versioned selector before publishing it locally;
            # readers in other FastAPI processes observe the same Redis value.
            if self._shared_store is not None:
                try:
                    self._shared_store.write(candidate)
                except RuntimeConfigStoreError as exc:
                    raise RuntimeConfigError("MODEL_CONFIG_STORE_UNAVAILABLE", str(exc)) from exc
                candidate = LLMRuntimeConfig(model_identifier, expected_version, "redis_shared")
            self._active = candidate
            return candidate

    def resolve_pinned(
        self,
        model_identifier: str | None,
        configuration_version: str | None,
    ) -> LLMRuntimeConfig:
        if configuration_version is None:
            return self.active()
        if model_identifier is None:
            if configuration_version == "environment-unconfigured":
                return LLMRuntimeConfig(None, configuration_version, "environment")
            raise RuntimeConfigError("PINNED_MODEL_CONFIG_INVALID", "Pinned model identity is missing")
        if not isinstance(model_identifier, str) or not EXISTING_MODEL_VALIDATION.fullmatch(model_identifier):
            raise RuntimeConfigError("PINNED_MODEL_CONFIG_INVALID", "Pinned model identity is unsupported")
        expected = configuration_version_for(model_identifier)
        if configuration_version != expected:
            raise RuntimeConfigError("PINNED_MODEL_CONFIG_INVALID", "Pinned model configuration does not match identity")
        # Config identity is deterministic and contains only the approved
        # model tag. This lets an already pinned job survive a process restart.
        return LLMRuntimeConfig(model_identifier, configuration_version, "pinned_job")


def _registered_for_meeting_summary(model_identifier: str) -> bool:
    try:
        registry = ModelRegistry()
    except (ModelRegistryError, OSError) as exc:
        raise RuntimeConfigError("MODEL_REGISTRY_UNAVAILABLE", "Existing model registry is unavailable") from exc
    return any(
        item.get("model_identifier") == model_identifier
        and item.get("runtime") == "local"
        and item.get("provider") == "ollama"
        and item.get("status") == "enabled"
        and isinstance(item.get("compatibility"), list)
        and "smartrec.ai.meeting-summary.v1" in item["compatibility"]
        for item in registry.models
    )


runtime_config = AtomicLLMRuntimeConfig(shared_store=RedisRuntimeConfigStore())
