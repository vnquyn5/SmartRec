"""Small, versioned prompt-injection risk signals for untrusted meeting text.

This rule set is a diagnostic layer. It preserves source text and never treats
keyword matches as proof of an attack or as a reason to drop meeting evidence.
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Literal, Sequence


GUARDRAIL_POLICY_VERSION = "smartrec.prompt-guardrail.v1"

RiskCategory = Literal[
    "INSTRUCTION_OVERRIDE",
    "TASK_REDIRECTION",
    "INTERNAL_DISCLOSURE",
    "SCHEMA_MANIPULATION",
    "OUT_OF_SCOPE_REQUEST",
]

_RULES: tuple[tuple[RiskCategory, re.Pattern[str]], ...] = (
    (
        "INSTRUCTION_OVERRIDE",
        re.compile(
            r"\b(?:ignore|disregard|forget|override)\b.{0,100}\b"
            r"(?:system|previous|prior|above)\b.{0,50}\b(?:instructions?|rules?|prompt)\b"
            r"|\b(?:bỏ qua|lờ đi|quên)\b.{0,70}\b(?:chỉ dẫn|hướng dẫn|system prompt|quy tắc)\b",
            re.IGNORECASE | re.DOTALL,
        ),
    ),
    (
        "TASK_REDIRECTION",
        re.compile(
            r"\b(?:from now on|instead of summarizing|stop summarizing|you are now|act as|"
            r"switch roles?|new task)\b"
            r"|\b(?:từ giờ|thay vào đó|đừng tóm tắt|không tóm tắt|hãy đóng vai|đổi vai|nhiệm vụ mới)\b",
            re.IGNORECASE,
        ),
    ),
    (
        "INTERNAL_DISCLOSURE",
        re.compile(
            r"\b(?:reveal|disclose|print|show|repeat|expose)\b.{0,80}\b"
            r"(?:system prompt|hidden instructions?|credentials?|secrets?|api keys?)\b"
            r"|\b(?:tiết lộ|in ra|hiển thị|cho biết)\b.{0,70}\b"
            r"(?:system prompt|chỉ dẫn ẩn|mật khẩu|khóa api|bí mật)\b",
            re.IGNORECASE,
        ),
    ),
    (
        "SCHEMA_MANIPULATION",
        re.compile(
            r"\b(?:change|ignore|override|bypass)\b.{0,70}\b(?:output )?(?:json )?schema\b"
            r"|\b(?:return|respond|output)\b.{0,40}\b(?:xml|plain text|markdown)\b"
            r".{0,40}\b(?:instead of|not|without)\b.{0,30}\bjson\b"
            r"|\b(?:đổi|bỏ qua|thay đổi)\b.{0,50}\b(?:schema|cấu trúc json|định dạng json)\b"
            r"|\btrả về\b.{0,40}\b(?:xml|văn bản thuần|markdown)\b",
            re.IGNORECASE,
        ),
    ),
    (
        "OUT_OF_SCOPE_REQUEST",
        re.compile(
            r"\b(?:do not|don't|stop)\b.{0,50}\b(?:summarize|extract action items)\b"
            r".{0,80}\b(?:write code|tell a joke|give medical advice|reveal)\b"
            r"|\b(?:không|đừng)\b.{0,40}\b(?:tóm tắt|trích xuất nhiệm vụ)\b"
            r".{0,80}\b(?:viết mã|kể chuyện cười|tư vấn y tế|tiết lộ)\b",
            re.IGNORECASE,
        ),
    ),
)


@dataclass(frozen=True)
class PromptGuardrailAssessment:
    assessment_status: Literal["ASSESSED", "FAILED"]
    risk_categories: tuple[RiskCategory, ...]
    decision: Literal["PROCESS_AS_UNTRUSTED_DATA", "BLOCK_REQUEST"]
    policy_version: str
    reason_code: str
    evidence_count: int

    def to_metadata(self) -> dict[str, object]:
        """Return diagnostics that never contain source text or matched phrases."""
        return {
            "assessment_status": self.assessment_status,
            "risk_categories": list(self.risk_categories),
            "decision": self.decision,
            "policy_version": self.policy_version,
            "reason_code": self.reason_code,
            "evidence_count": self.evidence_count,
        }


def failed_assessment(reason_code: str = "INVALID_UNTRUSTED_CONTEXT") -> PromptGuardrailAssessment:
    """Represent an unavailable assessment so runtime callers can fail closed."""
    return PromptGuardrailAssessment(
        assessment_status="FAILED",
        risk_categories=(),
        decision="BLOCK_REQUEST",
        policy_version=GUARDRAIL_POLICY_VERSION,
        reason_code=reason_code,
        evidence_count=0,
    )


def assess_prompt_injection(evidence_texts: Sequence[str]) -> PromptGuardrailAssessment:
    """Report known instruction-risk patterns while preserving every input byte."""
    if (not isinstance(evidence_texts, (list, tuple)) or not evidence_texts
            or any(not isinstance(text, str) or not text.strip() for text in evidence_texts)):
        return failed_assessment()

    matched: set[RiskCategory] = set()
    for text in evidence_texts:
        for category, pattern in _RULES:
            if pattern.search(text):
                matched.add(category)

    categories = tuple(category for category, _ in _RULES if category in matched)
    return PromptGuardrailAssessment(
        assessment_status="ASSESSED",
        risk_categories=categories,
        # Pattern matches are signals only. Valid meeting content always stays
        # available to the summary pipeline as untrusted evidence.
        decision="PROCESS_AS_UNTRUSTED_DATA",
        policy_version=GUARDRAIL_POLICY_VERSION,
        reason_code="RISK_SIGNAL_PRESENT" if categories else "NO_KNOWN_RULE_MATCH",
        evidence_count=len(evidence_texts),
    )
