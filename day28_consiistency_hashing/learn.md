# Consistent Hashing — Learn Notes

> **Rule for this file: APPEND ONLY.** Never overwrite. Add new learnings at the bottom under a dated heading.

---

## 1. What problem are we solving?

We have `N` servers (Redis nodes, DB shards, app servers, Kafka brokers, CDN edges).
We have `K` keys (users, sessions, orders, guilds, URLs).

We need a deterministic function:

```
key -> server
```

Requirements:

1. **Deterministic** — every client computes the same answer without a central lookup.
2. **Balanced** — each server gets roughly `K / N` keys.
3. **Minimal movement** — adding/removing one server must move only a small fraction of keys.
4. **Scalable lookup** — `O(log n)` or better, not a full scan.
5. **Fault tolerant** — a dead server should not take the whole keyspace with it.

Modulo hashing satisfies 1, 2, 4 — but fails badly at 3.

---

## 2. The core idea

Map the hash space onto a **ring** (circle):

```
hash space: 0 ........................................ 2^64 - 1
                              |
                     wraps around at the end
```

- Hash each **server** onto the ring.
- Hash each **key** onto the same ring.
- Walk **clockwise** from the key until the first server is found. That server owns the key.

```
                     Server A (hash 1000)
                        *
                   /         \
        key: user:42              Server B (hash 5000)
        hash 2500  --> walks -->       *
                   \         /
                     Server C (hash 9000)
```

`user:42` hashes to 2500. The first server clockwise is B at 5000, so B owns it.

When a new server D is inserted at hash 7000, only keys in the arc `(5000, 7000]` move from C to D.
Everything else stays where it was. That is the entire magic.

---

## 3. Why modulo hashing breaks

```python
server = servers[hash(key) % N]
```

Change `N`, and almost every key changes its answer.

| Scenario | Modulo Hashing | Consistent Hashing |
|---|---|---|
| 4 → 5 servers | ~75–80% keys move | ~20% keys move |
| 10 → 11 servers | ~90% keys move | ~9% keys move |
| 100 → 101 servers | ~99% keys move | ~1% keys move |
| 1000 → 1001 servers | ~99.9% keys move | ~0.1% keys move |

> Precision note: for modulo `N -> N+1`, the exact fraction of keys that move is
> `N / (N + 1)` (80% for 4→5, 90.9% for 10→11, 99.0% for 100→101).
> The table above uses the commonly quoted rounded figures. The conclusion is identical:
> modulo movement approaches 100% as the cluster grows; consistent hashing moves `1 / (N + 1)`.

```
┌─────────────────────────────────────────────────────────────────┐
│              MATHEMATICAL COMPARISON                            │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  MODULO HASHING:                                                │
│  ────────────────                                               │
│  Keys moved = (N - 1) / N        (approximately N / (N + 1))    │
│  As N grows, this approaches 100%!                              │
│                                                                 │
│  CONSISTENT HASHING:                                            │
│  ───────────────────                                            │
│  Keys moved = K / N                                             │
│  Where K = total keys, N = number of servers                    │
│  Only 1/N of keys move (the keys between new server and next)   │
│                                                                 │
│  EXAMPLE (Adding 1 server to 100):                              │
│  • Modulo: 99% of 1 billion keys = 990 million keys move        │
│  • Consistent: 1% of 1 billion keys = 10 million keys move      │
│  • SAVINGS: 980 million fewer key migrations!                   │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

### Why modulo is catastrophic at scale

At 1000 servers and 1B keys:

- Add 1 server → ~999M keys need to be recomputed and physically moved.
- During the move: cache misses explode, DB load spikes, cross-node traffic saturates.
- Rollback is equally expensive.
- There is no way to move only "the affected range" because ownership is not range-based.

Consistent hashing turns a global reshuffle into a **local handoff** between two neighbors.

---

## 4. The ring in detail

### 4.1 Hash space

Production systems use a large space:

- 64-bit (`0 .. 2^64-1`) — common in app-level rings, Kafka-ish tooling.
- 128-bit (`0 .. 2^128-1`) — DynamoDB-style, Cassandra token ranges.
- 160-bit — original Dynamo paper (SHA-1).

Bigger space = fewer collisions, but 64 bits is already enough for millions of nodes/vnodes.

### 4.2 Lookup

Store ring positions in a sorted structure. For key hash `h`:

1. Binary search for the first entry with `position >= h`.
2. If none exists, wrap to index `0`.
3. That entry's server is the owner.

Complexity: `O(log V)` where `V` = total virtual nodes. With 100 servers × 150 vnodes = 15,000 entries → ~14 comparisons. Trivial.

### 4.3 Data structures

| Structure | Add server | Lookup | Notes |
|---|---|---|---|
| Sorted array + binary search | `O(V log V)` rebuild (or `O(V)` insert) | `O(log V)` | Simple, cache friendly; used in this repo |
| Balanced tree (TreeMap / Red-black) | `O(V log V)` | `O(log V)` | Java `TreeMap`, C++ `std::map` |
| Skip list | `O(V log V)` | `O(log V)` | Concurrent variants |
| Fixed slot table (Redis) | `O(slots moved)` | `O(1)` | 16,384 slots, CRC16 |

---

## 5. Virtual nodes (vnodes)

### 5.1 The imbalance problem

With one point per physical server, random placement gives huge variance.
3 servers could easily own 70% / 20% / 10% of the ring. A server that gets 3× the load dies first, then the next, and so on.

### 5.2 The fix

Give each physical server **many** positions on the ring:

```python
def create_virtual_nodes(server_id, num_virtual_nodes=150):
    """
    Create multiple hash positions for a single physical server
    """
    positions = []
    for i in range(num_virtual_nodes):
        # Hash "ServerA-0", "ServerA-1", etc.
        virtual_key = f"{server_id}-{i}"
        position = hash(virtual_key) % 360
        positions.append((position, server_id))
    return positions

# Result: Each physical server has 150 points on the ring
# Keys are distributed more evenly across all servers
# Recommendation: 100-200 virtual nodes per physical server balances
# load distribution with memory efficiency.
```

```
Physical Server A  ->  A-0, A-1, A-2, ... A-149   (150 ring points)
Physical Server B  ->  B-0, B-1, B-2, ... B-149   (150 ring points)
Physical Server C  ->  C-0, C-1, C-2, ... C-149   (150 ring points)
```

Because points interleave, each physical server ends up owning many small arcs spread around the ring instead of one huge arc.

### 5.3 How many vnodes?

- Standard deviation of load ≈ `1 / sqrt(V)` per server.
- 100 vnodes → ~10% deviation; 150–200 → ~7–8%; 1000 → ~3%.
- More vnodes = better balance but more memory and slower ring rebuild.
- **Recommendation: 100–200 vnodes per physical server** for most systems.
- Cassandra defaults to 256 (`num_tokens: 256`), Redis Cluster sidesteps this with 16,384 fixed slots.

### 5.4 Vnodes also fix failure blast radius

Without vnodes, one dead server's entire arc goes to a single neighbor.
With vnodes, the dead server's many arcs are spread across **all** remaining servers, so load is redistributed evenly.

---

## 6. Complexity comparison

```
┌─────────────────────────────────────────────────────────────────┐
│              COMPLEXITY COMPARISON                              │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  MODULO HASHING:                                                │
│  ────────────────                                               │
│  • Implementation: Simple (one line of code)                    │
│  • Lookup: O(1)                                                 │
│  • Add server: O(K) - must move most keys                       │
│  • Memory: O(N) - just server list                              │
│                                                                 │
│  CONSISTENT HASHING:                                            │
│  ───────────────────                                            │
│  • Implementation: Moderate (ring + binary search)              │
│  • Lookup: O(log V) where V = total virtual nodes               │
│  • Add server: O(K/N) - move only 1/N keys                      │
│  • Memory: O(N × V) - virtual nodes storage                     │
│                                                                 │
│  Trade-off: More complex, but scales gracefully                 │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

| Operation | Modulo | Consistent Hashing |
|---|---|---|
| Add node | Rehash nearly everything | Move ~`1/(N+1)` of keys |
| Remove node | Rehash nearly everything | Move that node's keys to successors |
| Lookup | `O(1)` | `O(log V)` |
| Rebalance | Impossible incrementally | Local range handoff |
| Failure impact | Global remap / outage | Neighbors absorb ranges |
| Memory | `O(N)` | `O(N × V)` |

---

## 7. Production edge cases

Consistent hashing alone is not enough. Real systems add:

1. **Health checks / failure detection**
2. **Replication** (walk the ring, pick N distinct physical nodes)
3. **Weighted servers** (stronger machines get more vnodes)
4. **Hot key mitigation** (key splitting, request coalescing, local cache)
5. **Migration control** (throttle, checkpoint, verify, then delete old copies)
6. **Consistent reads during migration** (dual-read, handoff protocol)

### 7.1 Failure detection + failover

```python
class ConsistentHashRingWithHealthCheck:
    def __init__(self):
        self.ring = ConsistentHashRing()
        self.failed_servers = set()

    def get_server(self, key: str, retries: int = 3) -> str:
        """
        Get server with automatic failover
        """
        for attempt in range(retries):
            server = self.ring.get_server(key)

            if server not in self.failed_servers:
                if self._health_check(server):
                    return server
                else:
                    self.failed_servers.add(server)

            # Try next server in ring
            key = f"{key}:{attempt}"

        raise Exception("All servers failed")

    def _health_check(self, server: str) -> bool:
        # Implementation: TCP ping, HTTP health endpoint, etc.
        pass
```

Production version: heartbeat with TTL, phi-accrual failure detector, or gossip (Cassandra/Dynamo style).
Never remove a node from the ring permanently just because one health check failed — use a cooldown and a "suspect" state.

### 7.2 Weighted servers

```python
def add_server_weighted(self, server: str, weight: int):
    """
    Add server with custom weight (more virtual nodes = more keys)

    Example:
    - Powerful server: weight=200 (gets more keys)
    - Weak server: weight=50 (gets fewer keys)
    """
    for i in range(weight):
        virtual_key = f"{server}:{i}"
        hash_value = self._hash(virtual_key)
        insort_left(self.ring, (hash_value, server))
```

Weight is just a multiplier on vnode count. `weight=2` ≈ twice the share (statistically).

### 7.3 Replication

```python
def get_replica_servers(self, key: str, num_replicas: int = 3) -> list:
    """
    Get multiple servers for replication.
    Walk the ring and collect N distinct physical servers.
    """
    servers = []
    hash_value = self._hash(key)
    idx = bisect_left(self.ring, (hash_value,))

    seen_physical = set()

    while len(servers) < num_replicas and len(seen_physical) < len(self.servers):
        idx = idx % len(self.ring)
        _, server = self.ring[idx]

        if server not in seen_physical:
            servers.append(server)
            seen_physical.add(server)

        idx += 1

    return servers

# Usage: Write to primary, replicate to secondaries
replicas = ring.get_replica_servers("user:123", num_replicas=3)
# Returns: ["redis-2", "redis-4", "redis-1"]
```

Important detail: walk **ring entries** but deduplicate by **physical server**, otherwise 150 vnodes of the same machine would satisfy `num_replicas=3` by themselves.

---

## 8. Reference implementations

### 8.1 Python (reference)

```python
import hashlib
from bisect import bisect_left, insort_left
from collections import defaultdict

class ConsistentHashRing:
    """
    Production-ready consistent hashing implementation
    with virtual nodes for load balancing.
    """

    def __init__(self, virtual_nodes=150):
        self.virtual_nodes = virtual_nodes
        self.ring = []           # Sorted list of (hash_value, server)
        self.hash_to_server = {} # hash_value -> server mapping
        self.servers = set()     # Physical servers

    def _hash(self, key: str) -> int:
        """
        Generate consistent hash using MD5 (or SHA256 for production)
        """
        return int(hashlib.md5(key.encode()).hexdigest(), 16)

    def add_server(self, server: str) -> list:
        """
        Add a server with virtual nodes.
        Returns list of keys that need to be migrated TO this server.
        """
        if server in self.servers:
            return []

        self.servers.add(server)
        keys_to_migrate = []

        for i in range(self.virtual_nodes):
            virtual_key = f"{server}:{i}"
            hash_value = self._hash(virtual_key)

            # Find which server currently owns this range
            if self.ring:
                old_owner = self._get_server_for_hash(hash_value)
                keys_to_migrate.append((hash_value, old_owner, server))

            # Add to ring
            insort_left(self.ring, (hash_value, server))
            self.hash_to_server[hash_value] = server

        return keys_to_migrate

    def remove_server(self, server: str) -> list:
        """
        Remove a server and its virtual nodes.
        Returns list of keys that need to be migrated FROM this server.
        """
        if server not in self.servers:
            return []

        self.servers.remove(server)
        keys_to_migrate = []

        # Remove all virtual nodes for this server
        new_ring = []
        for hash_value, srv in self.ring:
            if srv == server:
                # This server's keys go to next server in ring
                new_owner = self._get_next_server(hash_value, exclude=server)
                keys_to_migrate.append((hash_value, server, new_owner))
                del self.hash_to_server[hash_value]
            else:
                new_ring.append((hash_value, srv))

        self.ring = new_ring
        return keys_to_migrate

    def get_server(self, key: str) -> str:
        """
        Get the server responsible for a given key.
        O(log n) lookup using binary search.
        """
        if not self.ring:
            raise Exception("No servers in ring")

        hash_value = self._hash(key)
        return self._get_server_for_hash(hash_value)

    def _get_server_for_hash(self, hash_value: int) -> str:
        """
        Find server for a hash value using binary search.
        """
        # Binary search for first server with hash >= hash_value
        idx = bisect_left(self.ring, (hash_value,))

        # Wrap around if we're past the end
        if idx >= len(self.ring):
            idx = 0

        return self.ring[idx][1]

    def _get_next_server(self, hash_value: int, exclude: str = None) -> str:
        """
        Get next server in ring, optionally excluding one.
        """
        idx = bisect_left(self.ring, (hash_value,))

        for i in range(len(self.ring)):
            check_idx = (idx + i) % len(self.ring)
            if self.ring[check_idx][1] != exclude:
                return self.ring[check_idx][1]

        return None

    def get_distribution(self) -> dict:
        """
        Calculate what percentage of ring each server owns.
        Useful for monitoring load distribution.
        """
        if not self.ring:
            return {}

        distribution = defaultdict(int)
        sorted_ring = sorted(self.ring)

        for i in range(len(sorted_ring)):
            current_hash, server = sorted_ring[i]
            if i == 0:
                # First server also covers wrap-around
                prev_hash = sorted_ring[-1][0]
                range_size = (2**128 - prev_hash) + current_hash
            else:
                prev_hash = sorted_ring[i-1][0]
                range_size = current_hash - prev_hash

            distribution[server] += range_size

        # Convert to percentages
        total = sum(distribution.values())
        return {s: (v/total)*100 for s, v in distribution.items()}


# Usage Example
ring = ConsistentHashRing(virtual_nodes=150)

# Add servers
ring.add_server("redis-1.cluster.local")
ring.add_server("redis-2.cluster.local")
ring.add_server("redis-3.cluster.local")
ring.add_server("redis-4.cluster.local")

# Route keys to servers
user_server = ring.get_server("user:12345")
order_server = ring.get_server("order:67890")
session_server = ring.get_server("session:abc123")

print(f"user:12345 → {user_server}")
print(f"order:67890 → {order_server}")
print(f"session:abc123 → {session_server}")

# Check load distribution
distribution = ring.get_distribution()
for server, percentage in distribution.items():
    print(f"{server}: {percentage:.2f}%")

# Add new server (minimal migration)
migrations = ring.add_server("redis-5.cluster.local")
print(f"\nAdding redis-5: {len(migrations)} hash ranges need migration")
```

### 8.2 Java

```java
import java.security.MessageDigest;
import java.util.*;

public class ConsistentHashRing<T> {

    private final int virtualNodes;
    private final SortedMap<Long, T> ring = new TreeMap<>();
    private final Set<T> physicalNodes = new HashSet<>();

    public ConsistentHashRing(int virtualNodes) {
        this.virtualNodes = virtualNodes;
    }

    public void addNode(T node) {
        physicalNodes.add(node);
        for (int i = 0; i < virtualNodes; i++) {
            long hash = hash(node.toString() + ":" + i);
            ring.put(hash, node);
        }
    }

    public void removeNode(T node) {
        physicalNodes.remove(node);
        for (int i = 0; i < virtualNodes; i++) {
            long hash = hash(node.toString() + ":" + i);
            ring.remove(hash);
        }
    }

    public T getNode(String key) {
        if (ring.isEmpty()) {
            return null;
        }

        long hash = hash(key);

        // Find first node with hash >= key hash
        SortedMap<Long, T> tailMap = ring.tailMap(hash);
        Long nodeHash = tailMap.isEmpty() ? ring.firstKey() : tailMap.firstKey();

        return ring.get(nodeHash);
    }

    private long hash(String key) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(key.getBytes());
            return ((long)(digest[0] & 0xFF) << 24) |
                   ((long)(digest[1] & 0xFF) << 16) |
                   ((long)(digest[2] & 0xFF) << 8) |
                   ((long)(digest[3] & 0xFF));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public Map<T, Double> getDistribution() {
        Map<T, Long> counts = new HashMap<>();
        long prev = 0;

        for (Map.Entry<Long, T> entry : ring.entrySet()) {
            long range = entry.getKey() - prev;
            counts.merge(entry.getValue(), range, Long::sum);
            prev = entry.getKey();
        }

        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        Map<T, Double> distribution = new HashMap<>();
        for (Map.Entry<T, Long> entry : counts.entrySet()) {
            distribution.put(entry.getKey(),
                (entry.getValue() * 100.0) / total);
        }
        return distribution;
    }
}
```

### 8.3 NestJS / TypeScript (this repo)

Production implementation with weighted nodes, replicas, health checks, and migration ranges:

- `nestjs/src/consistent-hashing/consistent-hash-ring.ts` — core ring (SHA-256, BigInt, binary search, vnodes)
- `nestjs/src/consistent-hashing/consistent-hashing.service.ts` — Nest injectable + health loop + failover
- `nestjs/src/consistent-hashing/consistent-hashing.controller.ts` — REST API
- `nestjs/src/consistent-hashing/consistent-hash-ring.spec.ts` — tests

Run:

```bash
cd nestjs
npm install
npm run start:dev
curl http://localhost:3000/ring/user:12345
```

---

## 9. Mental models

- **Ring = ownership by proximity.** A key belongs to the first server clockwise.
- **Adding a node = inserting a cut point.** Only the arc before the new point changes owner.
- **Vnodes = many small arcs instead of one big arc.** Better balance, better failure spread.
- **Replication = walk clockwise again.** Primary first, then next distinct physical nodes.
- **Health checks = "skip this server" list.** Do not mutate the ring on every blip.
- **Modulo = reshuffle the whole deck.** Consistent hashing = hand a few cards to the new player.

---

## 10. Self-check questions

1. Why does consistent hashing move only `1/(N+1)` of keys when adding a node?
2. What happens to a key if its owner dies and there are no replicas?
3. Why are 1,000 vnodes not always better than 150?
4. How do you avoid hashing a hot key to the same overloaded server? (Answer: you mostly can't by hashing alone — need key splitting or caching.)
5. Why does Redis Cluster use 16,384 slots instead of a continuous ring?
6. What is the difference between "removing a node from the ring" and "marking it unhealthy"?
7. How would you hash all events of one Discord guild to the same shard? (Answer: hash on `guild_id`, optionally with a hash tag.)

---

## 11. Append log

- 2026-11-28 — Initial notes: ring, modulo math, vnodes, edge cases, reference implementations, NestJS pointer.
