# GPU server integration contract

This contract is separate from the CPU-only VPS Compose stack. It does not start
the GPU server, expose an endpoint, or assign network addresses.

- Provision private DNS names for Redis, MinIO, the AI Engine, and the Backend
  callback. Resolve them only through the approved VPN/VPC; do not put IP
  literals in deployment configuration.
- Permit only the GPU server to reach Redis TCP 6379 and MinIO HTTPS 443 over
  the private network. Redis requires its dedicated password. Do not expose its
  port on a public interface.
- Issue a separate MinIO service account scoped to the exact SmartRec buckets
  and required object operations. Do not use the MinIO root account on GPU.
- Set `REDIS_PASSWORD` for Celery broker/result URLs and the AI Engine's direct
  Redis-backed runtime configuration store.
- Set the AI Engine private endpoint to `https://ai.smartrec.vpn.internal` and
  its existing `BACKEND_BASE_URL` callback setting to
  `https://smartrec.vpn.internal/api/v1` after private DNS and trusted TLS
  certificates exist. On Backend, set `AI_ENGINE_BASE_URL` to the AI endpoint.
- Send the rotatable `SMARTREC_INTERNAL_TOKEN` only in the existing internal
  authentication header. Never place it in a URL, log, or frontend build arg.
- Redis and MinIO remain separate services on the VPS. The GPU host connects
  through the private interface; the VPS Compose stack does not contain an AI
  Engine or model volumes.
- Keep `SMARTREC_LLM_ENABLED=false` until a separate GPU acceptance run passes.
  AI Semantic Mapping is currently **FAIL** and is not release-ready.

Before enabling the connection, confirm TLS trust, firewall source restrictions,
credential scope/rotation, callback authentication, and a tested recovery path.
