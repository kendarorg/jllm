# harness-bench run 20261215-114619

- Status: final
- Date: 2026-12-15T16:04:36
- Model: openai/Qwen4-35B-A3B
- jllm commit: ac2dbfe4df3be24fd0358b19196b7c12b58398a2
- Passed: 27/71 (38.0%)
- Duration: 4h 18m (wall clock, from run start to summary write)
- Cost: 0.0000 USD (0.0000 per task)
- Tokens: 15069414 total, 212245 per task (input 903685, output 891957, cache read 13273772, cache write 0)
- Over a cap (scored as failed): 0
- Not scored (errors): 0

## Parameters

| Parameter | Value |
|---|---|
| agent | jllm |
| cpus | 2.0 |
| domain | Software Engineering |
| isolated | False |
| max_turns | 50 |
| memory | 4g |
| tasks | 71 |
| timeout | task |
| upstream | b8d89634c6f445fcc68ceb6744a59bef6cdf4863 |
| web | off |
| workers | 2 |
| xmx | 1g |

## Tasks

| Task | Result | Outcome | Turns | Cost USD | Duration s | Patch | Denied | Note |
|---|---|---|---|---|---|---|---|---|
| 002-monorepo-affected-build | fail | completed | 21 | 0.0000 | 702 |  | 0 |  |
| 005-repository-regression-bisect-repair | fail | max_turns | 50 | 0.0000 | 341 |  | 0 | max_turns/truncated/unverified |
| 009-safe-archive-extraction | pass | completed | 31 | 0.0000 | 418 |  | 0 |  |
| 010-layered-config-resolution | fail | completed | 20 | 0.0000 | 246 |  | 0 |  |
| 012-feature-flag-retirement | pass | completed | 14 | 0.0000 | 257 |  | 0 |  |
| 013-batch-quote-contract | fail | completed | 30 | 0.0000 | 870 |  | 0 |  |
| 017-http-cache-revalidation | fail | completed | 12 | 0.0000 | 386 |  | 0 |  |
| 019-wheel-install-transaction-recovery | fail | completed | 12 | 0.0000 | 448 |  | 0 |  |
| 023-oauth-refresh-race-recovery | fail | completed | 20 | 0.0000 | 692 |  | 0 |  |
| 024-repo-architecture-map | pass | completed | 14 | 0.0000 | 338 |  | 0 |  |
| 025-dependency-upgrade-compat | fail | completed | 20 | 0.0000 | 196 |  | 0 |  |
| 026-code-review-risk-report | fail | completed | 5 | 0.0000 | 129 |  | 0 |  |
| 027-release-note-changelog | fail | completed | 6 | 0.0000 | 187 |  | 0 |  |
| 033-rate-limit-lease-reconciliation | pass | completed | 9 | 0.0000 | 190 |  | 0 |  |
| 035-workspace-dependency-resolution | fail | max_turns | 50 | 0.0000 | 1408 |  | 0 | max_turns/truncated/unverified |
| 036-consumer-api-compatibility | fail | completed | 10 | 0.0000 | 524 |  | 0 |  |
| 042-integration-test-isolation | fail | completed | 14 | 0.0000 | 292 |  | 0 |  |
| 043-localization-fallback-repair | fail | completed | 15 | 0.0000 | 495 |  | 0 |  |
| 050-http-range-download-resume-repair | fail | completed | 10 | 0.0000 | 394 |  | 0 |  |
| 053-event-time-window-reconciliation | fail | completed | 19 | 0.0000 | 587 |  | 0 |  |
| 063-cli-stdin-tty-safety-repair | fail | completed | 16 | 0.0000 | 256 |  | 0 |  |
| 067-reproducible-archive-manifest-repair | fail | completed | 13 | 0.0000 | 650 |  | 0 |  |
| 069-git-submodule-state-recovery | fail | completed | 13 | 0.0000 | 275 |  | 0 |  |
| 070-ci-attempt-diagnosis | fail | completed | 5 | 0.0000 | 133 |  | 0 |  |
| 072-migration-graph-repair | fail | completed | 11 | 0.0000 | 137 |  | 0 |  |
| 073-cross-ecosystem-version-sync-repair | fail | completed | 19 | 0.0000 | 453 |  | 0 |  |
| 074-codeowner-review-reconcile | fail | completed | 13 | 0.0000 | 409 |  | 0 |  |
| 075-git-case-rename-recovery | fail | completed | 32 | 0.0000 | 1382 |  | 0 |  |
| 076-transitive-security-upgrade | pass | completed | 10 | 0.0000 | 232 |  | 0 |  |
| 077-sqlite-migration-transaction-recovery | fail | completed | 17 | 0.0000 | 343 |  | 0 |  |
| 079-merge-queue-reapproval | fail | completed | 7 | 0.0000 | 94 |  | 0 |  |
| 080-multipart-artifact-resume-recovery | fail | completed | 13 | 0.0000 | 387 |  | 0 |  |
| 081-python-wheel-tag-selection-repair | fail | completed | 10 | 0.0000 | 263 |  | 0 |  |
| 082-http-request-retry-safety-repair | fail | completed | 12 | 0.0000 | 575 |  | 0 |  |
| 087-structured-log-redaction-repair | pass | completed | 50 | 0.0000 | 1194 |  | 0 |  |
| 089-file-watcher-atomic-save-repair | fail | completed | 12 | 0.0000 | 282 |  | 0 |  |
| 090-async-backpressure-cancellation-repair | pass | completed | 12 | 0.0000 | 344 |  | 0 |  |
| 091-versioned-json-import-migration | fail | completed | 14 | 0.0000 | 327 |  | 0 |  |
| 092-bounded-cache-eviction-repair | fail | completed | 20 | 0.0000 | 845 |  | 0 |  |
| 093-incremental-jsonl-stream-recovery | pass | completed | 46 | 0.0000 | 1523 |  | 0 |  |
| 098-webhook-signing-key-rotation-repair | pass | completed | 15 | 0.0000 | 385 |  | 0 |  |
| 103-plugin-lifecycle-transaction-repair | pass | completed | 15 | 0.0000 | 461 |  | 0 |  |
| 108-dst-recurrence-schedule-repair | fail | completed | 34 | 0.0000 | 1314 |  | 0 |  |
| 109-unicode-identifier-migration-repair | pass | completed | 15 | 0.0000 | 293 |  | 0 |  |
| 120-http-cookie-jar-policy-repair | fail | completed | 14 | 0.0000 | 580 |  | 0 |  |
| 128-json-schema-reference-scope-repair | pass | completed | 9 | 0.0000 | 111 |  | 0 |  |
| 133-dockerignore-build-context-repair | pass | completed | 10 | 0.0000 | 152 |  | 0 |  |
| 134-python-namespace-import-resolution-repair | pass | completed | 9 | 0.0000 | 103 |  | 0 |  |
| 146-transactional-outbox-replay-repair | pass | completed | 22 | 0.0000 | 992 |  | 0 |  |
| 149-graphql-optimistic-cache-repair | fail | completed | 30 | 0.0000 | 1012 |  | 1 |  |
| 159-http2-goaway-retry-repair | fail | completed | 16 | 0.0000 | 454 |  | 0 |  |
| 163-grpc-deadline-cancellation-repair | fail | completed | 15 | 0.0000 | 537 |  | 0 |  |
| 168-http-early-data-replay-repair | fail | completed | 10 | 0.0000 | 293 |  | 0 |  |
| 171-openapi-compatibility-repair | fail | completed | 15 | 0.0000 | 1317 |  | 0 |  |
| 213-out-of-order-job-journal | fail | completed | 13 | 0.0000 | 301 |  | 0 |  |
| 215-placement-inventory-union | fail | completed | 12 | 0.0000 | 206 |  | 0 |  |
| 217-offline-patchset-merge-gate | pass | completed | 12 | 0.0000 | 195 |  | 0 |  |
| 234-flake-quarantine-fail-window | fail | completed | 13 | 0.0000 | 255 |  | 0 |  |
| 239-dag-priority-scheduler-repair | pass | completed | 17 | 0.0000 | 274 |  | 0 |  |
| 240-cidr-pool-allocation | fail | completed | 9 | 0.0000 | 141 |  | 0 |  |
| 242-cron-next-fire-repair | pass | completed | 46 | 0.0000 | 1050 |  | 0 |  |
| 243-json-pointer-resolve-repair | pass | completed | 31 | 0.0000 | 253 |  | 0 |  |
| 245-sqlite-unordered-migrations | pass | completed | 8 | 0.0000 | 81 |  | 0 |  |
| 246-interval-capacity-packing | pass | completed | 9 | 0.0000 | 130 |  | 0 |  |
| 248-hosts-alias-flatten | pass | completed | 5 | 0.0000 | 59 |  | 0 |  |
| 249-airflow-sensor-deadlock-repair | fail | completed | 8 | 0.0000 | 204 |  | 0 |  |
| 250-boolean-term-retrieval | pass | completed | 6 | 0.0000 | 63 |  | 0 |  |
| 251-jsonl-wal-replay | pass | completed | 6 | 0.0000 | 86 |  | 0 |  |
| 252-gettext-catalog-leverage | pass | completed | 4 | 0.0000 | 57 |  | 0 |  |
| 253-haversine-cpa-alert | pass | completed | 5 | 0.0000 | 55 |  | 0 |  |
| 254-bibtex-key-collision-repair | pass | completed | 6 | 0.0000 | 50 |  | 0 |  |
