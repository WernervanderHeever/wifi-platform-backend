'use strict';

// Notifications: SMS (OTP codes) and push. Providers are pluggable; with none configured
// in development, messages are recorded as 'skipped' so the rest of the system still works.

const config = require('../../shared/lib/config');
const db = require('../../shared/lib/db');
const { createService } = require('../../shared/lib/service');
const { Joi, validate, saPhone } = require('../../shared/lib/validate');
const { requireUser, requireInternal } = require('../../shared/lib/auth');
const { asyncHandler } = require('../../shared/lib/errors');

// Generic HTTP SMS gateway (e.g. SMSPortal, Clickatell, Infobip). Adapt sendSms() to your provider.
const SMS_API_URL = config.optional('SMS_API_URL', '');
const SMS_API_KEY = config.optional('SMS_API_KEY', '');

const svc = createService('notification-service', { usesRedis: false });
const { app, log } = svc;

async function sendSms(phone, message) {
  if (!SMS_API_URL) return { status: 'skipped', error: 'no SMS provider configured' };
  const res = await fetch(SMS_API_URL, {
    method: 'POST',
    headers: { authorization: `Bearer ${SMS_API_KEY}`, 'content-type': 'application/json' },
    body: JSON.stringify({ to: phone, content: message }),
    signal: AbortSignal.timeout(10_000),
  });
  return res.ok ? { status: 'sent' } : { status: 'failed', error: `provider returned ${res.status}` };
}

// Internal only: called by auth-service to deliver OTPs. Not reachable through the gateway.
app.post(
  '/internal/sms',
  requireInternal(),
  validate(Joi.object({ phone: saPhone.required(), message: Joi.string().max(320).required() })),
  asyncHandler(async (req, res) => {
    let result;
    try {
      result = await sendSms(req.body.phone, req.body.message);
    } catch (err) {
      result = { status: 'failed', error: err.message };
    }
    // The message body contains the OTP, so it's never stored or logged.
    await db.query(
      `INSERT INTO notifications (channel, body, status, error, sent_at)
       VALUES ('sms', '[redacted]', $1::varchar, $2, CASE WHEN $1::varchar = 'sent' THEN now() END)`,
      [result.status, result.error ?? null],
    );
    if (result.status === 'failed') log.warn({ error: result.error }, 'SMS send failed');
    res.status(result.status === 'failed' ? 502 : 200).json({ status: result.status });
  }),
);

app.post(
  '/internal/push',
  requireInternal(),
  validate(Joi.object({
    userId: Joi.string().guid().required(),
    title: Joi.string().max(128).required(),
    body: Joi.string().max(1000).required(),
  })),
  asyncHandler(async (req, res) => {
    const { userId, title, body } = req.body;
    const { rows: tokens } = await db.query('SELECT token, platform FROM push_tokens WHERE user_id = $1', [userId]);
    // FCM delivery would go here (firebase-admin). Recorded as skipped until configured.
    const status = tokens.length ? 'queued' : 'skipped';
    const { rows } = await db.query(
      `INSERT INTO notifications (user_id, channel, title, body, status) VALUES ($1, 'push', $2, $3, $4) RETURNING id`,
      [userId, title, body, status],
    );
    res.status(202).json({ id: rows[0].id, status, devices: tokens.length });
  }),
);

app.post(
  '/push-tokens',
  requireUser(),
  validate(Joi.object({
    token: Joi.string().max(4096).required(),
    platform: Joi.string().valid('android', 'ios', 'web').required(),
  })),
  asyncHandler(async (req, res) => {
    await db.query(
      `INSERT INTO push_tokens (user_id, token, platform) VALUES ($1, $2, $3)
       ON CONFLICT (user_id, token) DO NOTHING`,
      [req.user.id, req.body.token, req.body.platform],
    );
    res.status(204).end();
  }),
);

module.exports = svc;
if (require.main === module) svc.start();
