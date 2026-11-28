# Flow — Consistent Hashing in Motion

> **Rule for this file: APPEND ONLY.** Never overwrite. Add new flows at the bottom.

---

## 1. Key lookup flow (happy path)

```
Client                App Server                 Ring (in memory)          Redis
  │                       │                            │                     │
  │ GET /profile/u:123    │                            │                     │
  ├──────────────────────►│                            │                     │
  │                       │ h = SHA256("u:123")        │                     │
  │                       ├───────────────────────────►│                     │
  │                       │                            │ binary search       │
  │                       │                            │ first vnode >= h    │
  │                       │                            │ wrap if needed      │
  │                       │◄───────────────────────────┤                     │
  │                       │ owner = redis-3            │                     │
  │                       │                            │                     │
  │                       │ GET u:123                  │                     │
  │                       ├────────────────────────────┼────────────────────►│
  │                       │◄───────────────────────────┼─────────────────────┤
  │◄──────────────────────┤ response                   │                     │
```

Steps:

1. Key is normalized (prefix, tenant, hash tag extraction).
2. `hash(key)` → 64-bit (or 128-bit) position.
3. Binary search finds the first vnode `>= h`; wrap to index 0 if past the end.
4. Owner = physical node of that vnode.
5. Health cache checked; if unhealthy, walk clockwise to next healthy vnode.
6. Read/write the owner (or its replica depending on consistency policy).

Latency budget: hashing + binary search is microseconds; the network dominates.

---

## 2. Add node / resharding flow

```
Operator            Control Plane              New Node D            Old Owners (B, C)
   │                     │                         │                       │
   │ add node D          │                         │                       │
   ├────────────────────►│                         │                       │
   │                     │ compute D vnodes        │                       │
   │                     │ affected arcs (B->D,    │                       │
   │                     │ C->D)                   │                       │
   │                     ├────────────────────────►│                       │
   │                     │                         │ join as "joining"     │
   │                     │                         │                       │
   │                     │ stream ranges           │                       │
   │                     ├─────────────────────────┼──────────────────────►│
   │                     │                         │◄──────────────────────┤
   │                     │                         │ keys + metadata       │
   │                     │ verify counts/checksums │                       │
   │                     │                         │                       │
   │                     │ mark D active           │                       │
   │                     │ publish ring vN+1       │                       │
   │                     ├────────────────────────►│                       │
   │                     │                         │                       │
   │                     │ (after TTL) delete old  │                       │
   │                     │ copies on B, C          │                       │
   │                     ├─────────────────────────┼──────────────────────►│
```

Key properties:

- Only arcs owned by D move. With 100 → 101 nodes, ~1% of keys move.
- Reads during migration: dual-read old + new owner, prefer new.
- Writes during migration: dual-write until cutover, then old copy expires.
- All app servers must receive ring version `vN+1`; stale clients can still route correctly to old owners until they refresh (dual-read protects them).

Failure during migration:

- Migration is checkpointed per range → resume, not restart.
- If D dies while joining, abort, delete partial data, retry later.
- If a source dies, pause that range; do not mark D active until complete.

---

## 3. Remove node / drain flow

```
Operator          Control Plane           Node B (draining)        Successors (C, A)
   │                   │                        │                       │
   │ drain B           │                        │                       │
   ├──────────────────►│                        │                       │
   │                   │ mark B "draining"      │                       │
   │                   ├───────────────────────►│ stop new writes       │
   │                   │                        │ (or proxy writes)     │
   │                   │ stream B ranges        │                       │
   │                   ├────────────────────────┼──────────────────────►│
   │                   │                        │                       │
   │                   │ verify + cutover       │                       │
   │                   │ remove B from ring     │                       │
   │                   │ publish ring vN-1      │                       │
   │                   ├───────────────────────►│ terminate             │
```

Steps:

1. Mark node `draining`; stop routing new writes to it (reads can continue).
2. For each vnode arc of B, find successor (clockwise, skipping B).
3. Stream keys → successor; verify.
4. Publish new ring; clients stop routing to B.
5. Keep tombstone/cooldown so lagging clients do not resurrect B.

Failure during drain:

- If a successor dies, reroute that range to the next healthy node.
- Never delete B's data until all ranges are verified on successors.

---

## 4. Node failure / failover flow

```
App Server                    Ring                    Redis-3 (down)
    │                           │                          X
    │ get("u:123")              │
    ├──────────────────────────►│
    │                           │ owner = redis-3
    │                           │ health(redis-3) = false
    │                           │ walk clockwise:
    │                           │   redis-3 (skip)
    │                           │   redis-1 (healthy) ◄── chosen
    │◄──────────────────────────┤
    │ read/write redis-1        │
    ├───────────────────────────┼──────────────────────────► (redis-1)
```

Important rules:

1. **Do not remove the node from the ring.** Mark it unhealthy; the ring stays stable.
2. Walk clockwise to the next **healthy** vnode, skipping duplicates of the same physical node.
3. If replicas exist, prefer the replica for the failed primary's keys (no remap needed).
4. If no healthy node exists for a key, fail fast with a clear error — do not loop forever.
5. Health checks have a cooldown; avoid flapping and mass failover.

Recovery flow:

```
redis-3 returns
  -> heartbeat succeeds
  -> mark "suspect" for N seconds
  -> if stable, mark active
  -> ring unchanged, traffic returns
  -> resync stale data (anti-entropy / hinted handoff) if replicas diverged
```

---

## 5. Replication flow

```
Write path:
Client -> primary (redis-3)
            ├── replicate -> redis-1 (next distinct vnode)
            └── replicate -> redis-4 (next distinct vnode)

Read path:
Client -> primary (default)
       -> replica (if primary unhealthy or read-from-replica policy)

Replica selection algorithm:
  idx = lowerBound(hash(key))
  seen = set()
  while len(result) < RF and scanned < ring.length:
      node = ring[idx].nodeId
      if node not in seen:
          result.add(node); seen.add(node)
      idx = (idx + 1) % ring.length
```

Failure matrix:

| Primary | Replica 1 | Replica 2 | Behavior |
|---|---|---|---|
| up | up | up | Normal |
| down | up | up | Promote replica 1; ring unchanged |
| down | down | up | Promote replica 2; alert |
| down | down | down | Data unavailable for that range; alert |

---

## 6. Virtual node creation flow

```
addNode(node, baseVnodes=150, weight=1):
  count = baseVnodes * weight
  for i in 0..count-1:
      vkey = node.id + "#" + i
      h = hash(vkey)
      entry = { hash: h, nodeId: node.id }
      insertSorted(ring, entry)

  for each new entry:
      prev = predecessor(entry.hash)     // old ring
      migrationRange = (prev.hash, entry.hash] -> node.id
```

Visual:

```
Before:   A0 ─────── B0 ─────── C0 ─────── (wrap)
After:    A0 ─ A1 ─ A2 ─ B0 ─ C0 ─ C1 ─ (wrap)
              ^    ^
              new vnodes; each takes a small arc
```

Properties:

- More vnodes → more, smaller arcs → better balance and failure spreading.
- Vnode count is a knob: 100–200 typical; 256 in Cassandra; 1,000+ rarely worth it.
- Rebuild cost is `O(V log V)` per membership change, where `V = N × vnodes`.

---

## 7. Health check loop (NestJS service)

```
every 5s:
  for each node:
      if node is "suspect" or "down":
          check health
      else:
          check health (lighter weight)
      if ok:
          failures = 0
          if suspect -> active
      else:
          failures++
          if failures >= threshold -> down
          else -> suspect

lookup:
  skip nodes in {down}
  include {suspect} (traffic still works, avoids false positives)
```

Health check options (in order of realism):

1. TCP connect to `host:port` with timeout (used in demo).
2. Protocol ping (`PING` for Redis, `SELECT 1` for Postgres).
3. HTTP `/health` endpoint.
4. Gossip/phi-accrual (Cassandra/Dynamo style) for large clusters.

---

## 8. NestJS request lifecycle (this repo)

```
main.ts
  -> NestFactory.create(AppModule)
  -> app.useGlobalPipes(new ValidationPipe(...))
  -> app.listen(3000)

AppModule
  -> imports ConsistentHashingModule

ConsistentHashingModule
  -> providers: ConsistentHashingService, HealthCheckerService
  -> controllers: ConsistentHashingController

ConsistentHashingService.onModuleInit()
  -> build ring from RING_NODES env (or demo defaults)
  -> start health check interval

GET /ring/:key
  -> controller parses key
  -> service.getNode(key)            // primary
  -> service.getReplicas(key, 3)     // replicas
  -> returns { key, primary, replicas }

POST /ring/nodes
  -> validate DTO
  -> service.addNode(dto)
  -> ring.addNode -> migration ranges
  -> response includes range count

DELETE /ring/nodes/:id
  -> service.removeNode(id)
  -> ring.removeNode -> affected ranges
  -> response includes range count

GET /ring/distribution
  -> ring.getDistribution()
  -> { "redis-1": 24.8, "redis-2": 25.2, ... }

GET /ring/health
  -> health cache snapshot
```

---

## 9. Migration state machine

```
        ┌──────────┐
        │  idle    │
        └────┬─────┘
             │ add node
             ▼
        ┌──────────┐   failure   ┌──────────┐
        │ joining  ├────────────►│ aborted  │
        └────┬─────┘             └────┬─────┘
             │ stream + verify          │ retry
             ▼                          │
        ┌──────────┐                    │
        │ active   │◄───────────────────┘
        └────┬─────┘
             │ drain
             ▼
        ┌──────────┐
        │ draining │
        └────┬─────┘
             │ verified
             ▼
        ┌──────────┐
        │ removed  │
        └──────────┘
```

Rules:

- A node only serves traffic in `active`.
- `joining` receives writes only after cutover (or via dual-write).
- `draining` stops new writes but serves reads until ranges are gone.
- `removed` keeps a tombstone for a cooldown period.

---

## 10. Append log

- 2026-11-28 — Added lookup, add/remove node, failover, replication, vnode, health loop, NestJS lifecycle, migration state machine flows.
- TODO: add a concrete curl transcript from the running NestJS service.
- TODO: add timing numbers for 1M-key distribution test.
