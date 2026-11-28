// The implementation under test.
import { ConsistentHashRing } from './consistent-hash-ring';
// Node shape used to build test rings.
import { RingNode } from './interfaces/ring.interfaces';

/** Build a ring with `count` physical nodes and a fixed vnode count. */
function buildRing(count: number, virtualNodes = 150): ConsistentHashRing {
  // Fresh ring for each test.
  const ring = new ConsistentHashRing(virtualNodes);
  // Add nodes with predictable ids and ports.
  for (let i = 1; i <= count; i++) {
    // Register one physical node.
    ring.addNode({
      id: `node-${i}`,
      host: '127.0.0.1',
      port: 7000 + i,
    });
  }
  // Return the ready ring.
  return ring;
}

/** Deterministic sample keys used across tests. */
function sampleKeys(count: number): string[] {
  // "user:0" ... "user:N-1"
  return Array.from({ length: count }, (_, i) => `user:${i}`);
}

/** Map every key to its owner id. */
function routeAll(ring: ConsistentHashRing, keys: string[]): Map<string, string> {
  // Preserve key order but store the owner id.
  const result = new Map<string, string>();
  // Route each key through the ring.
  for (const key of keys) {
    // getNode returns null only for an empty/all-unhealthy ring.
    result.set(key, ring.getNode(key)?.id ?? 'none');
  }
  // Return the snapshot for before/after comparisons.
  return result;
}

describe('ConsistentHashRing', () => {
  it('routes deterministically and independent of insertion order', () => {
    // Ring A: nodes added 1..4.
    const a = buildRing(4);
    // Ring B: same nodes added in reverse order.
    const b = new ConsistentHashRing(150);
    // Insert in reverse to prove order independence.
    for (let i = 4; i >= 1; i--) {
      // Same node definition as buildRing.
      b.addNode({ id: `node-${i}`, host: '127.0.0.1', port: 7000 + i });
    }
    // Every key must route identically on both rings.
    for (const key of sampleKeys(2000)) {
      // Compare the resolved owners.
      expect(a.getNode(key)?.id).toBe(b.getNode(key)?.id);
    }
  });

  it('returns null / empty results for an empty ring', () => {
    // Empty ring with defaults.
    const ring = new ConsistentHashRing();
    // No owner exists.
    expect(ring.getNode('user:1')).toBeNull();
    // No replicas exist.
    expect(ring.getReplicaNodes('user:1', 3)).toEqual([]);
    // Distribution is empty.
    expect(ring.getDistribution()).toEqual({});
  });

  it('distributes the ring evenly across four nodes with 150 vnodes', () => {
    // Four nodes, 150 vnodes each.
    const ring = buildRing(4);
    // Ownership percentages based on exact ring arcs.
    const distribution = ring.getDistribution();
    // Every node must own a reasonable share.
    for (const nodeId of ['node-1', 'node-2', 'node-3', 'node-4']) {
      // Expected 25%; allow +/-8 percentage points for hash variance.
      expect(distribution[nodeId]).toBeGreaterThan(17);
      // Upper bound of the same tolerance.
      expect(distribution[nodeId]).toBeLessThan(33);
    }
    // Percentages must add up to ~100%.
    const total = Object.values(distribution).reduce((sum, value) => sum + value, 0);
    // Allow rounding error from two-decimal percentages.
    expect(total).toBeGreaterThan(99.9);
    // Same tolerance on the upper side.
    expect(total).toBeLessThan(100.1);
  });

  it('moves only ~1/5 of keys when adding a fifth node', () => {
    // Start with four nodes.
    const ring = buildRing(4);
    // Fixed key set for a stable measurement.
    const keys = sampleKeys(50000);
    // Snapshot ownership before the membership change.
    const before = routeAll(ring, keys);
    // Add the fifth node.
    ring.addNode({ id: 'node-5', host: '127.0.0.1', port: 7005 });
    // Snapshot ownership after the change.
    const after = routeAll(ring, keys);
    // Count keys whose owner changed.
    let moved = 0;
    // Compare each key.
    for (const key of keys) {
      // A different owner means the key moved.
      if (before.get(key) !== after.get(key)) {
        moved++;
      }
    }
    // Expected 1/5 = 20%; allow 15%-25% for hash variance.
    const movedFraction = moved / keys.length;
    // Lower bound.
    expect(movedFraction).toBeGreaterThan(0.15);
    // Upper bound.
    expect(movedFraction).toBeLessThan(0.25);
    // Every moved key must now belong to the new node.
    for (const key of keys) {
      // Only inspect changed keys.
      if (before.get(key) !== after.get(key)) {
        // The new owner is always node-5.
        expect(after.get(key)).toBe('node-5');
      }
    }
  });

  it('moves only the removed node keys when removing a node', () => {
    // Start with four nodes.
    const ring = buildRing(4);
    // Fixed key set for the comparison.
    const keys = sampleKeys(20000);
    // Snapshot before removal.
    const before = routeAll(ring, keys);
    // Remove node-2 and capture released ranges.
    const ranges = ring.removeNode('node-2');
    // Snapshot after removal.
    const after = routeAll(ring, keys);
    // Removal must produce migration ranges.
    expect(ranges.length).toBeGreaterThan(0);
    // Keys owned by other nodes must not move.
    for (const key of keys) {
      // Only keys owned by node-2 are allowed to change.
      if (before.get(key) !== 'node-2') {
        // The owner must be unchanged.
        expect(after.get(key)).toBe(before.get(key));
      } else {
        // Removed node must never appear after removal.
        expect(after.get(key)).not.toBe('node-2');
        // The key must land on a surviving node.
        expect(['node-1', 'node-3', 'node-4']).toContain(after.get(key));
      }
    }
  });

  it('returns distinct physical nodes for replicas', () => {
    // Four physical nodes.
    const ring = buildRing(4);
    // Ask for three replicas.
    const replicas = ring.getReplicaNodes('user:12345', 3);
    // Exactly three replicas.
    expect(replicas).toHaveLength(3);
    // Deduplicate ids to prove they are physically distinct.
    const ids = new Set(replicas.map((node) => node.id));
    // Three replicas = three distinct ids.
    expect(ids.size).toBe(3);
    // The first replica is the primary.
    expect(replicas[0].id).toBe(ring.getNode('user:12345')?.id);
  });

  it('gives a weighted node a proportional share', () => {
    // Ring with 150 vnodes per unit of weight.
    const ring = new ConsistentHashRing(150);
    // Heavy node with weight 3 (450 vnodes).
    ring.addNode({ id: 'heavy', host: '127.0.0.1', port: 7001, weight: 3 });
    // Light node with weight 1 (150 vnodes).
    ring.addNode({ id: 'light-1', host: '127.0.0.1', port: 7002 });
    // Second light node with weight 1.
    ring.addNode({ id: 'light-2', host: '127.0.0.1', port: 7003 });
    // Ownership percentages.
    const distribution = ring.getDistribution();
    // Heavy should own roughly 3/5 = 60% of the ring.
    expect(distribution.heavy).toBeGreaterThan(50);
    // Upper bound for variance.
    expect(distribution.heavy).toBeLessThan(70);
    // Each light node should own roughly 1/5 = 20%.
    expect(distribution['light-1']).toBeGreaterThan(10);
    // Upper bound for variance.
    expect(distribution['light-1']).toBeLessThan(30);
    // Same expectation for the second light node.
    expect(distribution['light-2']).toBeGreaterThan(10);
    // Upper bound for variance.
    expect(distribution['light-2']).toBeLessThan(30);
  });

  it('co-locates keys that share a hash tag', () => {
    // Four nodes.
    const ring = buildRing(4);
    // Same tag, different suffix.
    const profile = ring.getNode('{user:42}:profile');
    // Same tag, different suffix.
    const cart = ring.getNode('{user:42}:cart');
    // Hash tags force both keys onto the same physical node.
    expect(profile?.id).toBe(cart?.id);
  });

  it('skips unhealthy nodes without changing the ring', () => {
    // Four nodes.
    const ring = buildRing(4);
    // Capture the ring size before health changes.
    const ringSizeBefore = ring.ringSize;
    // Find the current owner of a key.
    const primary = ring.getNode('user:1');
    // Mark that owner unhealthy.
    if (primary) {
      ring.markUnhealthy(primary.id);
    }
    // Routing must pick a different node.
    const failover = ring.getNode('user:1');
    // Failover node exists and differs from the primary.
    expect(failover?.id).not.toBe(primary?.id);
    // Ring membership is unchanged by health state.
    expect(ring.ringSize).toBe(ringSizeBefore);
    // Mark every node unhealthy.
    for (const node of ring.getNodes()) {
      ring.markUnhealthy(node.id);
    }
    // No healthy owner remains.
    expect(ring.getNode('user:1')).toBeNull();
    // Recover one node.
    if (primary) {
      ring.markHealthy(primary.id);
    }
    // The recovered node can serve traffic again.
    expect(ring.getNode('user:1')?.id).toBe(primary?.id);
  });

  it('reports migration ranges for a newly added node', () => {
    // Start with four nodes.
    const ring = buildRing(4);
    // Add a fifth node and capture its claimed ranges.
    const ranges = ring.addNode({ id: 'node-5', host: '127.0.0.1', port: 7005 });
    // One range per virtual node.
    expect(ranges).toHaveLength(150);
    // Every range targets the new node.
    for (const range of ranges) {
      // Destination must be node-5.
      expect(range.toNodeId).toBe('node-5');
      // Source must be one of the existing nodes.
      expect(['node-1', 'node-2', 'node-3', 'node-4']).toContain(
        range.fromNodeId,
      );
    }
    // The new node must now own part of the ring.
    const distribution = ring.getDistribution();
    // ~20% is expected for 5 nodes.
    expect(distribution['node-5']).toBeGreaterThan(10);
    // Upper tolerance.
    expect(distribution['node-5']).toBeLessThan(30);
  });

  it('treats duplicate node ids as a no-op', () => {
    // Four nodes.
    const ring = buildRing(4);
    // Remember the vnode count.
    const ringSize = ring.ringSize;
    // Add node-1 again with a different address.
    const ranges = ring.addNode({ id: 'node-1', host: '10.0.0.1', port: 9999 });
    // No migration is produced.
    expect(ranges).toEqual([]);
    // Ring membership is unchanged.
    expect(ring.ringSize).toBe(ringSize);
    // Original metadata wins.
    expect(ring.getNodeById('node-1')?.host).toBe('127.0.0.1');
  });

  it('handles a single-node ring and full wrap-around', () => {
    // One node owns the entire ring.
    const ring = buildRing(1);
    // Every key resolves to that node.
    expect(ring.getNode('anything')?.id).toBe('node-1');
    // Distribution is exactly 100%.
    expect(ring.getDistribution()['node-1']).toBeCloseTo(100, 1);
    // Removing the last node leaves an empty ring.
    const ranges = ring.removeNode('node-1');
    // No successor exists, so no migration ranges are produced.
    expect(ranges).toEqual([]);
    // Ring is now empty.
    expect(ring.getNode('anything')).toBeNull();
  });
});
