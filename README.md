# TaxiWiFi Platform: Backend (Java / Spring Boot)

Backend for ad-supported WiFi routers in South African minibus taxis. Commuters connect to the router,
log in with an SMS one-time PIN, watch a short ad, and get a free data session. Routers report GPS so the
commuter app can show nearby vehicles in real time.

**Java 21 · Spring Boot 3.5 · PostgreSQL 16 · Redis 7 · MQTT · Flyway · Docker Compose**

> The `main` branch holds the earlier Node.js version (9 separate services). This `java` branch is a
> rewrite as a single Spring Boot application with the same API.

## Architecture: modular monolith

One deployable app with one package per business module. Modules call each other as plain Java
services, so any of them can be split into its own service later if load requires it.

| Package | What it does | API prefix |
|---|---|---|
| `auth` | Phone + OTP login, JWTs | `/api/auth` |
| `device` | Router registration, heartbeats, remote commands (MQTT or polling) | `/api/devices` |
| `geo` | GPS ingestion, nearby vehicles, live WebSocket feed | `/api/geo` |
| `ads` | Campaigns, ad selection, server-verified ad views → WiFi sessions | `/api/ads` |
| `usage` | Per-session byte counters, quota enforcement, session expiry job | `/api/data` |
| `billing` | Data bundles via Paystack (ZAR), signed webhooks | `/api/billing` |
| `analytics` | Admin and advertiser reporting | `/api/analytics` |
| `notification` | SMS (OTP delivery) and push tokens | `/api/notifications` |
| `common` | Security (JWT + device auth), rate limiting, errors, config | |

Data access uses Spring's `JdbcClient` with plain SQL, because the critical paths (budget charging,
quota checks) rely on atomic conditional `UPDATE`s and row locks. The schema lives in
`src/main/resources/db/migration` and Flyway applies it on startup.

## Quick start

```bash
cp .env.example .env            # edit the secrets
docker compose up -d --build
curl http://localhost:8080/actuator/health
```

Or run it from your IDE or the command line against the compose databases:

```bash
docker compose up -d postgres redis mosquitto
EXPOSE_DEV_OTP=true ADMIN_PHONES=+27820000001 DB_PASSWORD=<from .env> mvn spring-boot:run
```

Log in as the admin phone (with `EXPOSE_DEV_OTP=true` the code comes back in the response):

```bash
curl -X POST localhost:8080/api/auth/otp/request -H 'content-type: application/json' -d '{"phone":"0820000001"}'
curl -X POST localhost:8080/api/auth/otp/verify  -H 'content-type: application/json' -d '{"phone":"0820000001","otp":"<devOtp>"}'
```

Register a router with the admin token. The `deviceKey` in the response is shown only once:

```bash
curl -X POST localhost:8080/api/devices/routers -H "authorization: Bearer $TOKEN" \
  -H 'content-type: application/json' -d '{"serial":"RTR-0001","vehicleReg":"CA 123-456"}'
```

Routers send `X-Device-Id: <serial>` and `X-Device-Key: <deviceKey>` on every call.

## Captive portal flow (router side)

1. `GET  /api/ads/manifest`: ads to pre-cache on the SD card (with SHA-256 for verification)
2. `POST /api/ads/views` `{deviceMac, userId?}`: picks an ad and starts the server-side timer
3. The phone plays the ad
4. `POST /api/ads/views/{id}/complete`: **refused until the ad's full duration has elapsed on the
   server clock**. On success it charges the advertiser and returns a WiFi session (default 50 MB / 30 min)
5. `GET  /api/data/sessions/active`: the router syncs its firewall allow-list from this
6. `POST /api/data/usage`: cumulative byte counters per session; the response says which devices to cut off

Other router calls: `POST /api/devices/heartbeat`, `GET /api/devices/commands`,
`POST /api/devices/commands/{id}/ack`, and `POST /api/geo/locations`. Locations are sent in batches,
so points buffered while offline aren't lost.

## Commuter app

- `GET /api/geo/vehicles/nearby?lat=&lng=&radiusKm=` (public)
- `GET /api/geo/vehicles/{id}/track?minutes=30`
- WebSocket `ws://host:8080/api/geo/ws`: send `{"type":"subscribe","lat":-33.92,"lng":18.42,"radiusKm":3}`
- `GET /api/billing/bundles`, `POST /api/billing/bundles/purchase`, `GET /api/billing/me/balance`
- `GET /api/data/me/sessions`, `POST /api/notifications/push-tokens`

## Tests

```bash
mvn verify
```

Needs Docker running: the tests start real Postgres and Redis containers with Testcontainers and
run the full flow over HTTP. That covers OTP login, router auth, ad view verification, quota
enforcement, concurrent budget charging, GPS and WebSocket, Paystack webhooks and analytics.

## Security notes

- OTPs are random (`SecureRandom`), stored only as hashes, single use, expire after 5 minutes,
  limited to 3 requests per 15 minutes and 5 wrong guesses.
- Router keys are stored as SHA-256 hashes. Routers can only touch their own views, sessions and commands.
- Ad completion is timed on the server, so skipping the video on the phone gets nothing.
- Advertiser budgets are charged with a conditional `UPDATE` and can't be overspent under concurrency.
- Paystack webhooks are verified with HMAC-SHA512 over the raw body. They're idempotent and amount-checked,
  and bundle prices live on the server.
- Rate limiting is keyed by device ID where present, because many routers share one carrier NAT IP.
- With `SPRING_PROFILES_ACTIVE=prod`, missing secrets stop the app from starting and the dev OTP is disabled.

## Before production

- Turn on MQTT TLS and authentication (see `infra/mosquitto/mosquitto.conf`)
- Put the app behind HTTPS (nginx, Caddy or a cloud load balancer)
- Plug a real SMS provider into `NotificationService` (`SMS_API_URL`) and FCM for push
- Offline ad-view sync (views recorded by the router while it has no signal) isn't implemented yet

## Docs

Design documents for the router hardware, firmware and overall architecture are in [`docs/`](docs/).
They describe the full target system, which is broader than what's implemented here.
