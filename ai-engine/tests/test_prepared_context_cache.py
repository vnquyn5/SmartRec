"""Focused tests for bounded, version-aware prepared-context caching."""

from concurrent.futures import ThreadPoolExecutor
from dataclasses import FrozenInstanceError

import app.services.prepared_context_cache as cache_module
from app.services.prepared_context_cache import (
    MAX_CACHE_INPUT_BYTES,
    PreparedContextCache,
    build_prepared_context_identity,
)
from app.services.prompt_registry import PromptManifest


def _identity(
    *, meeting_id="meeting-1", job_id="job-1", text="Meeting text",
    prompt_version="smartrec.enterprise-summary-prompt.v6",
    prompt_template=None, schema_version="smartrec.ai.meeting-summary.v1",
    source_ref="TRANSCRIPT:source-1", source_type="TRANSCRIPT",
    prompt_identifier=None,
):
    return build_prepared_context_identity(
        meeting_id=meeting_id,
        job_id=job_id,
        task_type="MEETING_ANALYSIS",
        evidence_blocks=[{
            "source_ref": source_ref,
            "source_type": source_type,
            "text": text,
        }],
        prompt_identifier=(
            prompt_identifier
            if prompt_identifier is not None
            else ("meeting-summary" if prompt_template is not None else None)
        ),
        prompt_version=prompt_version,
        prompt_template=prompt_template,
        prompt_variables={"evidence_blocks": "array"} if prompt_template is not None else None,
        schema_version=schema_version,
        default_prompt_identifier="meeting-summary",
        default_prompt_version="smartrec.enterprise-summary-prompt.v6",
    )


def _manifest(identity):
    return PromptManifest(
        identifier=identity.prompt_identifier,
        version=identity.prompt_version,
        required_variables=("evidence_blocks",),
        schema_version=identity.schema_version,
    )


def test_cache_miss_then_hit_and_immutable_value():
    identity, reason = _identity()
    cache = PreparedContextCache()

    assert reason is None
    assert cache.lookup(identity).status == "miss"
    assert cache.store(identity, "rendered prompt", _manifest(identity)).status == "stored"
    hit = cache.lookup(identity)
    assert hit.status == "hit"
    assert hit.value.prompt == "rendered prompt"
    try:
        hit.value.prompt = "changed"
    except FrozenInstanceError:
        pass
    else:
        raise AssertionError("cached context must be immutable")


def test_identity_isolated_by_meeting_job_evidence_and_source_reference():
    original, _ = _identity()
    identities = [
        _identity(meeting_id="meeting-2")[0],
        _identity(job_id="job-2")[0],
        _identity(text="Changed transcript")[0],
        _identity(
            text="Changed slide OCR",
            source_ref="SLIDE_OCR:source-1",
            source_type="SLIDE_OCR",
        )[0],
    ]
    cache = PreparedContextCache()
    cache.store(original, "meeting one prompt", _manifest(original))

    assert all(identity.key != original.key for identity in identities)
    assert all(cache.lookup(identity).status == "miss" for identity in identities)


def test_prompt_template_schema_and_version_changes_invalidate_identity():
    base, _ = _identity(prompt_template="Context: {{evidence_blocks}}")
    changed = [
        _identity(
            prompt_version="smartrec.enterprise-summary-prompt.v7",
            prompt_template="Context: {{evidence_blocks}}",
        )[0],
        _identity(
            prompt_template="New context: {{evidence_blocks}}",
        )[0],
        _identity(
            prompt_template="Context: {{evidence_blocks}}",
            schema_version="smartrec.ai.meeting-summary.v2",
        )[0],
        _identity(
            prompt_identifier="other-summary",
            prompt_template="Context: {{evidence_blocks}}",
        )[0],
    ]

    assert all(identity.key != base.key for identity in changed)


def test_invalid_empty_prompt_fields_cannot_collide_with_a_valid_entry():
    valid, _ = _identity(prompt_template="Context: {{evidence_blocks}}")
    empty_version, _ = _identity(
        prompt_version="", prompt_template="Context: {{evidence_blocks}}"
    )
    empty_identifier, _ = _identity(
        prompt_identifier="", prompt_template="Context: {{evidence_blocks}}"
    )

    assert empty_version.key != valid.key
    assert empty_identifier.key != valid.key


def test_renderer_and_cache_format_versions_change_identity(monkeypatch):
    original, _ = _identity()
    monkeypatch.setattr(cache_module, "CACHE_FORMAT_VERSION", "smartrec.prepared-context.v2")
    monkeypatch.setattr(cache_module, "RENDERER_CONTRACT_VERSION", "smartrec.prompt-renderer.v2")
    changed, _ = _identity()

    assert changed.key != original.key
    assert changed.cache_format_version == "smartrec.prepared-context.v2"
    assert changed.renderer_version == "smartrec.prompt-renderer.v2"


def test_missing_scope_and_oversized_input_bypass():
    missing, reason = _identity(meeting_id=None)
    oversized, oversized_reason = _identity(text="x" * (MAX_CACHE_INPUT_BYTES + 1))

    assert missing is None
    assert reason == "missing_scope"
    assert oversized is None
    assert oversized_reason == "uncacheable_input"


def test_entry_size_eviction_and_ttl_are_bounded():
    now = [10.0]
    cache = PreparedContextCache(
        max_entries=1,
        max_entry_bytes=20,
        max_total_bytes=20,
        ttl_seconds=5,
        clock=lambda: now[0],
    )
    first, _ = _identity()
    second, _ = _identity(job_id="job-2")

    assert cache.store(first, "first", _manifest(first)).status == "stored"
    assert cache.store(second, "second", _manifest(second)).evicted == 1
    assert cache.lookup(first).status == "miss"
    assert cache.lookup(second).status == "hit"
    assert cache.store(first, "x" * 21, _manifest(first)).status == "oversized"
    now[0] = 16.0
    assert cache.lookup(second).status == "expired"


def test_total_memory_budget_evicts_oldest_entry():
    cache = PreparedContextCache(max_entries=10, max_entry_bytes=4, max_total_bytes=5)
    first, _ = _identity()
    second, _ = _identity(job_id="job-2")

    cache.store(first, "abc", _manifest(first))
    stored = cache.store(second, "def", _manifest(second))

    assert stored.evicted == 1
    assert cache._total_bytes == 3
    assert cache.lookup(first).status == "miss"
    assert cache.lookup(second).status == "hit"


def test_corrupted_entry_is_rejected_and_removed():
    identity, _ = _identity()
    cache = PreparedContextCache()
    cache._entries[identity.key] = object()

    assert cache.lookup(identity).status == "invalid"
    assert cache.lookup(identity).status == "miss"


def test_disabled_cache_bypasses_without_storing():
    identity, _ = _identity()
    cache = PreparedContextCache(enabled=False)

    assert cache.lookup(identity).status == "disabled"
    assert cache.store(identity, "prompt", _manifest(identity)).status == "disabled"


def test_concurrent_store_and_lookup_remain_safe():
    cache = PreparedContextCache(max_entries=4, max_total_bytes=1024)
    identities = [_identity(job_id=f"job-{index}")[0] for index in range(4)]

    def store_and_read(identity):
        cache.store(identity, identity.job_id, _manifest(identity))
        return cache.lookup(identity)

    with ThreadPoolExecutor(max_workers=8) as pool:
        results = list(pool.map(store_and_read, identities * 4))

    assert all(result.status == "hit" for result in results)
    assert len(cache._entries) <= cache.max_entries
    assert cache._total_bytes <= cache.max_total_bytes
