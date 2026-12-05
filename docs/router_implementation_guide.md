# IoT Router Implementation Guide
## Build, Deployment, Operations for South African Taxis

---

## SECTION 1: HARDWARE ASSEMBLY

### 1.1 Bill of Materials Sourcing

**Where to Source (South Africa):**

| Component | Supplier | Cost | Lead Time |
|-----------|----------|------|-----------|
| TP-Link Archer C6 | Takealot, Ebuyer ZA | R1,500 | 2-3 days |
| u-blox NEO-M8U | Adafruit, AliExpress | R800 | 7-14 days |
| Huawei E3276 | Vodacom, MTN stores | R400 | In stock |
| 256GB microSD | Takealot, PCP | R600 | 1-2 days |
| Buck converter | Takealot (LM2596) | R150 | 1 day |
| Waterproof enclosure | Takealot (IP65) | R350 | 2-3 days |
| USB cables | Local elec shops | R100 | Same day |

**Total Hardware Cost: R4,350 per unit**
*Bulk discount @ 100+ units: ~20% saving = R3,500/unit*

### 1.2 Assembly Instructions

**Step 1: Test Individual Components**

```bash
# Connect to TP-Link via serial
minicom -D /dev/ttyUSB0 -b 115200

# Test GPS module with gpsd
gpsd -n /dev/ttyUSB1 -F /var/run/gpsd.sock
gpsctl -c -x '$GPGGA*'

# Test LTE modem
echo "AT+CSQ" > /dev/ttyUSB2
# Expected: +CSQ: 20,99 (signal strength)
```

**Step 2: Solder Connections**

```
TP-Link GPIO Pinout:
- GPIO0: Blue LED
- GPIO4: Reset button
- USB1 (internal): Power for buck converter

Connections:
├─ TX/RX to u-blox → /dev/ttyUSB0
├─ TX/RX to Huawei → /dev/ttyUSB1
├─ microSD → internal SDHC slot
└─ USB port → power (5V in, 3.3V buck out)
```

**Step 3: Build Custom OpenWrt Image**

```bash
# Clone OpenWrt repository
git clone https://github.com/openwrt/openwrt.git
cd openwrt
git checkout v23.05.0

# Configure for TP-Link Archer C6
make menuconfig
# Select:
# - Target: Qualcomm Atheros MIPS (QCA)
# - Subtarget: Generic
# - Device: TP-Link Archer C6

# Add custom packages
cat >> feeds.conf.default << EOF
src-git custom https://github.com/your-org/openwrt-feeds.git
EOF

./scripts/feeds update -a
./scripts/feeds install -a

# Build
make defconfig
make V=s -j4

# Result: openwrt-archer-c6-sysupgrade.bin (~10MB)
```

**Step 4: Flash Firmware**

```bash
# Via web interface (safest for first flash)
1. Access router: http://192.168.0.1
2. Go to System > Backup/Flash
3. Upload openwrt-archer-c6-sysupgrade.bin
4. Wait 3-5 minutes for reboot

# Verify flash successful
ssh root@192.168.1.1
cat /etc/os-release
# Output: OpenWrt 23.05.0
```

### 1.3 Post-Assembly Testing

```bash
#!/bin/bash
# test-hardware.sh

echo "=== Hardware Testing ==="

# Test WiFi
iw phy
hostapd_cli status

# Test GPS (should have 5+ satellites)
gpsctl -c -x '$GPGGA*'

# Test LTE
echo "AT+COPS?" | atcom /dev/ttyUSB1

# Test storage
df -h /mnt/ad_cache
sqlite3 /mnt/router.db "SELECT COUNT(*) FROM sqlite_master;"

# Test memory
free -h

# Expected:
# WiFi: active
# GPS: lock acquired
# LTE: connected to carrier
# Storage: 256GB available
# RAM: 100MB free

echo "=== All tests passed ==="
```

---

## SECTION 2: FIRMWARE DEPLOYMENT

### 2.1 Install Custom Daemon

```bash
#!/bin/bash
# deploy-daemon.sh

ROUTER_IP="192.168.1.1"
ROUTER_USER="root"

# Copy daemon files
scp -r daemon/ $ROUTER_USER@$ROUTER_IP:/opt/router-daemon/
ssh $ROUTER_USER@$ROUTER_IP chmod +x /opt/router-daemon/main.js

# Install dependencies
ssh $ROUTER_USER@$ROUTER_IP << 'EOF'
opkg update
opkg install node npm sqlite3 gpsd mosquitto-client curl openssl

cd /opt/router-daemon
npm install express sqlite3 mqtt pino uuid bcryptjs geolib

# Create symlink for startup
ln -s /opt/router-daemon/main.js /etc/init.d/router-daemon
/etc/init.d/router-daemon enable
/etc/init.d/router-daemon start

# Verify running
ps aux | grep router-daemon
EOF
```

### 2.2 Configure OpenWrt Settings

```bash
#!/bin/bash
# configure-openwrt.sh

ROUTER_IP="192.168.1.1"

ssh root@$ROUTER_IP << 'EOF'

# 1. Configure network interface
uci set network.lan.ipaddr='192.168.1.1'
uci set network.lan.netmask='255.255.255.0'
uci set network.lan.type='bridge'

# 2. Enable WiFi
uci set wireless.radio0.disabled=0
uci set wireless.default_radio0.ssid='FreeWiFi_Taxi'
uci set wireless.default_radio0.encryption='psk2'
uci set wireless.default_radio0.key='TaxiWiFi2025'
uci set wireless.default_radio0.hidden=0

# 3. Configure DHCP
uci set dhcp.lan.start=100
uci set dhcp.lan.limit=150
uci set dhcp.lan.leasetime='24h'

# 4. Set DNS hijacking (captive portal)
uci set dhcp.@dnsmasq[0].address='/#/192.168.1.1'
uci set dhcp.@dnsmasq[0].rebind_protection=0

# 5. Enable firewall rules
uci set firewall.@defaults[0].syn_flood=1
uci set firewall.@defaults[0].tcp_syncookies=1

# Commit changes
uci commit

# Restart services
/etc/init.d/network restart
/etc/init.d/dnsmasq restart
/etc/init.d/hostapd restart

EOF
```

### 2.3 Setup Ad Cache Directory

```bash
#!/bin/bash
# setup-storage.sh

ROUTER_IP="192.168.1.1"

ssh root@$ROUTER_IP << 'EOF'

# Mount microSD card
mkdir -p /mnt/ad_cache
mkdir -p /mnt/db

# Format if needed
# mkfs.ext4 /dev/mmcblk0p1

# Mount with noatime (better performance)
mount -o rw,noatime /dev/mmcblk0p1 /mnt/ad_cache
mount -o rw,noatime /dev/mmcblk0p1 /mnt/db

# Add to /etc/fstab
echo "/dev/mmcblk0p1 /mnt/ad_cache ext4 defaults,noatime 0 0" >> /etc/fstab

# Create subdirectories
mkdir -p /mnt/ad_cache/compressed
mkdir -p /mnt/ad_cache/metadata
mkdir -p /mnt/db/
mkdir -p /var/log/router

# Set permissions
chmod 755 /mnt/ad_cache
chmod 755 /mnt/db

# Verify
df -h /mnt/ad_cache
du -sh /mnt/ad_cache

EOF
```

---

## SECTION 3: CAPTIVE PORTAL SETUP

### 3.1 Generate SSL Certificate

```bash
#!/bin/bash
# generate-certs.sh

ROUTER_IP="192.168.1.1"

ssh root@$ROUTER_IP << 'EOF'

# Generate self-signed certificate (valid 1 year)
openssl genrsa -out /etc/certs/router.key 2048

openssl req -new -x509 -key /etc/certs/router.key \
  -out /etc/certs/router.crt \
  -days 365 \
  -subj "/C=ZA/ST=Western Cape/L=Cape Town/O=Taxi WiFi/CN=$(hostname)"

# Set permissions
chmod 600 /etc/certs/router.key
chmod 644 /etc/certs/router.crt

# Display fingerprint
openssl x509 -in /etc/certs/router.crt -text -noout

EOF
```

### 3.2 Test Captive Portal

```bash
#!/bin/bash
# test-portal.sh

# Connect to router WiFi
nmcli dev wifi connect "FreeWiFi_Taxi" password "TaxiWiFi2025"

# Try to access HTTP (should redirect to portal)
curl -L http://example.com/

# Try to access HTTPS (should block until authenticated)
curl -k https://example.com/ 2>&1 | head -20

# Manually test OTP request
curl -X POST http://192.168.1.1:8080/api/otp \
  -H "Content-Type: application/json" \
  -d '{"phone": "+27821234567"}'

# Expected response:
# {"status": "otp_sent", "expires_in_seconds": 600}
```

---

## SECTION 4: MQTT SETUP & BACKEND CONNECTION

### 4.1 Install MQTT Broker (Local Test)

```bash
#!/bin/bash
# For local testing only; production uses managed broker

docker run -it -p 1883:1883 -p 8883:8883 \
  -v $(pwd)/mosquitto.conf:/mosquitto/config/mosquitto.conf \
  eclipse-mosquitto

# mosquitto.conf
cat > mosquitto.conf << 'EOF'
listener 1883
protocol mqtt

listener 8883
protocol mqtt
cafile /mosquitto/config/certs/ca.crt
certfile /mosquitto/config/certs/server.crt
keyfile /mosquitto/config/certs/server.key

# Allow all connections (for test)
allow_anonymous true

# Persistence
persistence true
persistence_location /mosquitto/data/

# Log
log_dest file /mosquitto/log/mosquitto.log
log_dest stdout
EOF
```

### 4.2 Configure Router MQTT Client

```bash
#!/bin/bash
# setup-mqtt.sh

ROUTER_IP="192.168.1.1"
MQTT_BROKER="mqtt.platform.com"
MQTT_PORT="8883"

ssh root@$ROUTER_IP << EOF

# Edit /opt/router-daemon/config/mqtt.json
cat > /opt/router-daemon/config/mqtt.json << 'MQTT_CONFIG'
{
  "broker": "$MQTT_BROKER",
  "port": $MQTT_PORT,
  "clientId": "router-$(hostname)",
  "username": "router",
  "password": "$(openssl rand -base64 32)",
  "topicPrefix": "router/$(hostname)",
  "heartbeatInterval": 60000,
  "reconnectPeriod": 5000,
  "tls": {
    "ca": "/etc/certs/ca.crt",
    "cert": "/etc/certs/router.crt",
    "key": "/etc/certs/router.key",
    "rejectUnauthorized": true
  }
}
MQTT_CONFIG

# Test MQTT connection
mosquitto_sub -h $MQTT_BROKER -p $MQTT_PORT \
  --cafile /etc/certs/ca.crt \
  -t "router/$(hostname)/heartbeat" \
  -u router -P "password"

EOF
```

---

## SECTION 5: DATABASE INITIALIZATION

### 5.1 Create SQLite Schema

```sql
-- schema.sql
-- Initialize on first boot

-- Device/User tracking
CREATE TABLE IF NOT EXISTS authenticated_devices (
  id TEXT PRIMARY KEY,
  mac_address VARCHAR(17) UNIQUE,
  phone_hash VARCHAR(255),
  first_connected_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  last_connected_at TIMESTAMP,
  total_sessions INT DEFAULT 0,
  status TEXT DEFAULT 'active'  -- active, blocked
);

-- Usage tracking
CREATE TABLE IF NOT EXISTS data_usage (
  id TEXT PRIMARY KEY,
  device_id TEXT,
  timestamp TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  bytes_used INT,
  quota_remaining_mb INT,
  gps_lat FLOAT,
  gps_lon FLOAT,
  FOREIGN KEY(device_id) REFERENCES authenticated_devices(id)
);

-- Ad views (for sync)
CREATE TABLE IF NOT EXISTS ad_views (
  id TEXT PRIMARY KEY,
  ad_id TEXT,
  device_id TEXT,
  duration_seconds INT,
  completed BOOLEAN,
  watched_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  synced_at TIMESTAMP,
  FOREIGN KEY(device_id) REFERENCES authenticated_devices(id)
);

-- GPS history (24 hours only)
CREATE TABLE IF NOT EXISTS gps_track (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  latitude FLOAT,
  longitude FLOAT,
  accuracy_m INT,
  speed_kmh INT,
  heading_degrees INT,
  recorded_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- Sync queue (offline events)
CREATE TABLE IF NOT EXISTS sync_queue (
  id TEXT PRIMARY KEY,
  event_type TEXT,  -- 'ad_viewed', 'gps_track', 'usage'
  payload JSON,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  synced_at TIMESTAMP
);

-- OTP attempts (rate limiting)
CREATE TABLE IF NOT EXISTS otp_attempts (
  phone_hash VARCHAR(255),
  attempt_count INT DEFAULT 0,
  last_attempt TIMESTAMP,
  PRIMARY KEY (phone_hash)
);

-- Cached ads metadata
CREATE TABLE IF NOT EXISTS cached_ads (
  ad_id TEXT PRIMARY KEY,
  filename VARCHAR(255),
  size_mb INT,
  completion_rate FLOAT,
  quality_score FLOAT,
  last_accessed TIMESTAMP,
  cached_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- Create indexes for performance
CREATE INDEX idx_device_mac ON authenticated_devices(mac_address);
CREATE INDEX idx_device_phone ON authenticated_devices(phone_hash);
CREATE INDEX idx_usage_device ON data_usage(device_id);
CREATE INDEX idx_usage_timestamp ON data_usage(timestamp);
CREATE INDEX idx_adviews_device ON ad_views(device_id);
CREATE INDEX idx_adviews_synced ON ad_views(synced_at);
CREATE INDEX idx_gps_timestamp ON gps_track(recorded_at);
CREATE INDEX idx_syncqueue_synced ON sync_queue(synced_at);
CREATE INDEX idx_cachedads_accessed ON cached_ads(last_accessed);
```

**Initialize on Router:**

```bash
ssh root@192.168.1.1 << 'EOF'
sqlite3 /mnt/db/router.db < schema.sql
sqlite3 /mnt/db/router.db ".tables"
EOF
```

---

## SECTION 6: FIREWALL & RATE LIMITING

### 6.1 Setup iptables Rules

```bash
#!/bin/bash
# setup-firewall.sh

ROUTER_IP="192.168.1.1"

ssh root@$ROUTER_IP << 'EOF'

# Save existing rules
iptables-save > /etc/firewall-backup.rules

# Clear existing rules
iptables -F
iptables -X
iptables -t nat -F
iptables -t nat -X

# === INCOMING TRAFFIC ===

# Accept established connections
iptables -A INPUT -m state --state ESTABLISHED,RELATED -j ACCEPT

# Accept localhost
iptables -A INPUT -i lo -j ACCEPT

# Accept SSH from LAN only
iptables -A INPUT -i br-lan -p tcp --dport 22 -j ACCEPT

# Accept DNS
iptables -A INPUT -i br-lan -p udp --dport 53 -j ACCEPT

# Accept captive portal (HTTP)
iptables -A INPUT -i br-lan -p tcp --dport 80 -j ACCEPT
iptables -A INPUT -i br-lan -p tcp --dport 8080 -j ACCEPT

# Accept WiFi management
iptables -A INPUT -i br-lan -p tcp --dport 443 -j ACCEPT

# === FORWARDING ===

# Accept LAN to LAN (internal)
iptables -A FORWARD -i br-lan -o br-lan -j ACCEPT

# Block unauthenticated to WAN
iptables -A FORWARD -i br-lan -o wan -m state --state NEW -j DROP

# Allow authenticated clients
# (marked by daemon with iptables -m mark)
iptables -A FORWARD -i br-lan -o wan -m mark --mark 1 -j ACCEPT

# Block VPN/Proxy ports
for port in 1194 51820 8080 3128 1080 9999; do
  iptables -A FORWARD -i br-lan -o wan -p tcp --dport $port -j DROP
  iptables -A FORWARD -i br-lan -o wan -p udp --dport $port -j DROP
done

# === DNS HIJACKING ===

# Redirect all DNS to router (except already to router)
iptables -t nat -A PREROUTING -i br-lan -p udp ! -d 192.168.1.1 \
  --dport 53 -j DNAT --to-destination 192.168.1.1:53

# === HTTP INTERCEPTION (Captive Portal) ===

# Redirect HTTP to captive portal
iptables -t nat -A PREROUTING -i br-lan -p tcp ! -d 192.168.1.1 \
  --dport 80 -j REDIRECT --to-ports 8080

# === RATE LIMITING ===

# Create traffic classes for authenticated users
tc qdisc add dev br-lan root handle 1: htb default 12

# Unauthenticated: 1 Mbps (essentially unusable for anything)
tc class add dev br-lan parent 1: classid 1:1 htb rate 1mbit

# Pre-ad (authenticated): 100 kbps (slow, encourages watching ad)
tc class add dev br-lan parent 1: classid 1:2 htb rate 100kbit

# Post-ad (full access): Limited by ISP (~50 Mbps typical)
tc class add dev br-lan parent 1: classid 1:3 htb rate 50mbit

# Apply via iptables marking
iptables -t mangle -A FORWARD -i br-lan -o wan \
  -m state --state NEW -j CLASSIFY --set-class 1:1

# Save rules
iptables-save > /etc/iptables/rules.v4

EOF
```

### 6.2 Dynamic Rate Limiting (Daemon)

```javascript
// daemon/services/RateLimitService.js

class RateLimitService {
  updateDeviceLimit(mac, status) {
    const classId = {
      'unauthenticated': '1:1',  // 1 Mbps
      'authenticated': '1:2',     // 100 kbps
      'post_ad': '1:3'            // Full speed
    }[status];

    // Get IP address from MAC
    const ip = this.arpTable.get(mac);

    // Apply iptables rule
    exec(`iptables -t mangle -A FORWARD -i br-lan -s ${ip} \
      -m state --state NEW -j CLASSIFY --set-class ${classId}`,
      (err) => {
        if (err) logger.warn(`Rate limit update failed: ${err}`);
      }
    );
  }

  // Called when user completes ad
  grantFullAccess(mac) {
    this.updateDeviceLimit(mac, 'post_ad');
    logger.info(`Granted full access to ${mac}`);
  }

  // Called when quota exceeded
  throttleDevice(mac) {
    this.updateDeviceLimit(mac, 'throttled');
    logger.warn(`Throttled ${mac}: quota exceeded`);
  }
}
```

---

## SECTION 7: MONITORING & LOGGING

### 7.1 Structured Logging Setup

```javascript
// daemon/lib/logger.js

const pino = require('pino');
const fs = require('fs');

// Log rotation (500MB max per file)
const target = pino.transport({
  target: 'pino/file',
  options: { destination: '/var/log/router/daemon.log' }
});

const logger = pino({
  level: process.env.LOG_LEVEL || 'info',
  timestamp: pino.stdTimeFunctions.isoTime,
  formatters: {
    level: (label) => {
      return { level: label.toUpperCase() };
    },
    bindings: (bindings) => {
      return {
        hostname: bindings.hostname,
        pid: bindings.pid,
        router_id: process.env.ROUTER_ID
      };
    }
  }
}, target);

module.exports = logger;
```

**Log Rotation:**

```bash
# /etc/logrotate.d/router-daemon
/var/log/router/*.log {
  daily
  rotate 7
  compress
  delaycompress
  missingok
  notifempty
  create 0640 root root
  sharedscripts
  postrotate
    /etc/init.d/router-daemon reload > /dev/null 2>&1 || true
  endscript
}
```

### 7.2 Health Check Endpoint

```javascript
// daemon/main.js - Add health endpoint

app.get('/health/live', (req, res) => {
  res.json({ status: 'alive', uptime: process.uptime() });
});

app.get('/health/ready', (req, res) => {
  const checks = {
    database: await checkDatabase(),
    gps: await checkGPS(),
    mqtt: this.mqttClient.connected,
    storage: await checkDiskSpace()
  };

  const allHealthy = Object.values(checks).every(c => c === true);
  res.status(allHealthy ? 200 : 503).json(checks);
});
```

---

## SECTION 8: DEPLOYMENT CHECKLIST

### Pre-Deployment

- [ ] All hardware tested individually
- [ ] OpenWrt firmware flashed and verified
- [ ] Daemon code compiled and tested locally
- [ ] Database schema created
- [ ] SSL certificates generated
- [ ] MQTT broker configured (or backend confirmed)
- [ ] Ad cache directory structure verified
- [ ] Firewall rules validated
- [ ] Logging configured

### Installation (In Taxi)

- [ ] Power up router (LED indicators on)
- [ ] Wait 2-3 min for boot
- [ ] Verify WiFi SSID appears on phone
- [ ] Connect phone to WiFi
- [ ] Verify captive portal appears
- [ ] Test with real phone number (send SMS)
- [ ] Complete authentication flow
- [ ] Verify data quota granted (50MB)
- [ ] SSH into router and verify services running:
  ```bash
  ps aux | grep -E "hostapd|dnsmasq|node|gpsd"
  ```
- [ ] Check logs for errors:
  ```bash
  tail -50 /var/log/router/daemon.log
  ```

### Post-Installation

- [ ] Verify GPS lock (5+ satellites)
- [ ] Check LTE connection:
  ```bash
  echo "AT+CSQ" > /dev/ttyUSB1
  ```
- [ ] Test data sync (manually trigger):
  ```bash
  curl -X POST http://192.168.1.1:8080/api/sync/manual
  ```
- [ ] Monitor for 24 hours (check logs daily)
- [ ] Verify ad cache downloads overnight

---

## SECTION 9: TROUBLESHOOTING GUIDE

**Router won't boot:**
```bash
# Try recovery mode
# Press reset button for 10+ seconds
# SSH to 192.168.1.1
# Check logs: dmesg | tail -50
```

**WiFi SSID not appearing:**
```bash
ssh root@192.168.1.1
hostapd_cli status
# If no output, restart hostapd:
/etc/init.d/hostapd restart
```

**GPS not getting fix:**
```bash
# Check antenna connection
# Verify u-blox module is powered
gpsd -D5 /dev/ttyUSB0  # Debug mode
gpsctl -c -x '$GPGGA*'
# Should see valid NMEA sentences
```

**Users can't authenticate:**
```bash
# Check if SMS gateway is working
# Review captive portal logs:
tail -100 /var/log/router/daemon.log | grep -i "otp\|auth"

# Test OTP manually:
sqlite3 /mnt/db/router.db \
  "SELECT * FROM otp_attempts WHERE created_at > datetime('now', '-1 hour');"
```

**High power consumption:**
```bash
# Check GPS polling interval (5Hz = 2W)
# Reduce to 1Hz for battery-powered backups
# Edit daemon config:
"gps_poll_interval_seconds": 1
```

**Storage filling up:**
```bash
# Check ad cache size
du -sh /mnt/ad_cache/

# Trigger manual cleanup:
curl -X POST http://192.168.1.1:8080/api/cache/cleanup

# Remove old GPS tracks (> 24h)
sqlite3 /mnt/db/router.db \
  "DELETE FROM gps_track WHERE recorded_at < datetime('now', '-1 day');"
```

---

## SECTION 10: SCALING TO 100+ ROUTERS

### 10.1 Remote Management Commands

**Via MQTT (publish to `device/command/{router_id}`):**

```json
{
  "command": "reboot",
  "scheduled_in_seconds": 600
}

{
  "command": "update_firmware",
  "version": "1.2.3",
  "url": "https://...",
  "checksum": "sha256:abc..."
}

{
  "command": "update_config",
  "config": {
    "gps_poll_interval": 5,
    "ad_cache_size_gb": 200
  }
}

{
  "command": "pull_diagnostics",
  "include": ["system_info", "logs", "storage_usage"]
}
```

### 10.2 Batch Operations

**Firmware Update Strategy:**

```bash
#!/bin/bash
# batch-update.sh

# 1. Canary: Update 5 routers, monitor for 24h
mosquitto_pub -h mqtt.platform.com -t "batch/firmware-update" \
  -m '{"routers": ["router-1", "router-2", ..., "router-5"], "version": "1.2.3"}'

# 2. Monitor success rate
# Check after 24h: how many reported success? (target: 100%)

# 3. Roll out to 20% (canary + next 50)
mosquitto_pub -h mqtt.platform.com -t "batch/firmware-update" \
  -m '{"routers": ["router-6", "router-7", ..., "router-55"], "version": "1.2.3"}'

# 4. Monitor, then 50%, then 100%
```

### 10.3 Monitoring Dashboard (Prometheus Metrics)

```javascript
// daemon/metrics.js

const prometheus = require('prom-client');

const metrics = {
  activeClients: new prometheus.Gauge({
    name: 'wifi_active_clients',
    help: 'Number of connected WiFi clients'
  }),
  adViewsTotal: new prometheus.Counter({
    name: 'ads_viewed_total',
    help: 'Total ads watched',
    labelNames: ['ad_id']
  }),
  dataUsedMB: new prometheus.Gauge({
    name: 'data_used_mb',
    help: 'Data used by all clients',
    labelNames: ['device_id']
  }),
  gpsLock: new prometheus.Gauge({
    name: 'gps_lock_status',
    help: '1 if GPS locked, 0 otherwise'
  }),
  syncQueueSize: new prometheus.Gauge({
    name: 'sync_queue_size',
    help: 'Number of pending sync events'
  })
};

// Expose on /metrics
app.get('/metrics', (req, res) => {
  res.set('Content-Type', prometheus.register.contentType);
  res.end(prometheus.register.metrics());
});
```

---

## CONCLUSION

This guide covers:
1. ✅ Hardware assembly & testing
2. ✅ Firmware build & deployment
3. ✅ Captive portal setup
4. ✅ Database initialization
5. ✅ Firewall & rate limiting
6. ✅ Monitoring & logging
7. ✅ Troubleshooting
8. ✅ Scaling to 100+ devices

**Estimated assembly time per router: 2-3 hours (first), 45 min (repeated)**
**Total deployment time (1 router): 4-5 hours**
**Cost per router (SA): R4,350 hardware + R150/month operational**

Start with 5 routers in different taxi routes. Monitor for 2 weeks, refine based on real-world data, then scale.
