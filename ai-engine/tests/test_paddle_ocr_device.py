import sys
from types import ModuleType
from unittest.mock import Mock

import pytest

from app.services.paddle_ocr_service import PaddleOCRService


def create_ocr_service(tmp_path, monkeypatch, *, device=None):
    recognition_dir = tmp_path / "recognition"
    detection_dir = tmp_path / "detection"
    recognition_dir.mkdir()
    detection_dir.mkdir()
    for filename in ("inference.json", "inference.pdiparams", "inference.yml"):
        (recognition_dir / filename).touch()

    paddleocr = ModuleType("paddleocr")
    paddleocr.PaddleOCR = Mock()
    monkeypatch.setitem(sys.modules, "paddleocr", paddleocr)

    kwargs = {"detection_model_dir": detection_dir}
    if device is not None:
        kwargs["device"] = device
    service = PaddleOCRService(recognition_dir, **kwargs)
    return service, paddleocr.PaddleOCR


def test_ocr_defaults_to_cpu_and_applies_cpu_options(tmp_path, monkeypatch):
    _, constructor = create_ocr_service(tmp_path, monkeypatch)

    constructor.assert_called_once()
    options = constructor.call_args.kwargs
    assert options["device"] == "cpu"
    assert "enable_mkldnn" in options
    assert "cpu_threads" in options


@pytest.mark.parametrize("device", ["cpu", "cuda", "gpu:1"])
def test_ocr_preserves_explicit_device_and_cpu_options(tmp_path, monkeypatch, device):
    _, constructor = create_ocr_service(tmp_path, monkeypatch, device=device)

    options = constructor.call_args.kwargs
    assert options["device"] == device
    if device == "cpu":
        assert "enable_mkldnn" in options
        assert "cpu_threads" in options
    else:
        assert "enable_mkldnn" not in options
        assert "cpu_threads" not in options
