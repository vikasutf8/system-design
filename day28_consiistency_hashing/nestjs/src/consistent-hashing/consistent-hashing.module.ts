// Nest module decorator.
import { Module } from '@nestjs/common';
// HTTP layer for the ring.
import { ConsistentHashingController } from './consistent-hashing.controller';
// Ring business logic and lifecycle hooks.
import { ConsistentHashingService } from './consistent-hashing.service';
// TCP health probe provider.
import { HealthCheckerService } from './health/health-checker.service';

@Module({
  // REST endpoints under /ring.
  controllers: [ConsistentHashingController],
  // The service owns the ring; the health checker is injected into it.
  providers: [ConsistentHashingService, HealthCheckerService],
  // Export the service so other modules (cache, DB router, etc.) can use it.
  exports: [ConsistentHashingService],
})
export class ConsistentHashingModule {}
