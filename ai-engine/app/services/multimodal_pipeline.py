"""Reusable local OCR pipeline and Celery publication within the OUTPUT stage.

Inputs must already belong to the specified job. Use a new output directory in
the existing worker workspace; never overwrite media or a previous attempt.
run_local_multimodal stays offline. publish_job_ocr uploads verified artifacts
and sends fenced metadata callbacks; neither function invokes an LLM.
"""

import json
import hashlib
import logging
import os
import tempfile
import time
from pathlib import Path

from app.core.path_security import get_workspace_root, validate_safe_write_path
from app.schemas.stt_schemas import TranscriptPayload
from app.services.artifact_provenance import capture_local_source, verify_local_source, workspace_file
from app.services.multimodal_context import build_local_context
from app.services.ocr_postprocessor import OCRPostProcessor

logger = logging.getLogger("smartrec.multimodal")


def _artifact_checkpoint_path(root: Path, output_dir: Path, idempotency_key: str) -> Path:
    """Use a durable job-local checkpoint, rejecting symlinked workspace paths."""
    root = root.resolve(strict=True)
    job_dir = Path(output_dir).absolute().parent
    try:
        relative = job_dir.relative_to(root)
    except ValueError as exc:
        raise PermissionError("Artifact checkpoint must remain in the job workspace") from exc
    if ".." in relative.parts:
        raise PermissionError("Artifact checkpoint path traversal is not allowed")
    current = root
    for part in relative.parts:
        current = current / part
        if current.is_symlink():
            raise PermissionError("Artifact checkpoint symlinks are not allowed")
    if not job_dir.is_dir():
        raise FileNotFoundError("Job workspace is unavailable for artifact checkpoints")
    checkpoint_dir = job_dir / ".artifact_registry"
    if checkpoint_dir.is_symlink():
        raise PermissionError("Artifact checkpoint directory cannot be a symlink")
    checkpoint_dir.mkdir(exist_ok=True)
    filename = hashlib.sha256(idempotency_key.encode("utf-8")).hexdigest() + ".json"
    checkpoint_path = checkpoint_dir / filename
    if checkpoint_path.is_symlink():
        raise PermissionError("Artifact checkpoint file cannot be a symlink")
    return validate_safe_write_path(checkpoint_path)


def _save_artifact_checkpoint(root: Path, path: Path, state) -> None:
    """Atomically persist retry state before/after external storage and BE calls."""
    from app.services.artifact_registry import PublicationCheckpoint

    if not isinstance(state, PublicationCheckpoint):
        raise TypeError("Expected a publication checkpoint")
    validate_safe_write_path(path)
    fd, temporary_name = tempfile.mkstemp(prefix=".artifact-", suffix=".json", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as stream:
            json.dump(state.to_dict(), stream, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary_name, path)
        directory_fd = os.open(path.parent, os.O_RDONLY)
        try:
            os.fsync(directory_fd)
        finally:
            os.close(directory_fd)
    finally:
        if os.path.exists(temporary_name):
            os.unlink(temporary_name)


def _load_artifact_checkpoint(root: Path, path: Path):
    from app.services.artifact_registry import PublicationCheckpoint

    relative = path.relative_to(root).as_posix()
    safe_path = workspace_file(root, relative)
    return PublicationCheckpoint.from_dict(json.loads(safe_path.read_text(encoding="utf-8")))


def _publish_registry_artifact(
    *, root: Path, output_dir: Path, source, object_key: str, mime_type: str,
    stage: str, output_role: str, model: str, model_version: str,
    input_identities: tuple[str, ...], output_identity: str | None,
    storage_client, registry_client,
):
    from app.services.artifact_registry import (
        ArtifactIntent, PublicationCheckpoint, RegistryRejectedError,
        UploadedObject, register_uploaded_output,
    )
    from app.workers.processing_errors import NonRetryableProcessingError, RetryableProcessingError

    local_path = workspace_file(root, source.workspace_path)
    size_bytes = local_path.stat().st_size
    intent = ArtifactIntent(
        meeting_id=source.meeting_id,
        job_id=source.job_id,
        stage=stage,
        output_role=output_role,
        model=model,
        model_version=model_version,
        input_identities=tuple(sorted(set(input_identities))),
        content_sha256=source.sha256,
        revision="1",
        parent_artifact_ids=(),
        owner_reference=None,
        output_identity=output_identity,
    )
    uploaded = UploadedObject(storage_client.bucket, object_key, source.sha256, size_bytes, mime_type)
    checkpoint_path = _artifact_checkpoint_path(root, output_dir, intent.idempotency_key)

    if checkpoint_path.exists():
        state = _load_artifact_checkpoint(root, checkpoint_path)
        if state.intent != intent or state.attempted_bucket not in {None, uploaded.bucket} \
                or state.attempted_object_key not in {None, uploaded.object_key}:
            raise NonRetryableProcessingError(
                "ARTIFACT_CHECKPOINT_IDENTITY_CONFLICT", "Stored artifact checkpoint does not match this output")
    else:
        state = PublicationCheckpoint(intent)

    save = lambda current: _save_artifact_checkpoint(root, checkpoint_path, current)
    if state.uploaded is None:
        if state.attempted_bucket is None:
            state = state.upload_failed("upload pending", bucket=uploaded.bucket, object_key=uploaded.object_key)
            save(state)
        try:
            if storage_client.object_exists(object_key):
                if not storage_client.object_matches_file(object_key, local_path):
                    raise NonRetryableProcessingError(
                        "ARTIFACT_OBJECT_KEY_CONFLICT", "Existing object bytes differ from this artifact")
            else:
                storage_client.upload_file(str(local_path), object_key)
            state = state.upload_succeeded(uploaded)
            save(state)
        except NonRetryableProcessingError as exc:
            state = state.upload_failed(str(exc), bucket=uploaded.bucket, object_key=uploaded.object_key)
            save(state)
            raise
        except Exception as exc:
            state = state.upload_failed(type(exc).__name__, bucket=uploaded.bucket, object_key=uploaded.object_key)
            save(state)
            if isinstance(exc, RetryableProcessingError):
                raise
            if isinstance(exc, NonRetryableProcessingError):
                raise
            raise RetryableProcessingError(
                "ARTIFACT_UPLOAD_RECONCILIATION_REQUIRED", error_code="ARTIFACT_UPLOAD_RECONCILIATION_REQUIRED"
            ) from exc

    try:
        state = register_uploaded_output(state, registry_client, save)
    except RegistryRejectedError as exc:
        raise NonRetryableProcessingError("ARTIFACT_REGISTRY_REJECTED", str(exc)) from exc
    if state.reconciliation_required:
        raise RetryableProcessingError(
            "ARTIFACT_REGISTRY_RECONCILIATION_REQUIRED",
            error_code="ARTIFACT_REGISTRY_RECONCILIATION_REQUIRED",
        )
    return state.registry_ack


def run_local_multimodal(
    *, meeting_id: str, job_id: str, video_path: Path, output_dir: Path,
    ocr_service, transcript: TranscriptPayload | None = None, extractor=None, checkpoint=lambda: None,
) -> dict:
    """Extract -> OCR -> normalize -> local evidence -> chronological context.

    ocr_service is an explicitly constructed OCR runtime service (or test fake).
    STT is supplied as the existing parsed TranscriptPayload; this function
    neither invents speaker UUID mappings nor invokes the production worker.
    """
    meeting_id, job_id = str(meeting_id), str(job_id)
    if transcript is not None and (
        str(transcript.meetingId), str(transcript.processingJobId)
    ) != (meeting_id, job_id):
        raise ValueError("Transcript belongs to a different meeting/job")
    root = get_workspace_root().resolve(strict=True)
    video_source = capture_local_source(root, Path(video_path), meeting_id, job_id)
    requested = Path(output_dir).absolute()
    relative = requested.relative_to(root)
    current = root
    for part in relative.parts:
        if part == "..":
            raise ValueError("Unsafe output path")
        current = current / part
        if current.is_symlink():
            raise ValueError("Output symlinks are not allowed")
    if requested == root:
        raise ValueError("Use a dedicated new output directory")
    requested.mkdir(exist_ok=False)
    if extractor is None:
        from app.services.keyframe_extractor import KeyframeExtractor
        extractor = KeyframeExtractor()
    keyframes_dir = requested / "keyframes"
    checkpoint()
    extractor.extract(str(video_path), str(keyframes_dir))
    checkpoint()
    raw = ocr_service.process_keyframes(
        keyframes_dir, meeting_id=meeting_id, job_id=job_id,
    )
    checkpoint()
    # The OCR result must refer to the exact successfully published keyframe
    # manifest selected for this attempt, including the valid empty manifest.
    manifest, _ = type(ocr_service).load_keyframe_manifest(keyframes_dir)
    manifest_ids = {
        item["slide_id"]: (item["timestamp_ms"], item["occurrences_ms"])
        for item in manifest["keyframes"]
    }
    raw_slides = raw.get("slides") if isinstance(raw, dict) else None
    if (
        not isinstance(raw_slides, list)
        or raw.get("keyframe_run_id") != manifest.get("_keyframe_run_id")
        or manifest.get("source_video") != Path(video_path).name
        or len(raw_slides) != len(manifest_ids)
    ):
        raise ValueError("OCR result does not match the verified keyframe manifest")
    seen_ids = set()
    for slide in raw_slides:
        if not isinstance(slide, dict):
            raise ValueError("OCR result contains an invalid slide")
        slide_id = slide.get("slide_id")
        if slide_id not in manifest_ids or slide_id in seen_ids:
            raise ValueError("OCR slide identity does not match the keyframe manifest")
        expected_timestamp, expected_occurrences = manifest_ids[slide_id]
        if (slide.get("timestamp_ms"), slide.get("occurrences_ms")) != (
            expected_timestamp, expected_occurrences
        ):
            raise ValueError("OCR slide timestamps do not match the keyframe manifest")
        seen_ids.add(slide_id)
    ocr_service.save_ocr_result(raw, requested)
    normalized = OCRPostProcessor.process_ocr_result(raw)
    verify_local_source(root, video_source, meeting_id, job_id)
    normalized.update(meeting_id=meeting_id, job_id=job_id,
                    source_video_reference=video_source.to_dict())
    ocr_path = OCRPostProcessor.save_postprocessed_result(normalized, requested)
    ocr_source = capture_local_source(root, ocr_path, meeting_id, job_id)
    pointer = json.loads((keyframes_dir / "current.json").read_text(encoding="utf-8"))
    manifest_path = keyframes_dir / pointer["manifest_path"]
    keyframe_source = capture_local_source(root, manifest_path, meeting_id, job_id)
    transcript_source = None
    if transcript is not None:
        transcript_path = requested / "transcript.json"
        with transcript_path.open("x", encoding="utf-8") as stream:
            stream.write(transcript.model_dump_json(indent=2))
        transcript_source = capture_local_source(root, transcript_path, meeting_id, job_id)
    context = build_local_context(
        workspace_root=root, meeting_id=meeting_id, job_id=job_id,
        transcript_source=transcript_source, ocr_source=ocr_source,
    )
    context_path = requested / "context.local.json"
    with context_path.open("x", encoding="utf-8") as stream:
        json.dump(context, stream, ensure_ascii=False, indent=2, allow_nan=False)
    return {"context": context, "context_path": str(context_path),
            "ocr_source": ocr_source, "keyframe_source": keyframe_source,
            "transcript_source": transcript_source}


def publish_job_ocr(
    *, meeting_id, job_id, video_path, output_dir, storage_client,
    callback_client, registry_client, backend_base_url, internal_token, execution_id,
    checkpoint, ocr_service=None,
):
    """Persist verified OCR before LLM; failures retain STT via worker retry policy.

    No transcript-only fallback is enabled until Job warnings support it.
    UUIDs and object keys depend on job/meeting/timestamp, never attempt/run ID.
    """
    from uuid import UUID, uuid5, NAMESPACE_URL
    from app.core.config import settings
    from app.services.artifact_provenance import (
        LocalSource, capture_local_source, read_verified_json,
        verify_local_source, workspace_file,
    )
    from app.workers.processing_errors import (
        NonRetryableProcessingError, RetryableProcessingError,
    )

    meeting_id, job_id = str(UUID(str(meeting_id))), str(UUID(str(job_id)))
    started = time.monotonic()
    run_id = None
    checkpoint()
    if ocr_service is None:
        from app.services.ocr_runtime import create_ocr_runtime
        use_subprocess = bool(
            settings.ocr_python_executable and settings.ocr_python_executable.strip()
        )
        if (not use_subprocess
                and (not settings.ocr_recognition_model_dir or not settings.ocr_detection_model_dir)):
            logger.error("OCR stage failed job_id=%s meeting_id=%s stage=MODEL reason=OCR_LOCAL_MODELS_REQUIRED",
                         job_id, meeting_id)
            raise NonRetryableProcessingError("OCR_LOCAL_MODELS_REQUIRED", "Local OCR models are not configured")
        try:
            ocr_service = create_ocr_runtime(checkpoint=checkpoint)
        except NonRetryableProcessingError as exc:
            logger.error(
                "OCR stage failed job_id=%s meeting_id=%s stage=MODEL reason=%s error=%s",
                job_id, meeting_id, getattr(exc, "ocr_code", exc.error_code), type(exc).__name__,
            )
            raise
        except Exception as exc:
            logger.error("OCR stage failed job_id=%s meeting_id=%s stage=MODEL reason=OCR_MODEL_INITIALIZATION_FAILED error=%s",
                         job_id, meeting_id, type(exc).__name__)
            raise RetryableProcessingError(
                "OCR_MODEL_INITIALIZATION_FAILED", error_code="OCR_MODEL_INITIALIZATION_FAILED"
            ) from exc
    try:
        result = run_local_multimodal(
            meeting_id=meeting_id, job_id=job_id, video_path=Path(video_path),
            output_dir=Path(output_dir), ocr_service=ocr_service, checkpoint=checkpoint,
        )
    except NonRetryableProcessingError as exc:
        stage = "MANIFEST" if exc.error_code == "OCR_MANIFEST_INVALID" else "RUNTIME"
        logger.error(
            "OCR stage failed job_id=%s meeting_id=%s stage=%s reason=%s error=%s elapsed_ms=%d",
            job_id, meeting_id, stage, getattr(exc, "ocr_code", None) or exc.error_code,
            type(exc).__name__, round((time.monotonic() - started) * 1000),
        )
        raise
    except RetryableProcessingError as exc:
        logger.error(
            "OCR stage failed job_id=%s meeting_id=%s stage=RUNTIME reason=%s error=%s elapsed_ms=%d",
            job_id, meeting_id, getattr(exc, "ocr_code", None) or getattr(exc, "error_code", None)
            or type(exc).__name__, type(exc).__name__, round((time.monotonic() - started) * 1000),
        )
        raise
    except (FileNotFoundError, ValueError, PermissionError, json.JSONDecodeError) as exc:
        logger.error("OCR stage failed job_id=%s meeting_id=%s stage=MANIFEST reason=OCR_MANIFEST_INVALID error=%s",
                     job_id, meeting_id, type(exc).__name__)
        raise NonRetryableProcessingError("OCR_MANIFEST_INVALID", str(exc)) from exc
    root = get_workspace_root()
    try:
        normalized = read_verified_json(root, result["ocr_source"], meeting_id, job_id)
        manifest = read_verified_json(root, result["keyframe_source"], meeting_id, job_id)
        slides = normalized["slides"]
        if (manifest.get("schema_version") != "1.1"
                or not isinstance(manifest.get("keyframes"), list)
                or manifest.get("total_keyframes") != len(manifest["keyframes"])
                or normalized.get("keyframe_run_id") != Path(result["keyframe_source"].workspace_path).parent.name
                or normalized.get("meeting_id") != meeting_id
                or normalized.get("job_id") != job_id
                or normalized.get("source_video") != Path(video_path).name
                or len(slides) != len(manifest["keyframes"])):
            raise ValueError("OCR artifact does not match a valid keyframe manifest")
        video_source = LocalSource.from_dict(normalized["source_video_reference"])
        verify_local_source(root, video_source, meeting_id, job_id)
        current_video_source = capture_local_source(root, Path(video_path), meeting_id, job_id)
        if current_video_source != video_source:
            raise ValueError("OCR source video does not match the requested Job media")
        expected = {
            item["slide_id"]: (item["timestamp_ms"], item["occurrences_ms"], item["image_path"])
            for item in manifest["keyframes"]
        }
        seen = set()
        for slide in slides:
            if not isinstance(slide, dict):
                raise ValueError("Invalid OCR slide entry")
            slide_id = slide.get("slide_id")
            if slide_id not in expected or slide_id in seen:
                raise ValueError("OCR slide identity does not match manifest")
            if (slide.get("timestamp_ms"), slide.get("occurrences_ms")) != expected[slide_id][:2]:
                raise ValueError("OCR slide timestamps do not match manifest")
            if slide.get("status") not in {"SUCCESS", "NO_TEXT_DETECTED", "FAILED"}:
                raise ValueError("Invalid OCR slide status")
            if slide.get("status") == "FAILED" and not isinstance(slide.get("error"), dict):
                raise ValueError("Failed OCR slide is missing its failure cause")
            source = LocalSource.from_dict(slide["image_source"])
            expected_image = (Path(result["keyframe_source"].workspace_path).parent / expected[slide_id][2]).as_posix()
            if source.workspace_path != expected_image:
                raise ValueError("OCR image source does not match its keyframe manifest entry")
            verify_local_source(root, source, meeting_id, job_id)
            seen.add(slide_id)
        if len(seen) != len(expected):
            raise ValueError("OCR result is incomplete for the keyframe manifest")
    except (KeyError, TypeError, ValueError, json.JSONDecodeError, PermissionError) as exc:
        logger.error("OCR stage failed job_id=%s meeting_id=%s stage=VALIDATE reason=OCR_PROVENANCE_INVALID error=%s",
                     job_id, meeting_id, type(exc).__name__)
        raise NonRetryableProcessingError("OCR_PROVENANCE_INVALID", str(exc)) from exc

    total_slides = len(slides)
    no_text = sum(slide["status"] == "NO_TEXT_DETECTED" for slide in slides)
    failed = [slide for slide in slides if slide["status"] == "FAILED"]
    succeeded = sum(slide["status"] == "SUCCESS" for slide in slides)
    ocr_status = normalized.get("ocr_status")
    expected_status = (
        "NO_SLIDES_DETECTED" if total_slides == 0 else
        "PARTIAL_FAILURE" if failed and len(failed) < total_slides else
        "FAILED" if failed else
        "SUCCESS" if succeeded else "NO_TEXT_DETECTED"
    )
    if (ocr_status != expected_status
            or normalized.get("total_slides") != total_slides
            or normalized.get("successful_slides") != succeeded
            or normalized.get("no_text_slides") != no_text
            or normalized.get("failed_slides") != len(failed)):
        raise NonRetryableProcessingError("OCR_RESULT_INVALID", "OCR artifact has no valid job status")
    if failed:
        failure_codes = sorted({str((slide.get("error") or {}).get("code") or "OCR_UNKNOWN_FAILURE") for slide in failed})
        logger.error("OCR stage failed job_id=%s meeting_id=%s keyframe_run_id=%s stage=INFERENCE total_keyframes=%d total_slides=%d successful_slides=%d no_text_slides=%d failed_slides=%d ocr_status=%s reason=%s elapsed_ms=%d",
                     job_id, meeting_id, normalized.get("keyframe_run_id"), len(expected), total_slides,
                     succeeded, no_text, len(failed), ocr_status, ",".join(failure_codes),
                     round((time.monotonic() - started) * 1000))
        if "OCR_IMAGE_ERROR" in failure_codes:
            raise NonRetryableProcessingError("OCR_IMAGE_INVALID", "One or more verified keyframes could not be decoded")
        raise RetryableProcessingError(
            f"OCR_INFERENCE_FAILED: {','.join(failure_codes)}",
            error_code="OCR_INFERENCE_FAILED",
        )

    logger.info("OCR stage complete job_id=%s meeting_id=%s keyframe_run_id=%s total_keyframes=%d total_slides=%d successful_slides=%d no_text_slides=%d failed_slides=0 ocr_status=%s elapsed_ms=%d",
                job_id, meeting_id, normalized.get("keyframe_run_id"), len(expected), total_slides,
                succeeded, no_text, ocr_status, round((time.monotonic() - started) * 1000))
    prefix = f"meetings/{meeting_id}/jobs/{job_id}/ocr"
    pending = []
    for slide in slides:
        source = LocalSource.from_dict(slide["image_source"])
        verify_local_source(root, source, meeting_id, job_id)
        for timestamp in sorted(set(slide["occurrences_ms"])):
            slide_id = str(uuid5(NAMESPACE_URL, f"{prefix}/{timestamp}"))
            pending.append((source, {
                "slideId": slide_id, "meetingId": meeting_id, "jobId": job_id,
            "timestampMs": timestamp, "objectKey": f"{prefix}/{slide_id}-{source.sha256}.jpg",
                "ocrText": slide["normalized_text"], "keywords": [],
            }))
    checkpoint()
    video_identity = video_source.sha256
    manifest_identity = result["keyframe_source"].sha256
    _publish_registry_artifact(
        root=root, output_dir=Path(output_dir), source=result["ocr_source"],
        object_key=f"{prefix}/ocr.postprocessed.{result['ocr_source'].sha256}.json",
        mime_type="application/json", stage="OCR", output_role="normalized-ocr",
        model="paddleocr", model_version="3.7.0",
        input_identities=(video_identity, manifest_identity), output_identity=None,
        storage_client=storage_client, registry_client=registry_client,
    )
    for source, metadata in pending:
        checkpoint()
        _publish_registry_artifact(
            root=root, output_dir=Path(output_dir), source=source,
            object_key=metadata["objectKey"], mime_type="image/jpeg",
            stage="OCR", output_role="keyframe-image", model="ffmpeg-opencv-keyframe",
            model_version="manifest-1.1", input_identities=(video_identity, manifest_identity),
            output_identity=metadata["slideId"], storage_client=storage_client,
            registry_client=registry_client,
        )
        checkpoint()
        callback_client.send_ocr_metadata(
            backend_base_url, metadata, internal_token=internal_token,
            execution_id=execution_id, checkpoint=checkpoint,
        )
    return len(pending)
