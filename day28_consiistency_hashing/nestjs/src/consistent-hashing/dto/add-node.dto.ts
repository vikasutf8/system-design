// Swagger decorators for the request body schema.
import { ApiProperty, ApiPropertyOptional } from '@nestjs/swagger';
// Validation decorators from class-validator.
import {
  IsBoolean,
  IsInt,
  IsOptional,
  IsString,
  Max,
  Min,
  MinLength,
} from 'class-validator';

export class AddNodeDto {
  // Stable identifier used for hashing and removal.
  @ApiProperty({
    example: 'redis-5',
    description: 'Stable unique node id used for hashing',
  })
  @IsString()
  @MinLength(1)
  id!: string;

  // Hostname or IP address of the physical node.
  @ApiProperty({
    example: '127.0.0.1',
    description: 'Hostname or IP address of the physical node',
  })
  @IsString()
  @MinLength(1)
  host!: string;

  // TCP port of the physical node.
  @ApiProperty({
    example: 6383,
    description: 'TCP port of the physical node',
    minimum: 1,
    maximum: 65535,
  })
  @IsInt()
  @Min(1)
  @Max(65535)
  port!: number;

  // Optional capacity multiplier (2 = roughly twice the keys).
  @ApiPropertyOptional({
    example: 1,
    description: 'Relative capacity multiplier (2 = roughly twice the keys)',
    minimum: 1,
    maximum: 100,
  })
  @IsOptional()
  @IsInt()
  @Min(1)
  @Max(100)
  weight?: number;

  // Optional per-node vnode override (100-200 is the usual range).
  @ApiPropertyOptional({
    example: 150,
    description: 'Virtual nodes for this node (100-200 recommended)',
    minimum: 1,
    maximum: 10000,
  })
  @IsOptional()
  @IsInt()
  @Min(1)
  @Max(10000)
  virtualNodes?: number;

  // Optional flag to disable active health checks for this node.
  @ApiPropertyOptional({
    example: false,
    description: 'Set false to skip TCP health checks for this node',
  })
  @IsOptional()
  @IsBoolean()
  healthCheck?: boolean;
}
