'use strict';

// Node's built-in HTTP server: no npm dependencies, fast container builds.
const http = require('node:http');
// Random request ids make it easy to correlate nginx logs with backend logs.
const { randomUUID } = require('node:crypto');

// Port the Node process listens on inside the container.
const PORT = Number(process.env.PORT || 3000);

// Identity returned by /api/info so nginx load balancing is visible.
const SERVER_ID = process.env.SERVER_ID || `app-${process.pid}`;

// Reject request bodies above 1 MB (nginx also enforces 2 MB at the edge).
const MAX_BODY_BYTES = 1024 * 1024;

// Minimum log level: debug | info | warn | error.
const LOG_LEVEL = (process.env.LOG_LEVEL || 'info').toLowerCase();

// Include a truncated body in POST logs when enabled (lab only).
const LOG_BODY = (process.env.LOG_BODY || 'false').toLowerCase() === 'true';

// Numeric ordering for log levels.
const LOG_LEVELS = { debug: 10, info: 20, warn: 30, error: 40 };

/**
 * Emit one structured JSON line for a step in the request lifecycle.
 */
function logStep(level, step, data = {}) {
  if ((LOG_LEVELS[level] || 0) < (LOG_LEVELS[LOG_LEVEL] || LOG_LEVELS.info)) {
    return;
  }

  console.log(
    JSON.stringify({
      ts: new Date().toISOString(),
      level,
      step,
      ...data,
    }),
  );
}

/**
 * Read the full request body with a hard size limit.
 */
function readBody(req) {
  // Collect body chunks until 'end'.
  return new Promise((resolve, reject) => {
    // Body chunks as Buffers.
    const chunks = [];
    // Running byte count for the size limit.
    let size = 0;

    // Accumulate incoming data.
    req.on('data', (chunk) => {
      // Track total bytes.
      size += chunk.length;
      // Abort oversized uploads early.
      if (size > MAX_BODY_BYTES) {
        // Reject the promise so the route can return 400.
        reject(new Error('request body exceeds 1 MB'));
        // Destroy the socket; the response is sent by the caller.
        req.destroy();
        return;
      }
      // Store the chunk.
      chunks.push(chunk);
    });

    // Resolve with the decoded UTF-8 body when the stream ends.
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));

    // Propagate socket errors.
    req.on('error', reject);
  });
}

/**
 * Build a context object that proves what the backend actually received.
 */
function requestContext(req, url, requestId) {
  return {
    // Which backend handled the request (changes across load-balanced calls).
    serverId: SERVER_ID,
    // Request id shared with nginx via X-Request-ID (or generated locally).
    requestId,
    // Request id header exactly as received.
    xRequestId: req.headers['x-request-id'] ?? null,
    // HTTP method.
    method: req.method,
    // Path without the query string.
    path: url.pathname,
    // Parsed query string as an object.
    query: Object.fromEntries(url.searchParams),
    // TCP peer as seen by Node. Behind nginx this is the nginx container IP.
    clientIp: req.socket.remoteAddress,
    // TCP peer port.
    clientPort: req.socket.remotePort,
    // X-Forwarded-For chain added by nginx (client, proxy1, proxy2, ...).
    xForwardedFor: req.headers['x-forwarded-for'] ?? null,
    // Single client IP set by nginx ($remote_addr).
    xRealIp: req.headers['x-real-ip'] ?? null,
    // Original scheme at the edge (https).
    xForwardedProto: req.headers['x-forwarded-proto'] ?? null,
    // Original host requested by the client.
    xForwardedHost: req.headers['x-forwarded-host'] ?? null,
    // Original port at the edge.
    xForwardedPort: req.headers['x-forwarded-port'] ?? null,
    // Host header forwarded by nginx.
    host: req.headers.host ?? null,
    // Client user agent.
    userAgent: req.headers['user-agent'] ?? null,
    // When the backend processed the request.
    receivedAt: new Date().toISOString(),
  };
}

/**
 * Send a JSON response with the backend identity header.
 */
function sendJson(res, status, payload, extraHeaders = {}) {
  // Pretty JSON makes Postman output readable during the lab.
  const body = JSON.stringify(payload, null, 2);

  const headers = {
    // JSON content type and exact byte length.
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    // Lets you confirm which backend served the response without reading the body.
    'X-Backend-Server': SERVER_ID,
    ...extraHeaders,
  };

  // Echo the request id back to the client for log correlation.
  if (res.requestId) {
    headers['X-Request-ID'] = res.requestId;
  }

  // Write status, content type, length, and any caller headers.
  res.writeHead(status, headers);

  logStep(res.logLevel || 'info', 'response.sent', {
    requestId: res.requestId ?? null,
    serverId: SERVER_ID,
    status,
    bytes: Buffer.byteLength(body),
  });

  // Finish the response.
  res.end(body);
}

/**
 * Main request handler.
 */
const server = http.createServer(async (req, res) => {
  // Start the request timer used by the completion log.
  const startedAt = Date.now();

  // Parse the URL against the forwarded Host header.
  const url = new URL(req.url, `http://${req.headers.host || 'localhost'}`);

  // Prefer nginx's request id so logs can be correlated across services.
  const requestId = req.headers['x-request-id'] || randomUUID();

  // Health probes are noisy; keep them at debug level.
  const isHealth = req.method === 'GET' && url.pathname === '/api/health';
  const requestLogLevel = isHealth ? 'debug' : 'info';

  // Expose request metadata to helpers on this response.
  res.requestId = requestId;
  res.logLevel = requestLogLevel;
  res.setHeader('X-Request-ID', requestId);

  // Build the context once per request.
  const context = requestContext(req, url, requestId);

  // Step 1: request received by the backend.
  logStep(requestLogLevel, 'request.received', {
    requestId,
    serverId: SERVER_ID,
    method: req.method,
    path: url.pathname,
    query: context.query,
    clientIp: context.clientIp,
    clientPort: context.clientPort,
    xRealIp: context.xRealIp,
    xForwardedFor: context.xForwardedFor,
    xForwardedProto: context.xForwardedProto,
    xForwardedHost: context.xForwardedHost,
    xForwardedPort: context.xForwardedPort,
    contentType: req.headers['content-type'] ?? null,
    contentLength: req.headers['content-length'] ?? null,
    userAgent: context.userAgent,
  });

  // Final step: response fully flushed to the socket.
  res.on('finish', () => {
    logStep(requestLogLevel, 'request.completed', {
      requestId,
      serverId: SERVER_ID,
      method: req.method,
      path: url.pathname,
      status: res.statusCode,
      durationMs: Date.now() - startedAt,
    });
  });

  // -------------------------------------------------------------------------
  // GET /api/health - liveness probe used by Docker and nginx checks.
  // -------------------------------------------------------------------------
  if (req.method === 'GET' && url.pathname === '/api/health') {
    logStep(requestLogLevel, 'route.matched', { requestId, route: 'health' });

    return sendJson(res, 200, {
      status: 'ok',
      serverId: SERVER_ID,
      uptimeSeconds: Math.round(process.uptime()),
    });
  }

  // -------------------------------------------------------------------------
  // GET /api/info - proves load balancing and header forwarding.
  // -------------------------------------------------------------------------
  if (req.method === 'GET' && url.pathname === '/api/info') {
    logStep('info', 'route.matched', { requestId, route: 'info' });

    return sendJson(res, 200, {
      ...context,
      // Full header set is useful while learning; do not expose this in production.
      headers: req.headers,
    });
  }

  // -------------------------------------------------------------------------
  // GET /api/echo - simple GET echo with query string.
  // -------------------------------------------------------------------------
  if (req.method === 'GET' && url.pathname === '/api/echo') {
    logStep('info', 'route.matched', { requestId, route: 'echo.get' });

    return sendJson(res, 200, {
      message: 'GET echo',
      ...context,
    });
  }

  // -------------------------------------------------------------------------
  // POST /api/echo - parse JSON (or raw text) and echo it back.
  // -------------------------------------------------------------------------
  if (req.method === 'POST' && url.pathname === '/api/echo') {
    logStep('info', 'route.matched', { requestId, route: 'echo.post' });

    try {
      // Read the body with the size guard.
      const rawBody = await readBody(req);

      // Step 2: body fully received (optionally log a truncated copy).
      logStep('info', 'body.received', {
        requestId,
        serverId: SERVER_ID,
        bodyBytes: Buffer.byteLength(rawBody),
        contentType: req.headers['content-type'] || '',
        body: LOG_BODY ? rawBody.slice(0, 1000) : undefined,
      });

      // Default to the raw string; parse JSON when the content type says so.
      let received = rawBody;
      // Content type controls whether we attempt JSON parsing.
      const contentType = req.headers['content-type'] || '';

      // Parse JSON bodies (empty bodies stay as "").
      if (contentType.includes('application/json') && rawBody.length > 0) {
        received = JSON.parse(rawBody);
      }

      // Echo the parsed payload plus the proxy/context details.
      return sendJson(res, 200, {
        message: 'POST echo',
        contentType,
        received,
        bodyBytes: Buffer.byteLength(rawBody),
        ...context,
      });
    } catch (error) {
      // Invalid JSON or oversized body.
      logStep('warn', 'body.rejected', {
        requestId,
        serverId: SERVER_ID,
        error: error.message,
      });

      return sendJson(res, 400, {
        error: error.message,
        serverId: SERVER_ID,
      });
    }
  }

  // -------------------------------------------------------------------------
  // GET /api/cached - nginx caches this response for 30 seconds.
  // -------------------------------------------------------------------------
  if (req.method === 'GET' && url.pathname === '/api/cached') {
    logStep('info', 'route.matched', { requestId, route: 'cached' });

    return sendJson(
      res,
      200,
      {
        message: 'This response is cached by nginx for 30 seconds',
        serverId: SERVER_ID,
        generatedAt: new Date().toISOString(),
      },
      {
        // Standard HTTP cache directive.
        'Cache-Control': 'public, max-age=30',
        // nginx-specific TTL hint (takes precedence for proxy_cache_valid).
        'X-Accel-Expires': '30',
      },
    );
  }

  // -------------------------------------------------------------------------
  // GET /api/slow?ms=2000 - simulates a slow upstream for timeout tests.
  // -------------------------------------------------------------------------
  if (req.method === 'GET' && url.pathname === '/api/slow') {
    logStep('info', 'route.matched', { requestId, route: 'slow' });

    // Clamp the delay between 0 and 10 seconds.
    const delayMs = Math.min(
      Math.max(Number(url.searchParams.get('ms') || 2000), 0),
      10000,
    );

    logStep('info', 'slow.wait', {
      requestId,
      serverId: SERVER_ID,
      delayMs,
    });

    // Wait like a slow database call would.
    await new Promise((resolve) => setTimeout(resolve, delayMs));

    // Return the delay and context.
    return sendJson(res, 200, {
      message: `slept ${delayMs}ms`,
      ...context,
    });
  }

  // -------------------------------------------------------------------------
  // GET / - tiny HTML page for browser testing through the proxy.
  // -------------------------------------------------------------------------
  if (req.method === 'GET' && url.pathname === '/') {
    logStep('info', 'route.matched', { requestId, route: 'root' });

    // Static HTML is enough here; the real demo page lives at /static/.
    const body = `<!doctype html>
<html lang="en">
  <head><meta charset="utf-8"><title>Day 29 backend</title></head>
  <body>
    <h1>Node backend: ${SERVER_ID}</h1>
    <p>Try <a href="/api/info">/api/info</a> or <a href="/static/index.html">/static/index.html</a>.</p>
  </body>
</html>`;

    // Write the HTML response.
    res.writeHead(200, {
      'Content-Type': 'text/html; charset=utf-8',
      'Content-Length': Buffer.byteLength(body),
      'X-Backend-Server': SERVER_ID,
      'X-Request-ID': requestId,
    });

    logStep('info', 'response.sent', {
      requestId,
      serverId: SERVER_ID,
      status: 200,
      bytes: Buffer.byteLength(body),
    });

    // Finish the response.
    return res.end(body);
  }

  // -------------------------------------------------------------------------
  // Fallback: 404 for unknown routes.
  // -------------------------------------------------------------------------
  logStep('info', 'route.matched', { requestId, route: 'not_found' });

  return sendJson(res, 404, {
    error: 'not found',
    path: url.pathname,
    serverId: SERVER_ID,
  });
});

// Start listening on all interfaces inside the container.
server.listen(PORT, '0.0.0.0', () => {
  // Startup line visible in `docker compose logs`.
  console.log(`[${SERVER_ID}] listening on 0.0.0.0:${PORT}`);
});

// Graceful shutdown: stop accepting connections, then exit.
function shutdown(signal) {
  // Log which signal triggered the shutdown.
  console.log(`[${SERVER_ID}] received ${signal}, shutting down`);

  // Stop accepting new connections and wait for in-flight requests.
  server.close(() => {
    // Exit cleanly.
    process.exit(0);
  });

  // Force exit if connections do not drain in 10 seconds.
  setTimeout(() => process.exit(1), 10000).unref();
}

// Docker sends SIGTERM on `docker compose down`.
process.on('SIGTERM', () => shutdown('SIGTERM'));

// Ctrl+C sends SIGINT during local runs.
process.on('SIGINT', () => shutdown('SIGINT'));
