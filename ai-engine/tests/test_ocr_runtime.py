"""Real subprocess lifecycle tests with synthetic artifacts, without inference."""
import copy
import json
import math
import os
from pathlib import Path
import subprocess
import sys
import time
from types import SimpleNamespace
from unittest.mock import Mock
import pytest
from app.core import config as config_module
from app.services import ocr_runtime as runtime
from app.services import ocr_subprocess_runner as runner
from app.services.artifact_provenance import capture_local_source
from app.workers.processing_errors import NonRetryableProcessingError, RetryableProcessingError


@pytest.fixture
def batch(tmp_path, monkeypatch):
    monkeypatch.setenv("SMARTREC_WORKSPACE_ROOT", str(tmp_path))
    models = []
    for name in ("rec", "det"):
        directory = tmp_path / name
        directory.mkdir()
        for file in ("inference.json", "inference.pdiparams", "inference.yml"):
            (directory / file).write_text("fixture")
        models.append(str(directory))
    monkeypatch.setattr(runtime.settings, "ocr_recognition_model_dir", models[0])
    monkeypatch.setattr(runtime.settings, "ocr_detection_model_dir", models[1])
    monkeypatch.setattr(runtime.settings, "ocr_python_executable", None)
    attempt = tmp_path / "job" / "attempt"
    frames = attempt / "keyframes"
    version = frames / "versions" / "run_fixture"
    version.mkdir(parents=True)
    items, slides = [], []
    for index in (1, 2):
        name = f"slide_{index:04d}"
        image = version / f"{name}.jpg"
        image.write_bytes(b"image-fixture")
        source = capture_local_source(tmp_path, image, "meeting", "job")
        item = dict(slide_id=name, image_path=image.name, timestamp_ms=index*1000,
                    occurrences_ms=[index*1000], timestamp_basis="sample_target")
        items.append(item)
        slides.append(dict(slide_id=name, timestamp_ms=item["timestamp_ms"],
            occurrences_ms=item["occurrences_ms"], timestamp_basis="sample_target",
            status="SUCCESS", text="Nội dung", detections=[dict(text="Nội dung", confidence=.9,
            bounding_box=[0, 0, 20, 10])], error=None, image_source=source.to_dict()))
    manifest = dict(schema_version="1.1", source_video="synthetic.mp4", total_keyframes=2, keyframes=items)
    (version / "manifest.json").write_text(json.dumps(manifest))
    (frames / "current.json").write_text(json.dumps(dict(schema_version="1.0", run_id="run_fixture",
        manifest_path="versions/run_fixture/manifest.json")))
    result = dict(schema_version="1.0", keyframe_run_id="run_fixture", source_video="synthetic.mp4",
                  total_slides=2, successful_slides=2, failed_slides=0, slides=slides)
    return SimpleNamespace(root=tmp_path, frames=frames, attempt=attempt, result=result, models=models)


@pytest.fixture
def launch(monkeypatch):
    original = subprocess.Popen
    calls, processes = [], []
    def install(program):
        def popen(args, **kwargs):
            calls.append((args, kwargs))
            child = original([sys.executable, "-c", program, *args[3:]], **kwargs)
            processes.append(child)
            return child
        monkeypatch.setattr(runtime.subprocess, "Popen", popen)
    return SimpleNamespace(install=install, calls=calls, processes=processes)


def child_json(result, suffix=""):
    return ("import sys,json,pathlib; out=pathlib.Path(sys.argv[sys.argv.index('--output-dir')+1]); "
            f"(out/'ocr_result.json').write_text({json.dumps(result, ensure_ascii=False)!r}); " + suffix)


def invoke(batch, **kwargs):
    service = runtime.SubprocessOCRService(sys.executable, **kwargs)
    result = service.process_keyframes(batch.frames, meeting_id="meeting", job_id="job")
    return service, result


def test_factory_direct_default_and_gpu_device_preserved(batch, monkeypatch):
    factory = Mock(return_value=object())
    monkeypatch.setattr(runtime, "PaddleOCRService", factory)
    monkeypatch.setattr(runtime.settings, "ocr_device", "gpu:1")
    assert runtime.create_ocr_runtime() is factory.return_value
    factory.assert_called_once_with(batch.models[0], device="gpu:1", detection_model_dir=batch.models[1])


def test_factory_inprocess_fallback_defaults_to_cpu(batch, monkeypatch):
    factory = Mock(return_value=object())
    monkeypatch.setattr(runtime, "PaddleOCRService", factory)
    monkeypatch.setattr(runtime.settings, "ocr_python_executable", None)
    monkeypatch.setattr(runtime.settings, "ocr_device", "cpu")
    assert runtime.create_ocr_runtime() is factory.return_value
    factory.assert_called_once_with(batch.models[0], device="cpu", detection_model_dir=batch.models[1])


def test_factory_selects_subprocess_without_paddle_import(batch, monkeypatch):
    monkeypatch.setattr(runtime.settings, "ocr_python_executable", sys.executable)
    direct = Mock()
    monkeypatch.setattr(runtime, "PaddleOCRService", direct)
    assert isinstance(runtime.create_ocr_runtime(), runtime.SubprocessOCRService)
    direct.assert_not_called()


def test_worker_dotenv_loading_remains_enabled(monkeypatch):
    monkeypatch.delenv("SMARTREC_OCR_SUBPROCESS", raising=False)
    loader = Mock()
    monkeypatch.setattr(config_module, "load_dotenv", loader)
    config_module._load_runtime_dotenv()
    loader.assert_called_once()


def test_ocr_child_marker_suppresses_dotenv_loading(monkeypatch):
    monkeypatch.setenv("SMARTREC_OCR_SUBPROCESS", "1")
    loader = Mock()
    monkeypatch.setattr(config_module, "load_dotenv", loader)
    config_module._load_runtime_dotenv()
    loader.assert_not_called()


def test_child_config_import_does_not_call_dotenv(tmp_path):
    project = Path(runtime.__file__).resolve().parents[2]
    script = (
        "import dotenv; "
        "dotenv.load_dotenv=lambda *args,**kwargs: (_ for _ in ()).throw(AssertionError('dotenv called')); "
        "import app.core.config"
    )
    result = subprocess.run(
        [sys.executable, "-c", script], cwd=project, shell=False, check=False,
        env={
            "SMARTREC_OCR_SUBPROCESS": "1", "PYTHONPATH": str(project),
            "PYTHONNOUSERSITE": "1", "PYTHONDONTWRITEBYTECODE": "1",
            "HOME": str(tmp_path), "TMPDIR": str(tmp_path),
        },
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        timeout=30,
    )
    assert result.returncode == 0


def test_child_environment_is_allow_listed(batch, launch, monkeypatch):
    monkeypatch.setenv("SMARTREC_INTERNAL_TOKEN", "dummy-worker-secret")
    monkeypatch.setenv("MINIO_SECRET_KEY", "dummy-storage-secret")
    monkeypatch.setenv("REDIS_URL", "redis://dummy:dummy@localhost")
    monkeypatch.setenv("HF_TOKEN", "dummy-model-token")
    monkeypatch.setenv("GEMINI_API_KEY", "dummy-ai-token")
    monkeypatch.setenv("PYTHONPATH", "/untrusted/import/path")
    monkeypatch.setenv("LD_PRELOAD", "/untrusted/loader.so")
    monkeypatch.setenv("DYLD_INSERT_LIBRARIES", "/untrusted/macos-loader.dylib")
    launch.install(child_json(batch.result))
    invoke(batch)
    env = launch.calls[0][1]["env"]
    assert set(env) == {
        "SMARTREC_OCR_SUBPROCESS", "SMARTREC_WORKSPACE_ROOT", "PYTHONPATH",
        "PYTHONNOUSERSITE", "PYTHONDONTWRITEBYTECODE", "PYTHONUNBUFFERED",
        "HOME", "TMPDIR", "OCR_ENABLE_MKLDNN", "OCR_CPU_THREADS",
        "PADDLE_PDX_DISABLE_MODEL_SOURCE_CHECK",
    }
    assert "dummy-worker-secret" not in env.values()
    assert "dummy-storage-secret" not in env.values()
    assert "redis://dummy:dummy@localhost" not in env.values()
    assert "dummy-model-token" not in env.values()
    assert "dummy-ai-token" not in env.values()
    assert env["SMARTREC_OCR_SUBPROCESS"] == "1"
    assert env["PYTHONPATH"] == str(Path(runtime.__file__).resolve().parents[2])
    assert env["PADDLE_PDX_DISABLE_MODEL_SOURCE_CHECK"] == "True"
    assert "LD_PRELOAD" not in env and "DYLD_INSERT_LIBRARIES" not in env
    assert "/untrusted/import/path" not in env.values()
    assert env["HOME"] == env["TMPDIR"]


def test_subprocess_class_exposes_current_manifest_loader_contract(batch):
    service = runtime.SubprocessOCRService(sys.executable)
    manifest, images = type(service).load_keyframe_manifest(batch.frames)
    assert manifest["_keyframe_run_id"] == "run_fixture"
    assert [path.name for path in images] == ["slide_0001.jpg", "slide_0002.jpg"]
    assert all(path.is_file() for path in images)


def test_manifest_loader_preserves_missing_image_contract(batch):
    missing = batch.frames / "versions/run_fixture/slide_0001.jpg"
    missing.unlink()

    manifest, images = runtime.SubprocessOCRService.load_keyframe_manifest(batch.frames)

    assert manifest["_keyframe_run_id"] == "run_fixture"
    assert images[0] == missing
    assert not images[0].exists()


@pytest.mark.parametrize("link_target", ["broken", "outside"])
def test_manifest_loader_rejects_original_image_symlinks(batch, link_target):
    image = batch.frames / "versions/run_fixture/slide_0001.jpg"
    target = batch.root / "outside.jpg"
    if link_target == "outside":
        target.write_bytes(b"outside-image")
    image.unlink()
    image.symlink_to(target)

    with pytest.raises(PermissionError, match="Keyframe symlink"):
        runtime.SubprocessOCRService.load_keyframe_manifest(batch.frames)


def test_manifest_loader_rejects_symlinked_intermediate_directory(batch):
    version = batch.frames / "versions/run_fixture"
    moved = batch.root / "moved-run"
    version.rename(moved)
    version.symlink_to(moved, target_is_directory=True)

    with pytest.raises(ValueError, match="symlinks"):
        runtime.SubprocessOCRService.load_keyframe_manifest(batch.frames)


def test_batch_json_single_process_exclusive_and_scoped_save(batch, launch):
    launch.install(child_json(batch.result))
    service, result = invoke(batch)
    assert result == batch.result and len(launch.calls) == 1
    args, options = launch.calls[0]
    assert args[1:3] == ["-m", "app.services.ocr_subprocess_runner"]
    assert options["shell"] is False and options["start_new_session"] is True
    assert options["stdout"] == subprocess.DEVNULL
    assert service.save_ocr_result(result, batch.attempt).is_file()
    with pytest.raises(FileExistsError): service.save_ocr_result(result, batch.attempt)
    other = batch.root / "other-job"
    other.mkdir()
    with pytest.raises(ValueError): service.save_ocr_result(result, other)
    assert not list(other.iterdir())
    invoke(batch)
    assert not list(batch.attempt.glob('.ocr_runtime_*'))
    assert not list(batch.attempt.glob('.ocr_home_*'))


@pytest.mark.parametrize("status", ["NO_TEXT_DETECTED", "FAILED"])
def test_no_text_and_inference_failure_states_remain_unchanged(batch, launch, status):
    for slide in batch.result["slides"]:
        slide.update(status=status, text="", detections=[])
        if status == "FAILED":
            slide.update(error={"code": "OCR_INFERENCE_FAILED", "message": "RuntimeError"}, image_source=None)
    batch.result.update(successful_slides=0, failed_slides=2 if status=="FAILED" else 0)
    launch.install(child_json(batch.result))
    _, result = invoke(batch)
    assert {s["status"] for s in result["slides"]} == {status}


def test_valid_empty_manifest_round_trips_through_subprocess(batch, launch):
    manifest_path = batch.frames / "versions/run_fixture/manifest.json"
    manifest = json.loads(manifest_path.read_text())
    manifest.update(total_keyframes=0, keyframes=[])
    manifest_path.write_text(json.dumps(manifest))
    result = {
        "schema_version": "1.0", "keyframe_run_id": "run_fixture",
        "source_video": "synthetic.mp4", "total_slides": 0,
        "successful_slides": 0, "failed_slides": 0, "slides": [],
    }
    launch.install(child_json(result))
    service, actual = invoke(batch)
    assert actual == result
    assert service.save_ocr_result(actual, batch.attempt).is_file()
    assert not list(batch.attempt.glob(".ocr_runtime_*"))


def test_subprocess_configuration_errors_use_terminal_validation_contract(batch, monkeypatch):
    monkeypatch.setattr(runtime.settings, "ocr_python_executable", sys.executable)
    monkeypatch.setattr(runtime.settings, "ocr_detection_model_dir", None)
    with pytest.raises(runtime.OCRConfigurationError, match="OCR_LOCAL_MODELS_REQUIRED") as caught:
        runtime.create_ocr_runtime()
    assert caught.value.error_code == "VALIDATION_ERROR"
    assert isinstance(caught.value, NonRetryableProcessingError)
    assert not isinstance(caught.value, RetryableProcessingError)


def test_missing_model_and_executable(batch, monkeypatch):
    monkeypatch.setattr(runtime.settings, "ocr_python_executable", sys.executable)
    (Path(batch.models[1]) / "inference.yml").unlink()
    with pytest.raises(runtime.OCRConfigurationError, match="OCR_LOCAL_MODEL_MISSING"):
        runtime.create_ocr_runtime()
    with pytest.raises(runtime.OCRConfigurationError, match="OCR_PYTHON_EXECUTABLE_INVALID"):
        runtime.SubprocessOCRService(batch.root / "missing-python")


def test_executable_symlink_keeps_virtualenv_path(batch):
    executable = batch.root / "venv-python"
    executable.symlink_to(sys.executable)
    assert runtime.SubprocessOCRService(executable).executable == executable


def test_invalid_configured_executable_does_not_fall_back(batch, monkeypatch):
    monkeypatch.setattr(runtime.settings, "ocr_python_executable", str(batch.root / "missing-python"))
    direct = Mock()
    monkeypatch.setattr(runtime, "PaddleOCRService", direct)
    with pytest.raises(runtime.OCRConfigurationError, match="OCR_PYTHON_EXECUTABLE_INVALID"):
        runtime.create_ocr_runtime()
    direct.assert_not_called()


@pytest.mark.parametrize("error_code", ["OCR_DEPENDENCY_MISSING", "OCR_LOCAL_MODEL_MISSING"])
def test_child_model_dependency_errors(batch, launch, error_code):
    launch.install("import sys,pathlib,json; out=pathlib.Path(sys.argv[sys.argv.index('--output-dir')+1]); "
        f"(out/'ocr_error.json').write_text(json.dumps({{'code':{error_code!r}}})); sys.exit(1)")
    with pytest.raises(runtime.OCRConfigurationError, match=error_code): invoke(batch)


def test_child_manifest_error_keeps_current_stage_error_code(batch, launch):
    launch.install(
        "import sys,pathlib; out=pathlib.Path(sys.argv[sys.argv.index('--output-dir')+1]); "
        "(out/'ocr_error.json').write_text('{\"code\":\"OCR_MANIFEST_INVALID\"}'); sys.exit(1)"
    )
    with pytest.raises(NonRetryableProcessingError) as caught:
        invoke(batch)
    assert caught.value.error_code == "OCR_MANIFEST_INVALID"
    assert not list(batch.attempt.glob('.ocr_runtime_*'))


def test_nonzero_exit_and_missing_json_are_distinct(batch, launch):
    launch.install("import sys; sys.exit(17)")
    with pytest.raises(runtime.OCRRuntimeError, match="OCR_SUBPROCESS_EXIT") as caught: invoke(batch)
    assert caught.value.returncode == 17
    assert caught.value.error_code == "OCR_SUBPROCESS_EXIT"
    assert caught.value.ocr_code == "OCR_SUBPROCESS_EXIT"
    launch.install("pass")
    with pytest.raises(runtime.OCRRuntimeError, match="OCR_OUTPUT_MISSING") as missing: invoke(batch)
    assert missing.value.error_code == "OCR_OUTPUT_MISSING"
    assert not list(batch.attempt.glob('.ocr_runtime_*'))


def test_manifest_mutation_during_second_parse_is_rejected(batch, launch, monkeypatch):
    original_loader = runtime.PaddleOCRService.load_keyframe_manifest
    manifest_path = batch.frames / "versions/run_fixture/manifest.json"

    def mutate_then_load(output_dir):
        manifest = json.loads(manifest_path.read_text())
        manifest["source_video"] = "changed.mp4"
        manifest_path.write_text(json.dumps(manifest))
        return original_loader(output_dir)

    monkeypatch.setattr(
        runtime.PaddleOCRService, "load_keyframe_manifest", staticmethod(mutate_then_load)
    )
    launch.install(child_json(batch.result))
    service = runtime.SubprocessOCRService(sys.executable)
    with pytest.raises(ValueError, match="changed during validation"):
        service.process_keyframes(batch.frames, meeting_id="meeting", job_id="job")
    assert not launch.calls
    assert not list(batch.attempt.glob(".ocr_runtime_*"))


@pytest.mark.parametrize("mutation", ["schema", "scope", "hash", "count", "run", "detections", "no_text"])
def test_invalid_schema_or_provenance(batch, launch, mutation):
    result = copy.deepcopy(batch.result)
    if mutation == "schema": result["schema_version"] = "9"
    if mutation == "scope": result["slides"][0]["image_source"]["job_id"] = "other-job"
    if mutation == "hash": result["slides"][0]["image_source"]["sha256"] = "0" * 64
    if mutation == "count": result["total_slides"] = 3
    if mutation == "run": result["keyframe_run_id"] = "run_other"
    if mutation == "detections": result["slides"][0]["detections"][0]["confidence"] = 5
    if mutation == "no_text": result["slides"][0]["status"] = "NO_TEXT_DETECTED"
    launch.install(child_json(result))
    with pytest.raises(runtime.OCRRuntimeError, match="OCR_OUTPUT_INVALID"): invoke(batch)
    assert not list(batch.attempt.glob('.ocr_runtime_*'))


@pytest.mark.parametrize("program", [
    "(out/'ocr_result.json').write_text('not-json')",
    "(out/'ocr_result.json').write_text('{\"slides\":[],\"slides\":[]}')",
    "(out/'ocr_result.json').write_text('{\"value\":NaN}')",
])
def test_malformed_duplicate_nonfinite_json(batch, launch, program):
    launch.install("import sys,pathlib; out=pathlib.Path(sys.argv[sys.argv.index('--output-dir')+1]); " + program)
    with pytest.raises(runtime.OCRRuntimeError, match="OCR_OUTPUT_INVALID"): invoke(batch)
    assert not list(batch.attempt.glob('.ocr_runtime_*'))


def test_input_mutated_during_child(batch, launch):
    image = batch.frames / "versions/run_fixture/slide_0001.jpg"
    launch.install(child_json(batch.result, f"pathlib.Path({str(image)!r}).write_bytes(b'changed')"))
    with pytest.raises(runtime.OCRRuntimeError, match="OCR_OUTPUT_INVALID"): invoke(batch)


def test_workspace_paths_and_foreign_output(batch, launch):
    launch.install(child_json(batch.result))
    linked = batch.root / "linked"
    linked.symlink_to(batch.frames, target_is_directory=True)
    service = runtime.SubprocessOCRService(sys.executable)
    for path in [linked, batch.root, batch.root / "job/../job/attempt/keyframes", batch.root.parent]:
        with pytest.raises(ValueError): service.process_keyframes(path, meeting_id="meeting", job_id="job")
    assert not launch.calls
    target = batch.root / "foreign.json"
    target.write_text("DO NOT OVERWRITE")
    launch.install("import sys,pathlib; out=pathlib.Path(sys.argv[sys.argv.index('--output-dir')+1]); "
                   f"(out/'ocr_result.json').symlink_to({str(target)!r})")
    with pytest.raises(runtime.OCRRuntimeError, match="OCR_OUTPUT_INVALID"): invoke(batch)
    assert target.read_text() == "DO NOT OVERWRITE"
    assert not list(batch.attempt.glob('.ocr_runtime_*'))


def test_cleanup_unlinks_unexpected_request_symlink_without_following_it(batch, launch):
    outside = batch.root / "outside"
    outside.mkdir()
    sentinel = outside / "sentinel"
    sentinel.write_text("keep")
    launch.install(
        "import pathlib,shutil,sys; out=pathlib.Path(sys.argv[sys.argv.index('--output-dir')+1]); "
        f"shutil.rmtree(out); out.symlink_to({str(outside)!r}, target_is_directory=True)"
    )
    with pytest.raises(runtime.OCRRuntimeError, match="OCR_OUTPUT_MISSING|OCR_OUTPUT_INVALID"):
        invoke(batch)
    assert sentinel.read_text() == "keep"
    assert not list(batch.attempt.glob('.ocr_runtime_*'))


def test_timeout_kills_and_reaps_process(batch, launch):
    launch.install("import time; time.sleep(60)")
    with pytest.raises(runtime.OCRRuntimeError, match="OCR_SUBPROCESS_TIMEOUT") as caught:
        invoke(batch, timeout_seconds=.15)
    assert caught.value.error_code == "OCR_SUBPROCESS_TIMEOUT"
    process = launch.processes[0]
    assert process.returncode is not None
    with pytest.raises(ProcessLookupError): os.kill(process.pid, 0)
    assert not list(batch.attempt.glob('.ocr_runtime_*'))


class _FakeOCRProcess:
    def __init__(self, pid=424242, *, wait_error=None):
        self.pid = pid
        self.returncode = None
        self.wait_error = wait_error
        self.wait_timeouts = []

    def wait(self, timeout=None):
        self.wait_timeouts.append(timeout)
        if timeout is None:
            raise AssertionError("OCR process waits must be bounded")
        if self.wait_error is not None:
            raise self.wait_error
        self.returncode = 0
        return 0

    def terminate(self):
        raise AssertionError("Do not target OCR processes outside their dedicated group")

    def kill(self):
        raise AssertionError("Do not target OCR processes outside their dedicated group")


class _FakeProcessExitObserver:
    def __init__(self, *, exited=True):
        self.exited = exited
        self.registered = False
        self.identity_pinned = True
        self.wait_timeouts = []
        self.closed = False

    def register(self, process):
        self.pid = process.pid
        self.registered = True

    def wait(self, timeout):
        self.wait_timeouts.append(timeout)
        return self.exited

    def close(self):
        self.closed = True


class _FakeKqueue:
    def __init__(self, *, events_on_register=(), events_on_wait=()):
        self.events_on_register = list(events_on_register)
        self.events_on_wait = list(events_on_wait)
        self.changes = []
        self.timeouts = []
        self.closed = False

    def control(self, changelist, max_events, timeout):
        assert max_events == 1
        if changelist is not None:
            self.changes.extend(changelist)
            assert timeout == 0
            return self.events_on_register
        self.timeouts.append(timeout)
        if self.events_on_wait:
            return [self.events_on_wait.pop(0)]
        return []

    def close(self):
        self.closed = True


def _fake_kqueue_module(queue):
    def kevent(ident, *, filter, flags, fflags, data=0, udata=0):
        return SimpleNamespace(
            ident=ident, filter=filter, flags=flags, fflags=fflags,
            data=data, udata=udata,
        )

    return SimpleNamespace(
        kqueue=lambda: queue,
        kevent=kevent,
        KQ_FILTER_PROC=-5,
        KQ_EV_ADD=1,
        KQ_EV_ONESHOT=16,
        KQ_EV_ERROR=0x4000,
        KQ_NOTE_EXIT=0x80000000,
    )


@pytest.mark.parametrize("exit_before_registration", [False, True])
def test_macos_kqueue_observer_works_without_waitid(exit_before_registration):
    exit_event = SimpleNamespace(
        ident=424242, filter=-5, flags=0, fflags=0x80000000, data=0
    )
    queue = _FakeKqueue(
        events_on_register=[exit_event] if exit_before_registration else [],
        events_on_wait=[] if exit_before_registration else [exit_event],
    )
    select_api = _fake_kqueue_module(queue)
    mac_os = SimpleNamespace()  # Deliberately has no os.waitid.

    assert runtime._process_observer_kind(
        "darwin", os_module=mac_os, select_module=select_api
    ) == "kqueue"
    observer = runtime._create_process_exit_observer(
        "kqueue", os_module=mac_os, select_module=select_api
    )
    process = _FakeOCRProcess(pid=424242)
    observer.register(process)

    assert observer.wait(0.25)
    assert queue.changes[0].ident == process.pid
    assert queue.changes[0].filter == select_api.KQ_FILTER_PROC
    assert queue.changes[0].fflags == select_api.KQ_NOTE_EXIT
    if exit_before_registration:
        assert queue.timeouts == []
    else:
        assert len(queue.timeouts) == 1
        assert 0 < queue.timeouts[0] <= 0.25
    assert observer.identity_pinned is True
    assert process.returncode is None
    observer.close()
    assert queue.closed


def test_linux_waitid_observer_uses_wnowait_contract():
    process = _FakeOCRProcess(pid=515151)
    waitid = Mock(side_effect=[None, SimpleNamespace(si_pid=process.pid)])
    linux_os = SimpleNamespace(
        waitid=waitid, P_PID=1, WEXITED=2, WNOHANG=4, WNOWAIT=8,
    )

    assert runtime._process_observer_kind("linux", os_module=linux_os) == "waitid"
    observer = runtime._create_process_exit_observer("waitid", os_module=linux_os)
    observer.register(process)

    assert not observer.wait(0)
    assert observer.wait(0)
    expected_waitid_args = (
        linux_os.P_PID, process.pid,
        linux_os.WEXITED | linux_os.WNOHANG | linux_os.WNOWAIT,
    )
    assert len(waitid.call_args_list) == 2
    assert all(call.args == expected_waitid_args and not call.kwargs
               for call in waitid.call_args_list)
    assert observer.identity_pinned is True


def test_unsupported_process_observer_fails_before_child_launch(batch, monkeypatch):
    monkeypatch.setattr(runtime.sys, "platform", "freebsd14")
    monkeypatch.setattr(runtime.settings, "ocr_python_executable", sys.executable)
    popen = Mock()
    direct = Mock()
    monkeypatch.setattr(runtime.subprocess, "Popen", popen)
    monkeypatch.setattr(runtime, "PaddleOCRService", direct)

    with pytest.raises(runtime.OCRConfigurationError, match="OCR_PROCESS_OBSERVATION_UNSUPPORTED"):
        runtime.create_ocr_runtime()

    popen.assert_not_called()
    direct.assert_not_called()


def _install_fake_ocr_process(batch, monkeypatch, *, process=None, observer=None):
    process = process or _FakeOCRProcess()
    observer = observer or _FakeProcessExitObserver()
    launches = []

    def popen(args, **kwargs):
        launches.append((args, kwargs))
        output_dir = Path(args[args.index("--output-dir") + 1])
        (output_dir / "ocr_result.json").write_text(json.dumps(batch.result))
        return process

    monkeypatch.setattr(runtime.subprocess, "Popen", popen)
    monkeypatch.setattr(
        runtime, "_create_process_exit_observer", lambda kind: observer
    )
    return process, launches, observer


def test_cleanup_term_failure_is_scoped_and_finite(batch, monkeypatch):
    process, launches, observer = _install_fake_ocr_process(batch, monkeypatch)
    calls = []

    def killpg(process_id, sig):
        calls.append((process_id, sig))
        if sig == runtime.signal.SIGTERM:
            raise PermissionError("synthetic TERM failure")
        if sig == 0:
            raise ProcessLookupError()

    monkeypatch.setattr(runtime.os, "killpg", killpg)
    service = runtime.SubprocessOCRService(sys.executable)
    result = service.process_keyframes(batch.frames, meeting_id="meeting", job_id="job")

    assert result == batch.result
    assert launches[0][1]["start_new_session"] is True
    assert calls == [
        (process.pid, runtime.signal.SIGTERM),
        (process.pid, runtime.signal.SIGKILL),
        (process.pid, 0),
    ]
    assert process.wait_timeouts == [runtime.PROCESS_REAP_TIMEOUT_SECONDS]
    assert observer.closed
    assert service._result_payload is not None


def test_cleanup_kill_failure_is_unresolved_and_keeps_request_directory(batch, monkeypatch):
    process, _, observer = _install_fake_ocr_process(batch, monkeypatch)
    calls = []

    def killpg(process_id, sig):
        calls.append((process_id, sig))
        if sig == runtime.signal.SIGKILL:
            raise PermissionError("synthetic KILL failure")
        if sig == 0:
            return None  # A remaining process group cannot be treated as gone.

    monkeypatch.setattr(runtime.os, "killpg", killpg)
    monkeypatch.setattr(runtime, "PROCESS_GROUP_EXIT_TIMEOUT_SECONDS", 0)
    service = runtime.SubprocessOCRService(sys.executable)

    with pytest.raises(runtime.OCRRuntimeError, match="OCR_SUBPROCESS_CLEANUP_FAILED") as caught:
        service.process_keyframes(batch.frames, meeting_id="meeting", job_id="job")

    assert caught.value.error_code == "OCR_SUBPROCESS_CLEANUP_FAILED"
    assert getattr(caught.value, runtime.OCR_CLEANUP_PENDING_ATTRIBUTE) is True
    assert service._result_payload is None
    request_dirs = list(batch.attempt.glob(".ocr_runtime_*"))
    assert len(request_dirs) == 1
    assert (request_dirs[0] / "ocr_result.json").is_file()
    assert all(process_id == process.pid for process_id, _ in calls)
    assert process.wait_timeouts == [runtime.PROCESS_REAP_TIMEOUT_SECONDS]
    assert observer.closed


def test_cleanup_final_wait_timeout_is_unresolved(batch, monkeypatch):
    process = _FakeOCRProcess(
        wait_error=subprocess.TimeoutExpired("ocr", runtime.PROCESS_REAP_TIMEOUT_SECONDS)
    )
    _, _, observer = _install_fake_ocr_process(batch, monkeypatch, process=process)
    calls = []

    def killpg(process_id, sig):
        calls.append((process_id, sig))
        if sig == 0:
            raise ProcessLookupError()

    monkeypatch.setattr(runtime.os, "killpg", killpg)
    service = runtime.SubprocessOCRService(sys.executable)

    with pytest.raises(runtime.OCRRuntimeError, match="OCR_SUBPROCESS_CLEANUP_FAILED") as caught:
        service.process_keyframes(batch.frames, meeting_id="meeting", job_id="job")

    assert getattr(caught.value, runtime.OCR_CLEANUP_PENDING_ATTRIBUTE) is True
    assert service._result_payload is None
    assert len(list(batch.attempt.glob(".ocr_runtime_*"))) == 1
    assert calls == [
        (process.pid, runtime.signal.SIGTERM),
        (process.pid, runtime.signal.SIGKILL),
    ]
    assert process.wait_timeouts == [runtime.PROCESS_REAP_TIMEOUT_SECONDS]
    assert observer.closed


@pytest.mark.parametrize("boundary", ["cancel", "pause", "lease-loss"])
def test_unresolved_cleanup_preserves_original_lifecycle_exception(batch, monkeypatch, boundary):
    process, _, observer = _install_fake_ocr_process(
        batch, monkeypatch, observer=_FakeProcessExitObserver(exited=False)
    )
    monkeypatch.setattr(runtime, "PROCESS_TERM_GRACE_SECONDS", 0)
    monkeypatch.setattr(runtime, "PROCESS_KILL_GRACE_SECONDS", 0)
    calls = []

    class Boundary(Exception):
        pass

    original_error = Boundary(boundary)
    checkpoint_calls = 0

    def checkpoint():
        nonlocal checkpoint_calls
        checkpoint_calls += 1
        if checkpoint_calls == 2:
            raise original_error

    def killpg(process_id, sig):
        calls.append((process_id, sig))
        if sig in {runtime.signal.SIGTERM, runtime.signal.SIGKILL}:
            raise PermissionError("synthetic signal failure")

    monkeypatch.setattr(runtime.os, "killpg", killpg)
    service = runtime.SubprocessOCRService(sys.executable, checkpoint=checkpoint)

    with pytest.raises(Boundary) as caught:
        service.process_keyframes(batch.frames, meeting_id="meeting", job_id="job")

    assert caught.value is original_error
    assert getattr(caught.value, runtime.OCR_CLEANUP_PENDING_ATTRIBUTE) is True
    assert service._result_payload is None
    assert len(list(batch.attempt.glob(".ocr_runtime_*"))) == 1
    assert calls == [
        (process.pid, runtime.signal.SIGTERM),
        (process.pid, runtime.signal.SIGKILL),
    ]
    assert process.wait_timeouts == []
    assert observer.closed


def test_unrelated_process_group_is_never_signaled(batch, monkeypatch):
    process, _, _ = _install_fake_ocr_process(batch, monkeypatch)
    calls = []

    def killpg(process_id, sig):
        calls.append((process_id, sig))
        if sig == 0:
            raise ProcessLookupError()

    monkeypatch.setattr(runtime.os, "killpg", killpg)
    runtime.SubprocessOCRService(sys.executable).process_keyframes(
        batch.frames, meeting_id="meeting", job_id="job"
    )

    assert all(process_id == process.pid for process_id, _ in calls)
    assert calls == [
        (process.pid, runtime.signal.SIGTERM),
        (process.pid, runtime.signal.SIGKILL),
        (process.pid, 0),
    ]


def test_request_directory_cleanup_error_does_not_mask_runtime_failure(batch, launch, monkeypatch):
    launch.install("pass")
    monkeypatch.setattr(runtime.shutil, "rmtree", Mock(side_effect=PermissionError("cleanup")))
    with pytest.raises(runtime.OCRRuntimeError, match="OCR_OUTPUT_MISSING"):
        invoke(batch)


@pytest.mark.parametrize("reason", ["pause", "cancel", "lease-lost"])
def test_checkpoint_interrupt_kills_child_group(batch, launch, reason):
    ready, marker = batch.root / "ready", batch.root / "orphan-marker"
    nested = f"import time,pathlib; time.sleep(3); pathlib.Path({str(marker)!r}).touch()"
    launch.install("import subprocess,sys,time,pathlib; "
        f"subprocess.Popen([sys.executable,'-c',{nested!r}]); pathlib.Path({str(ready)!r}).touch(); time.sleep(60)")
    class Boundary(Exception): pass
    def checkpoint():
        if ready.exists(): raise Boundary(reason)
    with pytest.raises(Boundary, match=reason): invoke(batch, checkpoint=checkpoint)
    assert launch.processes[0].returncode is not None
    time.sleep(3.1)
    assert not marker.exists()
    assert not list(batch.attempt.glob('.ocr_runtime_*'))


def test_checkpoint_before_launch_prevents_start(batch, launch):
    launch.install("raise SystemExit(99)")
    with pytest.raises(RuntimeError, match="lease-lost"):
        invoke(batch, checkpoint=Mock(side_effect=RuntimeError("lease-lost")))
    assert not launch.calls
    assert not list(batch.attempt.glob('.ocr_runtime_*'))


def test_inprocess_model_initialization_failure_keeps_retry_contract(batch, monkeypatch):
    from uuid import uuid4
    from app.services import multimodal_pipeline as pipeline

    monkeypatch.setattr(runtime.settings, "ocr_python_executable", None)
    monkeypatch.setattr(runtime, "PaddleOCRService", Mock(side_effect=ModuleNotFoundError("dummy paddle")))
    with pytest.raises(RetryableProcessingError) as caught:
        pipeline.publish_job_ocr(
            meeting_id=str(uuid4()), job_id=str(uuid4()), video_path=batch.root / "unused.mp4",
            output_dir=batch.root / "unused-attempt", storage_client=Mock(), callback_client=Mock(),
            registry_client=Mock(),
            backend_base_url="http://unused", internal_token="dummy-token",
            execution_id="execution", checkpoint=Mock(),
        )
    assert caught.value.error_code == "OCR_MODEL_INITIALIZATION_FAILED"


def test_unconfigured_inprocess_models_keep_current_error_code(batch, monkeypatch):
    from uuid import uuid4
    from app.services import multimodal_pipeline as pipeline

    monkeypatch.setattr(runtime.settings, "ocr_python_executable", None)
    monkeypatch.setattr(runtime.settings, "ocr_recognition_model_dir", None)
    with pytest.raises(NonRetryableProcessingError) as caught:
        pipeline.publish_job_ocr(
            meeting_id=str(uuid4()), job_id=str(uuid4()), video_path=batch.root / "unused.mp4",
            output_dir=batch.root / "unused-attempt", storage_client=Mock(), callback_client=Mock(),
            registry_client=Mock(),
            backend_base_url="http://unused", internal_token="dummy-token",
            execution_id="execution", checkpoint=Mock(),
        )
    assert caught.value.error_code == "OCR_LOCAL_MODELS_REQUIRED"


def test_runner_constructs_one_service_and_processes_batch(batch, monkeypatch):
    out = batch.attempt / ".ocr_runtime_runner"
    out.mkdir()
    service = Mock()
    service.process_keyframes.return_value = batch.result
    service.save_ocr_result.side_effect = lambda result, output: (output / "ocr_result.json").write_text(json.dumps(result))
    factory = Mock(return_value=service)
    monkeypatch.setattr("app.services.paddle_ocr_service.PaddleOCRService", factory)
    args = ["--input-dir", str(batch.frames), "--output-dir", str(out),
            "--recognition-model-dir", batch.models[0], "--detection-model-dir", batch.models[1],
            "--device", "cpu", "--meeting-id", "meeting", "--job-id", "job"]
    assert runner.main(args) == 0
    factory.assert_called_once()
    service.process_keyframes.assert_called_once_with(batch.frames, meeting_id="meeting", job_id="job")
    assert json.loads((out / "ocr_result.json").read_text()) == batch.result
    assert runner.main(args) == 2
    assert not (out / "ocr_error.json").exists()


def test_runner_error_file_for_missing_dependency(batch, monkeypatch):
    out = batch.attempt / ".ocr_runtime_dependency"
    out.mkdir()
    monkeypatch.setattr("app.services.paddle_ocr_service.PaddleOCRService", Mock(side_effect=ModuleNotFoundError("paddle")))
    assert runner.main(["--input-dir", str(batch.frames), "--output-dir", str(out),
        "--recognition-model-dir", batch.models[0], "--detection-model-dir", batch.models[1],
        "--device", "cpu"]) == 1
    assert json.loads((out / "ocr_error.json").read_text()) == {"code": "OCR_DEPENDENCY_MISSING"}


@pytest.mark.parametrize(
    ("failure", "expected_code"),
    [
        (OSError, "OCR_INITIALIZATION_FAILED"),
        (FileNotFoundError, "OCR_MANIFEST_INVALID"),
        (PermissionError, "OCR_MANIFEST_INVALID"),
        (ValueError, "OCR_MANIFEST_INVALID"),
    ],
)
def test_runner_preserves_manifest_vs_retryable_io_classification(
    batch, monkeypatch, failure, expected_code
):
    out = batch.attempt / f".ocr_runtime_{failure.__name__}"
    out.mkdir()
    service = Mock()
    service.process_keyframes.side_effect = failure("synthetic failure")
    monkeypatch.setattr("app.services.paddle_ocr_service.PaddleOCRService", Mock(return_value=service))
    args = ["--input-dir", str(batch.frames), "--output-dir", str(out),
            "--recognition-model-dir", batch.models[0], "--detection-model-dir", batch.models[1],
            "--device", "cpu"]

    assert runner.main(args) == 1
    assert json.loads((out / "ocr_error.json").read_text()) == {"code": expected_code}


def test_real_entrypoint_in_dependency_free_python_reports_missing_dependency(batch, monkeypatch):
    original = subprocess.Popen
    def dependency_free(args, **kwargs):
        return original([sys.executable, "-S", *args[1:]], **kwargs)
    monkeypatch.setattr(runtime.subprocess, "Popen", dependency_free)
    with pytest.raises(runtime.OCRConfigurationError, match="OCR_DEPENDENCY_MISSING"):
        invoke(batch)


def test_oversize_json_has_specific_error(batch, launch):
    launch.install("import sys,pathlib; out=pathlib.Path(sys.argv[sys.argv.index('--output-dir')+1]); "
                   "(out/'ocr_result.json').open('wb').truncate(32*1024*1024+1)")
    with pytest.raises(runtime.OCRRuntimeError, match="OCR_OUTPUT_TOO_LARGE"):
        invoke(batch)


def test_detection_coordinates_match_existing_direct_schema(batch, launch):
    batch.result["slides"][0]["detections"][0]["bounding_box"] = [-1, -1, 20, 10]
    launch.install(child_json(batch.result))
    _, result = invoke(batch)
    assert result["slides"][0]["detections"][0]["bounding_box"] == [-1, -1, 20, 10]


def test_pipeline_passes_checkpoint_to_selected_runtime_and_keeps_publication_order(batch, monkeypatch):
    from uuid import uuid4
    from app.services import multimodal_pipeline as pipeline
    selected, checkpoint = object(), Mock()
    factory = Mock(return_value=selected)
    monkeypatch.setattr(runtime, "create_ocr_runtime", factory)
    local = Mock(side_effect=RuntimeError("stop before publication"))
    monkeypatch.setattr(pipeline, "run_local_multimodal", local)
    storage, callback = Mock(), Mock()
    with pytest.raises(RuntimeError, match="stop before publication"):
        pipeline.publish_job_ocr(meeting_id=str(uuid4()), job_id=str(uuid4()),
            video_path=batch.root / "unused.mp4", output_dir=batch.root / "unused-attempt",
            storage_client=storage, callback_client=callback, registry_client=Mock(),
            backend_base_url="http://unused",
            internal_token="test-only", execution_id="execution", checkpoint=checkpoint)
    factory.assert_called_once_with(checkpoint=checkpoint)
    assert local.call_args.kwargs["ocr_service"] is selected
    assert local.call_args.kwargs["checkpoint"] is checkpoint
    storage.upload_file.assert_not_called()
    callback.send_ocr_metadata.assert_not_called()


@pytest.mark.skipif(
    os.environ.get("SMARTREC_RUN_NATIVE_OCR_SMOKE") != "1",
    reason="requires explicit opt-in and existing local OCR models",
)
def test_native_ocr_runtime_smoke(tmp_path, monkeypatch):
    """Run one real CPU inference through the configured isolated OCR venv."""
    monkeypatch.setenv("SMARTREC_WORKSPACE_ROOT", str(tmp_path))
    runtime.validate_models(
        runtime.settings.ocr_recognition_model_dir,
        runtime.settings.ocr_detection_model_dir,
    )
    service = runtime.create_ocr_runtime()
    if not isinstance(service, runtime.SubprocessOCRService):
        pytest.fail("Native smoke requires OCR_PYTHON_EXECUTABLE to select the OCR venv")

    frames = tmp_path / "native-smoke" / "keyframes"
    version = frames / "versions/run_native_smoke"
    version.mkdir(parents=True)
    image_path = version / "slide_0001.jpg"
    subprocess.run(
        [str(service.executable), "-c",
         "import cv2,numpy as np,sys; "
         "assert cv2.imwrite(sys.argv[1], np.full((96,160,3),255,dtype=np.uint8))",
         str(image_path)],
        check=True, shell=False,
        env={"HOME": str(tmp_path), "TMPDIR": str(tmp_path), "PYTHONNOUSERSITE": "1"},
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        timeout=30,
    )
    manifest = {
        "schema_version": "1.1", "source_video": "native-smoke.mp4",
        "total_keyframes": 1, "keyframes": [{
            "slide_id": "slide_0001", "image_path": image_path.name,
            "timestamp_ms": 0, "occurrences_ms": [0],
            "timestamp_basis": "sample_target",
        }],
    }
    (version / "manifest.json").write_text(json.dumps(manifest))
    (frames / "current.json").write_text(json.dumps({
        "schema_version": "1.0", "run_id": "run_native_smoke",
        "manifest_path": "versions/run_native_smoke/manifest.json",
    }))
    result = service.process_keyframes(
        frames, meeting_id="native-smoke-meeting", job_id="native-smoke-job"
    )
    assert result["keyframe_run_id"] == "run_native_smoke"
    assert result["total_slides"] == 1
    assert result["slides"][0]["status"] in {"SUCCESS", "NO_TEXT_DETECTED"}


@pytest.mark.skipif(
    os.environ.get("SMARTREC_RUN_NATIVE_OCR_SMOKE") != "1",
    reason="requires explicit opt-in and existing local OCR models",
)
def test_native_ocr_runtime_recognizes_synthetic_text(tmp_path, monkeypatch):
    """Recognize known text with the configured OCR venv and local models."""
    monkeypatch.setenv("SMARTREC_WORKSPACE_ROOT", str(tmp_path))
    runtime.validate_models(
        runtime.settings.ocr_recognition_model_dir,
        runtime.settings.ocr_detection_model_dir,
    )
    service = runtime.create_ocr_runtime()
    if not isinstance(service, runtime.SubprocessOCRService):
        pytest.fail("Native smoke requires OCR_PYTHON_EXECUTABLE to select the OCR venv")

    frames = tmp_path / "native-text-smoke" / "keyframes"
    version = frames / "versions/run_native_text_smoke"
    version.mkdir(parents=True)
    image_path = version / "slide_0001.jpg"
    subprocess.run(
        [str(service.executable), "-c",
         "import cv2,numpy as np,sys; "
         "image=np.full((500,1900,3),255,dtype=np.uint8); "
         "cv2.putText(image,'OCR TEST 123',(80,330),cv2.FONT_HERSHEY_SIMPLEX,4.2,"
         "(0,0,0),10,cv2.LINE_AA); assert cv2.imwrite(sys.argv[1],image)",
         str(image_path)],
        check=True, shell=False,
        env={"HOME": str(tmp_path), "TMPDIR": str(tmp_path), "PYTHONNOUSERSITE": "1"},
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        timeout=30,
    )
    manifest = {
        "schema_version": "1.1", "source_video": "native-text-smoke.mp4",
        "total_keyframes": 1, "keyframes": [{
            "slide_id": "slide_0001", "image_path": image_path.name,
            "timestamp_ms": 0, "occurrences_ms": [0],
            "timestamp_basis": "sample_target",
        }],
    }
    (version / "manifest.json").write_text(json.dumps(manifest))
    (frames / "current.json").write_text(json.dumps({
        "schema_version": "1.0", "run_id": "run_native_text_smoke",
        "manifest_path": "versions/run_native_text_smoke/manifest.json",
    }))

    result = service.process_keyframes(
        frames, meeting_id="native-text-smoke-meeting", job_id="native-text-smoke-job"
    )

    assert result["keyframe_run_id"] == "run_native_text_smoke"
    assert result["total_slides"] == 1
    slide = result["slides"][0]
    assert slide["status"] == "SUCCESS"
    assert slide["slide_id"] == "slide_0001"
    assert slide["timestamp_ms"] == 0
    assert slide["occurrences_ms"] == [0]
    assert slide["timestamp_basis"] == "sample_target"
    assert "ocrtest123" in "".join(slide["text"].split()).casefold()
    expected_source = capture_local_source(
        tmp_path, image_path, "native-text-smoke-meeting", "native-text-smoke-job"
    )
    assert slide["image_source"] == expected_source.to_dict()
    height, width = 500, 1900
    assert slide["detections"]
    for detection in slide["detections"]:
        confidence = detection["confidence"]
        x1, y1, x2, y2 = detection["bounding_box"]
        assert math.isfinite(confidence) and 0 <= confidence <= 1
        assert 0 <= x1 < x2 <= width
        assert 0 <= y1 < y2 <= height
