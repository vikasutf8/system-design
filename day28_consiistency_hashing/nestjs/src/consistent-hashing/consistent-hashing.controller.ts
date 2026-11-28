// HTTP building blocks from Nest.
import {
  Body,
  Controller,
  Delete,
  Get,
  Param,
  Post,
} from '@nestjs/common';
// OpenAPI decorators for Swagger UI.
import {
  ApiCreatedResponse,
  ApiNotFoundResponse,
  ApiOkResponse,
  ApiOperation,
  ApiParam,
  ApiServiceUnavailableResponse,
  ApiTags,
} from '@nestjs/swagger';
// Business logic lives in the service, not the controller.
import { ConsistentHashingService } from './consistent-hashing.service';
// Validated payload for adding a node at runtime.
import { AddNodeDto } from './dto/add-node.dto';
// Response schemas shown in Swagger UI.
import {
  AddNodeResponseDto,
  DistributionResponseDto,
  NodeHealthActionResponseDto,
  NodesResponseDto,
  RemoveNodeResponseDto,
  RouteResponseDto,
} from './dto/ring-response.dto';
// Node shape used by the response mapper.
import { RingNode } from './interfaces/ring.interfaces';

// Group every endpoint under the "ring" tag in Swagger UI.
@ApiTags('ring')
@Controller('ring')
export class ConsistentHashingController {
  constructor(
    // Nest injects the singleton service that owns the ring.
    private readonly consistentHashing: ConsistentHashingService,
  ) {}

  /** GET /ring/distribution - ownership percentages per node. */
  @Get('distribution')
  @ApiOperation({
    summary: 'Get ring ownership distribution',
    description:
      'Returns the exact percentage of the hash ring owned by each physical node, plus the ring size.',
  })
  @ApiOkResponse({ type: DistributionResponseDto })
  getDistribution() {
    console.log('[controller] GET /ring/distribution: request received');
    // Include ring size so dashboards can spot vnode misconfiguration.
    const distribution = this.consistentHashing.getDistribution();
    const ring = this.consistentHashing.getRingInfo();
    console.log('[controller] GET /ring/distribution: response ready', {
      distribution,
      ring,
    });
    return { distribution, ring };
  }

  /** GET /ring/nodes - all physical nodes with effective vnode counts. */
  @Get('nodes')
  @ApiOperation({
    summary: 'List physical nodes',
    description:
      'Returns every physical node, its effective virtual node count, weight, and live status.',
  })
  @ApiOkResponse({ type: NodesResponseDto })
  getNodes() {
    console.log('[controller] GET /ring/nodes: request received');
    // Return a JSON-safe view (no BigInt values).
    const nodes = this.consistentHashing.getNodesWithStatus();
    console.log('[controller] GET /ring/nodes: response ready', {
      count: nodes.length,
      statuses: nodes.map((node) => ({ id: node.id, status: node.status })),
    });
    return { nodes };
  }

  /** GET /ring/health - live health status of every node. */
  @Get('health')
  @ApiOperation({
    summary: 'Get node health status',
    description:
      'active = healthy, suspect = failing but still receiving traffic, down = skipped by routing.',
  })
  @ApiOkResponse({ type: NodesResponseDto })
  getHealth() {
    console.log('[controller] GET /ring/health: request received');
    // Same view as /nodes; kept separate for dashboards and alerts.
    const nodes = this.consistentHashing.getNodesWithStatus();
    console.log('[controller] GET /ring/health: response ready', {
      count: nodes.length,
      unhealthy: nodes.filter((node) => node.status === 'down').map((node) => node.id),
    });
    return { nodes };
  }

  /** GET /ring/:key - primary + replicas for a key. */
  @Get(':key')
  @ApiOperation({
    summary: 'Route a key to primary and replica nodes',
    description:
      'Hashes the key with SHA-256, walks the ring clockwise, and returns the primary owner plus three distinct physical replicas.',
  })
  @ApiParam({
    name: 'key',
    example: 'user:12345',
    description:
      'Key to route. Supports Redis-style hash tags: {user:42}:profile and {user:42}:cart share a node.',
  })
  @ApiOkResponse({ type: RouteResponseDto })
  @ApiServiceUnavailableResponse({ description: 'No healthy node available' })
  routeKey(@Param('key') key: string) {
    console.log('[controller] GET /ring/:key: request received', { key });
    // Find the primary owner (throws 503 if no healthy node exists).
    const primary = this.consistentHashing.getNode(key);
    // Walk the ring clockwise for three distinct physical replicas.
    const replicas = this.consistentHashing.getReplicas(key, 3);
    // Return routing details plus the hex hash for debugging.
    const response = {
      key,
      hash: this.consistentHashing.hashKey(key).toString(16).padStart(16, '0'),
      primary: this.toNodeView(primary),
      replicas: replicas.map((node) => this.toNodeView(node)),
    };
    console.log('[controller] GET /ring/:key: response ready', response);
    return response;
  }

  /** POST /ring/nodes - add a physical node and report migration ranges. */
  @Post('nodes')
  @ApiOperation({
    summary: 'Add a physical node',
    description:
      'Adds a node with 150 virtual nodes by default (or weight × virtualNodes) and returns the hash ranges that must be migrated to it.',
  })
  @ApiCreatedResponse({ type: AddNodeResponseDto })
  addNode(@Body() dto: AddNodeDto) {
    console.log('[controller] POST /ring/nodes: request received', dto);
    // Apply the membership change on the ring.
    const ranges = this.consistentHashing.addNode(dto);
    // Return the ranges that must be migrated to the new node.
    const response = {
      added: dto.id,
      migrationRangeCount: ranges.length,
      migrationRanges: ranges,
    };
    console.log('[controller] POST /ring/nodes: response ready', {
      added: response.added,
      migrationRangeCount: response.migrationRangeCount,
      firstRange: response.migrationRanges[0] ?? null,
    });
    return response;
  }

  /** DELETE /ring/nodes/:id - remove a node and report released ranges. */
  @Delete('nodes/:id')
  @ApiOperation({
    summary: 'Remove a physical node',
    description:
      'Removes a node and returns the ranges that must be drained to successor nodes before the data is deleted.',
  })
  @ApiParam({ name: 'id', example: 'redis-5', description: 'Node id to remove' })
  @ApiOkResponse({ type: RemoveNodeResponseDto })
  @ApiNotFoundResponse({ description: 'Node does not exist' })
  removeNode(@Param('id') id: string) {
    console.log('[controller] DELETE /ring/nodes/:id: request received', { id });
    // Remove the node and capture the ranges it released.
    const ranges = this.consistentHashing.removeNode(id);
    // Return the ranges that must be drained to successor nodes.
    const response = {
      removed: id,
      migrationRangeCount: ranges.length,
      migrationRanges: ranges,
    };
    console.log('[controller] DELETE /ring/nodes/:id: response ready', {
      removed: response.removed,
      migrationRangeCount: response.migrationRangeCount,
      firstRange: response.migrationRanges[0] ?? null,
    });
    return response;
  }

  /** POST /ring/nodes/:id/unhealthy - fail a node for a failover drill. */
  @Post('nodes/:id/unhealthy')
  @ApiOperation({
    summary: 'Mark a node unhealthy',
    description:
      'Skips the node during routing without changing ring membership. Use this to watch failover to the next healthy node or replica.',
  })
  @ApiParam({ name: 'id', example: 'redis-3', description: 'Node id to mark down' })
  @ApiOkResponse({ type: NodeHealthActionResponseDto })
  @ApiNotFoundResponse({ description: 'Node does not exist' })
  markNodeUnhealthy(@Param('id') id: string) {
    console.log('[controller] POST /ring/nodes/:id/unhealthy: request received', {
      id,
    });
    // Mark the node down and refresh its view.
    const node = this.consistentHashing.markNodeUnhealthy(id);
    // Return the node plus the full unhealthy set.
    const response = {
      ...node,
      healthy: false,
      unhealthyNodes: this.consistentHashing.getUnhealthyNodeIds(),
    };
    console.log('[controller] POST /ring/nodes/:id/unhealthy: response ready', response);
    return response;
  }

  /** POST /ring/nodes/:id/healthy - restore a failed node. */
  @Post('nodes/:id/healthy')
  @ApiOperation({
    summary: 'Mark a node healthy',
    description:
      'Clears the unhealthy mark so routing can select the node again. Use this after a failover drill.',
  })
  @ApiParam({
    name: 'id',
    example: 'redis-3',
    description: 'Node id to restore',
  })
  @ApiOkResponse({ type: NodeHealthActionResponseDto })
  @ApiNotFoundResponse({ description: 'Node does not exist' })
  markNodeHealthy(@Param('id') id: string) {
    console.log('[controller] POST /ring/nodes/:id/healthy: request received', {
      id,
    });
    // Restore the node and refresh its view.
    const node = this.consistentHashing.markNodeHealthy(id);
    // Return the node plus the remaining unhealthy set.
    const response = {
      ...node,
      healthy: true,
      unhealthyNodes: this.consistentHashing.getUnhealthyNodeIds(),
    };
    console.log('[controller] POST /ring/nodes/:id/healthy: response ready', response);
    return response;
  }

  /** Map an internal node to the public response shape. */
  private toNodeView(node: RingNode) {
    // Only expose routing-relevant fields.
    return {
      id: node.id,
      host: node.host,
      port: node.port,
      weight: node.weight ?? 1,
    };
  }
}
