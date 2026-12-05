'use strict';

// Geo service: ingests GPS points from routers and serves live vehicle positions
// to the commuter app over REST and WebSocket (/ws on the same port).

const db = require('../../shared/lib/db');
const { getRedis } = require('../../shared/lib/redis');
const { createService } = require('../../shared/lib/service');
const { Joi, validate } = require('../../shared/lib/validate');
const { requireDevice } = require('../../shared/lib/auth');
const { asyncHandler } = require('../../shared/lib/errors');
const { attachWebSocket, UPDATES_CHANNEL } = require('./ws');

const LIVE_KEY = 'vehicles:live';
const STALE_AFTER_SEC = 300; // vehicles silent for 5 minutes are not shown

const svc = createService('geo-service');
const { app } = svc;

const point = Joi.object({
  lat: Joi.number().min(-90).max(90).required(),
  lng: Joi.number().min(-180).max(180).required(),
  speedKmh: Joi.number().min(0).max(250),
  heading: Joi.number().min(0).max(360),
  recordedAt: Joi.date().iso().max(Joi.ref('$now')).required(),
});

// Routers send batches so points buffered while offline are not lost.
app.post(
  '/locations',
  requireDevice(),
  (req, _res, next) => {
    const schema = Joi.object({ points: Joi.array().items(point).min(1).max(500).required() });
    // Allow up to 2 minutes of router clock drift into the future.
    const { error, value } = schema.validate(req.body, {
      context: { now: new Date(Date.now() + 120_000) }, abortEarly: false, stripUnknown: true,
    });
    if (error) return next(Object.assign(new Error(error.message), { status: 400, code: 'validation_error' }));
    req.body = value;
    return next();
  },
  asyncHandler(async (req, res) => {
    const points = [...req.body.points].sort((a, b) => a.recordedAt - b.recordedAt);
    const routerId = req.router.id;

    // One multi-row insert instead of N round trips.
    const values = [];
    const params = [];
    points.forEach((p, i) => {
      const o = i * 6;
      values.push(`($${o + 1}, $${o + 2}, $${o + 3}, $${o + 4}, $${o + 5}, $${o + 6})`);
      params.push(routerId, p.lat, p.lng, p.speedKmh ?? null, p.heading ?? null, p.recordedAt);
    });
    await db.query(
      `INSERT INTO router_locations (router_id, lat, lng, speed_kmh, heading, recorded_at) VALUES ${values.join(',')}`,
      params,
    );

    const latest = points[points.length - 1];
    // Only move the live marker forward in time (old buffered points must not overwrite newer ones).
    const { rows } = await db.query(
      `UPDATE routers SET last_lat = $2, last_lng = $3, last_seen_at = GREATEST(COALESCE(last_seen_at, $4), now())
       WHERE id = $1
       RETURNING id, vehicle_type, vehicle_reg, wifi_available, connected_users`,
      [routerId, latest.lat, latest.lng, latest.recordedAt],
    );
    const vehicle = rows[0];

    const redis = getRedis();
    await redis.geoadd(LIVE_KEY, latest.lng, latest.lat, routerId);
    await redis.publish(UPDATES_CHANNEL, JSON.stringify({
      id: routerId,
      lat: latest.lat,
      lng: latest.lng,
      speedKmh: latest.speedKmh ?? null,
      heading: latest.heading ?? null,
      vehicleType: vehicle.vehicle_type,
      vehicleReg: vehicle.vehicle_reg,
      wifiAvailable: vehicle.wifi_available,
      connectedUsers: vehicle.connected_users,
      at: latest.recordedAt,
    }));

    res.status(202).json({ accepted: points.length });
  }),
);

async function findNearby(lat, lng, radiusKm, limit) {
  const hits = await getRedis().geosearch(
    LIVE_KEY, 'FROMLONLAT', lng, lat, 'BYRADIUS', radiusKm, 'km', 'ASC', 'COUNT', limit, 'WITHDIST',
  );
  if (!hits.length) return [];
  const distances = new Map(hits.map(([id, dist]) => [id, Number(dist)]));
  const { rows } = await db.query(
    `SELECT r.id, r.vehicle_type, r.vehicle_reg, r.last_lat AS lat, r.last_lng AS lng,
            r.wifi_available, r.connected_users, r.last_seen_at, rt.name AS route_name
     FROM routers r LEFT JOIN routes rt ON rt.id = r.route_id
     WHERE r.id = ANY($1::uuid[]) AND r.status = 'active'
       AND r.last_seen_at > now() - make_interval(secs => $2)`,
    [[...distances.keys()], STALE_AFTER_SEC],
  );
  return rows
    .map((r) => ({ ...r, distance_km: Math.round(distances.get(r.id) * 100) / 100 }))
    .sort((a, b) => a.distance_km - b.distance_km);
}

// Public: no personal data is returned, only vehicle positions.
app.get(
  '/vehicles/nearby',
  validate(Joi.object({
    lat: Joi.number().min(-90).max(90).required(),
    lng: Joi.number().min(-180).max(180).required(),
    radiusKm: Joi.number().min(0.1).max(20).default(3),
    limit: Joi.number().integer().min(1).max(100).default(50),
  }), 'query'),
  asyncHandler(async (req, res) => {
    const { lat, lng, radiusKm, limit } = req.query;
    res.json({ vehicles: await findNearby(lat, lng, radiusKm, limit) });
  }),
);

app.get(
  '/vehicles/:id/track',
  validate(Joi.object({ id: Joi.string().guid().required() }), 'params'),
  validate(Joi.object({ minutes: Joi.number().integer().min(1).max(120).default(30) }), 'query'),
  asyncHandler(async (req, res) => {
    const { rows } = await db.query(
      `SELECT lat, lng, speed_kmh, heading, recorded_at FROM router_locations
       WHERE router_id = $1 AND recorded_at > now() - make_interval(mins => $2)
       ORDER BY recorded_at`,
      [req.params.id, req.query.minutes],
    );
    res.json({ points: rows });
  }),
);

module.exports = svc;
if (require.main === module) {
  const server = svc.start();
  attachWebSocket(server, svc.log, svc.onShutdown);
}
