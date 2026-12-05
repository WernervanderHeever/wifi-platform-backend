# Smart WiFi Router System for Taxis - Complete IoT Design
## Hardware, Firmware, Edge Caching, Security & Backend Communication

**Target:** Low-cost deployment in South Africa | 1000+ routers | Offline-first | Ad-serving via captive portal

---

## PART 1: HARDWARE ARCHITECTURE

### 1.1 Hardware Bill of Materials (BOM)

**Primary Router (Recommended: TP-Link Archer C6)**

| Component | Spec | Cost (ZAR) | Rationale |
|-----------|------|-----------|-----------|
| TP-Link Archer C6 | Dual-band WiFi (AC1200) | R1,500 | Open firmware (OpenWrt), 128MB RAM, 16MB flash, stable driver support |
| u-blox NEO-M8U GPS | GNSS multi-band | R800 | 2.5m accuracy, low power, supports fallback to cellular |
| Huawei E3276 LTE | USB 4G modem | R400 | Multi-carrier (Vodacom/MTN/Cell C), low power draw |
| 256GB microSD Card | Storage | R600 | Store 100+ compressed ads + SQLite DB |
| 12V→5V Buck Converter | 3A rated | R150 | Stable power from taxi battery |
| GPS Active Antenna | 28dB | R200 | Better signal in urban canyons, mounting flexibility |
| Cellular Antenna | 2G-4G | R150 | Improve LTE signal strength |
| Waterproof Enclosure | IP65 | R350 | Protect from dust, humidity, spills |
| Ethernet Cable + Connectors | PoE-capable (optional) | R200 | Future power over ethernet option |
| **TOTAL PER ROUTER** | | **~R4,350** | Includes all connectivity |

**Alternative (Budget) Option:**

| Component | Spec | Cost (ZAR) |
|-----------|------|-----------|
| Raspberry Pi 4 | 4GB RAM | R800 |
| RAK Wireless LoRaWAN | WiFi + cellular | R900 |
| GPS Module | NEO-6M | R200 |
| Total | | R1,900 |
*Pros:* Much cheaper, more flexible. *Cons:* Higher power, requires more maintenance, slower boot

### 1.2 Recommended Hardware Setup

**Router Specification Table:**

| Feature | Specification | Notes |
|---------|---------------|-------|
| **WiFi** | Dual-band 802.11ac | 2.4GHz (5W clients) + 5GHz (ad downloads) |
| **CPU** | QCA9563 MIPS | 750MHz, sufficient for 50-100 concurrent clients |
| **RAM** | 128MB | OpenWrt + daemon fit comfortably |
| **Flash** | 16MB | OpenWrt only, ads on microSD |
| **Storage** | 256GB microSD | SQLite DB (~50MB), ad cache (200GB), logs (2GB) |
| **GPS** | u-blox NEO-M8U | 5Hz update rate, < 2.5m accuracy |
| **Cellular** | Huawei E3276 | 4G LTE, fallback to 3G (Vodacom/MTN/Cell C) |
| **Power** | 12V 2A | USB powered, taxi battery via buck converter |
| **Uptime** | 30+ days | Between reboots, auto-watchdog reboot weekly |
| **Weight** | ~500g | Easy mounting under seat, behind panel |
| **Operating Temp** | -10°C to +60°C | Taxi heat spec: survives sub-dashboard temperatures |

---

## PART 2: FIRMWARE ARCHITECTURE

### 2.1 Firmware Stack

**Layer Structure:**

```
┌─────────────────────────────────────────┐
│ Router Daemon (Node.js/C++ hybrid)      │ ← Custom app
├─────────────────────────────────────────┤
│ OpenWrt (Base OS)                       │ ← Linux 4.14
├─────────────────────────────────────────┤
│ OpenWrt Packages (dnsmasq, hostapd)     │ ← WiFi, DHCP
├─────────────────────────────────────────┤
│ OpenWrt Kernel (MIPS)                   │ ← Hardware drivers
└─────────────────────────────────────────┘
```

**OpenWrt Configuration:**

- **Image:** OpenWrt 23.05.0 (stable for TP-Link C6)
- **Boot:** 16MB flash (minimal OS) + microSD (apps, data)
- **Root filesystem:** Read-only + overlay (tmpfs for logs)
- **Packages included:**
  - `dnsmasq` (DHCP, DNS, captive portal redirect)
  - `hostapd` (WiFi access point)
  - `uci` (config management)
  - `gpsd` (GPS daemon)
  - `curl` (HTTP client for syncing)
  - `mosquitto-client` (MQTT)
  - `sqlite3` (database)
  - `openssl` (HTTPS, certificate handling)

### 2.2 Custom Daemon Architecture

**Language Choice:** Node.js (easy scripting, good for async I/O + events)

**Core Modules:**

```
daemon/
├── main.js                    # Entry point, event loop
├── services/
│   ├── WiFiService.js         # Hostapd management, client tracking
│   ├── CaptivePortalService.js # Portal redirect, authentication
│   ├── AdCacheService.js       # Download, store, serve ads
│   ├── DataTrackingService.js  # Per-device data usage
│   ├── GPSService.js           # Read GPS, store locations
│   ├── SyncService.js          # Offline queue → backend
│   ├── CloudService.js         # HTTP/MQTT to backend
│   └── ConfigService.js        # Remote config from backend
├── models/
│   ├── Device.js               # Tracked WiFi clients
│   ├── Ad.js                   # Cached advertisement
│   ├── AdView.js               # User watched ad event
│   ├── GPSTrack.js             # Location point
│   └── SyncQueue.js            # Pending events
├── lib/
│   ├── database.js             # SQLite wrapper
│   ├── logger.js               # Structured logging
│   ├── encryption.js           # Local data encryption
│   └── utils.js                # Helpers
├── config/
│   ├── settings.json           # Default settings
│   └── certs/                  # Self-signed certs
└── public/
    ├── captive-portal.html     # Login page
    ├── ad-display.html         # Ad video player
    └── assets/                 # CSS, JS, images
```

### 2.3 Service Details

**1. WiFi Service (HostAPD Manager)**

```javascript
// services/WiFiService.js
class WiFiService extends EventEmitter {
  constructor(config) {
    super();
    this.config = config;
    this.clients = new Map(); // MAC → {connected_at, data_used_mb, ...}
    this.startHostAPD();
  }

  startHostAPD() {
    // Generate hostapd.conf
    const config = `
      interface=wlan0
      driver=nl80211
      ssid=${this.config.network.ssid}
      hw_mode=g
      channel=6
      wmm_enabled=1
      auth_algs=1
      wpa=3
      wpa_passphrase=${this.config.network.password}
      wpa_key_mgmt=WPA-PSK
      wpa_pairwise=CCMP
      ieee80211n=1
    `;
    
    // Start daemon
    this.hostapd = spawn('hostapd', ['/etc/hostapd.conf']);
    
    // Monitor connected clients
    setInterval(() => this.updateClientList(), 5000);
  }

  updateClientList() {
    // Read from iw dev wlan0 station dump
    exec('iw dev wlan0 station dump', (err, stdout) => {
      const stations = this.parseStations(stdout);
      stations.forEach(station => {
        if (!this.clients.has(station.mac)) {
          // New client connected
          this.emit('client:connected', {
            mac: station.mac,
            signal_dbm: station.signal,
            tx_bytes: station.tx_bytes,
            rx_bytes: station.rx_bytes
          });
          
          this.clients.set(station.mac, {
            connected_at: new Date(),
            data_used_mb: 0,
            authenticated: false,
            device_id: null
          });
        }
      });
    });
  }

  // Implement rate limiting per client
  rateLimit(mac, throttle_kbps) {
    // Use tc (traffic control) to limit bandwidth
    exec(`tc class add dev br-lan parent 1:1 classid 1:${this.getMacId(mac)} htb rate ${throttle_kbps}kbit`, 
      (err) => {
        if (err) console.error('tc failed:', err);
      }
    );
  }
}
```

**2. Captive Portal Service**

```javascript
// services/CaptivePortalService.js
const express = require('express');
const app = express();

class CaptivePortalService {
  constructor(wifiService, adService) {
    this.wifiService = wifiService;
    this.adService = adService;
    this.setupRoutes();
  }

  setupRoutes() {
    // Intercept all HTTP traffic on port 80
    app.get('/*', (req, res) => {
      const mac = req.ip; // In practice, get from ARP table
      const client = this.wifiService.clients.get(mac);

      if (client && client.authenticated) {
        // Already logged in, allow to internet
        res.writeHead(302, { Location: req.url });
        res.end();
        return;
      }

      if (req.path === '/api/otp') {
        // User submitted phone number
        return this.handleOTPRequest(req, res, mac);
      }

      if (req.path === '/api/verify-otp') {
        // User verified OTP
        return this.handleOTPVerification(req, res, mac);
      }

      if (req.path === '/api/watch-ad') {
        // Serve pre-loaded ad
        return this.serveAd(req, res, mac);
      }

      if (req.path === '/api/ad-complete') {
        // User finished watching ad
        return this.handleAdCompletion(req, res, mac);
      }

      // Default: show login page
      res.set('Content-Type', 'text/html');
      res.send(this.getLoginHTML());
    });

    // Start server on :80
    app.listen(80);
  }

  async handleOTPRequest(req, res, mac) {
    const { phone } = req.body;
    
    // Validate phone format (E.164)
    if (!this.isValidPhone(phone)) {
      return res.status(400).json({ error: 'Invalid phone number' });
    }

    // Generate OTP
    const otp = Math.floor(100000 + Math.random() * 900000).toString();
    
    // Store in memory (TTL 10 min)
    this.otpCache.set(mac, {
      phone: phone,
      otp_hash: bcrypt(otp),
      expires_at: Date.now() + 10*60*1000,
      attempts: 0
    });

    // Send SMS via backend API (if online)
    // Or local fallback: log to console for demo
    console.log(`[OTP] ${phone}: ${otp}`);

    res.json({
      status: 'otp_sent',
      expires_in_seconds: 600,
      message: 'Check your SMS for OTP code'
    });
  }

  async handleOTPVerification(req, res, mac) {
    const { otp_code } = req.body;
    const stored = this.otpCache.get(mac);

    if (!stored) {
      return res.status(400).json({ error: 'OTP expired' });
    }

    if (stored.attempts >= 3) {
      this.otpCache.delete(mac);
      return res.status(429).json({ error: 'Too many attempts' });
    }

    // Verify OTP
    if (!bcrypt.compare(otp_code, stored.otp_hash)) {
      stored.attempts++;
      return res.status(401).json({ error: 'Incorrect OTP', attempts_remaining: 3 - stored.attempts });
    }

    // Mark as authenticated
    const client = this.wifiService.clients.get(mac);
    client.authenticated = true;
    client.phone = stored.phone;
    client.device_id = this.generateDeviceID(mac, stored.phone);
    client.authenticated_at = new Date();

    // Queue ad display
    const ad = await this.adService.getNextAd(mac, stored.phone);

    res.json({
      status: 'authenticated',
      device_id: client.device_id,
      next_action: 'watch_ad',
      ad: ad ? ad.toJSON() : null
    });
  }

  async serveAd(req, res, mac) {
    const client = this.wifiService.clients.get(mac);
    if (!client || !client.authenticated) {
      return res.status(403).json({ error: 'Not authenticated' });
    }

    const ad = await this.adService.getNextAd(mac, client.phone);
    if (!ad) {
      // No ads available, grant access anyway (fallback)
      res.json({
        status: 'no_ads',
        message: 'No ads available, enjoy free WiFi!'
      });
      client.wifi_token_granted = true;
      return;
    }

    // Serve HTML player
    res.set('Content-Type', 'text/html');
    res.send(this.getAdPlayerHTML(ad));
  }

  async handleAdCompletion(req, res, mac) {
    const { ad_id, duration_seconds } = req.body;
    const client = this.wifiService.clients.get(mac);

    if (!client) {
      return res.status(400).json({ error: 'Invalid client' });
    }

    // Record completion
    await this.adService.recordView({
      ad_id,
      device_id: client.device_id,
      duration_seconds,
      location: client.gps_location,
      timestamp: new Date()
    });

    // Grant WiFi token
    client.wifi_token_granted = true;
    client.data_quota_mb = 50;
    client.quota_reset_at = new Date(Date.now() + 24*60*60*1000);

    // Remove rate limit for this client
    this.wifiService.rateLimit(mac, 0); // 0 = unlimited

    res.json({
      status: 'success',
      data_unlocked_mb: 50,
      token_valid_until: client.quota_reset_at
    });
  }

  getLoginHTML() {
    return `
<!DOCTYPE html>
<html>
<head>
  <title>Free WiFi</title>
  <style>
    body { font-family: sans-serif; text-align: center; margin: 50px; }
    input { padding: 10px; font-size: 16px; width: 200px; }
    button { padding: 10px 30px; background: #007bff; color: white; border: none; cursor: pointer; }
  </style>
</head>
<body>
  <h1>Free WiFi for Commuters</h1>
  <p>Watch an ad and get free internet!</p>
  
  <form>
    <input type="tel" id="phone" placeholder="+27 81 234 5678" required>
    <button type="button" onclick="requestOTP()">Send OTP</button>
  </form>

  <div id="otp-form" style="display:none; margin-top:20px;">
    <input type="text" id="otp" placeholder="Enter 6-digit code" maxlength="6">
    <button type="button" onclick="verifyOTP()">Verify</button>
  </div>

  <script>
    async function requestOTP() {
      const phone = document.getElementById('phone').value;
      const res = await fetch('/api/otp', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ phone })
      });
      const data = await res.json();
      if (data.status === 'otp_sent') {
        document.getElementById('otp-form').style.display = 'block';
      }
    }

    async function verifyOTP() {
      const otp_code = document.getElementById('otp').value;
      const res = await fetch('/api/verify-otp', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ otp_code })
      });
      const data = await res.json();
      if (data.status === 'authenticated') {
        window.location.href = '/api/watch-ad';
      }
    }
  </script>
</body>
</html>
    `;
  }

  getAdPlayerHTML(ad) {
    return `
<!DOCTYPE html>
<html>
<head>
  <title>Watch Advertisement</title>
  <script src="https://cdnjs.cloudflare.com/ajax/libs/video.js/7.20.3/video.min.js"></script>
  <style>
    body { margin: 0; padding: 20px; text-align: center; }
    #ad-player { max-width: 800px; margin: 0 auto; }
    #skip-button { display: none; margin-top: 20px; }
  </style>
</head>
<body>
  <h2>Watch this ad to get free WiFi (${ad.duration_seconds} seconds)</h2>
  
  <video id="ad-player" class="video-js" controls autoplay width="640" height="360">
    <source src="${ad.media_url}" type="video/mp4">
  </video>

  <div>
    <p>Watch time: <span id="watch-time">0</span>s / ${ad.duration_seconds}s</p>
  </div>

  <button id="skip-button" onclick="skipAd()" style="display:none; padding: 10px 20px; background: #dc3545; color: white; border: none; cursor: pointer;">
    Skip Ad (X)
  </button>

  <div id="completion-message" style="display:none; margin-top: 20px; padding: 20px; background: #d4edda;">
    <h3 style="color: #155724;">✓ Ad Complete!</h3>
    <p>You've unlocked 50MB of free WiFi. Enjoy!</p>
  </div>

  <script>
    const player = videojs('ad-player');
    const adDuration = ${ad.duration_seconds};
    let watchedSeconds = 0;
    let canSkip = false;

    player.on('timeupdate', () => {
      watchedSeconds = Math.floor(player.currentTime());
      document.getElementById('watch-time').textContent = watchedSeconds;
      
      // Allow skip after 80% watched
      if (watchedSeconds > adDuration * 0.8) {
        document.getElementById('skip-button').style.display = 'block';
        canSkip = true;
      }
      
      // Auto-complete when video ends
      if (watchedSeconds >= adDuration - 1) {
        completeAd();
      }
    });

    async function completeAd() {
      const res = await fetch('/api/ad-complete', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          ad_id: '${ad.id}',
          duration_seconds: watchedSeconds
        })
      });
      const data = await res.json();
      if (data.status === 'success') {
        document.getElementById('ad-player').style.display = 'none';
        document.getElementById('completion-message').style.display = 'block';
        setTimeout(() => {
          window.location.href = 'http://example.com'; // Redirect to internet
        }, 3000);
      }
    }

    function skipAd() {
      if (canSkip) completeAd();
    }
  </script>
</body>
</html>
    `;
  }
}
```

---

## PART 3: EDGE CACHING STRATEGY

### 3.1 Local Ad Cache Architecture

**Storage Layout on microSD:**

```
/mnt/ads/ (200GB allocation)
├── compressed/
│   ├── ad_uuid_1.webm         (2MB, H.265 codec)
│   ├── ad_uuid_2.webm
│   └── ... (100+ ads)
├── metadata.json              (List of cached ads with metadata)
├── index.sqlite               (Search index, completions)
└── download_queue.json        (Pending downloads)

/mnt/db/
├── router.db                  (SQLite: local events)
├── sync_queue.json            (Pending uploads)
└── gps_history.json           (Last 24h points)

/var/log/
├── router.log                 (Daemon logs, 500MB ring buffer)
└── system.log                 (OpenWrt logs)
```

### 3.2 Ad Download & Compression

**Video Encoding Strategy:**

```bash
# Original ad format (from backend)
# Input: 30-45 second video, 1080p, varies

# Server-side compression (before sending to router)
ffmpeg -i input.mp4 \
  -c:v libx265 \
  -crf 28 \
  -vf scale=640:360 \
  -c:a aac -b:a 64k \
  -movflags +faststart \
  output.webm

# Result: 2-3 MB per 30-second ad
# Bandwidth: ~5 Mbps download speed → 6 ads/min ≈ 360 ads/hour
```

**Cache Management Algorithm:**

```python
# CacheManager algorithm (runs every 6 hours)
def manage_cache():
    available_space = check_disk_free()
    
    if available_space < 1GB:
        # Delete oldest ads (by last_accessed timestamp)
        old_ads = database.query("""
            SELECT id FROM ads 
            ORDER BY last_accessed ASC 
            LIMIT (cache_size - target_size_gb) / avg_ad_size
        """)
        for ad in old_ads:
            delete_ad_file(ad.id)
            database.mark_deleted(ad.id)

def download_priority_ads():
    """Download ads during off-peak hours (23:00-05:00)"""
    if is_off_peak() and has_internet():
        queue = database.query("""
            SELECT * FROM download_queue 
            ORDER BY priority DESC, created_at ASC
            LIMIT 5
        """)
        
        for ad in queue:
            if download_space_available(ad.size_mb):
                download_from_backend(ad)
                mark_cached(ad)
            else:
                break  # Try again later

def search_cached_ads(location, user_history):
    """Intelligent ad selection from local cache"""
    # Filter cached ads by:
    # 1. Geo-targeting (advertiser zone includes commuter location)
    # 2. Completion rate (high completion = more likely to retain user)
    # 3. Not recently viewed (avoid fatigue)
    # 4. Time-of-day match
    
    candidates = database.query("""
        SELECT a.* FROM ads a
        WHERE a.cached = true
          AND a.advertiser_zone @> st_point(?, ?)  -- PostGIS geometry
          AND a.status = 'active'
          AND a.id NOT IN (
              SELECT ad_id FROM recent_views 
              WHERE user = ? AND viewed_at > now() - interval '1 hour'
          )
          AND (
              SELECT COUNT(*) FROM time_slots ts
              WHERE ts.campaign_id = a.campaign_id
              AND ts.start_hour <= hour(now())
              AND ts.end_hour >= hour(now())
          ) > 0
        ORDER BY a.completion_rate DESC
        LIMIT 1
    """, commuter_lat, commuter_lon, device_id)
    
    return candidates[0] if candidates else fallback_ad()
```

### 3.3 Ad Cache Sync Protocol

**Morning Sync (when router online):**

```javascript
// SyncService.js - Triggered at 05:00 AM or when online
async function syncAdCache() {
  // 1. Download list of ads to cache
  const adList = await backendAPI.getAdsCacheList({
    router_id: ROUTER_ID,
    location: lastGPSLocation,
    cached_ad_ids: getCachedAdIds()
  });

  // 2. Calculate what to download
  const toDownload = [];
  for (const ad of adList) {
    if (!isAdCached(ad.id)) {
      toDownload.push({
        ad_id: ad.id,
        download_url: ad.download_url,
        size_mb: ad.size_mb,
        priority: ad.priority
      });
    }
  }

  // 3. Download in parallel (max 3 concurrent)
  const queue = new DownloadQueue(3);
  for (const task of toDownload) {
    queue.add(async () => {
      const file = await downloadFile(task.download_url);
      await validateChecksum(file, task.checksum);
      await cacheAd(task.ad_id, file);
      database.markCached(task.ad_id, new Date());
    });
  }

  await queue.complete();

  // 4. Log sync completion
  logger.info(`Cache sync complete: ${toDownload.length} new ads`, {
    total_cached: getCachedAdIds().length,
    storage_used_gb: getDiskUsed()
  });
}
```

---

## PART 4: DATA TRACKING & RATE LIMITING

### 4.1 Per-Device Usage Tracking

```javascript
// DataTrackingService.js
class DataTrackingService {
  constructor(wifiService) {
    this.wifiService = wifiService;
    this.ipv4Flows = new Map(); // IP → {mac, bytes_up, bytes_down, tracked_at}
    this.startPacketCapture();
  }

  startPacketCapture() {
    // Use iptables to count bytes per IP
    setInterval(() => {
      exec("iptables -L -n -v | grep ACCEPT", (err, stdout) => {
        const flows = this.parseIPTablesOutput(stdout);
        
        for (const [ip, bytes] of Object.entries(flows)) {
          const mac = this.ipv4ToMac(ip);
          const client = this.wifiService.clients.get(mac);
          
          if (client) {
            client.data_used_mb = Math.ceil(bytes / 1024 / 1024);
            
            // Enforce quota
            if (client.wifi_token_granted && client.data_used_mb > client.data_quota_mb) {
              this.throttleClient(mac); // Rate limit to 100 kbps
            }
          }
        }
      });
    }, 5000);
  }

  throttleClient(mac) {
    // Use tc (traffic control) to limit to 100 kbps
    exec(`tc filter add dev br-lan parent 1:0 prio 1 protocol ip u32 match ip src ${this.macToIP(mac)} flowid 1:1`,
      (err) => {
        if (!err) {
          console.log(`[THROTTLE] ${mac}: Limited to 100 kbps`);
        }
      }
    );
  }

  recordUsage(mac, bytes_up, bytes_down) {
    const client = this.wifiService.clients.get(mac);
    if (!client) return;

    client.data_used_mb += (bytes_up + bytes_down) / 1024 / 1024;
    client.last_packet_at = new Date();

    // Log to database for later sync
    database.insertUsageRecord({
      device_id: client.device_id,
      timestamp: new Date(),
      bytes_used: bytes_up + bytes_down,
      ip_address: this.macToIP(mac),
      gps_location: client.gps_location
    });
  }
}
```

### 4.2 Preventing Ad-Bypass

**Security Measures:**

1. **Captive Portal Lock:**
   - All HTTP traffic redirects to portal
   - HTTPS bypasses are blocked at WiFi level
   - DNS hijacking: All DNS queries resolve to router IP

2. **Session Binding:**
   - WiFi token is MAC-bound (tied to device MAC address)
   - Token expires after 24 hours
   - Changing MAC address requires re-authentication

3. **Rate Limit Enforcement:**
   - Unauthenticated clients: 1 Mbps (useless for streaming)
   - Authenticated (pre-ad): 100 kbps (intentionally slow)
   - Authenticated (post-ad): Full speed (50 Mbps+ if ISP allows)

4. **VPN/Proxy Detection:**
   ```bash
   # Block known VPN/proxy ports
   iptables -A FORWARD -p tcp --dport 8080 -j DROP
   iptables -A FORWARD -p tcp --dport 3128 -j DROP
   iptables -A FORWARD -p tcp --dport 1080 -j DROP
   # Block OpenVPN, WireGuard
   iptables -A FORWARD -p udp --dport 1194 -j DROP
   iptables -A FORWARD -p udp --dport 51820 -j DROP
   ```

5. **Ad Completion Verification:**
   - Client-side: Timer + user interaction tracking
   - Server-side: Validate duration matches (if logged before 5 sec, reject)
   - Prevent multiple views: Mark ad_view with timestamp + checksum

---

## PART 5: GPS TRACKING & ROUTE PREDICTION

### 5.1 GPS Data Collection

```javascript
// GPSService.js
const { spawn } = require('child_process');
const gpsd = spawn('gpsd', ['-n', '/dev/ttyUSB0', '-F', '/var/run/gpsd.sock']);

class GPSService extends EventEmitter {
  constructor(config) {
    super();
    this.config = config;
    this.location = null;
    this.trackHistory = []; // Last 24h points
    this.startGPSListener();
  }

  startGPSListener() {
    // Connect to gpsd socket
    const socket = dgram.createSocket('udp4');
    
    setInterval(() => {
      // Request current position from gpsd
      exec("gpsctl -c -x '$GPGGA*'", (err, stdout) => {
        const gpsData = this.parseGPRMC(stdout);
        
        if (gpsData && gpsData.valid) {
          this.location = {
            lat: gpsData.latitude,
            lon: gpsData.longitude,
            accuracy_m: gpsData.accuracy,
            speed_kmh: gpsData.speed,
            timestamp: new Date()
          };

          // Store in local history
          this.trackHistory.push(this.location);
          
          // Keep only 24 hours
          const oneDayAgo = Date.now() - 24*60*60*1000;
          this.trackHistory = this.trackHistory.filter(t => t.timestamp > oneDayAgo);

          // Emit for route matching
          this.emit('location', this.location);
        }
      });
    }, 5000); // 5-second poll
  }

  getRouteMatch() {
    // Match current GPS track to known taxi route
    // Uses local OSM data (downloaded at startup)
    const nearbyRoutes = this.osmRouter.match(this.trackHistory);
    return nearbyRoutes[0] || null;
  }

  persistToDatabase() {
    // Save GPS track for later sync
    database.insertGPSTrack({
      router_id: ROUTER_ID,
      points: this.trackHistory,
      recorded_at: new Date()
    });
  }
}
```

### 5.2 Route Heatmap Generation

```javascript
// On router, weekly (low CPU usage)
function generateLocalHeatmap() {
  const zonesVisited = {};
  
  for (const point of trackHistory) {
    // Convert lat/lon to geohash (precision 6 ≈ 1.2km cells)
    const geohash = Geohash.encode(point.lat, point.lon, 6);
    
    if (!zonesVisited[geohash]) {
      zonesVisited[geohash] = 0;
    }
    zonesVisited[geohash]++;
  }
  
  // Store locally for sync
  database.insertLocalHeatmap({
    router_id: ROUTER_ID,
    geohash_zones: zonesVisited,
    recorded_date: new Date()
  });
}
```

---

## PART 6: BACKEND COMMUNICATION

### 6.1 Communication Protocol: MQTT vs HTTP

**Decision: Hybrid (MQTT for real-time, HTTP for bulk sync)**

| Feature | MQTT | HTTP |
|---------|------|------|
| **Latency** | < 1s | 5-30s |
| **Bandwidth** | Low (headers 2-4 bytes) | High (headers 500+ bytes) |
| **Offline handling** | Built-in queue | App-side queue |
| **Device management** | Native push | Polling |
| **Firewall issues** | Rare (port 8883 open) | Common (corporate proxies) |
| **Battery impact** | Low (persistent connection) | Medium (periodic wake) |

**Implementation:**

```python
# Choice: MQTT for events, HTTP for bulk data

# MQTT Topics:
MQTT_TOPICS = {
  'router/heartbeat/{router_id}': {...},          # 1/min
  'router/location/{router_id}': {...},           # 1/min (batched)
  'ad/completed/{router_id}': {...},              # Per ad
  'device/command/{router_id}': {...},            # From backend
  'firmware/update/{router_id}': {...},           # Notifications
}

# HTTP Endpoints:
HTTP_ENDPOINTS = {
  'POST /api/sync/upload': 'Batch event upload',
  'GET /api/config': 'Fetch remote config',
  'GET /api/ads/cache': 'List ads to cache',
  'POST /api/health': 'System diagnostics'
}
```

### 6.2 MQTT Implementation

```javascript
// mqtt-client.js
const mqtt = require('mqtt');

class MQTTClient {
  constructor(config) {
    this.config = config;
    this.client = mqtt.connect(`mqtt://${config.mqtt_broker}:1883`, {
      clientId: `router-${config.router_id}`,
      username: config.mqtt_username,
      password: config.mqtt_password,
      keepalive: 60,
      reconnectPeriod: 5000,
      protocolVersion: 4
    });

    this.setupHandlers();
  }

  setupHandlers() {
    this.client.on('connect', () => {
      console.log('[MQTT] Connected to broker');
      this.startHeartbeat();
      this.subscribeToCommands();
    });

    this.client.on('message', (topic, message) => {
      this.handleMessage(topic, JSON.parse(message));
    });

    this.client.on('error', (err) => {
      logger.error('[MQTT] Error:', err);
    });
  }

  startHeartbeat() {
    setInterval(() => {
      this.publish('router/heartbeat', {
        router_id: this.config.router_id,
        firmware_version: this.config.version,
        uptime_seconds: process.uptime(),
        battery_percent: getBatteryPercent(),
        storage_free_gb: getDiskFreeGB(),
        active_clients: this.getActiveClientCount(),
        gps_location: lastGPSLocation,
        timestamp: new Date().toISOString()
      });
    }, 60000); // Every minute
  }

  subscribeToCommands() {
    this.client.subscribe(`device/command/${this.config.router_id}`);
    this.client.subscribe(`firmware/update/${this.config.router_id}`);
  }

  handleMessage(topic, data) {
    if (topic.includes('/command/')) {
      this.executeCommand(data);
    } else if (topic.includes('/update/')) {
      this.handleFirmwareUpdate(data);
    }
  }

  publish(topic, payload) {
    const message = JSON.stringify(payload);
    
    // Publish with QoS 1 (at least once)
    this.client.publish(topic, message, { qos: 1 }, (err) => {
      if (err) {
        logger.error(`[MQTT] Publish failed to ${topic}:`, err);
        // Queue for later retry
        this.queueOfflineMessage(topic, message);
      }
    });
  }

  queueOfflineMessage(topic, message) {
    // Store in SQLite for later
    database.insertOfflineMessage({
      topic: topic,
      payload: message,
      created_at: new Date()
    });
  }
}
```

### 6.3 HTTP Sync (Bulk Upload)

```javascript
// http-sync.js
class HTTPSyncService {
  async syncOfflineQueue() {
    // Triggered: at 05:00 AM or when online > 10 min

    const pendingEvents = database.query(`
      SELECT * FROM offline_queue 
      WHERE synced_at IS NULL 
      ORDER BY created_at ASC
      LIMIT 1000
    `);

    if (pendingEvents.length === 0) return;

    // Batch into payload
    const payload = {
      router_id: ROUTER_ID,
      batch_timestamp: new Date().toISOString(),
      events: pendingEvents.map(e => ({
        event_id: e.id,
        type: e.type, // 'ad_viewed', 'gps_track', 'session_start'
        data: JSON.parse(e.data),
        created_at: e.created_at
      }))
    };

    // Compress with gzip
    const compressed = await gzip(JSON.stringify(payload));
    
    // Upload with retry
    let retries = 3;
    while (retries > 0) {
      try {
        const response = await fetch(`${this.backendURL}/api/sync/upload`, {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            'Content-Encoding': 'gzip',
            'Authorization': `Bearer ${this.authToken}`,
            'X-Router-ID': ROUTER_ID,
            'X-Firmware-Version': FW_VERSION
          },
          body: compressed,
          timeout: 30000
        });

        if (response.status === 200) {
          const result = await response.json();
          
          // Mark as synced
          for (const eventId of result.synced_event_ids) {
            database.updateOfflineQueue(eventId, {
              synced_at: new Date()
            });
          }

          logger.info(`[SYNC] Uploaded ${result.synced_event_ids.length} events`);
          return;
        } else {
          throw new Error(`HTTP ${response.status}`);
        }
      } catch (err) {
        logger.warn(`[SYNC] Attempt ${4 - retries} failed:`, err.message);
        retries--;
        
        if (retries > 0) {
          await sleep(Math.pow(2, 4 - retries) * 1000); // Exponential backoff
        }
      }
    }

    logger.error('[SYNC] Upload failed after 3 retries');
    // Keep in queue, try again next time
  }
}
```

---

## PART 7: SECURITY ARCHITECTURE

### 7.1 Preventing Ad-Bypass Attacks

**Threat Model:**

```
1. Client bypasses captive portal
   → Mitigation: DNS hijacking + firewall rules

2. User spoofs MAC address
   → Mitigation: Session binding via device fingerprinting

3. User installs VPN/proxy
   → Mitigation: Port-level blocking

4. User disables WiFi, uses cellular
   → Mitigation: Not preventable, but tracked via analytics

5. Attacker intercepts backend communication
   → Mitigation: TLS + mutual authentication
```

**Implementation:**

```bash
#!/bin/bash
# firewall-rules.sh - Enforce captive portal

# 1. DNS hijacking (all DNS → router)
iptables -t nat -A PREROUTING -p udp --dport 53 -j DNAT --to-destination 127.0.0.1:53

# 2. HTTP interception (all port 80 → captive portal)
iptables -t nat -A PREROUTING -p tcp --dport 80 -d ! $ROUTER_IP -j REDIRECT --to-ports 8080

# 3. HTTPS passthrough (blocked until authenticated)
iptables -A FORWARD -p tcp --dport 443 -m state --state NEW -j DROP

# 4. VPN/Proxy port blocking
for port in 1194 51820 8080 3128 1080 9999; do
  iptables -A FORWARD -p tcp --dport $port -j DROP
  iptables -A FORWARD -p udp --dport $port -j DROP
done

# 5. Once authenticated, allow full access
# (per-device iptables rules based on MAC)
iptables -A FORWARD -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
```

### 7.2 Encryption & Certificate Management

```javascript
// cert-manager.js
const crypto = require('crypto');
const fs = require('fs');

class CertificateManager {
  constructor() {
    // Generate self-signed certificate (valid 1 year)
    this.generateSelfSignedCert();
    
    // Load for express/https
    this.key = fs.readFileSync('/etc/certs/router.key');
    this.cert = fs.readFileSync('/etc/certs/router.crt');
  }

  generateSelfSignedCert() {
    exec(`
      openssl req -x509 -newkey rsa:2048 -keyout router.key -out router.crt -days 365 -nodes \\
      -subj "/C=ZA/ST=Western Cape/L=Cape Town/O=WiFi Platform/CN=$(hostname)"
    `, (err) => {
      if (err) console.error('Cert generation failed:', err);
    });
  }

  // Pin public key for MQTT backend auth
  getPinnedPublicKey() {
    return crypto
      .createPublicKey(this.cert)
      .export({ format: 'pem', type: 'spki' });
  }
}
```

### 7.3 Local Data Encryption

```javascript
// encryption.js
const crypto = require('crypto');

class LocalEncryption {
  constructor(routerId) {
    // Derive key from router MAC + secret
    this.encryptionKey = crypto
      .pbkdf2Sync(routerId, 'salt', 100000, 32, 'sha256');
  }

  encryptDB(filePath) {
    // Encrypt SQLite database at rest
    const data = fs.readFileSync(filePath);
    const iv = crypto.randomBytes(16);
    
    const cipher = crypto.createCipheriv('aes-256-cbc', this.encryptionKey, iv);
    const encrypted = Buffer.concat([
      iv,
      cipher.update(data),
      cipher.final()
    ]);

    fs.writeFileSync(filePath, encrypted);
  }

  decryptDB(filePath) {
    const encrypted = fs.readFileSync(filePath);
    const iv = encrypted.slice(0, 16);
    
    const decipher = crypto.createDecipheriv('aes-256-cbc', this.encryptionKey, iv);
    const decrypted = Buffer.concat([
      decipher.update(encrypted.slice(16)),
      decipher.final()
    ]);

    return decrypted;
  }
}
```

---

## PART 8: DEPLOYMENT & OPERATIONS

### 8.1 Router Deployment Checklist

```bash
# Pre-installation
[ ] Router hardware ready (all components soldered, tested)
[ ] SIM card inserted (Vodacom, MTN, or Cell C)
[ ] microSD card formatted (ext4), capacity tested
[ ] OpenWrt firmware compiled & validated
[ ] Custom daemon code tested locally

# Installation (in taxi)
[ ] Mount enclosure under seat or behind panel
[ ] Connect 12V power via buck converter (fused 3A)
[ ] Connect GPS antenna to SMA connector
[ ] Connect cellular antenna
[ ] Verify LED indicators (power, WiFi, data)

# Post-installation
[ ] SSH into router: ssh root@192.168.1.1
[ ] Update system time: ntpdate time.nist.gov
[ ] Run firmware update check
[ ] Test ad download & playback
[ ] Verify GPS signal (5+ satellites)
[ ] Test data sync (upload 100 events)
[ ] Reboot and verify auto-startup

# Taxi operator training
[ ] Show WiFi name (SSID) and explain user flow
[ ] Demonstrate captive portal on phone
[ ] Show how to restart router (hard reset button)
[ ] Provide helpline number
```

### 8.2 Remote Management

**Via MQTT command topic:**

```json
// Command: Restart router
{
  "command": "reboot",
  "scheduled_in_seconds": 300
}

// Command: Download new firmware
{
  "command": "update_firmware",
  "version": "1.2.3",
  "download_url": "https://...",
  "checksum_sha256": "abc123..."
}

// Command: Update remote config
{
  "command": "update_config",
  "config": {
    "ad_cache_size_gb": 250,
    "gps_poll_interval_seconds": 5,
    "sync_interval_minutes": 60
  }
}

// Command: Collect diagnostics
{
  "command": "diagnostics",
  "include": ["system_info", "network_status", "storage_usage", "error_logs"]
}
```

### 8.3 Troubleshooting

**Common Issues:**

| Issue | Cause | Fix |
|-------|-------|-----|
| No WiFi signal | Router crashed | SSH & run `hostapd restart` |
| GPS not working | Antenna disconnected | Check SMA connector, reseat |
| Ads not downloading | Offline too long | Trigger manual sync via MQTT |
| Users can't authenticate | SMS gateway down | Fallback to offline OTP (local DB) |
| Storage full | Cache not rotating | SSH & run `/scripts/cleanup-cache.sh` |
| High power draw | GPS always on | SSH & adjust poll interval to 30s |

---

## PART 9: COST & SCALING SUMMARY

**Unit Economics (per router, annual):**

| Item | Cost (ZAR) | Notes |
|------|-----------|-------|
| Hardware | 4,350 | One-time (3-year lifespan assumed) |
| Cellular data | 600 | 5GB/month @ R100/GB |
| Backend API | 150 | ~0.5 req/sec * 365 days |
| Support/replacement | 200 | Occasional repairs |
| **Total/year** | **R5,300** | ~R440/month per unit |

**Revenue (per router, annual):**

| Source | Rate | Volume | Annual Revenue |
|--------|------|--------|-----------------|
| Ads served | R0.50/view | 5000/month | R30,000 |
| Router operator share (70%) | | | **R21,000** |
| Platform share (30%) | | | **R9,000** |
| Platform profit per router | | | **R3,700** |

**Payback Period:** 1.4 years per router | **Gross Margin:** 70% (after COGS)

**Scale to 1000 routers = R3.7M annual revenue**

---

## PART 10: DEVICE SECURITY HARDENING

### 10.1 Firmware Lockdown

```bash
# Read-only root filesystem
mount -o remount,ro /

# Disable unused services
/etc/init.d/uhttpd disable
/etc/init.d/samba disable

# Restrict SSH access
echo "PermitRootLogin prohibit-password" >> /etc/ssh/sshd_config
echo "PasswordAuthentication no" >> /etc/ssh/sshd_config

# Auto-update security patches (weekly)
echo "0 2 * * 0 opkg update && opkg upgrade" | crontab -

# Watchdog: auto-reboot if unresponsive > 5 min
/etc/init.d/watchdog enable
```

### 10.2 Attack Surface Reduction

```
CLOSED PORTS:
- 22 (SSH): Accessible only from backend via VPN
- 23 (Telnet): Disabled
- 53 (DNS): Local only
- 80 (HTTP): Local captive portal only
- 443 (HTTPS): Blocked until authenticated

OPEN PORTS:
- 8883 (MQTT): To backend only
- WiFi SSID: Broadcast hidden (MAC-based only)
```

---

## CONCLUSION

This system provides:
- ✅ Low-cost hardware ($4,350/unit in SA)
- ✅ Offline-first ad serving via local cache
- ✅ Data tracking & rate limiting per device
- ✅ Secure backend sync (MQTT + HTTP)
- ✅ GPS tracking for heatmaps & analytics
- ✅ Prevents ad-bypass via multiple layers
- ✅ Scalable to 1000+ routers
- ✅ Profitable unit economics (R3.7k/router/year)

The captured portal, ad serving, and sync mechanisms are designed for low bandwidth and intermittent connectivity typical in South African taxis. Security focuses on preventing users from bypassing the ad requirement while maintaining commuter privacy.
