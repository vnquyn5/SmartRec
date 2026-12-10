"""Worker lifecycle coverage for unresolved OCR child cleanup."""
import sys
from types import ModuleType, SimpleNamespace

import pytest

from app.services import multimodal_pipeline
from app.workers import redis_job_worker as worker
from app.workers.processing_errors import NonRetryableProcessingError, RetryableProcessingError
from test_audio_job_retry_policy import _configure_no_speech_worker


@pytest.fixture
def video_worker(tmp_path, monkeypatch):
    callbacks = []

    def callback(job_id, stage, status, **kwargs):
        callbacks.append((job_id, stage, status, kwargs))

    _configure_no_speech_worker(
        tmp_path, monkeypatch, callback, object_key="recording.mp4"
    )
    monkeypatch.setattr(
        worker.WorkerHeartbeat,
        "_send",
        lambda self: {"currentStage": "OUTPUT", "status": "PROCESSING"},
    )
    monkeypatch.setattr(worker.settings, "smartrec_llm_enabled", False)
    monkeypatch.setattr(
        worker,
        "_get_audio_chunker",
        lambda: SimpleNamespace(process_audio=lambda **kwargs: {"is_chunked": False}),
    )
    diarization = SimpleNamespace(
        status="SUCCESS",
        model_dump=lambda: {"timeline": [{
            "speaker_label": "SPEAKER_00", "start_time": 0.0, "end_time": 0.005,
        }]},
    )
    monkeypatch.setattr(
        worker,
        "speaker_labeling_service",
        SimpleNamespace(process_and_export=lambda **kwargs: (diarization, None)),
    )

    stt_module = ModuleType("app.services.stt_job_integration")
    stt_module.run_stt_for_job = lambda **kwargs: None
    monkeypatch.setitem(sys.modules, "app.services.stt_job_integration", stt_module)
    monkeypatch.setattr(multimodal_pipeline, "publish_job_ocr", lambda **kwargs: None)
    return SimpleNamespace(root=tmp_path, callbacks=callbacks, pipeline=multimodal_pipeline)


def _events_for(events, job_id):
    return [event for event in events if event[0] == job_id]


def test_normal_cancellation_reports_cancelled_and_removes_workspace(video_worker, monkeypatch):
    def cancel(**kwargs):
        raise worker._CancelAtBoundary()

    monkeypatch.setattr(video_worker.pipeline, "publish_job_ocr", cancel)
    result = worker.process_job("ocr-normal-cancel")

    events = _events_for(video_worker.callbacks, "ocr-normal-cancel")
    assert result["status"] == "CANCELLED"
    assert [(stage, status) for _, stage, status, _ in events if status == "CANCELLED"] == [
        ("OUTPUT", "CANCELLED")
    ]
    assert not any(stage == "OUTPUT" and status in {"SUCCESS", "FAILED"}
                   for _, stage, status, _ in events)
    assert not (video_worker.root / "ocr-normal-cancel").exists()


def test_cleanup_pending_cancellation_retains_workspace_without_output_success(
    video_worker, monkeypatch
):
    def cancel_with_cleanup_pending(**kwargs):
        error = worker._CancelAtBoundary()
        setattr(error, "_smartrec_ocr_cleanup_pending", True)
        raise error

    monkeypatch.setattr(video_worker.pipeline, "publish_job_ocr", cancel_with_cleanup_pending)
    result = worker.process_job("ocr-pending-cancel")

    events = _events_for(video_worker.callbacks, "ocr-pending-cancel")
    assert result["status"] == "CANCELLED"
    assert [(stage, status) for _, stage, status, _ in events if status == "CANCELLED"] == [
        ("OUTPUT", "CANCELLED")
    ]
    assert not any(stage == "OUTPUT" and status in {"SUCCESS", "FAILED"}
                   for _, stage, status, _ in events)
    assert (video_worker.root / "ocr-pending-cancel").is_dir()


def test_cleanup_pending_ocr_cancellation_retains_workspace_if_heartbeat_fails(
    video_worker, monkeypatch
):
    heartbeat_error = RuntimeError("synthetic heartbeat failure")
    ocr_started = False

    def fail_heartbeat_during_ocr(self):
        if ocr_started:
            raise heartbeat_error
        return {"currentStage": "OUTPUT", "status": "PROCESSING"}

    def cancel_with_cleanup_pending(**kwargs):
        nonlocal ocr_started
        ocr_started = True
        error = worker._CancelAtBoundary()
        setattr(error, "_smartrec_ocr_cleanup_pending", True)
        raise error

    monkeypatch.setattr(worker.WorkerHeartbeat, "_send", fail_heartbeat_during_ocr)
    monkeypatch.setattr(video_worker.pipeline, "publish_job_ocr", cancel_with_cleanup_pending)

    with pytest.raises(RuntimeError) as caught:
        worker.process_job("ocr-pending-cancel-heartbeat-failure")

    events = _events_for(video_worker.callbacks, "ocr-pending-cancel-heartbeat-failure")
    assert caught.value is heartbeat_error
    assert (video_worker.root / "ocr-pending-cancel-heartbeat-failure").is_dir()
    assert not any(stage == "OUTPUT" and status == "SUCCESS"
                   for _, stage, status, _ in events)


@pytest.mark.parametrize(
    ("phase", "cleanup_pending", "workspace_retained"),
    [
        ("early", False, True),
        ("early", True, True),
        ("ocr", False, False),
        ("ocr", True, True),
    ],
)
def test_cancellation_callback_failure_preserves_cleanup_policy(
    video_worker, monkeypatch, phase, cleanup_pending, workspace_retained
):
    callback_error = RuntimeError("synthetic cancellation callback failure")
    cancel_callbacks = []

    def failing_callback(job_id, stage, status, **kwargs):
        if status == "CANCELLED":
            cancel_callbacks.append((job_id, stage, status))
            raise callback_error

    def make_cancel_error():
        error = worker._CancelAtBoundary()
        if cleanup_pending:
            setattr(error, "_smartrec_ocr_cleanup_pending", True)
        return error

    monkeypatch.setattr(worker, "require_stage_callback", failing_callback)
    if phase == "early":
        monkeypatch.setattr(
            worker.WorkerHeartbeat,
            "checkpoint",
            lambda self: (_ for _ in ()).throw(make_cancel_error()),
        )
    else:
        monkeypatch.setattr(
            video_worker.pipeline,
            "publish_job_ocr",
            lambda **kwargs: (_ for _ in ()).throw(make_cancel_error()),
        )
    job_id = f"ocr-callback-failure-{phase}-{cleanup_pending}"

    with pytest.raises(RuntimeError) as caught:
        worker.process_job(job_id)

    assert caught.value is callback_error
    assert cancel_callbacks == [(job_id, "OUTPUT", "CANCELLED")]
    assert (video_worker.root / job_id).exists() is workspace_retained


def test_successful_video_processing_keeps_existing_cleanup(video_worker):
    result = worker.process_job("ocr-success")

    events = _events_for(video_worker.callbacks, "ocr-success")
    assert result is None
    assert [(stage, status) for _, stage, status, _ in events
            if stage == "OUTPUT" and status == "SUCCESS"] == [("OUTPUT", "SUCCESS")]
    assert not (video_worker.root / "ocr-success").exists()


@pytest.mark.parametrize(
    ("boundary", "expected_status", "expected_callbacks"),
    [
        (worker._PauseAtBoundary, "PAUSED", ["PAUSED"]),
        (worker._ExecutionLost, "SKIPPED", []),
    ],
)
def test_pause_and_execution_lease_loss_keep_existing_behavior(
    video_worker, monkeypatch, boundary, expected_status, expected_callbacks
):
    monkeypatch.setattr(
        video_worker.pipeline, "publish_job_ocr", lambda **kwargs: (_ for _ in ()).throw(boundary())
    )
    result = worker.process_job(f"ocr-{expected_status.lower()}")

    job_id = f"ocr-{expected_status.lower()}"
    events = _events_for(video_worker.callbacks, job_id)
    assert result["status"] == expected_status
    assert [status for _, _, status, _ in events if status in {"PAUSED", "CANCELLED", "FAILED"}] == expected_callbacks
    assert (video_worker.root / job_id).is_dir()
    assert not any(stage == "OUTPUT" and status == "SUCCESS"
                   for _, stage, status, _ in events)


def test_cleanup_pending_signal_does_not_leak_to_next_job(video_worker, monkeypatch):
    def first_job_only_cancels(**kwargs):
        if kwargs["job_id"] == "ocr-first-pending":
            error = worker._CancelAtBoundary()
            setattr(error, "_smartrec_ocr_cleanup_pending", True)
            raise error

    monkeypatch.setattr(video_worker.pipeline, "publish_job_ocr", first_job_only_cancels)

    first = worker.process_job("ocr-first-pending")
    second = worker.process_job("ocr-second-success")

    assert first["status"] == "CANCELLED"
    assert (video_worker.root / "ocr-first-pending").is_dir()
    assert second is None
    assert not (video_worker.root / "ocr-second-success").exists()
    second_events = _events_for(video_worker.callbacks, "ocr-second-success")
    assert [(stage, status) for _, stage, status, _ in second_events
            if stage == "OUTPUT" and status == "SUCCESS"] == [("OUTPUT", "SUCCESS")]


def test_cleanup_retryable_error_keeps_retry_and_callback_contract(video_worker, monkeypatch):
    cleanup_error = RetryableProcessingError(
        "OCR_SUBPROCESS_CLEANUP_FAILED", error_code="OCR_SUBPROCESS_CLEANUP_FAILED"
    )
    monkeypatch.setattr(
        video_worker.pipeline,
        "publish_job_ocr",
        lambda **kwargs: (_ for _ in ()).throw(cleanup_error),
    )

    with pytest.raises(RetryableProcessingError) as caught:
        worker.process_job("ocr-retryable-cleanup")

    events = _events_for(video_worker.callbacks, "ocr-retryable-cleanup")
    failed = [(stage, status, kwargs) for _, stage, status, kwargs in events
              if status == "FAILED"]
    assert caught.value.__cause__ is cleanup_error
    assert [(stage, status) for stage, status, _ in failed] == [("OUTPUT", "FAILED")]
    assert failed[0][2]["error_code"] == "OCR_SUBPROCESS_CLEANUP_FAILED"
    assert not any(stage == "OUTPUT" and status == "SUCCESS"
                   for _, stage, status, _ in events)
    assert (video_worker.root / "ocr-retryable-cleanup").is_dir()


def test_nonretryable_cleanup_marker_preserves_terminal_failure_behavior(
    video_worker, monkeypatch
):
    error = NonRetryableProcessingError("OCR_MANIFEST_INVALID", "invalid manifest")
    setattr(error, "_smartrec_ocr_cleanup_pending", True)
    monkeypatch.setattr(
        video_worker.pipeline,
        "publish_job_ocr",
        lambda **kwargs: (_ for _ in ()).throw(error),
    )

    result = worker.process_job("ocr-terminal-cleanup")

    events = _events_for(video_worker.callbacks, "ocr-terminal-cleanup")
    assert result["status"] == "FAILED"
    assert result["errorCode"] == "OCR_MANIFEST_INVALID"
    assert [(stage, status) for _, stage, status, _ in events if status == "FAILED"] == [
        ("OUTPUT", "FAILED")
    ]
    assert (video_worker.root / "ocr-terminal-cleanup").is_dir()
