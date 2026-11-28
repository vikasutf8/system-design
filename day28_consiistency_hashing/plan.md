# Plan — Learn & Build Consistent Hashing

> **Rule for this file: APPEND ONLY.** Never overwrite. Update progress by appending a dated log entry at the bottom.

---

## Goal

Understand consistent hashing deeply enough to:

1. Explain modulo vs consistent hashing with math and real numbers.
2. Implement a production-grade ring (virtual nodes, weights, replicas, health checks) in NestJS.
3. Map the same idea onto databases, Redis, app servers, Kafka, and CDN edges.
4. Reason about resharding, failure, and trade-offs in interviews and production design reviews.

---

## Phase 1 — Problem & math (Day 1)

- [ ] Read `problem.md` end to end.
- [ ] Derive `N/(N+1)` movement for modulo yourself on paper.
- [ ] Compute movement for `N = 3, 10, 100, 1000` and compare with `1/(N+1)`.
- [ ] Explain to someone (or rubber duck) why ownership must be based on hash space, not server count.

**Deliverable:** one-paragraph answer to "Why not just use `hash % N`?"

---

## Phase 2 — Ring mechanics (Day 2)

- [ ] Read `learn.md` sections 1–5.
- [ ] Implement the ring from scratch in a scratch file (no copy-paste): hash, sorted array, binary search, wrap-around.
- [ ] Test with 3 nodes and 10 keys; print owner for each key.
- [ ] Add a node; verify only the expected arcs moved.

**Deliverable:** working 100-line ring implementation.

---

## Phase 3 — Virtual nodes (Day 3)

- [ ] Add 150 vnodes per node.
- [ ] Measure distribution with 1M keys; compute min/max/avg and std dev.
- [ ] Try 10, 50, 150, 500, 1000 vnodes; plot or tabulate skew.
- [ ] Explain why vnodes improve both balance and failure blast radius.

**Deliverable:** table of vnode count vs load skew.

---

## Phase 4 — Production hardening (Day 4)

- [ ] Weighted nodes (vnodes × weight).
- [ ] Replica selection (distinct physical nodes, walk clockwise).
- [ ] Health check + skip unhealthy nodes without ring mutation.
- [ ] Migration range calculation on add/remove.
- [ ] Hash tags (`{guild:123}:meta`) for locality.

**Deliverable:** ring with all edge cases covered by tests.

---

## Phase 5 — NestJS implementation (Day 5–6)

- [ ] Scaffold `nestjs/` project (already provided in this repo).
- [ ] Read every commented line in:
  - `src/consistent-hashing/consistent-hash-ring.ts`
  - `src/consistent-hashing/consistent-hashing.service.ts`
  - `src/consistent-hashing/consistent-hashing.controller.ts`
- [ ] Run `npm install && npm test`.
- [ ] Run `npm run start:dev`; hit endpoints with curl.
- [ ] Add a node via API; observe migration ranges and distribution shift.
- [ ] Kill a node; observe failover to the next healthy node.

**Endpoints to exercise:**

```bash
curl http://localhost:3000/ring/user:12345
curl http://localhost:3000/ring/distribution
curl http://localhost:3000/ring/nodes
curl -X POST http://localhost:3000/ring/nodes -H 'content-type: application/json' \
  -d '{"id":"redis-5","host":"127.0.0.1","port":6384}'
curl -X DELETE http://localhost:3000/ring/nodes/redis-5
```

**Deliverable:** running NestJS service with tests passing.

---

## Phase 6 — Component mapping (Day 7)

- [ ] Read `real-world.md`.
- [ ] For each component (DynamoDB, Discord, Cassandra, Redis, Kafka, CDN), answer:
  1. What is hashed?
  2. What is the unit of movement?
  3. How are replicas handled?
  4. What is the failure mode?
- [ ] Read `arch.md` section 6 and fill any gaps in your notes.

**Deliverable:** one-page comparison table (already in `real-world.md`; extend it).

---

## Phase 7 — Failure & resharding drills

- [ ] Simulate: add node, remove node, node down, node back.
- [ ] Write down what happens to in-flight reads/writes at each step.
- [ ] Design dual-read/dual-write migration for a Redis-like store.
- [ ] Decide: when do you delete source data? (Answer: after verification + TTL.)

**Deliverable:** sequence notes appended to `flow.md`.

---

## Phase 8 — Interview readiness

- [ ] Whiteboard the ring in under 2 minutes.
- [ ] Explain vnodes with the "many small arcs" analogy.
- [ ] Derive `1/(N+1)` movement on the spot.
- [ ] Discuss trade-offs: modulo vs CH vs rendezvous vs jump hash vs fixed slots.
- [ ] Design "shard 1B chat messages across 50 nodes" end to end.

---

## Test plan (what "correct" means)

| Test | Expected |
|---|---|
| Same key, same ring | Same node every time |
| 3 nodes, 1M keys | Each node ~33% ± 10% |
| Add 4th node | ~25% of keys move; existing-owner pairs only |
| Remove node | Only that node's keys move |
| Replicas(3) | 3 distinct physical nodes |
| Weight 2 | ~2× ownership of weight 1 |
| Unhealthy node | Skipped, ring unchanged, failover works |
| Hash tag | `{u1}:a` and `{u1}:b` land on same node |
| Empty ring | Clear error, not a crash |
| Duplicate add | No-op, no duplicate vnodes |

---

## Production checklist

- [ ] Ring built from shared membership config, not hardcoded per pod.
- [ ] Health checks with cooldown; no ring mutation on transient failure.
- [ ] Replication factor ≥ 2 for durability.
- [ ] Migration throttled + checkpointed + verified.
- [ ] Ownership/distribution metrics exported.
- [ ] Hot key detection and mitigation (local cache, coalescing).
- [ ] Documented runbook: add node, drain node, replace node.
- [ ] Load test: cluster survives `N-1` nodes.
- [ ] Version the ring config so clients converge after changes.

---

## Risks / open items

| Risk | Mitigation |
|---|---|
| Vnode count too low → imbalance | Use 150–200; monitor ownership % |
| Vnode count too high → slow rebuild | Cap total V; rebuild is `O(V log V)` |
| Health check flapping | Suspect state + cooldown + quorum membership |
| Stale membership view across pods | Config watch / gossip / versioned snapshots |
| Migration overload | Throttle, off-peak, rate limits |
| Hot partition key | Cannot fix with hashing; split key or add cache |
| Hash collision | 64-bit space makes it negligible; tie-break by nodeId |

---

## Progress log (append only)

- 2026-11-28 — Plan created. Phases 1–8 defined. NestJS scaffold pending verification.
- TODO: mark Phase 1–3 complete after running the exercises.
- TODO: record measured distribution numbers here.
