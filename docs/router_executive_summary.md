# Smart WiFi Router System - Executive Summary & Quick Start
## For Taxi WiFi Platform Deployment in South Africa

---

## OVERVIEW

This document summarizes a complete IoT router system for offline-first ad-serving in South African taxis. The system generates revenue while providing free WiFi to commuters.

**Key Metrics:**
- **Hardware Cost:** R4,350 per unit (~R3,500 bulk)
- **Annual Operating Cost:** R600 per router (cellular data)
- **Revenue per Router:** R21,000/year (70% of R30,000 ad revenue)
- **Payback Period:** 14 months
- **Deployment Time:** 4-5 hours per router
- **Concurrent Users:** 50-100 per router
- **Data Quota:** 50MB per ad view (24-hour window)

---

## WHAT YOU'RE GETTING

### 3 Complete Documents:

1. **IoT Router System Design** (50+ pages)
   - Hardware bill of materials
   - Firmware architecture (OpenWrt + Node.js)
   - Edge caching strategy for offline ads
   - Captive portal flow (OTP → ad → WiFi)
   - Security model (prevent ad-bypass)
   - MQTT/HTTP backend communication
   - Cost breakdown & scaling plan

2. **Implementation Guide** (30+ pages)
   - Hardware assembly instructions
   - Firmware deployment steps
   - Captive portal setup
   - MQTT configuration
   - Database initialization
   - Firewall & rate limiting
   - Monitoring & troubleshooting
   - Batch operations (100+ devices)

3. **Technical Reference** (20+ pages)
   - Captive portal code (Express.js)
   - MQTT protocol specification
   - Database queries for analytics
   - Security implementation (input validation, rate limiting)
   - Performance optimization
   - Code examples (production-ready)

---

## HARDWARE (TP-Link Archer C6 + Accessories)

| Component | Spec | Purpose |
|-----------|------|---------|
| TP-Link Archer C6 | 128MB RAM, 16MB flash | Main router (WiFi, management) |
| u-blox NEO-M8U GPS | 2.5m accuracy, 5Hz | Route tracking, heatmaps |
| Huawei E3276 LTE | Multi-carrier (Vodacom/MTN/Cell C) | Internet connectivity, fallback |
| 256GB microSD | ext4 filesystem | Ad cache (100+ videos), database, logs |
| Buck Converter | 12V → 5V, 3A | Taxi battery power |
| Waterproof Enclosure | IP65 | Protection from heat, dust, spills |
| Antennas | GPS + LTE | Better signal in urban areas |

**Total: R4,350 per unit** (includes all components + waterproof case)

---

## FIRMWARE STACK

**Layer 1 (Base):** OpenWrt Linux 23.05.0
- dnsmasq: DNS hijacking, DHCP
- hostapd: WiFi access point management

**Layer 2 (Services):** Node.js daemon (custom)
- Captive portal: OTP auth, ad serving
- Ad cache manager: Download, compress, serve videos
- Data tracking: Per-device usage limits
- GPS daemon: 5Hz polling, route history
- Sync engine: Queue offline events, batch upload

**Layer 3 (Storage):** SQLite + microSD
- Database: Users, sessions, ad views, GPS tracks
- Ad files: H.265 compressed videos (~2-3 MB each)
- Logs: Structured JSON, auto-rotating (500MB/file)

---

## USER FLOW

**1. Commuter connects to WiFi**
   - Sees "FreeWiFi_Taxi" SSID
   - All HTTP traffic redirected to portal

**2. OTP Authentication**
   - Enter phone number (+27821234567)
   - Receive SMS with 6-digit code
   - Verify code (3 attempts)

**3. Watch Advertisement**
   - 30-45 second video (offline cached)
   - Must watch 80% to complete
   - Can skip after 80% watched

**4. Internet Access**
   - Granted 50MB data quota (24-hour reset)
   - Full WiFi speed (no throttling)
   - Rate limited to ISP capacity

**5. Auto-Sync**
   - Every 24h at 05:00 AM (or when online)
   - Upload: Ad views, GPS tracks, usage stats
   - Download: New ads to cache, remote config

---

## SECURITY MODEL (Prevent Ad-Bypass)

**Layer 1: Network Level**
- DNS hijacking: All DNS queries redirected to router
- HTTP interception: Port 80 redirects to captive portal
- Firewall rules: Unauthenticated clients blocked to internet

**Layer 2: MAC-Level Authentication**
- WiFi token bound to device MAC address
- Token expires after 24 hours
- Changing MAC requires re-authentication

**Layer 3: Port-Level Blocking**
- VPN/Proxy ports blocked (1194, 51820, 8080, 3128, 1080)
- Only authenticated clients can reach internet

**Layer 4: Traffic Control**
- Unauthenticated: 1 Mbps (unusable for streaming)
- Pre-ad watching: 100 kbps (slow, encourages ad)
- Post-ad: Full speed (50+ Mbps if available)

**Layer 5: Ad Completion Verification**
- Client-side: Playback timer + interaction tracking
- Server-side: Validate watch duration (minimum 80%)
- Prevent multiple views: Mark ad views with timestamps

---

## DATA FLOW

```
Commuter WiFi Connection
    ↓
Captive Portal (DNS hijack)
    ↓
Phone Number → OTP Verification
    ↓
Watch Pre-Cached Ad (H.265 video)
    ↓
Ad Completion Event → Local Queue
    ↓
Quota Granted (50MB) + Full Speed Enabled
    ↓
User Browses Internet (rate-limited to ISP)
    ↓
Background Sync (05:00 AM)
    ↓
Upload to Backend (MQTT + HTTP)
    - Ad views
    - GPS tracks (heatmap)
    - User data usage
    - System diagnostics
    ↓
Download from Backend
    - New ads to cache
    - Remote config updates
    - Firmware updates (if available)
```

---

## COMMUNICATION PROTOCOLS

### MQTT (Real-Time, Low Bandwidth)

**For:** Heartbeats, location updates, remote commands

**Topics:**
- `router/{id}/heartbeat` - System health (every 60s)
- `router/{id}/location` - GPS position (every 5s when moving)
- `router/{id}/command` - Incoming commands (reboot, update firmware)
- `router/{id}/status` - Online/offline status

**Bandwidth:** ~2KB per heartbeat, ~1KB per location update

### HTTP (Bulk Upload, Reliable)

**For:** Batch event upload, ad cache sync

**Endpoints:**
- `POST /api/sync/upload` - Upload queued events (gzip compressed)
- `GET /api/ads/cache` - List ads to download
- `POST /api/config` - Fetch remote configuration
- `GET /api/health` - System diagnostics

**Bandwidth:** ~500KB per sync (100+ events, gzip)

---

## OFFLINE OPERATION

Router works **completely offline** for:
- WiFi connectivity (local hotspot)
- User authentication (OTP stored locally)
- Ad serving (cached videos)
- Data tracking (local database)
- GPS tracking (on-device storage)

When offline:
- Ad views queued locally
- GPS tracks buffered (24h history)
- SMS OTP via SMS gateway (if available) or fallback to console log
- Cannot download new ads (use cached ones)

When back online (05:00 AM automatic sync):
- Upload queued events to backend
- Download new ads (up to 200GB capacity)
- Fetch remote configuration
- Upload GPS heatmap data

---

## DEPLOYMENT PHASES

### Phase 1: Proof of Concept (2 weeks)
- Deploy 5 routers in different taxi routes
- Monitor daily: logs, user experience, data sync
- Refine based on feedback

### Phase 2: Pilot (6 weeks)
- Scale to 50 routers
- Establish operational procedures
- Train taxi operators
- Collect analytics (ad views, completion rates, revenue)

### Phase 3: Scale (ongoing)
- Add 100+ routers per month
- Optimize based on performance data
- Expand to other cities (Durban, Johannesburg, Pretoria)

---

## COST BREAKDOWN (Per Router, Annual)

| Item | Cost | Notes |
|------|------|-------|
| Hardware (COGS) | R1,500 | Amortized over 3-year lifespan |
| Cellular data | R600 | 5GB/month @ R100/GB (Vodacom, negotiable bulk rate) |
| Backend API | R150 | Server costs, ~0.5 req/sec average |
| Support/replacement | R200 | Spare parts, hardware failures |
| **Total Annual** | **R2,450** | ~R204/month per device |

**Revenue per router:**
- 5,000 ad views/month × R0.50 CPV = R2,500/month = R30,000/year
- Platform takes 30% = R9,000/year
- Taxi operator gets 70% = R21,000/year

**Platform profit per router: R9,000 - R2,450 = R6,550/year (73% margin)**

---

## QUICK START CHECKLIST

### Before Ordering Hardware
- [ ] Confirm TP-Link C6 availability in South Africa (Takealot, Ebuyer)
- [ ] Order bulk (min 5-10 units for testing)
- [ ] Arrange storage (dry, cool location)
- [ ] Plan for GPS antenna mounting (taxi rooftops)

### Hardware Assembly (per device)
- [ ] Solder GPS module to U3 pins
- [ ] Solder LTE modem to USB port
- [ ] Insert microSD card
- [ ] Connect power (12V buck converter)
- [ ] Test: WiFi, GPS lock, LTE signal

### Firmware Setup (SSH into router)
```bash
# Flash OpenWrt
scp openwrt-archer-c6.bin root@192.168.1.1:/tmp/
ssh root@192.168.1.1 "mtd write /tmp/openwrt-archer-c6.bin firmware"

# Install Node.js + dependencies
opkg update
opkg install node npm sqlite3 gpsd mosquitto-client

# Deploy daemon
git clone https://repo.com/router-daemon.git /opt/router-daemon
cd /opt/router-daemon && npm install
/etc/init.d/router-daemon enable && start

# Verify
ps aux | grep router-daemon
sqlite3 /mnt/db/router.db ".tables"
```

### Testing (on your phone)
```
1. Connect to WiFi: FreeWiFi_Taxi
2. Go to any website (redirects to portal)
3. Enter phone: +27821234567
4. Check console logs for OTP code (or SMS arrives)
5. Enter OTP (6 digits)
6. Watch 30-second demo video
7. Should grant 50MB quota
8. Verify internet access works
```

### Deploy to Taxi
```
1. Mount enclosure under seat
2. Connect 12V power (via 3A fuse)
3. Wait 3-5 min for full boot
4. Verify WiFi SSID appears on phones
5. SSH & check logs: tail -50 /var/log/router/daemon.log
6. Monitor for 24h (check MQTT heartbeat, check ads synced)
```

---

## SUPPORT & TROUBLESHOOTING

**If WiFi won't start:**
```bash
ssh root@192.168.1.1
/etc/init.d/hostapd restart
```

**If ads won't download:**
```bash
# Check internet connectivity
ping 8.8.8.8

# Check sync service
ps aux | grep -i sync

# Manually trigger sync
curl -X POST http://192.168.1.1:8080/api/sync/manual
```

**If GPS won't lock:**
```bash
# Check antenna connection (should have 5+ satellites)
gpsctl -c -x '$GPGGA*'

# Check for GPS service
ps aux | grep gpsd
```

**If users can't authenticate:**
```bash
# Check captive portal
curl -i http://192.168.1.1:8080

# Check database
sqlite3 /mnt/db/router.db "SELECT COUNT(*) FROM otp_attempts;"

# Review logs
tail -100 /var/log/router/daemon.log | grep -i auth
```

---

## SCALING TO 100+ ROUTERS

### Remote Management via MQTT

```json
{
  "topic": "batch/command",
  "command": "reboot",
  "routers": ["router-1", "router-2", ..., "router-100"],
  "delay_seconds": 3600
}
```

### Monitoring Dashboard (Grafana)

Track per router:
- Active WiFi clients
- Data usage trends
- Ad completion rates
- GPS locations (map)
- System health (uptime, storage, battery)
- Revenue generated

### Batch Firmware Updates

Rolling update strategy:
1. Canary: Update 5 routers, monitor 24h
2. Roll out to 20% (50 routers)
3. Monitor 24h, then 50%
4. Final rollout to 100%

---

## NEXT STEPS

1. **Review the 3 documents:**
   - IoT Router System Design (architecture, protocols)
   - Implementation Guide (hands-on deployment)
   - Technical Reference (code examples, security)

2. **Procure hardware:**
   - Order 5-10 TP-Link C6 routers
   - Get GPS and LTE modules
   - Test assembly

3. **Set up infrastructure:**
   - Configure MQTT broker (cloud: HiveMQ, AWS IoT Core, or self-hosted)
   - Set up backend HTTP API (endpoint for sync uploads)
   - Create S3 bucket for ad media downloads

4. **Deploy pilot:**
   - Assemble 5 routers
   - Deploy in 5 different taxi routes
   - Monitor for 2 weeks
   - Collect feedback from taxi operators

5. **Scale:**
   - Based on pilot success, order 100+ units
   - Establish assembly line (or subcontract)
   - Deploy across Cape Town, then other cities

---

## KEY SUCCESS FACTORS

✅ **Hardware reliability:** TP-Link C6 is battle-tested in harsh environments
✅ **Offline operation:** Users get WiFi even without backend connectivity
✅ **Simple UX:** OTP + watch ad + browse = 3 minutes to internet
✅ **Ad-bypass prevention:** Multiple layers (DNS, firewall, traffic control)
✅ **Revenue alignment:** 70% to taxi operators = incentive to deploy
✅ **Scalability:** System designed for 1000+ routers across country
✅ **Local support:** Can troubleshoot via SSH from backend

---

## ESTIMATED TIMELINE

| Phase | Duration | Routers | Investment |
|-------|----------|---------|-----------|
| Development (you are here) | 2 weeks | 1 | R4,350 |
| Proof of Concept | 2 weeks | 5 | R21,750 |
| Pilot | 6 weeks | 50 | R217,500 |
| Early Scale | 3 months | 200 | R870,000 |
| Full Scale | 6-12 months | 1,000 | R4,350,000 |

**By Month 12:** 1000 routers × R6,550 profit = **R6.55M annual revenue**
(With 30% to operators, 40% to platform, 30% operational costs)

---

**Start with 5 routers. Learn. Iterate. Scale.**

The documents provide everything you need to build, deploy, and operate this system successfully.
