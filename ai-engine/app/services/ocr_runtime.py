"""Select in-process OCR or a bounded, job-scoped OCR batch subprocess."""

import errno
import json
import logging
import math
import os
from pathlib import Path
import select
import shutil
import signal
import stat
import subprocess
import sys
import tempfile
import time

from app.core.config import settings
from app.core.path_security import get_workspace_root
from app.services.artifact_provenance import (
    capture_local_source, verify_local_source, workspace_file,
)
from app.services.paddle_ocr_service import PaddleOCRService
from app.services.ocr_postprocessor import OCRPostProcessor
from app.workers.processing_errors import NonRetryableProcessingError, RetryableProcessingError

MAX_OUTPUT_BYTES = 32 * 1024 * 1024
MAX_TIMEOUT_SECONDS = 3600
PROCESS_POLL_INTERVAL_SECONDS = 0.05
PROCESS_TERM_GRACE_SECONDS = 1.0
PROCESS_KILL_GRACE_SECONDS = 2.0
PROCESS_REAP_TIMEOUT_SECONDS = 1.0
PROCESS_GROUP_EXIT_TIMEOUT_SECONDS = 3.0
OCR_CLEANUP_PENDING_ATTRIBUTE = "_smartrec_ocr_cleanup_pending"
logger = logging.getLogger("smartrec.ocr_runtime")


class OCRResultSizeError(ValueError):
    pass


class OCRConfigurationError(NonRetryableProcessingError):
    def __init__(self, code):
        # Backend already recognizes VALIDATION_ERROR as terminal. Keep its API.
        super().__init__("VALIDATION_ERROR", code)
        self.ocr_code = code


class OCRRuntimeError(RetryableProcessingError):
    def __init__(self, code, returncode=None):
        message = code if returncode is None else f"{code}: exit={returncode}"
        super().__init__(message, error_code=code)
        self.ocr_code = code
        self.returncode = returncode


class _OCRSubprocessCleanupError(OCRRuntimeError):
    def __init__(self):
        super().__init__("OCR_SUBPROCESS_CLEANUP_FAILED")


def _process_observer_kind(platform_name=None, *, os_module=os, select_module=select):
    """Select only process-exit APIs present on the target operating system."""
    platform_name = sys.platform if platform_name is None else platform_name
    if platform_name.startswith("linux") and all(
        hasattr(os_module, name)
        for name in ("waitid", "P_PID", "WEXITED", "WNOHANG", "WNOWAIT")
    ):
        return "waitid"
    if platform_name == "darwin" and all(
        hasattr(select_module, name)
        for name in (
            "kqueue", "kevent", "KQ_FILTER_PROC", "KQ_EV_ADD", "KQ_EV_ONESHOT",
            "KQ_EV_ERROR", "KQ_NOTE_EXIT",
        )
    ):
        return "kqueue"
    raise OCRConfigurationError("OCR_PROCESS_OBSERVATION_UNSUPPORTED")


class _WaitIdProcessExitObserver:
    """Linux child observer using WNOWAIT so the child PID is not released."""
    def __init__(self, *, os_module=os):
        self._os = os_module
        self.pid = None
        self.registered = False
        self.identity_pinned = True

    def register(self, process):
        self.pid = process.pid
        self.registered = True

    def wait(self, timeout):
        if not self.registered:
            raise _OCRSubprocessCleanupError()
        deadline = time.monotonic() + max(0.0, timeout)
        while True:
            try:
                info = self._os.waitid(
                    self._os.P_PID, self.pid,
                    self._os.WEXITED | self._os.WNOHANG | self._os.WNOWAIT,
                )
            except (ChildProcessError, OSError) as exc:
                if isinstance(exc, ChildProcessError) or getattr(exc, "errno", None) == errno.ECHILD:
                    self.identity_pinned = False
                logger.error("OCR child identity check failed error=%s", type(exc).__name__)
                raise _OCRSubprocessCleanupError() from exc
            if info is not None and info.si_pid == self.pid:
                return True
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return False
            time.sleep(min(PROCESS_POLL_INTERVAL_SECONDS, remaining))

    def close(self):
        pass


class _KqueueProcessExitObserver:
    """macOS process observer; NOTE_EXIT is delivered without reaping the child."""
    def __init__(self, *, select_module=select):
        self._select = select_module
        self._queue = self._select.kqueue()
        self.pid = None
        self.registered = False
        self.identity_pinned = True
        self._exited = False

    def _consume(self, events):
        for event in events:
            if (event.ident != self.pid or event.filter != self._select.KQ_FILTER_PROC):
                continue
            if event.flags & self._select.KQ_EV_ERROR:
                if event.data == errno.ESRCH:
                    self.identity_pinned = False
                logger.error("OCR kqueue process observation failed errno=%s", event.data)
                raise _OCRSubprocessCleanupError()
            if event.fflags & self._select.KQ_NOTE_EXIT:
                self._exited = True
        return self._exited

    def register(self, process):
        self.pid = process.pid
        change = self._select.kevent(
            self.pid,
            filter=self._select.KQ_FILTER_PROC,
            flags=self._select.KQ_EV_ADD | self._select.KQ_EV_ONESHOT,
            fflags=self._select.KQ_NOTE_EXIT,
        )
        try:
            # kqueue evaluates a filter at registration, so an already-exited
            # but unreaped child is reported here instead of being missed.
            events = self._queue.control([change], 1, 0)
        except OSError as exc:
            if getattr(exc, "errno", None) == errno.ESRCH:
                self.identity_pinned = False
            logger.error("OCR kqueue registration failed error=%s", type(exc).__name__)
            raise _OCRSubprocessCleanupError() from exc
        self.registered = True
        self._consume(events)

    def wait(self, timeout):
        if not self.registered:
            raise _OCRSubprocessCleanupError()
        if self._exited:
            return True
        deadline = time.monotonic() + max(0.0, timeout)
        while True:
            remaining = max(0.0, deadline - time.monotonic())
            try:
                events = self._queue.control(None, 1, remaining)
            except InterruptedError:
                if time.monotonic() >= deadline:
                    return False
                continue
            except OSError as exc:
                if getattr(exc, "errno", None) == errno.ESRCH:
                    self.identity_pinned = False
                logger.error("OCR kqueue wait failed error=%s", type(exc).__name__)
                raise _OCRSubprocessCleanupError() from exc
            if self._consume(events):
                return True
            if time.monotonic() >= deadline:
                return False

    def close(self):
        try:
            self._queue.close()
        except OSError as exc:
            logger.warning("OCR kqueue close failed error=%s", type(exc).__name__)


def _create_process_exit_observer(kind, *, os_module=os, select_module=select):
    if kind == "waitid":
        return _WaitIdProcessExitObserver(os_module=os_module)
    if kind == "kqueue":
        return _KqueueProcessExitObserver(select_module=select_module)
    raise OCRConfigurationError("OCR_PROCESS_OBSERVATION_UNSUPPORTED")


def _wait_for_process_group_exit(process_id, timeout):
    """Confirm the dedicated OCR process group is gone without signaling a stale ID."""
    deadline = time.monotonic() + max(0.0, timeout)
    while True:
        try:
            os.killpg(process_id, 0)
        except ProcessLookupError:
            return True
        except PermissionError:
            # A group that cannot be inspected cannot be treated as safely gone.
            pass
        except OSError as exc:
            logger.error("OCR process-group check failed error=%s", type(exc).__name__)
            raise _OCRSubprocessCleanupError() from exc
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return False
        time.sleep(min(PROCESS_POLL_INTERVAL_SECONDS, remaining))


def _mark_cleanup_pending(error):
    """Attach a job-local cleanup signal without wrapping lifecycle exceptions."""
    try:
        setattr(error, OCR_CLEANUP_PENDING_ATTRIBUTE, True)
    except Exception as exc:
        logger.error("OCR cleanup-pending marker failed error=%s", type(exc).__name__)


def validate_models(recognition, detection):
    if not recognition or not detection:
        raise OCRConfigurationError("OCR_LOCAL_MODELS_REQUIRED")
    for directory in (recognition, detection):
        path = Path(directory).expanduser()
        if not path.is_dir() or any(not (path / name).is_file() for name in (
            "inference.json", "inference.pdiparams", "inference.yml",
        )):
            raise OCRConfigurationError("OCR_LOCAL_MODEL_MISSING")


def workspace_directory(path):
    root = get_workspace_root().resolve(strict=True)
    requested = Path(path)
    if ".." in requested.parts:
        raise ValueError("Workspace traversal is not allowed")
    requested = requested.absolute()
    relative = requested.relative_to(root)
    if not relative.parts or ".." in relative.parts:
        raise ValueError("Use a dedicated directory inside the workspace")
    current = root
    for part in relative.parts:
        current = current / part
        if current.is_symlink():
            raise ValueError("Workspace symlinks are not allowed")
    if not requested.is_dir():
        raise ValueError("Workspace directory must exist")
    return requested


def read_bounded_json(path, limit=MAX_OUTPUT_BYTES):
    root = get_workspace_root().resolve(strict=True)
    safe = workspace_file(root, Path(path).absolute().relative_to(root).as_posix())
    fd = os.open(safe, os.O_RDONLY | os.O_NOFOLLOW)
    with os.fdopen(fd, "rb") as stream:
        info = os.fstat(stream.fileno())
        if not stat.S_ISREG(info.st_mode):
            raise ValueError("OCR JSON is not a regular file")
        if info.st_size > limit:
            raise OCRResultSizeError("OCR JSON exceeds the size limit")
        data = stream.read(limit + 1)
    if len(data) > limit:
        raise OCRResultSizeError("OCR JSON exceeds the size limit")

    def unique_object(pairs):
        value = {}
        for key, item in pairs:
            if key in value:
                raise ValueError("Duplicate JSON key")
            value[key] = item
        return value

    def invalid_constant(value):
        raise ValueError("Non-finite JSON number")

    return json.loads(data, object_pairs_hook=unique_object, parse_constant=invalid_constant)


def _bounded_json_bytes(value):
    payload = json.dumps(
        value, ensure_ascii=False, allow_nan=False, separators=(",", ":")
    ).encode("utf-8")
    if len(payload) > MAX_OUTPUT_BYTES:
        raise OCRResultSizeError("OCR JSON exceeds the size limit")
    return payload


def _child_environment(root, request_dir, project):
    """Pass only the settings needed by the isolated OCR process."""
    return {
        "SMARTREC_OCR_SUBPROCESS": "1",
        "SMARTREC_WORKSPACE_ROOT": str(root),
        "PYTHONPATH": str(project),
        "PYTHONNOUSERSITE": "1",
        "PYTHONDONTWRITEBYTECODE": "1",
        "PYTHONUNBUFFERED": "1",
        "HOME": str(request_dir),
        "TMPDIR": str(request_dir),
        "OCR_ENABLE_MKLDNN": str(settings.ocr_enable_mkldnn),
        "OCR_CPU_THREADS": str(settings.ocr_cpu_threads),
        "PADDLE_PDX_DISABLE_MODEL_SOURCE_CHECK": "True",
    }


def _cleanup_private_directory(path, parent):
    """Remove only the request directory created by this call; never follow links."""
    try:
        if (path.parent != parent
                or not path.name.startswith((".ocr_runtime_", ".ocr_manifest_"))
                or workspace_directory(parent) != parent):
            return
        if path.is_symlink():
            path.unlink()
        elif path.exists():
            if path.is_dir():
                shutil.rmtree(path)
            else:
                path.unlink()
    except Exception as exc:
        # Cleanup must not replace the original OCR or lifecycle exception.
        logger.warning(
            "OCR request cleanup failed error=%s", type(exc).__name__
        )


def _load_bounded_keyframe_manifest(output_dir):
    """Run the current validator against a bounded snapshot, then check live inputs."""
    root = get_workspace_root().resolve(strict=True)
    output = workspace_directory(output_dir)
    pointer_path = output / "current.json"
    pointer = read_bounded_json(pointer_path)
    if not isinstance(pointer, dict) or not isinstance(pointer.get("manifest_path"), str):
        raise ValueError("Invalid keyframe pointer")
    run_id = pointer.get("run_id")
    if (not isinstance(run_id, str) or not run_id.startswith("run_")
            or Path(run_id).name != run_id or "\x00" in run_id):
        raise ValueError("Invalid keyframe run identity")
    manifest_relative = f"versions/{run_id}/manifest.json"
    if pointer.get("manifest_path") != manifest_relative:
        raise ValueError("Unexpected manifest path in pointer")
    manifest_path = output / manifest_relative
    bounded_manifest = read_bounded_json(manifest_path)

    snapshot_dir = Path(tempfile.mkdtemp(prefix=".ocr_manifest_", dir=output.parent))
    try:
        snapshot_version = snapshot_dir / "versions" / run_id
        snapshot_version.mkdir(parents=True, exist_ok=False)
        for path, payload in (
            (snapshot_dir / "current.json", _bounded_json_bytes(pointer)),
            (snapshot_version / "manifest.json", _bounded_json_bytes(bounded_manifest)),
        ):
            with path.open("xb") as stream:
                stream.write(payload)
        manifest, snapshot_images = PaddleOCRService.load_keyframe_manifest(snapshot_dir)
        loaded_manifest = dict(manifest)
        loaded_run_id = loaded_manifest.pop("_keyframe_run_id", None)
        if loaded_run_id != run_id or loaded_manifest != bounded_manifest:
            raise ValueError("Keyframe manifest changed during validation")
        if (read_bounded_json(pointer_path) != pointer
                or read_bounded_json(manifest_path) != bounded_manifest):
            raise ValueError("Keyframe manifest changed during validation")
        original_images = []
        for path in snapshot_images:
            original = manifest_path.parent / path.name
            if original.is_symlink():
                raise PermissionError("Keyframe symlink is not allowed.")
            resolved = original.resolve(strict=False)
            if manifest_path.parent not in resolved.parents:
                raise PermissionError("Keyframe escapes its manifest directory.")
            original_images.append(resolved)
        return manifest, original_images
    finally:
        _cleanup_private_directory(snapshot_dir, output.parent)


def validate_result(result, manifest, sources, meeting_id, job_id):
    """Check the unchanged raw OCR schema and bind every slide to input evidence."""
    if not isinstance(result, dict) or result.get("schema_version") != "1.0":
        raise ValueError("Invalid OCR result schema")
    if (result.get("keyframe_run_id") != manifest["_keyframe_run_id"]
            or result.get("source_video") != manifest["source_video"]):
        raise ValueError("OCR result belongs to another extraction run")
    slides = result.get("slides")
    if not isinstance(slides, list) or len(slides) != len(manifest["keyframes"]):
        raise ValueError("OCR slide count differs from input")
    for slide, item, source in zip(slides, manifest["keyframes"], sources):
        if not isinstance(slide, dict) or any(slide.get(key) != item[key] for key in (
            "slide_id", "timestamp_ms", "occurrences_ms",
        )) or slide.get("timestamp_basis") != item.get("timestamp_basis", "sample_target"):
            raise ValueError("OCR slide identity differs from input")
        if slide.get("status") not in {"SUCCESS", "NO_TEXT_DETECTED", "FAILED"}:
            raise ValueError("Invalid OCR status")
        if not isinstance(slide.get("text"), str) or not isinstance(slide.get("detections"), list):
            raise ValueError("Invalid OCR text/detections")
        for detection in slide["detections"]:
            if not isinstance(detection, dict) or not isinstance(detection.get("text"), str):
                raise ValueError("Invalid OCR detection")
            score, box = detection.get("confidence"), detection.get("bounding_box")
            if (isinstance(score, bool) or not isinstance(score, (int, float))
                    or not math.isfinite(score) or not 0 <= score <= 1
                    or not isinstance(box, list) or len(box) != 4
                    or any(type(v) is not int for v in box)
                    or box[2] <= box[0] or box[3] <= box[1]):
                raise ValueError("Invalid OCR detection coordinates/confidence")
        status = slide["status"]
        if status == "FAILED":
            if (not isinstance(slide.get("error"), dict)
                    or not isinstance(slide["error"].get("code"), str)
                    or slide.get("image_source") is not None):
                raise ValueError("Invalid failed OCR slide")
        else:
            if slide.get("error") is not None:
                raise ValueError("Successful OCR contains an error")
            if status == "NO_TEXT_DETECTED" and (slide["text"] or slide["detections"]):
                raise ValueError("No-text OCR contains invented detections")
            if status == "SUCCESS" and not slide["detections"]:
                raise ValueError("Successful OCR has no detections")
            expected = source.to_dict() if meeting_id is not None and source else None
            if slide.get("image_source") != expected:
                raise ValueError("OCR image provenance differs from input")
    for key, expected in (
        ("total_slides", len(slides)),
        ("successful_slides", sum(s["status"] == "SUCCESS" for s in slides)),
        ("failed_slides", sum(s["status"] == "FAILED" for s in slides)),
    ):
        if type(result.get(key)) is not int or result[key] != expected:
            raise ValueError("Invalid OCR result counters")
    # Reuse current postprocessor validation without changing the raw result.
    OCRPostProcessor.process_ocr_result(result)
    return result


def create_ocr_runtime(*, checkpoint=lambda: None):
    if settings.ocr_python_executable and settings.ocr_python_executable.strip():
        validate_models(settings.ocr_recognition_model_dir, settings.ocr_detection_model_dir)
        return SubprocessOCRService(
            settings.ocr_python_executable.strip(), checkpoint=checkpoint
        )
    # Keep current in-process initialization and error classification unchanged.
    return PaddleOCRService(
        settings.ocr_recognition_model_dir, device=settings.ocr_device,
        detection_model_dir=settings.ocr_detection_model_dir,
    )


class SubprocessOCRService:
    def __init__(self, executable, *, checkpoint=lambda: None, timeout_seconds=None):
        # Keep the venv symlink path: resolving it would select the base Python.
        self.executable = Path(executable).expanduser().absolute()
        if not self.executable.is_file() or not os.access(self.executable, os.X_OK):
            raise OCRConfigurationError("OCR_PYTHON_EXECUTABLE_INVALID")
        if timeout_seconds is not None and (
            not math.isfinite(timeout_seconds) or not 0 < timeout_seconds <= MAX_TIMEOUT_SECONDS
        ):
            raise OCRConfigurationError("OCR_TIMEOUT_CONFIGURATION_INVALID")
        # Fail before any OCR child can be started if this interpreter has no
        # non-reaping process-exit observer for its operating system.
        self._process_observer_kind = _process_observer_kind()
        self.checkpoint = checkpoint
        self.timeout_seconds = timeout_seconds

    @staticmethod
    def _stop(process, observer):
        """Stop and reap the child, confirming its dedicated group is gone.

        Both supported observers report exit without reaping. If observer
        registration failed while the Popen child is still owned and unreaped,
        TERM and KILL are sent back-to-back before the bounded reap.
        """
        process_id = process.pid
        if not observer.identity_pinned:
            raise _OCRSubprocessCleanupError()
        observed = observer.registered
        if observed:
            try:
                observer.wait(0)
            except _OCRSubprocessCleanupError:
                if not observer.identity_pinned:
                    raise
                # The current Popen child has not been waited on or polled, so
                # its unreaped PID still pins the dedicated process group.
                observed = False
        try:
            os.killpg(process_id, signal.SIGTERM)
        except ProcessLookupError:
            pass
        except OSError as exc:
            logger.warning("OCR process-group TERM failed error=%s", type(exc).__name__)

        exited = False
        if observed:
            try:
                exited = observer.wait(PROCESS_TERM_GRACE_SECONDS)
            except _OCRSubprocessCleanupError:
                if not observer.identity_pinned:
                    raise
                observed = False
        # Always send KILL while the leader is unreaped. On macOS, kqueue
        # provides non-reaping exit observation; no post-reap signals are used.
        try:
            os.killpg(process_id, signal.SIGKILL)
        except ProcessLookupError:
            pass
        except OSError as exc:
            logger.warning("OCR process-group KILL failed error=%s", type(exc).__name__)

        if observed and not exited:
            exited = observer.wait(PROCESS_KILL_GRACE_SECONDS)
        if observed and not exited:
            raise _OCRSubprocessCleanupError()

        try:
            return_code = process.wait(timeout=PROCESS_REAP_TIMEOUT_SECONDS)
        except subprocess.TimeoutExpired as exc:
            logger.error("OCR child reap timed out")
            raise _OCRSubprocessCleanupError() from exc
        except (ChildProcessError, OSError) as exc:
            logger.error("OCR child reap failed error=%s", type(exc).__name__)
            raise _OCRSubprocessCleanupError() from exc
        observer.identity_pinned = False

        # Do not signal after reaping: a vanished PGID could be reused. If any
        # group member remains, keep the request area and fail this batch.
        if not _wait_for_process_group_exit(process_id, PROCESS_GROUP_EXIT_TIMEOUT_SECONDS):
            logger.error("OCR process group remains after child reaping")
            raise _OCRSubprocessCleanupError()
        return return_code

    @staticmethod
    def load_keyframe_manifest(output_dir):
        """Keep the current pipeline's service-class manifest-loader contract."""
        return _load_bounded_keyframe_manifest(output_dir)

    def process_keyframes(self, output_dir, meeting_id=None, job_id=None):
        self._save_directory = None
        self._result_payload = None
        if (meeting_id is None) != (job_id is None):
            raise OCRConfigurationError("OCR_SCOPE_REQUIRED")
        validate_models(settings.ocr_recognition_model_dir, settings.ocr_detection_model_dir)
        root = get_workspace_root().resolve(strict=True)
        output = workspace_directory(output_dir)
        manifest, images = self.load_keyframe_manifest(output)
        pointer_path = output / "current.json"
        pointer = read_bounded_json(pointer_path)
        run_id = manifest.get("_keyframe_run_id")
        expected_manifest_path = f"versions/{run_id}/manifest.json"
        if pointer.get("run_id") != run_id or pointer.get("manifest_path") != expected_manifest_path:
            raise ValueError("Keyframe pointer changed after validation")
        manifest_path = output / expected_manifest_path
        bounded_manifest = read_bounded_json(manifest_path)
        validated_manifest = dict(manifest)
        validated_manifest.pop("_keyframe_run_id", None)
        if bounded_manifest != validated_manifest:
            raise ValueError("Keyframe manifest changed after validation")
        scope = (str(meeting_id), str(job_id))
        snapshot = [capture_local_source(root, pointer_path, *scope),
                    capture_local_source(root, manifest_path, *scope)]
        sources = [capture_local_source(root, image, *scope) if image.is_file() else None for image in images]
        snapshot.extend(source for source in sources if source is not None)
        request_dir = Path(tempfile.mkdtemp(prefix=".ocr_runtime_", dir=output.parent))
        project = str(Path(__file__).resolve().parents[2])
        args = [str(self.executable), "-m", "app.services.ocr_subprocess_runner",
                "--input-dir", str(output), "--output-dir", str(request_dir),
                "--recognition-model-dir", str(Path(settings.ocr_recognition_model_dir).expanduser().absolute()),
                "--detection-model-dir", str(Path(settings.ocr_detection_model_dir).expanduser().absolute()),
                "--device", settings.ocr_device]
        if meeting_id is not None:
            args.extend(["--meeting-id", str(meeting_id), "--job-id", str(job_id)])
        env = _child_environment(root, request_dir, project)
        timeout = self.timeout_seconds or min(MAX_TIMEOUT_SECONDS, 120 + 30 * len(images))
        try:
            observer = _create_process_exit_observer(self._process_observer_kind)
        except BaseException:
            _cleanup_private_directory(request_dir, output.parent)
            raise
        process = None
        cleanup_attempted = False
        cleanup_pending = False
        active_error = None
        try:
            self.checkpoint()
            try:
                process = subprocess.Popen(args, cwd=project, env=env, shell=False,
                                           start_new_session=True, stdout=subprocess.DEVNULL,
                                           stderr=subprocess.DEVNULL)
            except OSError as exc:
                raise OCRConfigurationError("OCR_PYTHON_EXECUTABLE_INVALID") from exc
            try:
                observer.register(process)
            except _OCRSubprocessCleanupError as exc:
                raise OCRRuntimeError("OCR_PROCESS_OBSERVATION_FAILED") from exc
            deadline = time.monotonic() + timeout
            while True:
                self.checkpoint()
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise OCRRuntimeError("OCR_SUBPROCESS_TIMEOUT")
                if observer.wait(min(1, remaining)):
                    break
            self.checkpoint()
            # Stop and confirm the dedicated session before accepting output.
            cleanup_attempted = True
            try:
                code = self._stop(process, observer)
            except BaseException:
                cleanup_pending = True
                raise
            process = None
            if code:
                error_file = request_dir / "ocr_error.json"
                try:
                    error = read_bounded_json(error_file, 4096)
                except (OSError, ValueError):
                    error = {}
                error_code = error.get("code") if isinstance(error, dict) else None
                if error_code == "OCR_MANIFEST_INVALID":
                    raise NonRetryableProcessingError(
                        "OCR_MANIFEST_INVALID", "OCR keyframe manifest is invalid"
                    )
                if error_code in {
                    "OCR_DEPENDENCY_MISSING", "OCR_LOCAL_MODEL_MISSING",
                    "OCR_LOCAL_MODELS_REQUIRED", "OCR_RUNTIME_CONFIGURATION_INVALID",
                    "OCR_PYTHON_EXECUTABLE_INVALID", "OCR_SCOPE_REQUIRED",
                }:
                    raise OCRConfigurationError(error_code)
                if error_code in {"OCR_INITIALIZATION_FAILED", "OCR_OUTPUT_TOO_LARGE"}:
                    raise OCRRuntimeError(error_code, returncode=code)
                raise OCRRuntimeError("OCR_SUBPROCESS_EXIT", returncode=code)
            target = request_dir / "ocr_result.json"
            if not target.exists() and not target.is_symlink():
                raise OCRRuntimeError("OCR_OUTPUT_MISSING")
            result = read_bounded_json(target, MAX_OUTPUT_BYTES)
            for source in snapshot:
                verify_local_source(root, source, *scope)
            validate_result(result, manifest, sources, meeting_id, job_id)
            self._save_directory = output.parent
            self._result_payload = json.dumps(result, ensure_ascii=False, allow_nan=False, indent=2).encode()
            return result
        except OCRResultSizeError as exc:
            raise OCRRuntimeError("OCR_OUTPUT_TOO_LARGE") from exc
        except (OSError, ValueError, TypeError, KeyError, OverflowError) as exc:
            raise OCRRuntimeError("OCR_OUTPUT_INVALID") from exc
        except BaseException as exc:
            active_error = exc
            raise
        finally:
            try:
                if process is not None and not cleanup_attempted:
                    cleanup_attempted = True
                    try:
                        self._stop(process, observer)
                    except BaseException as cleanup_exc:
                        cleanup_pending = True
                        logger.error(
                            "OCR process cleanup unresolved error=%s",
                            type(cleanup_exc).__name__,
                        )
                    else:
                        process = None
                if cleanup_pending:
                    if active_error is not None:
                        _mark_cleanup_pending(active_error)
                    elif process is not None:
                        cleanup_error = OCRRuntimeError("OCR_SUBPROCESS_CLEANUP_FAILED")
                        _mark_cleanup_pending(cleanup_error)
                        raise cleanup_error
                if process is None:
                    _cleanup_private_directory(request_dir, output.parent)
            finally:
                observer.close()

    def save_ocr_result(self, result, output_dir):
        # The caller's new attempt directory must not contain a previous result.
        output = workspace_directory(output_dir)
        target = output / "ocr_result.json"
        payload = json.dumps(result, ensure_ascii=False, allow_nan=False, indent=2).encode()
        if (output != getattr(self, "_save_directory", None)
                or payload != getattr(self, "_result_payload", None)):
            raise ValueError("OCR save must use this batch's verified result and attempt directory")
        if len(payload) > MAX_OUTPUT_BYTES:
            raise OCRRuntimeError("OCR_OUTPUT_TOO_LARGE")
        # Exclusive create rejects symlinks and overwriting a previous attempt.
        with target.open("xb") as stream:
            stream.write(payload)
            stream.flush()
            os.fsync(stream.fileno())
        return target
