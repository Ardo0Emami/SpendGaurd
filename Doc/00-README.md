# SpendGuard AI — Design Documentation

**Status:** Design Baseline v1.0 (`1.0`) · 2026-11-25 · no implementation yet

## Reading order

| Level | Doc | Read when you want to know… |
|---|---|---|
| Requirements | [SpendGuard_AI_Requirements.md](SpendGuard_AI_Requirements.md) | What the product must do |
| L0–L1 | [01 Architecture Overview](01-Architecture-Overview.md) — **canonical** | System context, containers, key decisions, vocabulary |
| L1 | [02 Architecture Decision Records](02-Architecture-Decision-Records.md) | Why each decision was made, alternatives |
| L2 | [03 Backend Component Design](03-Backend-Component-Design.md) | Core API modules, interfaces, transactions, outbox |
| L2 | [05 Security & Tenancy](05-Security-and-Tenancy.md) | AuthN/Z, isolation, permission matrix, threat model |
| L2 | [08 ML Pipeline & Inference](08-ML-Pipeline-and-Inference.md) | Synthetic data, features, training, serving, monitoring |
| L2 | [09 LLM Explanation Design](09-LLM-Explanation-Design.md) | Evidence snapshot, prompt/output contract, validation gate |
| L2 | [11 Frontend Design](11-Frontend-Design.md) | SPA structure, screens, accessibility |
| L3 | [04 Data Model](04-Data-Model.md) | Tables, constraints, indexes |
| L3 | [06 Policy Engine & Duplicate Detection](06-Policy-Engine-and-Duplicate-Detection.md) | Exact rule & matching algorithms |
| L3 | [07 Expense Lifecycle & Review Workflow](07-Expense-Lifecycle-and-Review-Workflow.md) | State machine, concurrency, idempotency, audit |
| L3 | [10 API Specification](10-API-Specification.md) | REST endpoints & contracts |
| Ops | [12 Deployment, DevOps & Observability](12-Deployment-DevOps-Observability.md) | Compose, CI/CD, logging, benchmark |
| Quality | [13 Testing Strategy & Traceability](13-Testing-Strategy-and-Traceability.md) | Test plan, AC → evidence matrix |
| Review | [14 Baseline v1.0 Change Report](14-Design-Baseline-v1.0-Change-Report.md) | What changed after the architecture review (SG-001…SG-018), verification status |
| Acceptance | [15 Implementation Checklist](15-Implementation-Checklist.md) · [16 Acceptance Report](16-Acceptance-Report.md) | Execution status and the final per-criterion PASS / FAIL / BLOCKED report with evidence (benchmark in `evidence/benchmark/`, local CI in `evidence/ci-local/`) |

## Stack at a glance

React 18 / TypeScript / Redux Toolkit / MUI → Nginx → Java 21 / Spring Boot 3 modular monolith → SQL Server 2022 · Python 3.12 / FastAPI / scikit-learn inference service · Claude API (optional; deterministic fake provider by default) · Docker Compose · GitHub Actions.

## Rule of precedence

Requirements > 01 Architecture Overview (§12 Design Baseline decisions first) > the owning document per 01 §12.1 > other docs. Each doc ends with an "Open points / assumptions" section; those are the items to confirm during review.
