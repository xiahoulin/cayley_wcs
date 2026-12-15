package com.cayleywcs.auth;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * WCS 管理员令牌。签名切换不改变 Redis 会话标识或账号版本摘要。
 */
@Service
public class JwtService {
    private static final Base64.Encoder BASE64_URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder BASE64_URL_DECODER = Base64.getUrlDecoder();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final BusinessJwtKeys keys;
    private final byte[] secret;
    private final boolean legacyKeyAllowed;
    @Value("${cayleywcs.auth.legacy-access-until:0}")
    private long legacyAccessUntil;
    private final ObjectMapper objectMapper = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public JwtService(String secret) {
        this(secret, BusinessJwtKeys.legacy("wcs"));
    }

    @Autowired
    public JwtService(@Value("${cayleywcs.auth.jwt-secret}") String secret, BusinessJwtKeys keys) {
        this.keys = keys;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.legacyKeyAllowed = validIdentitySecret(secret);
        if (keys.available() && !legacyKeyAllowed) {
            throw new IllegalStateException("A dedicated WCS identity secret is required for RSA migration");
        }
    }

    static boolean validIdentitySecret(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length >= 32 && !value.contains("change-me") && !value.isBlank();
    }

    /** Legacy token fixture for compatibility tests. Production issuance requires a session. */
    @Deprecated
    public String generateToken(JwtUser user, int expireMinutes) {
        if (keys.signsRsa() || !legacyKeyAllowed || legacyAccessUntil <= Instant.now().getEpochSecond()) {
            throw new IllegalStateException("Legacy WCS JWT issuance disabled");
        }
        return buildToken(user, expireMinutes, null);
    }

    String issue(JwtUser user, int expireMinutes, String sid) {
        if (!isClassic(sid)) throw new IllegalArgumentException("Invalid sid");
        return buildToken(user, expireMinutes, sid);
    }

    static boolean isClassic(String sid) {
        return sid != null && sid.matches("[A-Za-z0-9_-]{64}");
    }

    String issueBrowser(JwtUser user, String sid) {
        if (!BrowserSessions.isBrowser(sid)) throw new IllegalArgumentException("Invalid browser sid");
        return buildToken(user, 15, sid);
    }

    String identityTag(LoginUserRow row) {
        return identityTag(row, 0);
    }

    // The session and its WS grants already carry this HMAC. Bind the local policy
    // generation without changing any wire format or the epoch-zero/SSO digest.
    String identityTag(LoginUserRow row, long localEpoch) {
        if (localEpoch < 0) throw new IllegalArgumentException("Invalid local login epoch");
        String domain = localEpoch == 0 ? "wcs-auth-v2:" : "wcs-auth-v2:local:" + localEpoch + ":";
        return BASE64_URL_ENCODER.encodeToString(hmac(domain + row.getUserRevision()
                + ":" + row.getRoleRevision() + ":" + row.getAuthString()));
    }

    private String buildToken(JwtUser user, int expireMinutes, String sid) {
        long now = Instant.now().getEpochSecond();
        Map<String, Object> claims = new LinkedHashMap<>();
        if (sid != null) claims.put("sid", sid);
        claims.put("user_num", user.userNum());
        claims.put("user_name", user.userName());
        claims.put("user_role", user.userRole());
        claims.put("tenant_id", user.tenantId());
        claims.put("userrole_id", user.userroleId());
        claims.put("iat", now);
        claims.put("exp", now + expireMinutes * 60L);
        if (keys.signsRsa()) {
            claims.put("user_id", user.userId());
            return keys.sign(claims);
        }
        claims.put("sub", user.userId());
        if (sid != null) {
            claims.put("iss", "cayley-wcs");
            claims.put("aud", "wcs-admin");
            claims.put("token_use", "access");
            claims.put("jti", java.util.UUID.randomUUID().toString());
        }
        return sign(claims);
    }

    public String generateRefreshToken() {
        byte[] bytes = new byte[48];
        SECURE_RANDOM.nextBytes(bytes);
        return BASE64_URL_ENCODER.encodeToString(bytes);
    }

    public Optional<JwtUser> parse(String token) {
        return parseSession(token).map(TokenSession::user);
    }

    /** WS 短期握手票据需沿用原 JWT 到期时刻，不能让长连接越过授权有效期。 */
    public Optional<TokenSession> parseSession(String token) {
        try {
            if (token == null || token.length() > 8192) return Optional.empty();
            long now = Instant.now().getEpochSecond();
            // Select one verifier. An invalid RSA signature must never reach the legacy verifier.
            boolean hs = keys.isHs(token);
            Map<String, Object> claims = hs ? verifyHs(token, now) : keys.verify(token, now, false);
            if (claims == null) return Optional.empty();

            long issued = positive(claims.get("iat"));
            long exp = positive(claims.get("exp"));
            if (issued > now || exp <= now) return Optional.empty();
            String sid = (String) claims.get("sid");
            if (sid == null) {
                if (!hs || !legacyKeyAllowed || legacyAccessUntil <= now || claims.containsKey("sid")
                        || claims.containsKey("iss") || claims.containsKey("aud")
                        || claims.containsKey("token_use") || claims.containsKey("jti")) return Optional.empty();
                exp = Math.min(exp, legacyAccessUntil);
            } else if (!(isClassic(sid) || BrowserSessions.isBrowser(sid)) || !"cayley-wcs".equals(claims.get("iss"))
                    || !"wcs-admin".equals(claims.get("aud")) || !"access".equals(claims.get("token_use"))
                    || !(claims.get("jti") instanceof String jti) || jti.isBlank()
                    || BrowserSessions.isBrowser(sid) && exp - issued != 900L) {
                return Optional.empty();
            }
            if (!(claims.get("user_num") instanceof String number)
                    || !(claims.get("user_name") instanceof String name)
                    || !(claims.get("user_role") instanceof String role)) return Optional.empty();
            JwtUser user = new JwtUser(positive(claims.get(hs ? "sub" : "user_id")), number, name, role,
                    positive(claims.get("tenant_id")), positive(claims.get("userrole_id")));
            // Delegated monitor grants must expire before HS verification is disabled.
            long effectiveExpiry = hs ? keys.hsExpiry(exp) : exp;
            return Optional.of(new TokenSession(user, Math.multiplyExact(effectiveExpiry, 1000L), sid, !hs));
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    private Map<String, Object> verifyHs(String token, long now) throws Exception {
        if (!keys.acceptsHs(now)) return null;
        String[] parts = token.split("\\.", -1);
        String expected = BASE64_URL_ENCODER.encodeToString(hmac(parts[0] + "." + parts[1]));
        if (!constantTimeEquals(expected, parts[2])) return null;
        Map<String, Object> header = objectMapper.readValue(BASE64_URL_DECODER.decode(parts[0]), new TypeReference<>() {});
        if (!"JWT".equals(header.get("typ"))) return null;
        Map<String, Object> claims = objectMapper.readValue(BASE64_URL_DECODER.decode(parts[1]), new TypeReference<>() {});
        return claims.containsKey("user_id") ? null : claims;
    }

    public record TokenSession(JwtUser user, long expiresAtMillis, String sid, boolean rsaSigned) { }

    boolean acceptsDelegation(boolean rsaSigned) {
        return rsaSigned ? keys.available() : keys.acceptsHs(Instant.now().getEpochSecond());
    }

    private String sign(Map<String, Object> claims) {
        try {
            String header = BASE64_URL_ENCODER.encodeToString(
                    objectMapper.writeValueAsBytes(Map.of("alg", "HS256", "typ", "JWT")));
            String payload = BASE64_URL_ENCODER.encodeToString(objectMapper.writeValueAsBytes(claims));
            String signingInput = header + "." + payload;
            return signingInput + "." + BASE64_URL_ENCODER.encodeToString(hmac(signingInput));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to create JWT", ex);
        }
    }

    private byte[] hmac(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to sign JWT", ex);
        }
    }

    private static boolean constantTimeEquals(String left, String right) {
        byte[] leftBytes = left.getBytes(StandardCharsets.UTF_8);
        byte[] rightBytes = right.getBytes(StandardCharsets.UTF_8);
        if (leftBytes.length != rightBytes.length) {
            return false;
        }
        int result = 0;
        for (int i = 0; i < leftBytes.length; i++) {
            result |= leftBytes[i] ^ rightBytes[i];
        }
        return result == 0;
    }

    private static long positive(Object value) {
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() <= 0) {
            throw new IllegalArgumentException("Invalid WCS numeric claim");
        }
        return ((Number) value).longValue();
    }
}
