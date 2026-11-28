// Injectable decorator marks this class as a Nest provider.
import { Injectable, Logger } from '@nestjs/common';
// Node.js TCP socket primitives for a lightweight liveness probe.
import { createConnection, Socket } from 'net';
// The node shape we probe (host + port).
import { RingNode } from '../interfaces/ring.interfaces';

@Injectable()
export class HealthCheckerService {
  // Scoped logger so probe failures are attributable to this service.
  private readonly logger = new Logger(HealthCheckerService.name);
  // Step-level console logs; set RING_DEBUG=false to silence.
  private readonly verbose =
    process.env.RING_DEBUG !== 'false' && process.env.NODE_ENV !== 'test';

  /**
   * TCP-connect liveness check with a hard timeout.
   * Returns true when a TCP connection can be established.
   */
  check(node: RingNode, timeoutMs = 500): Promise<boolean> {
    // Start time for the probe duration log.
    const startedAt = Date.now();
    if (this.verbose) {
      console.log('[health] check: probing node', {
        nodeId: node.id,
        host: node.host,
        port: node.port,
        timeoutMs,
      });
    }
    // Resolve exactly once; the promise never rejects.
    return new Promise<boolean>((resolve) => {
      // Guard against connect + error + timeout racing each other.
      let settled = false;
      // Declare the socket before the closure that references it.
      let socket: Socket;
      // Single exit point: clean up the socket and resolve the probe result.
      const finish = (healthy: boolean): void => {
        // Ignore late events after the first result.
        if (settled) {
          return;
        }
        // Mark the probe as finished.
        settled = true;
        // Always destroy the socket to avoid leaking handles.
        socket.destroy();
        if (this.verbose) {
          console.log('[health] check: probe finished', {
            nodeId: node.id,
            healthy,
            durationMs: Date.now() - startedAt,
          });
        }
        // Return the probe result to the caller.
        resolve(healthy);
      };
      // Open a TCP connection to the node's host and port.
      socket = createConnection({ host: node.host, port: node.port });
      // Fail the probe if the connection does not complete in time.
      socket.setTimeout(timeoutMs);
      // A successful TCP handshake means the process is accepting connections.
      socket.once('connect', () => finish(true));
      // Timeout means the node is unreachable or overloaded.
      socket.once('timeout', () => finish(false));
      // Connection refused / DNS failure / network error.
      socket.once('error', (error: Error) => {
        // Debug-level log: failed probes are expected during failover.
        this.logger.debug(`${node.id} health check failed: ${error.message}`);
        // Report the node as unhealthy.
        finish(false);
      });
    });
  }
}
