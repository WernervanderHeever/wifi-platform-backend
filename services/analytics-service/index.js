'use strict';

// Analytics: read-only reporting for admins, operators and advertisers.

const db = require('../../shared/lib/db');
const { createService } = require('../../shared/lib/service');
const { Joi, validate } = require('../../shared/lib/validate');
const { requireUser } = require('../../shared/lib/auth');
const { asyncHandler, notFound, forbidden } = require('../../shared/lib/errors');

const svc = createService('analytics-service', { usesRedis: false });
const { app } = svc;

const daysQuery = validate(Joi.object({ days: Joi.number().integer().min(1).max(90).default(7) }), 'query');

app.get(
  '/summary',
  requireUser('admin', 'operator'),
  daysQuery,
  asyncHandler(async (req, res) => {
    const days = req.query.days;
    const [views, sessions, routers] = await Promise.all([
      db.query(
        `SELECT count(*) FILTER (WHERE status = 'completed')::int AS completed,
                count(*)::int AS started,
                COALESCE(sum(charged_cents), 0)::bigint AS revenue_cents
         FROM ad_views WHERE started_at > now() - make_interval(days => $1)`, [days]),
      db.query(
        `SELECT count(*)::int AS sessions, count(DISTINCT device_mac)::int AS unique_devices,
                COALESCE(sum(bytes_up + bytes_down), 0)::bigint AS bytes_used
         FROM wifi_sessions WHERE started_at > now() - make_interval(days => $1)`, [days]),
      db.query(
        `SELECT count(*)::int AS total,
                count(*) FILTER (WHERE last_seen_at > now() - interval '5 minutes')::int AS online
         FROM routers WHERE status <> 'disabled'`),
    ]);
    const v = views.rows[0];
    res.json({
      periodDays: days,
      adViews: { started: v.started, completed: v.completed,
        completionRate: v.started ? Math.round((v.completed / v.started) * 1000) / 10 : 0 },
      revenueCents: Number(v.revenue_cents),
      wifi: { ...sessions.rows[0], bytes_used: Number(sessions.rows[0].bytes_used) },
      routers: routers.rows[0],
    });
  }),
);

app.get(
  '/campaigns/:id',
  requireUser('admin', 'advertiser'),
  validate(Joi.object({ id: Joi.string().guid().required() }), 'params'),
  daysQuery,
  asyncHandler(async (req, res) => {
    const { rows: camp } = await db.query('SELECT * FROM campaigns WHERE id = $1', [req.params.id]);
    if (!camp[0]) throw notFound('Campaign not found');
    if (req.user.role !== 'admin' && camp[0].advertiser_id !== req.user.id) throw forbidden();
    const { rows } = await db.query(
      `SELECT date_trunc('day', v.started_at) AS day,
              count(*) FILTER (WHERE v.status = 'completed')::int AS completed_views,
              count(*)::int AS started_views,
              COALESCE(sum(v.charged_cents), 0)::bigint AS spent_cents
       FROM ad_views v JOIN ads a ON a.id = v.ad_id
       WHERE a.campaign_id = $1 AND v.started_at > now() - make_interval(days => $2)
       GROUP BY 1 ORDER BY 1`,
      [req.params.id, req.query.days],
    );
    res.json({
      campaign: { id: camp[0].id, name: camp[0].name, budgetCents: Number(camp[0].budget_cents),
        spentCents: Number(camp[0].spent_cents), status: camp[0].status },
      daily: rows.map((r) => ({ ...r, spent_cents: Number(r.spent_cents) })),
    });
  }),
);

module.exports = svc;
if (require.main === module) svc.start();
