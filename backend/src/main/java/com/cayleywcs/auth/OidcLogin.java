package com.cayleywcs.auth;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** Keycloak public client. The browser never receives provider credentials or the PKCE verifier. */
@Component
public final class OidcLogin {
    private static final String PROTOCOL = "/protocol/openid-connect/";
    private static final Duration TTL = Duration.ofMinutes(5);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final LoginPolicy policy;
    private final Attempts attempts;
    private final Provider provider;
    private final Clock clock;

    public record Identity(String issuer,String subject,String sessionId,String username,long tenantId,
                           @com.fasterxml.jackson.annotation.JsonIgnore String idToken) {
        Identity(String issuer,String subject,String sessionId,String username,long tenantId) {
            this(issuer,subject,sessionId,username,tenantId,null);
        }
        @Override public String toString() { return "Verified OIDC identity"; }
    }
    public static final class Failure extends RuntimeException {
        private final int status;
        private Failure(int status,String reason) { super(reason); this.status = status; }
        public int status() { return status; }
        public String code() { return getMessage(); }
    }
    private static Failure invalid() { return new Failure(401,"sso_invalid"); }
    private static Failure unavailable() { return new Failure(503,"sso_unavailable"); }
    private static void require(boolean condition) { if (!condition) throw invalid(); }
    interface Attempts {
        boolean save(String key,String value);
        String take(String key);
    }
    interface Provider {
        JsonNode token(String form);
        JsonNode keys();
        void logout(String form);
    }

    @Autowired
    public OidcLogin(LoginPolicy policy,ObjectProvider<StringRedisTemplate> redis) {
        this(policy,new Attempts() {
            public boolean save(String key,String value) {
                return Boolean.TRUE.equals(redis.getObject().opsForValue().setIfAbsent(key,value,TTL));
            }
            public String take(String key) {
                return redis.getObject().opsForValue().getAndDelete(key);
            }
        },policy.configuredSso() ? new Keycloak(policy.issuer()) : null,Clock.systemUTC());
    }

    OidcLogin(LoginPolicy policy,Attempts attempts,Provider provider,Clock clock) {
        this.policy=policy;
        this.attempts=attempts;
        this.provider=provider;
        this.clock=clock;
    }

    private static final class Keycloak implements Provider {
        private final String base;
        private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        Keycloak(String issuer) { base = issuer+PROTOCOL; }
        public JsonNode token(String form) {
            return send(HttpRequest.newBuilder(URI.create(base+"token"))
                    .header("Content-Type","application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form)),true);
        }
        public JsonNode keys() {
            return send(HttpRequest.newBuilder(URI.create(base+"certs")).GET(),false);
        }
        public void logout(String form) {
            // This client has no CookieHandler and never follows the provider's Location header.
            try {
                var request = HttpRequest.newBuilder(URI.create(base+"logout"))
                        .header("Content-Type","application/x-www-form-urlencoded")
                        .timeout(Duration.ofSeconds(5))
                        .POST(HttpRequest.BodyPublishers.ofString(form)).build();
                client.send(request,HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.discarding(),131072));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (java.io.IOException ignored) {
                // HTTP status or transport success is not evidence of a signed backchannel notification.
            }
        }
        private JsonNode send(HttpRequest.Builder request,boolean exchange) {
            try {
                var response = client.send(request.header("Accept","application/json")
                                .timeout(Duration.ofSeconds(6)).build(),
                        HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(),131072));
                if (exchange && (response.statusCode()==400 || response.statusCode()==401)) throw invalid();
                if (response.statusCode()!=200) throw unavailable();
                return object(response.body());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw unavailable();
            } catch (Failure refused) { throw refused; }
            catch (Exception ignored) { throw unavailable(); }
        }
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
    private static byte[] decode(String input) {
        byte[] bytes = Base64.getUrlDecoder().decode(input);
        require(bytes.length>0 && encode(bytes).equals(input));
        return bytes;
    }
    private static String random() {
        byte[] bytes=new byte[32];
        RANDOM.nextBytes(bytes);
        return encode(bytes);
    }
    private static byte[] sha(String raw) {
        try { return MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)); }
        catch (NoSuchAlgorithmException ignored) { throw unavailable(); }
    }
    private static String form(Map<String,String> params) {
        return params.entrySet().stream().map(e->e.getKey()+"="+URLEncoder.encode(e.getValue(),StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }
    private static JsonNode object(byte[] bytes) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            JsonNode value=JSON.readTree(text);
            require(value!=null && value.isObject());
            return value;
        } catch (Exception ignored) { throw invalid(); }
    }
    private static String field(JsonNode object,String key,int max) {
        String text=object.path(key).textValue();
        require(text!=null && !text.isBlank() && text.length()<=max && text.equals(text.strip())
                && text.codePoints().noneMatch(Character::isISOControl));
        return text;
    }
    private static long seconds(JsonNode json,String key) {
        var value=json.path(key);
        require(value.isIntegralNumber() && value.canConvertToLong() && value.longValue()>0);
        return value.longValue();
    }
    private String binding(HttpServletRequest request) {
        if (!policy.sso()) throw new Failure(404,"sso_disabled");
        if (!"POST".equals(request.getMethod()) || !policy.origin().equals(request.getHeader("Origin"))
                || Collections.list(request.getHeaders("Origin")).size()!=1)
            throw new Failure(403,"origin_denied");
        String tab=request.getHeader("X-Session-Request");
        if (tab==null || !tab.matches("[a-f0-9]{32}") ||
                Collections.list(request.getHeaders("X-Session-Request")).size()!=1 ||
                request.getQueryString()!=null || request.getHeader("Authorization")!=null ||
                request.getHeader("X-Session-Sid")!=null)
            throw new Failure(400,"sso_request_invalid");
        return LoginPolicy.APP+":oidc:attempt:"+policy.fingerprint()+":"
                +encode(sha(tab))+":";
    }

    public Map<String,Object> start(HttpServletRequest req) {
        String prefix=binding(req);
        String state=random(), verifier=random(), nonce=random();
        try {
            if (!attempts.save(prefix+encode(sha(state)),nonce+"."+verifier)) throw unavailable();
        } catch (RuntimeException ignored) { throw unavailable(); }
        String query=form(Map.of("client_id",policy.clientId(),"response_type","code","scope","openid profile",
                "redirect_uri",policy.redirectUri(),"state",state,"nonce",nonce,
                "code_challenge",encode(sha(verifier)),"code_challenge_method","S256"));
        return Map.of("authorization_url",policy.issuer()+PROTOCOL+"auth?"+query,"expires_in",TTL.toSeconds());
    }

    public Identity complete(HttpServletRequest req,byte[] body) {
        String prefix=binding(req);
        if (body==null || body.length>8192) throw new Failure(400,"sso_request_invalid");
        JsonNode input=object(body);
        require(input.size()==3 && policy.issuer().equals(field(input,"iss",512)));
        String state=field(input,"state",43), code=field(input,"code",2048);
        require(state.matches("[a-zA-Z0-9_-]{43}") && code.matches("[A-Za-z0-9._~-]+"));
        String attempt;
        try { attempt=attempts.take(prefix+encode(sha(state))); }
        catch (RuntimeException ignored) { throw unavailable(); }
        require(attempt!=null && attempt.matches("[a-zA-Z0-9_-]{43}[.][a-zA-Z0-9_-]{43}"));
        String form=form(Map.of("grant_type","authorization_code","client_id",policy.clientId(),
                "redirect_uri",policy.redirectUri(),"code",code,"code_verifier",attempt.substring(44)));
        JsonNode tokens=provider.token(form);
        return verify(field(tokens,"id_token",32768),attempt.substring(0,43),tokens,code);
    }

    // Keycloak's configured realm is the only key source. Do not follow token-provided URLs.
    private PublicKey publicKey(String kid) throws GeneralSecurityException {
        JsonNode keys;
        try {
            keys=provider.keys().path("keys");
            if (!keys.isArray() || keys.isEmpty() || keys.size()>64) throw unavailable();
        } catch (RuntimeException ignored) { throw unavailable(); }
        JsonNode selected=null;
        for (JsonNode key:keys) {
            if (kid.equals(key.path("kid").textValue())) {
                require(selected==null);
                selected=key;
            }
        }
        require(selected!=null && "RSA".equals(field(selected,"kty",12))
                && "sig".equals(field(selected,"use",8)) && "RS256".equals(field(selected,"alg",16))
                && !selected.has("d") && "AQAB".equals(field(selected,"e",8)));
        byte[] modulus=decode(field(selected,"n",690));
        BigInteger n=new BigInteger(1,modulus);
        require(modulus[0]!=0 && n.bitLength()>=2048 && n.bitLength()<=4096);
        return KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(n,BigInteger.valueOf(65537)));
    }

    private JsonNode verifiedClaims(String token, boolean logout) {
        try {
            require(token!=null && token.length()<=32768 && token.matches("[a-zA-Z0-9_-]+[.][a-zA-Z0-9_-]+[.][a-zA-Z0-9_-]+"));
            String[] parts=token.split("\\.",-1);
            require(parts.length==3);
            JsonNode header=object(decode(parts[0]));
            String kid=field(header,"kid",128);
            String type=field(header,"typ",32);
            require(header.size()==3 && "RS256".equals(field(header,"alg",16))
                    && ("JWT".equals(type) || (logout && "logout+jwt".equals(type))) && kid.matches("[a-zA-Z0-9_-]+"));
            Signature sig=Signature.getInstance("SHA256withRSA");
            sig.initVerify(publicKey(kid));
            sig.update((parts[0]+"."+parts[1]).getBytes(StandardCharsets.US_ASCII));
            require(sig.verify(decode(parts[2])));
            JsonNode claims=object(decode(parts[1]));
            require(policy.issuer().equals(field(claims,"iss",512)));
            JsonNode aud=claims.path("aud");
            require(policy.clientId().equals(aud.textValue()) ||
                    (aud.isArray() && aud.size()==1 && policy.clientId().equals(aud.get(0).textValue())));
            if (claims.has("nbf")) require(seconds(claims,"nbf")<=clock.instant().getEpochSecond());
            return claims;
        } catch (Failure refused) { throw refused; }
        catch (Exception ignored) { throw invalid(); }
    }

    String logoutSession(String token) {
        if (!policy.sso()) throw new Failure(404,"sso_disabled");
        JsonNode claims=verifiedClaims(token,true);
        long now=clock.instant().getEpochSecond(), issued=seconds(claims,"iat");
        require(issued>=now-TTL.toSeconds() && issued<=now+30 && !claims.has("nonce"));
        if (claims.has("exp")) require(seconds(claims,"exp")>Math.max(issued,now));
        if (claims.has("azp")) require(policy.clientId().equals(field(claims,"azp",128)));
        field(claims,"jti",255);
        JsonNode events=claims.path("events");
        JsonNode event=events.path("http://schemas.openid.net/event/backchannel-logout");
        require(events.isObject() && events.size()==1 && event.isObject() && event.isEmpty());
        return field(claims,"sid",255);
    }

    void endSession(String idToken) {
        if (!policy.sso()) return;
        String data=form(Map.of("client_id",policy.clientId(),"id_token_hint",idToken,
                "post_logout_redirect_uri",policy.origin()+"/wcs/"));
        try { provider.logout(data); }
        catch (RuntimeException ignored) { /* The local revocation remains in force. */ }
    }

    private Identity verify(String token,String nonce,JsonNode tokens,String code) {
        try {
            JsonNode claims=verifiedClaims(token,false);
            long now=clock.instant().getEpochSecond(), issued=seconds(claims,"iat"), expiry=seconds(claims,"exp");
            require("ID".equals(field(claims,"typ",16))
                    && policy.clientId().equals(field(claims,"azp",128))
                    && nonce.equals(field(claims,"nonce",128)) && now<expiry && issued<expiry
                    && issued<=now+30 && issued>=now-TTL.toSeconds()-30);
            if (claims.has("at_hash")) require(field(claims,"at_hash",64).equals(
                    encode(Arrays.copyOf(sha(field(tokens,"access_token",65536)),16))));
            if (claims.has("c_hash")) require(field(claims,"c_hash",64).equals(encode(Arrays.copyOf(sha(code),16))));
            String subject=field(claims,"sub",255);
            require(subject.matches("[!-~]+"));
            String username=claims.has("preferred_username") ? field(claims,"preferred_username",255) : subject;
            return new Identity(policy.issuer(),subject,field(claims,"sid",255),username,policy.tenantId(),token);
        } catch (Failure refused) { throw refused; }
        catch (Exception ignored) { throw invalid(); }
    }
}
