package com.cayleywcs.auth;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/** Opt-in same-origin browser sessions. One Redis record per login, no process-local fallback. */
@Component
public class BrowserSessions {
    static final String APP = "wcs";
    static final String REFRESH = "__Host-" + APP + "-refresh";
    static final String DEVICE = "__Host-" + APP + "-device";
    static final long IDLE = 7L * 86400, MAX = 30L * 86400, RETRY = 20;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Stored only in the server-side session. Missing origin metadata denotes a local login. */
    public record Federation(long memberId, long version, String sessionId, String fingerprint) {
        public Federation {
            if (memberId <= 0 || version <= 0 || sessionId == null || sessionId.isBlank()
                    || fingerprint == null || !fingerprint.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid WCS SSO session");
            }
        }
    }
    public record Key(long tenantId, long userId, String sid,
                      @JsonInclude(JsonInclude.Include.NON_NULL) Federation sso) {
        public Key(long tenantId, long userId, String sid) { this(tenantId, userId, sid, null); }
    }
    public record Subject(long tenantId, long userId, String revision, Map<String,Object> profile,
                          Function<String,String> issue, Federation sso) {
        public Subject(long tenantId, long userId, String revision, Map<String,Object> profile,
                       Function<String,String> issue) {
            this(tenantId, userId, revision, profile, issue, null);
        }
    }
    private record State(Key key, String revision, String device, long started, long activity, long generation,
                         String current, String previous, String request, long retryUntil, String sealed,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String logout) {
        long deadline() { return Math.min(activity + IDLE, started + MAX); }
        State touch(long now) {
            return new State(key,revision,device,started,Math.max(now,activity),generation,
                    current,previous,request,retryUntil,sealed,logout);
        }
    }
    private record Proof(String sid, String digest, String device) {}
    private record Grant(String secret, String access) {}

    public static final class Failure extends RuntimeException {
        private final int status;
        private final String code;
        Failure(int status, String code) {
            super(code);
            this.status = status;
            this.code = code;
        }
        public int status() { return status; }
        public String code() { return code; }
    }
    private static Failure invalid() { return new Failure(401,"session_invalid"); }
    private static Failure unavailable() { return new Failure(503,"session_unavailable"); }
    private static Failure conflict() { return new Failure(409,"session_changed"); }

    interface Store {
        String get(String id);
        boolean swap(String id, String prior, String next, long deadline);
        void delete(String id);
    }

    // The compare, write and expiry are one Redis operation. A lost reply is resolved
    // using the request ID in the same record. A deleted login cannot be recreated.
    private static final DefaultRedisScript<Long> SWAP = new DefaultRedisScript<>("""
        local current = redis.call('GET', KEYS[1])
        if ARGV[1] == '' then
            if current then return 0 end
        elseif not current or current ~= ARGV[1] then return 0 end
        if tonumber(redis.call('TIME')[1]) >= tonumber(ARGV[3]) then return 0 end
        redis.call('SET', KEYS[1], ARGV[2], 'EXAT', ARGV[3])
        return 1
        """,Long.class);

    private final Store store;
    private final Clock clock;
    private final String origin;

    @Autowired
    public BrowserSessions(ObjectProvider<StringRedisTemplate> provider,
                           @Value("${CAYLEYWCS_BROWSER_ORIGIN:}") String origin) {
        this(new Store() {
            private StringRedisTemplate redis() {
                StringRedisTemplate redis = provider.getIfAvailable();
                if (redis == null) throw unavailable();
                return redis;
            }
            public String get(String id) { return redis().opsForValue().get(id); }
            public boolean swap(String id, String prior, String next, long deadline) {
                Long result = redis().execute(SWAP,List.of(id),prior,next,Long.toString(deadline));
                if (result == null) throw unavailable();
                return result == 1L;
            }
            public void delete(String id) {
                if (redis().delete(id) == null) throw unavailable();
            }
        }, Clock.systemUTC(), origin);
    }

    BrowserSessions(Store store, Clock clock, String origin) {
        this.store = store;
        this.clock = clock;
        this.origin = origin;
        validateOrigin(origin);
    }

    static void validateOrigin(String origin) {
        if (!origin.isEmpty()) {
            URI value = URI.create(origin);
            if (!"https".equals(value.getScheme()) || value.getHost()==null || value.getUserInfo()!=null
                    || !origin.equals("https://"+value.getRawAuthority()) || value.getPort()==0
                    || value.getPort()>65535 || origin.endsWith(":"))
                throw new IllegalArgumentException("Expected a single HTTPS browser origin");
        }
    }

    public static boolean isBrowser(String sid) {
        return sid != null && sid.matches("b2[.][A-Za-z0-9_-]{43}");
    }
    private static String id(String sid) {
        if (!isBrowser(sid)) throw invalid();
        return APP + ":browser:v2:" + sid;
    }
    private long now() { return clock.instant().getEpochSecond(); }
    private static byte[] nonce(int length) {
        byte[] out = new byte[length];
        RANDOM.nextBytes(out);
        return out;
    }
    private static String random() { return ENCODER.encodeToString(nonce(32)); }
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static byte[] hash(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes(value)); }
        catch (Exception e) { throw unavailable(); }
    }
    private static String digest(String value) { return ENCODER.encodeToString(hash(value)); }
    private static boolean same(String a,String b) {
        return a!=null && b!=null && MessageDigest.isEqual(bytes(a),bytes(b));
    }

    private String begin(HttpServletRequest req, HttpServletResponse res) {
        res.setHeader("Cache-Control","no-store");
        if (origin.isEmpty()) throw new Failure(404,"session_disabled");
        if (!"POST".equals(req.getMethod()) || !origin.equals(req.getHeader("Origin"))
                || Collections.list(req.getHeaders("Origin")).size()!=1)
            throw new Failure(403,"origin_denied");
        String request = req.getHeader("X-Session-Request");
        if (request==null || !request.matches("[a-f0-9]{32}")
                || Collections.list(req.getHeaders("X-Session-Request")).size()!=1
                || req.getQueryString()!=null || req.getHeader("Authorization")!=null)
            throw new Failure(400,"session_request_invalid");
        return digest(request);
    }

    private static Proof proof(HttpServletRequest req) {
        String refresh = null, device = null;
        Cookie[] cookies = req.getCookies();
        if (cookies!=null) for (Cookie cookie : cookies) {
            if (REFRESH.equals(cookie.getName())) {
                if (refresh!=null) throw invalid();
                refresh = cookie.getValue();
            }
            if (DEVICE.equals(cookie.getName())) {
                if (device!=null) throw invalid();
                device = cookie.getValue();
            }
        }
        if (refresh==null || !refresh.matches("b2[.][A-Za-z0-9_-]{43}[.][A-Za-z0-9_-]{43}")
                || device==null || !device.matches("[A-Za-z0-9_-]{43}")) throw invalid();
        // A background tab can have a stale login while cookies already belong to a new account.
        String sid = req.getHeader("X-Session-Sid");
        if (!isBrowser(sid) || Collections.list(req.getHeaders("X-Session-Sid")).size()!=1
                || !same(sid,refresh.substring(0,46))) throw invalid();
        return new Proof(sid,digest(refresh.substring(47)),device);
    }

    private static void cookie(HttpServletResponse res, String name, String value, long ttl) {
        res.addHeader("Set-Cookie",ResponseCookie.from(name,value).httpOnly(true).secure(true)
                .path("/").sameSite("Strict").maxAge(ttl).build().toString());
    }

    private String read(String sid) {
        String key = id(sid);
        try { return store.get(key); }
        catch (RuntimeException e) { throw unavailable(); }
    }
    private State state(String raw, String sid) {
        if (raw==null) return null;
        State s;
        try {
            s = JSON.readValue(raw,State.class);
            if (!sid.equals(s.key.sid) || s.key.tenantId<=0 || s.key.userId<=0 || s.generation<1
                    || s.revision.isBlank() || s.current.isBlank() || s.device.isBlank()
                    || s.started<=0 || s.activity<s.started) throw unavailable();
        } catch (Exception e) { throw unavailable(); }
        return s.deadline()>now() ? s : null;
    }
    private boolean swap(String prior, State s) {
        try { return store.swap(id(s.key.sid),prior,JSON.writeValueAsString(s),s.deadline()); }
        catch (Exception e) { throw unavailable(); }
    }

    // Cache exactly the winning pair for a short idempotent retry. Neither the
    // cookie secret nor the access JWT is in plaintext in Redis. The encryption
    // key requires the independent, high-entropy device cookie, never its digest.
    private static Cipher cipher(int mode, String device, byte[] nonce, String sid, long generation, String request)
            throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode,new SecretKeySpec(hash("replay/"+APP+"/"+device),"AES"),new GCMParameterSpec(128,nonce));
        cipher.updateAAD(bytes(sid+":"+generation+":"+request));
        return cipher;
    }
    private static String seal(Grant grant, Proof proof, long generation, String request) {
        try {
            byte[] nonce = nonce(12);
            Cipher c = cipher(Cipher.ENCRYPT_MODE,proof.device,nonce,proof.sid,generation,request);
            return ENCODER.encodeToString(nonce)+ENCODER.encodeToString(c.doFinal(JSON.writeValueAsBytes(grant)));
        } catch (Exception e) { throw unavailable(); }
    }
    private static Grant reopen(State s, Proof proof) {
        try {
            var decoder = Base64.getUrlDecoder();
            Cipher c = cipher(Cipher.DECRYPT_MODE,proof.device,decoder.decode(s.sealed.substring(0,16)),
                    proof.sid,s.generation,s.request);
            Grant grant = JSON.readValue(c.doFinal(decoder.decode(s.sealed.substring(16))),Grant.class);
            if (!same(s.current,digest(grant.secret))) throw unavailable();
            return grant;
        } catch (Exception e) { throw unavailable(); }
    }

    // A separate device-derived key protects the original IdP grant for this WCS login only.
    // Cookie rotation changes neither the device secret nor the immutable fields in the AAD.
    private static Cipher logoutCipher(int mode, Key key, String device, byte[] nonce) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode,new SecretKeySpec(hash("oidc-logout/"+APP+"/"+device),"AES"),
                new GCMParameterSpec(128,nonce));
        cipher.updateAAD(JSON.writeValueAsBytes(List.of(APP,key.sid,key.tenantId,key.userId,key.sso.fingerprint,
                key.sso.memberId,key.sso.version,key.sso.sessionId)));
        return cipher;
    }

    private static String sealLogout(Key key, String device, String token) {
        if (key.sso == null || token == null) return null;
        try {
            byte[] iv = nonce(12);
            Cipher cipher = logoutCipher(Cipher.ENCRYPT_MODE,key,device,iv);
            return ENCODER.encodeToString(iv)+ENCODER.encodeToString(cipher.doFinal(bytes(token)));
        } catch (Exception ignored) { throw unavailable(); }
    }

    private static String openLogout(State s, String device) {
        if (s.logout == null) return null; // Sessions created before server-side logout have no hint.
        try {
            var decoder = Base64.getUrlDecoder();
            Cipher cipher = logoutCipher(Cipher.DECRYPT_MODE,s.key,device,decoder.decode(s.logout.substring(0,16)));
            byte[] clear = cipher.doFinal(decoder.decode(s.logout.substring(16)));
            return new String(clear,StandardCharsets.UTF_8);
        } catch (Exception ignored) { return null; }
    }

    private Map<String,Object> deliver(HttpServletResponse res, Subject user, State s, Grant grant) {
        long ttl = s.started + MAX - now();
        if (ttl<=0 || s.deadline()<=now()) throw invalid();
        Map<String,Object> data = new LinkedHashMap<>(user.profile);
        data.remove("refresh_token");
        data.put("access_token",grant.access);
        data.put("expire",15);
        data.put("session_version",2);
        if (s.key.sso()!=null) data.put("auth_source","SSO");
        data.put("generation",s.generation);
        data.put("idle_expires_at",s.deadline());
        data.put("absolute_expires_at",s.started+MAX);
        cookie(res,REFRESH,s.key.sid+"."+grant.secret,ttl);
        return data;
    }

    public Map<String,Object> login(HttpServletRequest req, HttpServletResponse res, Supplier<Subject> authenticate) {
        return login(req,res,authenticate,null);
    }

    Map<String,Object> login(HttpServletRequest req, HttpServletResponse res, Supplier<Subject> authenticate,
                             String idToken) {
        begin(req,res);
        Subject user = authenticate.get();
        if (user==null || user.tenantId<=0 || user.userId<=0 || user.revision==null || user.revision.isBlank())
            throw invalid();
        String device = random(), sid = "b2."+random();
        Grant grant = new Grant(random(),user.issue.apply(sid));
        long start = now();
        Key key = new Key(user.tenantId,user.userId,sid,user.sso);
        State first = new State(key,user.revision,digest(device),start,start,
                1,digest(grant.secret),"","",0,"",sealLogout(key,device,idToken));
        if (!swap("",first)) throw unavailable();
        cookie(res,DEVICE,device,MAX);
        return deliver(res,user,first,grant);
    }

    private State bound(String raw, Proof proof) {
        State s = state(raw,proof.sid);
        if (s==null || !same(s.device,digest(proof.device))) throw invalid();
        if (!same(s.current,proof.digest) && !(now()<s.retryUntil && same(s.previous,proof.digest)))
            throw invalid();
        return s;
    }

    public Map<String,Object> refresh(HttpServletRequest req, HttpServletResponse res, Function<Key,Subject> reload) {
        String request = begin(req,res);
        Proof proof = proof(req);
        for (int i=0;i<4;i++) {
            String raw = read(proof.sid);
            State s = bound(raw,proof);
            boolean retry = same(request,s.request);
            if (!retry && !same(proof.digest,s.current)) throw conflict();
            if (retry && now()>=s.retryUntil) throw conflict();
            Subject user = reload.apply(s.key);
            if (user==null || s.key.tenantId!=user.tenantId || s.key.userId!=user.userId
                    || !Objects.equals(s.key.sso,user.sso) || !same(s.revision,user.revision)) {
                revoke(proof.sid);
                throw invalid();
            }
            if (retry) {
                if (!raw.equals(read(proof.sid))) continue;
                if (now()>=s.retryUntil) throw conflict();
                return deliver(res,user,s,reopen(s,proof));
            }
            if (s.deadline()<=now()) throw invalid();
            Grant grant = new Grant(random(),user.issue.apply(proof.sid));
            long generation = s.generation+1;
            State next = new State(s.key,s.revision,s.device,s.started,s.activity,generation,
                    digest(grant.secret),s.current,request,now()+RETRY,seal(grant,proof,generation,request),s.logout);
            if (swap(raw,next)) return deliver(res,user,next,grant);
        }
        throw conflict();
    }

    public void logout(HttpServletRequest req, HttpServletResponse res, Consumer<Key> onLogout) {
        begin(req,res);
        Proof proof = proof(req);
        State s = bound(read(proof.sid),proof);
        onLogout.accept(s.key);
        revoke(proof.sid);
        cookie(res,REFRESH,"",0);
        cookie(res,DEVICE,"",0);
    }

    String logoutSso(HttpServletRequest req, HttpServletResponse res, Function<Key,Subject> reload,
                     String issuer, Consumer<String> notifyProvider) {
        begin(req,res);
        Proof proof = proof(req);
        String raw = read(proof.sid);
        State s = bound(raw,proof);
        if (!same(proof.digest,s.current)) throw invalid(); // A previous retry cookie cannot log out the family.
        if (s.key.sso==null) throw new Failure(403,"sso_required");
        Subject user = reload.apply(s.key);
        if (user==null || s.key.tenantId!=user.tenantId || s.key.userId!=user.userId
                || !s.key.sso.equals(user.sso) || !same(s.revision,user.revision)) throw invalid();
        if (s.deadline()<=now() || !raw.equals(read(proof.sid))) throw conflict();

        String marker = revocationKey(issuer, s.key.sso.sessionId);
        boolean claimed;
        try { claimed = store.swap(marker,"","local",now()+MAX+3600); }
        catch (RuntimeException ignored) { throw unavailable(); }
        if (!claimed) throw invalid();
        revoke(proof.sid);
        cookie(res,REFRESH,"",0);
        cookie(res,DEVICE,"",0);
        String hint = openLogout(s,proof.device);
        if (hint == null) return "LOCAL_ONLY";
        notifyProvider.accept(hint);
        // A redirect or a successful HTTP status does not prove that this session was ended.
        // Only the independently verified backchannel may upgrade the durable local denial.
        String evidence;
        try { evidence = store.get(marker); }
        catch (RuntimeException ignored) { throw unavailable(); }
        if ("1".equals(evidence)) return "NOTIFIED";
        if (!"local".equals(evidence)) throw unavailable();
        return "LOCAL_ONLY";
    }

    // All nodes consult the same marker. Do not store an IdP session value, token or account in the key.
    private static String revocationKey(String issuer, String sessionId) {
        return APP + ":oidc:revoked:" + digest(issuer + "\n" + sessionId);
    }

    void revokeSso(String issuer, String sessionId) {
        String key = revocationKey(issuer, sessionId);
        long deadline = now() + MAX + 3600; // Cover all 30-day sessions and allow for clock drift.
        try {
            if (!store.swap(key, "", "1", deadline) && !store.swap(key, "local", "1", deadline)
                    && !store.swap(key, "1", "1", deadline)) throw unavailable();
        } catch (RuntimeException ignored) { throw unavailable(); }
    }

    void requireSsoActive(String issuer, String sessionId) {
        String value;
        try { value = store.get(revocationKey(issuer, sessionId)); }
        catch (RuntimeException ignored) { throw unavailable(); }
        if (value != null) throw invalid();
    }

    public void revoke(String sid) {
        String key = id(sid);
        try { store.delete(key); }
        catch (RuntimeException e) { throw unavailable(); }
    }

    Key sessionKey(String sid) {
        if (origin.isEmpty() || !isBrowser(sid)) return null;
        State session = state(read(sid), sid);
        return session == null ? null : session.key;
    }

    public boolean active(Key key, String revision) { return check(key,revision,false); }
    public boolean touch(Key key, String revision) { return check(key,revision,true); }

    private boolean check(Key key, String revision, boolean touch) {
        if (origin.isEmpty() || key==null || !isBrowser(key.sid)) return false;
        for (int i=0;i<4;i++) {
            String raw = read(key.sid);
            State s = state(raw,key.sid);
            if (s==null || !s.key.equals(key)) return false;
            if (!same(s.revision,revision)) {
                revoke(key.sid);
                return false;
            }
            if (!touch) return true;
            long time = now();
            if (time>=s.deadline()) return false;
            if (time<=s.activity || swap(raw,s.touch(time))) return true;
        }
        return false;
    }
}
