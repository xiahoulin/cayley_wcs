package com.cayleywcs.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.junit.jupiter.api.Assertions.*;

class OidcLoginTest {
    static final ObjectMapper JSON=new ObjectMapper();
    static KeyPair pair;
    static final Clock CLOCK=Clock.fixed(Instant.ofEpochSecond(1700000000L),ZoneOffset.UTC);
    final Map<String,String> rows=new ConcurrentHashMap<>();
    final LoginPolicy policy=LoginPolicy.from(LoginPolicyTest.values());
    final AtomicInteger calls=new AtomicInteger();
    final Map<String,Object> header=new HashMap<>(Map.of("alg","RS256","kid","primary","typ","JWT"));
    final Map<String,Object> claims=new HashMap<>();
    final OidcLogin.Attempts store=new OidcLogin.Attempts() {
        public boolean save(String key,String value) { return rows.putIfAbsent(key,value)==null; }
        public String take(String key) { return rows.remove(key); }
    };
    private Map<String,String> params;
    private boolean duplicateKey;
    private boolean badSignature;
    private static String enc(byte[] data){ return Base64.getUrlEncoder().withoutPadding().encodeToString(data); }
    private static Map<String,String> fields(String query) {
        Map<String,String> result=new HashMap<>();
        for (String part:query.split("&")) {
            String[] kv=part.split("=",2);
            result.put(kv[0],URLDecoder.decode(kv[1],StandardCharsets.UTF_8));
        }
        return result;
    }
    private Map<String,String> logoutBody;
    private boolean offline;
    final OidcLogin.Provider remote=new OidcLogin.Provider(){
        public void logout(String form) {
            if (offline) throw new IllegalStateException("unit");
            logoutBody = fields(form);
        }
        public JsonNode token(String form) {
            calls.incrementAndGet();
            try {
                var post=fields(form);
                assertEquals(policy.redirectUri(),post.get("redirect_uri"));
                assertEquals("authorization_code",post.get("grant_type"));
                assertEquals(policy.clientId(),post.get("client_id"));
                assertEquals(params.get("code_challenge"),enc(MessageDigest.getInstance("SHA-256")
                        .digest(post.get("code_verifier").getBytes(StandardCharsets.US_ASCII))));
                return JSON.valueToTree(Map.of("id_token",signed()));
            } catch (Exception e){throw new AssertionError(e);}
        }
        public JsonNode keys() {
            BigInteger modulus=((RSAPublicKey)pair.getPublic()).getModulus();
            var key=Map.of("kid","primary","kty","RSA","alg","RS256","use","sig",
                    "e","AQAB","n",enc(Arrays.copyOfRange(modulus.toByteArray(),1,257)));
            return JSON.valueToTree(Map.of("keys",duplicateKey ? List.of(key,key) : List.of(key)));
        }
    };
    final OidcLogin client=new OidcLogin(policy,store,remote,CLOCK);
    final MockHttpServletRequest request=new MockHttpServletRequest("POST","/auth/sso/start");

    @BeforeAll static void rsa() throws Exception {
        var gen=KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        pair=gen.generateKeyPair();
    }
    @BeforeEach void tab() {
        request.addHeader("Origin",policy.origin());
        request.addHeader("X-Session-Request","a".repeat(32));
    }
    byte[] start() throws Exception {
        String url=(String)client.start(request).get("authorization_url");
        assertTrue(url.startsWith(policy.issuer()+"/protocol/openid-connect/auth?"));
        params=fields(url.substring(url.indexOf('?')+1));
        assertEquals("S256",params.get("code_challenge_method"));
        assertFalse(params.containsKey("code_verifier"));
        claims.clear();
        claims.putAll(Map.of("iss",policy.issuer(),"nonce",params.get("nonce"),"aud",policy.clientId(),
                "azp",policy.clientId(),"sid","keycloak-session","sub","external-sub","typ","ID",
                "iat",1700000000,"exp",1700000300,"preferred_username","local-name"));
        return JSON.writeValueAsBytes(Map.of("state",params.get("state"),"iss",policy.issuer(),"code","new.code"));
    }
    void denied(int status,Runnable work) {
        assertEquals(status,assertThrows(OidcLogin.Failure.class,work::run).status());
    }

    private String signed() throws Exception {
        String input=enc(JSON.writeValueAsBytes(header))+"."+enc(JSON.writeValueAsBytes(claims));
        Signature signer=Signature.getInstance("SHA256withRSA");
        signer.initSign(pair.getPrivate());
        signer.update(input.getBytes(StandardCharsets.US_ASCII));
        byte[] signature=signer.sign();
        if(badSignature) signature[0]^=1;
        return input+"."+enc(signature);
    }

    private static final String EVENT="http://schemas.openid.net/event/backchannel-logout";

    private void event() {
        claims.clear();
        claims.putAll(Map.of("iss",policy.issuer(),"aud",policy.clientId(),"sid","provider-session",
                "jti","provider-event","iat",1700000000,"events",Map.of(EVENT,Map.of())));
    }

    @Test void signedLogoutOnlyAcceptsFreshBoundSessionEventsAndFixedReturn() throws Exception {
        event();
        assertEquals("provider-session",client.logoutSession(signed()));
        header.put("typ","logout+jwt");
        claims.put("aud",List.of(policy.clientId()));
        claims.put("exp",1700000300);
        assertEquals("provider-session",client.logoutSession(signed()));
        client.endSession("one.two.three");
        assertEquals(Map.of("client_id",policy.clientId(),"id_token_hint","one.two.three",
                "post_logout_redirect_uri",policy.origin()+"/wcs/"),logoutBody);
        offline=true;
        assertDoesNotThrow(()->client.endSession("offline"));
        var disabled=new OidcLogin(LoginPolicy.standalone(),store,null,CLOCK);
        denied(404,()->disabled.logoutSession("invalid"));
    }

    @Test void logoutRejectsWrongSignatureAndMalformedSignedEvents() throws Exception {
        for (var change:Map.<String,Object>of("aud",List.of(policy.clientId(),"other"),
                "iss","other","jti"," ","sid","","iat",1699999699,"exp",1700000000,
                "nonce","present","events",Map.of(EVENT,true),"azp","other","nbf",1700000001).entrySet()) {
            event();
            claims.put(change.getKey(),change.getValue());
            String value=signed();
            denied(401,()->client.logoutSession(value));
        }
        for (String key:List.of("events","iat","jti","sid","aud","iss")) {
            event();
            claims.remove(key);
            String value=signed();
            denied(401,()->client.logoutSession(value));
        }
        event();
        claims.put("iat",1700000031);
        String future=signed();
        denied(401,()->client.logoutSession(future));
        event();
        header.put("alg","HS256");
        String wrong=signed();
        denied(401,()->client.logoutSession(wrong));
        header.put("alg","RS256");
        badSignature=true;
        String tampered=signed();
        denied(401,()->client.logoutSession(tampered));
        denied(503,()->new OidcLogin(policy,store,null,CLOCK).logoutSession(tampered));
    }

    @Test void oneCrossNodeExchangePerTab() throws Exception {
        var other=new OidcLogin(policy,store,remote,CLOCK);
        byte[] body=start();
        request.removeHeader("X-Session-Request");
        request.addHeader("X-Session-Request","b".repeat(32));
        denied(401,()->other.complete(request,body));
        request.removeHeader("X-Session-Request");
        request.addHeader("X-Session-Request","a".repeat(32));
        var identity=other.complete(request,body);
        assertEquals("external-sub",identity.subject());
        assertEquals("keycloak-session",identity.sessionId());
        assertEquals("local-name",identity.username());
        assertEquals(policy.issuer(),identity.issuer());
        assertEquals(1,identity.tenantId());
        assertEquals(signed(),identity.idToken());
        assertFalse(identity.toString().contains(identity.idToken()));
        assertFalse(JSON.writeValueAsString(identity).contains(identity.idToken()));
        denied(401,()->client.complete(request,body));
        assertTrue(rows.isEmpty());
        assertEquals(1,calls.get());
    }
    @Test void modeOriginAndPayloadBeforeExchange() throws Exception {
        var disabled=new OidcLogin(LoginPolicy.standalone(),store,null,CLOCK);
        denied(404,()->disabled.start(request));
        byte[] body=start();
        denied(404,()->disabled.complete(request,body));
        var input=JSON.readTree(body);
        for (String key:List.of("iss","tenant_id","state","code")){
            var copy=(com.fasterxml.jackson.databind.node.ObjectNode)input.deepCopy();
            copy.put(key,key.equals("code") ? "code&tenant=2":"other");
            byte[] changed=JSON.writeValueAsBytes(copy);
            denied(401,()->client.complete(request,changed));
        }
        request.addHeader("Origin","https://other.test");
        denied(403,()->client.complete(request,body));
        assertEquals(0,calls.get());
        assertEquals(1,rows.size());
    }
    @Test void refuseSignedButUnrelatedStaleOrMalformedIdentities() throws Exception {
        for (var change:Map.<String,Object>of("sub","","sid","","aud",List.of(policy.clientId(),"other"),
                "azp","other","iss","other","nonce","other","typ","Bearer","exp",1700000000,
                "iat",1700000040,"nbf",1700000030).entrySet()) {
            byte[] body=start();
            claims.put(change.getKey(),change.getValue());
            denied(401,()->client.complete(request,body));
        }
    }
    @Test void unknownKeyDuplicateIdAlgorithmAndSignatureAreRejected() throws Exception {
        byte[] first=start();
        header.put("kid","unknown");
        denied(401,()->client.complete(request,first));
        header.put("kid","primary");
        byte[] second=start();
        duplicateKey=true;
        denied(401,()->client.complete(request,second));
        duplicateKey=false;
        byte[] third=start();
        header.put("alg","HS256");
        denied(401,()->client.complete(request,third));
        header.put("alg","RS256");
        badSignature=true;
        byte[] last=start();
        denied(401,()->client.complete(request,last));
        assertTrue(rows.isEmpty());
    }
    @Test void unavailableStoreNeverFallsBackToLocalMemory() {
        var failed=new OidcLogin(policy,new OidcLogin.Attempts() {
            public boolean save(String key,String value) { throw new IllegalStateException("sensitive"); }
            public String take(String key) { throw new IllegalStateException(); }
        },remote,CLOCK);
        denied(503,()->failed.start(request));
    }
}
