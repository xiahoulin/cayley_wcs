package com.cayleywcs.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.util.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class BusinessJwtKeysTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();
    private static KeyPair first, second;
    @TempDir Path dir;

    @BeforeAll static void init() throws Exception {
        KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(2048);
        first = rsa.generateKeyPair();
        second = rsa.generateKeyPair();
    }

    private void write(String id, KeyPair pair, boolean withPrivate) throws Exception {
        Files.writeString(dir.resolve(id+".pub.pem"), pem(pair.getPublic(),"PUBLIC KEY"));
        if (withPrivate) Files.writeString(dir.resolve(id+".key.pem"), pem(pair.getPrivate(),"PRIVATE KEY"));
    }
    private static String pem(Key key, String kind) {
        return "-----BEGIN "+kind+"-----\n"+Base64.getMimeEncoder().encodeToString(key.getEncoded())
                +"\n-----END "+kind+"-----\n";
    }
    private BusinessJwtKeys keys(String active) {
        return BusinessJwtKeys.load("wms",active.isEmpty()?"PUBLISH":"RS256",dir.toString(),active,0);
    }
    private static Map<String,Object> claims() {
        return new LinkedHashMap<>(Map.of("user_id",5,"tenant_id",7,"userrole_id",3,
                "sid","b2."+"x".repeat(43),"iat",1000,"exp",1900,"user_name","仓管"));
    }
    private static String forge(String header, String payload, KeyPair pair) throws Exception {
        String input = URL.encodeToString(header.getBytes(StandardCharsets.UTF_8))+"."
                + URL.encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        Signature sign = Signature.getInstance("SHA256withRSA");
        sign.initSign(pair.getPrivate());
        sign.update(input.getBytes(StandardCharsets.US_ASCII));
        return input+"."+URL.encodeToString(sign.sign());
    }

    @Test void defaultSignsNoRsaAndHeaderDispatchDoesNotConferIdentity() {
        var old = BusinessJwtKeys.legacy("wms");
        assertFalse(old.available());
        assertFalse(old.signsRsa());
        assertTrue(old.acceptsHs(300));
        assertEquals(310,old.hsExpiry(310));
        assertThrows(IllegalStateException.class,()->old.sign(claims()));
        assertNull(old.verify("x.y.z",1,false));
        for (String header : List.of("{\"alg\":\"HS256\"}","{\"typ\":\"JWT\",\"alg\":\"HS256\"}")) {
            String token = URL.encodeToString(header.getBytes(StandardCharsets.UTF_8))+".e30.AA";
            assertTrue(old.isHs(token));
            assertNull(old.verify(token,300,false));
        }
        for (String header : List.of("{\"alg\":\"none\"}","{\"alg\":\"HS256\",\"kid\":\"wms-a\"}",
                "{\"alg\":\"HS256\",\"alg\":\"HS256\"}","{\"typ\":null,\"alg\":\"HS256\"}")) {
            assertFalse(old.isHs(URL.encodeToString(header.getBytes(StandardCharsets.UTF_8))+".e30.AA"));
        }
    }

    @Test void publicOnlySnapshotValidatesTokensWithoutHoldingThePrivateKey() throws Exception {
        write("wms-a",first,false);
        BusinessJwtKeys published = keys("");
        assertFalse(published.signsRsa());
        assertTrue(published.available());
        assertThrows(IllegalStateException.class,()->published.sign(claims()));
        assertThrows(IllegalStateException.class,()->keys("wms-a"));
        write("wms-a",first,true);
        String jwt = keys("wms-a").sign(claims());
        assertFalse(published.isHs(jwt));
        Map<String,Object> result = published.verify(jwt,1000,false);
        assertEquals("5",result.get("sub"));
        assertEquals(5,result.get("user_id"));
        assertEquals("cayley-wms",result.get("iss"));
        assertEquals("wms-admin",result.get("aud"));
        assertEquals("仓管",result.get("user_name"));
        assertEquals("access",result.get("token_use"));
        assertNull(published.verify(jwt,999,false));
        assertNull(published.verify(jwt,1900,false));
        assertNotNull(published.verify(jwt,1900,true));
        assertNull(published.verify(jwt,999,true));
    }

    @Test void jwksContainsOnlyPublicParametersAndUsesUnsignedEncoding() throws Exception {
        write("wms-b",second,false);
        write("wms-a",first,true);
        var published = JSON.valueToTree(keys("wms-a").jwks());
        assertEquals(1,published.size());
        assertEquals(2,published.path("keys").size());
        var key = published.path("keys").get(0);
        assertEquals(6,key.size());
        assertEquals("wms-a",key.path("kid").textValue());
        assertEquals("sig",key.path("use").textValue());
        assertEquals("RSA",key.path("kty").textValue());
        assertEquals("RS256",key.path("alg").textValue());
        assertEquals("AQAB",key.path("e").textValue());
        byte[] modulus = Base64.getUrlDecoder().decode(key.path("n").textValue());
        assertEquals(256,modulus.length);
        assertEquals(((RSAPublicKey)first.getPublic()).getModulus(),new BigInteger(1,modulus));
    }

    @Test void publicationRollAndRevocationDoNotChangeImmutableSnapshots() throws Exception {
        write("wms-a",first,true);
        var earlier = keys("wms-a");
        String a = earlier.sign(claims());
        write("wms-b",second,true);
        var overlapping = keys("wms-b");
        String b = overlapping.sign(claims());
        assertNull(earlier.verify(b,1500,false));
        assertNotNull(overlapping.verify(a,1500,false));
        assertNotNull(overlapping.verify(b,1500,false));
        Files.delete(dir.resolve("wms-a.pub.pem"));
        var retired = keys("wms-b");
        assertNull(retired.verify(a,1500,false));
        assertNotNull(retired.verify(b,1500,false));
        assertNotNull(overlapping.verify(a,1500,false));
    }

    @Test void oldAcceptanceStopsAtAbsoluteBoundaryAndDoesNotStartAgain() throws Exception {
        write("wms-a",first,true);
        var bridge = BusinessJwtKeys.load("wms","RS256",dir.toString(),"wms-a",1700);
        assertTrue(bridge.acceptsHs(1699));
        assertFalse(bridge.acceptsHs(1700));
        assertFalse(bridge.acceptsHs(2000));
        assertEquals(1700,bridge.hsExpiry(1800));
        assertEquals(1300,bridge.hsExpiry(1300));
        assertFalse(keys("wms-a").acceptsHs(1500));
        for (long value : new long[]{-1,Long.MAX_VALUE}) {
            assertThrows(IllegalStateException.class,()->BusinessJwtKeys.load("wms","RS256",dir.toString(),"wms-a",value));
        }
    }

    @Test void evenCorrectlySignedAmbiguitiesOrForeignClaimsAreRejected() throws Exception {
        write("wms-a",first,true);
        var keys = keys("wms-a");
        Map<String,Object> good = keys.verify(keys.sign(claims()),1001,false);
        String header = "{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"wms-a\"}";
        String body = JSON.writeValueAsString(good);
        assertNotNull(keys.verify(forge(header,body,first),1001,false));
        for (String field : List.of("iss","aud","token_use","user_id","userrole_id","sub","tenant_id","sid","iat","exp","jti")) {
            var bad = new LinkedHashMap<>(good);
            bad.remove(field);
            assertNull(keys.verify(forge(header,JSON.writeValueAsString(bad),first),1001,false),field);
        }
        Map<String,Object> edits = Map.ofEntries(Map.entry("iss","cayley-wcs"),Map.entry("aud","rm-admin"),
                Map.entry("sub","05"),Map.entry("user_id",6),Map.entry("tenant_id","7"),Map.entry("sid","b2.invalid"),
                Map.entry("userrole_id",0),Map.entry("token_use","refresh"),Map.entry("iat",1000.0),
                Map.entry("exp",1901),Map.entry("jti"," "),Map.entry("nbf",1400));
        for (var edit : edits.entrySet()) {
            var bad = new LinkedHashMap<>(good);
            bad.put(edit.getKey(),edit.getValue());
            assertNull(keys.verify(forge(header,JSON.writeValueAsString(bad),first),1001,true),edit.getKey());
        }
        for (String invalid : List.of("5","\"external-id\"","\"6\"")) {
            var bad = new LinkedHashMap<>(good);
            bad.put("sub", JSON.readValue(invalid,Object.class));
            assertNull(keys.verify(forge(header,JSON.writeValueAsString(bad),first),1001,false));
        }
        assertNull(keys.verify(forge(header,body,second),1001,false));
        assertNull(keys.verify(forge(header,"{\"sub\":\"5\","+body.substring(1),first),1001,false));
        for (String extra : List.of("\"jku\":\"invalid\"","\"kid\":\"wms-a\"","\"crit\":[]","\"jwk\":{}")) {
            assertNull(keys.verify(forge("{"+extra+","+header.substring(1),body,first),1001,false));
        }
        assertNull(keys.verify(forge(header.replace("wms-a","wms-b"),body,first),1001,false));
        assertNull(keys.verify(forge(header.replace("RS256","HS256"),body,first),1001,false));
        assertNull(keys.verify(forge(header,body,first)+"=",1001,false));
    }

    @Test void invalidKeyDirectoriesWeakOrForeignKeysAndInconsistentSettingsFailClosed() throws Exception {
        assertThrows(IllegalStateException.class,()->keys(""));
        assertThrows(IllegalStateException.class,()->BusinessJwtKeys.load("wms","hs256","","",0));
        assertThrows(IllegalStateException.class,()->BusinessJwtKeys.load("wms","HS256",dir.toString(),"",0));
        assertThrows(IllegalStateException.class,()->BusinessJwtKeys.load("wms","PUBLISH",dir.toString(),"wms-a",0));
        assertThrows(IllegalStateException.class,()->BusinessJwtKeys.load("wms","RS256","relative","wms-a",0));
        write("wms-a",first,true);
        assertThrows(IllegalStateException.class,()->keys("../wms-a"));
        assertThrows(IllegalStateException.class,()->keys("wms-other"));
        assertThrows(IllegalStateException.class,()->BusinessJwtKeys.load("wcs","PUBLISH",dir.toString(),"",0));
        write("wms-a",second,false);
        assertThrows(IllegalStateException.class,()->keys("wms-a"));
        write("wms-a",first,true);
        write("wms-b",first,false);
        assertThrows(IllegalStateException.class,()->keys(""));
        KeyPairGenerator weak = KeyPairGenerator.getInstance("RSA");
        weak.initialize(1024);
        write("wms-b",weak.generateKeyPair(),false);
        assertThrows(IllegalStateException.class,()->keys(""));
    }
}
