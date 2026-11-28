# Real-World Implementations of Consistent Hashing

> **Rule for this file: APPEND ONLY.** Never overwrite. Add new systems/case studies at the bottom.

Consistent hashing is rarely used in its textbook form. Every large system adapts it:

- **Ring + vnodes** → DynamoDB-style stores, Cassandra, app-level Redis clients
- **Fixed slots** → Redis Cluster (16,384)
- **Hash + partition count** → Kafka
- **Ring hash / Maglev tables** → CDNs and load balancers
- **Hash tags** → Redis Cluster, Discord-style guild locality

---

## 1. Amazon DynamoDB

```
┌─────────────────────────────────────────────────────────────────┐
│              AMAZON DYNAMODB                                    │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  DynamoDB uses consistent hashing for:                          │
│  • Partition key routing                                        │
│  • Automatic data distribution                                  │
│  • Seamless capacity scaling                                    │
│                                                                 │
│  Implementation:                                                │
│  • 2^128 hash space                                             │
│  • Virtual nodes for each storage node                          │
│  • Automatic rebalancing on node add/remove                     │
│                                                                 │
│  Scale:                                                         │
│  • Handles 10+ trillion requests per day                        │
│  • Zero-downtime scaling                                        │
│  • Sub-millisecond latency                                      │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

**What is hashed:** the partition key (e.g., `user_id`, `order_id`). Sort key does not affect placement — it only orders items inside a partition.

**How it maps to the ring:**

```
partition_key -> internal hash -> 128-bit token -> partition (hash range)
```

DynamoDB is the commercial descendant of the Dynamo paper. Internally, partitions own key ranges; adding capacity splits/moves ranges, not the whole table.

**Why it matters:**

- A single partition is capped (historically ~10 GB, ~3,000 RCU / 1,000 WCU). Good partition key design = even spread.
- Hot partition = throttling even when the table has spare capacity → adaptive capacity helps, but cannot fix a single ultra-hot key.
- On-demand mode + automatic splitting hides most resharding from the user.

**Lessons for our implementation:**

- Hash the **partition key only**; keep related items together via sort key.
- Expose per-partition metrics; throttling is the real-world symptom of bad hashing.
- Rebalancing must be automatic and invisible, or operators will avoid scaling.

**Trade-offs:**

- Great: fully managed, zero-downtime scaling, predictable routing.
- Cost: hot partitions, 400 KB item limit, no cross-partition transactions at scale (TransactWriteItems is limited), vendor lock-in.

---

## 2. Discord — guild/message routing

```
┌─────────────────────────────────────────────────────────────────┐
│              DISCORD MESSAGE ROUTING                            │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  Discord uses consistent hashing for:                           │
│  • Routing messages to correct servers                          │
│  • Guild (server) data distribution                             │
│  • Voice channel routing                                        │
│                                                                 │
│  Why it matters:                                                │
│  • 150+ million monthly active users                            │
│  • Adding servers doesn't disrupt active voice calls            │
│  • Guild data stays together (locality)                         │
│                                                                 │
│  Key insight:                                                   │
│  • Hash on guild_id, not message_id                             │
│  • All messages for a guild go to same shard                    │
│  • Enables efficient queries within a guild                     │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

**The key design decision: choose the right hash key.**

```
Bad:  hash(message_id) -> messages of one guild scatter across all shards
      "fetch last 50 messages in #general" becomes a scatter-gather query

Good: hash(guild_id)   -> all of a guild's messages live on one shard
      "fetch last 50 messages in #general" is a single-partition query
```

Discord's storage layer (Cassandra/ScyllaDB lineage) uses `channel_id`/`guild_id` style partition keys so that reads for a channel are local to one node. Gateway sessions are sharded by guild so that events for a guild are handled by a consistent set of processes.

**Voice routing:**

- A voice channel is pinned to a voice server (media node).
- Adding capacity must not migrate live calls → new channels go to new nodes; existing calls drain naturally.
- This is consistent hashing in spirit: **stable assignment + incremental movement**, with "don't move live sessions" as a hard constraint.

**Lessons for our implementation:**

- The hash key is a product decision, not just an infra decision.
- Locality (all guild data together) often beats perfect balance.
- Hash tags (`{guild:123}`) can enforce co-location in slot-based systems.

**Trade-offs:**

- Great: query locality, predictable routing, incremental scaling.
- Cost: large guilds become hot partitions (one guild = one shard); needs per-guild sharding or special handling for mega-guilds.
- Cost: rebalancing must avoid disrupting live sessions → drain, don't move.

---

## 3. Apache Cassandra / ScyllaDB

```
┌─────────────────────────────────────────────────────────────────┐
│              CASSANDRA PARTITIONING                             │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  Cassandra's architecture is BUILT on consistent hashing:       │
│                                                                 │
│  Token Ring:                                                    │
│  • Each node owns a range of tokens                             │
│  • Partition key → Murmur3 hash → Token → Node                  │
│  • Virtual nodes (vnodes) enabled by default                    │
│                                                                 │
│  Configuration:                                                 │
│  # cassandra.yaml                                               │
│  num_tokens: 256  # Virtual nodes per physical node             │
│  partitioner: org.apache.cassandra.dht.Murmur3Partitioner       │
│                                                                 │
│  Operations:                                                    │
│  • nodetool status  - Shows token ranges per node               │
│  • nodetool ring    - Shows full token ring                     │
│  • Adding node: Cassandra automatically streams data            │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

**How it works:**

```
partition_key --Murmur3--> token (64-bit signed)
token ring: -2^63 ................ 0 ................ 2^63-1
each node owns one or more ranges; RF=3 -> 3 consecutive distinct nodes
```

**Replication:**

- The first node clockwise is the primary replica.
- The next `RF-1` **distinct** nodes clockwise hold replicas.
- Writes use consistency levels (`ONE`, `QUORUM`, `ALL`); reads too.
- `QUORUM + QUORUM > RF` gives strong-ish consistency.

**Vnodes:**

- `num_tokens: 256` per node is the modern default.
- Old default: 1 token per node → painful rebalancing and uneven load.
- Vnodes let a new node take small ranges from many nodes instead of one huge range.

**Adding a node:**

```bash
# 1. Configure cassandra.yaml (cluster name, seeds, num_tokens)
# 2. Start the node; it joins as UN (Up Normal) after streaming
nodetool status
# 3. Watch streaming progress
nodetool netstats
# 4. Cleanup old data on former owners
nodetool cleanup
```

**Lessons for our implementation:**

- Replication = "walk clockwise, skip duplicates" — exactly our `getReplicaNodes`.
- Vnodes are not optional at scale.
- `nodetool cleanup` exists because migration leaves stale data behind — plan for it.

**Trade-offs:**

- Great: masterless, linear scale, tunable consistency, multi-DC.
- Cost: operational complexity, compaction/repair overhead, hot partitions still possible, JVM tuning (Cassandra).

---

## 4. Redis Cluster — hash slots

```
┌─────────────────────────────────────────────────────────────────┐
│              REDIS CLUSTER                                      │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  Redis Cluster uses a variant called "hash slots":              │
│                                                                 │
│  • 16,384 hash slots (not continuous ring)                      │
│  • Key → CRC16(key) % 16384 → Slot → Node                       │
│  • Each node owns a subset of slots                             │
│                                                                 │
│  Example:                                                       │
│  ─────────────────────────────────────────────                  │
│  Node A: Slots 0-5460                                           │
│  Node B: Slots 5461-10922                                       │
│  Node C: Slots 10923-16383                                      │
│                                                                 │
│  "user:123" → CRC16 → 7892 → Node B                             │
│                                                                 │
│  Resharding: Move slots between nodes                           │
│  redis-cli --cluster reshard 127.0.0.1:7000                     │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

**Why slots instead of a continuous ring?**

1. **Compact metadata** — every node only needs a 16,384-bit map (~2 KB) of slot ownership.
2. **Gossip-friendly** — slot ownership is easy to disseminate and version.
3. **Coarse movement** — move whole slots; simple, idempotent, easy to throttle.
4. **`MOVED` / `ASK` redirects** — clients get corrected during migration.

**Routing details:**

```
CLUSTER KEYSLOT user:123  -> 7892
Client caches slot -> node map
If wrong node: -MOVED 7892 10.0.0.12:6379  (permanent, update map)
If migrating:  -ASK 7892 10.0.0.13:6379     (temporary, this query only)
```

**Hash tags (locality):**

```
{user:123}:profile  -> CRC16("user:123") -> same slot
{user:123}:cart     -> same slot
```

Useful for multi-key operations (`MGET`, transactions, Lua) that require all keys in one slot.

**Resharding:**

```bash
redis-cli --cluster reshard 127.0.0.1:7000
# MIGRATE moves keys slot by slot
# Both source and target know the slot is migrating -> ASK redirects
```

**Lessons for our implementation:**

- Fixed slots trade flexibility for operational simplicity.
- Redirects (`MOVED`/`ASK`) are how clients stay correct during migration.
- Hash tags are a cheap way to buy locality.

**Trade-offs:**

- Great: `O(1)` routing, simple metadata, mature tooling, slot-level resharding.
- Cost: 16,384 slots is coarse (minimum ~1/16384 of keyspace per slot), no cross-slot multi-key ops without tags, cluster mode requires smart clients, failover needs replicas + quorum.

---

## 5. Apache Kafka — partition assignment

Kafka is **not** classic consistent hashing, but solves the same problem with partitions.

**Producer routing:**

```
Default partitioner:
  key == null -> sticky partition (batch to one partition, rotate)
  key != null -> murmur2(key) % numPartitions   (keeps mapping stable)

Older/default Java client: hash(key) % numPartitions
```

- Partition count is fixed per topic (can only increase, never decrease).
- Adding a **broker** moves partition **replicas/leaders**, not the key→partition mapping.
- Adding **partitions** changes `key % numPartitions` for some keys → ordering can break for those keys. Plan partition count upfront.

**Consumer group rebalancing:**

```
Topic partitions: P0 P1 P2 P3 P4 P5
Consumers: C1, C2, C3

Range assignor:        C1:[P0,P1]  C2:[P2,P3]  C3:[P4,P5]
Sticky assignor:       minimizes movement on rebalance
CooperativeSticky:     incremental rebalance, no stop-the-world
```

The goal is the same as consistent hashing: **minimize data/assignment movement when membership changes**.

**Ordering:**

- Ordering is guaranteed **per partition only**.
- Choose the key based on ordering needs:
  - `order_id` → all events of an order ordered.
  - `user_id` → all events of a user ordered (but a hot user = hot partition).
  - `null` → round-robin/sticky, no ordering.

**Lessons for our implementation:**

- Consistent hashing maps keys → nodes; Kafka maps keys → fixed partitions, then partitions → brokers.
- Partition count is a capacity decision, not an elastic one.
- "Hot partition" is the same failure mode in both worlds.

**Trade-offs:**

- Great: high throughput, ordering per partition, replay, ecosystem.
- Cost: partition count planning, rebalance pauses (improved with cooperative sticky), hot keys, no arbitrary key→broker remap without partition changes.

---

## 6. Netflix — EVCache, Dynomite, edge routing

Netflix runs one of the largest memcached/Redis-style caching fleets in the world. Consistent hashing appears in several places:

**EVCache (memcached caching layer):**

- Keys are distributed across memcached shards; clients use a hashing scheme to pick a shard.
- Replication across zones (`us-east-1a/b/c`) for resilience.
- Adding capacity should not invalidate the entire cache → incremental shard addition.

**Dynomite (Dynamo-style data store, Netflix OSS):**

- Explicitly implements the Dynamo paper: **consistent hashing with virtual nodes**, replication factor, hinted handoff, anti-entropy.
- Token ownership is gossiped; adding a node moves only its ranges.

**Playback / edge routing:**

- Requests are routed to the nearest healthy edge/Open Connect appliance.
- Assignment is stable and capacity-aware; draining an edge must not disrupt active streams.

**Lessons for our implementation:**

- Cache fleets are where consistent hashing pays off most: a bad remap = 100% miss rate.
- Multi-zone replication + consistent hashing = survive a zone loss without a global remap.
- Stable assignment matters for long-lived connections (video streams, WebSockets).

**Trade-offs:**

- Great: huge cache hit ratios, zone resilience, incremental scale.
- Cost: client complexity (ring + health + zone awareness), stale data during failover, thundering herd on mass eviction.

---

## 7. CDN / edge servers

```
Client -> DNS/Anycast -> nearest edge -> cache tier -> origin
                          |
                          +-- consistent hash of URL picks the cache tier
```

**Why hash at the edge?**

- Two edges requesting the same object should ideally hit the same parent cache → higher hit ratio.
- Hashing by URL avoids duplicating cache entries across every tier.
- On cache tier failure, only that tier's URLs move (consistent hashing), not the whole cache.

**Real implementations:**

| System | Mechanism |
|---|---|
| Nginx | `hash $request_uri consistent;` (ketama-style ring) |
| HAProxy | `balance uri` + `hash-type consistent` |
| Envoy | `ring_hash` policy, `maglev` policy |
| Varnish | `hash` director with consistent mode |
| Akamai/Fastly/CloudFront | Internal consistent hashing / anycast + cache hierarchy |

**Maglev (Google):**

- Builds a fixed lookup table (e.g., 65,536 entries) per service.
- Lookup is `O(1)` (one table access), not `O(log V)`.
- Adding/removing a backend changes only ~`1/N` of entries.
- Great for L4/L7 load balancers where lookup speed dominates.

**Cache key normalization matters more than the hash:**

```
https://x.com/a?utm_source=fb  and  https://x.com/a
should hash the same -> strip tracking params before hashing
```

**Lessons for our implementation:**

- For CDNs, the "key" is a normalized URL, not a user id.
- `O(1)` table-based hashing (Maglev) can beat tree-based rings in the hot path.
- Failure handling must be fast: a dead cache tier should be skipped immediately.

**Trade-offs:**

- Great: cache locality, incremental scale, low lookup cost.
- Cost: cache key design, purge/invalidation complexity, hot objects still hot (hash cannot split a single URL).

---

## 8. Other notable users

| System | How it uses hashing | Unit of movement |
|---|---|---|
| **Memcached clients (Ketama)** | Consistent hashing ring with ~160 vnodes per server | Server arcs |
| **Twemproxy** | Ketama-style distribution across Redis/Memcached | Server arcs |
| **MongoDB** | Hashed shard key → MD5 hash → chunk ranges | Chunks |
| **ScyllaDB** | Cassandra-compatible token ring, vnodes | Token ranges |
| **Riak** | Consistent hashing + vnodes (Dynamo lineage) | Partitions |
| **Voldemort** | Consistent hashing + replication (LinkedIn) | Partitions |
| **Envoy** | Ring hash / Maglev for upstream LB | Host entries |
| **etcd** | Consistent hashing for client-side gRPC LB (older) | Endpoint arcs |

---

## 9. Cross-system comparison

| System | Hash input | Ring type | Vnodes/slots | Replication | Migration unit |
|---|---|---|---|---|---|
| DynamoDB | Partition key | 128-bit ring (internal) | Yes (internal) | Multi-AZ, managed | Key ranges |
| Discord | Guild/channel id | App-level sharding | N/A | DB-level | Guilds/channels |
| Cassandra | Partition key | 64-bit token ring | 256 default | RF (3 typical) | Token ranges |
| Redis Cluster | Key (CRC16) | 16,384 slots | Fixed slots | Async replicas | Slots |
| Kafka | Message key | Fixed partitions | N/A | ISR replicas | Partitions |
| Netflix EVCache | Cache key | Client ring | Yes | Cross-zone | Shards |
| Nginx/HAProxy | URL/path | Ketama ring | Yes | Upstreams | Arcs |
| Envoy Maglev | Connection/flow | Lookup table | 65,536 entries | Host sets | Table entries |

---

## 10. What we copy in the NestJS implementation

1. **Ring + vnodes** (Cassandra/Dynamo style) with `SHA-256 -> 64-bit BigInt`.
2. **Replica selection** walking clockwise over distinct physical nodes (Cassandra RF).
3. **Health-based skipping** without ring mutation (client-side failover).
4. **Weighted nodes** via vnode multipliers.
5. **Hash tags** for locality (Redis Cluster style).
6. **Migration range reporting** on add/remove (slot/range handoff).
7. **Distribution metrics** for observability.

---

## 11. Trade-off summary

| Strategy | Best for | Main weakness |
|---|---|---|
| Modulo | Fixed-size, never-changing sets | Full remap on resize |
| Consistent hashing + vnodes | Dynamic clusters, caches, DBs | `O(log V)` lookup, more metadata |
| Fixed slots (Redis) | Simple ops, smart clients | Coarse granularity, slot limits |
| Fixed partitions (Kafka) | Ordered streams, high throughput | Partition count planning |
| Rendezvous (HRW) | Small N, stateless LB | `O(N)` lookup |
| Jump hash | Sequential bucket IDs | No arbitrary removal/weights |
| Maglev | Ultra-fast LB lookup | Table build cost, fixed size |

---

## 12. Append log

- 2026-11-28 — Added DynamoDB, Discord, Cassandra, Redis Cluster, Kafka, Netflix, CDN/edge, other systems, cross-system comparison, trade-offs.
- TODO: add a real benchmark comparing ring lookup vs Maglev in Node.js.
- TODO: document Discord's mega-guild handling if found in public engineering posts.
