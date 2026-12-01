# Dylext + Sestacon — Step-by-Step Transformation Plan (Current → Target)

**Companion to:** `docs/Dylext_Sestacon_Architecture_Reference.md` (target).
**Nature:** a **transformation** plan delivered in **small chunks**. A working Dylext + Sestacon + gateway already exists; this document maps current → target and breaks the migration into the smallest safe, independently-shippable steps. **One step = one delivery** (narrow blast radius, test-first, verified before the next).

---

## 1. Current state (verified via Dylext `search_symbols`/`outline`, Sestacon `retrieve`)

- **Identity:** `Symbol.symbolPath` = `Type#member(params)`; impact ids `repo:path:symbolPath`. No `symbol_uri`/`repo://`, no `provider_mappings`.
- **Revision/freshness:** `epoch` (git HEAD) + `IndexGeneration` + `FreshnessGate` + `ResponseCache` (epoch-keyed, non-git bust). **No immutable `Snapshot`.**
- **Analysis contract:** tools return results directly. No `AnalysisResult`/`Evidence`/`analysis_id`/`get_evidence`/unified envelope.
- **Engine (reuse):** `ContextService`/`DynamicContextService`, `ImpactService`, `FreshnessGate`, `ResponseCache`, `LedgerService`/`LedgerStore`, `DigestStore`/`PgDigestStore` (Postgres+pgvector), `ParserPort`/`SkeletonExtractor`, `DiagnosticsPort`, `KnowledgeProvider`.
- **Transport:** `McpDispatcher`/`McpHttpController`/`McpStdioRunner`; engine-level tool surface.
- **Gateway:** proxy/aggregator (`GatewayProxy`, `McpAggregator`, `RouteRegistry`), not a workflow host.

## 2. Target & transformation map

| Subsystem | Current → Target | Where |
| :--- | :--- | :--- |
| Identity | `symbolPath` → canonical `symbol_uri` + `provider_mappings` | T1 shim, T2 first-class |
| Revision | `epoch`/`IndexGeneration` → immutable `Snapshot` + `worktree_fingerprint` | T2 |
| Relationships | 3-value status → 4 orthogonal dims (§18.B) | T2 |
| Orchestration | direct calls → `AnalysisOrchestrator` | T1 |
| Tool surface | engine tools → agent workflow + knowledge tools | T1 |
| Progressive evidence | direct results → `analysis_id`+`Evidence`+envelope+`get_evidence` | T1 |
| Ranking | ad-hoc → ADR-03 + budget + §10.5 sufficiency | T1 |
| Storage | Postgres `DigestStore` → `GraphStore`/`SnapshotStore` ports; SQLite local-first | T1 ports, T3 SQLite |
| Gateway | proxy → sole workflow surface | T1 |
| Sestacon | ad-hoc query → `resolveContext` + lifecycle + outbox | T1 contract, T4 lifecycle |

**Decisions:** D1 keep Postgres behind ports for the contract work, SQLite at T3. D2 evolve, compose over the engine. D3 Dylext-only proves the thesis; Sestacon additive (M4).

**Staging insight:** current `epoch`+`FreshnessGate`+`ResponseCache` already give correct freshness, so the **target contract ships on the current index first (T1)**, using `epoch` as the revision stamp — *before* the heavy `Snapshot`/`symbol_uri` rewrite (T2). Value and the thesis-proof land first.

---

## 3. How every step is delivered (chunk discipline)

Each numbered step below is ONE delivery. For each:
1. **Ground** with Dylext/Sestacon before editing.
2. **Test-first** — write the failing test, watch it fail.
3. **Smallest change** — touch one component/behavior; additive before destructive; keep old paths working until the step that removes them.
4. **Rebuild + restart** — `mvn -B -q -DskipTests package` → `dylext.sh restart`.
5. **Run & use** — exercise via `dx <tool>`/gateway REST; confirm against ground truth.
6. **Verify** — module build + the step's test + relevant e2e/probe; green = done.
7. **Commit** one chunk (local), then move to the next step. Do not batch steps.

A step is "done" only when its gate passes **and** the build/e2e is green. If a step grows beyond a small diff, split it.

---

## 4. Step-by-step

### Phase T0 — Prove the thesis (gate; no app code changes)
- **S0.1** Benchmark harness skeleton: task list (8–10 real tasks), token + `Grep/Glob/Read` capture, result schema. *Done:* harness runs an empty arm.
- **S0.2** Stock arm: run tasks with the plain agent, capture metrics. *Done:* stock numbers recorded.
- **S0.3** Dylext arm: same tasks using existing `search_symbols`+`impact_of`+`get_digest`. *Done:* dylext numbers recorded.
- **S0.4** Scoring: ≥5 runs/arm, paired CI95, sufficiency + completion. *Gate:* ≥20% tokens AND ≥30% fewer discovery calls → proceed; else fix ADR-03 ranking first.

### Phase T1 — Target contract over the current index (M1A)
- **S1.1** Unified envelope DTO (`analysis_id`, `repo_revision`=epoch, `status`, `limitations[]`, `omitted[]`, `tokens_used/budget`); wrap ONE existing read’s output, no behavior change. *Done:* one tool returns the envelope; schema test green.
- **S1.2** `AnalysisResult` + `Evidence` store (tables/port) + `analysis_id` generation + TTL/ring; evidence rows **self-contained** (AF-11). *Done:* persist+load round-trips in a test.
- **S1.3** `get_evidence` tool: load by `analysis_id`+`evidence_ids[]`; partial-existence + over-`max_tokens` semantics (§22.D). *Done:* `dx get_evidence` returns persisted items; partial/over-budget tests green.
- **S1.4** `symbol_uri` compat shim: derive `repo://…` from current ids; expose in envelope/evidence (additive). *Done:* every evidence item carries a stable `symbol_uri`.
- **S1.5** `AnalysisOrchestrator` skeleton coordinating ONE workflow (parallel fan-out + limitation collection). *Done:* orchestrator unit test with a mocked engine.
- **S1.6** `prepare_implementation_context` via orchestrator (resolve symbols + `impact_of` + rules-stub + Sestacon), returns envelope+evidence. *Done:* `dx prepare_implementation_context` on dylext returns real context.
- **S1.7** `analyze_impact` workflow (compose `impact_of` + certainty labels + `analysis_id`). *Done:* live call returns ranked impacted set with `omitted`.
- **S1.8** `explain_symbol` workflow (signature + relationships + linked docs). *Done:* live call on a known symbol.
- **S1.9** Knowledge tools via gateway routing: `get_project_context`, `search_knowledge`, `get_document` → Sestacon. *Done:* live calls return seeded knowledge.
- **S1.10** `ContextBuilder` ranking — add signals incrementally (structural distance → confidence → test-gap → token cost), ADR-03. *Done:* ranking unit tests per signal.
- **S1.11** Token budget trimming + `omitted` reporting + envelope token accounting + ≤20% overhead ceiling (§16.A). *Done:* over-ceiling emits `metadata_heavy`; budget test green.
- **S1.12** §10.5 sufficiency + overhead metrics wired to `LedgerService`. *Done:* metrics emitted per analysis.
- **S1.13** Gateway: expose workflow tools as the agent surface; engine tools internal. *Done:* `initialize` advertises the workflow tools.
- **S1.14** Invariant verification on the new surface: INV-05 (freshness on every workflow read), INV-06 (cache bust), INV-07 (degraded honesty); plus §23 git-hook/JGit check. *Done:* cache-on regression tests green.
- **S1.15** Run §10 M1A acceptance benchmark. *Gate:* warm p95 <300 ms, ≥30% tokens/≥40% calls, sufficiency ≥80%, overhead ≤20%, 100% contract compliance.

### Phase T2 — Snapshot model + identity canonicalization (M1B)
- **S2.1** `Snapshot` entity + status lifecycle (building/ready/failed) + `SnapshotStore` port, shadow-written (readers unchanged). *Done:* snapshots created on index, not yet read.
- **S2.2** `worktree_fingerprint` + snapshot identity key `(repo_id, base_revision, worktree_fingerprint)`. *Done:* two dirty edits map to distinct snapshots (test).
- **S2.3** File rows snapshot-scoped (migration + backfill). *Done:* files resolve by `snapshot_id`.
- **S2.4** Symbol rows snapshot-scoped & immutable. *Done:* reader sees single-snapshot symbols.
- **S2.5** Relationship rows snapshot-scoped. *Done:* edges resolve by `snapshot_id`.
- **S2.6** Reader isolation: workflows read the latest `ready` snapshot; map `epoch → snapshot_id`. *Done:* freshness tests pass against snapshots.
- **S2.7** Promote `symbol_uri` + `provider_mappings` to first-class (retire the shim). *Done:* canonical ids everywhere; shim removed.
- **S2.8** 4-dimension relationship schema + derive 3-value projection (AF-02/AO-07). *Done:* projection test green.
- **S2.9** Dirty-overlay snapshot + incremental reuse (content-hash). *Done:* uncommitted edit reflected without full reindex.
- **S2.10** Hot-name edge-reopen bound (§20.B): lazy/background re-resolve, capped sync batch. *Done:* hot-symbol edit stays O(changed) on the hot path.
- **S2.11** Partial-ready cold start (§14.A): target-first, `index_partial`. *Done:* first cold call answers partial instead of blocking.

### Phase T3 — SQLite local-first store (M1B)
- **S3.1** Finalize `GraphStore`/`SnapshotStore` ports over the Postgres adapter. *Done:* all storage access goes through ports.
- **S3.2** SQLite WAL adapter implementing the ports. *Done:* full suite green on SQLite.
- **S3.3** Config switch + forward-only migrations + corruption quarantine/rebuild (§13.C). *Done:* corrupt DB auto-rebuilds from Git.

### Phase T4 — Review, knowledge maturity, scale (M2–M5)
- **S4.1** `ChangeSet` builder (commit / working-tree). *Done:* diff hunks mapped to symbols.
- **S4.2** `review_change` + diff-grounded finding validation (`verified_on_diff`) + rule-coverage audit. *Done:* off-diff findings rejected.
- **S4.3** Review Rule Resolver (scoped Markdown rules). *Done:* scoped rules applied.
- **S4.4** `DiagnosticsPort` Semgrep/SARIF adapter (Extended Path, async). *Done:* ingested findings merged, never block Fast Path.
- **S4.5** `review_pull_request` (merge-base..head) + base-branch trusted rule policy. *Done:* head rule edits surfaced, not applied.
- **S4.6** Sestacon `resolveContext` contract + `staleness_status` fields. *Done:* contract test green.
- **S4.7** Sestacon lifecycle (approved/working/historical) + draft tools. *Done:* promotion flow.
- **S4.8** `repo.index.updated` outbox + idempotent consumer + staleness propagation. *Done:* rename re-binds doc links.
- **S4.9** Remote gateway + auth (M5). **S4.10** Centralized storage (M5). **S4.11** Grounded code-embedding recall provider, ADR-09 embed→resolve→verify (M5).

---

## 5. Cross-cutting (start in T1, continuous)
Validation (§28, correctness+security blocking, cost tracked) · Observability (§29, ledger KPI) · Security (§23 git-hook/JGit in T1) · Config (§27, externalize per step) · Sestacon seeding (ingest ADRs + arch doc; now seeded).

## 6. Sequencing & risk
T0 gates all. T1 ships the target surface in small steps on the current index (no snapshot rewrite). T2 is the heaviest change — deferred to where dirty-overlay needs it. Residual risk after T0: ranking sufficiency (ST-14) — §10.5 is the early-warning metric. Keep each step a small diff; if it grows, split it.
