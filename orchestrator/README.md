# SDLC orchestrator

The agentic orchestration layer: it takes a requirement for the URL shortener and drives
it through requirements → design → implementation → testing → documentation → release
readiness as an explicit dependency graph, with agents doing the work and humans owning
approvals. Dependency-free Java 17. It has its own tests and runs anywhere a JDK does.

```powershell
.\orchestrator\orchestrate.ps1 test
.\orchestrator\orchestrate.ps1 run --requirement orchestrator\requirements\02-brownfield.md --approvals my-approvals.properties
```

```bash
sh orchestrator/orchestrate.sh run --requirement orchestrator/requirements/02-brownfield.md --approvals my-approvals.properties
```

Copy [approvals/example.properties](approvals/example.properties) to start an approvals file.
The run stops at each human checkpoint. Record the decision, then
`orchestrate resume --run-id <id>`. Other commands: `stop`, `status`, `verify-audit`, `metrics`.

| Exit code | Meaning |
|---|---|
| 0 | Succeeded |
| 2 | Awaiting a human approval (resumable) |
| 3 | Safe-stopped: kill switch, deadline or policy block (resumable, nothing undone) |
| 4 | Rolled back: a critical stage failed and completed work was compensated |
| 5 | Failed: a non-critical stage failed, or compensation itself failed |

## The graph

```mermaid
graph LR
  requirements --> decompose
  requirements --> impact
  decompose --> design
  impact --> design
  design --> security-review
  security-review --> implement
  design --> implement
  implement --> unit-tests
  implement --> static-analysis
  implement --> docs
  unit-tests --> integration-tests
  integration-tests --> release-readiness
  static-analysis --> release-readiness
  docs --> release-readiness
```

`decompose` ∥ `impact` and `unit-tests` ∥ `static-analysis` ∥ `docs` run in parallel and
join at `design` and `release-readiness`. `security-review` is **not in the initial plan**.
The decomposition agent inserts it when the requirement touches protected components
(authorisation, migrations). Agents can only insert stages the pipeline lists as permitted
(`Pipeline.dynamicStage`). Anything else is rejected and audited.

| Stage | Agent | Gates and controls |
|---|---|---|
| requirements | Normalises criteria, assumptions, open ambiguities | Exit: must yield testable criteria. Sign-off when assumptions exist |
| decompose | Sequences tasks by architectural order | May re-plan (insert `security-review`) |
| impact | Maps vocabulary onto the real source tree; finds protected files and tests | Feeds change control |
| design | Joins both branches into one design note | Human sign-off |
| security-review | Scans migrations for destructive/locking DDL; reviewer checklist | HIGH risk: approval before it runs |
| implement | Applies a change set with per-file snapshots, or validates the working tree | Approval if protected paths in scope; write scope enforced; **rollback** |
| unit-tests | `mvn -B test` | Retries ×2 with backoff → fallback harness → fallback defer-to-CI (waiver) |
| static-analysis | Secret scan; config that references non-existent packages | Critical |
| docs | Every relative link and referenced repo path resolves | Critical |
| integration-tests | `mvn -B verify` (needs Docker) | Retries → defer-to-CI (waiver) |
| release-readiness | Joins all gates, checks every gate tested the same tree | Human sign-off |

## How a stage executes

```
entry gates ─▶ pre-execution policies ─▶ [human approval] ─▶ attempt 1..N (exit gates, backoff)
     │                 │ BLOCK → safe-stop          │ reject → fail          │ all failed
     ▼ fail            ▼                            ▼ pending → halt          ▼
   FAILED          BLOCKED                                             fallbacks (degraded)
                                                                              │
     post-execution policies ◀────────────────────────────────────────────────┘
       │ BLOCK → compensate this stage, FAILED
       ▼
     [waiver if degraded] ─▶ [sign-off if escalated/declared] ─▶ SUCCEEDED / WAIVED
```

- **Bounded retries.** 1–5 attempts per stage, exponential backoff. Non-retryable failures
  (a missing tool, a boundary violation) skip straight to fallback. Retrying cannot install Maven.
- **Fallback.** An ordered chain. Its result is always *degraded* and needs a human waiver.
  `defer-to-ci` refuses unless the CI workflow actually runs the deferred command, so
  "deferred" can never quietly mean "skipped".
- **Rollback.** When a critical stage fails, every completed stage with a compensating
  action is undone in reverse completion order. A post-execution policy block compensates
  the offending stage itself.
- **Safe-stop.** Pending approvals, policy blocks, the `STOP` file
  (`orchestrate stop --run-id <id>`) and the run deadline stop scheduling. In-flight stages
  finish, nothing is undone, and state is persisted so the run can resume.

## Governance

| Policy | Category | Rule |
|---|---|---|
| `secret-leak` | Security | Blocks any output or artifact containing credential material. The match is redacted in the audit |
| `change-control` | Change control | HIGH-risk stages and implementation over protected paths need approval *before* running |
| `compliance` | Compliance | Audit chain must verify before any non-LOW stage. Agents may write only to their stage dir or declared scope |

**Autonomy boundaries** are enforced by the engine, not by convention:

- An agent reads only the context keys its stage declares.
- It writes only keys in its own namespace (`<stage>.*`).
- It writes files only inside its declared scope.
- It can add stages only from the permitted list.
- It cannot approve anything. Only an approvals gateway can, and every decision is recorded
  against a named human.

## State, re-planning, lineage

Every context value carries producer, version and content hash. Each completed stage stores
a fingerprint of the exact inputs it consumed. On resume, and after every stage completes:

- a stage whose inputs changed is invalidated, together with everything downstream of it;
- once upstream re-runs, a downstream stage whose inputs turn out unchanged is **reused**,
  not re-run.

Editing the requirement re-plans the whole chain. Editing code re-plans from
`impact`/`implement` onward, because the tree hash is an input. Changing nothing re-runs
nothing.

Each run directory under `orchestrator/runs/` holds:

| File | Contents |
|---|---|
| `audit.jsonl` | Hash-chained, append-only record of every gate, policy verdict, attempt, retry, fallback, approval (with approver), plan change, invalidation and rollback. `verify-audit` detects any edit, deletion or reordering. Resume refuses a broken chain |
| `lineage.md` | Every agent decision with its rationale and the exact input versions it was based on |
| `state.properties` | Resumable state, written atomically after every transition |
| `report.md` | Stage table, mermaid graph with final statuses, session metrics |
| `stages/<stage>/` | Agent logs and artifacts (normalised requirement, task plan, impact analysis, design note, security review, release readiness) |

## Reliability metrics

Each session records the following, and `orchestrate metrics` aggregates them across history:

- stage success rate
- attempts, retries, fallbacks and rollbacks
- policy blocks and re-plans
- approvals requested, granted, rejected and pending
- end-to-end latency (p50/p95 across sessions)
- **stage MTTR**: first failed attempt → recovery by retry or fallback
- **pipeline MTTR**: failed or rolled-back run → next successful run

## Limitations

- Agents are deterministic analysers and tool runners. An LLM-backed agent fits behind the
  same `Agent` interface, and every gate, policy and approval around it is unchanged. That
  is the point of the design, but none is wired in.
- The write-scope check trusts the files an agent *declares*. A sandbox (container, OS-level
  ACLs) would make it a guarantee.
- The audit chain is tamper-evident, not tamper-proof. Anchor the head hash externally
  (CI artifact, ticket) for that.
- Single process. Parallel stages are threads, and the state file assumes one orchestrator
  per run.
