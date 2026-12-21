# Storage Lifecycle Load and Failure Test Plan

This plan is a guarded preparation artifact for SCRUM-408 and SCRUM-419. The validator checks a JSON plan only. `tools/storage_lifecycle_executor.py` adds a bounded local response-script runner for exercising scheduler, retry, stop-condition, and reporting paths; it does not send requests, connect to storage, write database rows, or perform cleanup.

Validate the sample with:

```sh
python3 -B tools/storage_lifecycle_plan.py --plan tools/storage_lifecycle_plan.example.json
python3 -B tools/test_storage_lifecycle_plan.py
python3 -B tools/storage_lifecycle_executor.py --plan tools/storage_lifecycle_plan.example.json
python3 -B tools/storage_lifecycle_executor.py --plan tools/storage_lifecycle_plan.example.json --mode MOCK --operations 8 --output /absolute/path/storage-mock.json
```

The default executor mode is `DRY_RUN`. `MOCK` outcomes are explicitly marked simulated and operation latency/performance remain unavailable. `STAGING` is blocked even if `target_scope_verified` is true: that field is a plan assertion, not a trusted approval or target identity contract. A network-capable storage caller is not enabled until a project-owned verifier binds an isolated target, namespace, credentials, and approved synthetic resource lifecycle. Storage Admin remains denyAll, so its metadata API is not used. All execution modes keep physical deletion and automatic cleanup disabled.

## Bounded scenarios

| Scenario | Mode | Purpose |
|---|---|---|
| Concurrent upload/download | Synthetic plan | Observe bounded transfer and integrity checks |
| Duplicate upload | Synthetic plan | Verify deduplication/reference consistency |
| Storage metadata | Synthetic plan | Exercise list/stat operations |
| Soft delete/restore | Synthetic plan | Verify identity and audit preservation before purge |
| Worker interruption | Mock only | Validate retry/checkpoint protocol without stopping a worker |
| Storage unavailable | Mock only | Validate failure classification and recovery path |
| Long-running soak | Plan only | Define a bounded duration; no workload is executed here |
| Dry-run cleanup | Mock only | Confirm candidate evaluation has no physical side effects |

The validator caps each plan at 1,000 requests, concurrency 10, duration 600 seconds, per-request timeout 30 seconds, and 100 MiB of synthetic data. It requires explicit test-only scope confirmation, synthetic data, integrity/error/target stop conditions, and rejects production-labeled hosts. Physical deletion and automatic cleanup must remain disabled.

## Preconditions for actual execution

- Obtain a project-approved test/staging target and verify its namespace is isolated from production.
- Use synthetic, non-sensitive media and a bounded resource inventory.
- Agree on concurrency, duration, error thresholds, and any throughput or RPO/RTO acceptance criteria with the owning team.
- Keep worker interruption and unavailable-storage scenarios mocked until a staging failure protocol is approved.
- Revalidate eligibility and authorization at execution time. This plan does not approve physical deletion or cleanup.
- Record data integrity, object/reference consistency, retries, recovery duration, and resource use only when actually measured.
