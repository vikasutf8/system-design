// Node.js built-in crypto module: SHA-256 gives a stable, uniform hash.
import { createHash } from 'crypto';
// Shared types used by the ring, the service, and the tests.
import {
  MigrationRange,
  RingEntry,
  RingNode,
} from './interfaces/ring.interfaces';

// The ring spans 64 bits: 0 .. 2^64 - 1.
export const HASH_SPACE = 1n << 64n;
// 150 virtual nodes per physical server is the recommended balance/memory point.
export const DEFAULT_VIRTUAL_NODES = 150;
// Step-level logs are on by default outside tests; set RING_DEBUG=false to silence.
const DEBUG = process.env.RING_DEBUG !== 'false' && process.env.NODE_ENV !== 'test';
// Per-vnode / per-arc logs are opt-in because they can produce thousands of lines.
const DEBUG_VERBOSE = DEBUG && process.env.RING_DEBUG_VERBOSE === 'true';

/**
 * Consistent hash ring with virtual nodes.
 *
 * - O(log V) lookup via binary search (V = total virtual nodes)
 * - O(1) node metadata lookup
 * - O(V log V) rebuild on membership change (rare)
 * - health state never mutates ring membership
 */
export class ConsistentHashRing {
  // Default vnode count applied to nodes that do not specify their own.
  private readonly defaultVirtualNodes: number;
  // Sorted ring entries; sorted by hash, then nodeId as a deterministic tie-break.
  private ring: RingEntry[] = [];
  // Physical nodes keyed by id for O(1) metadata access.
  private readonly nodes = new Map<string, RingNode>();
  // Nodes that failed health checks; skipped during routing but kept in the ring.
  private readonly unhealthy = new Set<string>();

  // Build an empty ring with a configurable default vnode count.
  constructor(defaultVirtualNodes: number = DEFAULT_VIRTUAL_NODES) {
    // Reject nonsensical vnode counts early instead of producing a broken ring.
    if (!Number.isInteger(defaultVirtualNodes) || defaultVirtualNodes < 1) {
      // Clear error message for misconfiguration.
      throw new Error('defaultVirtualNodes must be a positive integer');
    }
    // Store the validated default.
    this.defaultVirtualNodes = defaultVirtualNodes;
  }

  /**
   * Hash a key to a 64-bit ring position using SHA-256.
   * Hash tags in the form "{user:123}:profile" are supported: only the
   * contents of the first tag are hashed, which keeps related keys together.
   */
  hashKey(key: string): bigint {
    // Extract the optional hash tag; fall back to the full key.
    const hashInput = this.extractHashTag(key);
    if (DEBUG_VERBOSE) {
      console.log('[ring] hashKey: extracted hash input', { key, hashInput });
    }
    // SHA-256 is stable across processes, languages, and restarts.
    const digest = createHash('sha256').update(hashInput, 'utf8').digest();
    if (DEBUG_VERBOSE) {
      console.log('[ring] hashKey: sha256 digest bytes', {
        key,
        hashInput,
        digestHex: digest.toString('hex'),
      });
    }
    // Take the first 8 bytes (64 bits) as the ring position.
    const hex = digest.subarray(0, 8).toString('hex');
    if (DEBUG_VERBOSE) {
      console.log('[ring] hashKey: first 8 bytes as hex', { key, hex });
    }
    // Convert the hex string to BigInt so we can compare 64-bit values safely.
    const position = BigInt(`0x${hex}`);
    if (DEBUG_VERBOSE) {
      console.log('[ring] hashKey: ring position', {
        key,
        position: position.toString(),
      });
    }
    return position;
  }

  /**
   * Add a physical node and all of its virtual nodes.
   * Returns the hash ranges that must be migrated TO this node.
   */
  addNode(node: RingNode): MigrationRange[] {
    // Adding an existing node is a no-op, so callers can retry safely.
    if (DEBUG) {
      console.log('[ring] addNode: start', {
        nodeId: node.id,
        host: node.host,
        port: node.port,
        alreadyExists: this.nodes.has(node.id),
      });
    }
    if (this.nodes.has(node.id)) {
      if (DEBUG) {
        console.log('[ring] addNode: duplicate ignored', { nodeId: node.id });
      }
      return [];
    }
    // Register the physical node before computing entries (metadata only).
    this.nodes.set(node.id, node);
    if (DEBUG) {
      console.log('[ring] addNode: physical node registered', {
        nodeId: node.id,
        physicalNodes: this.nodes.size,
      });
    }
    // A node that is being added is healthy by definition.
    this.unhealthy.delete(node.id);

    // Resolve how many virtual nodes this physical node gets.
    const vnodeCount = this.resolveVnodeCount(node);
    if (DEBUG) {
      console.log('[ring] addNode: vnode count resolved', {
        nodeId: node.id,
        baseVirtualNodes: node.virtualNodes ?? this.defaultVirtualNodes,
        weight: node.weight ?? 1,
        vnodeCount,
      });
    }
    // New entries are collected first so migration can be computed against the OLD ring.
    const newEntries: RingEntry[] = [];

    // Create one ring entry per virtual node.
    for (let i = 0; i < vnodeCount; i++) {
      // Virtual key format is stable: "nodeId#0", "nodeId#1", ...
      const hash = this.hashKey(`${node.id}#${i}`);
      if (DEBUG_VERBOSE) {
        console.log('[ring] addNode: virtual node created', {
          nodeId: node.id,
          vnodeIndex: i,
          hash: hash.toString(16),
        });
      }
      // Each entry maps a ring position back to the physical node.
      newEntries.push({ hash, nodeId: node.id });
    }
    if (DEBUG) {
      console.log('[ring] addNode: virtual nodes created', {
        nodeId: node.id,
        count: newEntries.length,
      });
    }

    // Migration ranges computed against the ring as it existed before this add.
    const ranges: MigrationRange[] = [];
    // For each new vnode, the predecessor's owner loses the arc ending at the new vnode.
    for (const entry of newEntries) {
      // Find the closest vnode clockwise-before the new position in the OLD ring.
      const previous = this.findPredecessor(entry.hash);
      if (DEBUG_VERBOSE) {
        console.log('[ring] addNode: predecessor lookup', {
          nodeId: node.id,
          newVnodeHash: entry.hash.toString(16),
          predecessorHash: previous?.hash.toString(16) ?? null,
          predecessorNodeId: previous?.nodeId ?? null,
        });
      }
      // If a predecessor exists, its owner is the node that loses this range.
      if (previous) {
        // Record the handoff: previous owner -> new node.
        ranges.push(
          this.buildRange(previous.hash, entry.hash, previous.nodeId, node.id),
        );
      } else if (this.ring.length === 0) {
        // The very first node claims the whole space; record a null source.
        ranges.push(this.buildRange(0n, entry.hash, null, node.id));
      }
    }
    if (DEBUG) {
      console.log('[ring] addNode: migration ranges computed', {
        nodeId: node.id,
        migrationRangeCount: ranges.length,
        sources: [...new Set(ranges.map((range) => range.fromNodeId))],
      });
    }

    // Insert the new vnode entries into the ring.
    this.ring.push(...newEntries);
    // Re-sort once: O(V log V), much cheaper than sorting after every insert.
    this.ring.sort((a, b) => {
      // Primary order: ascending hash position.
      if (a.hash < b.hash) return -1;
      // Primary order: ascending hash position.
      if (a.hash > b.hash) return 1;
      // Deterministic tie-break for the extremely rare hash collision.
      return a.nodeId.localeCompare(b.nodeId);
    });
    if (DEBUG) {
      console.log('[ring] addNode: ring sorted', {
        nodeId: node.id,
        physicalNodes: this.nodes.size,
        virtualNodes: this.ring.length,
      });
    }

    // Hand the affected ranges back to the caller for data migration.
    if (DEBUG) {
      console.log('[ring] addNode: complete', {
        nodeId: node.id,
        migrationRangeCount: ranges.length,
      });
    }
    return ranges;
  }

  /**
   * Remove a physical node and all of its virtual nodes.
   * Returns the hash ranges that must be migrated FROM this node.
   */
  removeNode(nodeId: string): MigrationRange[] {
    // Unknown nodes are a no-op, making removal idempotent.
    if (DEBUG) {
      console.log('[ring] removeNode: start', {
        nodeId,
        exists: this.nodes.has(nodeId),
      });
    }
    if (!this.nodes.has(nodeId)) {
      if (DEBUG) {
        console.log('[ring] removeNode: unknown node ignored', { nodeId });
      }
      return [];
    }
    // Remove the node from the metadata registry.
    this.nodes.delete(nodeId);
    // Remove it from the unhealthy set as well.
    this.unhealthy.delete(nodeId);
    if (DEBUG) {
      console.log('[ring] removeNode: metadata removed', {
        nodeId,
        physicalNodes: this.nodes.size,
      });
    }

    // Snapshot the entries owned by this node before mutating the ring.
    const removedEntries = this.ring.filter((entry) => entry.nodeId === nodeId);
    // Nothing on the ring means there is nothing to migrate.
    if (removedEntries.length === 0) {
      if (DEBUG) {
        console.log('[ring] removeNode: no vnodes on ring', { nodeId });
      }
      return [];
    }
    if (DEBUG) {
      console.log('[ring] removeNode: vnodes snapshot', {
        nodeId,
        removedVnodes: removedEntries.length,
      });
    }

    // Ranges that will move to the next healthy physical node clockwise.
    const ranges: MigrationRange[] = [];
    // Each removed vnode's arc must be handed to a surviving successor.
    for (const entry of removedEntries) {
      // First entry clockwise that belongs to a different physical node.
      const successor = this.findSuccessorSkipping(entry.hash, nodeId);
      // Predecessor defines the exclusive start of the arc.
      const predecessor = this.findPredecessor(entry.hash);
      if (DEBUG_VERBOSE) {
        console.log('[ring] removeNode: range lookup', {
          nodeId,
          vnodeHash: entry.hash.toString(16),
          predecessorHash: predecessor?.hash.toString(16) ?? null,
          successorNodeId: successor?.nodeId ?? null,
        });
      }
      // Only record a range when a surviving node can take over.
      if (successor) {
        // Record the handoff: removed node -> successor.
        ranges.push(
          this.buildRange(
            predecessor ? predecessor.hash : 0n,
            entry.hash,
            nodeId,
            successor.nodeId,
          ),
        );
      }
    }
    if (DEBUG) {
      console.log('[ring] removeNode: migration ranges computed', {
        nodeId,
        migrationRangeCount: ranges.length,
        successors: [...new Set(ranges.map((range) => range.toNodeId))],
      });
    }

    // Drop every vnode of the removed node from the ring.
    this.ring = this.ring.filter((entry) => entry.nodeId !== nodeId);
    if (DEBUG) {
      console.log('[ring] removeNode: ring rebuilt', {
        nodeId,
        physicalNodes: this.nodes.size,
        virtualNodes: this.ring.length,
      });
    }
    // Return the ranges so the caller can drain data before deleting it.
    return ranges;
  }

  /**
   * Find the owner of a key by walking clockwise from its hash.
   * Returns null when the ring is empty or every node is unhealthy.
   */
  getNode(key: string, excludeNodeIds: ReadonlySet<string> = new Set()): RingNode | null {
    // An empty ring cannot route anything.
    if (this.ring.length === 0) {
      if (DEBUG) {
        console.log('[ring] getNode: ring is empty', { key });
      }
      return null;
    }
    // Hash the key to a ring position.
    const hash = this.hashKey(key);
    // Find the first vnode at or after the key position.
    let index = this.lowerBound(hash);
    if (DEBUG) {
      console.log('[ring] getNode: lookup started', {
        key,
        hash: hash.toString(16),
        firstIndex: index,
        excluded: [...excludeNodeIds],
      });
    }
    // Walk clockwise until a healthy, non-excluded physical node is found.
    for (let i = 0; i < this.ring.length; i++) {
      // Wrap around the ring when we reach the end.
      const entry = this.ring[(index + i) % this.ring.length];
      // Skip nodes that are unhealthy or explicitly excluded.
      if (this.unhealthy.has(entry.nodeId) || excludeNodeIds.has(entry.nodeId)) {
        if (DEBUG_VERBOSE) {
          console.log('[ring] getNode: skipping node', {
            key,
            nodeId: entry.nodeId,
            unhealthy: this.unhealthy.has(entry.nodeId),
            excluded: excludeNodeIds.has(entry.nodeId),
            vnodeHash: entry.hash.toString(16),
          });
        }
        continue;
      }
      // Resolve the physical node metadata.
      const node = this.nodes.get(entry.nodeId);
      // Return the first usable node.
      if (node) {
        if (DEBUG) {
          console.log('[ring] getNode: owner selected', {
            key,
            nodeId: node.id,
            vnodeHash: entry.hash.toString(16),
            walkedEntries: i + 1,
          });
        }
        return node;
      }
    }
    // No healthy node could serve this key.
    if (DEBUG) {
      console.log('[ring] getNode: no healthy node available', { key });
    }
    return null;
  }

  /**
   * Get N distinct physical nodes for replication, starting at the primary.
   * Walks the ring clockwise and deduplicates by physical node id.
   */
  getReplicaNodes(
    key: string,
    count: number,
    excludeNodeIds: ReadonlySet<string> = new Set(),
  ): RingNode[] {
    // Never return more replicas than requested, and never a negative count.
    if (count <= 0 || this.ring.length === 0) {
      if (DEBUG) {
        console.log('[ring] getReplicaNodes: nothing to return', {
          key,
          count,
          ringSize: this.ring.length,
        });
      }
      return [];
    }
    // Hash the key once; all replicas share the same starting point.
    const hash = this.hashKey(key);
    // Start at the key's position on the ring.
    const start = this.lowerBound(hash);
    if (DEBUG) {
      console.log('[ring] getReplicaNodes: lookup started', {
        key,
        count,
        hash: hash.toString(16),
        startIndex: start,
      });
    }
    // Result list in ring order (primary first).
    const replicas: RingNode[] = [];
    // Track physical nodes so 150 vnodes of one machine count as one replica.
    const seen = new Set<string>();

    // Walk clockwise until we have enough distinct physical nodes.
    for (let i = 0; i < this.ring.length && replicas.length < count; i++) {
      // Wrap around at the end of the ring.
      const entry = this.ring[(start + i) % this.ring.length];
      // Skip a physical node we already selected.
      if (seen.has(entry.nodeId)) {
        continue;
      }
      // Skip unhealthy or excluded nodes.
      if (this.unhealthy.has(entry.nodeId) || excludeNodeIds.has(entry.nodeId)) {
        if (DEBUG_VERBOSE) {
          console.log('[ring] getReplicaNodes: skipping node', {
            key,
            nodeId: entry.nodeId,
            unhealthy: this.unhealthy.has(entry.nodeId),
            excluded: excludeNodeIds.has(entry.nodeId),
          });
        }
        continue;
      }
      // Resolve the physical node metadata.
      const node = this.nodes.get(entry.nodeId);
      // Ignore stale entries that no longer have metadata.
      if (!node) {
        continue;
      }
      // Mark this physical node as selected.
      seen.add(entry.nodeId);
      // Append it to the replica list.
      replicas.push(node);
      if (DEBUG_VERBOSE) {
        console.log('[ring] getReplicaNodes: replica selected', {
          key,
          replicaIndex: replicas.length - 1,
          nodeId: node.id,
          vnodeHash: entry.hash.toString(16),
        });
      }
    }

    // Primary first, then the next distinct physical nodes clockwise.
    if (DEBUG) {
      console.log('[ring] getReplicaNodes: complete', {
        key,
        requested: count,
        returned: replicas.length,
        replicas: replicas.map((node) => node.id),
      });
    }
    return replicas;
  }

  /**
   * Percentage of the ring owned by each physical node.
   * Sums the arcs between consecutive vnodes (including the wrap-around arc).
   */
  getDistribution(): Record<string, number> {
    // Empty ring owns nothing.
    if (this.ring.length === 0) {
      if (DEBUG) {
        console.log('[ring] getDistribution: ring is empty');
      }
      return {};
    }
    if (DEBUG) {
      console.log('[ring] getDistribution: measuring arcs', {
        virtualNodes: this.ring.length,
        physicalNodes: this.nodes.size,
      });
    }
    // Accumulate arc sizes per physical node using BigInt for exact 64-bit math.
    const arcByNode = new Map<string, bigint>();

    // Walk every sorted vnode and measure the arc that ends at it.
    for (let i = 0; i < this.ring.length; i++) {
      // The vnode that owns the arc ending at this position.
      const current = this.ring[i];
      // The previous position; for index 0 this is the last vnode (wrap-around).
      const previousHash =
        i === 0 ? this.ring[this.ring.length - 1].hash : this.ring[i - 1].hash;
      // Wrap-around arc = end of space - last hash + first hash.
      const arc =
        i === 0
          ? HASH_SPACE - previousHash + current.hash
          : current.hash - previousHash;
      if (DEBUG_VERBOSE) {
        console.log('[ring] getDistribution: arc measured', {
          index: i,
          nodeId: current.nodeId,
          previousHash: previousHash.toString(16),
          currentHash: current.hash.toString(16),
          arc: arc.toString(),
          wrapsAround: i === 0,
        });
      }
      // Add this arc to the current vnode's physical node.
      arcByNode.set(
        current.nodeId,
        (arcByNode.get(current.nodeId) ?? 0n) + arc,
      );
    }

    // Convert each node's total arc into a percentage with two decimals.
    const distribution: Record<string, number> = {};
    // Iterate the accumulated totals.
    for (const [nodeId, arc] of arcByNode) {
      // arc / 2^64 * 100 = (arc * 1_000_000 / 2^64) / 10_000
      distribution[nodeId] =
        Number((arc * 1_000_000n) / HASH_SPACE) / 10_000;
      if (DEBUG) {
        console.log('[ring] getDistribution: node total', {
          nodeId,
          arc: arc.toString(),
          percent: distribution[nodeId],
        });
      }
    }
    // Example: { "redis-1": 25.13, "redis-2": 24.87, ... }
    if (DEBUG) {
      console.log('[ring] getDistribution: complete', distribution);
    }
    return distribution;
  }

  /** Number of physical nodes currently registered. */
  get size(): number {
    // Map size is the number of physical servers.
    return this.nodes.size;
  }

  /** Number of virtual node entries on the ring. */
  get ringSize(): number {
    // Array length is the number of vnode positions.
    return this.ring.length;
  }

  /** Snapshot of all physical nodes (insertion order). */
  getNodes(): RingNode[] {
    // Copy the array so callers cannot mutate internal state.
    return Array.from(this.nodes.values());
  }

  /** Look up a physical node by id. */
  getNodeById(nodeId: string): RingNode | null {
    // Map lookup is O(1).
    return this.nodes.get(nodeId) ?? null;
  }

  /** Mark a node unhealthy; routing skips it but the ring stays unchanged. */
  markUnhealthy(nodeId: string): void {
    // Only mark known nodes to avoid leaking ids into the set.
    if (this.nodes.has(nodeId)) {
      this.unhealthy.add(nodeId);
      if (DEBUG) {
        console.log('[ring] markUnhealthy: node skipped by routing', {
          nodeId,
          unhealthyNodes: [...this.unhealthy],
        });
      }
    } else if (DEBUG) {
      console.log('[ring] markUnhealthy: unknown node ignored', { nodeId });
    }
  }

  /** Mark a node healthy again after successful checks. */
  markHealthy(nodeId: string): void {
    // Removing a non-existent id is harmless.
    const wasUnhealthy = this.unhealthy.delete(nodeId);
    if (DEBUG && wasUnhealthy) {
      console.log('[ring] markHealthy: node restored to routing', {
        nodeId,
        unhealthyNodes: [...this.unhealthy],
      });
    }
  }

  /** True when the node is currently skipped by routing. */
  isUnhealthy(nodeId: string): boolean {
    // Set membership is O(1).
    return this.unhealthy.has(nodeId);
  }

  /** All currently unhealthy node ids. */
  getUnhealthyNodeIds(): string[] {
    // Snapshot for monitoring endpoints.
    return Array.from(this.unhealthy);
  }

  /** Resolve the effective vnode count from defaults, overrides, and weight. */
  private resolveVnodeCount(node: RingNode): number {
    // Per-node override wins; otherwise use the ring default.
    const base = node.virtualNodes ?? this.defaultVirtualNodes;
    // Weight multiplies the vnode count; weight 2 ≈ twice the ownership.
    const weight = node.weight ?? 1;
    // Reject invalid values instead of silently building a broken ring.
    if (!Number.isInteger(base) || base < 1) {
      if (DEBUG) {
        console.log('[ring] resolveVnodeCount: invalid virtualNodes', {
          nodeId: node.id,
          base,
        });
      }
      throw new Error(`Node ${node.id}: virtualNodes must be a positive integer`);
    }
    // Reject invalid weights as well.
    if (!Number.isInteger(weight) || weight < 1) {
      if (DEBUG) {
        console.log('[ring] resolveVnodeCount: invalid weight', {
          nodeId: node.id,
          weight,
        });
      }
      throw new Error(`Node ${node.id}: weight must be a positive integer`);
    }
    // Total vnodes for this physical node.
    if (DEBUG_VERBOSE) {
      console.log('[ring] resolveVnodeCount: resolved', {
        nodeId: node.id,
        base,
        weight,
        total: base * weight,
      });
    }
    return base * weight;
  }

  /** First ring index whose hash is >= the target hash. */
  private lowerBound(hash: bigint): number {
    // Classic binary search over the sorted ring array.
    let low = 0;
    // Exclusive upper bound.
    let high = this.ring.length;
    if (DEBUG_VERBOSE) {
      console.log('[ring] lowerBound: search started', {
        targetHash: hash.toString(16),
        ringSize: this.ring.length,
      });
    }
    // Narrow the window until low === high.
    while (low < high) {
      // Safe midpoint for arrays smaller than 2^31.
      const mid = (low + high) >>> 1;
      // Compare the midpoint hash with the target.
      if (this.ring[mid].hash < hash) {
        // Target is to the right.
        low = mid + 1;
      } else {
        // Target is at mid or to the left.
        high = mid;
      }
      if (DEBUG_VERBOSE) {
        console.log('[ring] lowerBound: window narrowed', { low, high, mid });
      }
    }
    // First index with hash >= target (may equal ring.length).
    if (DEBUG_VERBOSE) {
      console.log('[ring] lowerBound: result', {
        targetHash: hash.toString(16),
        index: low,
      });
    }
    return low;
  }

  /** Closest vnode clockwise-before a hash, wrapping at position 0. */
  private findPredecessor(hash: bigint): RingEntry | null {
    // No predecessor on an empty ring.
    if (this.ring.length === 0) {
      if (DEBUG_VERBOSE) {
        console.log('[ring] findPredecessor: ring is empty', {
          targetHash: hash.toString(16),
        });
      }
      return null;
    }
    // Find the first entry >= hash.
    const index = this.lowerBound(hash);
    // Step one position back, wrapping to the last entry when needed.
    const predecessorIndex =
      (index - 1 + this.ring.length) % this.ring.length;
    // Return the predecessor entry.
    const predecessor = this.ring[predecessorIndex];
    if (DEBUG_VERBOSE) {
      console.log('[ring] findPredecessor: result', {
        targetHash: hash.toString(16),
        predecessorHash: predecessor.hash.toString(16),
        predecessorNodeId: predecessor.nodeId,
        wrapped: index === 0,
      });
    }
    return predecessor;
  }

  /** First ring entry clockwise that belongs to a different physical node. */
  private findSuccessorSkipping(hash: bigint, skipNodeId: string): RingEntry | null {
    // Nothing to find on an empty ring.
    if (this.ring.length === 0) {
      if (DEBUG_VERBOSE) {
        console.log('[ring] findSuccessorSkipping: ring is empty', {
          targetHash: hash.toString(16),
          skipNodeId,
        });
      }
      return null;
    }
    // Start at the first entry >= hash.
    const start = this.lowerBound(hash);
    // Scan the ring at most once.
    for (let i = 0; i < this.ring.length; i++) {
      // Wrap around at the end.
      const entry = this.ring[(start + i) % this.ring.length];
      // Skip vnodes owned by the node being removed.
      if (entry.nodeId !== skipNodeId) {
        if (DEBUG_VERBOSE) {
          console.log('[ring] findSuccessorSkipping: successor found', {
            targetHash: hash.toString(16),
            skipNodeId,
            successorNodeId: entry.nodeId,
            successorHash: entry.hash.toString(16),
            scannedEntries: i + 1,
          });
        }
        return entry;
      }
    }
    // Every entry belongs to the removed node (single-node cluster).
    if (DEBUG_VERBOSE) {
      console.log('[ring] findSuccessorSkipping: no successor', {
        targetHash: hash.toString(16),
        skipNodeId,
      });
    }
    return null;
  }

  /** Build a JSON-safe migration range. */
  private buildRange(
    start: bigint,
    end: bigint,
    fromNodeId: string | null,
    toNodeId: string,
  ): MigrationRange {
    // Hex strings avoid BigInt JSON serialization errors.
    return {
      fromNodeId,
      toNodeId,
      startHash: `0x${start.toString(16)}`,
      endHash: `0x${end.toString(16)}`,
      // A range wraps when the exclusive start is greater than the inclusive end.
      wrapsAround: start > end,
    };
  }

  /** Extract "{...}" hash tags, mirroring Redis Cluster semantics. */
  private extractHashTag(key: string): string {
    // Find the opening brace.
    const start = key.indexOf('{');
    // No tag: hash the whole key.
    if (start === -1) {
      if (DEBUG_VERBOSE) {
        console.log('[ring] extractHashTag: no tag found', { key });
      }
      return key;
    }
    // Find the closing brace after the opening one.
    const end = key.indexOf('}', start + 1);
    // Malformed or empty tag: hash the whole key.
    if (end === -1 || end === start + 1) {
      if (DEBUG_VERBOSE) {
        console.log('[ring] extractHashTag: malformed or empty tag', { key });
      }
      return key;
    }
    // Hash only the tag contents so related keys share a ring position.
    const tag = key.slice(start + 1, end);
    if (DEBUG_VERBOSE) {
      console.log('[ring] extractHashTag: tag extracted', { key, tag });
    }
    return tag;
  }
}
