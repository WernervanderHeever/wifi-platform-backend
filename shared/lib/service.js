'use strict';

const express = require('express');
const helmet = require('helmet');
const config = require('./config');
const { createLogger } = require('./logger');
const db = require('./db');
const redis = require('./redis');

/**
 * Builds an Express app with the pieces every service needs:
 * JSON parsing, security headers, request logging, /health, 404 and error handling.
 *
 * Usage:
 *   const svc = createService('auth-service');
 *   svc.app.post(...);
 *   svc.start();
 */
function createService(name, { usesDb = true, usesRedis = true, rawBody = false } = {}) {
  const log = createLogger(name);
  const app = express();
  app.disable('x-powered-by');
  app.set('trust proxy', 1);
  app.use(helmet());
  app.use(
    express.json({
      limit: '1mb',
      // Keep the raw body when a service needs to verify webhook signatures.
      verify: rawBody ? (req, _res, buf) => { req.rawBody = buf; } : undefined,
    }),
  );

  app.use((req, res, next) => {
    const started = process.hrtime.bigint();
    res.on('finish', () => {
      if (req.path === '/health') return;
      const ms = Number(process.hrtime.bigint() - started) / 1e6;
      log.info({ method: req.method, path: req.path, status: res.statusCode, ms: Math.round(ms) }, 'request');
    });
    next();
  });

  app.get('/health', async (_req, res) => {
    const checks = {};
    try {
      if (usesDb) { await db.query('SELECT 1'); checks.postgres = 'ok'; }
      if (usesRedis) { await redis.getRedis().ping(); checks.redis = 'ok'; }
      res.json({ status: 'ok', service: name, checks });
    } catch (err) {
      res.status(503).json({ status: 'degraded', service: name, error: err.message });
    }
  });

  // Routes are registered by the caller; finalize() adds 404 + error handling after them.
  function finalize() {
    app.use((_req, res) => res.status(404).json({ error: 'not_found', message: 'Route not found' }));
    // eslint-disable-next-line no-unused-vars
    app.use((err, req, res, _next) => {
      if (err.type === 'entity.parse.failed') {
        return res.status(400).json({ error: 'invalid_json', message: 'Request body is not valid JSON' });
      }
      if (err.type === 'entity.too.large') {
        return res.status(413).json({ error: 'payload_too_large', message: 'Request body too large' });
      }
      const status = err.status && err.status >= 400 && err.status < 600 ? err.status : 500;
      if (status >= 500) log.error({ err, path: req.path }, 'unhandled error');
      // Never leak internal error details to clients.
      const message = status >= 500 ? 'Internal server error' : err.message;
      return res.status(status).json({ error: err.code || 'error', message });
    });
  }

  let server;
  const shutdownHooks = [];

  function start(port = config.port) {
    finalize();
    server = app.listen(port, () => log.info({ port }, `${name} listening`));
    const shutdown = async (signal) => {
      log.info({ signal }, 'shutting down');
      server.close();
      for (const hook of shutdownHooks) await hook().catch(() => {});
      await Promise.allSettled([db.close(), redis.close()]);
      process.exit(0);
    };
    process.once('SIGTERM', shutdown);
    process.once('SIGINT', shutdown);
    return server;
  }

  return { app, log, start, finalize, onShutdown: (fn) => shutdownHooks.push(fn) };
}

module.exports = { createService };
