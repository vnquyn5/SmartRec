"""Immutable, code-backed prompt releases used as the compatibility baseline.

Persisted prompt CRUD belongs to the BE registry. The AI Engine accepts only
known prompt versions from the internal contract and never evaluates template
source as Python.
"""

from dataclasses import dataclass
import json
import re
from typing import Any

from app.schemas.meeting_summary import SCHEMA_VERSION
from app.services.meeting_summary_prompt import PROMPT_VERSION, build_meeting_summary_prompt


class PromptRegistryError(ValueError):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


@dataclass(frozen=True)
class PromptManifest:
    identifier: str
    version: str
    required_variables: tuple[str, ...]
    schema_version: str
    published: bool = True


MEETING_SUMMARY_MANIFEST = PromptManifest(
    identifier="meeting-summary",
    version=PROMPT_VERSION,
    required_variables=("evidence_blocks",),
    schema_version=SCHEMA_VERSION,
)
_VERSION_PATTERN = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,79}\Z")


def _validate_variables(manifest: PromptManifest, variables: Any) -> dict[str, Any]:
    if not isinstance(variables, dict):
        raise PromptRegistryError("PROMPT_VARIABLES_INVALID", "variables must be an object")
    missing = [name for name in manifest.required_variables if name not in variables]
    if missing:
        raise PromptRegistryError("PROMPT_VARIABLES_MISSING", ",".join(missing))
    if not isinstance(variables["evidence_blocks"], list):
        raise PromptRegistryError("PROMPT_VARIABLE_TYPE_INVALID", "evidence_blocks must be a list")
    unexpected = set(variables) - set(manifest.required_variables)
    if unexpected:
        raise PromptRegistryError("PROMPT_VARIABLES_UNKNOWN", ",".join(sorted(unexpected)))
    return variables


def render_prompt(
    prompt_version: str | None,
    variables: dict[str, Any],
    output_schema_version: str = SCHEMA_VERSION,
    *,
    prompt_identifier: str | None = None,
    prompt_template: str | None = None,
    prompt_variables: dict[str, str] | None = None,
) -> tuple[str, PromptManifest]:
    """Render an immutable prompt release after strict manifest validation."""
    custom_fields = (prompt_identifier, prompt_template, prompt_variables)
    if any(value is not None for value in custom_fields):
        if any(value is None for value in custom_fields):
            raise PromptRegistryError("PROMPT_RELEASE_INVALID", "custom prompt fields must be complete")
        if prompt_identifier != MEETING_SUMMARY_MANIFEST.identifier:
            raise PromptRegistryError("PROMPT_IDENTIFIER_UNSUPPORTED", "prompt identifier is unsupported")
        if not prompt_version or not _VERSION_PATTERN.fullmatch(prompt_version):
            raise PromptRegistryError("PROMPT_VERSION_INVALID", "custom prompt version is invalid")
        if output_schema_version != MEETING_SUMMARY_MANIFEST.schema_version:
            raise PromptRegistryError("PROMPT_SCHEMA_INCOMPATIBLE", "Prompt output schema is incompatible")
        if prompt_variables != {"evidence_blocks": "array"}:
            raise PromptRegistryError(
                "PROMPT_VARIABLES_INVALID", "meeting summary runtime requires evidence_blocks: array"
            )
        bound = _validate_variables(MEETING_SUMMARY_MANIFEST, variables)
        rendered = _render_runtime_template(prompt_template, bound, prompt_variables)
        return rendered, PromptManifest(
            identifier=prompt_identifier,
            version=prompt_version,
            required_variables=("evidence_blocks",),
            schema_version=output_schema_version,
        )

    version = prompt_version or MEETING_SUMMARY_MANIFEST.version
    if version != MEETING_SUMMARY_MANIFEST.version:
        raise PromptRegistryError("PROMPT_VERSION_NOT_FOUND", "Prompt version is unavailable")
    if output_schema_version != MEETING_SUMMARY_MANIFEST.schema_version:
        raise PromptRegistryError("PROMPT_SCHEMA_INCOMPATIBLE", "Prompt output schema is incompatible")

    bound = _validate_variables(MEETING_SUMMARY_MANIFEST, variables)
    try:
        rendered = build_meeting_summary_prompt(bound["evidence_blocks"])
    except (TypeError, ValueError) as exc:
        raise PromptRegistryError("PROMPT_RENDER_FAILED", str(exc)) from exc
    return rendered, MEETING_SUMMARY_MANIFEST


def _render_runtime_template(
    template: str, variables: dict[str, Any], manifest: dict[str, str]
) -> str:
    if not isinstance(template, str) or not template.strip():
        raise PromptRegistryError("PROMPT_TEMPLATE_INVALID", "template must be nonempty text")
    if set(variables) != set(manifest):
        raise PromptRegistryError("PROMPT_VARIABLE_BINDING_INVALID", "bindings must exactly match the manifest")

    found = re.findall(r"\{\{([A-Za-z][A-Za-z0-9_]*)}}", template)
    if not found or set(found) != set(manifest):
        raise PromptRegistryError("PROMPT_VARIABLES_INVALID", "template placeholders do not match manifest")
    if "{{" in re.sub(r"\{\{[A-Za-z][A-Za-z0-9_]*}}", "", template) or "}}" in re.sub(
        r"\{\{[A-Za-z][A-Za-z0-9_]*}}", "", template
    ):
        raise PromptRegistryError("PROMPT_VARIABLES_UNBOUND", "template contains an invalid placeholder")

    rendered = template
    for name, variable_type in manifest.items():
        value = variables[name]
        if variable_type == "array":
            if not isinstance(value, list):
                raise PromptRegistryError("PROMPT_VARIABLE_TYPE_INVALID", name)
            replacement = json.dumps(value, ensure_ascii=False, separators=(",", ":"))
        elif variable_type == "string" and isinstance(value, str):
            replacement = value
        else:
            raise PromptRegistryError("PROMPT_VARIABLE_TYPE_INVALID", name)
        rendered = rendered.replace("{{" + name + "}}", replacement)
    if "{{" in rendered or "}}" in rendered:
        raise PromptRegistryError("PROMPT_VARIABLES_UNBOUND", "template contains an unbound placeholder")
    return rendered


def render_template(template: str, variables: dict[str, Any], required: tuple[str, ...]) -> str:
    """Safe placeholder substitution for registry draft validation; no eval/format syntax."""
    if not isinstance(template, str) or not template:
        raise PromptRegistryError("PROMPT_TEMPLATE_INVALID", "template must be nonempty text")
    if not isinstance(variables, dict):
        raise PromptRegistryError("PROMPT_VARIABLES_INVALID", "variables must be an object")
    missing = [name for name in required if name not in variables]
    if missing:
        raise PromptRegistryError("PROMPT_VARIABLES_MISSING", ",".join(missing))

    rendered = template
    for name in required:
        if not name.replace("_", "").isalnum() or not isinstance(variables[name], str):
            raise PromptRegistryError("PROMPT_VARIABLE_TYPE_INVALID", name)
        rendered = rendered.replace("{{" + name + "}}", variables[name])

    if "{{" in rendered or "}}" in rendered:
        raise PromptRegistryError("PROMPT_VARIABLES_UNBOUND", "template contains unbound placeholders")
    return rendered
