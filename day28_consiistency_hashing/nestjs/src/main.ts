// Global validation pipe from Nest.
import { ValidationPipe } from '@nestjs/common';
// Application factory.
import { NestFactory } from '@nestjs/core';
// OpenAPI document builder and Swagger UI setup.
import { DocumentBuilder, SwaggerModule } from '@nestjs/swagger';
// Root module wiring.
import { AppModule } from './app.module';

async function bootstrap(): Promise<void> {
  // Create the Nest application with the default Express adapter.
  const app = await NestFactory.create(AppModule);
  // Validate every request body/query and strip unknown fields.
  app.useGlobalPipes(
    new ValidationPipe({
      whitelist: true,
      transform: true,
      forbidNonWhitelisted: true,
    }),
  );
  // OpenAPI metadata for the Swagger UI.
  const swaggerConfig = new DocumentBuilder()
    // Title shown at the top of the docs page.
    .setTitle('Consistent Hashing Ring API')
    // Short explanation of what the service does.
    .setDescription(
      'Inspect the hash ring, route keys to primary/replica nodes, add or remove nodes, and watch ownership distribution change.',
    )
    // API version shown in the docs.
    .setVersion('1.0.0')
    // Group all endpoints under the "ring" tag.
    .addTag('ring', 'Consistent hashing ring operations')
    // Build the immutable config.
    .build();
  // Generate the OpenAPI document from controller/DTO decorators.
  const document = SwaggerModule.createDocument(app, swaggerConfig);
  // Serve Swagger UI at /docs and the raw spec at /docs-json.
  SwaggerModule.setup('docs', app, document, {
    // UI tweaks: persist auth, show request duration, enable filtering.
    swaggerOptions: {
      persistAuthorization: true,
      displayRequestDuration: true,
      filter: true,
      tryItOutEnabled: true,
    },
    // Browser tab title.
    customSiteTitle: 'Consistent Hashing API Docs',
  });
  // Allow the port to be configured for containers.
  const port = Number(process.env.PORT ?? 3000);
  // Listen on all interfaces so containers can reach the app.
  await app.listen(port, '0.0.0.0');
  // Helpful startup lines for local development.
  console.log(`Consistent hashing service listening on http://localhost:${port}`);
  // Point the developer straight at the interactive docs.
  console.log(`Swagger UI: http://localhost:${port}/docs`);
}

// Start the application; surface bootstrap failures as unhandled rejections.
void bootstrap();
