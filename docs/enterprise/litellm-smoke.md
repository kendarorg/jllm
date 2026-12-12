# LiteLLM smoke, load and ZAP baseline (test stack)

> **The upstream model is a FAKE.** These tests run a real LiteLLM proxy, but its only model is
> `samples/fakeLlm-openai`, a deterministic OpenAI-compatible server that echoes the prompt. They verify the JLLM to
> LiteLLM **integration** (keys, limits, spend, errors, kill switch), not a real provider, answer quality, real token
> counts or real prices (the fake reports tokens as `ceil(chars/4)`; LiteLLM is configured with made-up prices so spend
> accrues). Pilot acceptance on the pilot's own proxy and model stays an owner task.

Nothing here is part of a jllm artifact, the web image or the default `deploy/compose` stack.

## Pieces

| Path | What |
|---|---|
| `samples/fakeLlm-openai/` | Standalone Maven project (not a module of the root pom), JDK only. `POST /v1/chat/completions` (also `stream=true` SSE, usage chunk with `stream_options.include_usage`), `GET /v1/models`, `GET /health`. Reply `FAKE-REPLY: <last user text>`. Markers in the user text: `[pad:N]` adds N words (inflates tokens, for TPM), `[fail:STATUS]` answers that HTTP status. Unit-tested (`mvn -f samples/fakeLlm-openai/pom.xml test`). |
| `deploy/compose/test/compose.litellm-fake.yaml` | Override of `deploy/compose/compose.yaml` (profile `litellm`): adds the fake, points LiteLLM at it (`litellm-fake-config.yaml`), publishes LiteLLM on `127.0.0.1:14000` (test only). |
| `scripts/test/stack.py` | Compose lifecycle (project `jllm-smoke`, random secrets in a private temp dir, ports 18080/18443) and a small API client. |
| `scripts/test/litellm_smoke.py` | E10/E21 smoke. |
| `scripts/test/load_test.py` | E32 minimal load test. |
| `scripts/test/zap_baseline.py` | E28 automated half (OWASP ZAP baseline). |

Needs docker with compose, python3 (standard library only), mvn (once, for the fake) and the image `jllm-web:smoke`
(`scripts/tools/build-web-image.sh jllm-web:smoke`; the scripts build it when missing; `JLLM_IMAGE` overrides the tag).
Each script brings the stack up, runs, and tears down containers, volumes and networks (`--keep` leaves it up;
`docker compose -p jllm-smoke down -v` removes it).

## Smoke (`scripts/test/litellm_smoke.py`)

Checks, each printed PASS or FAIL (exit code 1 on any FAIL):

1. provider `litellm` (`provisioned`) saved and made default; admin sync makes a key for every seeded user; status shows them.
2. A new user gets a LiteLLM key (alias = user id) carrying the role's limits (budget, duration, RPM, TPM).
3. A chat run goes web, Caddy, LiteLLM, fake and answers; LiteLLM records spend on the user's key; the spend and remaining
   budget are shown to the user (`GET /api/oauth`, cached about 30 s).
4. Saving the role's limits updates the existing key.
5. RPM limit (1/min) is enforced by the proxy and surfaced as an error to the user.
6. A tiny budget (0.002 USD) is exhausted; the next run is blocked with the budget message, not retried; the user sees no budget left.
7. Kill switch (`PUT /api/admin/runs`): on, a run start is refused with 503; off, runs work.
8. User delete removes the LiteLLM key; other users keep theirs.

Not covered: streaming usage from a real vendor, tool calls through the proxy, `/key/delete` for an unknown alias,
several nodes (see the [two-node test](open-test-recipes.md#two-node-test), which uses the offline fake provider), a real model's behaviour.

## Load (`scripts/test/load_test.py`)

`--users N --runs R --sse S --hold SECONDS`: N users do R runs each, S extra SSE connections are held open through Caddy.
Reports run latency (p50/p95/max), errors and SSE connections that stayed up. By default the server runs **one chat run at a
time per node** (`execution.maxParallel = 1`), so latency includes queue wait. Sandbox creation rate is not covered (the
test roles have no sandbox).

## ZAP baseline (`scripts/test/zap_baseline.py`)

Unauthenticated passive scan plus spider (`zap-baseline.py`) through the proxy; reports in `--out`. Not a penetration test.
Results are in the section below.

## Results

### 2026-12-04 run (stack: Caddy, jllm-web with PostgreSQL, LiteLLM `main-v1.80.0-stable`, fake upstream)

- Smoke: 21 of 21 checks pass (key provisioning with role limits, chat through LiteLLM, spend synced back, role-limit update
  of the key, RPM 429 surfaced, budget block surfaced and not retried, kill switch 503, user delete removes the key).
  Observed: the budget is enforced mid-run (the first call of a run can use the whole budget; the next call of the same run
  gets the budget error); the user's spend display is cached about 30 s.
- Load (8 users x 2 runs, 30 SSE connections held 20 s through Caddy): 16 of 16 runs ok, p50 0.85 s, p95 1.81 s, 30 of 30 SSE
  streams stayed open, 0 errors. A tiny stack with a free fake model: it shows no collapse at this size, not capacity.
- ZAP baseline (unauthenticated passive + spider, 62 rules pass, 0 FAIL, 6 WARN): Re-examine Cache-control Directives (1,
  fixed: `/api/**` now sends `Cache-Control: no-store`), Storable and Cacheable Content (7, static files only after the fix), CSP `script-src 'unsafe-eval'` (2, needed by the UI; accepted), Permissions-Policy header
  not set (fixed: `SecurityHeadersFilter` now sends it), Modern Web Application (informational), Cross-Origin-Embedder-Policy
  missing (7, not set: it can break cross-origin loads; open). The session cookie set at login has HttpOnly and SameSite=Strict but had no `Secure`
  flag behind the TLS proxy (seen in the smoke): fixed, it is now Secure when `jllm.web.public-url` is https or a trusted proxy sends
  `X-Forwarded-Proto: https` (re-run the smoke to confirm on the stack). Open: the authenticated surface (chat API, uploads, sandbox) is not scanned; an external pen test is still needed.

### Bugs found

- The session cookie had no `Secure` flag behind the TLS proxy (the container saw plain HTTP): fixed as above, unit-tested
  (`ClientAddressTest.cookieSecureFlag`).
- The budget-exhausted message said "monthly budget used up" whatever the budget duration (the trial role uses `1d`):
  now "budget used up" (`ModelException.BudgetExceeded`, tests and alerting page updated).

