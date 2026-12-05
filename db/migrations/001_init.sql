-- Initial schema for the taxi WiFi platform.
-- Applied by db/migrate.js (tracked in schema_migrations), so it runs exactly once.

CREATE EXTENSION IF NOT EXISTS pgcrypto;  -- gen_random_uuid()

-- ---------------------------------------------------------------- users / auth
CREATE TABLE users (
  id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  phone         VARCHAR(16) NOT NULL UNIQUE,          -- E.164, e.g. +27821234567
  role          VARCHAR(16) NOT NULL DEFAULT 'commuter'
                CHECK (role IN ('commuter', 'advertiser', 'operator', 'admin')),
  status        VARCHAR(16) NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'blocked')),
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  last_login_at TIMESTAMPTZ
);

-- ---------------------------------------------------------------- routers / devices
CREATE TABLE routers (
  id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  serial           VARCHAR(64) NOT NULL UNIQUE,
  api_key_hash     CHAR(64) NOT NULL,                  -- sha256 of the device key, never the key itself
  vehicle_reg      VARCHAR(16),
  vehicle_type     VARCHAR(16) NOT NULL DEFAULT 'taxi' CHECK (vehicle_type IN ('taxi', 'bus', 'train')),
  route_id         UUID,
  firmware_version VARCHAR(32),
  status           VARCHAR(16) NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'maintenance', 'disabled')),
  last_seen_at     TIMESTAMPTZ,
  last_lat         DOUBLE PRECISION,
  last_lng         DOUBLE PRECISION,
  wifi_available   BOOLEAN NOT NULL DEFAULT true,
  connected_users  INTEGER NOT NULL DEFAULT 0,
  created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE routes (
  id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  name        VARCHAR(128) NOT NULL,
  origin      VARCHAR(128),
  destination VARCHAR(128),
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

ALTER TABLE routers ADD CONSTRAINT routers_route_fk FOREIGN KEY (route_id) REFERENCES routes(id) ON DELETE SET NULL;

CREATE TABLE router_locations (
  id          BIGSERIAL PRIMARY KEY,
  router_id   UUID NOT NULL REFERENCES routers(id) ON DELETE CASCADE,
  lat         DOUBLE PRECISION NOT NULL CHECK (lat BETWEEN -90 AND 90),
  lng         DOUBLE PRECISION NOT NULL CHECK (lng BETWEEN -180 AND 180),
  speed_kmh   REAL,
  heading     REAL,
  recorded_at TIMESTAMPTZ NOT NULL,
  received_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX router_locations_router_time_idx ON router_locations (router_id, recorded_at DESC);

CREATE TABLE router_heartbeats (
  id              BIGSERIAL PRIMARY KEY,
  router_id       UUID NOT NULL REFERENCES routers(id) ON DELETE CASCADE,
  cpu_pct         REAL,
  mem_pct         REAL,
  storage_pct     REAL,
  signal_dbm      INTEGER,
  connected_users INTEGER,
  received_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX router_heartbeats_router_time_idx ON router_heartbeats (router_id, received_at DESC);

CREATE TABLE device_commands (
  id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  router_id    UUID NOT NULL REFERENCES routers(id) ON DELETE CASCADE,
  command      VARCHAR(32) NOT NULL CHECK (command IN ('reboot', 'sync_ads', 'update_firmware', 'refresh_config')),
  payload      JSONB NOT NULL DEFAULT '{}',
  status       VARCHAR(16) NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'sent', 'acked', 'failed')),
  created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  acked_at     TIMESTAMPTZ
);
CREATE INDEX device_commands_pending_idx ON device_commands (router_id) WHERE status IN ('pending', 'sent');

-- ---------------------------------------------------------------- ads
CREATE TABLE campaigns (
  id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  advertiser_id  UUID REFERENCES users(id) ON DELETE SET NULL,
  name           VARCHAR(128) NOT NULL,
  status         VARCHAR(16) NOT NULL DEFAULT 'active' CHECK (status IN ('draft', 'active', 'paused', 'ended')),
  budget_cents   BIGINT NOT NULL CHECK (budget_cents >= 0),
  spent_cents    BIGINT NOT NULL DEFAULT 0 CHECK (spent_cents >= 0),
  cpv_cents      INTEGER NOT NULL CHECK (cpv_cents > 0),        -- cost per completed view
  starts_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  ends_at        TIMESTAMPTZ,
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  CHECK (ends_at IS NULL OR ends_at > starts_at)
);

CREATE TABLE ads (
  id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  campaign_id   UUID NOT NULL REFERENCES campaigns(id) ON DELETE CASCADE,
  title         VARCHAR(128) NOT NULL,
  media_url     TEXT NOT NULL,
  media_sha256  CHAR(64),                      -- routers verify cached files against this
  duration_sec  INTEGER NOT NULL CHECK (duration_sec BETWEEN 5 AND 120),
  status        VARCHAR(16) NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'disabled')),
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ads_campaign_idx ON ads (campaign_id) WHERE status = 'active';

CREATE TABLE ad_views (
  id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  ad_id         UUID NOT NULL REFERENCES ads(id),
  router_id     UUID NOT NULL REFERENCES routers(id),
  user_id       UUID REFERENCES users(id),
  device_mac    VARCHAR(17) NOT NULL,
  started_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  completed_at  TIMESTAMPTZ,
  watched_sec   INTEGER,
  status        VARCHAR(16) NOT NULL DEFAULT 'started' CHECK (status IN ('started', 'completed', 'rejected')),
  charged_cents INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX ad_views_router_started_idx ON ad_views (router_id, started_at DESC);
CREATE INDEX ad_views_ad_status_idx ON ad_views (ad_id, status);

-- ---------------------------------------------------------------- data usage
CREATE TABLE wifi_sessions (
  id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  router_id     UUID NOT NULL REFERENCES routers(id),
  user_id       UUID REFERENCES users(id),
  device_mac    VARCHAR(17) NOT NULL,
  ad_view_id    UUID REFERENCES ad_views(id),
  quota_bytes   BIGINT NOT NULL CHECK (quota_bytes > 0),
  bytes_up      BIGINT NOT NULL DEFAULT 0 CHECK (bytes_up >= 0),
  bytes_down    BIGINT NOT NULL DEFAULT 0 CHECK (bytes_down >= 0),
  started_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at    TIMESTAMPTZ NOT NULL,
  ended_at      TIMESTAMPTZ,
  status        VARCHAR(16) NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'exhausted', 'expired', 'ended'))
);
-- Only one active session per device per router.
CREATE UNIQUE INDEX wifi_sessions_one_active_idx ON wifi_sessions (router_id, device_mac) WHERE status = 'active';
CREATE INDEX wifi_sessions_user_idx ON wifi_sessions (user_id, started_at DESC);

-- ---------------------------------------------------------------- billing
CREATE TABLE transactions (
  id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id         UUID NOT NULL REFERENCES users(id),
  reference       VARCHAR(64) NOT NULL UNIQUE,
  kind            VARCHAR(16) NOT NULL CHECK (kind IN ('data_bundle', 'ad_budget')),
  amount_cents    BIGINT NOT NULL CHECK (amount_cents > 0),
  currency        CHAR(3) NOT NULL DEFAULT 'ZAR',
  status          VARCHAR(16) NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'success', 'failed')),
  metadata        JSONB NOT NULL DEFAULT '{}',
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  settled_at      TIMESTAMPTZ
);

CREATE TABLE user_data_credits (
  user_id        UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  bytes_balance  BIGINT NOT NULL DEFAULT 0 CHECK (bytes_balance >= 0),
  updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- ---------------------------------------------------------------- notifications
CREATE TABLE push_tokens (
  user_id     UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  token       TEXT NOT NULL,
  platform    VARCHAR(8) NOT NULL CHECK (platform IN ('android', 'ios', 'web')),
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (user_id, token)
);

CREATE TABLE notifications (
  id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id     UUID REFERENCES users(id) ON DELETE CASCADE,
  channel     VARCHAR(8) NOT NULL CHECK (channel IN ('push', 'sms')),
  title       VARCHAR(128),
  body        TEXT NOT NULL,
  status      VARCHAR(16) NOT NULL DEFAULT 'queued' CHECK (status IN ('queued', 'sent', 'failed', 'skipped')),
  error       TEXT,
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  sent_at     TIMESTAMPTZ
);
