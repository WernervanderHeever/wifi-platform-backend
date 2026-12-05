# TaxiWiFi Platform: Backend

Backend for ad-supported WiFi routers in South African minibus taxis. Commuters connect to the router,
log in with an SMS one-time PIN, watch a short ad, and get a free data session. Routers report GPS so the
commuter app can show nearby vehicles in real time.

Node.js 22 · Express · PostgreSQL 16 · Redis 7 · MQTT · Docker Compose

## Services

| Service | Port | What it does |
|---|---|---|
| `api-gateway` | 3000 | Only public entry point. Routes `/api/<name>/*`, rate limits, blocks `/internal` routes |
| `auth-service` | 3001 | Phone + OTP login, JWTs |
| `geo-service` | 3002 | GPS ingestion, nearby vehicles, live WebSocket feed (`/ws`) |
| `ad-service` | 3003 | Campaigns, ad selection, server-verified ad views → WiFi sessions |
| `data-tracking-service` | 3004 | Per-session usage counters and quota enforcement |
| `billing-service` | 3005 | Data bundles via Paystack (ZAR), signed webhooks |
| `device-service` | 3006 | Router registration, heartbeats, remote commands (MQTT or polling) |
| `analytics-service` | 3007 | Admin and advertiser reporting |
| `notification-service` | 3008 | SMS (OTP delivery) and push notifications |

Gateway prefixes: `auth`, `geo`, `ads`, `data`, `billing`, `devices`, `analytics`, `notifications`.
For example, `POST /api/auth/otp/request` goes to `auth-service` as `POST /otp/request`.

## Quick start

```bash
cp .env.example .env            # edit the secrets
docker compose up -d --build
curl http://localhost:3000/health
```

Log in as the admin phone from `ADMIN_PHONES` (in development `EXPOSE_DEV_OTP=true` returns the code in the response):

```bash
curl -X POST localhost:3000/api/auth/otp/request -H 'content-type: application/json' -d '{"phone":"0820000001"}'
curl -X POST localhost:3000/api/auth/otp/verify  -H 'content-type: application/json' -d '{"phone":"0820000001","otp":"<devOtp>"}'
```

Register a router (admin token). The response contains a `deviceKey`, shown only once:

```bash
curl -X POST localhost:3000/api/devices/routers -H "authorization: Bearer $TOKEN" \
  -H 'content-type: application/json' -d '{"serial":"RTR-0001","vehicleReg":"CA 123-456"}'
```

Routers authenticate every call with the `X-Device-Id: <serial>` and `X-Device-Key: <deviceKey>` headers.

## Captive portal flow (router side)

1. `GET  /api/ads/manifest`: ads to pre-cache on the SD card (with SHA-256 for verification)
2. `POST /api/ads/views` `{deviceMac, userId?}`: picks an ad and starts the server-side timer
3. Phone plays the ad
4. `POST /api/ads/views/:id/complete`: **refused until the ad's full duration has elapsed on the server clock**;
   on success, charges the advertiser and returns a WiFi session (default 50 MB / 30 min)
5. `GET  /api/data/sessions/active`: the router syncs its firewall allow-list from this
6. `POST /api/data/usage`: cumulative byte counters per session; response says which devices to cut off

Other router calls: `POST /api/devices/heartbeat`, `GET /api/devices/commands`, `POST /api/devices/commands/:id/ack`,
`POST /api/geo/locations` (batched, so points buffered while offline aren't lost).

## Commuter app

- `GET /api/geo/vehicles/nearby?lat=&lng=&radiusKm=` (public)
- `GET /api/geo/vehicles/:id/track?minutes=30`
- WebSocket `ws://host:3000/api/geo/ws`: send `{"type":"subscribe","lat":-33.92,"lng":18.42,"radiusKm":3}`
- `GET /api/billing/bundles`, `POST /api/billing/bundles/purchase`, `GET /api/billing/me/balance`
- `GET /api/data/me/sessions`, `POST /api/notifications/push-tokens`

## Running tests

The tests run every service against a real, **disposable** Postgres and Redis. They drop and recreate the schema.

```bash
docker compose up -d postgres redis
npm install
DB_HOST=localhost DB_PASSWORD=<from .env> npm test
```

CI (GitHub Actions) runs the same on every push.

## Security notes

- OTPs are random (`crypto.randomInt`), stored only as hashes, single use, expire after 5 minutes,
  limited to 3 requests per 15 minutes and 5 wrong guesses.
- Router keys are stored as SHA-256 hashes; routers can only touch their own views, sessions and commands.
- Ad completion is timed on the server, so skipping the video on the phone gets nothing.
- Advertiser budgets are charged atomically and can't be overspent under concurrent completions.
- Paystack webhooks are HMAC-SHA512 verified, idempotent, and amount-checked; bundle prices live on the server.
- Rate limiting is keyed by device ID where present, because many routers share one carrier NAT IP.
- `/internal/*` endpoints need a shared service token and are blocked at the gateway.
- In production (`NODE_ENV=production`) missing secrets stop the service from starting, and `EXPOSE_DEV_OTP` is ignored.

## Before production

- Turn on MQTT TLS and authentication (see `infra/mosquitto/mosquitto.conf`)
- Put the gateway behind HTTPS (nginx, Caddy or a cloud load balancer)
- Plug a real SMS provider into `notification-service` (`SMS_API_URL`) and FCM for push
- Offline ad-view sync (views recorded by the router while it has no signal) isn't implemented yet

## Docs

Design documents for the router hardware, firmware and overall architecture are in [`docs/`](docs/).
They describe the full target system, which is broader than what's implemented here.
