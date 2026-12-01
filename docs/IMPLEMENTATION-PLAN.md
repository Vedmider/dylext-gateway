# Dylext + Sestacon — Implementation Plan

**Companion to:** `docs/Dylext_Sestacon_Architecture_Reference.md` (the target architecture).
**Nature:** an **evolution** plan. A working Dylext + Sestacon + gateway already exists; this plan closes the gap from the current code to the target architecture, and proves the cost thesis before heavy investment.

---

## 1. Grounding (verified against the running systems)

Established with Dylext (`list_repos`, `search_symbols`, `outline`) and Sestacon (`sestacon_retrieve`), not from memory:

- `dylext` is indexed at ~1440 symbols / 121 files; `dylext-gateway` ~180 / 22.
- The engine spine already exists and is reusable.
- The target's agent-facing *workflow* layer and stateless progressive-evidence contract do **not** yet exist.
- Sestacon's project-knowledge layer is effectively empty of design docs until seeded.

### Component gap table

| Architecture component | Current reality | Status | Action |
| :--- | :--- | :--- | :--- |
| `ParserPort`, `DiagnosticsPort`, `KnowledgeProvider` | present as real symbols | ✅ exists | reuse |
| `ImpactService` (impact / blast radius) | present (+ resolution fixes F-024/26) | ✅ exists | reuse |
| `ContextService` / `DynamicContextService` | present (Context Builder role) | ✅ exists | reuse, rename toward `ContextBuilder` |
| `FreshnessGate` | present | ✅ INV-05 partly done | verify on **every** read |
| `ResponseCache` | present (+ non-git bust, F-017) | ✅ INV-06 partly done | verify |
| `LedgerService` / `LedgerStore` | present | ✅ §29 KPI infra | wire to sufficiency/overhead metrics |
| MCP surface (`McpDispatcher`/`McpHttpController`/`McpStdioRunner`) | present | ✅ transport done | extend with workflow tools |
| Storage `DigestStore`/`PgDigestStore` | present (Postgres, not `GraphStore`/`SnapshotStore` naming or SQLite) | ◻ partial | port-ify + D1 decision |
| `AnalysisOrchestrator` (workflow coordinator) | not found | ❌ missing | **build** |
| Workflow tools: `prepare_implementation_context`, `analyze_impact` (workflow), `explain_symbol`, `review_change`, `get_evidence`, `get_project_context` | surface is engine-level (`search_symbols`/`impact_of`/`get_digest`…) | ❌ missing | **compose** |
| `analysis_id` + self-contained `Evidence` + unified envelope (status/limitations/omitted/tokens) | not present | ❌ missing | **build** |
| ADR-03 ranking + token budget + §10.5 sufficiency metric | partial (ranking signals exist in spec, not wired to a budgeted assembler) | ◻ partial | **build** |
| Sestacon project-knowledge content | `sestacon_retrieve` → 0 hits for design knowledge | ❌ empty | **seed** |

Good news: three of five ports, plus transport, impact, freshness, cache, and the ledger KPI already exist. **M1A is a thin composition layer, not a rewrite.**

---

## 2. Up-front decisions

- **D1 — Storage form:** keep Postgres behind the port interfaces for M1A (don't block the thesis on a storage rewrite); formalize `GraphStore`/`SnapshotStore` naming and add the SQLite local-first store at M1A→M1B.
- **D2 — Build strategy:** evolve the existing codebase (the spine is here); build workflow tools as a thin composition over the engine, not a greenfield.
- **D3 — Scope for the MVP proof:** Dylext-only delivers the primary cost thesis (§1 core-vs-additive); Sestacon stays additive and becomes load-bearing at M4.

---

## 3. Phase 0 — Prove the thesis (gate), ~1–2 weeks

Attacks the one fundamental open risk (AO-01): *does it actually save tokens?* Uses the existing engine — **no new build**.

- Harness: 8–10 real tasks on `/local/IdeaProjects/dylext` + one Go repo. Arms: stock agent vs. agent + existing Dylext (`search_symbols` + `impact_of` + `get_digest` as a manual `prepare_implementation_context`).
- Measure (§10 methodology): session tokens, `Grep/Glob/Read` count, first-response sufficiency, task completion; paired, ≥5 runs/arm, CI95.
- **Gate:** ≥20% tokens AND ≥30% fewer discovery calls → proceed. Below → fix ADR-03 ranking before building the polished layer.
- Deliverable: the numbers + a reusable benchmark harness (becomes the §28 cost-regression gate).

---

## 4. Phase 1 — M1A thin vertical slice (composition layer), ~4–6 weeks

Only after Phase 0 passes. The M1A critical path is exactly four missing pieces:

1. **`AnalysisOrchestrator`** — compose `ContextService` + `ImpactService` + `KnowledgeProvider` + `FreshnessGate`; parallel sub-queries; collect partial-failure limitations.
2. **Agent-facing workflow tools** on the gateway — `prepare_implementation_context`, `analyze_impact`, `explain_symbol`, `get_project_context`, `get_evidence` — as compositions over the engine tools.
3. **Stateless progressive evidence** — `analysis_id` + self-contained `Evidence` persistence (AF-11) + the unified envelope + envelope token accounting (§16.A).
4. **ContextBuilder ranking** to ADR-03 + token budget + §10.5 sufficiency metric wired to `LedgerService`.

Verify (do not rebuild) the already-present invariants: INV-05 freshness-on-read on every tool, INV-06 non-git cache invalidation, INV-07 degraded-source honesty.

**Gate:** §10 M1A acceptance criteria — warm p95 `<300 ms`, ≥30% tokens / ≥40% calls, sufficiency ≥80%, envelope ≤20%, 100% contract compliance.

---

## 5. Phases 2–5 (per §10 roadmap, each gated)

- **M1B:** dirty-overlay + `worktree_fingerprint`; incremental reuse with hot-name reopen bound (§20.B); partial-ready cold start (§14.A); review-rule discovery; SQLite store behind the ports (D1).
- **M2:** `review_change`; diff-grounded finding validation; rule-coverage audit; optional Semgrep/SARIF via `DiagnosticsPort` (Extended Path).
- **M3:** `review_pull_request`; base-branch trusted rule policy; instruction-tamper surfacing.
- **M4:** Sestacon lifecycle (approved/working/historical); outbox `repo.index.updated`; staleness propagation.
- **M5:** remote gateway + auth + centralized storage; grounded code-embedding recall provider (ADR-09).

---

## 6. Cross-cutting workstreams (start in M1A, run continuously)

- **Validation & quality (§28):** graph precision/recall fixtures, parser conformance (§18.F), freshness/cache tests cache-on, contract-schema conformance, security negatives. Correctness + security **blocking**; cost **tracked**.
- **Observability (§29):** token-savings ledger as the live KPI (reuse `LedgerService`/`LedgerStore`); latency by concurrency; index-freshness lag; sufficiency/overhead; degradation rates.
- **Security (§23):** confirm JGit (no CLI hooks) / git-hook neutralization in M1A — it is a code-exec vector, not a later concern.
- **Config surface (§27):** externalize each tunable as it is introduced.
- **Sestacon seeding:** ingest ADRs + the architecture doc so `get_project_context` / `search_knowledge` return content (currently empty).

---

## 7. Development protocol (every round of app changes)

Mandatory loop for any change to Dylext or Sestacon code:

1. **Ground first** — use Dylext/Sestacon tools (`search_symbols`, `impact_of`, `outline`, `get_digest`, `sestacon_retrieve`) to locate and understand before editing.
2. **Change** test-first (write the failing test, watch it fail).
3. **Rebuild** — `mvn -B -q -DskipTests package` (Dylext), then `bash agents/tester/dylext.sh restart`.
4. **Run & use** — exercise the actual tool via `dx <tool>` / the gateway REST and confirm the new behavior against ground truth; never claim it works without running it.
5. **Verify** — module build + relevant e2e/probe case; both ruff gates for Python; `-race` stress for Go logstream/logapi where applicable.
6. **Re-ingest** any changed design doc into Sestacon so the knowledge layer stays current.

---

## 8. Sequencing & risk

- Phase 0 gates everything — do not build the polished layer on an unproven thesis.
- M1A is weeks (composition over existing code), not months.
- Invariants (INV-05/06/07) and the validation + observability workstreams start in M1A, because retrofitting them is exactly where the real product's defects (F-009/F-016/F-017/F-018) came from.
- Biggest residual risk after Phase 0: **ranking sufficiency** (ST-14) — the §10.5 metric is the early-warning signal; tune ADR-03 against it continuously.
