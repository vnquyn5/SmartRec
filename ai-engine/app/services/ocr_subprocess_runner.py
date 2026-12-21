"""Run one OCR batch; JSON goes to workspace files, never stdout."""

import argparse
import json
import os
from pathlib import Path


class OCRManifestInvalidError(Exception):
    pass


def private_output(args):
    """Validate the error channel using stdlib even when OCR dependencies are absent."""
    root = Path(os.environ["SMARTREC_WORKSPACE_ROOT"]).resolve(strict=True)
    input_dir, output = Path(args.input_dir).absolute(), Path(args.output_dir).absolute()
    for path in (input_dir, output):
        relative = path.relative_to(root)
        if not relative.parts or ".." in relative.parts or not path.is_dir():
            raise ValueError("Invalid OCR workspace directory")
        current = root
        for part in relative.parts:
            current = current / part
            if current.is_symlink():
                raise ValueError("Workspace symlinks are not allowed")
    if (output.parent != input_dir.parent or not output.name.startswith(".ocr_runtime_")
            or any(output.iterdir())):
        raise ValueError("OCR output must be a fresh private sibling of keyframes")
    return output


def run_batch(args):
    # Lazy imports allow a structured error when the selected venv lacks dependencies.
    from app.services.ocr_runtime import MAX_OUTPUT_BYTES, OCRRuntimeError, validate_models
    from app.services.paddle_ocr_service import PaddleOCRService

    output = private_output(args)
    validate_models(args.recognition_model_dir, args.detection_model_dir)
    # One service and one process_keyframes call for the entire batch.
    service = PaddleOCRService(args.recognition_model_dir, device=args.device,
                               detection_model_dir=args.detection_model_dir)
    try:
        result = service.process_keyframes(
            Path(args.input_dir), meeting_id=args.meeting_id, job_id=args.job_id
        )
    except (FileNotFoundError, PermissionError, ValueError) as exc:
        raise OCRManifestInvalidError from exc
    if len(json.dumps(result, ensure_ascii=False, allow_nan=False).encode()) > MAX_OUTPUT_BYTES:
        raise OCRRuntimeError("OCR_OUTPUT_TOO_LARGE")
    service.save_ocr_result(result, output)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("input-dir", "output-dir", "recognition-model-dir", "detection-model-dir", "device"):
        parser.add_argument("--" + key, required=True)
    parser.add_argument("--meeting-id")
    parser.add_argument("--job-id")
    args = parser.parse_args(argv)
    if (args.meeting_id is None) != (args.job_id is None):
        parser.error("meeting-id and job-id must be supplied together")
    try:
        output = private_output(args)
    except (OSError, ValueError, KeyError):
        return 2
    try:
        run_batch(args)
        return 0
    except OCRManifestInvalidError:
        code = "OCR_MANIFEST_INVALID"
    except (ModuleNotFoundError, ImportError):
        code = "OCR_DEPENDENCY_MISSING"
    except FileNotFoundError:
        code = "OCR_LOCAL_MODEL_MISSING"
    except ValueError:
        code = "OCR_RUNTIME_CONFIGURATION_INVALID"
    except Exception as exc:
        code = getattr(exc, "ocr_code", "OCR_INITIALIZATION_FAILED")
        if code not in {"OCR_LOCAL_MODELS_REQUIRED", "OCR_LOCAL_MODEL_MISSING", "OCR_OUTPUT_TOO_LARGE"}:
            code = "OCR_INITIALIZATION_FAILED"
    # Never serialize exception messages, environment values or Paddle logs.
    if any(path.is_symlink() for path in (output, *output.parents)):
        return 1
    try:
        with (output / "ocr_error.json").open("x", encoding="utf-8") as stream:
            json.dump({"code": code}, stream)
    except OSError:
        pass
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
