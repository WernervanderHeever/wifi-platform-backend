'use strict';

// Data tracking: routers report per-session byte counters; the service enforces quotas
// and tells the router which devices must be cut off.

const config = require('../../shared/lib/config');
const db = require('../../shared/lib/db');
const { createService } = require('../../shared/lib/service');
const { Joi, validate } = require('../../shared/lib/validate');
const { requireDevice, requireUser } = require('../../shared/lib/auth');
const { asyncHandler } = require('../../shared/lib/errors');

const EXPIRY_SWEEP_MS = config.int('SESSION_SWEEP_INTERVAL_MS', 60_000);

const svc = createService('data-tracking-service');
const { app, log } = svc;

/**
 * Counters are CUMULATIVE totals for the session (not deltas), so a report that is
 * retried after a network failure can't double-count. GREATEST() ignores stale reports.
 */
app.post(
  '/usage',
  requireDevice(),
  validate(Joi.object({
    reports: Joi.array().items(Joi.object({
      sessionId: Joi.string().guid().required(),
      bytesUp: Joi.number().integer().min(0).required(),
      bytesDown: Joi.number().integer().min(0).required(),
    })).min(1).max(200).required(),
  })),
  asyncHandler(async (req, res) => {
    const results = [];
    for (const r of req.body.reports) {
      // router_id in the WHERE: a router can only report on its own sessions.
      const { rows } = await db.query(
        `UPDATE wifi_sessions SET
           bytes_up = GREATEST(bytes_up, $3),
           bytes_down = GREATEST(bytes_down, $4),
           status = CASE
             WHEN status <> 'active' THEN status
             WHEN GREATEST(bytes_up, $3) + GREATEST(bytes_down, $4) >= quota_bytes THEN 'exhausted'
             WHEN expires_at <= now() THEN 'expired'
             ELSE 'active' END,
           ended_at = CASE
             WHEN status = 'active' AND (GREATEST(bytes_up, $3) + GREATEST(bytes_down, $4) >= quota_bytes
                                         OR expires_at <= now()) THEN now()
             ELSE ended_at END
         WHERE id = $1 AND router_id = $2
         RETURNING id, device_mac, status, quota_bytes, bytes_up + bytes_down AS used_bytes`,
        [r.sessionId, req.router.id, r.bytesUp, r.bytesDown],
      );
      const s = rows[0];
      results.push(s
        ? { sessionId: s.id, deviceMac: s.device_mac, allow: s.status === 'active',
            status: s.status, remainingBytes: Math.max(0, Number(s.quota_bytes) - Number(s.used_bytes)) }
        : { sessionId: r.sessionId, allow: false, status: 'unknown' });
    }
    res.json({ results });
  }),
);

// The router syncs its firewall allow-list from this.
app.get(
  '/sessions/active',
  requireDevice(),
  asyncHandler(async (req, res) => {
    const { rows } = await db.query(
      `SELECT id, device_mac, quota_bytes, bytes_up + bytes_down AS used_bytes, expires_at
       FROM wifi_sessions WHERE router_id = $1 AND status = 'active' AND expires_at > now()`,
      [req.router.id],
    );
    res.json({ sessions: rows });
  }),
);

app.get(
  '/me/sessions',
  requireUser(),
  asyncHandler(async (req, res) => {
    const { rows } = await db.query(
      `SELECT id, router_id, status, quota_bytes, bytes_up, bytes_down, started_at, expires_at, ended_at
       FROM wifi_sessions WHERE user_id = $1 ORDER BY started_at DESC LIMIT 50`,
      [req.user.id],
    );
    res.json({ sessions: rows });
  }),
);

async function expireSessions() {
  const { rowCount } = await db.query(
    `UPDATE wifi_sessions SET status = 'expired', ended_at = now()
     WHERE status = 'active' AND expires_at <= now()`,
  );
  if (rowCount) log.info({ count: rowCount }, 'expired sessions');
}

module.exports = svc;
module.exports.expireSessions = expireSessions;
if (require.main === module) {
  svc.start();
  const timer = setInterval(() => expireSessions().catch((err) => log.error({ err }, 'expiry sweep failed')), EXPIRY_SWEEP_MS);
  svc.onShutdown(async () => clearInterval(timer));
}
