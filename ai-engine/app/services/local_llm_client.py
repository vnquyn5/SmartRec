"""Configured Ollama-compatible local inference client; no provider routing."""

import logging
import ipaddress
import re
import time
from copy import deepcopy
from urllib.parse import urlsplit

import requests

from app.core.config import settings
from app.schemas.meeting_summary import MeetingSummary, NON_BLANK_PATTERN


logger = logging.getLogger("smartrec.local_llm")


class LocalLLMError(RuntimeError):
    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


class LocalLLMClient:
    def __init__(self, endpoint: str | None = None, model: str | None = None,
                 timeout_seconds: float | None = None,
                 connect_timeout_seconds: float | None = None,
                 session=None,
                 require_loopback: bool = False):
        self.endpoint = settings.local_llm_endpoint if endpoint is None else endpoint
        self.model = settings.local_llm_model if model is None else model
        self.timeout_seconds = (
            settings.local_llm_timeout_seconds if timeout_seconds is None else timeout_seconds
        )
        self.connect_timeout_seconds = (
            settings.local_llm_connect_timeout_seconds
            if connect_timeout_seconds is None else connect_timeout_seconds
        )
        self.session = session
        self.require_loopback = require_loopback
        if self.session is not None:
            # Evaluation traffic must avoid environment proxy settings. The
            # caller may inject a test transport, but never an inherited proxy.
            if hasattr(self.session, "trust_env"):
                self.session.trust_env = False
            proxies = getattr(self.session, "proxies", None)
            if isinstance(proxies, dict):
                proxies.clear()

    def generate(self, prompt: str, system_prompt: str, temperature: float,
                 max_tokens: int, allowed_source_refs: list[str] | None = None,
                 model_identifier: str | None = None,
                 output_schema: dict | None = None,
                 task_label: str = "meeting_summary") -> dict:
        if task_label not in {"meeting_summary", "custom_task"}:
            raise LocalLLMError("LOCAL_TASK_TYPE_INVALID")
        endpoint = self._validated_endpoint()
        model = self._validated_model(model_identifier)
        started = time.monotonic()
        output_schema = output_schema or self._output_schema(allowed_source_refs)
        payload = {
            "model": model,
            "prompt": prompt,
            "system": system_prompt,
            # Ollama /api/generate accepts a JSON Schema in `format`; this
            # schema is generated from the same strict Pydantic contract used
            # to validate output, avoiding a second hand-maintained schema.
            "format": output_schema,
            "stream": False,
            # A single local summary job can unload its model before the next
            # Celery job starts Pyannote/STT and competes for unified memory.
            "keep_alive": 0,
            "options": {
                "temperature": temperature,
                "num_predict": max_tokens,
            },
        }

        try:
            post = self.session.post if self.session is not None else requests.post
            request_options = {
                "json": payload,
                "headers": {"Content-Type": "application/json"},
                "timeout": (self.connect_timeout_seconds, self.timeout_seconds),
            }
            if self.session is not None:
                request_options["allow_redirects"] = False
            response = post(
                endpoint,
                **request_options,
            )
            status_code = getattr(response, "status_code", None)
            if self.session is not None and (
                (isinstance(status_code, int) and 300 <= status_code < 400)
                or bool(getattr(response, "history", ()))
            ):
                self._record_inference_metric(started, "failure", "redirect_blocked", task_label=task_label)
                raise LocalLLMError("LOCAL_MODEL_REDIRECT_BLOCKED")
            response.raise_for_status()
            body = response.json()
        except LocalLLMError:
            raise
        except requests.exceptions.JSONDecodeError as exc:
            self._record_inference_metric(started, "invalid_response", "invalid_json", task_label=task_label)
            raise LocalLLMError("LOCAL_MODEL_INVALID_RESPONSE") from exc
        except requests.HTTPError as exc:
            status_code = exc.response.status_code if exc.response is not None else None
            if status_code == 429 or (status_code is not None and status_code >= 500):
                self._record_inference_metric(started, "failure", "provider_unavailable", task_label=task_label)
                logger.warning("Local inference service returned HTTP %s", status_code)
                raise LocalLLMError("LOCAL_MODEL_UNAVAILABLE") from exc
            self._record_inference_metric(started, "failure", "request_rejected", task_label=task_label)
            logger.warning("Local inference request was rejected with HTTP %s", status_code)
            raise LocalLLMError("LOCAL_MODEL_REQUEST_REJECTED") from exc
        except requests.Timeout as exc:
            elapsed_ms = max(0, int((time.monotonic() - started) * 1000))
            self._record_inference_metric(started, "timeout", "timeout", task_label=task_label)
            logger.warning(
                "Local inference timed out after %dms (configured timeout=%ss)",
                elapsed_ms,
                self.timeout_seconds,
            )
            raise LocalLLMError("LOCAL_MODEL_TIMEOUT") from exc
        except requests.RequestException as exc:
            self._record_inference_metric(started, "failure", "transport", task_label=task_label)
            logger.warning("Local inference transport failed: %s", type(exc).__name__)
            raise LocalLLMError("LOCAL_MODEL_UNAVAILABLE") from exc
        except ValueError as exc:
            self._record_inference_metric(started, "invalid_response", "invalid_json", task_label=task_label)
            raise LocalLLMError("LOCAL_MODEL_INVALID_RESPONSE") from exc

        if not isinstance(body, dict) or body.get("error"):
            self._record_inference_metric(started, "failure", "provider_response", task_label=task_label)
            raise LocalLLMError("LOCAL_MODEL_UNAVAILABLE")
        done_reason = body.get("done_reason")
        if done_reason == "length":
            self._record_inference_metric(
                started,
                "truncated",
                "token_limit",
                task_label=task_label,
                input_tokens=self._token_count(body.get("prompt_eval_count")),
                output_tokens=self._token_count(body.get("eval_count")),
            )
            logger.warning(
                "Local model output reached token limit (input_tokens=%s output_tokens=%s done_reason=%s)",
                self._token_count(body.get("prompt_eval_count")),
                self._token_count(body.get("eval_count")),
                done_reason,
            )
            raise LocalLLMError("LOCAL_MODEL_TRUNCATED")
        text = body.get("response")
        if not isinstance(text, str) or not text.strip():
            self._record_inference_metric(started, "invalid_response", "empty_output", task_label=task_label)
            raise LocalLLMError("LOCAL_MODEL_INVALID_RESPONSE")

        prompt_tokens = self._token_count(body.get("prompt_eval_count"))
        output_tokens = self._token_count(body.get("eval_count"))
        processing_time_ms = max(0, int((time.monotonic() - started) * 1000))
        self._record_inference_metric(
            started,
            "success",
            task_label=task_label,
            input_tokens=prompt_tokens,
            output_tokens=output_tokens,
        )
        logger.info(
            "Local inference complete (input_tokens=%s output_tokens=%s duration_ms=%d done_reason=%s)",
            prompt_tokens,
            output_tokens,
            processing_time_ms,
            done_reason,
        )
        return {
            "text": text,
            "model_identifier": model,
            "input_tokens": prompt_tokens,
            "output_tokens": output_tokens,
            "total_tokens": (
                prompt_tokens + output_tokens
                if prompt_tokens is not None and output_tokens is not None
                else None
            ),
            "token_source": (
                "ollama_metadata"
                if prompt_tokens is not None or output_tokens is not None
                else "unavailable"
            ),
            "processing_time_ms": processing_time_ms,
            "done_reason": done_reason,
        }

    @staticmethod
    def _record_inference_metric(
        started: float,
        outcome: str,
        error_category: str = "none",
        *,
        task_label: str = "meeting_summary",
        input_tokens: int | None = None,
        output_tokens: int | None = None,
    ) -> None:
        """Log one bounded, inference-only observation without model/prompt identity."""
        try:
            duration_ms = max(0, int((time.monotonic() - started) * 1000))
            token_metadata = (
                "available" if input_tokens is not None or output_tokens is not None else "unavailable"
            )
            logger.info(
                "metric_event name=ai_inference_request component=local_llm "
                "scope=fastapi_process provider=ollama task=%s "
                "outcome=%s error_category=%s duration_ms=%d input_tokens=%s "
                "output_tokens=%s token_metadata=%s",
                task_label,
                outcome,
                error_category,
                duration_ms,
                input_tokens,
                output_tokens,
                token_metadata,
            )
        except Exception:
            # Observation failures must not change inference result semantics.
            pass

    def _validated_endpoint(self) -> str:
        if not self.endpoint:
            raise LocalLLMError("LOCAL_MODEL_NOT_CONFIGURED")
        parsed = urlsplit(self.endpoint)
        if (
            parsed.scheme not in {"http", "https"}
            or not parsed.hostname
            or parsed.username is not None
            or parsed.password is not None
            or parsed.query
            or parsed.fragment
            or parsed.path != "/api/generate"
        ):
            raise LocalLLMError("LOCAL_MODEL_ENDPOINT_INVALID")
        if self.connect_timeout_seconds <= 0 or self.timeout_seconds <= 0:
            raise LocalLLMError("LOCAL_MODEL_CONFIGURATION_INVALID")
        if self.require_loopback:
            host = parsed.hostname
            loopback = host == "localhost"
            try:
                loopback = loopback or ipaddress.ip_address(host).is_loopback
            except ValueError:
                pass
            if not loopback:
                raise LocalLLMError("LOCAL_MODEL_ENDPOINT_INVALID")
        return self.endpoint

    def _validated_model(self, model_identifier: str | None = None) -> str:
        model = self.model if model_identifier is None else model_identifier
        if (
            not isinstance(model, str)
            or not re.fullmatch(
                r"qwen2\.5:(?:3b|7b)(?:-[a-zA-Z0-9._]+)*",
                model,
            )
        ):
            raise LocalLLMError("LOCAL_MODEL_CONFIGURATION_INVALID")
        return model

    @staticmethod
    def _token_count(value) -> int | None:
        if isinstance(value, int) and not isinstance(value, bool) and value >= 0:
            return value
        return None

    @staticmethod
    def _output_schema(allowed_source_refs: list[str] | None) -> dict:
        """Add request-context constraints that Pydantic cannot encode alone."""
        schema = deepcopy(MeetingSummary.model_json_schema())
        if not allowed_source_refs:
            return schema

        # generate_local requires a grounded summary whenever verified source
        # refs exist; encode that same route-level invariant in the decoder.
        schema["properties"]["executive_summary"] = {
            "type": "string",
            "pattern": NON_BLANK_PATTERN,
        }
        schema["properties"]["executive_summary_refs"]["minItems"] = 1

        allowed = list(dict.fromkeys(allowed_source_refs))
        schema["properties"]["executive_summary_refs"]["items"]["enum"] = allowed
        for definition in schema.get("$defs", {}).values():
            for field in definition.get("properties", {}).values():
                if field.get("type") == "array" and "items" in field:
                    if field["items"].get("type") == "string":
                        field["items"]["enum"] = allowed
        return schema
