# Architecture — Consistent Hashing Across the Stack

> **Rule for this file: APPEND ONLY.** Never overwrite. Add new sections at the bottom.

---

## 1. Where consistent hashing sits

```
                          ┌───────────────────────┐
                          │       Clients         │
                          │  browsers / SDKs /    │
                          │  mobile apps          │
                          └───────────┬───────────┘
                                      │
                          ┌───────────▼───────────┐
                          │   CDN / Edge Layer    │
                          │  hash(URL) -> edge    │
                          │  (cache locality)     │
                          └───────────┬───────────┘
                                      │
                          ┌───────────▼───────────┐
                          │   Load Balancer       │
                          └───────────┬───────────┘
                                      │
              ┌───────────────────────┼───────────────────────┐
              │                       │                       │
      ┌───────▼───────┐       ┌───────▼───────┐       ┌───────▼───────┐
      │  App Server 1 │       │  App Server 2 │       │  App Server N │
      │  ring in mem  │       │  ring in mem  │       │  ring in mem  │
      └───────┬───────┘       └───────┬───────┘       └───────┬───────┘
              │                       │                       │
              └───────────────────────┼───────────────────────┘
                                      │
        ┌─────────────────┬───────────┼───────────┬─────────────────┐
        │                 │           │           │                 │
┌───────▼───────┐ ┌───────▼───────┐ ┌─▼─────────┐ ┌▼──────────────┐ ┌▼──────────────┐
│ Redis Cluster │ │ DB Shards     │ │  Kafka    │ │ Search /      │ │ Object Store  │
│ 16,384 slots  │ │ (hash shard)  │ │ partitions│ │ Cassandra     │ │ (S3 + index)  │
└───────────────┘ └───────────────┘ └───────────┘ └───────────────┘ └───────────────┘
```

Consistent hashing is a **routing primitive** used at multiple layers. Each layer hashes a different thing:

| Layer | Hash input | Goal |
|---|---|---|
| CDN edge | URL / path / asset id | Cache locality, avoid duplicate caching |
| App server | session id / user id / guild id | Sticky routing, local cache affinity |
| Redis | key (or hash tag) | Data placement |
| DB shards | tenant id / partition key | Even data + query locality |
| Kafka | message key | Ordered partition assignment |
| Cassandra/DynamoDB | partition key | Token range ownership |

---

## 2. Ring architecture (core component)

```
                       hash space 0 .. 2^64-1
                                    
                    A0(100)      B3(900)
                       \           /
              C7(850)   \         /   A12(1200)
                  \       \       /       /
                   \       \     /       /
                    \       \   /       /
                     \       \ /       /
                      \       X       /
                       \     / \     /
                        \   /   \   /
                         \ /     \ /
                    A7(5000)     C1(7000)
                    
  Each * = one virtual node. Multiple vnodes share one physical server.
  Key k hashes to h(k); walk clockwise to the first vnode -> owner.
```

### 2.1 Components

| Component | Responsibility |
|---|---|
| `Hasher` | SHA-256 (or MD5) → uniform 64/128-bit position |
| `RingIndex` | Sorted vnode positions + binary search |
| `NodeRegistry` | Physical nodes, weights, vnode counts, metadata |
| `HealthChecker` | Detect unhealthy nodes, cooldown, do not mutate ring |
| `ReplicaSelector` | Walk clockwise, pick distinct physical nodes |
| `MigrationPlanner` | Compute affected ranges on add/remove |
| `DistributionReporter` | Expose per-node ownership % for monitoring |
| `Router` | Public API: `getNode(key)`, `getReplicas(key, n)` |

### 2.2 Data structures

```
RingEntry = { hash: bigint, nodeId: string }

ring: RingEntry[]  sorted by (hash, nodeId)   // binary search O(log V)
nodes: Map<nodeId, RingNode>                  // O(1) metadata lookup
vnodesByNode: Map<nodeId, bigint[]>           // fast removal
```

Why a sorted array instead of a tree in Node.js?

- V = N × 150 (e.g. 100 nodes → 15,000 entries). Binary search over an array is extremely fast.
- Rebuild on membership change is `O(V log V)` and rare.
- No third-party dependency, no pointer chasing, cache friendly.

### 2.3 Lookup algorithm

```
getNode(key):
  h = hash(key)
  i = lowerBound(ring, h)          // first entry with hash >= h
  if i == ring.length: i = 0       // wrap around
  for attempts in 0..ring.length:
    entry = ring[(i + attempts) % ring.length]
    if entry.nodeId not in unhealthy:
      return nodes[entry.nodeId]
  throw NoHealthyNode
```

- Normal path: one binary search + one comparison → `O(log V)`.
- Failover path: linear walk, only when unhealthy nodes are present.
- Ring membership is **not** modified by health status (avoids flapping).

### 2.4 Virtual nodes

```
Physical node A (weight 1, 150 vnodes)
  A#0   -> hash 0x1a2b...
  A#1   -> hash 0x7f31...
  ...
  A#149 -> hash 0x9c02...

Physical node B (weight 2, 300 vnodes)
  B#0 ... B#299
```

- vnode hash = `hash(nodeId + "#" + i)`.
- Weighted node: `vnodes = baseVnodes × weight`.
- Ownership = sum of arcs preceding each vnode.
- Balance improves with `sqrt(V)`; 150 vnodes ≈ ±8% load skew.

---

## 3. Request path

```
1. Request arrives: GET /profile/user:12345
2. App server computes h = SHA256("user:12345")
3. Binary search ring -> owner = redis-3
4. Health check cache says redis-3 is healthy
5. Read/write redis-3 (primary)
6. Replicas for durability: walk ring -> redis-1, redis-4
7. If redis-3 fails: skip it, use next healthy node (or replica)
8. If key range is migrating: dual-read old + new owner, prefer new
```

All app servers must build the **same ring** from the same membership view. Membership is distributed via config service / gossip / K8s endpoints — not hardcoded per pod.

---

## 4. Resharding architecture

### 4.1 Add node

```
Before:   A ─────── B ─────── C ─────── (wrap to A)
After:    A ── B ── D ─────── C ─────── (wrap to A)

D's vnodes claim arcs previously owned by B and C.
Only keys in those arcs move: B -> D and C -> D.
A's keys do not move.
```

Steps:

1. Add node to registry (status = `joining`).
2. Compute its vnode positions and the arcs it will own.
3. For each arc, stream keys from current owner → new owner.
4. Dual-write or proxy reads during handoff.
5. Verify counts/checksums.
6. Mark node `active`; remove old copies after TTL.
7. Update all app servers' membership view.

### 4.2 Remove node

```
Before:   A ── B ── C ── D ── (wrap)
After:    A ────── C ── D ── (wrap)

B's arcs move clockwise to C (and other successors for other vnodes).
```

Steps:

1. Mark node `draining` (stop routing new writes to it).
2. Stream its ranges to successors.
3. Wait for replication / verify.
4. Remove from registry, rebuild ring everywhere.
5. Keep a tombstone/cooldown so stale clients do not route to it.

### 4.3 Migration safety

- Throttle migration bandwidth (do not starve live traffic).
- Checkpoint progress (resume after crash).
- Dual-read during handoff; writes go to new owner + old owner until cutover.
- Idempotent writes, versioned values, or last-write-wins with timestamps.
- Never delete source data until verification passes.

---

## 5. Failure and replication architecture

```
Key "user:123" -> primary redis-3
Replicas (walk clockwise, distinct physical nodes):
  redis-3 (primary) -> redis-1 -> redis-4

Write: client -> redis-3, then async/sync replicate to redis-1, redis-4
Read:  client -> redis-3 (or nearest replica depending on consistency)
Fail:  redis-3 down -> reads fail over to redis-1; ring unchanged
```

### 5.1 Health states

```
active   -> normal routing
suspect  -> missed N heartbeats, still receives traffic (avoid false positives)
down     -> skipped for new routing, replicas promoted
draining -> leaving cluster intentionally
joining  -> receiving data, not yet serving
```

### 5.2 Split-brain guard

Local health checks are not enough. Use:

- Gossip (Cassandra/Dynamo style) or a coordination service (etcd/ZooKeeper).
- Quorum-based membership changes.
- Fencing tokens / epochs so an old owner cannot accept writes after losing ownership.

---

## 6. Consistent hashing in each major component

### 6.1 Databases (DynamoDB, Cassandra, MongoDB)

- Partition key → hash → token range → node.
- Replication factor `RF=3` means each key lives on 3 consecutive distinct nodes.
- Adding a node streams only the ranges it takes over.
- Hot partition keys are the main failure mode (hash cannot split one key).

### 6.2 Redis

- Redis Cluster: 16,384 fixed slots, `CRC16(key) % 16384`.
- Slot → node mapping is cluster metadata, not a continuous ring.
- Resharding moves **slots**, not individual keys.
- Hash tags (`{user:123}:profile`) force related keys into the same slot.
- App-level Redis (non-cluster) often uses client-side consistent hashing (e.g., `ioredis` + custom ring, Twemproxy, Envoy).

### 6.3 App servers

- Stateless HTTP: any server can serve any request → hashing mainly for **sticky sessions** and **local cache affinity**.
- WebSocket gateways: route by user/guild id so the connection lands on the server holding session state.
- Must handle reconnects when membership changes (client re-resolves).

### 6.4 Kafka

- Partitions are the unit of parallelism; partition count is fixed per topic.
- Producer: `partition = hash(key) % numPartitions` (or sticky partitioning in newer clients).
- Consumer groups: partition assignment via Range/RoundRobin/Sticky/CooperativeSticky assignors — not classic consistent hashing, but the same goal: minimize partition movement on rebalance.
- Ordering guarantee is **per partition**, which is why hashing the right key matters (e.g., `orderId`, not `userId`, if order events must stay ordered).

### 6.5 CDN / edge

- `hash(URL)` → cache tier / edge node → improves hit ratio and avoids duplicate fetches.
- Nginx `hash $request_uri consistent;`
- HAProxy `balance uri` / `hash-type consistent`
- Envoy `ring_hash` and `maglev` load balancing policies.
- Cache keys often normalize the URL (strip query params, lowercase) before hashing.

---

## 7. Observability

Metrics every consistent-hashing system needs:

| Metric | Why |
|---|---|
| Ownership % per node | Detect imbalance / vnode collisions |
| Keys per node | Real load vs expected |
| Migration bytes/sec, keys/sec | Resharding progress |
| Migration errors / retries | Data safety |
| Lookup latency p50/p99 | Hot path health |
| Failover count per node | Flapping detection |
| Hot key rate | Hash cannot fix skew from a single key |
| Replica lag | Durability risk |

Alert on:

- Ownership deviation > 20% from expected.
- Migration stuck for > X minutes.
- Node unhealthy > threshold.
- Replica lag > threshold.

---

## 8. Trade-offs and alternatives

| Approach | Movement on add | Lookup | Notes |
|---|---|---|---|
| Modulo | ~100% | `O(1)` | Simple, unusable for dynamic clusters |
| Consistent hashing + vnodes | `~1/(N+1)` | `O(log V)` | Industry default |
| Rendezvous (HRW) | `~1/(N+1)` | `O(N)` | No ring, great for small N, trivial failover |
| Jump consistent hash | `~1/(N+1)` | `O(log N)` | Requires bucket IDs `0..N-1`, no weights, no arbitrary removal |
| Maglev hashing | `~1/N` | `O(1)` | Google's approach, lookup table per node, great for LB |
| Fixed slots (Redis) | slot-sized | `O(1)` | Simpler ops, coarser granularity |

Choose consistent hashing when you need: arbitrary node identities, weights, replicas, and incremental range migration.

---

## 9. Capacity planning

Given:

- `N` physical nodes
- `V` vnodes per node
- `K` keys
- average value size `S`

Ring memory: `N × V × ~50 bytes` (entry + node id reference) → 100 × 150 × 50B ≈ 750 KB. Negligible.

Load per node: `K × S / N`. Add 30–50% headroom for skew and failure of one node.

Failure headroom: if one node dies, its load is spread across the rest:

```
new load per surviving node ≈ total / (N - 1)
```

With `N=5`, losing one node raises per-node load by 25%. Plan capacity so the cluster survives `N-1` without saturation (or use replication + fast failover).

---

## 10. Append log

- 2026-11-28 — Initial architecture: layers, ring internals, request path, resharding, failure/replication, component usage, observability, trade-offs, capacity planning.
- TODO: add sequence diagrams for dual-read migration cutover.
- TODO: add NestJS module wiring diagram (service/controller/ring).
