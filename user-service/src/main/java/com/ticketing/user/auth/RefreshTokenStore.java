package com.ticketing.user.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import com.ticketing.user.token.AuthProperties;

/**
 * Refresh tokens are opaque random strings ("{familyId}.{secret}"), not JWTs: they are only ever
 * checked here, so they need no signature, and keeping them server-side is what makes them revocable.
 *
 * Redis layout: one hash per login session, key auth:refresh:{familyId},
 * fields userId and current (SHA-256 of the only valid token). TTL = session lifetime.
 * We store a hash, never the token: a Redis dump alone does not let anyone log in.
 */
@Component
public class RefreshTokenStore {

    private static final String KEY_PREFIX = "auth:refresh:";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final StringRedisTemplate redis;
    private final Duration sessionTtl;
    private final RedisScript<Long> createScript = script("redis/refresh-create.lua", Long.class);
    @SuppressWarnings("rawtypes")
    private final RedisScript<List> rotateScript = script("redis/refresh-rotate.lua", List.class);
    private final RedisScript<Long> revokeScript = script("redis/refresh-revoke.lua", Long.class);

    RefreshTokenStore(StringRedisTemplate redis, AuthProperties props) {
        this.redis = redis;
        this.sessionTtl = props.refreshTokenTtl();
    }

    /** New login: start a session and return its first refresh token. */
    public IssuedRefreshToken create(long userId) {
        String familyId = UUID.randomUUID().toString();
        String secret = randomSecret();
        redis.execute(createScript, List.of(KEY_PREFIX + familyId),
                Long.toString(userId), sha256(secret), Long.toString(sessionTtl.toMillis()));
        return new IssuedRefreshToken(familyId + "." + secret, sessionTtl);
    }

    /** Rotation: the presented token becomes invalid and a new one is returned. */
    public RotationResult rotate(String token) {
        ParsedToken parsed = ParsedToken.parse(token);
        if (parsed == null) {
            return RotationResult.invalid();
        }
        String newSecret = randomSecret();
        List<?> result = redis.execute(rotateScript, List.of(KEY_PREFIX + parsed.familyId()),
                sha256(parsed.secret()), sha256(newSecret));
        long status = (Long) result.get(0);
        if (status == 0) {
            return RotationResult.invalid();
        }
        if (status == -1) {
            return RotationResult.reused();
        }
        long userId = Long.parseLong((String) result.get(1));
        Duration remaining = Duration.ofMillis((Long) result.get(2));
        return RotationResult.rotated(userId,
                new IssuedRefreshToken(parsed.familyId() + "." + newSecret, remaining));
    }

    /** Logout. Idempotent: an unknown or stale token is simply ignored. */
    public void revoke(String token) {
        ParsedToken parsed = ParsedToken.parse(token);
        if (parsed != null) {
            redis.execute(revokeScript, List.of(KEY_PREFIX + parsed.familyId()), sha256(parsed.secret()));
        }
    }

    private static String randomSecret() {
        byte[] bytes = new byte[32];                     // 256 bits: cannot be guessed
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> RedisScript<T> script(String path, Class<T> resultType) {
        return RedisScript.of(new ClassPathResource(path), resultType);
    }

    public record IssuedRefreshToken(String value, Duration ttl) {
    }

    public record RotationResult(Outcome outcome, Long userId, IssuedRefreshToken newToken) {

        public enum Outcome { ROTATED, INVALID, REUSED }

        static RotationResult rotated(long userId, IssuedRefreshToken token) {
            return new RotationResult(Outcome.ROTATED, userId, token);
        }

        static RotationResult invalid() {
            return new RotationResult(Outcome.INVALID, null, null);
        }

        static RotationResult reused() {
            return new RotationResult(Outcome.REUSED, null, null);
        }
    }

    private record ParsedToken(String familyId, String secret) {

        /** Returns null for anything that is not "{uuid}.{secret}", so junk never reaches Redis. */
        static ParsedToken parse(String token) {
            if (token == null) {
                return null;
            }
            int dot = token.indexOf('.');
            if (dot <= 0 || dot == token.length() - 1) {
                return null;
            }
            try {
                UUID familyId = UUID.fromString(token.substring(0, dot));
                return new ParsedToken(familyId.toString(), token.substring(dot + 1));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }
}
