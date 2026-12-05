'use strict';

// Central place for reading environment variables, so every service fails
// fast with a clear message instead of crashing later on an undefined value.

const isProd = process.env.NODE_ENV === 'production';

function required(name, devDefault) {
  const value = process.env[name];
  if (value !== undefined && value !== '') return value;
  if (!isProd && devDefault !== undefined) return devDefault;
  throw new Error(`Missing required environment variable: ${name}`);
}

function optional(name, fallback) {
  const value = process.env[name];
  return value === undefined || value === '' ? fallback : value;
}

function int(name, fallback) {
  const raw = optional(name, undefined);
  if (raw === undefined) return fallback;
  const parsed = Number.parseInt(raw, 10);
  if (Number.isNaN(parsed)) throw new Error(`Environment variable ${name} must be an integer, got "${raw}"`);
  return parsed;
}

const jwtSecret = required('JWT_SECRET', 'dev-only-jwt-secret-change-me');
if (isProd && jwtSecret.length < 32) {
  throw new Error('JWT_SECRET must be at least 32 characters in production');
}

module.exports = {
  isProd,
  nodeEnv: optional('NODE_ENV', 'development'),
  logLevel: optional('LOG_LEVEL', 'info'),
  port: int('PORT', 3000),
  db: {
    host: optional('DB_HOST', 'localhost'),
    port: int('DB_PORT', 5432),
    user: optional('DB_USER', 'wifi_user'),
    password: required('DB_PASSWORD', 'dev_password'),
    database: optional('DB_NAME', 'wifi_platform'),
    max: int('DB_POOL_MAX', 10),
  },
  redisUrl: optional('REDIS_URL', 'redis://localhost:6379'),
  jwt: {
    secret: jwtSecret,
    expiry: optional('JWT_EXPIRY', '24h'),
  },
  internalToken: required('INTERNAL_SERVICE_TOKEN', 'dev-internal-token'),
  mqttUrl: optional('MQTT_URL', ''),
  int,
  optional,
  required,
};
