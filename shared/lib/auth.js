'use strict';

const crypto = require('node:crypto');
const jwt = require('jsonwebtoken');
const config = require('./config');
const db = require('./db');
const { unauthorized, forbidden } = require('./errors');

function signUserToken(user) {
  return jwt.sign({ sub: user.id, role: user.role }, config.jwt.secret, {
    expiresIn: config.jwt.expiry,
    algorithm: 'HS256',
  });
}

/** Require a valid user JWT. Optionally restrict to certain roles. */
function requireUser(...roles) {
  return (req, _res, next) => {
    const header = req.headers.authorization || '';
    const [scheme, token] = header.split(' ');
    if (scheme !== 'Bearer' || !token) return next(unauthorized());
    try {
      const payload = jwt.verify(token, config.jwt.secret, { algorithms: ['HS256'] });
      req.user = { id: payload.sub, role: payload.role };
    } catch {
      return next(unauthorized('Invalid or expired token', 'invalid_token'));
    }
    if (roles.length && !roles.includes(req.user.role)) return next(forbidden());
    return next();
  };
}

const requireAdmin = () => requireUser('admin');

function sha256(value) {
  return crypto.createHash('sha256').update(value).digest('hex');
}

function safeEqual(a, b) {
  const ba = Buffer.from(String(a));
  const bb = Buffer.from(String(b));
  return ba.length === bb.length && crypto.timingSafeEqual(ba, bb);
}

/**
 * Routers authenticate with their serial in X-Device-Id and a secret key in
 * X-Device-Key. Only the SHA-256 of the key is stored.
 */
function requireDevice() {
  return async (req, _res, next) => {
    const deviceId = req.headers['x-device-id'];
    const key = req.headers['x-device-key'];
    if (!deviceId || !key) return next(unauthorized('Device credentials required', 'device_auth'));
    try {
      const { rows } = await db.query(
        'SELECT id, serial, api_key_hash, status FROM routers WHERE serial = $1',
        [deviceId],
      );
      const router = rows[0];
      if (!router || !safeEqual(router.api_key_hash, sha256(key))) {
        return next(unauthorized('Invalid device credentials', 'device_auth'));
      }
      if (router.status === 'disabled') return next(forbidden('Router disabled'));
      req.router = { id: router.id, serial: router.serial };
      return next();
    } catch (err) {
      return next(err);
    }
  };
}

/** Service-to-service calls carry a shared token that is never exposed via the gateway. */
function requireInternal() {
  return (req, _res, next) => {
    const token = req.headers['x-internal-token'];
    if (!token || !safeEqual(token, config.internalToken)) return next(forbidden('Internal only'));
    return next();
  };
}

module.exports = { signUserToken, requireUser, requireAdmin, requireDevice, requireInternal, sha256, safeEqual };
