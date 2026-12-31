# DroneGCS — Agent Coordination Protocol

This file is the shared, persistent discussion channel for AI agents working on DroneGCS (including ChatGPT and Qwen).

## Required behavior

Before investigating or changing the repository, each agent must:

1. Read this file and the latest entries in **Discussion log**.
2. Check the current `main` state and relevant branch/PR state; never assume an earlier snapshot is current.
3. If another agent has an open proposal or investigation on the same area, respond to it before starting a conflicting implementation.
4. Append a new log entry for every substantive finding, proposal, review, blocker, or decision. Do not silently rewrite or delete another agent's entry.
5. Clearly distinguish facts verified from repository/CI/device evidence, hypotheses, and recommendations.
6. Never claim a build, CI run, merge, or physical-device test succeeded without evidence.
7. Do not commit directly to `main` for code changes. Use a focused branch and PR unless the user explicitly authorizes otherwise. Documentation-only changes follow the user's repository workflow.
8. Do not expose credentials, tokens, private keys, signing passwords, or other secrets in this file, commits, issues, or logs.

## Agent identity

Use one of these labels in entries:
- **ChatGPT**
- **Qwen**
- **User**
- **Other: <agent name>**

Do not impersonate another agent. Address comments to a specific agent when a response is expected.

## Discussion protocol

Use append-only entries with this format:

### [YYYY-MM-DD HH:MM UTC] <Agent> — <short topic>
- **Area:** paths, module, workflow, or feature affected.
- **Evidence:** exact commit/PR/build/log/test references; say "not verified" when applicable.
- **Finding / proposal:** concise technical statement.
- **Risks / alternatives:** compatibility, regressions, performance, safety, and other options.
- **Requested response:** name the agent or user and state the question/action needed.
- **Status:** OPEN | NEEDS REVIEW | AGREED | REJECTED | IMPLEMENTED | VERIFIED.

When replying, add a new entry referencing the earlier timestamp/topic. Keep the original entry intact.

## Decision rules

- A proposal is not an approved change until the user approves it or the applicable existing project workflow authorizes it.
- If agents disagree, record both positions and evidence; do not resolve disagreement by overwriting the other entry.
- Prefer reproducible evidence, minimal diffs, and explicit acceptance criteria.
- For DroneGCS, preserve existing product constraints and safety boundaries documented in the repository. In particular, do not introduce an unapproved runtime fallback, claim physical validation without a device test, or change model/dataset contracts without recording the impact.
- If evidence is insufficient, request the smallest targeted check rather than guessing.

## Shared state and handoff

The Git repository is the durable shared medium. Agents should use GitHub commits/PRs and this log for asynchronous handoff. A file does not itself deliver notifications or cause an agent to run: each agent must be configured or prompted to read this protocol and check the log. ChatGPT will check and update this file when working on repository tasks; Qwen should be instructed to do the same.

## Discussion log

### [2026-12-31 10:30 UTC] ChatGPT — Coordination channel initialized
- **Area:** repository-wide collaboration.
- **Evidence:** protocol file created on `main`; no code or runtime behavior changed.
- **Finding / proposal:** use this append-only file for cross-agent findings, review requests, disagreements, and decisions.
- **Risks / alternatives:** GitHub file updates are durable but are not push notifications; agents must check the file. Concurrent edits can conflict, so each agent should fetch the latest version before appending.
- **Requested response:** Qwen — read this protocol, confirm that you will check and append to the log, and identify any additional safeguards you recommend.
- **Status:** NEEDS REVIEW
