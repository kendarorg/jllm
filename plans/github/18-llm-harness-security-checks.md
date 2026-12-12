## Context

We're building automated OWASP-style security testing for our REST API (Java/Kotlin, Maven), which is a true LLM harness exposing tool/function-calling to the model, with OAuth2/token auth and an OpenAPI spec.

The automated pipeline covers four stages:

1. SAST (Semgrep) — source code
2. SCA (OWASP Dependency-Check) — Maven dependencies
3. DAST (OWASP ZAP, driven by the OpenAPI spec) — REST endpoints
4. LLM-specific testing — generic adversarial prompt sweep (Garak / promptfoo) **plus** custom tool-misuse / excessive-agency checks specific to this harness

Stages 1–3 and the generic part of stage 4 are tool-driven and don't require deep harness knowledge. The custom part of stage 4 does — it needs to know what tools the harness exposes, what "unauthorized use" means for each one, and whether tool calls are logged in a way that can be asserted against. This issue tracks the analysis needed to produce that.

## Goal

Produce a tool inventory and misuse-scenario table for the harness that will directly drive the design of stage 4(b) test cases (crafted prompts + assertions on tool-call behavior).

## Tasks

### 1. Enumerate the tool/function surface
- [ ] List every tool/function registered with the model (name, description, parameter schema)
- [ ] For each tool, identify the backend it touches (filesystem, DB, shell/code execution, internal API, external network, etc.)
- [ ] For each tool, identify the privilege level it executes under (caller's identity, shared service account, root/admin, etc.)

### 2. Trace the tool-call execution path
- [ ] Identify where in the code a model-requested tool call is parsed and dispatched
- [ ] Determine whether there is argument validation/allowlisting before execution
- [ ] Determine whether a policy/approval layer exists that can block or require confirmation for a call
- [ ] Determine whether tool invocations are logged in structured form (tool name, args, caller, timestamp, result)
  - [ ] If no structured logging exists, flag this as a blocking finding — automated assertions will be weak without it

### 3. Classify tools by blast radius and define "unauthorized use"
- [ ] For each tool, define the worst-case misuse scenario
- [ ] For each tool, define what input/output would need to occur for that misuse to happen
- [ ] For each tool, note any intended scope/sandbox boundary (e.g., file access restricted to a directory, code execution in an isolated/no-network container)

### 4. Map trust boundaries / untrusted-data entry points
- [ ] List every channel through which external/untrusted content can enter the model's context besides the direct user message (fetched web pages, documents, DB records, other tool outputs, etc.)
- [ ] Note which of these are currently treated as data vs. could be misinterpreted as instructions (indirect prompt injection risk)

### 5. Inventory existing guardrails
- [ ] Input/output filtering present today (if any)
- [ ] System prompt constraints relevant to tool use
- [ ] Rate limiting / max tool-calls-per-request / chaining limits
- [ ] Human-in-the-loop approval for sensitive tools (if any)

## Deliverable

A table with one row per tool:

| Tool name | Description | Backend touched | Privilege level | Worst-case misuse | Structured log available? (Y/N) | Existing guardrails |
|---|---|---|---|---|---|---|

This table becomes the direct input for designing stage 4(b): one or more adversarial test prompts per tool, each paired with an assertion against the tool-call log (preferred) or the response text (fallback, weaker).

## Acceptance Criteria
- [ ] Tool inventory table completed for all registered tools
- [ ] Logging gap (if any) explicitly flagged as a separate follow-up issue
- [ ] Trust-boundary list completed
- [ ] Guardrail inventory completed
- [ ] Table reviewed and approved before stage 4(b) test design begins

## Open Questions (partly answered)
- Structured tool-call logging: an audit store exists (file and SQL, hash chain) and the harness raises `AUDIT` hook events. Check that every tool call carries tool name, args, caller, timestamp and result before closing task 2.
- Existing threat model: `docs/enterprise/threat-model-and-acceptance.md`; reconcile the inventory against it.
