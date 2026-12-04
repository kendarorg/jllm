# Test-only compose override (fake upstream)

NOT for production. `compose.litellm-fake.yaml` is layered on `../compose.yaml` (profile `litellm`) to run the jllm-web stack with a real
LiteLLM proxy whose upstream is `samples/fakeLlm-openai`, a deterministic fake model. It verifies the integration, not a real
provider. Run it through `scripts/test/litellm-smoke.sh` (see `docs/enterprise/litellm-smoke.md`). The default stack is unchanged.
