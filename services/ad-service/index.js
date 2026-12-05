'use strict';

// Ad service: campaigns, ad selection for routers, and view verification.
//
// Anti-bypass: the backend records when a view STARTS and refuses to mark it complete
// until the ad's full duration has actually elapsed on the server clock. Only a completed
// view creates a WiFi session, so skipping the ad on the phone gets you nothing.

const config = require('../../shared/lib/config');
const db = require('../../shared/lib/db');
const { createService } = require('../../shared/lib/service');
const { Joi, validate } = require('../../shared/lib/validate');
const { requireUser, requireDevice } = require('../../shared/lib/auth');
const { asyncHandler, badRequest, notFound, conflict, forbidden } = require('../../shared/lib/errors');

const SESSION_QUOTA_MB = config.int('FREE_SESSION_QUOTA_MB', 50);
const SESSION_MINUTES = config.int('FREE_SESSION_MINUTES', 30);
const COMPLETE_TOLERANCE_SEC = 1;   // network latency allowance
const VIEW_EXPIRY_MIN = 10;         // an unfinished view older than this can't be completed
const REPEAT_WINDOW_MIN = 60;       // avoid showing the same ad to the same device within an hour

const svc = createService('ad-service');
const { app } = svc;

const uuid = Joi.string().guid();
const mac = Joi.string().trim().lowercase().pattern(/^([0-9a-f]{2}:){5}[0-9a-f]{2}$/)
  .messages({ 'string.pattern.base': 'deviceMac must look like aa:bb:cc:dd:ee:ff' });

// ---------------------------------------------------------------- campaign management

app.post(
  '/campaigns',
  requireUser('admin', 'advertiser'),
  validate(Joi.object({
    name: Joi.string().trim().min(2).max(128).required(),
    budgetCents: Joi.number().integer().min(100).required(),
    cpvCents: Joi.number().integer().min(1).required(),
    startsAt: Joi.date().iso(),
    endsAt: Joi.date().iso().greater(Joi.ref('startsAt', { adjust: (v) => v || new Date() })),
  })),
  asyncHandler(async (req, res) => {
    const b = req.body;
    const { rows } = await db.query(
      `INSERT INTO campaigns (advertiser_id, name, budget_cents, cpv_cents, starts_at, ends_at)
       VALUES ($1, $2, $3, $4, COALESCE($5, now()), $6) RETURNING *`,
      [req.user.id, b.name, b.budgetCents, b.cpvCents, b.startsAt ?? null, b.endsAt ?? null],
    );
    res.status(201).json(rows[0]);
  }),
);

async function loadOwnedCampaign(campaignId, user) {
  const { rows } = await db.query('SELECT * FROM campaigns WHERE id = $1', [campaignId]);
  const campaign = rows[0];
  if (!campaign) throw notFound('Campaign not found');
  if (user.role !== 'admin' && campaign.advertiser_id !== user.id) throw forbidden();
  return campaign;
}

app.get(
  '/campaigns',
  requireUser('admin', 'advertiser'),
  asyncHandler(async (req, res) => {
    const { rows } = req.user.role === 'admin'
      ? await db.query('SELECT * FROM campaigns ORDER BY created_at DESC')
      : await db.query('SELECT * FROM campaigns WHERE advertiser_id = $1 ORDER BY created_at DESC', [req.user.id]);
    res.json({ campaigns: rows });
  }),
);

app.patch(
  '/campaigns/:id',
  requireUser('admin', 'advertiser'),
  validate(Joi.object({ id: uuid.required() }), 'params'),
  validate(Joi.object({ status: Joi.string().valid('active', 'paused', 'ended').required() })),
  asyncHandler(async (req, res) => {
    await loadOwnedCampaign(req.params.id, req.user);
    const { rows } = await db.query('UPDATE campaigns SET status = $2 WHERE id = $1 RETURNING *', [req.params.id, req.body.status]);
    res.json(rows[0]);
  }),
);

app.post(
  '/campaigns/:id/ads',
  requireUser('admin', 'advertiser'),
  validate(Joi.object({ id: uuid.required() }), 'params'),
  validate(Joi.object({
    title: Joi.string().trim().max(128).required(),
    mediaUrl: Joi.string().uri({ scheme: ['https', 'http'] }).required(),
    mediaSha256: Joi.string().hex().length(64),
    durationSec: Joi.number().integer().min(5).max(120).required(),
  })),
  asyncHandler(async (req, res) => {
    await loadOwnedCampaign(req.params.id, req.user);
    const b = req.body;
    const { rows } = await db.query(
      `INSERT INTO ads (campaign_id, title, media_url, media_sha256, duration_sec)
       VALUES ($1, $2, $3, $4, $5) RETURNING *`,
      [req.params.id, b.title, b.mediaUrl, b.mediaSha256 ?? null, b.durationSec],
    );
    res.status(201).json(rows[0]);
  }),
);

// ---------------------------------------------------------------- router-facing

const ELIGIBLE_ADS_SQL = `
  SELECT a.id, a.title, a.media_url, a.media_sha256, a.duration_sec, c.cpv_cents
  FROM ads a JOIN campaigns c ON c.id = a.campaign_id
  WHERE a.status = 'active' AND c.status = 'active'
    AND c.starts_at <= now() AND (c.ends_at IS NULL OR c.ends_at > now())
    AND c.spent_cents + c.cpv_cents <= c.budget_cents`;

// Everything the router should have cached on its SD card for offline playback.
app.get(
  '/manifest',
  requireDevice(),
  asyncHandler(async (_req, res) => {
    const { rows } = await db.query(`${ELIGIBLE_ADS_SQL} ORDER BY a.created_at`);
    res.json({ generatedAt: new Date().toISOString(), ads: rows });
  }),
);

// Captive portal asks for an ad and opens a view in one call.
app.post(
  '/views',
  requireDevice(),
  validate(Joi.object({ deviceMac: mac.required(), userId: uuid })),
  asyncHandler(async (req, res) => {
    const { deviceMac, userId } = req.body;
    // Prefer ads this device hasn't seen recently; weight by what the advertiser pays.
    const { rows } = await db.query(
      `WITH eligible AS (${ELIGIBLE_ADS_SQL}),
            recent AS (
              SELECT DISTINCT ad_id FROM ad_views
              WHERE router_id = $1 AND device_mac = $2
                AND started_at > now() - make_interval(mins => $3))
       SELECT e.* FROM eligible e
       ORDER BY (e.id IN (SELECT ad_id FROM recent)), -ln(random()) / e.cpv_cents
       LIMIT 1`,
      [req.router.id, deviceMac, REPEAT_WINDOW_MIN],
    );
    const ad = rows[0];
    if (!ad) throw notFound('No ads available right now', 'no_ads');

    const { rows: views } = await db.query(
      `INSERT INTO ad_views (ad_id, router_id, user_id, device_mac) VALUES ($1, $2, $3, $4)
       RETURNING id, started_at`,
      [ad.id, req.router.id, userId ?? null, deviceMac],
    );
    res.status(201).json({
      viewId: views[0].id,
      startedAt: views[0].started_at,
      ad: { id: ad.id, title: ad.title, mediaUrl: ad.media_url, mediaSha256: ad.media_sha256, durationSec: ad.duration_sec },
    });
  }),
);

// Marks a view complete, charges the advertiser and opens a WiFi session, atomically.
app.post(
  '/views/:id/complete',
  requireDevice(),
  validate(Joi.object({ id: uuid.required() }), 'params'),
  asyncHandler(async (req, res) => {
    const result = await db.withTransaction(async (client) => {
      // FOR UPDATE stops the same view being completed twice in parallel.
      const { rows } = await client.query(
        `SELECT v.*, a.duration_sec, a.campaign_id, c.cpv_cents,
                EXTRACT(EPOCH FROM (now() - v.started_at)) AS elapsed_sec
         FROM ad_views v JOIN ads a ON a.id = v.ad_id JOIN campaigns c ON c.id = a.campaign_id
         WHERE v.id = $1 AND v.router_id = $2
         FOR UPDATE OF v`,
        [req.params.id, req.router.id],
      );
      const view = rows[0];
      if (!view) throw notFound('View not found');
      if (view.status !== 'started') throw conflict(`View already ${view.status}`, 'view_closed');

      const elapsed = Number(view.elapsed_sec);
      if (elapsed > VIEW_EXPIRY_MIN * 60) {
        await client.query(`UPDATE ad_views SET status = 'rejected' WHERE id = $1`, [view.id]);
        return { rejected: 'View expired. Start a new one.' };
      }
      if (elapsed + COMPLETE_TOLERANCE_SEC < view.duration_sec) {
        // Too early: don't close the view, the user can still finish watching.
        throw badRequest(
          `Ad not finished. ${Math.ceil(view.duration_sec - elapsed)}s remaining.`,
          'ad_not_finished',
        );
      }

      // Charge only if budget remains; the WHERE makes overspending impossible under concurrency.
      const charge = await client.query(
        `UPDATE campaigns SET spent_cents = spent_cents + cpv_cents
         WHERE id = $1 AND spent_cents + cpv_cents <= budget_cents RETURNING cpv_cents`,
        [view.campaign_id],
      );
      const charged = charge.rows[0]?.cpv_cents ?? 0;

      await client.query(
        `UPDATE ad_views SET status = 'completed', completed_at = now(), watched_sec = $2, charged_cents = $3
         WHERE id = $1`,
        [view.id, Math.floor(elapsed), charged],
      );

      // Close any previous active session for this device on this router, then open a new one.
      await client.query(
        `UPDATE wifi_sessions SET status = 'ended', ended_at = now()
         WHERE router_id = $1 AND device_mac = $2 AND status = 'active'`,
        [req.router.id, view.device_mac],
      );
      const { rows: sessions } = await client.query(
        `INSERT INTO wifi_sessions (router_id, user_id, device_mac, ad_view_id, quota_bytes, expires_at)
         VALUES ($1, $2, $3, $4, $5, now() + make_interval(mins => $6))
         RETURNING id, device_mac, quota_bytes, expires_at`,
        [req.router.id, view.user_id, view.device_mac, view.id, SESSION_QUOTA_MB * 1024 * 1024, SESSION_MINUTES],
      );
      return { session: sessions[0] };
    });

    if (result.rejected) throw badRequest(result.rejected, 'view_expired');
    res.json({ granted: true, session: result.session });
  }),
);

module.exports = svc;
if (require.main === module) svc.start();
