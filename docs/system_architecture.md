# WiFi + Ads Platform: Comprehensive System Architecture
## Free WiFi via Ad Viewing in SA Taxis, Buses & Trains

**Status:** Production Design | **Scale:** Millions of commuters | **Region:** Western Cape (expandable)

---

## 1. HIGH-LEVEL SYSTEM OVERVIEW

### Business Model
- Commuters get free WiFi in taxis/buses/trains by watching ads (e.g., 50MB = 1 ad)
- Advertisers buy router hardware + ad inventory
- Platform tracks vehicle routes in real-time (unregulated space)
- Monetization: ad impressions, completion rates, engagement analytics

### Core Technical Constraints
- **Intermittent connectivity** in taxis/trains (on/off network gaps)
- **Low bandwidth** on shared cellular uplinks in vehicles
- **Offline-first requirement**: routers cache ads, queue events locally
- **Vehicle tracking** requires persistent GPS + route database
- **Scalability** to millions of concurrent users across Western Cape
- **South African mobile networks** (Vodacom, MTN, Cell C) with variable latency

---

## 2. SYSTEM ARCHITECTURE (5-LAYER MODEL)

### Layer 1: Client Layer (Mobile + Web)
**Purpose:** Commuters connect, watch ads, unlock data. Advertisers manage campaigns.

**Components:**
- **Commuter Mobile App** (React Native iOS/Android)
  - Offline-first SQLite database
  - Local event queue (viewed ads, duration, location)
  - WiFi hotspot auto-connect
  - In-app ad player with engagement tracking
  - Maps UI (Uber-style) showing nearby vehicles
  - Data balance, ad history, preferences

- **Advertiser Web Dashboard** (React)
  - Campaign management (create, schedule, target)
  - Inventory purchasing interface
  - Real-time metrics (impressions, engagement, cost-per-view)
  - Heatmaps showing ad performance by route
  - Audience segmentation (location, time, demographics)

- **Admin Portal** (React)
  - Router inventory management
  - Firmware OTA updates
  - Network monitoring (latency, packet loss, device health)
  - Revenue reporting
  - Advertiser onboarding

**Storage:**
- SQLite (commuter app): user profile, local events, ad cache metadata
- IndexedDB (web): session state, cached analytics data
- Encrypted local storage for auth tokens

---

### Layer 2: Edge Layer (In-Vehicle Routers)

**Hardware Targets:**
- TP-Link Archer C6 (dual-band, 5GHz for ad downloads, 2.4GHz for clients)
- Raspberry Pi 4 + Huawei USB LTE modem (low-cost alternative)
- Power consumption: < 10W (run on vehicle 12V with buck converter)
- Storage: 256GB microSD for ad cache (rotate old ads)

**Custom Firmware Stack:**
- **OpenWrt** (open-source router OS)
- **Custom app** (Node.js daemon) running:
  - WiFi captive portal (redirect unauthenticated users to ad-watching flow)
  - GPS reader (serial UART to u-blox GPS module)
  - Route tracking (SQLite DB of last 1000 GPS points + derived routes)
  - Ad cache manager (download ads when online, serve offline)
  - Local event queue (SQLite: user_sessions, ad_views, bandwidth_usage)
  - Offline sync trigger (detect online, flush queued events)

**Key Subsystems:**
1. **Captive Portal**
   - Force browser redirect on WiFi connect
   - Auth page: phone number + SMS OTP (simple, no accounts needed)
   - Show ad from cache (pre-downloaded by router on last cellular connection)
   - Track watch duration (resume if interrupted)
   - On completion: issue WiFi token (valid 24h, 50MB quota)

2. **Local Ad Cache**
   - Background download: when online (3G/4G), pull next N ads (15-30 most relevant)
   - Compressed format: 2-3MB per 30s video, stored as H.264 + AAC
   - Metadata stored in SQLite (ad_id, advertiser, completion_rate, category)
   - Rotation: oldest ads deleted when storage > 200GB
   - Sync: every 6h if online, otherwise on-demand when device connects

3. **GPS + Route Engine**
   - GPS module (u-blox NEO-M8U): reads every 5s, stores (lat, lon, timestamp)
   - Route matching: compare live GPS to known taxi routes (OpenStreetMap OSM data pre-loaded)
   - Local SQLite: last 24h of positions, heatmap aggregations per zone
   - Sync: send hourly batch of anonymized route data to backend (privacy-first)
   - Dead reckoning: if GPS lost, extrapolate from last known route + speed

4. **Cellular Modem Management**
   - Detect network: Vodacom, MTN, Cell C via IMSI
   - Monitor signal strength (RSSI), switch networks if weak
   - Rate limiting: upload in batches during off-peak (23:00-05:00)
   - Local retry: failed syncs queued, retried next session

5. **Local Event Queue (SQLite)**
   ```sql
   CREATE TABLE user_sessions (
     session_id UUID PRIMARY KEY,
     phone_hash TEXT, -- PII-free identifier
     device_id UUID,
     connected_at TIMESTAMP,
     disconnected_at TIMESTAMP,
     wifi_token_issued BOOLEAN,
     data_used_mb INTEGER
   );
   
   CREATE TABLE ad_views (
     view_id UUID PRIMARY KEY,
     session_id UUID REFERENCES user_sessions,
     ad_id UUID,
     advertiser_id UUID,
     watch_duration_seconds INTEGER,
     completed BOOLEAN,
     position_lat FLOAT,
     position_lon FLOAT,
     created_at TIMESTAMP,
     synced_at TIMESTAMP NULL -- NULL until uploaded to backend
   );
   
   CREATE TABLE router_diagnostics (
     id UUID PRIMARY KEY,
     ram_mb_free INTEGER,
     storage_gb_free INTEGER,
     last_online TIMESTAMP,
     cellular_signal_rssi INTEGER,
     gps_fix_quality INTEGER,
     created_at TIMESTAMP
   );
   ```

---

### Layer 3: API Gateway + Message Queue

**Purpose:** Route traffic, enforce auth, decouple services via async messaging.

**Components:**

1. **API Gateway (Kong or Envoy)**
   - Entry point for all client requests
   - Rate limiting (per device ID: 100 req/min)
   - Auth: JWT token validation (signed by Auth Service)
   - Request routing: `/api/commuters/*` → Commuter Service, `/api/ads/*` → Ad Service
   - Load balancing: round-robin across service replicas
   - TLS termination (Let's Encrypt)
   - CORS: mobile app + web dashboard whitelisted

2. **Apache Kafka Cluster**
   - Event streaming backbone
   - Topics:
     - `user.session` (user joins/leaves WiFi)
     - `ad.viewed` (ad completion events)
     - `router.heartbeat` (device health, GPS sync)
     - `router.firmware_update` (OTA deployment)
     - `advertiser.campaign` (new campaign or config change)
     - `analytics.event` (all events for warehouse)
   
   - Partitioning: by `router_id` (same router's events always go to same partition for ordering)
   - Retention: 7 days hot, archive to S3 after
   - Replication factor: 3 (HA across 3 broker nodes)

3. **Redis Cache Layer**
   - Session cache: `session:{user_id}` → JWT + permissions (TTL 24h)
   - Ad metadata: `ads:trending` → top 100 ads by engagement (TTL 1h)
   - Route cache: `routes:hotspots` → high-traffic zones (TTL 6h)
   - Rate limit buckets: `ratelimit:{device_id}` (counter, expires)
   - Geo-fencing: `geofence:nearby` → routers within 5km of commuter

4. **Request Flow**
   ```
   Client → API Gateway (JWT validate) 
          → Rate limit check (Redis) 
          → Route to microservice 
          → Service calls other services + Kafka publish 
          → Response back to client
   ```

---

### Layer 4: Microservices (Core Business Logic)

Each service has:
- Independent PostgreSQL database (no shared DB)
- Horizontal scaling via Kubernetes replicas
- Health checks + auto-restart
- Structured logging (JSON) → ELK stack
- Metrics (Prometheus) → Grafana dashboards

#### 4.1 Auth Service (Node.js)
**Responsibility:** User authentication, JWT issuance, OAuth2 integration.

**Endpoints:**
- `POST /auth/otp/request` — Send SMS OTP to phone (commuter signup)
- `POST /auth/otp/verify` — Verify OTP, return JWT
- `POST /auth/refresh` — Refresh expired JWT
- `POST /auth/logout` — Revoke session

**Database:**
```sql
CREATE TABLE users (
  id UUID PRIMARY KEY,
  phone_hash TEXT UNIQUE, -- hashed + salted
  phone_last_4 TEXT, -- for display
  created_at TIMESTAMP,
  last_login TIMESTAMP,
  verified BOOLEAN
);

CREATE TABLE sessions (
  id UUID PRIMARY KEY,
  user_id UUID REFERENCES users,
  jwt_token TEXT,
  device_id TEXT,
  expires_at TIMESTAMP,
  created_at TIMESTAMP
);

CREATE TABLE advertisers (
  id UUID PRIMARY KEY,
  company_name TEXT,
  api_key TEXT (hashed),
  secret_key TEXT (hashed),
  tier ENUM('starter', 'pro', 'enterprise'),
  created_at TIMESTAMP
);
```

**Security:**
- Phone numbers: hash with bcrypt (no plaintext storage)
- OTP: 6-digit, valid 10 min, rate-limited (3 attempts/hour)
- JWT: RS256 (RSA private key on Auth Service, public key on other services)
- API keys for advertisers: rotate every 90 days

---

#### 4.2 Ad Service (Go)
**Responsibility:** Ad inventory, selection, targeting, completion tracking.

**Core Operations:**
- Advertisers upload video/image assets (compressed, S3 storage)
- AI-driven selection: given commuter (location, history), return best ad
- Track impressions, completions, engagement

**Database:**
```sql
CREATE TABLE campaigns (
  id UUID PRIMARY KEY,
  advertiser_id UUID,
  name TEXT,
  budget_cents BIGINT,
  status ENUM('draft', 'active', 'paused', 'ended'),
  start_date DATE,
  end_date DATE,
  geo_zones GEOMETRY[], -- PostGIS polygons (e.g., CBD, Bellville)
  target_age_min INTEGER,
  target_age_max INTEGER,
  created_at TIMESTAMP
);

CREATE TABLE ads (
  id UUID PRIMARY KEY,
  campaign_id UUID REFERENCES campaigns,
  title TEXT,
  media_url TEXT (S3 path),
  duration_seconds INTEGER,
  completion_rate FLOAT, -- e.g., 0.75 = 75%
  views_total BIGINT,
  created_at TIMESTAMP
);

CREATE TABLE advertiser_inventory (
  id UUID PRIMARY KEY,
  advertiser_id UUID,
  quantity_slots INTEGER, -- how many impressions they bought
  remaining_slots INTEGER,
  cost_per_view_cents INTEGER,
  router_ids UUID[] -- which routers get these ads
);

CREATE TABLE ad_completions (
  id UUID PRIMARY KEY,
  ad_id UUID REFERENCES ads,
  user_id UUID,
  router_id UUID,
  duration_watched_seconds INTEGER,
  completed BOOLEAN,
  lat FLOAT,
  lon FLOAT,
  watched_at TIMESTAMP
);
```

**Selection Algorithm:**
```
Given: commuter_id, router_id, location (lat, lon)

1. Get advertiser inventory for this router
   (routers are sold to specific advertisers)

2. Filter campaigns:
   - Status = 'active'
   - Date in range [start_date, end_date]
   - Geo zone contains commuter location
   - Remaining slots > 0

3. Score each ad:
   - Completion rate (higher is better)
   - Advertiser spend (fill budget first)
   - Recency (avoid repeating same ad < 1h)
   - Category diversity (show variety)

4. Return top ad by score
5. Publish ad_served event to Kafka
```

**Revenue Model:**
- Advertiser pays per view (CPV): e.g., R0.50/view
- Commuter unlocks data: 50MB per ad (once per 24h)
- Service takes 30% cut, rest to router operator (taxi company)

---

#### 4.3 Geo Service (Go)
**Responsibility:** Route tracking, real-time vehicle location, proximity queries.

**Core Data:**
- Routes (pre-loaded from OpenStreetMap): Bellville → Cape Town CBD, etc.
- Router locations (updated every 10 min from GPS sync)
- Commuter location queries (where are vehicles near me?)

**Database:**
```sql
CREATE TABLE routes (
  id UUID PRIMARY KEY,
  name TEXT, -- "Bellville-CBD Express"
  start_point GEOMETRY(Point),
  end_point GEOMETRY(Point),
  waypoints GEOMETRY(LineString), -- OSM path
  distance_km FLOAT,
  created_at TIMESTAMP
);

CREATE TABLE router_locations (
  id BIGSERIAL PRIMARY KEY,
  router_id UUID,
  lat FLOAT,
  lon FLOAT,
  accuracy_m INTEGER,
  route_id UUID,
  heading_degrees FLOAT,
  speed_kmh FLOAT,
  recorded_at TIMESTAMP,
  synced_at TIMESTAMP
);

-- Partitioned by month for time-series queries
CREATE TABLE router_locations_2025_01 PARTITION OF router_locations
  FOR VALUES FROM ('2025-01-01') TO ('2025-02-01');

CREATE TABLE route_heatmaps (
  id BIGSERIAL PRIMARY KEY,
  route_id UUID,
  zone_geohash TEXT, -- geohash precision 6 (~1.2km cells)
  traffic_density INTEGER, -- 1-100 scale
  peak_hour SMALLINT, -- 0-23
  recorded_date DATE,
  updated_at TIMESTAMP
);
```

**API Endpoints:**
- `GET /geo/nearby?lat=X&lon=Y&radius_m=2000` → routers within 2km
- `GET /geo/route/:id/heatmap` → density map for a route
- `GET /geo/routes` → all available routes (for commuter map UI)

**Real-Time Updates:**
- WebSocket endpoint: `/geo/ws`
- Commuter app connects, subscribes to route IDs they care about
- Router pushes location every 30s → broadcast to subscribed clients
- Backend: Redis Pub/Sub routes messages, Kafka streams archive to TimescaleDB

---

#### 4.4 Device Service (Node.js)
**Responsibility:** Router management, firmware deployment, remote config.

**Database:**
```sql
CREATE TABLE routers (
  id UUID PRIMARY KEY,
  mac_address TEXT UNIQUE,
  serial_number TEXT UNIQUE,
  advertiser_id UUID REFERENCES advertisers,
  firmware_version TEXT,
  location TEXT, -- "Taxi Line A", "Bus Route 23"
  last_heartbeat TIMESTAMP,
  battery_percent INTEGER,
  status ENUM('online', 'offline', 'updating'),
  installed_date TIMESTAMP,
  created_at TIMESTAMP
);

CREATE TABLE firmware_versions (
  id UUID PRIMARY KEY,
  version_name TEXT, -- "v1.2.3"
  changelog TEXT,
  download_url TEXT (S3),
  file_size_mb INTEGER,
  checksum_sha256 TEXT,
  released_at TIMESTAMP,
  created_at TIMESTAMP
);

CREATE TABLE firmware_deployments (
  id UUID PRIMARY KEY,
  router_id UUID REFERENCES routers,
  firmware_version_id UUID,
  status ENUM('pending', 'downloading', 'installing', 'success', 'failed'),
  error_message TEXT,
  attempts INTEGER,
  started_at TIMESTAMP,
  completed_at TIMESTAMP
);

CREATE TABLE device_config (
  id UUID PRIMARY KEY,
  router_id UUID,
  config_key TEXT,
  config_value JSONB, -- e.g., {"ad_cache_size_gb": 200, "gps_poll_interval_s": 5}
  active_from TIMESTAMP,
  created_at TIMESTAMP
);
```

**OTA (Over-The-Air) Update Flow:**
1. Admin uploads new firmware to S3
2. Device Service stores metadata + URL
3. Router polls `/device/firmware/check` every 1h
4. If new version available: download to `/tmp`, verify SHA256, swap + reboot
5. On next heartbeat, report firmware_version
6. Backend marks deployment as 'success'

**Remote Config:**
- Routers fetch config on startup + every 12h
- Config pushed via `/device/config/update` endpoint
- Examples:
  - `ad_cache_size`: increase to 256GB for high-traffic routers
  - `gps_poll_interval`: adjust GPS frequency based on vehicle speed
  - `sync_interval`: faster sync for urban (more bandwidth) vs rural

---

#### 4.5 Analytics Service (Node.js + Go)
**Responsibility:** Event aggregation, metrics computation, dashboard data.

**Data Pipeline:**
1. Kafka consumer reads from `ad.viewed`, `user.session`, `router.heartbeat`
2. Aggregate: count impressions, track engagement, compute revenue
3. Store in TimescaleDB (time-series optimized)
4. Materialize common queries (dashboards) in PostgreSQL (hourly refresh)

**Key Metrics:**
```sql
CREATE TABLE ad_metrics_hourly (
  id BIGSERIAL PRIMARY KEY,
  ad_id UUID,
  advertiser_id UUID,
  hour TIMESTAMP, -- truncated to hour
  impressions BIGINT,
  completions BIGINT,
  revenue_cents BIGINT,
  avg_watch_seconds FLOAT
);

CREATE TABLE router_metrics_hourly (
  id BIGSERIAL PRIMARY KEY,
  router_id UUID,
  hour TIMESTAMP,
  unique_users BIGINT,
  total_sessions BIGINT,
  data_served_gb FLOAT,
  gps_points_recorded BIGINT,
  route_id UUID
);

CREATE TABLE geo_heatmap_hourly (
  id BIGSERIAL PRIMARY KEY,
  geohash TEXT,
  hour TIMESTAMP,
  user_count BIGINT,
  ads_served BIGINT,
  route_ids UUID[]
);
```

**Advertiser Dashboard Queries:**
- CPM (cost per 1000 impressions)
- CPC (cost per completion)
- ROI by campaign
- Geo performance (which routes perform best)
- Time-of-day patterns (peak viewing hours)

---

#### 4.6 Billing Service (Node.js)
**Responsibility:** Invoice generation, payment processing, reconciliation.

**Database:**
```sql
CREATE TABLE advertiser_transactions (
  id UUID PRIMARY KEY,
  advertiser_id UUID,
  transaction_type ENUM('campaign_spend', 'refund', 'credit'),
  amount_cents BIGINT,
  currency TEXT, -- ZAR
  reference TEXT, -- e.g., "campaign_id:xyz"
  status ENUM('pending', 'completed', 'failed'),
  created_at TIMESTAMP
);

CREATE TABLE invoices (
  id UUID PRIMARY KEY,
  advertiser_id UUID,
  period_start DATE,
  period_end DATE,
  total_impressions BIGINT,
  total_revenue_cents BIGINT,
  tax_cents BIGINT,
  status ENUM('draft', 'sent', 'paid', 'overdue'),
  issued_at TIMESTAMP,
  due_at TIMESTAMP
);

CREATE TABLE router_revenue_share (
  id UUID PRIMARY KEY,
  router_id UUID,
  period_start DATE,
  period_end DATE,
  gross_revenue_cents BIGINT,
  platform_fee_cents BIGINT, -- 30%
  router_share_cents BIGINT, -- 70%
  payment_status ENUM('pending', 'processed'),
  created_at TIMESTAMP
);
```

**Monthly Workflow:**
1. Query Analytics Service for all ad completions in period
2. Calculate advertiser charges: sum(completions) × CPV
3. Calculate router revenue: advertiser charges × 70%
4. Generate invoices (PDFs sent via email)
5. Track payment status (webhook from Paystack/Stripe)

---

#### 4.7 Sync Engine (Node.js)
**Responsibility:** Offline event synchronization from routers to backend.

**Two-Way Sync Flow:**

**Router → Backend (Upload):**
1. Router accumulates events in local SQLite (ad_views, sessions)
2. When online (cellular/WiFi detected), trigger sync
3. POST to `/sync/upload` with batch:
   ```json
   {
     "router_id": "uuid",
     "events": [
       {
         "type": "ad_viewed",
         "ad_id": "uuid",
         "user_phone_hash": "hash",
         "duration_seconds": 45,
         "completed": true,
         "lat": -33.93, "lon": 18.42,
         "timestamp": "2025-04-09T14:30:00Z"
       }
     ],
     "routes": [
       {"lat": -33.93, "lon": 18.42, "timestamp": "...", "speed_kmh": 40}
     ]
   }
   ```
4. Backend Sync Service:
   - Validates events (check ad exists, router is authorized)
   - Deduplicates (use idempotent keys)
   - Publishes to Kafka
   - Returns `{"status": "ok", "synced_count": 42}`
5. Router marks synced events, deletes from local queue

**Backend → Router (Ad Cache + Config):**
1. Router polls `/sync/pull` every 6h
2. Backend returns:
   ```json
   {
     "ads_to_cache": [
       {
         "ad_id": "uuid",
         "download_url": "s3://...",
         "size_mb": 2.5,
         "priority": 1
       }
     ],
     "config_updates": {
       "ad_cache_size_gb": 250,
       "gps_poll_interval_s": 5
     }
   }
   ```
3. Router downloads ads in background, extracts config

**Conflict Resolution:**
- Events are immutable once synced (no updates)
- If duplicate detected (same ad_id + user + timestamp), take first
- GPS points: merge by timestamp, deduplicate within 10s window

**Database:**
```sql
CREATE TABLE sync_batches (
  id UUID PRIMARY KEY,
  router_id UUID,
  event_count INTEGER,
  bytes_uploaded BIGINT,
  uploaded_at TIMESTAMP,
  processed_at TIMESTAMP
);

CREATE TABLE sync_failures (
  id UUID PRIMARY KEY,
  router_id UUID,
  error_message TEXT,
  retry_count INTEGER,
  last_retry TIMESTAMP,
  created_at TIMESTAMP
);
```

---

#### 4.8 Notification Service (Node.js)
**Responsibility:** Push notifications, email, SMS alerts.

**Use Cases:**
- Commuter: "New high-speed internet available near you!"
- Advertiser: "Your campaign has 1000 impressions!"
- Admin: "Router offline for 6h"

**Integration:**
- Firebase Cloud Messaging (FCM) for mobile push
- SendGrid for email
- AWS SNS for SMS

---

### Layer 5: Data & Infrastructure

#### 5.1 Databases

**PostgreSQL (Primary Transactional)**
- User profiles, sessions, campaigns, ads, transactions
- Replication: streaming replication to standby (hot backup)
- Backups: daily snapshots to S3, retention 30 days
- Connection pooling: PgBouncer (100 max connections)
- Indexes: on frequently queried columns (user_id, router_id, created_at)

**TimescaleDB (Time-Series Data)**
- Router metrics, GPS tracks, ad performance over time
- Hypertable: auto-partitions by 1 day for easy pruning
- Compression: transparent compression of old data (> 7 days)
- Queries: GROUP BY hour/day to compute trends
- Retention: 1 year hot, archive older to S3

**Redis (Cache + Sessions)**
- Session tokens (TTL 24h)
- Rate limit buckets (TTL 1h)
- Trending ads (TTL 1h)
- Geofence queries (cached 5 min)
- Cluster mode: 6 nodes (3 primary + 3 replica), sharded

**Elasticsearch (Analytics + Search)**
- Full-text search: ad titles, advertiser names
- Aggregations: facets (by category, location, date)
- Real-time dashboards (5s refresh)
- Retention: 30 days hot, older to cold storage (S3)

#### 5.2 Object Storage

**AWS S3 / Google Cloud Storage**
- Ad assets (videos, images): bucket `wifi-ads-media/`
- Firmware binaries: bucket `wifi-firmware/`
- Backups: PostgreSQL dumps, Elasticsearch snapshots
- Analytics exports: Parquet files for data warehouse
- Lifecycle policy: delete incomplete uploads after 24h

#### 5.3 Monitoring & Logging

**Prometheus + Grafana**
- Metrics:
  - Service latency (p50, p95, p99)
  - Error rates (4xx, 5xx)
  - Active connections
  - Kafka lag
  - Database pool usage
- Alerting: PagerDuty for critical (> 5% error rate, > 1s latency)

**ELK Stack (Elasticsearch + Logstash + Kibana)**
- All services log JSON to stdout
- Logstash parses, enriches, sends to Elasticsearch
- Kibana dashboards: search logs by service, error type, timestamp
- Retention: 30 days hot, 6 months cold

---

## 3. TECHNOLOGY STACK

### Backend
| Component | Tech | Rationale |
|-----------|------|-----------|
| API Gateway | Kong (API Gateway) | Rate limiting, auth, routing |
| Message Queue | Apache Kafka | High throughput, distributed, replay events |
| Auth Service | Node.js + Express | Fast JWT issuance, stateless |
| Ad Service | Go | High concurrency, CPU efficient |
| Geo Service | Go + PostGIS | Spatial queries, fast geofencing |
| Device Service | Node.js | File uploads (firmware), config management |
| Analytics | Node.js + TimescaleDB | Event aggregation, time-series |
| Billing | Node.js | Transactions, invoice generation |
| Sync Engine | Node.js | Batch processing, conflict resolution |
| Web Framework | Express.js | Lightweight, middleware ecosystem |
| ORM | Prisma (Node.js), sqlc (Go) | Type-safe SQL, migrations |
| Async Jobs | Bull (Node.js), temporal.io | Delayed tasks, retries, workflows |

### Frontend
| Component | Tech | Rationale |
|-----------|------|-----------|
| Commuter App | React Native | iOS/Android, offline-first SQLite |
| Web Dashboard | React 18 + Redux | Real-time metrics, campaign management |
| Admin Portal | Next.js | Server-side rendering, API routes |
| Maps | Mapbox GL | Vector tiles, real-time layer |
| Video Player | Shaka Player | HLS streaming, offline cache support |

### Infrastructure
| Component | Tech | Rationale |
|-----------|------|-----------|
| Orchestration | Kubernetes (GKE / EKS) | Auto-scaling, rolling updates, HA |
| Container Registry | Docker Hub / GCR | Image storage, versioning |
| CI/CD | GitHub Actions | Tests, builds, auto-deploy to staging/prod |
| Monitoring | Prometheus + Grafana | Metrics, alerting, dashboards |
| Logging | ELK Stack | Log aggregation, debugging |
| Secrets Management | HashiCorp Vault | API keys, database credentials |
| Networking | Cloudflare | DDoS protection, caching, DNS |

### South Africa Specifics
| Requirement | Solution |
|-------------|----------|
| Payment Processing | Paystack / Stripe (support ZAR) |
| Compliance (POPIA) | Data retention policies, user consent flows |
| Mobile Networks | Multi-carrier support (Vodacom, MTN, Cell C) |
| Low Bandwidth | Adaptive bitrate streaming, compression |
| Power Constraints | Router firmware optimized, sleep modes |

---

## 4. DATA FLOW (END-TO-END)

### Scenario: Commuter Watches Ad, Unlocks Data

```
1. COMMUTER JOINS WIFI
   ├─ Phone auto-connects to router SSID
   ├─ Captive portal: redirects to login screen
   └─ User enters phone number, receives OTP via SMS

2. OTP VERIFICATION (Router Offline Mode)
   ├─ Router stores OTP attempt locally (SQLite)
   ├─ If online: validate against Auth Service API
   ├─ If offline: approve locally (verify on next sync)
   └─ Session token issued (JWT)

3. ROUTER SELECTS AD
   ├─ If online:
   │  ├─ Router sends: router_id, user_location, history_hash
   │  ├─ Ad Service returns best ad (based on geo + inventory)
   │  └─ Ad downloaded from S3, cached locally
   └─ If offline:
      ├─ Serve most recent ad from local cache
      └─ Quality score: 0 (will be overridden on next sync)

4. COMMUTER WATCHES AD (Portal UI)
   ├─ In-app video player (React Native)
   ├─ Track: watch_duration, completion, engagement
   ├─ If online: emit ad_viewed event to Kafka immediately
   └─ If offline: queue event locally (SQLite ad_views table)

5. DATA UNLOCK
   ├─ On completion: issue WiFi token (valid 24h, 50MB)
   ├─ Token stored in captive portal auth table
   └─ User browses internet (bandwidth tracked)

6. OFFLINE EVENT QUEUE
   ├─ Router detects online (Vodacom/MTN signal)
   ├─ Triggers sync process
   ├─ POSTs batch of events to /sync/upload
   └─ On success: deletes from local queue

7. BACKEND EVENT PROCESSING
   ├─ Sync Service validates batch
   ├─ Publishes to Kafka topics:
   │  ├─ ad.viewed (triggers billing, analytics)
   │  ├─ router.heartbeat (triggers health check)
   │  └─ analytics.event (dumped to warehouse)
   └─ Returns status to router

8. DOWNSTREAM PROCESSING
   ├─ Analytics consumer:
   │  ├─ Counts impressions per ad/hour
   │  ├─ Stores in TimescaleDB
   │  └─ Updates Advertiser Dashboard (real-time)
   ├─ Billing consumer:
   │  ├─ Accumulates spend
   │  └─ Monthly invoice generation
   └─ Geo consumer:
      ├─ Stores route heatmap
      └─ Updates commuter map UI (WebSocket)

9. ADVERTISER DASHBOARD
   ├─ Queries Analytics tables
   ├─ Displays: impressions, CPM, completion rate
   ├─ Maps: heatmaps of where ads performed best
   └─ Breakdown: by route, time-of-day, audience segment
```

---

## 5. OFFLINE-FIRST SYNC STRATEGY

### Problem: Intermittent Connectivity
- Taxis lose signal entering tunnels, quiet zones
- Events must not be lost
- Backend must eventually receive all data

### Solution Architecture

**Router Local Storage (Persistent):**
```
/data/
├─ events.db (SQLite)
│  ├─ user_sessions (metadata about who used WiFi)
│  ├─ ad_views (every ad watched, with timestamp, location)
│  └─ gps_tracks (24h of GPS breadcrumbs)
├─ ad_cache/ (video/image files)
│  ├─ ad_uuid_1.h264
│  ├─ ad_uuid_2.h264
│  └─ metadata.json
└─ sync_state.json
   └─ last_sync_ts, last_ad_cache_update
```

**Sync Trigger Logic:**
```javascript
// Router firmware daemon
const checkConnectivity = async () => {
  const online = await hasInternetConnection();
  const lastSync = await getLastSyncTime();
  const queuedEvents = await countUnsyncedEvents();

  if (online && (queuedEvents > 100 || lastSync > 6h)) {
    await triggerSync();
  }
};

setInterval(checkConnectivity, 5 * 60 * 1000); // every 5 min
```

**Sync Algorithm:**
```python
async def sync():
    # 1. Prepare upload batch
    unsync_ad_views = db.query("SELECT * FROM ad_views WHERE synced_at IS NULL")
    unsync_sessions = db.query("SELECT * FROM user_sessions WHERE synced_at IS NULL")
    gps_tracks = db.query("SELECT * FROM gps_tracks WHERE synced_at IS NULL LIMIT 10000")
    
    batch = {
        "router_id": ROUTER_ID,
        "timestamp": now(),
        "events": [
            {
                "type": "ad_viewed",
                "ad_id": view.ad_id,
                "user_id_hash": hash(view.user_id),
                "duration": view.duration,
                "location": {"lat": view.lat, "lon": view.lon},
                "timestamp": view.created_at
            }
            for view in unsync_ad_views
        ],
        "gps_tracks": gps_tracks,
        "diagnostics": {
            "battery": getBatteryPercent(),
            "storage_free_gb": getDiskFree(),
            "ram_free_mb": getRamFree(),
            "uptime_hours": getUptime()
        }
    }
    
    # 2. POST to backend with retry
    try:
        response = await http.post(
            "https://api.wifiads.local/sync/upload",
            json=batch,
            timeout=30,
            headers={"X-Router-Auth": ROUTER_AUTH_TOKEN}
        )
        
        if response.status == 200:
            # 3. Mark synced
            db.execute("""
                UPDATE ad_views SET synced_at = now() 
                WHERE id IN (?)
            """, [view.id for view in unsync_ad_views])
            
            db.execute("""
                UPDATE user_sessions SET synced_at = now() 
                WHERE id IN (?)
            """, [session.id for session in unsync_sessions])
            
            # 4. Pull ads to cache
            config = response.json()["ads_to_cache"]
            await downloadAdCache(config)
            
            logger.info(f"Sync success: {len(unsync_ad_views)} views, {len(gps_tracks)} GPS points")
    
    except HTTPError as e:
        logger.error(f"Sync failed: {e}. Will retry next cycle.")
        # Events stay in queue, retry later
```

**Conflict Resolution:**
- **Duplicates:** If backend receives same ad_view twice (same router_id + ad_id + timestamp), take first
- **Ordering:** Events within same batch preserve order via timestamp, but batches can arrive out-of-order
- **Missing events:** Router heartbeat includes "last synced event count" — if mismatch, manual review

**Bandwidth Optimization:**
```
- Ad views: ~200 bytes/event × 10000 daily users × 2 ads = 4MB/day
- GPS tracks: ~50 bytes/point × 500 points/day = 25KB/day
- Compression: gzip reduces to ~10% size

→ Total: ~500KB compressed per router per day
→ Upload during night (23:00-05:00) to avoid peak traffic
```

---

## 6. SECURITY CONSIDERATIONS

### 6.1 Data Privacy & POPIA Compliance (South Africa)

**Phone Numbers:**
- Hash + salt with bcrypt (10+ rounds)
- Never log plaintext
- Deleted after 1 year (retention policy)

**Location Data:**
- GPS points: store with 100m granularity (not precise lat/lon)
- Aggregate heatmaps only (not individual traces)
- User consent: shown on first app launch
- Right to deletion: commuter can request removal

**User Consent:**
```
On app open:
"This app uses GPS to:
 - Recommend nearby vehicles
 - Help advertisers reach commuters efficiently
 
Your location is:
- Used anonymously (hashed)
- Never sold to third parties
- Deleted after 30 days

☑ I agree"
```

### 6.2 Authentication & Authorization

**JWT Token Structure:**
```
Header: { "alg": "RS256", "typ": "JWT" }
Payload: {
  "sub": "user_id_uuid",
  "aud": "commuter_app",
  "iat": 1649540000,
  "exp": 1649626400,
  "scopes": ["read:balance", "write:watch_ads"],
  "device_id": "device_hash",
  "phone_hash": "bcrypt_hash"
}
Signature: RS256(private_key)
```

**API Key for Advertisers:**
- Generate 32-char random key
- Store bcrypt hash only
- Rotate every 90 days
- Rate limit per key (1000 req/hour)

**OAuth2 for Third-Party Integrations:**
- Auth Code flow (not Implicit)
- Redirect URI whitelist
- Refresh tokens: 30-day expiry

### 6.3 Router Security

**Firmware Verification:**
```
On OTA update:
1. Download firmware file
2. Verify SHA256 checksum against known-good value
3. Check GPG signature (signed by Anthropic key)
4. On verification fail: abort, log error, retry next cycle
```

**Local Encryption:**
```
SQLite database (events.db):
- Encrypted with SQLCipher (AES-256)
- Key: derived from router MAC address + secret
- Prevents physical access exploitation
```

**Network Security:**
```
Router → API:
- TLS 1.3, CA-verified
- Client certificate (router-specific mTLS)
- Hostname verification

Captive Portal:
- Serve over HTTPS (self-signed cert, pinned in app)
- CSRF token for form submissions
- Rate limit login attempts (3/hour/IP)
```

### 6.4 Backend API Security

**Rate Limiting:**
```
Tier 1 (Commuter App):
- 100 req/min per device_id
- 10 uploads/hour per router_id

Tier 2 (Advertiser Dashboard):
- 1000 req/min per api_key
- Burst: 100 req (token bucket)

Tier 3 (Admin Portal):
- Unlimited (internal only, IP whitelisted)
```

**Input Validation:**
```
All endpoints validate:
- Phone: E.164 format
- Location: valid lat/lon, within SA bounds
- Video duration: 5-120 seconds
- Budget: > 0, < 1,000,000 ZAR
```

**XSS Protection:**
```
React components:
- Never use dangerouslySetInnerHTML()
- Always escape dynamic content
- Content-Security-Policy headers

API responses:
- Never include user input in error messages
- Generic error: "Invalid request" (no hints)
```

---

## 7. DEPLOYMENT & OPERATIONS

### 7.1 Infrastructure Setup (Kubernetes)

**Cluster Configuration:**
```yaml
# GKE cluster in South Africa region (sa-north1)
gcloud container clusters create wifiads-prod \
  --region=sa-north1 \
  --num-nodes=3 \
  --machine-type=n2-standard-4 \
  --enable-autoscaling \
  --min-nodes=3 \
  --max-nodes=20 \
  --enable-logging \
  --enable-monitoring

# Node pools for different workloads
kubectl create nodepool compute --machine-type=n2-highmem-8 # for Go services
kubectl create nodepool cache --machine-type=n2-highmem-16 # for Redis cluster
```

**Deployment Manifests (Helm Charts):**
```
charts/
├─ auth-service/
│  ├─ values.yaml (replicas: 3, image: auth:1.2.3)
│  └─ templates/ (deployment, service, hpa)
├─ ad-service/
├─ geo-service/
├─ postgres/
│  ├─ values.yaml (replicas: 2, primary + standby)
│  └─ PersistentVolumeClaim (100GB SSD)
├─ redis/
│  ├─ values.yaml (replicas: 6, sentinel mode)
│  └─ ConfigMap (redis.conf)
├─ kafka/
│  └─ StatefulSet (3 brokers)
└─ monitoring/
   └─ Prometheus + Grafana
```

### 7.2 CI/CD Pipeline (GitHub Actions)

**Workflow: Build → Test → Deploy**
```yaml
name: Deploy Ad Service
on: push

jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v2
      - name: Run tests
        run: npm test -- --coverage
      - name: Build Docker image
        run: docker build -t gcr.io/wifiads/ad-service:${{ github.sha }} .
      - name: Push to GCR
        run: docker push gcr.io/wifiads/ad-service:${{ github.sha }}
      - name: Deploy to staging
        run: |
          helm upgrade ad-service ./charts/ad-service \
            --set image.tag=${{ github.sha }} \
            --namespace=staging
      - name: Run smoke tests
        run: npm run test:smoke -- https://staging-api.wifiads.local
      - name: Deploy to production
        if: github.ref == 'refs/heads/main'
        run: |
          helm upgrade ad-service ./charts/ad-service \
            --set image.tag=${{ github.sha }} \
            --namespace=production
```

### 7.3 Monitoring & Alerting

**Key Metrics to Monitor:**
```
Service Level Objectives (SLOs):
- Availability: 99.95% (max 22 min/month downtime)
- Latency: p99 < 500ms for commuter API
- Error rate: < 0.1% of requests

Alerts (PagerDuty):
- Kafka lag > 5 min → SEV2 (might lose events)
- Database replication lag > 1s → SEV2
- CPU > 85% for 5 min → SEV3 (scale up)
- Error rate > 5% → SEV2
- Router offline > 2h → SEV3 (manual investigation)
```

### 7.4 Disaster Recovery

**Backup Strategy:**
```
Database:
- Continuous replication (hot standby in different region)
- Daily snapshots to S3 (retention: 30 days)
- RTO: 1 min (failover to standby)
- RPO: 10 sec (streaming replication)

S3 (ad media):
- Cross-region replication (to us-central1)
- Versioning enabled (recover from accidental delete)

Kafka:
- Replication factor: 3
- Topics archived to S3 (7-day retention)
- Broker failure: automatic leader election
```

**Runbooks:**
- Database failover (promote standby to primary)
- Service recovery (restart pod, check logs)
- Router re-provisioning (remote wipe + re-image)
- Incident post-mortem (blameless, focus on process)

---

## 8. PERFORMANCE & SCALABILITY

### 8.1 Capacity Planning

**Target Users:**
- Year 1: 100K commuters
- Year 2: 1M commuters
- Year 3: 5M commuters

**Peak Load:**
```
Assuming:
- 1M concurrent commuters
- 10% watch ads during peak hour (7-9 AM)
- = 100K concurrent ad viewers
- Average ad duration: 45 seconds
- Requests/sec = 100K / 45 = 2.2K req/sec

Per service:
- Ad Service: 2.2K req/sec × 100ms = 220 cores needed
- Auth Service: 10 req/sec (JWT overhead minimal)
- Geo Service: 500 req/sec (location lookups)
```

**Database Load:**
```
Write QPS:
- Ad views: 2.2K/sec
- GPS points: 100K routers × 0.2 points/sec = 20K/sec
- → Total: 22K writes/sec

Read QPS (dashboards):
- Analytics queries: 100 concurrent dashboards × 10 req/min = 17 req/sec
- → Low compared to writes, use read replicas for reporting
```

### 8.2 Optimization Strategies

**Caching:**
```
Redis cache hierarchy:
1. Session tokens (TTL 24h)
2. Ad metadata (TTL 1h)
3. Route heatmaps (TTL 6h)
4. Geo queries (TTL 5 min)

Cache hit rates: aim for > 90% on warm data
Invalidation: on write, invalidate related keys
```

**Database Optimization:**
```
Indexes:
- ad_views(router_id, created_at) — for router-specific queries
- routers(status, last_heartbeat) — for online/offline detection
- campaigns(advertiser_id, status) — for advertiser dashboard

Partitioning:
- ad_views partitioned by router_id (1000s partitions)
- router_locations partitioned by month (time-series)
→ Faster queries, easier pruning of old data

Read replicas:
- 2 async replicas for analytics
- Direct analytics queries to replicas (stale data OK)
```

**Queue Optimization:**
```
Kafka:
- Batch size: 10MB or 1 sec (whichever first)
- Compression: snappy (60% size reduction)
- Retention: 7 days hot (aggressive pruning)
- Partitions: 10 × num_services (allow parallelism)
```

---

## 9. ROLLOUT PLAN (6 MONTHS)

### Phase 1: MVP (Month 1-2)
- Core services: Auth, Ad, Device, Sync
- Pilot: 10 routers, 5K commuters
- Advertiser portal: manual campaign creation
- Manual router provisioning

### Phase 2: Scale (Month 3)
- Enable Geo Service (real-time tracking)
- Self-serve advertiser onboarding
- Automated router firmware updates
- Real-time dashboard

### Phase 3: Optimization (Month 4-5)
- Machine learning: better ad targeting
- Advanced analytics (cohort analysis)
- A/B testing framework
- Router hardware v2 (lower cost)

### Phase 4: Full Launch (Month 6)
- 1000+ routers across Western Cape
- Open marketplace for smaller advertisers
- Commuter referral program
- Revenue sharing with taxi operators

---

## 10. COST ESTIMATE (Annual)

| Category | Cost (ZAR) | Notes |
|----------|-----------|-------|
| Cloud (GKE, managed DB, storage) | R500K | 100 GB/month data, 1000 vCPU-hours/day |
| Routers (hardware) | R5M | 1000 routers @ R5K each |
| Cellular (Vodacom/MTN data) | R2M | 1000 routers × 500MB/month |
| Development (engineers) | R8M | 8 engineers @ R100K/month |
| Operations (support, monitoring) | R2M | 2 ops engineers, tooling |
| Third-party (payments, SMS, email) | R500K | Paystack, SendGrid, AWS SNS |
| **Total Year 1** | **R18M** | Includes pilot + launch |

---

## 11. NEXT STEPS

1. **Prototype Router Firmware** (2 weeks)
   - Build OpenWrt image with captive portal + offline cache
   - Test on hardware with real commuter data

2. **Implement Core Backend** (4 weeks)
   - Auth Service, Ad Service, Sync Engine
   - Kafka topic schema design
   - Database migrations

3. **Mobile App MVP** (4 weeks)
   - React Native setup (iOS/Android)
   - WiFi auto-connect, captive portal integration
   - Offline SQLite sync

4. **Pilot Deployment** (2 weeks)
   - Install 10 routers in taxi ranks
   - Onboard 5K beta commuters
   - Collect feedback, fix critical bugs

5. **Scale & Hardening** (Ongoing)
   - Security audit (penetration testing)
   - Load testing (K6, Gatling)
   - POPIA compliance audit
   - Route optimization with ML
