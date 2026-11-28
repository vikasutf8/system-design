// Swagger decorators used to describe response schemas.
import { ApiProperty } from '@nestjs/swagger';

/** Public node shape returned by the routing endpoints. */
export class NodeViewDto {
  // Stable node identifier.
  @ApiProperty({ example: 'redis-1', description: 'Stable node id' })
  id!: string;

  // Hostname or IP of the physical node.
  @ApiProperty({ example: '127.0.0.1', description: 'Node host' })
  host!: string;

  // TCP port of the physical node.
  @ApiProperty({ example: 6379, description: 'Node port' })
  port!: number;

  // Capacity multiplier (2 = roughly twice the keys).
  @ApiProperty({ example: 1, description: 'Relative capacity weight' })
  weight!: number;
}

/** Node shape returned by health/status endpoints. */
export class NodeStatusViewDto extends NodeViewDto {
  // Effective vnode count after weight multiplication.
  @ApiProperty({ example: 150, description: 'Effective virtual node count' })
  virtualNodes!: number;

  // active = healthy, suspect = failing but still used, down = skipped.
  @ApiProperty({
    enum: ['active', 'suspect', 'down'],
    example: 'active',
    description: 'Live health state used by routing',
  })
  status!: 'active' | 'suspect' | 'down';

  // Consecutive failed health probes.
  @ApiProperty({ example: 0, description: 'Consecutive failed health checks' })
  consecutiveFailures!: number;
}

/** Response for GET /ring/:key. */
export class RouteResponseDto {
  // The key that was routed.
  @ApiProperty({ example: 'user:12345', description: 'Routed key' })
  key!: string;

  // Hex representation of the 64-bit ring position.
  @ApiProperty({
    example: 'a1b2c3d4e5f60708',
    description: '64-bit hash position (hex)',
  })
  hash!: string;

  // Primary owner of the key.
  @ApiProperty({ type: NodeViewDto, description: 'Primary owner' })
  primary!: NodeViewDto;

  // Distinct physical replicas, primary first.
  @ApiProperty({
    type: [NodeViewDto],
    description: 'Replica nodes (primary first)',
  })
  replicas!: NodeViewDto[];
}

/** Ring size summary. */
export class RingInfoDto {
  // Number of physical nodes.
  @ApiProperty({ example: 4, description: 'Physical node count' })
  physicalNodes!: number;

  // Number of virtual node positions.
  @ApiProperty({ example: 600, description: 'Virtual node count' })
  virtualNodes!: number;
}

/** Response for GET /ring/distribution. */
export class DistributionResponseDto {
  // Ownership percentage per physical node.
  @ApiProperty({
    type: 'object',
    additionalProperties: { type: 'number' },
    example: { 'redis-1': 24.8, 'redis-2': 25.2, 'redis-3': 25.1, 'redis-4': 24.9 },
    description: 'Ownership percentage per node',
  })
  distribution!: Record<string, number>;

  // Ring size summary.
  @ApiProperty({ type: RingInfoDto, description: 'Ring size summary' })
  ring!: RingInfoDto;
}

/** Response for GET /ring/nodes and GET /ring/health. */
export class NodesResponseDto {
  // All physical nodes with live status.
  @ApiProperty({ type: [NodeStatusViewDto], description: 'Nodes with live status' })
  nodes!: NodeStatusViewDto[];
}

/** One hash range that must move during resharding. */
export class MigrationRangeDto {
  // Previous owner; null when the ring was empty.
  @ApiProperty({
    type: String,
    nullable: true,
    example: 'redis-2',
    description: 'Previous owner (null for the first node)',
  })
  fromNodeId!: string | null;

  // New owner of the range.
  @ApiProperty({ example: 'redis-5', description: 'New owner' })
  toNodeId!: string;

  // Exclusive start of the range.
  @ApiProperty({
    example: '0x1a2b3c4d5e6f7081',
    description: 'Exclusive range start (hex)',
  })
  startHash!: string;

  // Inclusive end of the range.
  @ApiProperty({
    example: '0x7f8e9d0c1b2a3948',
    description: 'Inclusive range end (hex)',
  })
  endHash!: string;

  // True when the range crosses position 0.
  @ApiProperty({
    example: false,
    description: 'True when the range wraps around position 0',
  })
  wrapsAround!: boolean;
}

/** Response for POST /ring/nodes. */
export class AddNodeResponseDto {
  // Id of the node that was added.
  @ApiProperty({ example: 'redis-5', description: 'Added node id' })
  added!: string;

  // Number of ranges the new node claimed.
  @ApiProperty({ example: 150, description: 'Number of migration ranges' })
  migrationRangeCount!: number;

  // Ranges that must be migrated to the new node.
  @ApiProperty({
    type: [MigrationRangeDto],
    description: 'Ranges to migrate to the new node',
  })
  migrationRanges!: MigrationRangeDto[];
}

/** Response for DELETE /ring/nodes/:id. */
export class RemoveNodeResponseDto {
  // Id of the node that was removed.
  @ApiProperty({ example: 'redis-5', description: 'Removed node id' })
  removed!: string;

  // Number of ranges the node released.
  @ApiProperty({ example: 150, description: 'Number of migration ranges' })
  migrationRangeCount!: number;

  // Ranges that must be drained to successor nodes.
  @ApiProperty({
    type: [MigrationRangeDto],
    description: 'Ranges to drain to successor nodes',
  })
  migrationRanges!: MigrationRangeDto[];
}

/** Response for POST /ring/nodes/:id/unhealthy and /healthy. */
export class NodeHealthActionResponseDto extends NodeStatusViewDto {
  // True when routing may select this node.
  @ApiProperty({
    example: false,
    description: 'True when routing may select this node',
  })
  healthy!: boolean;

  // Every node currently skipped by routing.
  @ApiProperty({
    type: [String],
    example: ['redis-3'],
    description: 'All nodes currently skipped by routing',
  })
  unhealthyNodes!: string[];
}
