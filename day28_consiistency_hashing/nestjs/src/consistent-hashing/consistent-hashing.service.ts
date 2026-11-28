// Nest lifecycle hooks, exceptions, and dependency injection.
import {
  Injectable,
  Logger,
  NotFoundException,
  OnModuleDestroy,
  OnModuleInit,
  ServiceUnavailableException,
} from '@nestjs/common';
// The pure ring implementation (no Nest dependencies).
import { ConsistentHashRing } from './consistent-hash-ring';
// TCP health probe used by the background loop.
import { HealthCheckerService } from './health/health-checker.service';
// Shared node/migration/view types.
import {
  MigrationRange,
  RingNode,
  RingNodeView,
} from './interfaces/ring.interfaces';

@Injectable()
export class ConsistentHashingService implements OnModuleInit, OnModuleDestroy {
  // Scoped logger for ring lifecycle and failover events.
  private readonly logger = new Logger(ConsistentHashingService.name);
  // The actual ring shared by every request in this process.
  private readonly ring: ConsistentHashRing;
  // Default vnode count, also used when rendering node views.
  private readonly defaultVirtualNodes: number;
  // Consecutive failures per node, used to promote suspect -> down.
  private readonly failures = new Map<string, number>();
  // Number of consecutive failures before a node is skipped.
  private readonly failureThreshold: number;
  // Health-check interval in milliseconds.
  private readonly healthIntervalMs: number;
  // Handle for the background health-check timer.
  private healthTimer?: NodeJS.Timeout;
  // Step-level console logs; set RING_DEBUG=false to silence.
  private readonly verbose =
    process.env.RING_DEBUG !== 'false' && process.env.NODE_ENV !== 'test';

  constructor(private readonly healthChecker: HealthCheckerService) {
    // Read the vnode default from the environment (100-200 recommended).
    this.defaultVirtualNodes = this.readIntEnv('RING_VIRTUAL_NODES', 150);
    // Build an empty ring with that default.
    this.ring = new ConsistentHashRing(this.defaultVirtualNodes);
    // Two consecutive failed probes mark a node down by default.
    this.failureThreshold = this.readIntEnv('RING_FAILURE_THRESHOLD', 2);
    // Probe every 5 seconds by default.
    this.healthIntervalMs = this.readIntEnv('RING_HEALTH_INTERVAL_MS', 5000);
  }

  /** Build the ring and start health checks when the module boots. */
  onModuleInit(): void {
    if (this.verbose) {
      console.log('[service] onModuleInit: starting', {
        defaultVirtualNodes: this.defaultVirtualNodes,
        failureThreshold: this.failureThreshold,
        healthIntervalMs: this.healthIntervalMs,
      });
    }
    // Load nodes from RING_NODES or fall back to local demo nodes.
    const nodes = this.loadNodes();
    // Add every configured node to the ring.
    for (const node of nodes) {
      // Capture the ranges the node claims (useful for migration tooling).
      const ranges = this.ring.addNode(node);
      if (this.verbose) {
        console.log('[service] onModuleInit: node added', {
          nodeId: node.id,
          host: node.host,
          port: node.port,
          weight: node.weight ?? 1,
          healthCheck: node.healthCheck !== false,
          migrationRangeCount: ranges.length,
        });
      }
      // Log the vnode count and affected ranges at startup.
      this.logger.log(
        `Added ${node.id} (${node.host}:${node.port}) with ${ranges.length} migration ranges`,
      );
    }
    // Startup summary: physical nodes and total vnode positions.
    this.logger.log(
      `Ring ready: ${this.ring.size} physical nodes, ${this.ring.ringSize} virtual nodes`,
    );
    if (this.verbose) {
      console.log('[service] onModuleInit: ring ready', {
        physicalNodes: this.ring.size,
        virtualNodes: this.ring.ringSize,
        nodes: this.ring.getNodes().map((node) => node.id),
      });
    }
    // Start the background health-check loop.
    this.healthTimer = setInterval(
      () => void this.runHealthChecks(),
      this.healthIntervalMs,
    );
    if (this.verbose) {
      console.log('[service] onModuleInit: health timer started', {
        everyMs: this.healthIntervalMs,
      });
    }
    // Run one check immediately so status is fresh.
    void this.runHealthChecks();
  }

  /** Stop the health-check timer when the module shuts down. */
  onModuleDestroy(): void {
    // Clear the interval if it was started.
    if (this.healthTimer) {
      clearInterval(this.healthTimer);
      if (this.verbose) {
        console.log('[service] onModuleDestroy: health timer stopped');
      }
    }
  }

  /** Hash a key for debugging/observability endpoints. */
  hashKey(key: string): bigint {
    // Delegate to the ring so hashing stays consistent everywhere.
    const hash = this.ring.hashKey(key);
    if (this.verbose) {
      console.log('[service] hashKey: hashed key', {
        key,
        hash: hash.toString(16),
      });
    }
    return hash;
  }

  /** Primary node for a key; throws 503 when no healthy node exists. */
  getNode(key: string): RingNode {
    if (this.verbose) {
      console.log('[service] getNode: routing key', { key });
    }
    // Ask the ring for the first healthy owner clockwise.
    const node = this.ring.getNode(key);
    // Fail fast instead of returning an unusable node.
    if (!node) {
      if (this.verbose) {
        console.log('[service] getNode: no healthy owner', { key });
      }
      throw new ServiceUnavailableException(
        `No healthy node available for key "${key}"`,
      );
    }
    if (this.verbose) {
      console.log('[service] getNode: primary selected', {
        key,
        nodeId: node.id,
        host: node.host,
        port: node.port,
      });
    }
    // Return the primary owner.
    return node;
  }

  /** Replica nodes (primary first) for a key. */
  getReplicas(key: string, count = 3): RingNode[] {
    // Walk the ring clockwise and deduplicate physical nodes.
    const replicas = this.ring.getReplicaNodes(key, count);
    if (this.verbose) {
      console.log('[service] getReplicas: replicas selected', {
        key,
        requested: count,
        returned: replicas.length,
        replicas: replicas.map((node) => node.id),
      });
    }
    return replicas;
  }

  /** Add a node at runtime and return its migration ranges. */
  addNode(node: RingNode): MigrationRange[] {
    if (this.verbose) {
      console.log('[service] addNode: request received', {
        nodeId: node.id,
        host: node.host,
        port: node.port,
        weight: node.weight ?? 1,
        virtualNodes: node.virtualNodes ?? this.defaultVirtualNodes,
      });
    }
    // Compute and apply the membership change on the ring.
    const ranges = this.ring.addNode(node);
    // A new node starts with a clean failure counter.
    this.failures.delete(node.id);
    if (this.verbose) {
      console.log('[service] addNode: ring updated', {
        nodeId: node.id,
        migrationRangeCount: ranges.length,
        firstRange: ranges[0] ?? null,
        physicalNodes: this.ring.size,
        virtualNodes: this.ring.ringSize,
      });
    }
    // Log the operational event.
    this.logger.log(`Node ${node.id} added with ${ranges.length} migration ranges`);
    // Return ranges so the caller can start data movement.
    return ranges;
  }

  /** Remove a node at runtime and return the ranges it released. */
  removeNode(nodeId: string): MigrationRange[] {
    if (this.verbose) {
      console.log('[service] removeNode: request received', { nodeId });
    }
    // Reject unknown nodes with a clear 404.
    if (!this.ring.getNodeById(nodeId)) {
      if (this.verbose) {
        console.log('[service] removeNode: node not found', { nodeId });
      }
      throw new NotFoundException(`Node "${nodeId}" does not exist`);
    }
    // Remove the node from the ring and capture affected ranges.
    const ranges = this.ring.removeNode(nodeId);
    // Drop any failure state for the removed node.
    this.failures.delete(nodeId);
    if (this.verbose) {
      console.log('[service] removeNode: ring updated', {
        nodeId,
        migrationRangeCount: ranges.length,
        firstRange: ranges[0] ?? null,
        physicalNodes: this.ring.size,
        virtualNodes: this.ring.ringSize,
      });
    }
    // Log the operational event.
    this.logger.log(`Node ${nodeId} removed with ${ranges.length} migration ranges`);
    // Return ranges so the caller can drain data to successors.
    return ranges;
  }

  /** Manually mark a node unhealthy to exercise failover. */
  markNodeUnhealthy(nodeId: string): RingNodeView {
    // Resolve the node first so unknown ids produce a clean 404.
    const node = this.ring.getNodeById(nodeId);
    // Reject unknown nodes.
    if (!node) {
      throw new NotFoundException(`Node "${nodeId}" does not exist`);
    }
    // Mark the node as skipped by routing (ring membership is unchanged).
    this.ring.markUnhealthy(nodeId);
    console.log('[service] markNodeUnhealthy: node marked down', {
      nodeId,
      host: node.host,
      port: node.port,
      unhealthyNodes: this.ring.getUnhealthyNodeIds(),
    });
    // Log the operational action.
    this.logger.warn(`Node ${nodeId} manually marked unhealthy`);
    // Return the refreshed node view.
    return this.getNodeView(nodeId);
  }

  /** Manually restore a node to routing after a failover drill. */
  markNodeHealthy(nodeId: string): RingNodeView {
    // Resolve the node first so unknown ids produce a clean 404.
    const node = this.ring.getNodeById(nodeId);
    // Reject unknown nodes.
    if (!node) {
      throw new NotFoundException(`Node "${nodeId}" does not exist`);
    }
    // Clear the unhealthy mark so routing can select it again.
    this.ring.markHealthy(nodeId);
    // Reset the failure counter as well.
    this.failures.delete(nodeId);
    console.log('[service] markNodeHealthy: node restored', {
      nodeId,
      host: node.host,
      port: node.port,
      unhealthyNodes: this.ring.getUnhealthyNodeIds(),
    });
    // Log the operational action.
    this.logger.log(`Node ${nodeId} manually marked healthy`);
    // Return the refreshed node view.
    return this.getNodeView(nodeId);
  }

  /** Ids currently skipped by routing. */
  getUnhealthyNodeIds(): string[] {
    // Delegate to the ring's health state.
    return this.ring.getUnhealthyNodeIds();
  }

  /** Ownership percentages for monitoring. */
  getDistribution(): Record<string, number> {
    // Delegate the exact arc math to the ring.
    const distribution = this.ring.getDistribution();
    if (this.verbose) {
      console.log('[service] getDistribution: distribution computed', {
        distribution,
        ring: this.getRingInfo(),
      });
    }
    return distribution;
  }

  /** Ring size summary. */
  getRingInfo(): { physicalNodes: number; virtualNodes: number } {
    // Expose both counts so dashboards can detect vnode misconfiguration.
    const info = {
      physicalNodes: this.ring.size,
      virtualNodes: this.ring.ringSize,
    };
    if (this.verbose) {
      console.log('[service] getRingInfo: ring size', info);
    }
    return info;
  }

  /** Nodes with live status for health/dashboard endpoints. */
  getNodesWithStatus(): RingNodeView[] {
    if (this.verbose) {
      console.log('[service] getNodesWithStatus: rendering node views', {
        physicalNodes: this.ring.size,
        unhealthy: this.ring.getUnhealthyNodeIds(),
      });
    }
    // Render one view per physical node.
    return this.ring.getNodes().map((node) => {
      // Read the consecutive failure count for this node.
      const consecutiveFailures = this.failures.get(node.id) ?? 0;
      // down = skipped by routing; suspect = failing but still used; active = healthy.
      const status = this.ring.isUnhealthy(node.id)
        ? 'down'
        : consecutiveFailures > 0
          ? 'suspect'
          : 'active';
      // Return a JSON-safe view with effective vnode count.
      return {
        id: node.id,
        host: node.host,
        port: node.port,
        weight: node.weight ?? 1,
        virtualNodes:
          (node.virtualNodes ?? this.defaultVirtualNodes) * (node.weight ?? 1),
        status,
        consecutiveFailures,
      };
    });
  }

  /** Probe every node that has active health checks enabled. */
  async runHealthChecks(): Promise<void> {
    if (this.verbose) {
      console.log('[service] runHealthChecks: cycle started', {
        nodes: this.ring.getNodes().length,
        threshold: this.failureThreshold,
      });
    }
    // Probe nodes in parallel; one slow node must not delay the others.
    await Promise.all(
      this.ring.getNodes().map(async (node) => {
        // Explicit opt-out for demo/externally managed nodes.
        if (node.healthCheck === false) {
          if (this.verbose) {
            console.log('[service] runHealthChecks: checks disabled for node', {
              nodeId: node.id,
            });
          }
          return;
        }
        // TCP connect probe with a short timeout.
        const healthy = await this.healthChecker.check(node);
        if (this.verbose) {
          console.log('[service] runHealthChecks: probe result', {
            nodeId: node.id,
            host: node.host,
            port: node.port,
            healthy,
          });
        }
        // Successful probe: reset failures and clear the unhealthy mark.
        if (healthy) {
          this.failures.delete(node.id);
          this.ring.markHealthy(node.id);
          return;
        }
        // Failed probe: increment the consecutive failure counter.
        const failures = (this.failures.get(node.id) ?? 0) + 1;
        // Store the new counter value.
        this.failures.set(node.id, failures);
        if (this.verbose) {
          console.log('[service] runHealthChecks: failure recorded', {
            nodeId: node.id,
            consecutiveFailures: failures,
            threshold: this.failureThreshold,
          });
        }
        // Promote to "down" only after the threshold is crossed.
        if (failures >= this.failureThreshold) {
          this.ring.markUnhealthy(node.id);
          this.logger.warn(
            `${node.id} marked unhealthy after ${failures} failed health checks`,
          );
        }
      }),
    );
  }

  /** Render one node view by id; used by the health action endpoints. */
  private getNodeView(nodeId: string): RingNodeView {
    // Reuse the status renderer so the shape stays consistent.
    const view = this.getNodesWithStatus().find((node) => node.id === nodeId);
    // The node existed a moment ago; a miss means concurrent removal.
    if (!view) {
      throw new NotFoundException(`Node "${nodeId}" does not exist`);
    }
    // Return the refreshed view.
    return view;
  }

  /** Parse RING_NODES or return demo nodes for local development. */
  private loadNodes(): RingNode[] {
    // Environment-provided membership (JSON array).
    const raw = process.env.RING_NODES;
    // Use configured nodes when present.
    if (raw) {
      try {
        // Parse the JSON membership snapshot.
        const parsed = JSON.parse(raw) as unknown;
        // Validate the shape before touching the ring.
        if (!Array.isArray(parsed)) {
          throw new Error('RING_NODES must be a JSON array');
        }
        if (this.verbose) {
          console.log('[service] loadNodes: loaded from RING_NODES', {
            count: parsed.length,
            nodes: (parsed as RingNode[]).map((node) => node.id),
          });
        }
        // Cast after validation; DTO-level validation covers API adds.
        return parsed as RingNode[];
      } catch (error) {
        // Misconfiguration must fail loudly, not start a half-built ring.
        this.logger.error(
          `Invalid RING_NODES: ${(error as Error).message}`,
        );
        throw error;
      }
    }
    // Demo nodes with health checks disabled (no Redis behind them).
    const demoNodes: RingNode[] = [
      { id: 'redis-1', host: '127.0.0.1', port: 6379, healthCheck: false },
      { id: 'redis-2', host: '127.0.0.1', port: 6380, healthCheck: false },
      { id: 'redis-3', host: '127.0.0.1', port: 6381, healthCheck: false },
      { id: 'redis-4', host: '127.0.0.1', port: 6382, healthCheck: false },
    ];
    if (this.verbose) {
      console.log('[service] loadNodes: using demo nodes', {
        count: demoNodes.length,
        nodes: demoNodes.map((node) => node.id),
      });
    }
    return demoNodes;
  }

  /** Read a positive integer env var with a safe fallback. */
  private readIntEnv(name: string, fallback: number): number {
    // Missing value: use the default.
    const raw = process.env[name];
    // Parse base-10 integers only.
    if (!raw) {
      return fallback;
    }
    // Convert the string to a number.
    const parsed = Number.parseInt(raw, 10);
    // Reject NaN, negatives, and zero.
    if (!Number.isInteger(parsed) || parsed < 1) {
      if (this.verbose) {
        console.log('[service] readIntEnv: invalid value', {
          name,
          raw,
          fallback,
        });
      }
      this.logger.warn(`Invalid ${name}="${raw}", using ${fallback}`);
      return fallback;
    }
    // Return the validated value.
    if (this.verbose) {
      console.log('[service] readIntEnv: parsed value', { name, value: parsed });
    }
    return parsed;
  }
}
