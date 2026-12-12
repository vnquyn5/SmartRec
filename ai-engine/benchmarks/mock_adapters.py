"""Deterministic contract doubles for evaluation tests and synthetic demos only."""

from __future__ import annotations

from typing import Mapping

from benchmarks.evaluation_runner import (
    AdapterResponse,
    EvaluationAdapterError,
    EvaluationRequest,
)


class FixedOutputMockAdapter:
    is_mock = True

    def __init__(
        self,
        provider: str,
        model_identifier: str,
        model_config_version: str,
        outputs: Mapping[str, str],
        failures: Mapping[str, tuple[str, str]] | None = None,
    ):
        self.provider = provider
        self.model_identifier = model_identifier
        self.model_config_version = model_config_version
        self.outputs = dict(outputs)
        self.failures = dict(failures or {})
        self.calls: list[str] = []
        self.requests: list[EvaluationRequest] = []

    def generate(self, request: EvaluationRequest) -> AdapterResponse:
        self.calls.append(request.sample_id)
        self.requests.append(request)
        if request.sample_id in self.failures:
            classification, code = self.failures[request.sample_id]
            raise EvaluationAdapterError(classification, code)
        output = self.outputs.get(request.sample_id)
        if output is None:
            raise EvaluationAdapterError("MOCK_FIXTURE_FAILURE", "MOCK_OUTPUT_MISSING")
        return AdapterResponse(
            raw_output=output,
            model_identifier=self.model_identifier,
            # A deterministic fixture is not a real model version.
            model_version=None,
            model_config_version=self.model_config_version,
        )
