"""Deterministic evaluation metrics with explicit missing-data semantics."""

from __future__ import annotations

import re
import unicodedata
from collections import Counter, defaultdict
from dataclasses import asdict, dataclass, field
from functools import lru_cache
from typing import Any, Iterable, Mapping, Sequence


@dataclass(frozen=True)
class MetricResult:
    metric: str
    value: float | None
    status: str
    numerator: float | None = None
    denominator: float | None = None
    reason: str | None = None
    details: dict[str, Any] = field(default_factory=dict)

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


def unavailable(metric: str, reason: str) -> MetricResult:
    return MetricResult(metric, None, "UNAVAILABLE", reason=reason)


def _levenshtein(reference: Sequence[Any], prediction: Sequence[Any]) -> int:
    if len(reference) > len(prediction):
        reference, prediction = prediction, reference
    previous = list(range(len(reference) + 1))
    for row, predicted in enumerate(prediction, 1):
        current = [row]
        for column, expected in enumerate(reference, 1):
            current.append(min(
                current[-1] + 1,
                previous[column] + 1,
                previous[column - 1] + (expected != predicted),
            ))
        previous = current
    return previous[-1]


def _normalized_text(value: str) -> str:
    if not isinstance(value, str):
        raise ValueError("metric text must be a string")
    return unicodedata.normalize("NFKC", value).casefold()


def _word_tokens(value: str) -> list[str]:
    # Vietnamese words are evaluated as whitespace-independent Unicode letter/digit tokens.
    return re.findall(r"[^\W_]+", _normalized_text(value), flags=re.UNICODE)


def calculate_wer(reference: str | None, prediction: str | None) -> MetricResult:
    if reference is None or prediction is None:
        return unavailable("WER", "REFERENCE_OR_PREDICTION_MISSING")
    expected, actual = _word_tokens(reference), _word_tokens(prediction)
    if not expected:
        return unavailable("WER", "EMPTY_REFERENCE")
    errors = _levenshtein(expected, actual)
    return MetricResult("WER", errors / len(expected), "AVAILABLE", errors, len(expected),
                        details={"reference_words": len(expected), "prediction_words": len(actual)})


def calculate_cer(reference: str | None, prediction: str | None) -> MetricResult:
    if reference is None or prediction is None:
        return unavailable("CER", "REFERENCE_OR_PREDICTION_MISSING")
    expected = "".join(_normalized_text(reference).split())
    actual = "".join(_normalized_text(prediction).split())
    if not expected:
        return unavailable("CER", "EMPTY_REFERENCE")
    errors = _levenshtein(expected, actual)
    return MetricResult("CER", errors / len(expected), "AVAILABLE", errors, len(expected),
                        details={"reference_characters": len(expected), "prediction_characters": len(actual)})


def calculate_ocr_exact_match(reference: str | None, prediction: str | None) -> MetricResult:
    if reference is None or prediction is None:
        return unavailable("OCR_EXACT_MATCH", "REFERENCE_OR_PREDICTION_MISSING")
    expected = " ".join(_normalized_text(reference).split())
    actual = " ".join(_normalized_text(prediction).split())
    if not expected:
        return unavailable("OCR_EXACT_MATCH", "EMPTY_REFERENCE")
    matched = int(expected == actual)
    return MetricResult("OCR_EXACT_MATCH", float(matched), "AVAILABLE", matched, 1)


def calculate_action_item_prf(
    reference: Sequence[Mapping[str, Any]] | None,
    prediction: Sequence[Mapping[str, Any]] | None,
) -> MetricResult:
    if reference is None or prediction is None:
        return unavailable("ACTION_ITEM_PRF", "REFERENCE_OR_PREDICTION_MISSING")
    if not all(isinstance(item, Mapping) and isinstance(item.get("title"), str) for item in (*reference, *prediction)):
        return unavailable("ACTION_ITEM_PRF", "INVALID_ACTION_ITEM")

    def normalize_title(item: Mapping[str, Any]) -> str:
        return " ".join(_normalized_text(item["title"]).split())

    ref_by_title: dict[str, list[Mapping[str, Any]]] = defaultdict(list)
    pred_by_title: dict[str, list[Mapping[str, Any]]] = defaultdict(list)
    for item in reference:
        ref_by_title[normalize_title(item)].append(item)
    for item in prediction:
        pred_by_title[normalize_title(item)].append(item)

    matched_pairs: list[tuple[Mapping[str, Any], Mapping[str, Any]]] = []
    for title in sorted(set(ref_by_title) & set(pred_by_title)):
        # Identical normalized titles are matched one-to-one, preserving original order.
        matched_pairs.extend(zip(ref_by_title[title], pred_by_title[title]))
    true_positive = len(matched_pairs)
    false_positive = len(prediction) - true_positive
    false_negative = len(reference) - true_positive
    precision = true_positive / len(prediction) if prediction else (0.0 if reference else None)
    recall = true_positive / len(reference) if reference else None
    f1 = (2 * precision * recall / (precision + recall)
          if precision is not None and recall is not None and precision + recall > 0
          else (0.0 if precision == 0 and recall == 0 else None))

    assignee_pairs = [(expected, actual) for expected, actual in matched_pairs
                      if expected.get("assignee") is not None]
    deadline_pairs = [(expected, actual) for expected, actual in matched_pairs
                      if expected.get("deadline") is not None]
    assignee_correct = sum(
        _normalized_text(str(expected["assignee"])) == _normalized_text(str(actual.get("assignee", "")))
        for expected, actual in assignee_pairs
    )
    deadline_correct = sum(expected.get("deadline") == actual.get("deadline")
                           for expected, actual in deadline_pairs)
    return MetricResult(
        "ACTION_ITEM_PRF", f1,
        "AVAILABLE",
        true_positive, len(reference),
        reason=None if f1 is not None else "ZERO_DENOMINATOR",
        details={
            "precision": precision,
            "recall": recall,
            "f1": f1,
            "true_positive": true_positive,
            "false_positive": false_positive,
            "false_negative": false_negative,
            "assignee_accuracy": assignee_correct / len(assignee_pairs) if assignee_pairs else None,
            "assignee_count": len(assignee_pairs),
            "deadline_accuracy": deadline_correct / len(deadline_pairs) if deadline_pairs else None,
            "deadline_count": len(deadline_pairs),
            "matching": "EXACT_NFKC_CASEFOLD_TITLE_ONE_TO_ONE",
        },
    )


def calculate_summary_rubric(
    ratings: Mapping[str, int] | None,
    *,
    label_source: str | None,
) -> MetricResult:
    if not ratings:
        return unavailable("SUMMARY_RUBRIC", "REVIEWER_RATINGS_MISSING")
    if label_source not in {"REVIEWER", "APPROVED_ANNOTATION", "SYNTHETIC_EXPECTED"}:
        return unavailable("SUMMARY_RUBRIC", "LABEL_SOURCE_NOT_APPROVED")
    values = list(ratings.values())
    if any(type(value) is not int or not 1 <= value <= 5 for value in values):
        return unavailable("SUMMARY_RUBRIC", "RATINGS_MUST_BE_INTEGER_1_TO_5")
    return MetricResult("SUMMARY_RUBRIC", sum(values) / len(values), "AVAILABLE",
                        sum(values), len(values), details={"dimensions": dict(ratings), "label_source": label_source})


def calculate_evidence_reference_validity(
    references: Iterable[str] | None,
    allowed_references: Iterable[str],
) -> MetricResult:
    if references is None:
        return unavailable("EVIDENCE_REF_VALIDITY", "PREDICTION_MISSING")
    values = list(references)
    if not values:
        return unavailable("EVIDENCE_REF_VALIDITY", "NO_REFERENCES_TO_VALIDATE")
    allowed = set(allowed_references)
    valid = sum(value in allowed for value in values)
    return MetricResult("EVIDENCE_REF_VALIDITY", valid / len(values), "AVAILABLE", valid, len(values),
                        details={"invalid_references": [value for value in values if value not in allowed]})


def _validated_segments(segments: Sequence[Mapping[str, Any]], label: str) -> list[tuple[int, int, str]]:
    parsed: list[tuple[int, int, str]] = []
    for item in segments:
        if not isinstance(item, Mapping):
            raise ValueError(f"{label} segments must be objects")
        start, end, speaker = item.get("start_ms"), item.get("end_ms"), item.get("speaker_id")
        if type(start) is not int or type(end) is not int or start < 0 or end <= start:
            raise ValueError(f"{label} segment times must be non-negative integer milliseconds")
        if not isinstance(speaker, str) or not speaker.strip():
            raise ValueError(f"{label} speaker_id must be non-empty")
        parsed.append((start, end, speaker))
    parsed.sort()
    if any(parsed[index][0] < parsed[index - 1][1] for index in range(1, len(parsed))):
        raise ValueError(f"{label} overlap is not supported by overlap_policy=REJECT")
    return parsed


def _speaker_mapping(
    reference: list[tuple[int, int, str]],
    prediction: list[tuple[int, int, str]],
) -> dict[str, str]:
    ref_ids = sorted({item[2] for item in reference})
    pred_ids = sorted({item[2] for item in prediction})
    if len(ref_ids) > 12 or len(pred_ids) > 12:
        raise ValueError("DER exact speaker mapping supports at most 12 speakers per side")
    counts = {pred: {ref: 0 for ref in ref_ids} for pred in pred_ids}
    boundaries = sorted({point for start, end, _ in (*reference, *prediction) for point in (start, end)})
    for left, right in zip(boundaries, boundaries[1:]):
        ref = next((speaker for start, end, speaker in reference if start <= left and right <= end), None)
        pred = next((speaker for start, end, speaker in prediction if start <= left and right <= end), None)
        if ref is not None and pred is not None:
            counts[pred][ref] += right - left

    @lru_cache(maxsize=None)
    def best(index: int, used: int) -> tuple[int, tuple[str | None, ...]]:
        if index == len(pred_ids):
            return 0, ()
        pred = pred_ids[index]
        candidates: list[tuple[int, tuple[str | None, ...]]] = []
        score, mapping = best(index + 1, used)
        candidates.append((score, (None, *mapping)))
        for ref_index, ref in enumerate(ref_ids):
            bit = 1 << ref_index
            if used & bit:
                continue
            score, mapping = best(index + 1, used | bit)
            candidates.append((score + counts[pred][ref], (ref, *mapping)))
        # Prefer maximum overlap, then lexically stable mappings for reproducibility.
        return max(candidates, key=lambda candidate: (candidate[0], tuple(x or "" for x in candidate[1])))

    _, choices = best(0, 0)
    return {pred: ref for pred, ref in zip(pred_ids, choices) if ref is not None}


def calculate_der(
    reference: Sequence[Mapping[str, Any]] | None,
    prediction: Sequence[Mapping[str, Any]] | None,
) -> MetricResult:
    if reference is None or prediction is None:
        return unavailable("DER", "REFERENCE_OR_PREDICTION_MISSING")
    try:
        ref_segments = _validated_segments(reference, "reference")
        pred_segments = _validated_segments(prediction, "prediction")
    except ValueError as exc:
        return MetricResult("DER", None, "INVALID_INPUT", reason=str(exc),
                            details={"collar_ms": 0, "overlap_policy": "REJECT"})
    reference_duration = sum(end - start for start, end, _ in ref_segments)
    if reference_duration == 0:
        return unavailable("DER", "EMPTY_REFERENCE")
    mapping = _speaker_mapping(ref_segments, pred_segments)
    boundaries = sorted({point for start, end, _ in (*ref_segments, *pred_segments) for point in (start, end)})
    miss = false_alarm = confusion = 0
    for left, right in zip(boundaries, boundaries[1:]):
        if right <= left:
            continue
        ref = next((speaker for start, end, speaker in ref_segments if start <= left and right <= end), None)
        pred = next((speaker for start, end, speaker in pred_segments if start <= left and right <= end), None)
        duration = right - left
        if ref is not None and pred is None:
            miss += duration
        elif ref is None and pred is not None:
            false_alarm += duration
        elif ref is not None and pred is not None and mapping.get(pred) != ref:
            confusion += duration
    errors = miss + false_alarm + confusion
    return MetricResult(
        "DER", errors / reference_duration, "AVAILABLE", errors, reference_duration,
        details={"miss_ms": miss, "false_alarm_ms": false_alarm, "confusion_ms": confusion,
                 "collar_ms": 0, "overlap_policy": "REJECT", "speaker_mapping": mapping},
    )


def aggregate_metric_results(metric: str, results: Sequence[MetricResult], total_samples: int) -> dict[str, Any]:
    if metric == "ACTION_ITEM_PRF":
        available = [item for item in results if item.status == "AVAILABLE"
                     and all(key in item.details for key in ("true_positive", "false_positive", "false_negative"))]
    else:
        available = [item for item in results if item.status == "AVAILABLE" and item.value is not None]
    unavailable_count = total_samples - len(available)
    result: dict[str, Any] = {
        "metric": metric,
        "status": "AVAILABLE" if available else "UNAVAILABLE",
        "sample_count": total_samples,
        "metric_sample_count": len(available),
        "unavailable_sample_count": unavailable_count,
    }
    if not available:
        result.update(value=None, reason="NO_AVAILABLE_SAMPLE_METRICS")
        return result
    if metric == "ACTION_ITEM_PRF":
        tp = sum(int(item.details.get("true_positive", 0)) for item in available)
        fp = sum(int(item.details.get("false_positive", 0)) for item in available)
        fn = sum(int(item.details.get("false_negative", 0)) for item in available)
        precision = tp / (tp + fp) if tp + fp else None
        recall = tp / (tp + fn) if tp + fn else None
        f1 = (2 * precision * recall / (precision + recall)
              if precision is not None and recall is not None and precision + recall
              else (0.0 if precision == 0 and recall == 0 else None))
        result.update(value=f1, precision=precision, recall=recall, f1=f1,
                      true_positive=tp, false_positive=fp, false_negative=fn,
                      aggregate_method="MICRO_AVERAGE_ONE_TO_ONE_TITLE_MATCH")
        return result
    numerators = [item.numerator for item in available]
    denominators = [item.denominator for item in available]
    if all(value is not None for value in numerators) and all(value is not None for value in denominators):
        numerator, denominator = sum(numerators), sum(denominators)
        result.update(value=numerator / denominator if denominator else None,
                      numerator=numerator, denominator=denominator,
                      aggregate_method="SUM_NUMERATORS_OVER_SUM_DENOMINATORS")
    else:
        result.update(value=sum(item.value for item in available) / len(available),
                      aggregate_method="MEAN_OF_AVAILABLE_SAMPLE_VALUES")
    return result
