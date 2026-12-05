'use strict';

// End-to-end test of the main flows against a real Postgres + Redis.
// Requires DB_* / REDIS_URL pointing at a disposable database (see README "Running tests").

process.env.NODE_ENV = 'test';
process.env.EXPOSE_DEV_OTP = 'true';
process.env.ADMIN_PHONES = '+27820000001';
process.env.PAYSTACK_SECRET_KEY = 'sk_test_dummy';
process.env.LOG_LEVEL = 'silent';

const { test, before, after } = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const db = require('../shared/lib/db');
const redis = require('../shared/lib/redis');
const { migrate } = require('../db/migrate');

const servers = [];
const urls = {};

function listen(name, svc) {
  svc.finalize();
  const server = svc.app.listen(0);
  servers.push(server);
  urls[name] = `http://127.0.0.1:${server.address().port}`;
}

async function call(base, method, path, { body, headers = {}, raw } = {}) {
  const res = await fetch(base + path, {
    method,
    headers: { 'content-type': 'application/json', ...headers },
    body: raw ?? (body === undefined ? undefined : JSON.stringify(body)),
  });
  const text = await res.text();
  let json;
  try { json = JSON.parse(text); } catch { json = text; }
  return { status: res.status, body: json };
}

async function login(phone) {
  const r1 = await call(urls.auth, 'POST', '/otp/request', { body: { phone } });
  assert.equal(r1.status, 202, JSON.stringify(r1.body));
  const r2 = await call(urls.auth, 'POST', '/otp/verify', { body: { phone, otp: r1.body.devOtp } });
  assert.equal(r2.status, 200, JSON.stringify(r2.body));
  return r2.body.token;
}

let admin;
let commuter;
let device;      // { id, serial, key }
let otherDevice;

before(async () => {
  await db.query('DROP SCHEMA public CASCADE; CREATE SCHEMA public;');
  await migrate({ log: { info() {} } });
  await redis.getRedis().flushdb();

  listen('auth', require('../services/auth-service'));
  listen('devices', require('../services/device-service'));
  listen('geo', require('../services/geo-service'));
  listen('ads', require('../services/ad-service'));
  listen('data', require('../services/data-tracking-service'));
  listen('billing', require('../services/billing-service'));
  listen('analytics', require('../services/analytics-service'));

  admin = { Authorization: `Bearer ${await login('0820000001')}` };
  commuter = { Authorization: `Bearer ${await login('+27 72 555 1234')}` };

  const mk = async (serial) => {
    const r = await call(urls.devices, 'POST', '/routers', { headers: admin, body: { serial, vehicleReg: 'CA 123-456' } });
    assert.equal(r.status, 201, JSON.stringify(r.body));
    return { id: r.body.router.id, headers: { 'x-device-id': serial, 'x-device-key': r.body.deviceKey } };
  };
  device = await mk('RTR-0001');
  otherDevice = await mk('RTR-0002');
});

after(async () => {
  servers.forEach((s) => s.close());
  await db.close();
  await redis.close();
});

test('OTP: wrong code rejected, phone is normalised, codes are single use', async () => {
  const r1 = await call(urls.auth, 'POST', '/otp/request', { body: { phone: '0611112222' } });
  const wrong = r1.body.devOtp === '000000' ? '111111' : '000000';
  assert.equal((await call(urls.auth, 'POST', '/otp/verify', { body: { phone: '+27611112222', otp: wrong } })).status, 400);
  const ok = await call(urls.auth, 'POST', '/otp/verify', { body: { phone: '+27611112222', otp: r1.body.devOtp } });
  assert.equal(ok.status, 200);
  assert.equal(ok.body.user.phone, '+27611112222');
  const reuse = await call(urls.auth, 'POST', '/otp/verify', { body: { phone: '+27611112222', otp: r1.body.devOtp } });
  assert.equal(reuse.status, 400);
});

test('OTP: requests are rate limited per phone', async () => {
  const statuses = [];
  for (let i = 0; i < 4; i += 1) {
    statuses.push((await call(urls.auth, 'POST', '/otp/request', { body: { phone: '0831230000' } })).status);
  }
  assert.deepEqual(statuses, [202, 202, 202, 429]);
});

test('auth: invalid phone and missing token are rejected', async () => {
  assert.equal((await call(urls.auth, 'POST', '/otp/request', { body: { phone: '12345' } })).status, 400);
  assert.equal((await call(urls.auth, 'GET', '/me')).status, 401);
  assert.equal((await call(urls.devices, 'POST', '/routers', { headers: commuter, body: { serial: 'XXXX' } })).status, 403);
});

test('device auth: wrong key rejected', async () => {
  const r = await call(urls.devices, 'POST', '/heartbeat', {
    headers: { 'x-device-id': 'RTR-0001', 'x-device-key': 'nope' }, body: {},
  });
  assert.equal(r.status, 401);
});

test('ad flow: cannot skip the ad, completion grants a session, budget is charged', async () => {
  const camp = await call(urls.ads, 'POST', '/campaigns', {
    headers: admin, body: { name: 'Test campaign', budgetCents: 1000, cpvCents: 50 },
  });
  assert.equal(camp.status, 201, JSON.stringify(camp.body));
  const ad = await call(urls.ads, 'POST', `/campaigns/${camp.body.id}/ads`, {
    headers: admin, body: { title: 'Ad', mediaUrl: 'https://cdn.example.com/ad.mp4', durationSec: 30 },
  });
  assert.equal(ad.status, 201, JSON.stringify(ad.body));

  const manifest = await call(urls.ads, 'GET', '/manifest', { headers: device.headers });
  assert.equal(manifest.body.ads.length, 1);

  const view = await call(urls.ads, 'POST', '/views', { headers: device.headers, body: { deviceMac: 'AA:BB:CC:DD:EE:01' } });
  assert.equal(view.status, 201, JSON.stringify(view.body));

  // Completing immediately is refused: the server clock says the ad hasn't played.
  const early = await call(urls.ads, 'POST', `/views/${view.body.viewId}/complete`, { headers: device.headers });
  assert.equal(early.status, 400);
  assert.equal(early.body.error, 'ad_not_finished');

  // Another router can't complete this router's view.
  const foreign = await call(urls.ads, 'POST', `/views/${view.body.viewId}/complete`, { headers: otherDevice.headers });
  assert.equal(foreign.status, 404);

  await db.query(`UPDATE ad_views SET started_at = now() - interval '31 seconds' WHERE id = $1`, [view.body.viewId]);
  const done = await call(urls.ads, 'POST', `/views/${view.body.viewId}/complete`, { headers: device.headers });
  assert.equal(done.status, 200, JSON.stringify(done.body));
  assert.equal(done.body.granted, true);
  assert.equal(done.body.session.device_mac, 'aa:bb:cc:dd:ee:01');

  const twice = await call(urls.ads, 'POST', `/views/${view.body.viewId}/complete`, { headers: device.headers });
  assert.equal(twice.status, 409);

  const { rows } = await db.query('SELECT spent_cents FROM campaigns WHERE id = $1', [camp.body.id]);
  assert.equal(Number(rows[0].spent_cents), 50);

  // Data tracking: usage under quota is allowed, over quota is cut off, stale reports don't go backwards.
  const sessionId = done.body.session.id;
  const quota = Number(done.body.session.quota_bytes);
  const u1 = await call(urls.data, 'POST', '/usage', { headers: device.headers, body: { reports: [{ sessionId, bytesUp: 1000, bytesDown: 5000 }] } });
  assert.equal(u1.body.results[0].allow, true);
  const u2 = await call(urls.data, 'POST', '/usage', { headers: device.headers, body: { reports: [{ sessionId, bytesUp: 0, bytesDown: 0 }] } });
  assert.equal(u2.body.results[0].remainingBytes, quota - 6000);
  const u3 = await call(urls.data, 'POST', '/usage', { headers: device.headers, body: { reports: [{ sessionId, bytesUp: 0, bytesDown: quota }] } });
  assert.equal(u3.body.results[0].allow, false);
  assert.equal(u3.body.results[0].status, 'exhausted');
  const other = await call(urls.data, 'POST', '/usage', { headers: otherDevice.headers, body: { reports: [{ sessionId, bytesUp: 0, bytesDown: 1 }] } });
  assert.equal(other.body.results[0].status, 'unknown');
});

test('ad budget can never be overspent', async () => {
  const camp = await call(urls.ads, 'POST', '/campaigns', { headers: admin, body: { name: 'Tiny', budgetCents: 100, cpvCents: 100 } });
  await db.query(`UPDATE campaigns SET status = 'paused' WHERE id <> $1`, [camp.body.id]);
  await call(urls.ads, 'POST', `/campaigns/${camp.body.id}/ads`, {
    headers: admin, body: { title: 'One view only', mediaUrl: 'https://cdn.example.com/b.mp4', durationSec: 5 },
  });
  const v1 = await call(urls.ads, 'POST', '/views', { headers: device.headers, body: { deviceMac: 'aa:bb:cc:dd:ee:02' } });
  const v2 = await call(urls.ads, 'POST', '/views', { headers: device.headers, body: { deviceMac: 'aa:bb:cc:dd:ee:03' } });
  await db.query(`UPDATE ad_views SET started_at = now() - interval '10 seconds'`);
  const [c1, c2] = await Promise.all([
    call(urls.ads, 'POST', `/views/${v1.body.viewId}/complete`, { headers: device.headers }),
    call(urls.ads, 'POST', `/views/${v2.body.viewId}/complete`, { headers: device.headers }),
  ]);
  assert.equal(c1.status, 200);
  assert.equal(c2.status, 200);
  const { rows } = await db.query('SELECT spent_cents, budget_cents FROM campaigns WHERE id = $1', [camp.body.id]);
  assert.equal(Number(rows[0].spent_cents), 100);
  // Budget exhausted: no more ads served.
  const v3 = await call(urls.ads, 'POST', '/views', { headers: device.headers, body: { deviceMac: 'aa:bb:cc:dd:ee:04' } });
  assert.equal(v3.status, 404);
});

test('geo: locations are ingested and nearby search finds the vehicle', async () => {
  await call(urls.devices, 'POST', '/heartbeat', { headers: device.headers, body: { connectedUsers: 4 } });
  const now = Date.now();
  const post = await call(urls.geo, 'POST', '/locations', {
    headers: device.headers,
    body: { points: [
      { lat: -33.9249, lng: 18.4241, recordedAt: new Date(now - 10_000).toISOString() },
      { lat: -33.9180, lng: 18.4233, speedKmh: 32, recordedAt: new Date(now).toISOString() },
    ] },
  });
  assert.equal(post.status, 202, JSON.stringify(post.body));
  const near = await call(urls.geo, 'GET', '/vehicles/nearby?lat=-33.92&lng=18.42&radiusKm=2');
  assert.equal(near.status, 200, JSON.stringify(near.body));
  assert.equal(near.body.vehicles.length, 1);
  assert.equal(near.body.vehicles[0].id, device.id);
  const far = await call(urls.geo, 'GET', '/vehicles/nearby?lat=-26.20&lng=28.04&radiusKm=5');
  assert.equal(far.body.vehicles.length, 0);
  const future = await call(urls.geo, 'POST', '/locations', {
    headers: device.headers, body: { points: [{ lat: 1, lng: 1, recordedAt: new Date(now + 3_600_000).toISOString() }] },
  });
  assert.equal(future.status, 400);
});

test('billing: webhook signature enforced, payment credited exactly once', async () => {
  const p = await call(urls.billing, 'POST', '/bundles/purchase', {
    headers: commuter, body: { bundleId: '500MB', email: 'rider@example.com' },
  });
  // Paystack itself isn't reachable in tests; the transaction is still created first.
  const { rows } = await db.query(`SELECT reference FROM transactions ORDER BY created_at DESC LIMIT 1`);
  const reference = rows[0].reference;
  await db.query(`UPDATE transactions SET status = 'pending' WHERE reference = $1`, [reference]);
  assert.ok([201, 502].includes(p.status), `purchase status ${p.status} ${JSON.stringify(p.body)}`);

  const payload = JSON.stringify({ event: 'charge.success', data: { reference, amount: 2000, currency: 'ZAR' } });
  const sig = crypto.createHmac('sha512', 'sk_test_dummy').update(payload).digest('hex');

  const bad = await call(urls.billing, 'POST', '/webhooks/paystack', { raw: payload, headers: { 'x-paystack-signature': 'x'.repeat(128) } });
  assert.equal(bad.status, 401);

  for (let i = 0; i < 2; i += 1) {
    const ok = await call(urls.billing, 'POST', '/webhooks/paystack', { raw: payload, headers: { 'x-paystack-signature': sig } });
    assert.equal(ok.status, 200);
  }
  const bal = await call(urls.billing, 'GET', '/me/balance', { headers: commuter });
  assert.equal(bal.body.bytesBalance, 500 * 1024 * 1024);
});

test('analytics: summary for admins only', async () => {
  assert.equal((await call(urls.analytics, 'GET', '/summary', { headers: commuter })).status, 403);
  const s = await call(urls.analytics, 'GET', '/summary?days=1', { headers: admin });
  assert.equal(s.status, 200, JSON.stringify(s.body));
  assert.equal(s.body.adViews.completed, 3);
  assert.equal(s.body.revenueCents, 150); // 50 + 100 + 0 (third view arrived after budget ran out)
});

test('notifications: internal SMS requires the service token and never stores the message', async () => {
  const svc = require('../services/notification-service');
  listen('notify', svc);
  const body = { phone: '0821112222', message: 'Your code is 123456' };
  assert.equal((await call(urls.notify, 'POST', '/internal/sms', { body })).status, 403);
  const ok = await call(urls.notify, 'POST', '/internal/sms', { body, headers: { 'x-internal-token': 'dev-internal-token' } });
  assert.equal(ok.status, 200, JSON.stringify(ok.body));
  assert.equal(ok.body.status, 'skipped');
  const { rows } = await db.query(`SELECT body FROM notifications WHERE channel = 'sms'`);
  assert.ok(rows.length > 0 && rows.every((r) => r.body === '[redacted]'));
});

test('gateway: internal routes are not exposed', async () => {
  const { buildGateway } = require('../services/api-gateway');
  const { app } = buildGateway();
  const server = app.listen(0);
  servers.push(server);
  const base = `http://127.0.0.1:${server.address().port}`;
  assert.equal((await call(base, 'POST', '/api/notifications/internal/sms', { body: {} })).status, 404);
  assert.equal((await call(base, 'POST', '/api/notifications/%69nternal/sms', { body: {} })).status, 404);
});
