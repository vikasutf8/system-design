// One physical server that participates in the hash ring.
export interface RingNode {
  // Stable unique identifier used for hashing and deduplication.
  id: string;
  // Hostname or IP address of the physical server.
  host: string;
  // Port of the physical server (Redis, DB, cache, etc.).
  port: number;
  // Relative capacity multiplier; 2 means roughly twice the keys of weight 1.
  weight?: number;
  // Override the default number of virtual nodes for this node.
  virtualNodes?: number;
  // Set false to skip active health checks (useful for demos or external LB).
  healthCheck?: boolean;
}

// One point on the ring. A physical node owns many entries (virtual nodes).
export interface RingEntry {
  // 64-bit position on the ring.
  hash: bigint;
  // Physical node that owns this position.
  nodeId: string;
}

// A hash range that must move when membership changes.
export interface MigrationRange {
  // Current owner of the range; null when the ring was empty.
  fromNodeId: string | null;
  // New owner of the range after the membership change.
  toNodeId: string;
  // Exclusive start of the range (hex string for JSON safety).
  startHash: string;
  // Inclusive end of the range (hex string for JSON safety).
  endHash: string;
  // True when the range crosses position 0 on the ring.
  wrapsAround: boolean;
}

// Public view of a node plus its live health state.
export interface RingNodeView {
  // Node identifier.
  id: string;
  // Node host.
  host: string;
  // Node port.
  port: number;
  // Configured weight.
  weight: number;
  // Configured virtual node count.
  virtualNodes: number;
  // active = healthy, suspect = failing but still used, down = skipped.
  status: 'active' | 'suspect' | 'down';
  // Consecutive failed health checks.
  consecutiveFailures: number;
}
