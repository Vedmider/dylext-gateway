# dylext-gateway

[![CI](https://github.com/Vedmider/dylext-gateway/actions/workflows/ci.yml/badge.svg)](https://github.com/Vedmider/dylext-gateway/actions/workflows/ci.yml)
[![Java 21](https://img.shields.io/badge/Java-21-orange.svg)](https://adoptium.net)
[![Spring Boot 3.3](https://img.shields.io/badge/Spring%20Boot-3.3-brightgreen.svg)](https://spring.io/projects/spring-boot)
[![License: BSL 1.1](https://img.shields.io/badge/license-BSL--1.1-blue.svg)](LICENSE)

The **single ingress** of the context stack. MCP clients call `POST /mcp`; REST clients call `/api/**`.

- **`/mcp`** — one tool list: every Dylext tool (code, workflow, review, file tools, session memory) passed
  through unchanged, plus gateway knowledge tools backed by Sestacon: `search_knowledge`,
  `get_project_context`, `get_document`, `resolve_context`, `save_working_document`,
  `update_working_document`, `promote_document`, and `sestacon_*` (retrieve, chat, documents, version).
  `prepare_implementation_context` and `explain_symbol` gain `linkedKnowledge` (approved docs linked to the
  target symbols/paths, within `knowledgeBudget`; `knowledge: false` turns it off).
- **`/api/**`** — reverse proxy to Sestacon (ingest, retrieve, chat, documents).
- **Event relay** — forwards Dylext's `index_events` (renames, deletions) to Sestacon so linked docs are
  marked stale, and reconciles after gaps.
- **Resilience** — per-provider rate limit, circuit breaker, bulkhead, retries for idempotent methods.

## Using it with your AI
Clone `dylext`, `sestacon` and `dylext-gateway` side by side, then tell your AI:
**"Read AGENTS.md in dylext-gateway and follow it."** That file is the agent: what the apps are for, how to start
them, how to connect (MCP or curl), which tool to call in which situation and how to read the results.
Claude Code picks it up automatically (`CLAUDE.md`, `.mcp.json`). Tool reference: [docs/TOOLS.md](docs/TOOLS.md).

## Design invariants (do not break)
- **Thin:** route, meter, guard and compose — never re-implement provider domain logic.
- **Stateless:** no DB; horizontally scalable.
- **Additive:** the provider tool surfaces pass through; existing agents keep working.

## Run
```bash
source ../dylext/env.sh && mvn -B verify      # ~100 tests
mvn -B spring-boot:run                         # :18070; Dylext on :18090, Sestacon on :18080
# MCP client: POST http://localhost:18070/mcp
```

Config (`src/main/resources/application.yml`): `gateway.providers.dylext-url|sestacon-url`, provider tokens
`gateway.providers.dylext-token|sestacon-token`, `gateway.auth.mode` = `loopback` (default, single user) |
`api-key` (hashed keys, expiry, per-key rate limit, reloadable `api-keys-file`) | `oidc` (JWT via JWKS).
Every guarded request writes one `gateway.audit` line (principal, tool, status). Startup logs a
`security_posture` WARN per unprotected path. Remote deployments: **[docs/SECURITY-HARDENING.md](docs/SECURITY-HARDENING.md)**
(auth, closing direct provider access, audit, TLS proxy).
Metrics: `GET /actuator/prometheus` (`gateway.proxy` timer tagged provider/method/status).

## Enterprise setup & support
The gateway is free for non-production use. If you want to run it in production — or want the whole
Dylext + Sestacon stack wired into your infrastructure without the lift — we offer commercial engagements:

- **Production/commercial license** — unlock production and competitive use before the Change Date.
- **Integration & setup** — deploy into your infrastructure (on-prem, VPC, or air-gapped) and wire the
  gateway + providers to your repositories, CI, IDEs, and AI agents / MCP clients.
- **Custom development** — new provider modules, routing/compose policies, and features prioritized for your roadmap.
- **Support & SLAs** — priority support, security reviews, upgrade assistance, and guaranteed response times.
- **Team enablement** — onboarding your engineers onto token-efficient, grounded AI workflows.

📩 Talk to us: **andrii.lisovets@gmail.com** — tell us your repos, scale, and the AI agents you run,
and we'll scope an integration.

## License
Source-available under the [Business Source License 1.1](LICENSE) — © 2026 Andrii Lisovets.
Non-production use is free; production use requires a commercial license until the Change Date
(2029-12-04 for v1.0.0), when each version converts to Apache-2.0.
