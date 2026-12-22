# Test-only compose override (fake upstream)

NOT for production. `compose.litellm-fake.yaml` is layered on `deploy/compose/compose.yaml` (profile `litellm`) to run the jllm-web stack with a real
LiteLLM proxy whose upstream is `test/fake-openai`, a deterministic fake model. It verifies the integration, not a real
provider. Run it through `test/stack/litellm_smoke.py` (see `docs/enterprise/litellm-smoke.md`). The default stack is unchanged.
