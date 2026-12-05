# Microservices Architecture & Specifications
## WiFi + Ads Platform - Backend Engineering Guide

**Tech Stack:** Java Spring Boot, PostgreSQL, Redis, Kafka, Docker, Kubernetes

---

## SERVICE 1: AUTHENTICATION SERVICE

### 1.1 Responsibilities

- User identity management (commuters, advertisers, admins)
- JWT token generation and validation
- OTP (SMS) authentication flow
- API key management for advertisers
- Session management and revocation
- OAuth2 integration for third-party auth
- Rate limiting per device/API key

### 1.2 REST API Endpoints

```
POST   /api/v1/auth/otp/request          Request OTP for phone number
POST   /api/v1/auth/otp/verify           Verify OTP, return JWT + refresh token
POST   /api/v1/auth/refresh              Refresh expired access token
POST   /api/v1/auth/validate             Validate JWT token
POST   /api/v1/auth/logout               Revoke session
POST   /api/v1/auth/password/reset       Reset password (email)
POST   /api/v1/auth/apikeys/generate     Generate API key for advertiser
POST   /api/v1/auth/apikeys/rotate       Rotate API key (for security)
DELETE /api/v1/auth/apikeys/{keyId}      Revoke API key
GET    /api/v1/auth/sessions             List active sessions (user)
DELETE /api/v1/auth/sessions/{sessionId} Logout other device
```

### 1.3 REST Endpoint Details

**Request OTP**
```
POST /api/v1/auth/otp/request

Request:
{
  "phone": "+27821234567",
  "user_type": "commuter|advertiser|admin",
  "device_id": "uuid",
  "device_info": {
    "os": "iOS|Android|Web",
    "app_version": "1.2.3",
    "device_model": "iPhone 12"
  }
}

Response (200):
{
  "status": "ok",
  "otp_request_id": "uuid",
  "expires_in_seconds": 600,
  "delivery_method": "sms",
  "message": "OTP sent to +27821234567"
}

Error (429):
{
  "error": "rate_limited",
  "message": "Too many OTP requests. Try again in 5 minutes.",
  "retry_after_seconds": 300
}
```

**Verify OTP**
```
POST /api/v1/auth/otp/verify

Request:
{
  "otp_request_id": "uuid",
  "otp_code": "123456",
  "device_id": "uuid"
}

Response (200):
{
  "status": "ok",
  "access_token": "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9...",
  "refresh_token": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...",
  "expires_in": 86400,
  "token_type": "Bearer",
  "user": {
    "id": "uuid",
    "phone_last_4": "4567",
    "user_type": "commuter",
    "email": null,
    "created_at": "2025-04-10T10:00:00Z"
  }
}

Error (401):
{
  "error": "invalid_otp",
  "message": "Incorrect OTP code",
  "attempts_remaining": 2
}
```

**Refresh Token**
```
POST /api/v1/auth/refresh

Headers:
Authorization: Bearer {refresh_token}

Response (200):
{
  "access_token": "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9...",
  "expires_in": 86400,
  "token_type": "Bearer"
}
```

**Validate Token**
```
POST /api/v1/auth/validate

Headers:
Authorization: Bearer {access_token}

Response (200):
{
  "status": "valid",
  "user_id": "uuid",
  "user_type": "commuter|advertiser|admin",
  "scopes": ["read:balance", "write:watch_ads"],
  "expires_at": 1649626400
}

Response (401):
{
  "error": "token_expired",
  "message": "Token expired at 2025-04-10T18:00:00Z"
}
```

**Generate API Key (for Advertiser)**
```
POST /api/v1/auth/apikeys/generate

Headers:
Authorization: Bearer {advertiser_jwt}

Request:
{
  "name": "Mobile App Integration",
  "expires_in_days": 365,
  "scopes": ["read:campaigns", "write:campaigns", "read:analytics"]
}

Response (201):
{
  "api_key": "<your-api-key>",
  "secret_key": "sk_secret_xxxxxxxxxxxxxxxx",  // Only shown once!
  "created_at": "2025-04-10T10:00:00Z",
  "expires_at": "2026-04-10T10:00:00Z",
  "scopes": ["read:campaigns", "write:campaigns", "read:analytics"]
}
```

### 1.4 Database Schema

```sql
-- Users table
CREATE TABLE users (
  id UUID PRIMARY KEY,
  phone_hash VARCHAR(255) UNIQUE NOT NULL,  -- bcrypt hash
  phone_last_4 VARCHAR(4),                   -- For display
  email VARCHAR(255) UNIQUE,
  user_type ENUM('commuter', 'advertiser', 'admin') NOT NULL,
  status ENUM('active', 'inactive', 'suspended') DEFAULT 'active',
  verified_at TIMESTAMP,
  last_login_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted_at TIMESTAMP
);

CREATE INDEX idx_users_phone_hash ON users(phone_hash);
CREATE INDEX idx_users_user_type ON users(user_type);

-- OTP sessions
CREATE TABLE otp_sessions (
  id UUID PRIMARY KEY,
  phone_hash VARCHAR(255) NOT NULL,
  otp_code VARCHAR(6) NOT NULL,  -- bcrypt hashed
  otp_code_attempts INT DEFAULT 0,
  device_id VARCHAR(255),
  user_type ENUM('commuter', 'advertiser', 'admin'),
  status ENUM('pending', 'verified', 'expired') DEFAULT 'pending',
  expires_at TIMESTAMP NOT NULL,
  verified_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (phone_hash) REFERENCES users(phone_hash)
);

CREATE INDEX idx_otp_sessions_phone ON otp_sessions(phone_hash);
CREATE INDEX idx_otp_sessions_status_expires ON otp_sessions(status, expires_at);

-- JWT Sessions
CREATE TABLE jwt_sessions (
  id UUID PRIMARY KEY,
  user_id UUID NOT NULL,
  device_id VARCHAR(255),
  access_token_hash VARCHAR(255) UNIQUE,
  refresh_token_hash VARCHAR(255) UNIQUE,
  ip_address INET,
  user_agent TEXT,
  expires_at TIMESTAMP NOT NULL,
  revoked_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
);

CREATE INDEX idx_jwt_sessions_user_id ON jwt_sessions(user_id);
CREATE INDEX idx_jwt_sessions_expires ON jwt_sessions(expires_at);

-- API Keys (for advertisers)
CREATE TABLE api_keys (
  id UUID PRIMARY KEY,
  advertiser_id UUID NOT NULL,
  key_hash VARCHAR(255) UNIQUE NOT NULL,  -- bcrypt hash of actual key
  secret_hash VARCHAR(255) NOT NULL,
  name VARCHAR(255),
  scopes TEXT[],  -- Array of scopes
  last_used_at TIMESTAMP,
  expires_at TIMESTAMP,
  revoked_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (advertiser_id) REFERENCES users(id) ON DELETE CASCADE
);

CREATE INDEX idx_api_keys_advertiser_id ON api_keys(advertiser_id);
CREATE INDEX idx_api_keys_revoked ON api_keys(revoked_at);

-- Rate limit buckets (can use Redis, but here for consistency)
CREATE TABLE rate_limits (
  id UUID PRIMARY KEY,
  entity_type ENUM('device_id', 'api_key', 'user_id'),
  entity_id VARCHAR(255),
  endpoint VARCHAR(255),
  request_count INT DEFAULT 0,
  reset_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (entity_type, entity_id, endpoint, reset_at)
);

-- Audit log
CREATE TABLE auth_audit_log (
  id UUID PRIMARY KEY,
  user_id UUID,
  action VARCHAR(50),  -- 'login', 'logout', 'otp_requested', 'apikey_created'
  status VARCHAR(20),  -- 'success', 'failure'
  ip_address INET,
  user_agent TEXT,
  details JSONB,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (user_id) REFERENCES users(id)
);

CREATE INDEX idx_auth_audit_log_user_id ON auth_audit_log(user_id);
CREATE INDEX idx_auth_audit_log_created_at ON auth_audit_log(created_at);
```

### 1.5 Spring Boot Implementation

**Key Classes:**

```java
// AuthService.java
@Service
public class AuthService {
  @Autowired private UserRepository userRepository;
  @Autowired private OtpSessionRepository otpSessionRepository;
  @Autowired private JwtTokenProvider tokenProvider;
  @Autowired private SmsService smsService;
  @Autowired private RedisTemplate<String, String> redisTemplate;

  // Request OTP
  public OtpResponseDto requestOtp(OtpRequestDto request) {
    String phoneHash = BCrypt.hashpw(request.getPhone(), BCrypt.gensalt());
    
    // Check rate limit
    String rateLimitKey = "otp_request:" + phoneHash;
    Integer attempts = (Integer) redisTemplate.opsForValue().get(rateLimitKey);
    if (attempts != null && attempts >= 3) {
      throw new RateLimitExceededException("Too many OTP requests");
    }
    
    // Generate 6-digit OTP
    String otpCode = generateOtp();
    String otpHash = BCrypt.hashpw(otpCode, BCrypt.gensalt());
    
    // Save OTP session
    OtpSession session = OtpSession.builder()
      .id(UUID.randomUUID())
      .phoneHash(phoneHash)
      .otpCode(otpHash)
      .deviceId(request.getDeviceId())
      .userType(request.getUserType())
      .status(OtpStatus.PENDING)
      .expiresAt(Instant.now().plus(10, ChronoUnit.MINUTES))
      .build();
    
    otpSessionRepository.save(session);
    
    // Send SMS
    smsService.sendOtp(request.getPhone(), otpCode);
    
    // Track rate limit
    redisTemplate.opsForValue().set(rateLimitKey, (attempts != null ? attempts + 1 : 1), 
      Duration.ofHours(1));
    
    return OtpResponseDto.builder()
      .status("ok")
      .otpRequestId(session.getId().toString())
      .expiresInSeconds(600)
      .build();
  }

  // Verify OTP
  public AuthTokenDto verifyOtp(OtpVerifyDto request) {
    OtpSession session = otpSessionRepository.findById(UUID.fromString(request.getOtpRequestId()))
      .orElseThrow(() -> new InvalidOtpException("OTP request not found"));
    
    // Check expiration
    if (session.getExpiresAt().isBefore(Instant.now())) {
      throw new InvalidOtpException("OTP expired");
    }
    
    // Verify OTP code
    if (!BCrypt.checkpw(request.getOtpCode(), session.getOtpCode())) {
      session.incrementAttempts();
      otpSessionRepository.save(session);
      if (session.getOtpCodeAttempts() >= 3) {
        session.setStatus(OtpStatus.EXPIRED);
        otpSessionRepository.save(session);
      }
      throw new InvalidOtpException("Incorrect OTP");
    }
    
    // Mark as verified
    session.setStatus(OtpStatus.VERIFIED);
    session.setVerifiedAt(Instant.now());
    otpSessionRepository.save(session);
    
    // Get or create user
    User user = userRepository.findByPhoneHash(session.getPhoneHash())
      .orElseGet(() -> {
        User newUser = User.builder()
          .id(UUID.randomUUID())
          .phoneHash(session.getPhoneHash())
          .userType(session.getUserType())
          .status(UserStatus.ACTIVE)
          .verifiedAt(Instant.now())
          .createdAt(Instant.now())
          .build();
        return userRepository.save(newUser);
      });
    
    // Generate JWT tokens
    String accessToken = tokenProvider.generateAccessToken(user, request.getDeviceId());
    String refreshToken = tokenProvider.generateRefreshToken(user);
    
    // Create session
    JwtSession jwtSession = JwtSession.builder()
      .id(UUID.randomUUID())
      .userId(user.getId())
      .deviceId(request.getDeviceId())
      .accessTokenHash(hashToken(accessToken))
      .refreshTokenHash(hashToken(refreshToken))
      .expiresAt(Instant.now().plus(24, ChronoUnit.HOURS))
      .build();
    
    jwtSessionRepository.save(jwtSession);
    
    // Log audit
    auditLogger.log(user.getId(), "login", "success", request.getDeviceId());
    
    return AuthTokenDto.builder()
      .accessToken(accessToken)
      .refreshToken(refreshToken)
      .expiresIn(86400)
      .tokenType("Bearer")
      .user(UserDto.from(user))
      .build();
  }

  private String generateOtp() {
    return String.format("%06d", new Random().nextInt(999999));
  }

  private String hashToken(String token) {
    return BCrypt.hashpw(token, BCrypt.gensalt());
  }
}

// JwtTokenProvider.java
@Component
public class JwtTokenProvider {
  @Value("${jwt.secret.private-key}")
  private String privateKey;
  
  @Value("${jwt.secret.public-key}")
  private String publicKey;

  public String generateAccessToken(User user, String deviceId) {
    Instant now = Instant.now();
    Instant expiresAt = now.plus(24, ChronoUnit.HOURS);
    
    return Jwts.builder()
      .subject(user.getId().toString())
      .claim("user_type", user.getUserType().toString())
      .claim("phone_last_4", user.getPhoneLast4())
      .claim("device_id", deviceId)
      .claim("scopes", getScopes(user.getUserType()))
      .issuedAt(Date.from(now))
      .expiration(Date.from(expiresAt))
      .signWith(getPrivateKey(), SignatureAlgorithm.RS256)
      .compact();
  }

  public String generateRefreshToken(User user) {
    Instant now = Instant.now();
    Instant expiresAt = now.plus(30, ChronoUnit.DAYS);
    
    return Jwts.builder()
      .subject(user.getId().toString())
      .claim("token_type", "refresh")
      .issuedAt(Date.from(now))
      .expiration(Date.from(expiresAt))
      .signWith(getPrivateKey(), SignatureAlgorithm.RS256)
      .compact();
  }

  public Claims validateToken(String token) {
    try {
      return Jwts.parserBuilder()
        .setSigningKey(getPublicKey())
        .build()
        .parseClaimsJws(token)
        .getBody();
    } catch (ExpiredJwtException e) {
      throw new TokenExpiredException("Token expired");
    } catch (JwtException e) {
      throw new InvalidTokenException("Invalid token");
    }
  }

  private PrivateKey getPrivateKey() {
    // Load from PEM file
    // Implementation: KeyFactory.getInstance("RSA").generatePrivate(...)
  }

  private PublicKey getPublicKey() {
    // Load from PEM file
  }

  private List<String> getScopes(UserType userType) {
    return switch(userType) {
      case COMMUTER -> List.of("read:balance", "write:watch_ads", "read:history");
      case ADVERTISER -> List.of("read:campaigns", "write:campaigns", "read:analytics");
      case ADMIN -> List.of("*");
    };
  }
}

// AuthController.java
@RestController
@RequestMapping("/api/v1/auth")
@Validated
public class AuthController {
  @Autowired private AuthService authService;

  @PostMapping("/otp/request")
  public ResponseEntity<OtpResponseDto> requestOtp(
    @Valid @RequestBody OtpRequestDto request) {
    return ResponseEntity.ok(authService.requestOtp(request));
  }

  @PostMapping("/otp/verify")
  public ResponseEntity<AuthTokenDto> verifyOtp(
    @Valid @RequestBody OtpVerifyDto request) {
    return ResponseEntity.ok(authService.verifyOtp(request));
  }

  @PostMapping("/refresh")
  public ResponseEntity<TokenRefreshDto> refresh(
    @RequestHeader("Authorization") String bearerToken) {
    String token = bearerToken.substring("Bearer ".length());
    return ResponseEntity.ok(authService.refreshToken(token));
  }
}
```

### 1.6 Scaling Considerations

- **Horizontal Scaling:** Stateless design, all state in DB/Redis
- **Database:** Partition by phone_hash for OTP sessions (sharding)
- **Cache:** Rate limits in Redis (10K requests/sec → 50ms latency)
- **Token Generation:** CPU-bound, scale to 5-10 replicas
- **Rate Limiting:** Use Redis with sliding window algorithm
- **Session Cleanup:** Batch job to delete expired tokens (cron every hour)

---

## SERVICE 2: AD DELIVERY SERVICE

### 2.1 Responsibilities

- Ad inventory management
- Campaign CRUD (Create, Read, Update, Delete)
- Ad selection algorithm (geo-targeted, history-aware)
- Impression tracking
- Completion tracking
- Bid management for advertisers
- Budget enforcement
- Ad quality scoring

### 2.2 REST API Endpoints

```
GET    /api/v1/ads/recommendations       Get best ads for router
POST   /api/v1/ads/views                 Record ad view
POST   /api/v1/ads/impressions           Record impression
GET    /api/v1/ads/{adId}                Get ad details
GET    /api/v1/ads                       List ads (public)

ADVERTISER ENDPOINTS:
POST   /api/v1/campaigns                 Create campaign
GET    /api/v1/campaigns                 List advertiser's campaigns
GET    /api/v1/campaigns/{campaignId}    Get campaign details
PUT    /api/v1/campaigns/{campaignId}    Update campaign
DELETE /api/v1/campaigns/{campaignId}    Delete campaign
POST   /api/v1/campaigns/{campaignId}/pause
POST   /api/v1/campaigns/{campaignId}/resume

AD INVENTORY:
POST   /api/v1/ads                       Upload new ad
GET    /api/v1/ads/{adId}/analytics     Get ad metrics
DELETE /api/v1/ads/{adId}                Archive ad
```

### 2.3 REST Endpoint Details

**Get Ad Recommendations (Router)**
```
GET /api/v1/ads/recommendations?router_id=uuid&limit=5

Headers:
X-Router-Auth: {router_auth_token}

Request:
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
    "watch_duration_seconds": 45,
    "completed": true
  },
  "device_info": {
    "device_id": "uuid",
    "os": "iOS",
    "app_version": "1.2.3"
  },
  "cache_state": {
    "cached_ad_ids": ["uuid1", "uuid2", "uuid3"],
    "cache_size_mb": 85
  }
}

Response (200):
{
  "status": "ok",
  "ads": [
    {
      "ad_id": "uuid",
      "campaign_id": "uuid",
      "advertiser_id": "uuid",
      "title": "FreshWater App",
      "description": "Download now and get 2GB free data",
      "duration_seconds": 45,
      "media_type": "video|image",
      "media_url": "https://s3.../ads/uuid.mp4",
      "media_size_bytes": 2500000,
      "media_checksum": "sha256:abc123...",
      "cta_text": "Download",
      "cta_url": "https://play.google.com/store/apps/details?id=com.freshwater",
      "completion_rate": 0.75,
      "quality_score": 8.5,
      "cached": true,
      "priority": 1
    },
    {
      "ad_id": "uuid2",
      ...
    }
  ],
  "selection_reason": "geo_targeted | history_match | high_completion_rate",
  "server_time": "2025-04-10T14:35:22Z"
}

Fallback (offline):
{
  "status": "ok",
  "ads": [
    {
      "ad_id": "uuid",
      "cached": true,
      "cache_age_hours": 2,
      "fallback": true
    }
  ]
}
```

**Record Ad View**
```
POST /api/v1/ads/views

Headers:
Authorization: Bearer {access_token}
X-Router-ID: {router_id}
X-Idempotency-Key: {uuid}

Request:
{
  "ad_id": "uuid",
  "router_id": "uuid",
  "user_id": "uuid",
  "duration_watched_seconds": 45,
  "completed": true,
  "completion_percentage": 100,
  "paused_count": 0,
  "resumed_count": 0,
  "muted": false,
  "fullscreen_entered": true,
  "location": {
    "lat": -33.9249,
    "lon": 18.4241,
    "accuracy_m": 20
  },
  "device_info": {
    "device_type": "mobile",
    "os": "iOS",
    "screen_width": 1170,
    "screen_height": 2532
  },
  "watched_at": "2025-04-10T14:32:00Z"
}

Response (201):
{
  "status": "ok",
  "view_id": "uuid",
  "data_unlocked_mb": 50,
  "data_balance_mb": 150,
  "next_reset_at": "2025-04-11T14:32:00Z",
  "advertiser_charged": true,
  "charge_amount_zar": 0.50
}
```

**Create Campaign (Advertiser)**
```
POST /api/v1/campaigns

Headers:
Authorization: Bearer {advertiser_token}

Request:
{
  "name": "Summer Sale 2025",
  "description": "Limited time offer",
  "start_date": "2025-06-01",
  "end_date": "2025-08-31",
  "budget_zar": 100000,
  "daily_budget_zar": 2000,
  "targeting": {
    "geo_zones": ["CBD", "Bellville", "Wynberg"],
    "route_ids": ["uuid1", "uuid2"],
    "age_min": 18,
    "age_max": 65,
    "time_slots": ["07:00-09:00", "16:00-19:00"],
    "excluded_keywords": ["competitors_name"]
  },
  "ads": [
    {
      "title": "Download Our App",
      "description": "Get exclusive deals",
      "media_file_key": "campaigns/uuid/ad1.mp4",
      "duration_seconds": 30,
      "cta_text": "Shop Now",
      "cta_url": "https://mystore.com"
    }
  ],
  "billing": {
    "cost_per_view_zar": 0.50,
    "cost_per_completion_zar": 0.75,
    "billing_model": "cpc|cpm"
  }
}

Response (201):
{
  "status": "ok",
  "campaign_id": "uuid",
  "ads_created": 1,
  "message": "Campaign created in draft status"
}
```

### 2.4 Database Schema

```sql
-- Campaigns
CREATE TABLE campaigns (
  id UUID PRIMARY KEY,
  advertiser_id UUID NOT NULL,
  name VARCHAR(255) NOT NULL,
  description TEXT,
  status ENUM('draft', 'active', 'paused', 'ended', 'archived') DEFAULT 'draft',
  start_date DATE NOT NULL,
  end_date DATE NOT NULL,
  budget_zar BIGINT NOT NULL,  -- In cents
  daily_budget_zar BIGINT,
  spent_zar BIGINT DEFAULT 0,
  impressions_count BIGINT DEFAULT 0,
  completions_count BIGINT DEFAULT 0,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  ended_at TIMESTAMP,
  FOREIGN KEY (advertiser_id) REFERENCES users(id) ON DELETE CASCADE
);

CREATE INDEX idx_campaigns_advertiser_id ON campaigns(advertiser_id);
CREATE INDEX idx_campaigns_status_date ON campaigns(status, start_date, end_date);
CREATE INDEX idx_campaigns_active ON campaigns(status, start_date) 
  WHERE status = 'active' AND start_date <= CURRENT_DATE;

-- Campaign targeting rules
CREATE TABLE campaign_targeting (
  id UUID PRIMARY KEY,
  campaign_id UUID NOT NULL,
  geo_zones TEXT[],  -- ARRAY of zone names
  route_ids UUID[],  -- ARRAY of route UUIDs
  age_min INT,
  age_max INT,
  time_slots TEXT[],  -- ARRAY of "HH:MM-HH:MM"
  weekdays INT[],     -- ARRAY of 0-6 (Mon-Sun)
  excluded_keywords TEXT[],
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (campaign_id) REFERENCES campaigns(id) ON DELETE CASCADE
);

-- Ads
CREATE TABLE ads (
  id UUID PRIMARY KEY,
  campaign_id UUID NOT NULL,
  advertiser_id UUID NOT NULL,
  title VARCHAR(255) NOT NULL,
  description TEXT,
  media_type ENUM('video', 'image') NOT NULL,
  media_url VARCHAR(2048),  -- S3 URL
  media_size_bytes BIGINT,
  media_duration_seconds INT,
  media_checksum VARCHAR(255),  -- SHA256
  cta_text VARCHAR(100),
  cta_url VARCHAR(2048),
  completion_rate FLOAT DEFAULT 0,
  quality_score FLOAT DEFAULT 0,
  impressions BIGINT DEFAULT 0,
  completions BIGINT DEFAULT 0,
  status ENUM('active', 'paused', 'archived') DEFAULT 'active',
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  archived_at TIMESTAMP,
  FOREIGN KEY (campaign_id) REFERENCES campaigns(id) ON DELETE CASCADE,
  FOREIGN KEY (advertiser_id) REFERENCES users(id)
);

CREATE INDEX idx_ads_campaign_id ON ads(campaign_id);
CREATE INDEX idx_ads_advertiser_id ON ads(advertiser_id);
CREATE INDEX idx_ads_status_completion ON ads(status, completion_rate DESC);

-- Ad views (event table - massive volume)
CREATE TABLE ad_views (
  id UUID PRIMARY KEY,
  ad_id UUID NOT NULL,
  campaign_id UUID NOT NULL,
  router_id UUID NOT NULL,
  user_id_hash VARCHAR(255),  -- bcrypt of user_id
  duration_watched_seconds INT,
  completed BOOLEAN DEFAULT FALSE,
  completion_percentage INT,
  location_lat FLOAT,
  location_lon FLOAT,
  location_geohash VARCHAR(20),  -- For geo-aggregation
  device_type VARCHAR(50),  -- mobile, tablet, desktop
  os VARCHAR(50),
  watched_at TIMESTAMP NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  synced_at TIMESTAMP  -- When synced from router
);

CREATE INDEX idx_ad_views_ad_id_watched ON ad_views(ad_id, watched_at DESC);
CREATE INDEX idx_ad_views_campaign_id_watched ON ad_views(campaign_id, watched_at DESC);
CREATE INDEX idx_ad_views_router_id ON ad_views(router_id);
CREATE INDEX idx_ad_views_watched_at ON ad_views(watched_at DESC);
CREATE INDEX idx_ad_views_geohash ON ad_views(location_geohash);

-- Partition ad_views by month
CREATE TABLE ad_views_2025_04 PARTITION OF ad_views
  FOR VALUES FROM ('2025-04-01') TO ('2025-05-01');

-- Advertiser budget tracking
CREATE TABLE advertiser_budget (
  id UUID PRIMARY KEY,
  campaign_id UUID NOT NULL,
  date DATE NOT NULL,
  impressions INT DEFAULT 0,
  completions INT DEFAULT 0,
  spent_zar BIGINT DEFAULT 0,  -- In cents
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (campaign_id, date),
  FOREIGN KEY (campaign_id) REFERENCES campaigns(id) ON DELETE CASCADE
);

CREATE INDEX idx_advertiser_budget_campaign_date ON advertiser_budget(campaign_id, date DESC);

-- Ad quality scoring (ML model output)
CREATE TABLE ad_quality_scores (
  id UUID PRIMARY KEY,
  ad_id UUID NOT NULL,
  score FLOAT,  -- 0-10
  factors JSONB,  -- {"completion_rate": 0.75, "engagement": 0.8, ...}
  calculated_at TIMESTAMP,
  FOREIGN KEY (ad_id) REFERENCES ads(id) ON DELETE CASCADE
);
```

### 2.5 Spring Boot Implementation

```java
// AdService.java
@Service
public class AdService {
  @Autowired private AdRepository adRepository;
  @Autowired private CampaignRepository campaignRepository;
  @Autowired private AdViewRepository adViewRepository;
  @Autowired private GeoService geoService;
  @Autowired private RedisTemplate<String, Object> redisTemplate;
  @Autowired private KafkaTemplate<String, AdViewEvent> kafkaTemplate;

  // Get ad recommendations
  public List<AdRecommendation> getRecommendations(
    String routerId, LocationDto location, AdHistoryDto history) {
    
    // 1. Find active campaigns for this router
    List<Campaign> campaigns = campaignRepository.findActiveCampaignsForRouter(routerId);
    
    // 2. Filter by geo-targeting
    List<Campaign> geoFiltered = campaigns.stream()
      .filter(c -> geoService.isLocationInTargetZone(location, c.getTargeting()))
      .collect(Collectors.toList());
    
    // 3. Score and rank ads
    List<AdScore> scoredAds = geoFiltered.stream()
      .flatMap(c -> c.getAds().stream())
      .map(ad -> scoreAd(ad, history, location))
      .sorted(Comparator.comparingDouble(AdScore::getScore).reversed())
      .limit(5)
      .collect(Collectors.toList());
    
    // 4. Check budget availability
    List<AdScore> budgetOk = scoredAds.stream()
      .filter(s -> !isCampaignBudgetExceeded(s.getAd().getCampaignId()))
      .collect(Collectors.toList());
    
    // 5. Cache recommendations
    String cacheKey = "ad_recs:" + routerId + ":" + location.hashCode();
    redisTemplate.opsForValue().set(cacheKey, budgetOk, Duration.ofMinutes(5));
    
    return budgetOk.stream()
      .map(this::toRecommendation)
      .collect(Collectors.toList());
  }

  private AdScore scoreAd(Ad ad, AdHistoryDto history, LocationDto location) {
    double score = 0.0;
    
    // Completion rate (higher = better)
    score += ad.getCompletionRate() * 0.4;
    
    // Advertiser spend (prioritize high-budget campaigns)
    Campaign campaign = ad.getCampaign();
    double remainingBudget = campaign.getBudgetZar() - campaign.getSpentZar();
    score += Math.min(remainingBudget / 10000.0, 1.0) * 0.3;
    
    // Recency (avoid showing same ad < 1h)
    if (history.getLastAdId().equals(ad.getId())) {
      score -= 0.5;  // Penalty for repeat view
    }
    
    // Time-of-day match
    LocalTime now = LocalTime.now();
    if (campaign.getTargeting().getTimeSlots().stream()
      .anyMatch(slot -> isTimeInSlot(now, slot))) {
      score += 0.2;
    }
    
    // Quality score (ML-based)
    score += ad.getQualityScore() * 0.1;
    
    return AdScore.builder()
      .ad(ad)
      .score(Math.min(score, 10.0))
      .build();
  }

  // Record ad view
  public AdViewResponse recordAdView(AdViewRequest request) {
    // 1. Validate ad exists
    Ad ad = adRepository.findById(request.getAdId())
      .orElseThrow(() -> new AdNotFoundException("Ad not found"));
    
    Campaign campaign = ad.getCampaign();
    
    // 2. Create ad view event
    AdView view = AdView.builder()
      .id(UUID.randomUUID())
      .adId(ad.getId())
      .campaignId(campaign.getId())
      .routerId(UUID.fromString(request.getRouterId()))
      .userIdHash(hashUserId(request.getUserId()))
      .durationWatchedSeconds(request.getDurationWatchedSeconds())
      .completed(request.isCompleted())
      .locationLat(request.getLocation().getLat())
      .locationLon(request.getLocation().getLon())
      .locationGeohash(GeoHash.encode(request.getLocation()))
      .deviceType(request.getDeviceInfo().getDeviceType())
      .os(request.getDeviceInfo().getOs())
      .watchedAt(Instant.now())
      .build();
    
    adViewRepository.save(view);
    
    // 3. Update ad metrics
    ad.incrementImpressions();
    if (request.isCompleted()) {
      ad.incrementCompletions();
      ad.updateCompletionRate();
    }
    adRepository.save(ad);
    
    // 4. Update campaign metrics
    campaign.incrementImpressions();
    if (request.isCompleted()) {
      campaign.incrementCompletions();
    }
    
    // Charge advertiser
    BigDecimal chargeAmount = campaign.getCostPerViewZar();
    campaign.addSpent(chargeAmount);
    campaignRepository.save(campaign);
    
    // 5. Update daily budget
    LocalDate today = LocalDate.now();
    AdvertiserBudget dailyBudget = advertiserBudgetRepository
      .findByCampaignAndDate(campaign.getId(), today)
      .orElseGet(() -> AdvertiserBudget.builder()
        .campaignId(campaign.getId())
        .date(today)
        .build());
    
    dailyBudget.incrementImpressions();
    if (request.isCompleted()) {
      dailyBudget.incrementCompletions();
    }
    dailyBudget.addSpent(chargeAmount);
    advertiserBudgetRepository.save(dailyBudget);
    
    // 6. Publish event to Kafka
    AdViewEvent event = AdViewEvent.builder()
      .viewId(view.getId())
      .adId(ad.getId())
      .campaignId(campaign.getId())
      .advertiserId(campaign.getAdvertiserId())
      .routerId(request.getRouterId())
      .completed(request.isCompleted())
      .chargeAmount(chargeAmount)
      .location(request.getLocation())
      .timestamp(Instant.now())
      .build();
    
    kafkaTemplate.send("ad.viewed", event.getAdId().toString(), event);
    
    // 7. Calculate data unlocked
    int dataUnlockedMb = request.isCompleted() ? 50 : 0;
    
    return AdViewResponse.builder()
      .status("ok")
      .viewId(view.getId().toString())
      .dataUnlockedMb(dataUnlockedMb)
      .advertiserCharged(true)
      .chargeAmountZar(chargeAmount.doubleValue())
      .build();
  }

  private boolean isCampaignBudgetExceeded(UUID campaignId) {
    Campaign campaign = campaignRepository.findById(campaignId).orElse(null);
    if (campaign == null) return false;
    
    // Check daily budget
    LocalDate today = LocalDate.now();
    Optional<AdvertiserBudget> dailyBudget = advertiserBudgetRepository
      .findByCampaignAndDate(campaign.getId(), today);
    
    if (dailyBudget.isPresent() && campaign.getDailyBudgetZar() != null) {
      return dailyBudget.get().getSpentZar() >= campaign.getDailyBudgetZar();
    }
    
    // Check total budget
    return campaign.getSpentZar() >= campaign.getBudgetZar();
  }

  private String hashUserId(String userId) {
    return BCrypt.hashpw(userId, BCrypt.gensalt());
  }
}

// AdController.java
@RestController
@RequestMapping("/api/v1/ads")
public class AdController {
  @Autowired private AdService adService;
  @Autowired private CampaignService campaignService;

  @GetMapping("/recommendations")
  public ResponseEntity<RecommendationsResponse> getRecommendations(
    @RequestParam String routerId,
    @RequestBody RecommendationRequest request,
    @RequestHeader(value = "X-Router-Auth", required = false) String routerAuth) {
    
    List<AdRecommendation> ads = adService.getRecommendations(
      routerId, 
      request.getUserLocation(),
      request.getUserHistory()
    );
    
    return ResponseEntity.ok(RecommendationsResponse.builder()
      .status("ok")
      .ads(ads)
      .build());
  }

  @PostMapping("/views")
  public ResponseEntity<AdViewResponse> recordAdView(
    @Valid @RequestBody AdViewRequest request,
    @RequestHeader("X-Idempotency-Key") String idempotencyKey) {
    
    AdViewResponse response = adService.recordAdView(request);
    return ResponseEntity.status(HttpStatus.CREATED).body(response);
  }

  @PostMapping("/campaigns")
  public ResponseEntity<CreateCampaignResponse> createCampaign(
    @Valid @RequestBody CreateCampaignRequest request,
    @AuthenticationPrincipal UserPrincipal principal) {
    
    CreateCampaignResponse response = campaignService.createCampaign(request, principal.getUserId());
    return ResponseEntity.status(HttpStatus.CREATED).body(response);
  }
}
```

### 2.6 Scaling Considerations

- **Ad views table:** Partitioned by date (monthly), indexes on (ad_id, watched_at)
- **Query optimization:** Use TimescaleDB for time-series queries
- **Caching:** Cache recommendations in Redis (5 min TTL)
- **Batch updates:** Update campaign metrics every 5 min (reduce write contention)
- **Kafka:** Publish ad view events for real-time dashboards
- **Read replicas:** Separate replicas for analytics queries
- **Replication:** Campaign budget checks use local cache + eventual consistency

---

## SERVICE 3: DATA USAGE TRACKING SERVICE

### 3.1 Responsibilities

- Track user data consumption
- Enforce data quotas (50MB per ad watched)
- Monitor data balance
- Generate usage reports
- Data rate limiting
- Quota reset scheduling
- Usage alerts

### 3.2 REST API Endpoints

```
GET    /api/v1/data/balance              Get current data balance
GET    /api/v1/data/usage                Get usage history
POST   /api/v1/data/sessions             Create usage session
PATCH  /api/v1/data/sessions/{id}        Update session (bytes used)
GET    /api/v1/data/reports              Generate usage report
POST   /api/v1/data/quotas/reset         Manual quota reset (admin)
```

### 3.3 REST Endpoint Details

```
GET /api/v1/data/balance

Headers:
Authorization: Bearer {access_token}

Response (200):
{
  "status": "ok",
  "user_id": "uuid",
  "balance_mb": 150,
  "total_quota_mb": 50,
  "quota_reset_at": "2025-04-11T14:32:00Z",
  "last_updated_at": "2025-04-10T14:35:22Z",
  "usage_percentage": 0.33,
  "status": "active|low|exhausted"
}
```

### 3.4 Database Schema

```sql
-- User data quotas
CREATE TABLE user_data_quotas (
  id UUID PRIMARY KEY,
  user_id UUID NOT NULL,
  router_id UUID,
  quota_mb INT DEFAULT 0,
  remaining_mb INT DEFAULT 0,
  total_used_mb INT DEFAULT 0,
  quota_reset_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (user_id, router_id),
  FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
);

CREATE INDEX idx_data_quotas_user_id ON user_data_quotas(user_id);
CREATE INDEX idx_data_quotas_reset_at ON user_data_quotas(quota_reset_at);

-- Usage sessions (WiFi sessions)
CREATE TABLE data_sessions (
  id UUID PRIMARY KEY,
  user_id UUID NOT NULL,
  router_id UUID NOT NULL,
  session_start_at TIMESTAMP NOT NULL,
  session_end_at TIMESTAMP,
  bytes_downloaded BIGINT DEFAULT 0,
  bytes_uploaded BIGINT DEFAULT 0,
  ads_watched INT DEFAULT 0,
  status ENUM('active', 'paused', 'closed') DEFAULT 'active',
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (user_id) REFERENCES users(id),
  FOREIGN KEY (router_id) REFERENCES routers(id)
);

CREATE INDEX idx_data_sessions_user_id ON data_sessions(user_id);
CREATE INDEX idx_data_sessions_router_id ON data_sessions(router_id);
CREATE INDEX idx_data_sessions_start_at ON data_sessions(session_start_at DESC);

-- Hourly usage aggregation
CREATE TABLE data_usage_hourly (
  id UUID PRIMARY KEY,
  user_id UUID NOT NULL,
  hour TIMESTAMP NOT NULL,
  bytes_used BIGINT DEFAULT 0,
  session_count INT DEFAULT 0,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (user_id, hour),
  FOREIGN KEY (user_id) REFERENCES users(id)
);

-- Data throttling events
CREATE TABLE data_throttle_events (
  id UUID PRIMARY KEY,
  user_id UUID NOT NULL,
  router_id UUID,
  reason ENUM('quota_exceeded', 'daily_limit', 'rate_limit') NOT NULL,
  throttle_speed_kbps INT,
  throttled_at TIMESTAMP,
  unthrottled_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (user_id) REFERENCES users(id)
);
```

---

## SERVICE 4: PAYMENT & BILLING SERVICE

### 4.1 Responsibilities

- Advertiser billing
- Invoice generation
- Payment processing
- Refunds/credits
- Revenue reporting
- Tax calculation (VAT)
- Payment gateway integration (Paystack, Stripe)
- Subscription management
- Chargeback handling

### 4.2 REST API Endpoints

```
GET    /api/v1/billing/invoices          List invoices
GET    /api/v1/billing/invoices/{id}     Get invoice
POST   /api/v1/billing/invoices/{id}/pay Process payment
GET    /api/v1/billing/transactions      List transactions
GET    /api/v1/billing/reports           Revenue reports
POST   /api/v1/billing/refunds           Request refund
```

### 4.3 REST Endpoint Details

```
GET /api/v1/billing/invoices?month=2025-04

Headers:
Authorization: Bearer {advertiser_token}

Response (200):
{
  "status": "ok",
  "invoices": [
    {
      "id": "uuid",
      "invoice_number": "INV-2025-04-001",
      "period_start": "2025-04-01",
      "period_end": "2025-04-30",
      "status": "draft|sent|paid|overdue",
      "subtotal_zar": 50000,
      "tax_zar": 7500,
      "total_zar": 57500,
      "issued_at": "2025-05-01T10:00:00Z",
      "due_at": "2025-05-15T00:00:00Z",
      "paid_at": null,
      "line_items": [
        {
          "description": "Ad impressions (45,000 @ R0.50)",
          "quantity": 45000,
          "unit_price_zar": 0.50,
          "total_zar": 22500
        }
      ]
    }
  ]
}
```

### 4.4 Database Schema

```sql
-- Invoices
CREATE TABLE invoices (
  id UUID PRIMARY KEY,
  advertiser_id UUID NOT NULL,
  invoice_number VARCHAR(50) UNIQUE NOT NULL,
  period_start DATE NOT NULL,
  period_end DATE NOT NULL,
  status ENUM('draft', 'sent', 'paid', 'overdue', 'cancelled') DEFAULT 'draft',
  subtotal_zar BIGINT NOT NULL,  -- In cents
  tax_zar BIGINT NOT NULL,
  total_zar BIGINT NOT NULL,
  issued_at TIMESTAMP,
  due_at TIMESTAMP,
  paid_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (advertiser_id) REFERENCES users(id)
);

-- Invoice line items
CREATE TABLE invoice_line_items (
  id UUID PRIMARY KEY,
  invoice_id UUID NOT NULL,
  campaign_id UUID,
  description VARCHAR(255),
  quantity INT,
  unit_price_zar BIGINT,
  total_zar BIGINT,
  FOREIGN KEY (invoice_id) REFERENCES invoices(id) ON DELETE CASCADE
);

-- Transactions
CREATE TABLE transactions (
  id UUID PRIMARY KEY,
  advertiser_id UUID NOT NULL,
  invoice_id UUID,
  transaction_type ENUM('charge', 'refund', 'credit') NOT NULL,
  amount_zar BIGINT NOT NULL,
  status ENUM('pending', 'completed', 'failed', 'reversed') DEFAULT 'pending',
  payment_method VARCHAR(50),  -- 'card', 'bank_transfer', 'credit'
  payment_gateway_ref VARCHAR(255),  -- Paystack/Stripe ref
  error_message TEXT,
  processed_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (advertiser_id) REFERENCES users(id)
);

-- Payment methods
CREATE TABLE payment_methods (
  id UUID PRIMARY KEY,
  advertiser_id UUID NOT NULL,
  payment_type ENUM('card', 'bank_account') NOT NULL,
  token_id VARCHAR(255),  -- Payment gateway token
  last_4_digits VARCHAR(4),
  expiry_month INT,
  expiry_year INT,
  is_default BOOLEAN DEFAULT FALSE,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (advertiser_id) REFERENCES users(id) ON DELETE CASCADE
);
```

---

## SERVICE 5: GPS TRACKING SERVICE

### 5.1 Responsibilities

- Collect GPS coordinates from routers
- Route matching (assign GPS to known routes)
- Heatmap generation (traffic density)
- Dead reckoning (fill GPS gaps)
- Geo-fencing (check if location in zone)
- Route analytics
- Privacy-preserving aggregation

### 5.2 REST API Endpoints

```
GET    /api/v1/geo/nearby                Get nearby routers
GET    /api/v1/geo/routes                List all routes
GET    /api/v1/geo/routes/{id}           Get route details
GET    /api/v1/geo/routes/{id}/heatmap   Get traffic heatmap
GET    /api/v1/geo/zones                 List service zones
POST   /api/v1/geo/geofence              Check location in zone
GET    /api/v1/geo/ws                    WebSocket for real-time updates
```

### 5.3 REST Endpoint Details

```
GET /api/v1/geo/nearby?lat=-33.93&lon=18.42&radius_m=2000&limit=10

Response (200):
{
  "status": "ok",
  "commuter_location": {
    "lat": -33.93,
    "lon": 18.42,
    "timestamp": "2025-04-10T14:35:22Z"
  },
  "routers": [
    {
      "router_id": "uuid",
      "name": "Bellville Taxi Line A",
      "distance_m": 450,
      "bearing_degrees": 45,
      "current_users": 12,
      "route_id": "uuid",
      "route_name": "Bellville → Cape Town CBD",
      "speed_kmh": 40,
      "last_update": "2025-04-10T14:35:22Z",
      "eta_minutes": 35
    }
  ],
  "total_results": 1
}

GET /api/v1/geo/routes/{id}/heatmap?hour=14

Response (200):
{
  "status": "ok",
  "route_id": "uuid",
  "hour": 14,
  "zones": [
    {
      "geohash": "s6geu2",
      "traffic_density": 85,
      "avg_users": 45,
      "center_lat": -33.9249,
      "center_lon": 18.4241
    }
  ]
}

WebSocket: wss://api.wifiads.local/api/v1/geo/ws

Subscribe message:
{
  "action": "subscribe",
  "routes": ["route_uuid_1", "route_uuid_2"],
  "token": "jwt_token"
}

Push message (from server):
{
  "type": "router_moved",
  "data": {
    "router_id": "uuid",
    "route_id": "uuid",
    "lat": -33.925,
    "lon": 18.424,
    "speed_kmh": 35,
    "users": 15,
    "timestamp": "2025-04-10T14:35:22Z"
  }
}
```

### 5.4 Database Schema

```sql
-- Routes (from OpenStreetMap)
CREATE TABLE routes (
  id UUID PRIMARY KEY,
  name VARCHAR(255) NOT NULL,
  start_point GEOMETRY(Point, 4326),
  end_point GEOMETRY(Point, 4326),
  waypoints GEOMETRY(LineString, 4326),
  distance_km FLOAT,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_routes_name ON routes(name);
CREATE INDEX idx_routes_geometry ON routes USING GIST(waypoints);

-- Router locations (time-series)
CREATE TABLE router_locations (
  id BIGSERIAL PRIMARY KEY,
  router_id UUID NOT NULL,
  lat FLOAT NOT NULL,
  lon FLOAT NOT NULL,
  accuracy_m INT,
  speed_kmh INT,
  heading_degrees INT,
  route_id UUID,
  recorded_at TIMESTAMP NOT NULL,
  synced_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
) PARTITION BY RANGE (recorded_at);

-- Partition by month
CREATE TABLE router_locations_2025_04 PARTITION OF router_locations
  FOR VALUES FROM ('2025-04-01') TO ('2025-05-01');

CREATE INDEX idx_router_locations_router_id ON router_locations(router_id);
CREATE INDEX idx_router_locations_recorded_at ON router_locations(recorded_at DESC);
CREATE INDEX idx_router_locations_geohash ON router_locations(recorded_at) 
  WHERE ST_DWithin(ST_Point(lon, lat)::geography, ST_Point(18.42, -33.93)::geography, 5000);

-- Heatmaps (aggregated, hourly)
CREATE TABLE route_heatmaps (
  id UUID PRIMARY KEY,
  route_id UUID NOT NULL,
  hour TIMESTAMP NOT NULL,
  geohash VARCHAR(10),  -- e.g., "s6geu2" (precision 6 ≈ 1.2km)
  traffic_density INT,  -- 1-100
  avg_users INT,
  peak_users INT,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (route_id, hour, geohash),
  FOREIGN KEY (route_id) REFERENCES routes(id)
);

CREATE INDEX idx_route_heatmaps_route_hour ON route_heatmaps(route_id, hour DESC);

-- Geofences/Zones
CREATE TABLE geofences (
  id UUID PRIMARY KEY,
  name VARCHAR(255),  -- "CBD", "Bellville", etc.
  polygon GEOMETRY(Polygon, 4326),
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_geofences_geometry ON geofences USING GIST(polygon);
```

---

## SERVICE 6: ROUTE PREDICTION ENGINE

### 6.1 Responsibilities

- Predict route/ETA for router (taxi/bus)
- Machine learning model serving
- Route deviation detection
- Arrival time estimation
- Traffic prediction
- Historical route learning
- Model retraining

### 6.2 REST API Endpoints

```
POST   /api/v1/prediction/eta             Get ETA for router to destination
POST   /api/v1/prediction/route           Predict next route segment
GET    /api/v1/prediction/models          List ML models
POST   /api/v1/prediction/models/train    Trigger model retraining (admin)
```

### 6.3 REST Endpoint Details

```
POST /api/v1/prediction/eta

Request:
{
  "router_id": "uuid",
  "destination_lat": -33.9249,
  "destination_lon": 18.4241,
  "current_lat": -33.865,
  "current_lon": 18.636,
  "route_id": "uuid"
}

Response (200):
{
  "status": "ok",
  "eta_minutes": 25,
  "confidence_score": 0.92,
  "distance_km": 18.5,
  "estimated_arrival_at": "2025-04-10T15:00:22Z",
  "alternative_routes": [
    {
      "distance_km": 20.1,
      "eta_minutes": 28,
      "traffic_impact": "low"
    }
  ]
}
```

### 6.4 ML Model Details

**Model Type:** XGBoost for ETA prediction

**Features:**
- Historical average speed on route/time
- Current traffic (via heatmap)
- Time of day
- Day of week
- Weather (optional)
- Route distance
- Number of stops

**Training:**
- Batch job every week
- Uses last 90 days of data
- Separate models per route
- Validation split: 80/20

---

## SERVICE 7: DEVICE (ROUTER) MANAGEMENT SERVICE

### 7.1 Responsibilities

- Router inventory management
- Firmware OTA (Over-The-Air) updates
- Remote configuration
- Health monitoring
- Diagnostic data collection
- Remote reboot/reset
- Device grouping/batching

### 7.2 REST API Endpoints

```
GET    /api/v1/devices                   List routers
GET    /api/v1/devices/{id}              Get router details
PUT    /api/v1/devices/{id}              Update router metadata
DELETE /api/v1/devices/{id}              Remove router
POST   /api/v1/devices/{id}/commands     Send command (reboot, config)
GET    /api/v1/devices/{id}/logs         Get router logs
POST   /api/v1/firmware/versions         Upload new firmware
GET    /api/v1/firmware/versions         List firmware versions
POST   /api/v1/firmware/deploy           Deploy to device(s)
GET    /api/v1/devices/health            System health dashboard
```

### 7.3 REST Endpoint Details

```
GET /api/v1/devices?status=online&page=1

Headers:
Authorization: Bearer {admin_token}

Response (200):
{
  "status": "ok",
  "routers": [
    {
      "id": "uuid",
      "mac_address": "00:1A:2B:3C:4D:5E",
      "serial_number": "TPLINK-C6-001",
      "name": "Bellville Taxi Line A",
      "advertiser_id": "uuid",
      "firmware_version": "1.2.3",
      "status": "online",
      "uptime_seconds": 864000,
      "battery_percent": 85,
      "storage_gb_free": 120,
      "ram_mb_free": 256,
      "last_heartbeat": "2025-04-10T14:35:22Z",
      "location": "Bellville Taxi Rank",
      "active_users": 12,
      "metrics": {
        "uptime_percent": 99.8,
        "gps_fix_quality": 3,
        "sync_success_rate": 0.995
      }
    }
  ],
  "pagination": {
    "total": 1000,
    "page": 1,
    "limit": 50
  }
}

POST /api/v1/devices/{id}/commands

Request:
{
  "command": "reboot|reset|sync|update_config",
  "parameters": {
    "ad_cache_size_gb": 200,
    "gps_poll_interval_seconds": 5
  }
}

Response (202):
{
  "status": "command_queued",
  "command_id": "uuid",
  "estimated_execution_time_seconds": 30
}

POST /api/v1/firmware/versions

Request (multipart):
- file: firmware binary
- version: "1.3.0"
- changelog: "Fixed GPS drift, improved WiFi stability"
- mandatory: false

Response (201):
{
  "status": "ok",
  "version_id": "uuid",
  "version_name": "1.3.0",
  "file_size_mb": 145,
  "checksum": "sha256:abc123...",
  "created_at": "2025-04-10T10:00:00Z"
}
```

### 7.4 Database Schema

```sql
-- Routers
CREATE TABLE routers (
  id UUID PRIMARY KEY,
  mac_address VARCHAR(17) UNIQUE NOT NULL,
  serial_number VARCHAR(100) UNIQUE NOT NULL,
  advertiser_id UUID NOT NULL,
  name VARCHAR(255),
  status ENUM('online', 'offline', 'updating', 'error') DEFAULT 'offline',
  firmware_version VARCHAR(20),
  last_heartbeat TIMESTAMP,
  battery_percent INT,
  storage_gb_free INT,
  ram_mb_free INT,
  gps_fix_quality INT,  -- 0=no fix, 1=GPS, 2=DGPS, 3=PPS
  uptime_seconds BIGINT,
  sync_success_rate FLOAT,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted_at TIMESTAMP,
  FOREIGN KEY (advertiser_id) REFERENCES users(id)
);

CREATE INDEX idx_routers_advertiser_id ON routers(advertiser_id);
CREATE INDEX idx_routers_status ON routers(status);
CREATE INDEX idx_routers_mac_address ON routers(mac_address);

-- Firmware versions
CREATE TABLE firmware_versions (
  id UUID PRIMARY KEY,
  version_name VARCHAR(20) UNIQUE NOT NULL,
  file_path VARCHAR(2048),  -- S3 path
  file_size_mb INT,
  checksum_sha256 VARCHAR(64),
  changelog TEXT,
  mandatory BOOLEAN DEFAULT FALSE,
  released_at TIMESTAMP,
  deprecated_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- Firmware deployments
CREATE TABLE firmware_deployments (
  id UUID PRIMARY KEY,
  router_id UUID NOT NULL,
  firmware_version_id UUID NOT NULL,
  status ENUM('pending', 'downloading', 'installing', 'success', 'failed', 'rolled_back'),
  error_message TEXT,
  attempts INT DEFAULT 0,
  started_at TIMESTAMP,
  completed_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (router_id) REFERENCES routers(id),
  FOREIGN KEY (firmware_version_id) REFERENCES firmware_versions(id)
);

-- Router configuration
CREATE TABLE device_configs (
  id UUID PRIMARY KEY,
  router_id UUID NOT NULL,
  config_key VARCHAR(255),  -- "ad_cache_size_gb", "gps_poll_interval_seconds"
  config_value VARCHAR(1024),
  active_from TIMESTAMP NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (router_id) REFERENCES routers(id) ON DELETE CASCADE
);

-- Device diagnostics
CREATE TABLE device_diagnostics (
  id UUID PRIMARY KEY,
  router_id UUID NOT NULL,
  timestamp TIMESTAMP NOT NULL,
  metrics JSONB,  -- {"cpu_percent": 45, "ram_mb": 256, "disk_mb": 85000}
  errors JSONB,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (router_id) REFERENCES routers(id)
);
```

---

## SERVICE 8: ANALYTICS SERVICE

### 8.1 Responsibilities

- Event aggregation
- Metrics computation
- Dashboard data
- Report generation
- Real-time analytics
- Historical data retention
- Data warehouse integration
- Machine learning features

### 8.2 REST API Endpoints

```
GET    /api/v1/analytics/dashboard       Overall metrics
GET    /api/v1/analytics/advertisers/{id} Advertiser-specific metrics
GET    /api/v1/analytics/campaigns/{id}  Campaign performance
GET    /api/v1/analytics/routes/{id}     Route performance
GET    /api/v1/analytics/reports         Generate custom report
POST   /api/v1/analytics/exports         Export data (CSV)
GET    /api/v1/analytics/predictions     Forecast metrics
```

### 8.3 REST Endpoint Details

```
GET /api/v1/analytics/dashboard?from=2025-04-01&to=2025-04-10&granularity=daily

Response (200):
{
  "status": "ok",
  "period": {
    "from": "2025-04-01",
    "to": "2025-04-10",
    "granularity": "daily"
  },
  "summary": {
    "total_users": 450000,
    "unique_commuters": 320000,
    "total_ads_served": 1280000,
    "total_completions": 960000,
    "overall_completion_rate": 0.75,
    "total_revenue_zar": 645000,
    "total_data_served_gb": 48000
  },
  "by_day": [
    {
      "date": "2025-04-01",
      "users": 50000,
      "ads_served": 150000,
      "completions": 112500,
      "completion_rate": 0.75,
      "revenue_zar": 75000,
      "data_served_gb": 5000
    }
  ],
  "top_ads": [
    {
      "ad_id": "uuid",
      "campaign_id": "uuid",
      "title": "Fresh Water App",
      "impressions": 450000,
      "completions": 340000,
      "completion_rate": 0.76,
      "cpm": 143.33
    }
  ],
  "top_routes": [
    {
      "route_id": "uuid",
      "route_name": "Bellville-CBD",
      "users": 120000,
      "revenue_zar": 160000,
      "avg_session_duration_minutes": 35
    }
  ]
}
```

### 8.4 Database Schema

```sql
-- Metrics (hourly aggregation)
CREATE TABLE ad_metrics_hourly (
  id BIGSERIAL PRIMARY KEY,
  ad_id UUID NOT NULL,
  campaign_id UUID NOT NULL,
  hour TIMESTAMP NOT NULL,
  impressions BIGINT DEFAULT 0,
  completions BIGINT DEFAULT 0,
  revenue_zar BIGINT DEFAULT 0,
  avg_watch_seconds FLOAT,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (ad_id, hour)
) PARTITION BY RANGE (hour);

-- Route metrics
CREATE TABLE route_metrics_hourly (
  id BIGSERIAL PRIMARY KEY,
  route_id UUID NOT NULL,
  hour TIMESTAMP NOT NULL,
  unique_users BIGINT DEFAULT 0,
  total_sessions BIGINT DEFAULT 0,
  data_served_gb FLOAT DEFAULT 0,
  gps_points_recorded BIGINT DEFAULT 0,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (route_id, hour)
);

-- Geo heatmap aggregation
CREATE TABLE geo_heatmap_hourly (
  id BIGSERIAL PRIMARY KEY,
  geohash VARCHAR(10),
  hour TIMESTAMP NOT NULL,
  user_count BIGINT DEFAULT 0,
  ads_served BIGINT DEFAULT 0,
  data_served_mb BIGINT DEFAULT 0,
  route_ids UUID[],
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (geohash, hour)
);
```

---

## CROSS-CUTTING CONCERNS

### 8.5 Event Streaming (Kafka)

**Topics:**

```
user.authenticated         → {user_id, user_type, device_id, timestamp}
ad.viewed                  → {ad_id, campaign_id, user_id, completed, timestamp}
ad.impression              → {ad_id, campaign_id, router_id, timestamp}
router.heartbeat           → {router_id, battery, storage_free, uptime}
router.gps_point           → {router_id, lat, lon, accuracy, timestamp}
campaign.created           → {campaign_id, advertiser_id, budget_zar}
payment.processed          → {invoice_id, amount_zar, status}
device.command_executed    → {device_id, command, status}
analytics.event            → {event_type, data, timestamp}
```

### 8.6 Caching Strategy (Redis)

```
auth:session:{session_id}           → JWT claims (TTL 24h)
ad:recommendations:{router_id}:{loc} → [ad_id, ...] (TTL 5m)
campaign:active:{router_id}         → [campaign_id, ...] (TTL 1h)
route:heatmap:{route_id}:{hour}     → {geohash: density} (TTL 6h)
ratelimit:{entity}                  → {count, reset_at} (sliding window)
user:balance:{user_id}              → {balance_mb, reset_at} (TTL 1m)
advertiser:budget:{campaign_id}     → {spent_zar, daily_spent} (TTL 5m)
```

### 8.7 Error Handling & Resilience

**Retry Strategy:**
- Exponential backoff: 1s, 2s, 4s, 8s, max 60s
- Max 3 retries for transient errors
- Circuit breaker for external services

**Bulkhead Pattern:**
- Separate thread pools per service
- Max concurrent requests limited

**Idempotency:**
- All POST/PUT operations accept `X-Idempotency-Key` header
- Store executed requests in cache
- Return cached result if duplicate

---

## DEPLOYMENT & OPERATIONS

### 8.8 Docker & Kubernetes

**Dockerfile Template:**

```dockerfile
FROM eclipse-temurin:21-jdk-alpine

WORKDIR /app
COPY build/libs/*.jar app.jar

EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=3s --retries=3 \
  CMD wget --quiet --tries=1 --spider http://localhost:8080/health || exit 1

ENTRYPOINT ["java", "-jar", "app.jar"]
```

**Kubernetes Deployment:**

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: auth-service
spec:
  replicas: 3
  selector:
    matchLabels:
      app: auth-service
  template:
    metadata:
      labels:
        app: auth-service
    spec:
      containers:
      - name: auth-service
        image: gcr.io/wifiads-prod/auth-service:1.2.3
        ports:
        - containerPort: 8080
        env:
        - name: DATABASE_URL
          valueFrom:
            secretKeyRef:
              name: db-secrets
              key: url
        - name: JWT_PRIVATE_KEY
          valueFrom:
            secretKeyRef:
              name: jwt-keys
              key: private
        livenessProbe:
          httpGet:
            path: /health/live
            port: 8080
          initialDelaySeconds: 15
          periodSeconds: 10
        readinessProbe:
          httpGet:
            path: /health/ready
            port: 8080
          initialDelaySeconds: 5
          periodSeconds: 5
        resources:
          requests:
            cpu: 200m
            memory: 256Mi
          limits:
            cpu: 500m
            memory: 512Mi
      affinity:
        podAntiAffinity:
          preferredDuringSchedulingIgnoredDuringExecution:
          - weight: 100
            podAffinityTerm:
              labelSelector:
                matchExpressions:
                - key: app
                  operator: In
                  values:
                  - auth-service
              topologyKey: kubernetes.io/hostname
```

---

## SUMMARY TABLE

| Service | Port | Replicas | DB | Cache | Queue |
|---------|------|----------|-----|-------|-------|
| Auth | 8001 | 3-10 | PostgreSQL | Redis | Kafka |
| Ad | 8002 | 5-20 | PostgreSQL | Redis | Kafka |
| Data Tracking | 8003 | 2-5 | PostgreSQL | Redis | Kafka |
| Billing | 8004 | 1-3 | PostgreSQL | Redis | Kafka |
| Geo | 8005 | 3-10 | PostgreSQL+PostGIS | Redis | Kafka |
| Route Prediction | 8006 | 2-5 | PostgreSQL | Redis | - |
| Device Management | 8007 | 2-5 | PostgreSQL | Redis | Kafka |
| Analytics | 8008 | 2-5 | TimescaleDB | Redis | Kafka |

This comprehensive guide provides the architectural foundation for building a scalable, production-ready microservices system. Each service is designed to be independently deployable, horizontally scalable, and fault-tolerant.
