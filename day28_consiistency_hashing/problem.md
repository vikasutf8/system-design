# Problem — Why Consistent Hashing Exists

> **Rule for this file: APPEND ONLY.** Never overwrite. Add new findings at the bottom.

---

## 1. Problem statement

We shard data across a dynamic set of nodes. We need a routing function:

```
route(key, nodes) -> node
```

that stays correct and cheap while `nodes` changes.

**Hard requirements**

| # | Requirement | Why |
|---|---|---|
| R1 | Deterministic across clients | No central routing table lookup on every request |
| R2 | Even key distribution | Avoid hot nodes / idle nodes |
| R3 | Minimal key movement on membership change | Resharding is expensive and risky |
| R4 | Sub-linear lookup | Routing happens on every request |
| R5 | Tolerate node failure | A single dead node must not remap the world |
| R6 | Support replication | Need primary + N backups for durability |

**Non-goals**

- Perfectly equal load (impossible with hashing alone).
- Handling hot keys (needs caching/splitting, not hashing).
- Replacing a consensus layer for membership (needs gossip/ZK/etcd in real systems).

---

## 2. Baseline: modulo hashing

```python
node = nodes[hash(key) % N]
```

### 2.1 Why it looks fine

- One line of code.
- `O(1)` lookup.
- Perfectly even distribution when hashes are uniform.

### 2.2 Why it fails

Ownership depends on `N` itself. Change `N` and almost every `key % N` changes.

Example with `N = 4 -> 5`:

| key hash | % 4 | node (4) | % 5 | node (5) | moved? |
|---|---|---|---|---|---|
| 10 | 2 | C | 0 | A | yes |
| 11 | 3 | D | 1 | B | yes |
| 12 | 0 | A | 2 | C | yes |
| 13 | 1 | B | 3 | D | yes |
| 14 | 2 | C | 4 | E | yes |
| 15 | 3 | D | 0 | A | yes |
| 16 | 0 | A | 1 | B | yes |
| 20 | 0 | A | 0 | A | no |

Only keys where `hash % 4 == hash % 5` stay put — a `1/5 = 20%` minority in this toy set. At scale it gets worse.

### 2.3 Exact movement math

For `N -> N+1`, a key stays only if:

```
hash % N == hash % (N+1)
```

This requires `hash` to be a multiple of `N(N+1)` plus a common remainder, so:

```
fraction staying  = 1 / (N + 1)
fraction moving   = N / (N + 1)
```

| Change | Fraction moved (exact) | At 1B keys |
|---|---|---|
| 4 → 5 | 80% | 800M |
| 10 → 11 | 90.9% | 909M |
| 100 → 101 | 99.0% | 990M |
| 1000 → 1001 | 99.9% | 999M |

**This is the core problem.** Resharding cost grows toward 100% as the cluster grows, exactly when you can least afford it.

### 2.4 Real-world consequences

1. **Cache stampede** — 99% of cache keys remap to the wrong node → mass misses → DB overload.
2. **Network saturation** — moving ~1B values between nodes.
3. **Long rebalancing windows** — hours/days of degraded performance.
4. **Dual-write complexity anyway** — you still need migration logic, so you pay complexity *and* movement.
5. **No locality** — you cannot say "move only the range owned by node X".
6. **Failure is worse** — losing one node of `N` forces a full remap, not just that node's share.

---

## 3. What a good solution must do

```
┌─────────────────────────────────────────────────────────────────┐
│  MODULO: change N  ->  ~all keys move  ->  full reshuffle       │
│                                                                 │
│  WANTED: change N  ->  only affected range moves  ->  handoff   │
└─────────────────────────────────────────────────────────────────┘
```

The key insight: **ownership must be based on the hash space, not on the count of servers.**
Then adding/removing a server only changes ownership of the space that server occupies.

That is exactly what consistent hashing does: nodes own **arcs of the hash ring**, not "slots `i % N`".

---

## 4. Formal comparison

| Property | Modulo | Consistent Hashing |
|---|---|---|
| Routing function | `h(key) % N` | successor(`h(key)`) on ring |
| Add node | `N/(N+1)` keys move | `1/(N+1)` keys move |
| Remove node | `(N-1)/N` keys move | only that node's keys move |
| Lookup | `O(1)` | `O(log V)` |
| Failure blast radius | global remap | neighbors absorb arcs |
| Rebalancing unit | whole keyspace | hash range |
| Implementation | trivial | moderate |
| Memory | `O(N)` | `O(N × V)` |
| Operational risk | very high | low, incremental |

Where `V` = virtual nodes per physical node (typically 100–200).

---

## 5. Cost example (why this matters in production)

Assume:

- 1B keys
- 100 Redis nodes
- Average value 1 KB
- Cross-AZ transfer cost `$0.02/GB`
- Rebuild/replication throughput 500 MB/s per node

Adding one node with modulo:

- ~990M keys move ≈ 990 GB
- Cross-AZ cost ≈ `$19.8k` (plus request costs)
- At 500 MB/s aggregate, ~33 minutes of pure transfer, realistically hours with overhead

With consistent hashing:

- ~10M keys move ≈ 10 GB
- Cross-AZ cost ≈ `$200`
- Seconds to minutes

Same cluster. Same operation. **~100× cheaper.**

---

## 6. Failure scenarios to design for

| Scenario | Naive behavior | Required behavior |
|---|---|---|
| Node dies | Keys map to dead node; errors | Skip unhealthy node, serve from successor/replica |
| Node returns | Stale data, duplicate ownership | Rejoin as suspect, sync ranges before serving |
| Node added | Mass remap (modulo) | Migrate only new arcs, dual-read during handoff |
| Node removed intentionally | Mass remap (modulo) | Drain ranges to successors, then remove |
| Network partition | Split brain | Quorum / gossip membership, not local health checks alone |
| Hot key | One node melts | Key splitting, local cache, request coalescing |

---

## 7. Acceptance criteria for our implementation

1. Adding a node moves ≈ `1/(N+1)` of keys (verify with 1M synthetic keys).
2. Each node owns ≈ `100/N`% of the ring (within ±10% for 150 vnodes).
3. Lookup is `O(log V)` and allocation-free in the hot path (no regex, no sorting).
4. Replicas are distinct **physical** nodes.
5. Unhealthy nodes are skipped without mutating ring membership.
6. Weighted nodes receive proportional share.
7. Ring rebuild on membership change is `O(V log V)`, not `O(K)`.
8. API exposes distribution for monitoring.

---

## 8. Open questions / append log

- 2026-11-28 — Initial problem framing, modulo math, cost example, acceptance criteria.
- TODO: quantify Kafka partition rebalance behavior (not classic consistent hashing).
- TODO: compare with rendezvous hashing (HRW) and jump consistent hash.
- TODO: test behavior with 10k vnodes and 500 nodes.
