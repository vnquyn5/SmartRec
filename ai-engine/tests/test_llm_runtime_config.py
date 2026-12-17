import pytest
from unittest.mock import patch

from app.core.config import settings
from app.services.llm_runtime_config import (
    AtomicLLMRuntimeConfig,
    RedisRuntimeConfigStore,
    RuntimeConfigError,
    RuntimeConfigStoreError,
    configuration_version_for,
)


def test_redis_runtime_store_uses_configured_password(monkeypatch):
    monkeypatch.setattr(settings, "redis_password", "test-only-redis-password")

    with patch("redis.Redis") as redis_client:
        RedisRuntimeConfigStore()._redis()

    assert redis_client.call_args.kwargs["password"] == "test-only-redis-password"


class SharedStoreFixture:
    def __init__(self):
        self.value = None
        self.fail_writes = False

    def read(self):
        return self.value

    def write(self, configuration):
        if self.fail_writes:
            raise RuntimeConfigStoreError("fixture write failure")
        self.value = {
            "model_identifier": configuration.model_identifier,
            "configuration_version": configuration.configuration_version,
        }


def test_reload_swaps_one_immutable_runtime_snapshot():
    manager = AtomicLLMRuntimeConfig()
    model = "qwen2.5:7b-instruct-q4_K_M"
    activated = manager.reload(model, configuration_version_for(model))

    assert manager.active() is activated
    assert activated.model_identifier == model
    assert activated.source == "internal_reload"


def test_invalid_reload_keeps_the_previously_active_configuration():
    manager = AtomicLLMRuntimeConfig()
    model = "qwen2.5:3b-instruct-q4_K_M"
    previous = manager.reload(model, configuration_version_for(model))

    with pytest.raises(RuntimeConfigError) as error:
        manager.reload("qwen2.5:14b", "invalid")

    assert error.value.code == "MODEL_NOT_SUPPORTED"
    assert manager.active() is previous


def test_reload_rejects_mismatched_configuration_version_without_partial_activation():
    manager = AtomicLLMRuntimeConfig()
    previous = manager.active()
    with pytest.raises(RuntimeConfigError) as error:
        manager.reload("qwen2.5:7b-instruct-q4_K_M", "wrong-version")

    assert error.value.code == "CONFIGURATION_VERSION_MISMATCH"
    assert manager.active() == previous


def test_pinned_model_identity_resolves_after_active_selection_changes():
    manager = AtomicLLMRuntimeConfig()
    pinned_model = "qwen2.5:7b-instruct-q4_K_M"
    pinned_version = configuration_version_for(pinned_model)
    manager.reload("qwen2.5:3b-instruct-q4_K_M", configuration_version_for("qwen2.5:3b-instruct-q4_K_M"))

    pinned = manager.resolve_pinned(pinned_model, pinned_version)
    assert pinned.model_identifier == pinned_model
    assert pinned.configuration_version == pinned_version
    assert pinned.source == "pinned_job"


def test_pinned_model_rejects_identity_outside_existing_local_model_validator():
    manager = AtomicLLMRuntimeConfig()
    model = "qwen2.5:14b"
    with pytest.raises(RuntimeConfigError) as error:
        manager.resolve_pinned(model, configuration_version_for(model))
    assert error.value.code == "PINNED_MODEL_CONFIG_INVALID"


def test_reload_propagates_through_shared_configuration_store():
    store = SharedStoreFixture()
    writer = AtomicLLMRuntimeConfig(shared_store=store)
    reader = AtomicLLMRuntimeConfig(shared_store=store)
    model = "qwen2.5:3b-instruct-q4_K_M"

    writer.reload(model, configuration_version_for(model))
    active = reader.active()

    assert active.model_identifier == model
    assert active.configuration_version == configuration_version_for(model)
    assert active.source == "redis_shared"
    assert reader.scope == "shared_redis"


def test_shared_store_failure_does_not_replace_previous_configuration():
    store = SharedStoreFixture()
    manager = AtomicLLMRuntimeConfig(shared_store=store)
    first_model = "qwen2.5:7b-instruct-q4_K_M"
    manager.reload(first_model, configuration_version_for(first_model))
    previous = manager.active()
    store.fail_writes = True

    with pytest.raises(RuntimeConfigError) as error:
        manager.reload("qwen2.5:3b-instruct-q4_K_M", configuration_version_for("qwen2.5:3b-instruct-q4_K_M"))

    assert error.value.code == "MODEL_CONFIG_STORE_UNAVAILABLE"
    assert manager.active() == previous
