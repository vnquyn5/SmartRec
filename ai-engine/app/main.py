import asyncio
import logging
from contextlib import asynccontextmanager, suppress
from pathlib import Path

from fastapi import FastAPI

from app.core.logging_config import setup_logging
from app.core.exceptions import register_exception_handlers

setup_logging()
logger = logging.getLogger("smartrec.api")
logger.info("Initializing SmartRec AI Engine")

from app.api.routes import router as audio_router, internal_router, internal_monitoring_router
from app.api.internal_llm_routes import router as internal_llm_router
from app.core.config import settings
from app.services.local_llm_debug import LocalLLMDebugStore


async def _expire_local_llm_debug_captures():
    while True:
        try:
            debug_dir = Path(settings.smartrec_llm_debug_dir)
            if debug_dir.exists():
                store = LocalLLMDebugStore(
                    debug_dir,
                    settings.smartrec_llm_debug_retention_hours,
                    settings.smartrec_llm_debug_max_capture_bytes,
                    settings.smartrec_llm_debug_max_total_bytes,
                )
                await asyncio.to_thread(store.prune)
        except Exception:
            # Debug-data cleanup must not affect FastAPI health or requests.
            pass
        await asyncio.sleep(3600)


@asynccontextmanager
async def lifespan(_app: FastAPI):
    cleanup_task = asyncio.create_task(_expire_local_llm_debug_captures())
    try:
        yield
    finally:
        cleanup_task.cancel()
        with suppress(asyncio.CancelledError):
            await cleanup_task

app = FastAPI(
    title="SmartRec AI Engine - Audio Preprocessing Service",
    version="1.0.0",
    description="Microservice tiền xử lý âm thanh: Trích xuất, chuẩn hóa 16kHz Mono và cắt phân đoạn cho pipeline AI.",
    lifespan=lifespan,
)

register_exception_handlers(app)
logger.info("Global exception handlers registered")

# Đăng ký router tiền xử lý âm thanh
app.include_router(audio_router, prefix="/api/v1")
app.include_router(internal_router)
app.include_router(internal_monitoring_router)
app.include_router(internal_llm_router, prefix="/api/v1")


@app.get("/health", tags=["Health Check"])
async def health_check():
    """Minimal process liveness only; this does not assess dependencies or workers."""
    return {"status": "HEALTHY", "service": "smartrec-ai-engine"}


if __name__ == "__main__":
    import uvicorn
    uvicorn.run("app.main:app", host="0.0.0.0", port=8000, reload=True)
