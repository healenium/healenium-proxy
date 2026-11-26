package com.epam.healenium.healenium_proxy.auth;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Component
public class IamAuthClient {

    public static final String INTERNAL_SECRET_HEADER = "X-Internal-Secret";

    private final WebClient webClient;
    private final Cache<String, CachedAuthResult> authCache;
    private final Clock clock;
    /** Shared secret sent to hlm-iam's internal endpoint; blank means none is sent. Never logged. */
    private final String internalSecret;

    public record CachedAuthResult(UUID tenantId, UUID keyId, String role, String status, Instant expiresAt) {}

    @Autowired
    public IamAuthClient(WebClient.Builder webClientBuilder,
                         @Value("${proxy.iam.url:http://healenium-iam:7070}") String iamUrl,
                         @Value("${proxy.iam.cache-ttl-seconds:300}") int cacheTtlSeconds,
                         @Value("${proxy.iam.cache-max-size:10000}") int cacheMaxSize,
                         @Value("${proxy.iam.internal-secret:}") String internalSecret) {
        this(webClientBuilder, iamUrl, cacheTtlSeconds, cacheMaxSize, Clock.systemUTC(), internalSecret);
    }

    IamAuthClient(WebClient.Builder webClientBuilder, String iamUrl, int cacheTtlSeconds, int cacheMaxSize) {
        this(webClientBuilder, iamUrl, cacheTtlSeconds, cacheMaxSize, Clock.systemUTC(), "");
    }

    IamAuthClient(WebClient.Builder webClientBuilder,
                  String iamUrl,
                  int cacheTtlSeconds,
                  int cacheMaxSize,
                  Clock clock) {
        this(webClientBuilder, iamUrl, cacheTtlSeconds, cacheMaxSize, clock, "");
    }

    IamAuthClient(WebClient.Builder webClientBuilder,
                  String iamUrl,
                  int cacheTtlSeconds,
                  int cacheMaxSize,
                  Clock clock,
                  String internalSecret) {
        this.webClient = webClientBuilder.baseUrl(iamUrl).build();
        this.clock = clock;
        this.internalSecret = internalSecret == null ? "" : internalSecret.trim();
        long defaultTtlNanos = Duration.ofSeconds(Math.max(0, cacheTtlSeconds)).toNanos();
        this.authCache = Caffeine.newBuilder()
                .ticker(() -> {
                    Instant now = clock.instant();
                    return now.getEpochSecond() * 1_000_000_000L + now.getNano();
                })
                .expireAfter(new Expiry<String, CachedAuthResult>() {
                    @Override
                    public long expireAfterCreate(String key, CachedAuthResult value, long currentTime) {
                        return resolveTtlNanos(value, defaultTtlNanos);
                    }

                    @Override
                    public long expireAfterUpdate(String key, CachedAuthResult value,
                                                  long currentTime, long currentDuration) {
                        return resolveTtlNanos(value, defaultTtlNanos);
                    }

                    @Override
                    public long expireAfterRead(String key, CachedAuthResult value,
                                                long currentTime, long currentDuration) {
                        return currentDuration;
                    }
                })
                .maximumSize(cacheMaxSize)
                .build();
    }

    private long resolveTtlNanos(CachedAuthResult value, long defaultTtlNanos) {
        if (value.expiresAt() == null) {
            return defaultTtlNanos;
        }
        long remainingNanos = Duration.between(clock.instant(), value.expiresAt()).toNanos();
        if (remainingNanos <= 0) {
            return 0L;
        }
        return Math.min(defaultTtlNanos, remainingNanos);
    }

    /**
     * Drops one key from the cache, so a key revoked in hlm-iam stops working here at once instead of
     * when its entry expires. The key is named by its SHA-256 hash, which is how the cache stores it;
     * hlm-iam never holds the raw key.
     */
    public void evictApiKey(String keyHash) {
        authCache.invalidate("key:" + keyHash);
    }

    public Mono<UUID> validateApiKey(String rawApiKey) {
        return validateApiKeyDetails(rawApiKey).map(CachedAuthResult::tenantId);
    }

    /**
     * Validates a key and returns the tenant together with the key id, which the proxy sends to
     * healenium-backend so results are attributed to the key.
     */
    public Mono<CachedAuthResult> validateApiKeyDetails(String rawApiKey) {
        return validate("key", "apiKey", rawApiKey, "AUTOMATION", "IAM key validation failed");
    }

    @SuppressWarnings("unchecked")
    private Mono<CachedAuthResult> validate(String cachePrefix, String payloadKey, String rawValue,
                                            String defaultRole, String logLabel) {
        if (rawValue == null || rawValue.isBlank()) {
            return Mono.empty();
        }
        String cacheKey = cachePrefix + ":" + hashKey(rawValue);
        CachedAuthResult cached = authCache.getIfPresent(cacheKey);
        if (cached != null) {
            if (cached.expiresAt() != null && !clock.instant().isBefore(cached.expiresAt())) {
                authCache.invalidate(cacheKey);
            } else {
                return Mono.just(cached);
            }
        }

        return webClient.post()
                .uri("/internal/auth/validate")
                .headers(headers -> {
                    if (!internalSecret.isEmpty()) {
                        headers.set(INTERNAL_SECRET_HEADER, internalSecret);
                    }
                })
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of(payloadKey, rawValue))
                .retrieve()
                .bodyToMono(Map.class)
                .flatMap(map -> {
                    Object validObj = map.get("valid");
                    boolean valid = Boolean.TRUE.equals(validObj) || "true".equalsIgnoreCase(String.valueOf(validObj));
                    Object tenantIdObj = map.get("tenantId");
                    if (valid && tenantIdObj != null) {
                        UUID tenantId = UUID.fromString(tenantIdObj.toString());
                        UUID keyId = map.get("keyId") != null ? UUID.fromString(map.get("keyId").toString()) : null;
                        String role = map.get("role") != null ? map.get("role").toString() : defaultRole;
                        // every key carries cacheSeconds; the entry lives for the smaller of it and the TTL
                        Instant expiresAt = map.get("cacheSeconds") != null
                                ? clock.instant().plusSeconds(Long.parseLong(map.get("cacheSeconds").toString()))
                                : null;
                        CachedAuthResult result = new CachedAuthResult(tenantId, keyId, role, "ACTIVE", expiresAt);
                        authCache.put(cacheKey, result);
                        return Mono.just(result);
                    }
                    return Mono.empty();
                })
                .onErrorResume(e -> {
                    log.warn("{}: {}", logLabel, e.getMessage());
                    return Mono.empty();
                });
    }

    private String hashKey(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not supported", e);
        }
    }
}
