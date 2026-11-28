// Root Nest module decorator.
import { Module } from '@nestjs/common';
// Feature module that owns the hash ring.
import { ConsistentHashingModule } from './consistent-hashing/consistent-hashing.module';

@Module({
  // Import the consistent hashing feature at application startup.
  imports: [ConsistentHashingModule],
})
export class AppModule {}
