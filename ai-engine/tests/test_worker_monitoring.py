import asyncio
from types import SimpleNamespace

import pytest
from fastapi import HTTPException

from app.api import routes


def test_worker_observation_is_bounded_read_only_and_omits_task_details(monkeypatch):
    calls = []

    class Inspector:
        def active(self):
            return {"worker-a": [{"id": "secret-task", "args": ["private-job"]}]}

        def reserved(self):
            return {"worker-b": [{"id": "another-task", "args": ["private-job"]}]}

    class Control:
        def inspect(self, *, timeout):
            calls.append(timeout)
            return Inspector()

    monkeypatch.setattr(routes, "celery_app", SimpleNamespace(control=Control()))
    monkeypatch.setattr(routes.settings, "smartrec_internal_token", "test-internal-token")

    result = asyncio.run(routes.observe_workers("test-internal-token"))

    assert calls == [0.5]
    assert result == {
        "status": "RESPONDING",
        "workerSignal": "CONTROL_RESPONSE",
        "respondingWorkerCount": 2,
        "activeTaskCount": 1,
        "reservedTaskCount": 1,
        "queueDepth": None,
    }
    assert "secret-task" not in str(result)
    assert "private-job" not in str(result)
    assert "worker-a" not in str(result)


def test_worker_observation_keeps_missing_control_reply_unknown(monkeypatch):
    class Inspector:
        def active(self):
            return None

        def reserved(self):
            return None

    class Control:
        def inspect(self, *, timeout):
            return Inspector()

    monkeypatch.setattr(routes, "celery_app", SimpleNamespace(control=Control()))
    monkeypatch.setattr(routes.settings, "smartrec_internal_token", "test-internal-token")

    result = asyncio.run(routes.observe_workers("test-internal-token"))

    assert result["status"] == "UNKNOWN"
    assert result["respondingWorkerCount"] is None
    assert result["activeTaskCount"] is None
    assert result["reservedTaskCount"] is None
    assert result["queueDepth"] is None


def test_worker_observation_authentication_fails_closed(monkeypatch):
    monkeypatch.setattr(routes.settings, "smartrec_internal_token", "test-internal-token")

    with pytest.raises(HTTPException) as error:
        asyncio.run(routes.observe_workers("wrong-token"))

    assert error.value.status_code == 401


def test_worker_observation_does_not_expose_inspection_exception(monkeypatch, caplog):
    class Control:
        def inspect(self, *, timeout):
            raise RuntimeError("redis://user:password@broker/private")

    monkeypatch.setattr(routes, "celery_app", SimpleNamespace(control=Control()))
    monkeypatch.setattr(routes.settings, "smartrec_internal_token", "test-internal-token")

    result = asyncio.run(routes.observe_workers("test-internal-token"))

    assert result["status"] == "UNKNOWN"
    assert "RuntimeError" in caplog.text
    assert "password" not in caplog.text
    assert "private" not in caplog.text
