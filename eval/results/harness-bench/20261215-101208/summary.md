# harness-bench run 20261215-101208

- Status: final
- Date: 2026-12-15T10:27:07
- Model: anthropic/claude-haiku-5-5 [opencode]
- jllm commit: 812a7c2823ac0f76c934d9ca6ebf9bb15eedbd3c-dirty
- Passed: 28/71 (39.4%)
- Duration: 14m 59s (wall clock, from run start to summary write)
- Cost: 0.0000 USD (0.0000 per task)
- Tokens: 9249429 total, 130273 per task (input 1284, output 398434, cache read 7846921, cache write 1002790)
- Over a cap (scored as failed): 0
- Not scored (errors): 0

## Parameters

| Parameter | Value |
|---|---|
| agent | opencode |
| cpus | 2.0 |
| domain | Software Engineering |
| isolated | False |
| max_turns | 50 |
| memory | 4g |
| opencode_sha256 | 44fb9fb3de611c98ea42a1f5b5fc016952044f69afafd392b86f867b64291def |
| tasks | 71 |
| timeout | task |
| upstream | b8d89634c6f445fcc68ceb6744a59bef6cdf4863 |
| web | off |
| workers | 4 |
| xmx | 1g |

## Tasks

| Task | Result | Outcome | Turns | Cost USD | Duration s | Patch | Denied | Note |
|---|---|---|---|---|---|---|---|---|
| 002-monorepo-affected-build | fail | completed | 9 | 0.0000 | 0 |  | 0 |  |
| 005-repository-regression-bisect-repair | fail | completed | 9 | 0.0000 | 0 |  | 0 |  |
| 009-safe-archive-extraction | pass | completed | 9 | 0.0000 | 0 |  | 0 |  |
| 010-layered-config-resolution | fail | completed | 8 | 0.0000 | 0 |  | 0 |  |
| 012-feature-flag-retirement | pass | completed | 7 | 0.0000 | 0 |  | 0 |  |
| 013-batch-quote-contract | fail | completed | 10 | 0.0000 | 0 |  | 0 |  |
| 017-http-cache-revalidation | fail | completed | 8 | 0.0000 | 0 |  | 0 |  |
| 019-wheel-install-transaction-recovery | fail | completed | 10 | 0.0000 | 0 |  | 0 |  |
| 023-oauth-refresh-race-recovery | fail | completed | 10 | 0.0000 | 0 |  | 0 |  |
| 024-repo-architecture-map | fail | completed | 14 | 0.0000 | 0 |  | 0 |  |
| 025-dependency-upgrade-compat | pass | completed | 10 | 0.0000 | 0 |  | 0 |  |
| 026-code-review-risk-report | fail | completed | 3 | 0.0000 | 0 |  | 0 |  |
| 027-release-note-changelog | fail | completed | 6 | 0.0000 | 0 |  | 0 |  |
| 033-rate-limit-lease-reconciliation | fail | completed | 7 | 0.0000 | 0 |  | 0 |  |
| 035-workspace-dependency-resolution | fail | completed | 9 | 0.0000 | 0 |  | 0 |  |
| 036-consumer-api-compatibility | fail | completed | 9 | 0.0000 | 0 |  | 0 |  |
| 042-integration-test-isolation | fail | completed | 9 | 0.0000 | 0 |  | 0 |  |
| 043-localization-fallback-repair | fail | completed | 9 | 0.0000 | 0 |  | 0 |  |
| 050-http-range-download-resume-repair | fail | completed | 9 | 0.0000 | 0 |  | 0 |  |
| 053-event-time-window-reconciliation | fail | completed | 9 | 0.0000 | 0 |  | 0 |  |
| 063-cli-stdin-tty-safety-repair | pass | completed | 11 | 0.0000 | 0 |  | 0 |  |
| 067-reproducible-archive-manifest-repair | pass | completed | 8 | 0.0000 | 0 |  | 0 |  |
| 069-git-submodule-state-recovery | fail | completed | 8 | 0.0000 | 0 |  | 0 |  |
| 070-ci-attempt-diagnosis | fail | completed | 4 | 0.0000 | 0 |  | 0 |  |
| 072-migration-graph-repair | fail | completed | 8 | 0.0000 | 0 |  | 0 |  |
| 073-cross-ecosystem-version-sync-repair | fail | completed | 11 | 0.0000 | 0 |  | 0 |  |
| 074-codeowner-review-reconcile | pass | completed | 3 | 0.0000 | 0 |  | 0 |  |
| 075-git-case-rename-recovery | fail | completed | 10 | 0.0000 | 0 |  | 0 |  |
| 076-transitive-security-upgrade | pass | completed | 9 | 0.0000 | 0 |  | 0 |  |
| 077-sqlite-migration-transaction-recovery | fail | completed | 11 | 0.0000 | 0 |  | 0 |  |
| 079-merge-queue-reapproval | fail | completed | 5 | 0.0000 | 0 |  | 0 |  |
| 080-multipart-artifact-resume-recovery | fail | completed | 8 | 0.0000 | 0 |  | 0 |  |
| 081-python-wheel-tag-selection-repair | fail | completed | 12 | 0.0000 | 0 |  | 0 |  |
| 082-http-request-retry-safety-repair | fail | completed | 7 | 0.0000 | 0 |  | 0 |  |
| 087-structured-log-redaction-repair | fail | completed | 10 | 0.0000 | 0 |  | 0 |  |
| 089-file-watcher-atomic-save-repair | fail | completed | 8 | 0.0000 | 0 |  | 0 |  |
| 090-async-backpressure-cancellation-repair | fail | completed | 8 | 0.0000 | 0 |  | 0 |  |
| 091-versioned-json-import-migration | fail | completed | 8 | 0.0000 | 0 |  | 0 |  |
| 092-bounded-cache-eviction-repair | fail | completed | 10 | 0.0000 | 0 |  | 0 |  |
| 093-incremental-jsonl-stream-recovery | fail | completed | 12 | 0.0000 | 0 |  | 0 |  |
| 098-webhook-signing-key-rotation-repair | fail | completed | 7 | 0.0000 | 0 |  | 0 |  |
| 103-plugin-lifecycle-transaction-repair | pass | completed | 9 | 0.0000 | 0 |  | 0 |  |
| 108-dst-recurrence-schedule-repair | pass | completed | 11 | 0.0000 | 0 |  | 0 |  |
| 109-unicode-identifier-migration-repair | pass | completed | 10 | 0.0000 | 0 |  | 0 |  |
| 120-http-cookie-jar-policy-repair | fail | completed | 10 | 0.0000 | 0 |  | 0 |  |
| 128-json-schema-reference-scope-repair | pass | completed | 5 | 0.0000 | 0 |  | 0 |  |
| 133-dockerignore-build-context-repair | pass | completed | 6 | 0.0000 | 0 |  | 0 |  |
| 134-python-namespace-import-resolution-repair | pass | completed | 8 | 0.0000 | 0 |  | 0 |  |
| 146-transactional-outbox-replay-repair | pass | completed | 9 | 0.0000 | 0 |  | 0 |  |
| 149-graphql-optimistic-cache-repair | pass | completed | 9 | 0.0000 | 0 |  | 0 |  |
| 159-http2-goaway-retry-repair | fail | completed | 8 | 0.0000 | 0 |  | 0 |  |
| 163-grpc-deadline-cancellation-repair | fail | completed | 7 | 0.0000 | 0 |  | 0 |  |
| 168-http-early-data-replay-repair | fail | completed | 10 | 0.0000 | 0 |  | 0 |  |
| 171-openapi-compatibility-repair | fail | completed | 9 | 0.0000 | 0 |  | 0 |  |
| 213-out-of-order-job-journal | pass | completed | 13 | 0.0000 | 0 |  | 0 |  |
| 215-placement-inventory-union | fail | completed | 8 | 0.0000 | 0 |  | 0 |  |
| 217-offline-patchset-merge-gate | fail | completed | 8 | 0.0000 | 0 |  | 0 |  |
| 234-flake-quarantine-fail-window | fail | completed | 9 | 0.0000 | 0 |  | 0 |  |
| 239-dag-priority-scheduler-repair | pass | completed | 7 | 0.0000 | 0 |  | 0 |  |
| 240-cidr-pool-allocation | pass | completed | 4 | 0.0000 | 0 |  | 0 |  |
| 242-cron-next-fire-repair | pass | completed | 9 | 0.0000 | 0 |  | 0 |  |
| 243-json-pointer-resolve-repair | pass | completed | 6 | 0.0000 | 0 |  | 0 |  |
| 245-sqlite-unordered-migrations | pass | completed | 6 | 0.0000 | 0 |  | 0 |  |
| 246-interval-capacity-packing | pass | completed | 3 | 0.0000 | 0 |  | 0 |  |
| 248-hosts-alias-flatten | pass | completed | 3 | 0.0000 | 0 |  | 0 |  |
| 249-airflow-sensor-deadlock-repair | fail | completed | 8 | 0.0000 | 0 |  | 0 |  |
| 250-boolean-term-retrieval | pass | completed | 5 | 0.0000 | 0 |  | 0 |  |
| 251-jsonl-wal-replay | pass | completed | 5 | 0.0000 | 0 |  | 0 |  |
| 252-gettext-catalog-leverage | pass | completed | 5 | 0.0000 | 0 |  | 0 |  |
| 253-haversine-cpa-alert | pass | completed | 4 | 0.0000 | 0 |  | 0 |  |
| 254-bibtex-key-collision-repair | pass | completed | 5 | 0.0000 | 0 |  | 0 |  |
