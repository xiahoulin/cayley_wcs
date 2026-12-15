package com.cayleywcs.auth;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.*;

/** A startup snapshot. Each independently deployed application owns its own key directory. */
public final class BusinessJwtKeys {
    private static final Base64.Encoder ENCODE = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODE = Base64.getUrlDecoder();
    private static final String PUBLIC_SUFFIX = ".pub.pem";
    private static final int MAX_TOKEN = 16384;
    private static final long MAX_ID = 9007199254740991L;
    private static final ObjectReader JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .readerFor(new TypeReference<Map<String,Object>>() {});
    private static final ObjectMapper WRITER = new ObjectMapper();

    private final String app;
    private final Map<String,RSAPublicKey> publicKeys;
    private final String active;
    private final PrivateKey signingKey;
    private final long hsUntil;

    private BusinessJwtKeys(String app, Map<String,RSAPublicKey> keys, String kid, PrivateKey key, long until) {
        this.app = app;
        publicKeys = Collections.unmodifiableMap(new TreeMap<>(keys));
        active = kid;
        signingKey = key;
        hsUntil = until;
    }

    public static BusinessJwtKeys legacy(String app) {
        return load(app, "HS256", "", "", 0);
    }

    public static BusinessJwtKeys load(String app, String mode, String directory, String kid, long hsUntil) {
        if (!Set.of("wms","wcs","rm").contains(app) || mode == null || directory == null || kid == null) {
            throw invalid();
        }
        if ("HS256".equals(mode)) {
            if (!directory.isEmpty() || !kid.isEmpty() || hsUntil != 0) throw invalid();
            return new BusinessJwtKeys(app, Map.of(), "", null, 0);
        }
        boolean sign = "RS256".equals(mode);
        if ((!sign && !"PUBLISH".equals(mode)) || directory.isBlank() ||
                (sign ? !validId(app,kid) : !kid.isEmpty() || hsUntil != 0) ||
                hsUntil < 0 || hsUntil > Instant.now().getEpochSecond() + 30L * 86400) {
            throw invalid();
        }
        try {
            Path root = Path.of(directory);
            if (!root.isAbsolute() || !Files.isDirectory(root)) throw invalid();
            KeyFactory rsa = KeyFactory.getInstance("RSA");
            Map<String,RSAPublicKey> keys = new HashMap<>();
            Set<BigInteger> seen = new HashSet<>();
            try (var paths = Files.newDirectoryStream(root)) {
                for (Path file : paths) {
                    String name = file.getFileName().toString();
                    if (!name.endsWith(PUBLIC_SUFFIX)) continue;
                    String id = name.substring(0,name.length() - PUBLIC_SUFFIX.length());
                    if (keys.size() >= 8 || !validId(app,id)) throw invalid();
                    byte[] der = pem(file, "PUBLIC KEY");
                    RSAPublicKey key = (RSAPublicKey) rsa.generatePublic(new X509EncodedKeySpec(der));
                    int bits = key.getModulus().bitLength();
                    if (bits < 2048 || bits > 4096 || !key.getPublicExponent().equals(BigInteger.valueOf(65537)) ||
                            !seen.add(key.getModulus()) || keys.putIfAbsent(id, key) != null) throw invalid();
                }
            }
            if (keys.isEmpty()) throw invalid();
            PrivateKey privateKey = null;
            if (sign) {
                if (!keys.containsKey(kid)) throw invalid();
                byte[] der = pem(root.resolve(kid + ".key.pem"), "PRIVATE KEY");
                try { privateKey = rsa.generatePrivate(new PKCS8EncodedKeySpec(der)); }
                finally { Arrays.fill(der, (byte)0); }
                Signature proof = Signature.getInstance("SHA256withRSA");
                byte[] challenge = UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII);
                proof.initSign(privateKey);
                proof.update(challenge);
                byte[] signed = proof.sign();
                proof.initVerify(keys.get(kid));
                proof.update(challenge);
                if (!proof.verify(signed)) throw invalid();
            }
            return new BusinessJwtKeys(app,keys,kid,privateKey,hsUntil);
        } catch (Exception failure) {
            // Avoid propagating parser diagnostics containing file contents or deployment paths.
            throw invalid();
        }
    }

    private static boolean validId(String app, String id) {
        return id.matches(app + "-[A-Za-z0-9][A-Za-z0-9_-]{0,59}");
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Invalid business JWT configuration or RSA key set");
    }

    private static byte[] pem(Path file, String type) throws Exception {
        if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 16384) throw invalid();
        String text = Files.readString(file,StandardCharsets.US_ASCII).strip();
        String start = "-----BEGIN " + type + "-----";
        String end = "-----END " + type + "-----";
        if (!text.startsWith(start) || !text.endsWith(end)) throw invalid();
        return Base64.getDecoder().decode(text.substring(start.length(),text.length()-end.length())
                .replace("\n","").replace("\r",""));
    }

    public boolean signsRsa() { return signingKey != null; }
    public boolean available() { return !publicKeys.isEmpty(); }
    public boolean acceptsHs(long nowSeconds) { return !signsRsa() || (hsUntil > 0 && nowSeconds < hsUntil); }

    /** A ticket derived from a legacy token cannot outlive its acceptance window. */
    public long hsExpiry(long exp) { return signsRsa() ? Math.min(hsUntil,exp) : exp; }

    private static String unsigned(BigInteger value) {
        byte[] raw = value.toByteArray();
        return ENCODE.encodeToString(raw[0]==0 ? Arrays.copyOfRange(raw,1,raw.length) : raw);
    }

    public Map<String,Object> jwks() {
        return Map.of("keys", publicKeys.entrySet().stream().map(entry -> Map.of(
                "kid",entry.getKey(),"kty","RSA","use","sig","alg","RS256",
                "n",unsigned(entry.getValue().getModulus()),"e",unsigned(entry.getValue().getPublicExponent())
        )).toList());
    }

    private static byte[] decode(String value) {
        byte[] bytes = DECODE.decode(value);
        if (bytes.length==0 || !ENCODE.encodeToString(bytes).equals(value)) throw new IllegalArgumentException();
        return bytes;
    }

    private static Map<String,Object> object(String segment) throws Exception {
        return JSON.readValue(StandardCharsets.UTF_8.newDecoder().decode(
                java.nio.ByteBuffer.wrap(decode(segment))).toString());
    }

    /** Algorithm dispatch only. The legacy service must still verify its own MAC and claims. */
    public boolean isHs(String token) {
        if (token == null || token.length()>MAX_TOKEN) return false;
        try {
            String[] parts = token.split("\\.",-1);
            if (parts.length!=3 || parts[1].isEmpty() || parts[2].isEmpty()) return false;
            Map<String,Object> header = object(parts[0]);
            return Map.of("alg","HS256","typ","JWT").equals(header) || Map.of("alg","HS256").equals(header);
        } catch (Exception invalid) { return false; }
    }

    private static long number(Object value) {
        if (!(value instanceof Long || value instanceof Integer)) throw new IllegalArgumentException();
        long n = ((Number)value).longValue();
        if (n <= 0 || n > MAX_ID) throw new IllegalArgumentException();
        return n;
    }

    private void contract(Map<String,Object> body, long now, boolean expiredAllowed) {
        long iat = number(body.get("iat"));
        long exp = number(body.get("exp"));
        long id = number(body.get("user_id"));
        number(body.get("tenant_id"));
        number(body.get("userrole_id"));
        if (exp<=iat || iat>now || (!expiredAllowed && now>=exp) ||
                body.containsKey("nbf") && (number(body.get("nbf"))>now || number(body.get("nbf"))>=exp) ||
                !Long.toString(id).equals(body.get("sub")) || !("cayley-"+app).equals(body.get("iss")) ||
                !(app+"-admin").equals(body.get("aud")) || !"access".equals(body.get("token_use")) ||
                !(body.get("jti") instanceof String jti) || !jti.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}") ||
                !(body.get("sid") instanceof String sid) || !sid.matches("[a-zA-Z0-9_.-]{1,128}") ||
                sid.startsWith("b2.") && (!sid.matches("b2[.][A-Za-z0-9_-]{43}") || exp-iat!=900L)) {
            throw new IllegalArgumentException();
        }
    }

    public String sign(Map<String,Object> claims) {
        if (!signsRsa()) throw invalid();
        try {
            Map<String,Object> body = new LinkedHashMap<>(claims);
            body.put("iss","cayley-"+app);
            body.put("aud",app+"-admin");
            body.put("sub",Long.toString(number(body.get("user_id"))));
            body.put("token_use","access");
            body.put("jti",UUID.randomUUID().toString());
            contract(body,number(body.get("iat")),false);
            Map<String,String> header = Map.of("alg","RS256","typ","JWT","kid",active);
            String input = ENCODE.encodeToString(WRITER.writeValueAsBytes(header)) + "."
                    + ENCODE.encodeToString(WRITER.writeValueAsBytes(body));
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(signingKey);
            signer.update(input.getBytes(StandardCharsets.US_ASCII));
            String token = input+"."+ENCODE.encodeToString(signer.sign());
            if (token.length()>MAX_TOKEN) throw invalid();
            return token;
        } catch (Exception error) {
            throw new IllegalStateException("Cannot issue business access token");
        }
    }

    /** Never select a key from a URL or a client-provided JWK. The caller checks current account and session state. */
    public Map<String,Object> verify(String token, long nowSeconds, boolean allowExpired) {
        if (!available() || token==null || token.length()>MAX_TOKEN) return null;
        try {
            String[] parts = token.split("\\.",-1);
            if (parts.length != 3) return null;
            Map<String,Object> header = object(parts[0]);
            if (!(header.get("kid") instanceof String kid) ||
                    !Map.of("alg","RS256","typ","JWT","kid",kid).equals(header)) return null;
            RSAPublicKey key = publicKeys.get(kid);
            if (key==null) return null;
            Signature sig = Signature.getInstance("SHA256withRSA");
            sig.initVerify(key);
            sig.update((parts[0]+"."+parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!sig.verify(decode(parts[2]))) return null;
            Map<String,Object> claims = object(parts[1]);
            contract(claims,nowSeconds,allowExpired);
            return claims;
        } catch (Exception invalid) { return null; }
    }
}
