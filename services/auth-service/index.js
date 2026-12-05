'use strict';

// Auth service: phone number + one-time PIN login, issues JWTs.

const crypto = require('node:crypto');
const config = require('../../shared/lib/config');
const db = require('../../shared/lib/db');
const { getRedis } = require('../../shared/lib/redis');
const { createService } = require('../../shared/lib/service');
const { Joi, validate, saPhone } = require('../../shared/lib/validate');
const { signUserToken, requireUser, sha256, safeEqual } = require('../../shared/lib/auth');
const { asyncHandler, badRequest, tooMany, notFound } = require('../../shared/lib/errors');
const { callInternal } = require('../../shared/lib/internal-client');

const OTP_TTL_SEC = config.int('OTP_TTL_SEC', 300);
const OTP_MAX_REQUESTS = config.int('OTP_MAX_REQUESTS', 3);       // per phone per window
const OTP_REQUEST_WINDOW_SEC = config.int('OTP_REQUEST_WINDOW_SEC', 900);
const OTP_MAX_ATTEMPTS = config.int('OTP_MAX_ATTEMPTS', 5);       // wrong guesses before the OTP is burned
// Only for local development: return the OTP in the response so you can log in without SMS.
const EXPOSE_DEV_OTP = !config.isProd && config.optional('EXPOSE_DEV_OTP', 'false') === 'true';
const ADMIN_PHONES = new Set(
  config.optional('ADMIN_PHONES', '').split(',').map((p) => p.trim()).filter(Boolean),
);
const NOTIFICATION_URL = config.optional('NOTIFICATION_SERVICE_URL', '');

const svc = createService('auth-service');
const { app, log } = svc;

function generateOtp() {
  // crypto.randomInt is uniform; Math.random() is not suitable for secrets.
  return String(crypto.randomInt(0, 1_000_000)).padStart(6, '0');
}

app.post(
  '/otp/request',
  validate(Joi.object({ phone: saPhone.required() })),
  asyncHandler(async (req, res) => {
    const { phone } = req.body;
    const redis = getRedis();

    const rateKey = `otp:req:${phone}`;
    const count = await redis.incr(rateKey);
    if (count === 1) await redis.expire(rateKey, OTP_REQUEST_WINDOW_SEC);
    if (count > OTP_MAX_REQUESTS) throw tooMany('Too many OTP requests. Try again later.');

    const otp = generateOtp();
    // Store only a hash; attempts counter lives alongside it and expires with it.
    await redis
      .multi()
      .hset(`otp:${phone}`, { hash: sha256(`${phone}:${otp}`), attempts: 0 })
      .expire(`otp:${phone}`, OTP_TTL_SEC)
      .exec();

    await callInternal(NOTIFICATION_URL, '/internal/sms', {
      phone,
      message: `Your TaxiWiFi code is ${otp}. It expires in ${Math.round(OTP_TTL_SEC / 60)} minutes.`,
    }, log);

    const body = { sent: true, expiresInSec: OTP_TTL_SEC };
    if (EXPOSE_DEV_OTP) body.devOtp = otp;
    res.status(202).json(body);
  }),
);

app.post(
  '/otp/verify',
  validate(Joi.object({ phone: saPhone.required(), otp: Joi.string().pattern(/^\d{6}$/).required() })),
  asyncHandler(async (req, res) => {
    const { phone, otp } = req.body;
    const redis = getRedis();
    const key = `otp:${phone}`;

    const stored = await redis.hgetall(key);
    if (!stored || !stored.hash) throw badRequest('OTP expired or not requested', 'otp_invalid');

    const attempts = await redis.hincrby(key, 'attempts', 1);
    if (attempts > OTP_MAX_ATTEMPTS) {
      await redis.del(key);
      throw tooMany('Too many wrong attempts. Request a new OTP.');
    }
    if (!safeEqual(stored.hash, sha256(`${phone}:${otp}`))) {
      throw badRequest('Incorrect OTP', 'otp_invalid');
    }
    await redis.del(key); // one-time use

    const role = ADMIN_PHONES.has(phone) ? 'admin' : 'commuter';
    const { rows } = await db.query(
      `INSERT INTO users (phone, role, last_login_at) VALUES ($1, $2, now())
       ON CONFLICT (phone) DO UPDATE
         SET last_login_at = now(),
             role = CASE WHEN $2 = 'admin' THEN 'admin' ELSE users.role END
       RETURNING id, phone, role, status`,
      [phone, role],
    );
    const user = rows[0];
    if (user.status === 'blocked') throw badRequest('Account blocked', 'account_blocked');

    res.json({ token: signUserToken(user), user: { id: user.id, phone: user.phone, role: user.role } });
  }),
);

app.get(
  '/me',
  requireUser(),
  asyncHandler(async (req, res) => {
    const { rows } = await db.query(
      'SELECT id, phone, role, status, created_at FROM users WHERE id = $1',
      [req.user.id],
    );
    if (!rows[0]) throw notFound('User not found');
    res.json(rows[0]);
  }),
);

module.exports = svc;
if (require.main === module) svc.start();
