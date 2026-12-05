# Deployment & Implementation Guide
## WiFi + Ads Platform for Western Cape

---

## PHASE 0: PRE-LAUNCH (Week 1-2)

### 0.1 Infrastructure Setup

**Cloud Provider Selection:** GCP (Google Cloud Platform)
- Region: `us-east1` (closest to South Africa, low latency)
- Alternative: AWS `af-south-1` (Johannesburg) if available
- Backup: Heroku or DigitalOcean (easier to scale, worse pricing)

**GCP Project Setup:**
```bash
# Create project
gcloud projects create wifiads-prod --name="WiFi Ads Platform"
gcloud config set project wifiads-prod

# Enable required APIs
gcloud services enable \
  container.googleapis.com \
  compute.googleapis.com \
  storage-api.googleapis.com \
  sql-component.googleapis.com \
  cloudkms.googleapis.com \
  secretmanager.googleapis.com

# Create service account for CI/CD
gcloud iam service-accounts create github-actions \
  --display-name="GitHub Actions Deployment"
gcloud projects add-iam-policy-binding wifiads-prod \
  --member=serviceAccount:github-actions@wifiads-prod.iam.gserviceaccount.com \
  --role=roles/container.developer
```

### 0.2 Database Setup

**CloudSQL PostgreSQL (Primary):**
```bash
gcloud sql instances create wifiads-prod-db \
  --database-version=POSTGRES_15 \
  --tier=db-custom-4-16384 \
  --region=us-east1 \
  --availability-type=REGIONAL \
  --backup-start-time=01:00 \
  --transaction-log-retention-days=7

# Create read replica for analytics
gcloud sql instances create wifiads-prod-db-replica \
  --master-instance-name=wifiads-prod-db \
  --region=us-east1
```

**Initialize Databases:**
```sql
-- Run on primary instance
CREATE DATABASE wifiads_prod;
CREATE USER prod_api WITH PASSWORD '{generated_password}';
ALTER DATABASE wifiads_prod OWNER TO prod_api;

-- Extensions
CREATE EXTENSION postgis;
CREATE EXTENSION timescaledb;
CREATE EXTENSION pg_trgm; -- for full-text search

-- Run migrations (handled by Flyway/Liquibase)
```

**TimescaleDB Setup (in CloudSQL):**
```sql
SELECT create_hypertable('router_metrics_hourly', 'hour', 
  if_not_exists => TRUE);
SELECT create_hypertable('router_locations', 'recorded_at',
  if_not_exists => TRUE);

-- Enable compression for data > 7 days
SELECT add_compression_policy('router_metrics_hourly',
  INTERVAL '7 days');
```

### 0.3 Redis Cluster Setup

**GCP Memorystore for Redis:**
```bash
gcloud redis instances create wifiads-cache \
  --size=8 \
  --region=us-east1 \
  --tier=standard \
  --redis-version=7.0
```

**High-Availability Setup:**
```bash
# Cluster mode (3 master + 3 replica nodes)
gcloud redis instances create wifiads-cache-cluster \
  --size=16 \
  --region=us-east1 \
  --tier=premium \
  --replica-count=3
```

### 0.4 Kafka Cluster Setup

**Option 1: Managed (AWS MSK or Confluent Cloud)**
```bash
# Using Confluent Cloud (easier)
confluent kafka cluster create wifiads-prod \
  --cloud gcp \
  --region us-east1-1 \
  --sku standard
```

**Option 2: Self-Managed (on Kubernetes)**
```yaml
# Helm chart installation
helm repo add confluentinc https://confluentinc.github.io/cp-helm-charts
helm install kafka confluentinc/cp-kafka \
  --values values-kafka.yaml \
  --namespace kafka \
  --create-namespace

# values-kafka.yaml
kafka:
  brokers: 3
  replicationFactor: 3
  minInSyncReplicas: 2
  storage:
    size: 500Gi
  resources:
    requests:
      cpu: "2"
      memory: "8Gi"
    limits:
      cpu: "4"
      memory: "16Gi"
```

### 0.5 Object Storage Setup

**Google Cloud Storage:**
```bash
# Create buckets
gsutil mb -l us-east1 gs://wifiads-media
gsutil mb -l us-east1 gs://wifiads-firmware
gsutil mb -l us-east1 gs://wifiads-backups

# Set permissions
gsutil iam ch serviceAccount:wifiads-app@wifiads-prod.iam.gserviceaccount.com:roles/storage.objectViewer gs://wifiads-media

# Set lifecycle policies
cat > lifecycle.json << EOF
{
  "lifecycle": {
    "rule": [
      {
        "action": {"type": "Delete"},
        "condition": {"age": 30, "matchesPrefix": ["temp/"]}
      }
    ]
  }
}
EOF
gsutil lifecycle set lifecycle.json gs://wifiads-media
```

---

## PHASE 1: GKE CLUSTER SETUP (Week 2-3)

### 1.1 Create GKE Cluster

```bash
# Cluster creation (3-node initial, auto-scale to 20)
gcloud container clusters create wifiads-prod \
  --region us-east1 \
  --num-nodes 3 \
  --machine-type n2-standard-4 \
  --enable-autoscaling \
  --min-nodes 3 \
  --max-nodes 20 \
  --disk-size 100 \
  --disk-type pd-ssd \
  --enable-stackdriver-kubernetes \
  --addons HorizontalPodAutoscaling,HttpLoadBalancing \
  --enable-vertical-pod-autoscaling \
  --release-channel rapid

# Configure kubectl
gcloud container clusters get-credentials wifiads-prod --region us-east1
```

### 1.2 Node Pools for Different Workloads

```bash
# Compute pool (Go services, CPU-heavy)
gcloud container node-pools create compute \
  --cluster wifiads-prod \
  --region us-east1 \
  --machine-type n2-highmem-8 \
  --num-nodes 2 \
  --enable-autoscaling \
  --min-nodes 2 \
  --max-nodes 10 \
  --node-labels=workload=compute

# Cache pool (Redis, memory-heavy)
gcloud container node-pools create cache \
  --cluster wifiads-prod \
  --region us-east1 \
  --machine-type n2-highmem-16 \
  --num-nodes 2 \
  --node-labels=workload=cache

# Database pool (PostgreSQL, persistent storage)
gcloud container node-pools create database \
  --cluster wifiads-prod \
  --region us-east1 \
  --machine-type n2-highmem-8 \
  --num-nodes 1 \
  --node-labels=workload=database
```

### 1.3 Install Essential Add-ons

```bash
# Ingress controller (Nginx)
helm repo add ingress-nginx https://kubernetes.github.io/ingress-nginx
helm install ingress-nginx ingress-nginx/ingress-nginx \
  --namespace ingress-nginx \
  --create-namespace

# Cert-manager (Let's Encrypt SSL)
helm repo add jetstack https://charts.jetstack.io
helm install cert-manager jetstack/cert-manager \
  --namespace cert-manager \
  --create-namespace \
  --set installCRDs=true

# Prometheus + Grafana (Monitoring)
helm repo add prometheus-community https://prometheus-community.github.io/helm-charts
helm install prometheus prometheus-community/prometheus \
  --namespace monitoring \
  --create-namespace
helm install grafana prometheus-community/grafana \
  --namespace monitoring

# ELK Stack (Logging)
helm repo add elastic https://Helm.elastic.co
helm install elasticsearch elastic/elasticsearch \
  --namespace logging \
  --create-namespace \
  --set replicas=3
```

### 1.4 Setup Secrets Management

```bash
# GCP Secret Manager
gcloud secrets create db-password \
  --replication-policy="automatic" \
  --data-file=<(openssl rand -base64 32)

gcloud secrets create jwt-private-key \
  --replication-policy="automatic" \
  --data-file=./jwt_private_key.pem

gcloud secrets create jwt-public-key \
  --replication-policy="automatic" \
  --data-file=./jwt_public_key.pem

# Grant GKE access
gcloud secrets add-iam-policy-binding db-password \
  --member=serviceAccount:wifiads-prod@wifiads-prod.iam.gserviceaccount.com \
  --role=roles/secretmanager.secretAccessor
```

---

## PHASE 2: MICROSERVICES DEPLOYMENT (Week 3-4)

### 2.1 Prepare Docker Images

**Build & Push:**
```bash
# Build all services
docker-compose build --parallel

# Push to GCR
docker tag auth:latest gcr.io/wifiads-prod/auth:1.0.0
docker push gcr.io/wifiads-prod/auth:1.0.0
# Repeat for all services...

# Or use Cloud Build
gcloud builds submit --config=cloudbuild.yaml
```

**Example CloudBuild Config:**
```yaml
# cloudbuild.yaml
steps:
  - name: 'gcr.io/cloud-builders/docker'
    args: ['build', '-t', 'gcr.io/$PROJECT_ID/auth:$SHORT_SHA', './services/auth']
  - name: 'gcr.io/cloud-builders/docker'
    args: ['push', 'gcr.io/$PROJECT_ID/auth:$SHORT_SHA']
  
  - name: 'gcr.io/cloud-builders/kubectl'
    args:
      - 'set'
      - 'image'
      - 'deployment/auth'
      - 'auth=gcr.io/$PROJECT_ID/auth:$SHORT_SHA'
      - '--namespace=production'
    env:
      - 'CLOUDSDK_COMPUTE_REGION=us-east1'
      - 'CLOUDSDK_CONTAINER_CLUSTER=wifiads-prod'

images:
  - 'gcr.io/$PROJECT_ID/auth:$SHORT_SHA'
```

### 2.2 Deploy Services via Helm

**Auth Service:**
```yaml
# charts/auth-service/values.yaml
replicaCount: 3
image:
  repository: gcr.io/wifiads-prod/auth
  tag: '1.0.0'
service:
  type: ClusterIP
  port: 3000
env:
  - name: NODE_ENV
    value: production
  - name: JWT_PRIVATE_KEY
    valueFrom:
      secretKeyRef:
        name: jwt-keys
        key: private
  - name: DB_HOST
    valueFrom:
      secretKeyRef:
        name: db-credentials
        key: host
  - name: DB_PASSWORD
    valueFrom:
      secretKeyRef:
        name: db-credentials
        key: password
resources:
  requests:
    cpu: 200m
    memory: 256Mi
  limits:
    cpu: 500m
    memory: 512Mi
autoscaling:
  enabled: true
  minReplicas: 3
  maxReplicas: 10
  targetCPUUtilizationPercentage: 70
```

**Deploy:**
```bash
helm install auth ./charts/auth-service \
  --namespace production \
  --create-namespace \
  --values values.yaml

# Repeat for all microservices...
```

### 2.3 Configure Ingress

```yaml
# ingress.yaml
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: wifiads-api
  annotations:
    cert-manager.io/cluster-issuer: letsencrypt-prod
    nginx.ingress.kubernetes.io/rate-limit: "100"
spec:
  ingressClassName: nginx
  tls:
    - hosts:
        - api.wifiads.local
      secretName: api-cert
  rules:
    - host: api.wifiads.local
      http:
        paths:
          - path: /auth
            pathType: Prefix
            backend:
              service:
                name: auth-service
                port:
                  number: 3000
          - path: /ads
            pathType: Prefix
            backend:
              service:
                name: ad-service
                port:
                  number: 8080
          # ... other routes
```

---

## PHASE 3: ROUTER PROVISIONING (Week 4-5)

### 3.1 Router Hardware Setup

**Components:**
```
- TP-Link Archer C6: R1,500
- u-blox NEO-M8U GPS: R800
- Huawei USB LTE modem: R400
- Raspberry Pi 4 (alt): R500
- 256GB microSD card: R600
- 12V→5V buck converter: R150
- Antenna (directional): R200
- Enclosure + mounting: R350
Total per router: ~R4,000-5,000
```

### 3.2 Build Custom OpenWrt Firmware

**Repository Structure:**
```
router-firmware/
├─ openwrt/
│  ├─ feeds.conf (OpenWrt package list)
│  ├─ .config (build configuration)
│  └─ package/ (custom packages)
├─ app/
│  ├─ src/ (Node.js daemon)
│  ├─ migrations/ (SQLite migrations)
│  └─ package.json
├─ scripts/
│  ├─ build.sh (compile firmware)
│  ├─ flash.sh (program microSD)
│  └─ test.sh (validate locally)
└─ Dockerfile (build container)
```

**Build Script (`scripts/build.sh`):**
```bash
#!/bin/bash
set -e

cd openwrt

# Download & patch
git clone https://github.com/openwrt/openwrt.git
cd openwrt
git checkout v23.05.0

# Add custom packages
echo "src-git custom file://../../package" >> feeds.conf
./scripts/feeds update -a
./scripts/feeds install -a

# Configure
cp ../.config .config
make defconfig

# Build (takes ~1h on modern CPU)
make download
make -j$(nproc) V=sc

# Output: bin/targets/ath79/generic/openwrt-ath79-generic-tplink_archer-c6-squashfs-factory.bin
```

**Custom App (Node.js daemon):**
```bash
# Directory: router-firmware/app

# Dockerfile
FROM node:18-alpine
RUN apk add --no-cache sqlite gpsd-client gpsd

WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --only=production

COPY src/ ./src
COPY migrations/ ./migrations

# Run migrations
RUN npm run migrate

# Start daemon
CMD ["npm", "start"]
```

### 3.3 Flash Routers with Custom Firmware

**Batch Provisioning Script:**
```bash
#!/bin/bash
# flash_batch.sh - Flash 100 routers simultaneously

ROUTERS_FILE="routers.csv" # MAC,serial,advertiser_id
FIRMWARE_FILE="firmware-v1.0.0.bin"
FIRMWARE_SHA256="abc123..."

# Verify firmware
echo "$FIRMWARE_SHA256  $FIRMWARE_FILE" | sha256sum -c

# Flash each router
while IFS=, read -r mac serial advertiser; do
  # Generate unique config
  cat > config.json << EOF
{
  "router_id": "$(uuidgen)",
  "mac_address": "$mac",
  "serial_number": "$serial",
  "advertiser_id": "$advertiser",
  "api_endpoint": "https://api.wifiads.local",
  "api_token": "$(openssl rand -hex 32)"
}
EOF

  # Flash via USB (connect router to laptop)
  tftpd64 -f "$FIRMWARE_FILE"
  # (Device connects, TFTP download)
  
  # Wait for reboot
  sleep 30
  
  # Verify SSH access
  ssh -o ConnectTimeout=5 root@192.168.1.1 "echo 'Firmware OK'"
  
  # Upload config
  scp config.json root@192.168.1.1:/data/config.json
  
  # Log success
  echo "$mac,success,$(date)" >> flash_log.csv
done < "$ROUTERS_FILE"
```

### 3.4 Register Routers in Backend

**Admin API call:**
```bash
curl -X POST https://api.wifiads.local/device/routers/register \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "mac_address": "00:1a:2b:3c:4d:5e",
    "serial_number": "TPLINK-C6-001",
    "advertiser_id": "'$(uuid)'",
    "location_name": "Bellville Taxi Rank A",
    "batch_id": "'$(uuid)'"
  }'
```

---

## PHASE 4: MOBILE APP DEPLOYMENT (Week 5-6)

### 4.1 Build React Native App

```bash
# Create project
npx react-native init WifiAdsApp --template typescript

# Install dependencies
npm install @react-navigation/native @react-navigation/bottom-tabs \
  react-native-gesture-handler react-native-reanimated \
  @react-native-firebase/app @react-native-firebase/messaging \
  axios react-query \
  realm sqlite3 \
  react-native-maps react-native-video

# Platform-specific setup
cd ios
pod install
cd ..

# Android
cd android
# Update gradle, package name, signing key
# ./gradlew bundle
```

### 4.2 App Configuration

**Environment Setup:**
```typescript
// src/config/env.ts
export const ENV = {
  production: {
    apiURL: 'https://api.wifiads.local',
    wsURL: 'wss://api.wifiads.local/geo/ws',
    segment: 'prod-key',
    sentry: 'https://...@sentry.io/...'
  },
  staging: {
    apiURL: 'https://staging-api.wifiads.local',
    wsURL: 'wss://staging-api.wifiads.local/geo/ws',
    segment: 'staging-key',
    sentry: 'https://...@sentry.io/...'
  }
}[process.env.ENV || 'production'];
```

### 4.3 Deploy to App Stores

**iOS (App Store):**
```bash
# Development
eas build --platform ios --profile preview

# Production
eas build --platform ios --profile production
eas submit --platform ios

# Manual review on Apple App Store (3-5 days)
```

**Android (Google Play):**
```bash
# Release bundle
cd android
./gradlew bundle

# Sign APK
jarsigner -verbose -sigalg SHA256withRSA -digestalg SHA-256 \
  -keystore release.keystore \
  app/release/app-release.aab release

# Upload to Google Play Console
# Internal testing → Staged rollout (5% → 25% → 100%)
```

---

## PHASE 5: TESTING & VALIDATION (Week 6-7)

### 5.1 Load Testing

**K6 Script:**
```javascript
// load-test.js
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Rate, Trend } from 'k6/metrics';

const errorRate = new Rate('errors');
const adViewDuration = new Trend('ad_view_duration');

export const options = {
  stages: [
    { duration: '5m', target: 100 },    // 0-100 users over 5 min
    { duration: '5m', target: 500 },    // 100-500 users
    { duration: '10m', target: 500 },   // stay at 500
    { duration: '5m', target: 0 }       // ramp down
  ],
  thresholds: {
    'errors': ['rate<0.1'],
    'ad_view_duration': ['p(95)<500']
  }
};

export default function() {
  // Ad view request
  const start = new Date();
  const res = http.post('https://api.wifiads.local/ads/views', {
    ad_id: `ad-${__VU}`,
    user_id: `user-${__VU}`,
    duration_watched_seconds: 45,
    completed: true,
    location: { lat: -33.925, lon: 18.424 }
  }, {
    headers: { 'Authorization': `Bearer ${TOKEN}` }
  });
  
  const duration = new Date() - start;
  adViewDuration.add(duration);
  errorRate.add(res.status >= 400);
  
  check(res, {
    'status is 201': (r) => r.status === 201,
    'response time < 500ms': (r) => r.timings.duration < 500
  });
  
  sleep(1);
}
```

**Run:**
```bash
k6 run --vus 100 --duration 30s load-test.js
```

### 5.2 Smoke Tests (Post-Deployment)

```bash
#!/bin/bash
# smoke-test.sh

API="https://api.wifiads.local"
TOKEN="$ADMIN_TOKEN"

# Test auth
echo "Testing Auth Service..."
curl -f -X POST "$API/auth/otp/request" \
  -d '{"phone":"+27821234567","user_type":"commuter"}'

# Test ad service
echo "Testing Ad Service..."
curl -f -X POST "$API/ads/recommendations" \
  -H "Authorization: Bearer $TOKEN" \
  -d '{"router_id":"uuid","user_location":{"lat":-33.93,"lon":18.42}}'

# Test geo service
echo "Testing Geo Service..."
curl -f -X GET "$API/geo/nearby?lat=-33.93&lon=18.42&radius_m=2000"

# Test sync
echo "Testing Sync Service..."
curl -f -X POST "$API/sync/pull?last_sync_timestamp=2025-04-09T10:00:00Z" \
  -H "X-Router-ID: uuid"

echo "All smoke tests passed ✓"
```

---

## PHASE 6: PILOT LAUNCH (Week 7-8)

### 6.1 Pilot Scope

**Routers:** 10 (1 in each major taxi rank in Bellville)
**Commuters:** 5,000 (invite-only beta)
**Duration:** 2 weeks
**KPIs to track:**
- Router uptime (target: > 99%)
- Ad completion rate (target: > 70%)
- Data sync success (target: > 99.5%)
- GPS accuracy (target: < 100m)

### 6.2 Monitoring Dashboard

**Grafana Panels:**
```
Row 1: System Health
  - Cluster CPU/Memory usage
  - Pod restart count
  - Node status

Row 2: Sync Performance
  - Events uploaded per minute
  - Sync duration (p50, p95, p99)
  - Duplicate rate
  - Error rate by type

Row 3: Ad Serving
  - Impressions per minute
  - Completion rate
  - Geographic heatmap
  - Top ads

Row 4: Router Health
  - Online routers count
  - Battery voltage distribution
  - GPS signal quality
  - Storage utilization
```

### 6.3 Incident Response

**Alert Severity Levels:**
- **SEV1** (immediate page): Error rate > 5%, > 3 routers offline, database down
- **SEV2** (1h page): Error rate > 1%, Kafka lag > 5 min, API latency p99 > 1s
- **SEV3** (4h ticket): CPU > 85%, storage > 80%, any warning

**Runbook Example:**
```
Title: High Sync Failure Rate
Severity: SEV2
Alert: sync_failure_rate > 5% for 5 min

Steps:
1. Check Kafka broker status: kubectl get pods -n kafka
2. Check backend logs: kubectl logs -n production -l app=sync-service -f
3. Check router connectivity: ping routers from health check
4. If Kafka down: kubectl restart statefulset kafka
5. If database down: gcloud sql operations list (check failover)
6. Notify #incidents Slack channel
7. Page on-call engineer if still failing after 5 min
```

---

## PHASE 7: FULL LAUNCH (Week 8+)

### 7.1 Progressive Rollout

**Week 1-2:** 100 routers, 50K commuters
**Week 3-4:** 500 routers, 250K commuters
**Week 5+:** 1000+ routers, 1M+ commuters

**Canary Deployment:**
```yaml
apiVersion: flagger.app/v1beta1
kind: Canary
metadata:
  name: ad-service
spec:
  targetRef:
    apiVersion: apps/v1
    kind: Deployment
    name: ad-service
  progressDeadlineSeconds: 300
  service:
    port: 8080
    targetPort: 8080
  analysis:
    interval: 1m
    threshold: 5
    maxWeight: 50
    stepWeight: 10
    metrics:
    - name: request-success-rate
      thresholdRange:
        min: 99
      interval: 1m
  webhooks:
  - name: acceptance-test
    url: http://flagger-loadtester/
    timeout: 30s
    metadata:
      type: bash
      cmd: "curl -f http://ad-service-canary:8080/"
```

### 7.2 Scale Database as Load Increases

```bash
# Monitor slow queries
gcloud sql operations list --instance=wifiads-prod-db --limit=10

# Add read replica if query latency > 100ms
gcloud sql instances create wifiads-prod-db-replica-2 \
  --master-instance-name=wifiads-prod-db

# Upgrade instance tier if CPU > 85% sustained
gcloud sql instances patch wifiads-prod-db \
  --tier=db-custom-8-32768

# Enable connection pooling
gcloud sql instances patch wifiads-prod-db \
  --enable-bin-log \
  --backup-start-time=01:00
```

### 7.3 Expand to Other Regions (South Africa)

**Phase 2: Johannesburg (Gauteng)**
```
- Deploy replica cluster in Africa (new_region)
- Replicate database (cross-region)
- Expand router count to 500
- Local payment provider (EasyPay, FNB)
```

**Phase 3: Eastern Cape, Western Cape Suburbs**

---

## POST-LAUNCH OPERATIONS

### Maintenance Windows
- Every Sunday 02:00-04:00 UTC (04:00-06:00 SAST)
- Announce 1 week in advance
- Update firmware, database maintenance, security patches

### Monitoring Checklist (Daily)
- [ ] Error rate < 0.1%
- [ ] API latency p99 < 500ms
- [ ] Router online count >= 95%
- [ ] Database replication lag < 1s
- [ ] Kafka consumer lag < 1 min
- [ ] Disk usage < 80%

### Monthly Reviews
- [ ] Review error logs, create tickets for patterns
- [ ] Review customer feedback from commuters
- [ ] Update performance baselines
- [ ] Plan next release (features, infra improvements)

---

## ESTIMATED TIMELINE & COSTS

| Phase | Duration | People | Infrastructure Cost |
|-------|----------|--------|-------------------|
| 0: Pre-launch | 2 weeks | 1 DevOps | R50K (cloud setup) |
| 1: GKE setup | 1 week | 1 DevOps | R100K (compute) |
| 2: Microservices | 2 weeks | 4 Backend | R50K (databases) |
| 3: Router firmware | 2 weeks | 2 Embedded | R200K (10 test routers) |
| 4: Mobile app | 2 weeks | 2 Mobile | R0 (no cloud cost) |
| 5: Testing | 1 week | 2 QA + 1 Backend | R10K (load testing) |
| 6: Pilot launch | 2 weeks | 3 Ops | R300K (10 routers in field) |
| 7: Full launch | ongoing | 4-6 Ops | R1M+/month |

**Total Year 1 Budget:** R18M
- Infrastructure: R8M
- Personnel: R8M  
- Hardware (routers): R5M
- Contingency: R2M

---

## SUCCESS CRITERIA

**MVP (Month 1):**
- ✅ 10 routers online
- ✅ 5,000 commuters testing
- ✅ > 70% ad completion rate
- ✅ < 1% sync failure rate
- ✅ System available 99.5%+ hours

**Production (Month 3):**
- ✅ 1,000 routers across Western Cape
- ✅ 1M+ monthly active commuters
- ✅ R100K+ monthly revenue
- ✅ 99.95% uptime SLA
- ✅ 5 major advertisers signed

---

## TROUBLESHOOTING COMMON ISSUES

### Router Offline for Long Time
```bash
# SSH into router
ssh -i router_key root@192.168.1.1

# Check processes
ps aux | grep node

# Check connectivity
ip route show
cat /etc/resolv.conf

# Restart daemon
/etc/init.d/wifiads restart

# Check logs
tail -f /data/logs/wifiads.log
```

### High Sync Failure Rate
```bash
# Check Kafka
kubectl exec -it kafka-0 -n kafka -- \
  kafka-topics --list --bootstrap-server localhost:9092

# Check topics
kubectl exec -it kafka-0 -n kafka -- \
  kafka-consumer-groups --list --bootstrap-server localhost:9092

# Check lag
kubectl exec -it kafka-0 -n kafka -- \
  kafka-consumer-groups --describe --group sync-service \
  --bootstrap-server localhost:9092
```

### Database Slow Queries
```sql
-- View slow log
SELECT * FROM pg_stat_statements 
ORDER BY mean_exec_time DESC LIMIT 10;

-- Suggest indexes
EXPLAIN ANALYZE SELECT * FROM ad_views 
WHERE router_id = '...' AND created_at > NOW() - INTERVAL 1 DAY;

-- Add missing index
CREATE INDEX idx_ad_views_router_created 
ON ad_views(router_id, created_at DESC)
WHERE synced_at IS NOT NULL;
```

---

## COMPLIANCE & SECURITY CHECKLIST

- [ ] POPIA consent flows implemented
- [ ] Data retention policies enforced (delete after 1 year)
- [ ] Encryption at rest (AES-256)
- [ ] Encryption in transit (TLS 1.3)
- [ ] API rate limiting enabled
- [ ] Logs sanitized (no PII in logs)
- [ ] Database backups encrypted
- [ ] Penetration testing completed
- [ ] Security audit passed
- [ ] GDPR compliance (if EU expansion)
