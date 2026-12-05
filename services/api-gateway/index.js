'use strict';

// API gateway: the only service exposed publicly. Routes /api/<name>/* to the right
// microservice, applies rate limits, and blocks internal-only endpoints.

const express = require('express');
const helmet = require('helmet');
const { rateLimit } = require('express-rate-limit');
const { createProxyMiddleware } = require('http-proxy-middleware');
const config = require('../../shared/lib/config');
const { createLogger } = require('../../shared/lib/logger');

const log = createLogger('api-gateway');

const ROUTES = {
  auth: config.optional('AUTH_SERVICE_URL', 'http://localhost:3001'),
  geo: config.optional('GEO_SERVICE_URL', 'http://localhost:3002'),
  ads: config.optional('AD_SERVICE_URL', 'http://localhost:3003'),
  data: config.optional('DATA_TRACKING_URL', 'http://localhost:3004'),
  billing: config.optional('BILLING_SERVICE_URL', 'http://localhost:3005'),
  devices: config.optional('DEVICE_SERVICE_URL', 'http://localhost:3006'),
  analytics: config.optional('ANALYTICS_SERVICE_URL', 'http://localhost:3007'),
  notifications: config.optional('NOTIFICATION_SERVICE_URL', 'http://localhost:3008'),
};

function buildGateway() {
  const app = express();
  app.disable('x-powered-by');
  app.set('trust proxy', config.int('TRUST_PROXY_HOPS', 1));
  app.use(helmet());

  // Many routers sit behind the same mobile-carrier NAT IP, so limit devices by their ID
  // rather than by IP, otherwise one busy taxi rank would lock out every router.
  const keyGenerator = (req) => (req.headers['x-device-id'] ? `dev:${req.headers['x-device-id']}` : `ip:${req.ip}`);
  app.use('/api', rateLimit({
    windowMs: 60_000, limit: config.int('RATE_LIMIT_PER_MIN', 300),
    standardHeaders: 'draft-7', legacyHeaders: false, keyGenerator,
  }));
  app.use('/api/auth/otp', rateLimit({
    windowMs: 60_000, limit: config.int('OTP_RATE_LIMIT_PER_MIN', 10),
    standardHeaders: 'draft-7', legacyHeaders: false, keyGenerator,
  }));

  // Internal endpoints must only be reachable service-to-service.
  app.use((req, res, next) => {
    if (/\/internal(\/|$)/i.test(decodeURIComponent(req.path))) {
      return res.status(404).json({ error: 'not_found', message: 'Route not found' });
    }
    return next();
  });

  app.get('/health', async (_req, res) => {
    const results = await Promise.all(Object.entries(ROUTES).map(async ([name, url]) => {
      try {
        const r = await fetch(`${url}/health`, { signal: AbortSignal.timeout(2000) });
        return [name, r.ok ? 'ok' : `status ${r.status}`];
      } catch {
        return [name, 'unreachable'];
      }
    }));
    const services = Object.fromEntries(results);
    const healthy = Object.values(services).every((s) => s === 'ok');
    res.status(healthy ? 200 : 503).json({ status: healthy ? 'ok' : 'degraded', services });
  });

  const proxies = {};
  for (const [name, target] of Object.entries(ROUTES)) {
    proxies[name] = createProxyMiddleware({
      target,
      changeOrigin: true,
      ws: name === 'geo',
      proxyTimeout: 15_000,
      on: {
        error: (err, _req, res) => {
          log.warn({ err: err.message, service: name }, 'upstream error');
          // res is a socket for failed WebSocket upgrades.
          if (res && typeof res.status === 'function' && !res.headersSent) {
            res.status(502).json({ error: 'bad_gateway', message: `${name} service unavailable` });
          } else if (res && typeof res.destroy === 'function') {
            res.destroy();
          }
        },
      },
    });
    app.use(`/api/${name}`, proxies[name]);
  }

  app.use((_req, res) => res.status(404).json({ error: 'not_found', message: 'Route not found' }));
  return { app, proxies };
}

module.exports = { buildGateway, ROUTES };

if (require.main === module) {
  const { app, proxies } = buildGateway();
  const server = app.listen(config.port, () => log.info({ port: config.port }, 'api-gateway listening'));
  // WebSocket: ws://host:3000/api/geo/ws  ->  geo-service /ws
  server.on('upgrade', (req, socket, head) => {
    if (req.url.startsWith('/api/geo/')) {
      req.url = req.url.slice('/api/geo'.length);
      proxies.geo.upgrade(req, socket, head);
    } else {
      socket.destroy();
    }
  });
  const shutdown = () => server.close(() => process.exit(0));
  process.once('SIGTERM', shutdown);
  process.once('SIGINT', shutdown);
}
