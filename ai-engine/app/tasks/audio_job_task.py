import logging
import time

from app.celery_app import celery_app
from app.workers.processing_errors import RetryableProcessingError


logger = logging.getLogger("smartrec.worker_telemetry")


def _process_job(job_id: str):
    from app.workers.redis_job_worker import process_job

    return process_job(job_id)


@celery_app.task(
    bind=True,
    name="smartrec.process_audio_job",
    autoretry_for=(RetryableProcessingError,),
    retry_backoff=True,
    retry_backoff_max=300,
    retry_jitter=True,
    max_retries=5,
)
def process_audio_job(self, job_id: str):
    started = time.monotonic()
    outcome = "failure"
    try:
        result = _process_job(job_id)
        if isinstance(result, dict):
            status_value = str(result.get("status") or "").upper()
            outcome = {
                "FAILED": "failure",
                "CANCELLED": "cancelled",
                "PAUSED": "paused",
                "SKIPPED": "skipped",
                "SUCCESS": "success",
                "COMPLETED": "success",
            }.get(status_value, "other" if status_value else "success")
        else:
            outcome = "success"
        return result
    except RetryableProcessingError:
        outcome = "retryable_failure"
        raise
    except Exception:
        outcome = "failure"
        raise
    finally:
        try:
            retry_index = max(0, min(5, int(getattr(self.request, "retries", 0) or 0)))
            duration_ms = max(0, int((time.monotonic() - started) * 1000))
            logger.info(
                "metric_event name=worker_task_attempt component=celery_worker "
                "scope=worker_process task=process_audio_job outcome=%s "
                "retry_index=%d duration_ms=%d",
                outcome,
                retry_index,
                duration_ms,
            )
        except Exception:
            # Telemetry must not change Celery retry or task result semantics.
            pass
