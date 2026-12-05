'use strict';

// WebSocket live feed for the commuter app.
//   connect:   ws://host:3002/ws
//   send:      {"type":"subscribe","lat":-33.92,"lng":18.42,"radiusKm":3}
//   receive:   {"type":"vehicle","data":{...}} whenever a vehicle in range moves
//
// Updates are fanned out via Redis pub/sub so this works with several geo-service replicas.

const { WebSocketServer } = require('ws');
const Redis = require('ioredis');
const config = require('../../shared/lib/config');

const UPDATES_CHANNEL = 'geo:vehicle-updates';

function haversineKm(lat1, lng1, lat2, lng2) {
  const toRad = (d) => (d * Math.PI) / 180;
  const dLat = toRad(lat2 - lat1);
  const dLng = toRad(lng2 - lng1);
  const a = Math.sin(dLat / 2) ** 2 + Math.cos(toRad(lat1)) * Math.cos(toRad(lat2)) * Math.sin(dLng / 2) ** 2;
  return 6371 * 2 * Math.asin(Math.sqrt(a));
}

function attachWebSocket(server, log, onShutdown) {
  const wss = new WebSocketServer({ server, path: '/ws', maxPayload: 4096 });
  // A subscriber connection can't run normal commands, so it needs its own client.
  const sub = new Redis(config.redisUrl);
  sub.on('error', (err) => log.warn({ err: err.message }, 'redis subscriber error'));
  sub.subscribe(UPDATES_CHANNEL).catch((err) => log.error({ err: err.message }, 'subscribe failed'));

  wss.on('connection', (socket) => {
    socket.isAlive = true;
    socket.area = null;
    socket.on('pong', () => { socket.isAlive = true; });
    socket.on('message', (raw) => {
      let msg;
      try { msg = JSON.parse(raw); } catch { return socket.send(JSON.stringify({ type: 'error', message: 'invalid JSON' })); }
      const { lat, lng } = msg;
      const radiusKm = Math.min(Math.max(Number(msg.radiusKm) || 3, 0.1), 20);
      if (msg.type !== 'subscribe' || !Number.isFinite(lat) || !Number.isFinite(lng)
          || Math.abs(lat) > 90 || Math.abs(lng) > 180) {
        return socket.send(JSON.stringify({ type: 'error', message: 'expected {type:"subscribe", lat, lng, radiusKm}' }));
      }
      socket.area = { lat, lng, radiusKm };
      return socket.send(JSON.stringify({ type: 'subscribed', area: socket.area }));
    });
  });

  sub.on('message', (_channel, payload) => {
    let update;
    try { update = JSON.parse(payload); } catch { return; }
    const message = JSON.stringify({ type: 'vehicle', data: update });
    for (const socket of wss.clients) {
      const a = socket.area;
      if (socket.readyState === socket.OPEN && a && haversineKm(a.lat, a.lng, update.lat, update.lng) <= a.radiusKm) {
        socket.send(message);
      }
    }
  });

  // Drop dead connections (phones losing signal don't always close cleanly).
  const heartbeat = setInterval(() => {
    for (const socket of wss.clients) {
      if (!socket.isAlive) { socket.terminate(); continue; }
      socket.isAlive = false;
      socket.ping();
    }
  }, 30_000);

  onShutdown(async () => {
    clearInterval(heartbeat);
    wss.close();
    await sub.quit().catch(() => {});
  });
  log.info('WebSocket feed available at /ws');
  return wss;
}

module.exports = { attachWebSocket, haversineKm, UPDATES_CHANNEL };
