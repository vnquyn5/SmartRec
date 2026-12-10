import pytest

from app.schemas.meeting_summary import SCHEMA_VERSION
from app.services.meeting_summary_prompt import PROMPT_VERSION, build_meeting_summary_prompt
from app.services.prompt_registry import PromptRegistryError, render_prompt, render_template


def _evidence():
    return [{"source_ref": "S1", "source_type": "TRANSCRIPT", "text": "Nam phụ trách kiểm thử."}]


def test_default_prompt_release_preserves_the_existing_prompt_builder():
    rendered, manifest = render_prompt(PROMPT_VERSION, {"evidence_blocks": _evidence()})
    assert rendered == build_meeting_summary_prompt(_evidence())
    assert manifest.version == PROMPT_VERSION
    assert manifest.schema_version == SCHEMA_VERSION
    assert manifest.published is True


@pytest.mark.parametrize(
    ("version", "variables", "schema_version", "expected_code"),
    [
        (PROMPT_VERSION, {}, SCHEMA_VERSION, "PROMPT_VARIABLES_MISSING"),
        (PROMPT_VERSION, {"evidence_blocks": "not-a-list"}, SCHEMA_VERSION, "PROMPT_VARIABLE_TYPE_INVALID"),
        ("missing-version", {"evidence_blocks": _evidence()}, SCHEMA_VERSION, "PROMPT_VERSION_NOT_FOUND"),
        (PROMPT_VERSION, {"evidence_blocks": _evidence()}, "other-schema", "PROMPT_SCHEMA_INCOMPATIBLE"),
    ],
)
def test_prompt_registry_rejects_bad_version_variables_and_schema(version, variables, schema_version, expected_code):
    with pytest.raises(PromptRegistryError) as error:
        render_prompt(version, variables, schema_version)
    assert error.value.code == expected_code


def test_template_renderer_substitutes_only_declared_variables_without_evaluation():
    rendered = render_template("Evidence={{evidence_json}}", {"evidence_json": "[1,2]"}, ("evidence_json",))
    assert rendered == "Evidence=[1,2]"

    with pytest.raises(PromptRegistryError) as error:
        render_template("{{evidence_json}} {{unknown}}", {"evidence_json": "x"}, ("evidence_json",))
    assert error.value.code == "PROMPT_VARIABLES_UNBOUND"


def test_published_runtime_template_renders_typed_evidence_as_json():
    rendered, manifest = render_prompt(
        "release.2",
        {"evidence_blocks": _evidence()},
        prompt_identifier="meeting-summary",
        prompt_template="Use only this evidence: {{evidence_blocks}}",
        prompt_variables={"evidence_blocks": "array"},
    )

    assert manifest.version == "release.2"
    assert manifest.schema_version == SCHEMA_VERSION
    assert rendered == 'Use only this evidence: [{"source_ref":"S1","source_type":"TRANSCRIPT","text":"Nam phụ trách kiểm thử."}]'


@pytest.mark.parametrize(
    ("overrides", "expected_code"),
    [
        ({"prompt_identifier": "other"}, "PROMPT_IDENTIFIER_UNSUPPORTED"),
        ({"prompt_variables": {"evidence_blocks": "string"}}, "PROMPT_VARIABLES_INVALID"),
        ({"prompt_template": "Evidence {{unknown}}"}, "PROMPT_VARIABLES_INVALID"),
        ({"prompt_template": "Evidence {{evidence_blocks}}", "output_schema_version": "other"}, "PROMPT_SCHEMA_INCOMPATIBLE"),
    ],
)
def test_runtime_template_rejects_unsupported_contract(overrides, expected_code):
    args = {
        "prompt_identifier": "meeting-summary",
        "prompt_template": "Evidence {{evidence_blocks}}",
        "prompt_variables": {"evidence_blocks": "array"},
        "output_schema_version": SCHEMA_VERSION,
    }
    args.update(overrides)
    with pytest.raises(PromptRegistryError) as error:
        render_prompt("release.2", {"evidence_blocks": _evidence()}, **args)
    assert error.value.code == expected_code
