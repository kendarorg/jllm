# harness-bench run 20261215-094542

- Status: final
- Date: 2026-12-15T10:00:46
- Model: anthropic/claude-haiku-5-5
- jllm commit: 812a7c2823ac0f76c934d9ca6ebf9bb15eedbd3c
- Passed: 29/71 (40.8%)
- Duration: 15m 04s (wall clock, from run start to summary write)
- Cost: 0.0000 USD (0.0000 per task)
- Tokens: 8464561 total, 119219 per task (input 1248, output 748375, cache read 6540339, cache write 1174599)
- Over a cap (scored as failed): 0
- Not scored (errors): 0

## Parameters

| Parameter | Value |
|---|---|
| cpus | 2.0 |
| domain | Software Engineering |
| isolated | False |
| max_turns | 50 |
| memory | 4g |
| tasks | 71 |
| timeout | task |
| upstream | b8d89634c6f445fcc68ceb6744a59bef6cdf4863 |
| web | off |
| workers | 4 |
| xmx | 1g |

## Tasks

| Task | Result | Outcome | Turns | Cost USD | Duration s | Patch | Denied | Note |
|---|---|---|---|---|---|---|---|---|
| 002-monorepo-affected-build | fail | completed | 6 | 0.0000 | 47 |  | 0 |  |
| 005-repository-regression-bisect-repair | fail | completed | 10 | 0.0000 | 20 |  | 0 |  |
| 009-safe-archive-extraction | pass | completed | 11 | 0.0000 | 46 |  | 0 |  |
| 010-layered-config-resolution | pass | completed | 11 | 0.0000 | 44 |  | 0 |  |
| 012-feature-flag-retirement | pass | completed | 7 | 0.0000 | 31 |  | 0 |  |
| 013-batch-quote-contract | pass | completed | 7 | 0.0000 | 37 |  | 0 |  |
| 017-http-cache-revalidation | fail | completed | 8 | 0.0000 | 62 |  | 0 |  |
| 019-wheel-install-transaction-recovery | fail | completed | 9 | 0.0000 | 58 |  | 0 |  |
| 023-oauth-refresh-race-recovery | fail | completed | 8 | 0.0000 | 80 |  | 0 |  |
| 024-repo-architecture-map | pass | completed | 14 | 0.0000 | 84 |  | 0 |  |
| 025-dependency-upgrade-compat | pass | completed | 8 | 0.0000 | 31 |  | 0 |  |
| 026-code-review-risk-report | fail | completed | 6 | 0.0000 | 40 |  | 0 |  |
| 027-release-note-changelog | fail | completed | 6 | 0.0000 | 25 |  | 0 |  |
| 033-rate-limit-lease-reconciliation | fail | completed | 8 | 0.0000 | 42 |  | 0 |  |
| 035-workspace-dependency-resolution | pass | completed | 10 | 0.0000 | 101 |  | 0 |  |
| 036-consumer-api-compatibility | fail | completed | 10 | 0.0000 | 74 |  | 0 |  |
| 042-integration-test-isolation | fail | completed | 8 | 0.0000 | 45 |  | 0 |  |
| 043-localization-fallback-repair | fail | completed | 10 | 0.0000 | 72 |  | 0 |  |
| 050-http-range-download-resume-repair | fail | completed | 8 | 0.0000 | 66 |  | 0 |  |
| 053-event-time-window-reconciliation | fail | completed | 12 | 0.0000 | 78 |  | 0 |  |
| 063-cli-stdin-tty-safety-repair | fail | completed | 8 | 0.0000 | 29 |  | 0 |  |
| 067-reproducible-archive-manifest-repair | fail | completed | 7 | 0.0000 | 40 |  | 0 |  |
| 069-git-submodule-state-recovery | fail | completed | 7 | 0.0000 | 30 |  | 0 |  |
| 070-ci-attempt-diagnosis | fail | completed | 3 | 0.0000 | 22 |  | 0 |  |
| 072-migration-graph-repair | fail | completed | 8 | 0.0000 | 28 |  | 0 |  |
| 073-cross-ecosystem-version-sync-repair | fail | completed | 8 | 0.0000 | 44 |  | 0 |  |
| 074-codeowner-review-reconcile | fail | completed | 5 | 0.0000 | 26 |  | 0 |  |
| 075-git-case-rename-recovery | fail | completed | 12 | 0.0000 | 82 |  | 0 |  |
| 076-transitive-security-upgrade | pass | completed | 7 | 0.0000 | 36 |  | 0 |  |
| 077-sqlite-migration-transaction-recovery | fail | completed | 8 | 0.0000 | 71 |  | 0 |  |
| 079-merge-queue-reapproval | fail | completed | 4 | 0.0000 | 22 |  | 0 |  |
| 080-multipart-artifact-resume-recovery | fail | completed | 10 | 0.0000 | 54 |  | 0 |  |
| 081-python-wheel-tag-selection-repair | fail | completed | 8 | 0.0000 | 60 |  | 0 |  |
| 082-http-request-retry-safety-repair | fail | completed | 8 | 0.0000 | 60 |  | 0 |  |
| 087-structured-log-redaction-repair | fail | completed | 11 | 0.0000 | 92 |  | 0 |  |
| 089-file-watcher-atomic-save-repair | pass | completed | 11 | 0.0000 | 47 |  | 0 |  |
| 090-async-backpressure-cancellation-repair | pass | completed | 9 | 0.0000 | 56 |  | 0 |  |
| 091-versioned-json-import-migration | fail | completed | 10 | 0.0000 | 55 |  | 0 |  |
| 092-bounded-cache-eviction-repair | fail | completed | 8 | 0.0000 | 58 |  | 0 |  |
| 093-incremental-jsonl-stream-recovery | fail | completed | 11 | 0.0000 | 106 |  | 0 |  |
| 098-webhook-signing-key-rotation-repair | pass | completed | 9 | 0.0000 | 51 |  | 0 |  |
| 103-plugin-lifecycle-transaction-repair | pass | completed | 9 | 0.0000 | 71 |  | 0 |  |
| 108-dst-recurrence-schedule-repair | pass | completed | 11 | 0.0000 | 79 |  | 0 |  |
| 109-unicode-identifier-migration-repair | pass | completed | 9 | 0.0000 | 43 |  | 0 |  |
| 120-http-cookie-jar-policy-repair | fail | completed | 9 | 0.0000 | 84 |  | 0 |  |
| 128-json-schema-reference-scope-repair | fail | completed | 7 | 0.0000 | 21 |  | 0 |  |
| 133-dockerignore-build-context-repair | pass | completed | 4 | 0.0000 | 17 |  | 0 |  |
| 134-python-namespace-import-resolution-repair | pass | completed | 7 | 0.0000 | 17 |  | 0 |  |
| 146-transactional-outbox-replay-repair | pass | completed | 7 | 0.0000 | 73 |  | 0 |  |
| 149-graphql-optimistic-cache-repair | fail | completed | 12 | 0.0000 | 108 |  | 0 |  |
| 159-http2-goaway-retry-repair | fail | completed | 13 | 0.0000 | 51 |  | 0 |  |
| 163-grpc-deadline-cancellation-repair | fail | completed | 8 | 0.0000 | 52 |  | 0 |  |
| 168-http-early-data-replay-repair | fail | completed | 9 | 0.0000 | 65 |  | 0 |  |
| 171-openapi-compatibility-repair | fail | completed | 10 | 0.0000 | 70 |  | 0 |  |
| 213-out-of-order-job-journal | fail | completed | 6 | 0.0000 | 31 |  | 0 |  |
| 215-placement-inventory-union | fail | completed | 9 | 0.0000 | 39 |  | 0 |  |
| 217-offline-patchset-merge-gate | fail | completed | 6 | 0.0000 | 28 |  | 0 |  |
| 234-flake-quarantine-fail-window | fail | completed | 6 | 0.0000 | 24 |  | 0 |  |
| 239-dag-priority-scheduler-repair | pass | completed | 6 | 0.0000 | 21 |  | 0 |  |
| 240-cidr-pool-allocation | pass | completed | 4 | 0.0000 | 12 |  | 0 |  |
| 242-cron-next-fire-repair | pass | completed | 7 | 0.0000 | 36 |  | 0 |  |
| 243-json-pointer-resolve-repair | pass | completed | 5 | 0.0000 | 18 |  | 0 |  |
| 245-sqlite-unordered-migrations | pass | completed | 5 | 0.0000 | 13 |  | 0 |  |
| 246-interval-capacity-packing | pass | completed | 3 | 0.0000 | 12 |  | 0 |  |
| 248-hosts-alias-flatten | pass | completed | 4 | 0.0000 | 10 |  | 0 |  |
| 249-airflow-sensor-deadlock-repair | fail | completed | 5 | 0.0000 | 29 |  | 0 |  |
| 250-boolean-term-retrieval | pass | completed | 4 | 0.0000 | 12 |  | 0 |  |
| 251-jsonl-wal-replay | pass | completed | 5 | 0.0000 | 14 |  | 0 |  |
| 252-gettext-catalog-leverage | pass | completed | 5 | 0.0000 | 12 |  | 0 |  |
| 253-haversine-cpa-alert | pass | completed | 5 | 0.0000 | 17 |  | 0 |  |
| 254-bibtex-key-collision-repair | pass | completed | 4 | 0.0000 | 11 |  | 0 |  |
