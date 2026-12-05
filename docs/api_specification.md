# Microservices API Specification
## WiFi + Ads Platform

---

## 1. AUTH SERVICE

Base URL: `https://api.wifiads.local/auth`

### 1.1 Request OTP

**Endpoint:** `POST /auth/otp/request`

**Purpose:** Initiate authentication by sending OTP to phone.

**Request:**
```json
{
  "phone": "+27821234567",
  "user_type": "commuter" | "advertiser",
  "device_id": "uuid"
}
```

**Response (200):**
```json
{
  "status": "ok",
  "otp_request_id": "uuid",
  "expires_in_seconds": 600,
  "message": "OTP sent to +27821234567. Valid for 10 minutes."
}
```

**Errors:**
- `400`: Invalid phone format (not E.164)
- `429`: Too many requests (3/hour/IP rate limit)
- `503`: SMS provider timeout

---

### 1.2 Verify OTP

**Endpoint:** `POST /auth/otp/verify`

**Request:**
```json
{
  "otp_request_id": "uuid",
  "otp_code": "123456",
  "device_id": "uuid"
}
```

**Response (200):**
```json
{
  "status": "ok",
  "access_token": "eyJhbGciOiJSUzI1NiI...",
  "refresh_token": "eyJhbGciOiJSUzI1NiI...",
  "expires_in": 86400,
  "user_id": "uuid",
  "user": {
    "id": "uuid",
    "phone_last_4": "4567",
    "created_at": "2025-04-09T10:00:00Z"
  }
}
```

**Errors:**
- `400`: OTP expired or invalid
- `401`: Incorrect OTP (max 3 attempts)
- `404`: OTP request not found

---

### 1.3 Refresh Token

**Endpoint:** `POST /auth/refresh`

**Headers:**
```
Authorization: Bearer {refresh_token}
```

**Response (200):**
```json
{
  "access_token": "eyJhbGciOiJSUzI1NiI...",
  "expires_in": 86400
}
```

---

### 1.4 Validate Token

**Endpoint:** `POST /auth/validate`

**Headers:**
```
Authorization: Bearer {access_token}
```

**Response (200):**
```json
{
  "status": "valid",
  "user_id": "uuid",
  "scopes": ["read:balance", "write:watch_ads"],
  "exp": 1649626400
}
```

**Response (401):**
```json
{
  "error": "token_expired",
  "message": "Token expired at 2025-04-09T18:00:00Z"
}
```

---

### 1.5 Logout

**Endpoint:** `POST /auth/logout`

**Headers:**
```
Authorization: Bearer {access_token}
```

**Response (200):**
```json
{
  "status": "ok",
  "message": "Session revoked"
}
```

---

## 2. AD SERVICE

Base URL: `https://api.wifiads.local/ads`

### 2.1 Get Ad Recommendations (For Router)

**Endpoint:** `POST /ads/recommendations`

**Headers:**
```
Authorization: Bearer {router_auth_token}
X-Router-ID: {router_id}
```

**Request:**
```json
{
  "router_id": "uuid",
  "user_location": {
    "lat": -33.9249,
    "lon": 18.4241,
    "accuracy_m": 50
  },
  "user_history": {
    "last_ad_viewed_at": "2025-04-09T14:30:00Z",
    "last_ad_id": "uuid",
    "watch_duration_seconds": 45
  },
  "device_info": {
    "device_id": "uuid",
    "os": "iOS" | "Android",
    "app_version": "1.2.3"
  }
}
```

**Response (200):**
```json
{
  "status": "ok",
  "ads": [
    {
      "ad_id": "uuid",
      "campaign_id": "uuid",
      "advertiser_id": "uuid",
      "title": "Download FreshWater App",
      "media_url": "https://s3.wifiads.local/ads/uuid.mp4",
      "duration_seconds": 45,
      "media_type": "video" | "image",
      "cta_text": "Download",
      "cta_url": "https://play.google.com/store/apps/details?id=com.freshwater",
      "fallback": false,
      "priority": 1
    }
  ],
  "reason": "geo_targeted" | "history_match" | "high_completion_rate" | "fallback"
}
```

**Fallback (Offline Cache):**
If router offline, return pre-cached ad from last sync:
```json
{
  "status": "ok",
  "ads": [
    {
      "ad_id": "uuid",
      "media_cached": true,
      "cache_age_hours": 2
    }
  ]
}
```

---

### 2.2 Record Ad View

**Endpoint:** `POST /ads/views`

**Headers:**
```
Authorization: Bearer {access_token}
X-Router-ID: {router_id}
X-Idempotency-Key: {uuid}
```

**Request:**
```json
{
  "ad_id": "uuid",
  "user_id": "uuid",
  "duration_watched_seconds": 45,
  "completed": true,
  "location": {
    "lat": -33.9249,
    "lon": 18.4241
  },
  "engagement_data": {
    "paused_count": 0,
    "resume_count": 0,
    "fullscreen_entered": true
  },
  "timestamp": "2025-04-09T14:32:00Z"
}
```

**Response (201):**
```json
{
  "status": "ok",
  "view_id": "uuid",
  "data_unlocked_mb": 50,
  "data_balance_mb": 150,
  "next_reset_at": "2025-04-10T14:32:00Z"
}
```

**Errors:**
- `400`: Invalid ad_id or user_id
- `409`: Duplicate (Idempotency-Key already processed)

---

### 2.3 List Campaigns (Advertiser)

**Endpoint:** `GET /ads/campaigns?status=active&page=1&limit=20`

**Headers:**
```
Authorization: Bearer {advertiser_token}
```

**Response (200):**
```json
{
  "status": "ok",
  "campaigns": [
    {
      "id": "uuid",
      "name": "Spring Sale 2025",
      "status": "active" | "paused" | "ended",
      "start_date": "2025-04-01",
      "end_date": "2025-04-30",
      "budget_zar": 50000,
      "spent_zar": 15234.50,
      "impressions": 45000,
      "completions": 32000,
      "completion_rate": 0.71,
      "cpm": 337.50,
      "created_at": "2025-03-15T10:00:00Z"
    }
  ],
  "pagination": {
    "total": 12,
    "page": 1,
    "limit": 20
  }
}
```

---

### 2.4 Create Campaign (Advertiser)

**Endpoint:** `POST /ads/campaigns`

**Headers:**
```
Authorization: Bearer {advertiser_token}
```

**Request:**
```json
{
  "name": "Summer Sale",
  "start_date": "2025-06-01",
  "end_date": "2025-08-31",
  "budget_zar": 100000,
  "targeting": {
    "geo_zones": ["CBD", "Bellville", "Wynberg"],
    "routes": ["route_uuid_1", "route_uuid_2"],
    "age_min": 18,
    "age_max": 65,
    "time_slots": ["07:00-09:00", "16:00-19:00"]
  },
  "ads": [
    {
      "title": "Download Our App",
      "media_file": "summer_sale.mp4",
      "duration_seconds": 30,
      "cta_text": "Shop Now",
      "cta_url": "https://mystore.com"
    }
  ]
}
```

**Response (201):**
```json
{
  "status": "ok",
  "campaign_id": "uuid",
  "ads_created": 1,
  "message": "Campaign created. Awaiting advertiser verification."
}
```

---

### 2.5 Campaign Analytics

**Endpoint:** `GET /ads/campaigns/{campaign_id}/analytics?granularity=daily&from=2025-04-01&to=2025-04-09`

**Response (200):**
```json
{
  "status": "ok",
  "campaign_id": "uuid",
  "analytics": {
    "by_day": [
      {
        "date": "2025-04-01",
        "impressions": 5000,
        "completions": 3500,
        "completion_rate": 0.70,
        "spend_zar": 1687.50,
        "cost_per_completion": 0.48
      }
    ],
    "by_route": [
      {
        "route_id": "uuid",
        "route_name": "Bellville-CBD",
        "impressions": 12000,
        "completions": 8400,
        "completion_rate": 0.70,
        "spend_zar": 4050.00
      }
    ],
    "by_time_slot": [
      {
        "hour": 7,
        "impressions": 1000,
        "completions": 750,
        "completion_rate": 0.75
      }
    ]
  }
}
```

---

## 3. GEO SERVICE

Base URL: `https://api.wifiads.local/geo`

### 3.1 Get Nearby Routers

**Endpoint:** `GET /geo/nearby?lat=-33.93&lon=18.42&radius_m=2000&limit=10`

**Headers:**
```
Authorization: Bearer {access_token}
```

**Response (200):**
```json
{
  "status": "ok",
  "commuter_location": {
    "lat": -33.93,
    "lon": 18.42
  },
  "routers": [
    {
      "router_id": "uuid",
      "name": "Taxi Line A - Bellville",
      "distance_m": 450,
      "bearing_degrees": 45,
      "current_users": 12,
      "route_id": "uuid",
      "route_name": "Bellville → Cape Town CBD",
      "speed_kmh": 40,
      "last_update": "2025-04-09T14:35:22Z"
    }
  ]
}
```

---

### 3.2 Get Route Details

**Endpoint:** `GET /geo/routes/{route_id}`

**Response (200):**
```json
{
  "status": "ok",
  "route": {
    "id": "uuid",
    "name": "Bellville → Cape Town CBD",
    "distance_km": 25,
    "estimated_duration_minutes": 35,
    "start_point": {"lat": -33.865, "lon": 18.636},
    "end_point": {"lat": -33.925, "lon": 18.424},
    "waypoints": [
      {"lat": -33.865, "lon": 18.636},
      {"lat": -33.875, "lon": 18.620},
      ...
    ],
    "popularity": 9.2,
    "average_user_count": 18,
    "active_routers": 5
  }
}
```

---

### 3.3 Get Heatmap

**Endpoint:** `GET /geo/routes/{route_id}/heatmap?granularity=hourly`

**Response (200):**
```json
{
  "status": "ok",
  "route_id": "uuid",
  "heatmap": [
    {
      "hour": 7,
      "zones": [
        {
          "geohash": "s6geu2",
          "traffic_density": 85,
          "avg_users": 45
        }
      ]
    }
  ]
}
```

---

### 3.4 WebSocket: Real-Time Location Updates

**Endpoint:** `wss://api.wifiads.local/geo/ws`

**Connection Message:**
```json
{
  "action": "subscribe",
  "routes": ["route_uuid_1", "route_uuid_2"],
  "token": "jwt_access_token"
}
```

**Update Message (pushed from server):**
```json
{
  "type": "router_moved",
  "data": {
    "router_id": "uuid",
    "route_id": "uuid",
    "lat": -33.925,
    "lon": 18.424,
    "speed_kmh": 35,
    "users": 15,
    "timestamp": "2025-04-09T14:35:22Z"
  }
}
```

---

## 4. DEVICE SERVICE

Base URL: `https://api.wifiads.local/device`

### 4.1 Router Heartbeat

**Endpoint:** `POST /device/heartbeat`

**Headers:**
```
X-Router-Auth: {router_auth_token}
X-Router-ID: {router_id}
```

**Request:**
```json
{
  "router_id": "uuid",
  "firmware_version": "1.2.3",
  "uptime_hours": 720,
  "battery_percent": 85,
  "ram_free_mb": 256,
  "storage_free_gb": 120,
  "connectivity": {
    "carrier": "Vodacom",
    "signal_rssi": -95,
    "signal_bars": 2,
    "network_type": "4G"
  },
  "ad_cache": {
    "total_ads": 42,
    "cache_used_gb": 85,
    "cache_updated_at": "2025-04-09T10:00:00Z"
  },
  "gps": {
    "last_fix": "2025-04-09T14:35:00Z",
    "fix_quality": "3D",
    "satellites": 12
  },
  "events_queued": {
    "ad_views": 342,
    "gps_points": 1250,
    "diagnostics": 5
  }
}
```

**Response (200):**
```json
{
  "status": "ok",
  "heartbeat_id": "uuid",
  "next_heartbeat_interval": 300,
  "sync_required": true,
  "firmware_update_available": false
}
```

---

### 4.2 Check Firmware Update

**Endpoint:** `GET /device/firmware/check`

**Headers:**
```
X-Router-ID: {router_id}
```

**Response (200) - No Update:**
```json
{
  "status": "ok",
  "update_available": false,
  "current_version": "1.2.3"
}
```

**Response (200) - Update Available:**
```json
{
  "status": "ok",
  "update_available": true,
  "current_version": "1.2.3",
  "new_version": "1.3.0",
  "changelog": "- Fixed GPS drift bug\n- Improved WiFi stability\n- Added offline ad cache expansion",
  "download_url": "https://s3.wifiads.local/firmware/v1.3.0.tar.gz",
  "file_size_mb": 145,
  "checksum_sha256": "abc123...",
  "gpg_signature": "-----BEGIN PGP SIGNATURE-----\n...",
  "mandatory": false,
  "deadline_days": 30
}
```

---

### 4.3 Get Remote Config

**Endpoint:** `GET /device/config`

**Headers:**
```
X-Router-ID: {router_id}
```

**Response (200):**
```json
{
  "status": "ok",
  "config": {
    "ad_cache_size_gb": 200,
    "gps_poll_interval_seconds": 5,
    "sync_interval_minutes": 60,
    "sync_batch_size": 10000,
    "offline_mode_ttl_hours": 24,
    "network_fallback": ["Vodacom", "MTN", "Cell C"],
    "upload_preferred_time": "23:00-05:00",
    "max_concurrent_downloads": 3
  }
}
```

---

### 4.4 List Routers (Admin)

**Endpoint:** `GET /device/routers?status=online&page=1&limit=50`

**Headers:**
```
Authorization: Bearer {admin_token}
```

**Response (200):**
```json
{
  "status": "ok",
  "routers": [
    {
      "id": "uuid",
      "mac_address": "00:1A:2B:3C:4D:5E",
      "name": "Bellville Taxi Line A",
      "advertiser_id": "uuid",
      "firmware_version": "1.2.3",
      "status": "online",
      "last_heartbeat": "2025-04-09T14:35:00Z",
      "uptime_percent": 99.8,
      "active_users": 12,
      "events_synced_today": 1250,
      "installed_date": "2025-03-01"
    }
  ],
  "pagination": {
    "total": 1000,
    "page": 1,
    "limit": 50
  }
}
```

---

## 5. SYNC SERVICE

Base URL: `https://api.wifiads.local/sync`

### 5.1 Upload Events (Router → Backend)

**Endpoint:** `POST /sync/upload`

**Headers:**
```
X-Router-Auth: {router_auth_token}
X-Router-ID: {router_id}
Content-Encoding: gzip
```

**Request:**
```json
{
  "router_id": "uuid",
  "timestamp": "2025-04-09T14:35:00Z",
  "events": [
    {
      "event_id": "uuid",
      "type": "ad_viewed",
      "ad_id": "uuid",
      "user_id_hash": "hash(phone_number)",
      "duration_watched_seconds": 45,
      "completed": true,
      "location": {
        "lat": -33.925,
        "lon": 18.424,
        "accuracy_m": 20
      },
      "timestamp": "2025-04-09T14:30:00Z"
    },
    {
      "event_id": "uuid",
      "type": "user_session",
      "session_id": "uuid",
      "user_id_hash": "hash(...)",
      "connected_at": "2025-04-09T14:00:00Z",
      "disconnected_at": "2025-04-09T14:30:00Z",
      "data_used_mb": 150,
      "session_quality": "good"
    }
  ],
  "gps_tracks": [
    {
      "lat": -33.920,
      "lon": 18.420,
      "speed_kmh": 40,
      "heading_degrees": 180,
      "timestamp": "2025-04-09T14:30:00Z"
    }
  ],
  "diagnostics": {
    "battery_percent": 85,
    "storage_free_gb": 120,
    "ram_free_mb": 256,
    "uptime_hours": 240,
    "network_quality": "good"
  }
}
```

**Response (200):**
```json
{
  "status": "ok",
  "batch_id": "uuid",
  "events_synced": 342,
  "gps_points_synced": 1250,
  "conflicts": 0,
  "duplicates": 0,
  "message": "All events processed successfully"
}
```

**Response (207) - Partial Success:**
```json
{
  "status": "partial",
  "batch_id": "uuid",
  "events_synced": 340,
  "events_failed": 2,
  "errors": [
    {
      "event_id": "uuid",
      "error": "invalid_ad_id",
      "message": "Ad not found in system"
    }
  ]
}
```

---

### 5.2 Pull Sync (Backend → Router)

**Endpoint:** `GET /sync/pull?last_sync_timestamp=2025-04-09T10:00:00Z`

**Headers:**
```
X-Router-Auth: {router_auth_token}
X-Router-ID: {router_id}
```

**Response (200):**
```json
{
  "status": "ok",
  "last_sync": "2025-04-09T10:00:00Z",
  "current_timestamp": "2025-04-09T14:35:00Z",
  "ads_to_cache": [
    {
      "ad_id": "uuid",
      "campaign_id": "uuid",
      "title": "Download FreshWater",
      "download_url": "https://s3.wifiads.local/ads/uuid.mp4",
      "file_size_mb": 2.5,
      "checksum_sha256": "abc123...",
      "priority": 1,
      "expires_at": "2025-04-16T14:35:00Z"
    }
  ],
  "config_updates": {
    "ad_cache_size_gb": 200,
    "gps_poll_interval_seconds": 5,
    "sync_batch_size": 15000
  },
  "campaigns_active": [
    {
      "campaign_id": "uuid",
      "advertiser_id": "uuid",
      "geo_zones": ["CBD", "Bellville"],
      "time_slots": ["07:00-09:00", "16:00-19:00"]
    }
  ]
}
```

---

## 6. ANALYTICS SERVICE

Base URL: `https://api.wifiads.local/analytics`

### 6.1 Get Dashboard Metrics

**Endpoint:** `GET /analytics/dashboard?from=2025-04-01&to=2025-04-09&granularity=daily`

**Headers:**
```
Authorization: Bearer {admin_token}
```

**Response (200):**
```json
{
  "status": "ok",
  "from": "2025-04-01",
  "to": "2025-04-09",
  "summary": {
    "total_users": 45000,
    "unique_commuters": 32000,
    "total_ads_served": 128000,
    "total_completions": 96000,
    "overall_completion_rate": 0.75,
    "total_revenue_zar": 64500,
    "total_data_served_gb": 4800
  },
  "by_day": [
    {
      "date": "2025-04-01",
      "users": 5000,
      "ads_served": 15000,
      "completions": 11250,
      "completion_rate": 0.75,
      "revenue_zar": 7500
    }
  ],
  "top_ads": [
    {
      "ad_id": "uuid",
      "campaign_id": "uuid",
      "title": "Fresh Water App",
      "impressions": 45000,
      "completions": 34000,
      "completion_rate": 0.76,
      "cpm": 143.33
    }
  ],
  "top_routes": [
    {
      "route_id": "uuid",
      "route_name": "Bellville-CBD",
      "users": 12000,
      "revenue_zar": 16000
    }
  ]
}
```

---

### 6.2 Advertiser Analytics

**Endpoint:** `GET /analytics/advertiser/{advertiser_id}?from=2025-04-01&to=2025-04-09`

**Headers:**
```
Authorization: Bearer {advertiser_token}
```

**Response (200):**
```json
{
  "status": "ok",
  "advertiser_id": "uuid",
  "metrics": {
    "total_campaigns": 5,
    "active_campaigns": 2,
    "total_spend_zar": 25000,
    "remaining_budget_zar": 75000,
    "total_impressions": 50000,
    "total_completions": 37500,
    "overall_completion_rate": 0.75,
    "cpm": 500.00,
    "roi": 2.5
  },
  "campaigns": [
    {
      "campaign_id": "uuid",
      "name": "Spring Sale",
      "spend_zar": 15000,
      "impressions": 30000,
      "completions": 22500,
      "completion_rate": 0.75,
      "cpm": 500.00
    }
  ]
}
```

---

## 7. ERROR CODES & HANDLING

### Standard Error Response

```json
{
  "error": "error_code",
  "message": "Human-readable error message",
  "request_id": "uuid",
  "timestamp": "2025-04-09T14:35:00Z"
}
```

### Common Error Codes

| Code | HTTP | Meaning | Action |
|------|------|---------|--------|
| `invalid_request` | 400 | Malformed request | Fix request payload |
| `unauthorized` | 401 | Missing/invalid auth | Refresh token or re-login |
| `forbidden` | 403 | No permission | Request different resource |
| `not_found` | 404 | Resource doesn't exist | Verify resource ID |
| `conflict` | 409 | Duplicate (idempotency) | Safe to retry |
| `rate_limited` | 429 | Too many requests | Backoff exponentially |
| `service_error` | 500 | Backend error | Retry with backoff |
| `service_unavailable` | 503 | Service down | Retry later |

---

## 8. AUTHENTICATION

### JWT Token Claims

```json
{
  "iss": "https://api.wifiads.local",
  "sub": "user_id_uuid",
  "aud": "wifiads-mobile",
  "iat": 1649540000,
  "exp": 1649626400,
  "scopes": [
    "read:balance",
    "write:watch_ads",
    "read:history"
  ],
  "user_type": "commuter" | "advertiser" | "admin"
}
```

### Router Authentication

Routers use a symmetric key (HMAC-SHA256) issued by admin:
```
Authorization: Bearer {router_auth_token}
X-Router-ID: {router_id}
X-Request-Signature: HMAC-SHA256({secret_key}, {request_body})
```

---

## 9. RATE LIMITING

### Headers

```
X-RateLimit-Limit: 100
X-RateLimit-Remaining: 85
X-RateLimit-Reset: 1649626400
```

### Limits by Tier

**Commuter (mobile app):**
- 100 requests/minute per device_id
- 10 ad views/hour per device_id

**Advertiser (dashboard):**
- 1000 requests/minute per api_key
- Burst: 100 requests (token bucket algorithm)

**Router:**
- Unlimited uploads (trusted)
- 10 heartbeats/hour
- 1 sync pull/6 hours

---

## 10. PAGINATION

Query string parameters:
```
?page=1&limit=20&sort=created_at:desc&filter[status]=active
```

Response:
```json
{
  "data": [...],
  "pagination": {
    "total": 1000,
    "page": 1,
    "limit": 20,
    "pages": 50,
    "has_next": true,
    "has_prev": false
  }
}
```

---

## 11. WEBHOOK EVENTS

Admin can subscribe to webhooks:

**Endpoint:** `POST /webhooks/subscribe`

**Event Types:**
- `campaign.created`
- `campaign.completed`
- `payment.received`
- `router.offline` (> 2h)
- `error.rate_spike` (> 5%)

**Webhook Payload:**
```json
{
  "event_id": "uuid",
  "type": "campaign.completed",
  "timestamp": "2025-04-09T14:35:00Z",
  "data": {
    "campaign_id": "uuid",
    "final_impressions": 100000,
    "final_revenue_zar": 50000
  },
  "signature": "sha256=abc123..."
}
```

---

## 12. IDEMPOTENCY

For critical operations, include idempotency key:
```
X-Idempotency-Key: {uuid}
```

Backend returns:
```json
{
  "status": "ok",
  "idempotency_key": "uuid",
  "idempotent": true,
  "cached": true,
  "data": {...}
}
```

---

## 13. VERSIONING

API versioning via Accept header:
```
Accept: application/vnd.wifiads.v1+json
```

Or URL path:
```
/api/v1/ads/campaigns
/api/v2/ads/campaigns  (future breaking changes)
```

---

## IMPLEMENTATION NOTES

1. **All timestamps in ISO 8601 UTC** (e.g., 2025-04-09T14:35:00Z)
2. **All IDs are UUIDs v4** (not sequential integers)
3. **All monetary amounts in cents (ZAR)** to avoid floating-point precision issues
4. **Null values omitted** from JSON responses (not included in output)
5. **Case sensitivity:** field names are snake_case, enum values lowercase
6. **Compression:** gzip on payloads > 1KB recommended
7. **Retry strategy:** exponential backoff with jitter (1s, 2s, 4s, 8s, max 60s)
8. **Request timeout:** 30 seconds for normal endpoints, 60s for batch uploads
