'use strict';

// Device service: router registration, heartbeats and remote commands.
// Routers can receive commands over MQTT (if MQTT_URL is set) or by polling GET /commands.

const crypto = require('node:crypto');
const config = require('../../shared/lib/config');
const db = require('../../shared/lib/db');
const { createService } = require('../../shared/lib/service');
const { Joi, validate } = require('../../shared/lib/validate');
const { requireAdmin, requireUser, requireDevice, sha256 } = require('../../shared/lib/auth');
const { asyncHandler, notFound, conflict } = require('../../shared/lib/errors');
const { connectMqtt } = require('./mqtt');

const svc = createService('device-service');
const { app, log } = svc;
const mqtt = connectMqtt(config.mqttUrl, log);
svc.onShutdown(() => mqtt.close());

const uuid = Joi.string().guid({ version: 'uuidv4' });

// Admin registers a router. The device key is returned ONCE; only its hash is stored.
app.post(
  '/routers',
  requireAdmin(),
  validate(Joi.object({
    serial: Joi.string().trim().pattern(/^[A-Za-z0-9_-]{4,64}$/).required(),
    vehicleReg: Joi.string().trim().max(16),
    vehicleType: Joi.string().valid('taxi', 'bus', 'train').default('taxi'),
    routeId: uuid,
  })),
  asyncHandler(async (req, res) => {
    const { serial, vehicleReg, vehicleType, routeId } = req.body;
    const deviceKey = crypto.randomBytes(32).toString('base64url');
    try {
      const { rows } = await db.query(
        `INSERT INTO routers (serial, api_key_hash, vehicle_reg, vehicle_type, route_id)
         VALUES ($1, $2, $3, $4, $5) RETURNING id, serial, vehicle_reg, vehicle_type, route_id, status`,
        [serial, sha256(deviceKey), vehicleReg || null, vehicleType, routeId || null],
      );
      res.status(201).json({ router: rows[0], deviceKey, note: 'Store deviceKey on the router now. It cannot be retrieved again.' });
    } catch (err) {
      if (err.code === '23505') throw conflict('A router with this serial already exists');
      if (err.code === '23503') throw notFound('Route not found');
      throw err;
    }
  }),
);

app.get(
  '/routers',
  requireUser('admin', 'operator'),
  asyncHandler(async (_req, res) => {
    const { rows } = await db.query(
      `SELECT id, serial, vehicle_reg, vehicle_type, route_id, firmware_version, status,
              last_seen_at, last_lat, last_lng, wifi_available, connected_users,
              (last_seen_at > now() - interval '5 minutes') AS online
       FROM routers ORDER BY serial`,
    );
    res.json({ routers: rows });
  }),
);

app.patch(
  '/routers/:id',
  requireAdmin(),
  validate(Joi.object({ id: uuid.required() }), 'params'),
  validate(Joi.object({
    status: Joi.string().valid('active', 'maintenance', 'disabled'),
    vehicleReg: Joi.string().trim().max(16),
    routeId: uuid.allow(null),
  }).min(1)),
  asyncHandler(async (req, res) => {
    const { status, vehicleReg, routeId } = req.body;
    const { rows } = await db.query(
      `UPDATE routers SET
         status = COALESCE($2, status),
         vehicle_reg = COALESCE($3, vehicle_reg),
         route_id = CASE WHEN $4::boolean THEN $5::uuid ELSE route_id END
       WHERE id = $1 RETURNING id, serial, status, vehicle_reg, route_id`,
      [req.params.id, status ?? null, vehicleReg ?? null, routeId !== undefined, routeId ?? null],
    );
    if (!rows[0]) throw notFound('Router not found');
    res.json(rows[0]);
  }),
);

// Router -> backend health report (every ~60s).
app.post(
  '/heartbeat',
  requireDevice(),
  validate(Joi.object({
    firmwareVersion: Joi.string().max(32),
    cpuPct: Joi.number().min(0).max(100),
    memPct: Joi.number().min(0).max(100),
    storagePct: Joi.number().min(0).max(100),
    signalDbm: Joi.number().integer().min(-150).max(0),
    connectedUsers: Joi.number().integer().min(0).max(500).default(0),
    wifiAvailable: Joi.boolean().default(true),
  })),
  asyncHandler(async (req, res) => {
    const b = req.body;
    await db.withTransaction(async (client) => {
      await client.query(
        `INSERT INTO router_heartbeats (router_id, cpu_pct, mem_pct, storage_pct, signal_dbm, connected_users)
         VALUES ($1, $2, $3, $4, $5, $6)`,
        [req.router.id, b.cpuPct ?? null, b.memPct ?? null, b.storagePct ?? null, b.signalDbm ?? null, b.connectedUsers],
      );
      await client.query(
        `UPDATE routers SET last_seen_at = now(), connected_users = $2, wifi_available = $3,
                firmware_version = COALESCE($4, firmware_version)
         WHERE id = $1`,
        [req.router.id, b.connectedUsers, b.wifiAvailable, b.firmwareVersion ?? null],
      );
    });
    const { rows } = await db.query(
      `SELECT count(*)::int AS n FROM device_commands WHERE router_id = $1 AND status IN ('pending', 'sent')`,
      [req.router.id],
    );
    res.json({ ok: true, pendingCommands: rows[0].n });
  }),
);

// Admin queues a command for a router.
app.post(
  '/routers/:id/commands',
  requireAdmin(),
  validate(Joi.object({ id: uuid.required() }), 'params'),
  validate(Joi.object({
    command: Joi.string().valid('reboot', 'sync_ads', 'update_firmware', 'refresh_config').required(),
    payload: Joi.object().default({}),
  })),
  asyncHandler(async (req, res) => {
    const { rows: routers } = await db.query('SELECT serial FROM routers WHERE id = $1', [req.params.id]);
    if (!routers[0]) throw notFound('Router not found');
    const { rows } = await db.query(
      `INSERT INTO device_commands (router_id, command, payload) VALUES ($1, $2, $3)
       RETURNING id, command, payload, status, created_at`,
      [req.params.id, req.body.command, req.body.payload],
    );
    const cmd = rows[0];
    if (mqtt.publish(`routers/${routers[0].serial}/commands`, cmd)) {
      await db.query(`UPDATE device_commands SET status = 'sent' WHERE id = $1`, [cmd.id]);
      cmd.status = 'sent';
    }
    res.status(201).json(cmd);
  }),
);

// Router polls for commands (fallback when MQTT is unavailable).
app.get(
  '/commands',
  requireDevice(),
  asyncHandler(async (req, res) => {
    const { rows } = await db.query(
      `UPDATE device_commands SET status = 'sent'
       WHERE router_id = $1 AND status IN ('pending', 'sent')
       RETURNING id, command, payload, created_at`,
      [req.router.id],
    );
    res.json({ commands: rows });
  }),
);

app.post(
  '/commands/:id/ack',
  requireDevice(),
  validate(Joi.object({ id: uuid.required() }), 'params'),
  validate(Joi.object({ success: Joi.boolean().default(true) })),
  asyncHandler(async (req, res) => {
    // Scoped to router_id so one router can't ack another router's commands.
    const { rowCount } = await db.query(
      `UPDATE device_commands SET status = $3, acked_at = now()
       WHERE id = $1 AND router_id = $2 AND status IN ('pending', 'sent')`,
      [req.params.id, req.router.id, req.body.success ? 'acked' : 'failed'],
    );
    if (!rowCount) throw notFound('Command not found');
    res.json({ ok: true });
  }),
);

module.exports = svc;
if (require.main === module) svc.start();
