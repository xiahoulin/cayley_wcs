package com.cayleywcs.auth;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;

class LoginPolicyTest {
    static Map<String,String> values() {
        return new HashMap<>(Map.of("AUTH_MODE","HYBRID",
                "KEYCLOAK_ISSUER_URI","https://id.example.test/realms/demo",
                "KEYCLOAK_CLIENT_ID","wcs-web","KEYCLOAK_REDIRECT_URI","https://site.example.test/wcs/return",
                "CAYLEYWCS_BROWSER_ORIGIN","https://site.example.test"));
    }

    @Test void defaultsAndExplicitModes() {
        assertEquals(Map.of("mode","LOCAL","local",true,"sso",false),LoginPolicy.standalone().options());
        var env = new MockEnvironment();
        values().forEach(env::setProperty);
        var both = new LoginPolicy(env);
        assertEquals(Map.of("mode","HYBRID","local",true,"sso",true),both.options());
        env.setProperty("AUTH_MODE","SSO_ONLY");
        var only = new LoginPolicy(env);
        assertFalse(only.local());
        assertTrue(only.sso());
        assertEquals(both.fingerprint(),only.fingerprint());
        env.setProperty("KEYCLOAK_CLIENT_ID","changed");
        assertNotEquals(only.fingerprint(),new LoginPolicy(env).fingerprint());
    }

    @Test void missingFieldsAndExplicitEmptyAreNeverLocalFallbacks() {
        for (String key:values().keySet()) {
            var data=values();
            data.put(key,"");
            assertThrows(IllegalStateException.class,()->LoginPolicy.from(data));
        }
        for (String mode:List.of("hybrid","LOCAL ","SSO","SSO-ONLY","0"))
            assertThrows(IllegalStateException.class,()->LoginPolicy.from(Map.of("AUTH_MODE",mode)));
        for (String id:List.of("","0","-1","01","9007199254740992"))
            assertThrows(IllegalStateException.class,()->LoginPolicy.from(Map.of("KEYCLOAK_TENANT_ID",id)));
        if ("rm".equals(LoginPolicy.APP))
            assertThrows(IllegalStateException.class,()->LoginPolicy.from(Map.of("KEYCLOAK_TENANT_ID","2")));
    }

    @Test void issuerCallbackAndLegacyConflicts() {
        for (String raw:List.of("http://bad/realms/x","https://a@b/realms/x","https://a:0/realms/x",
                "https://a/realms/x#q","https://a/x/../realms/x","https://a/realms/a%2fb",
                "https://a/realms/x?query","https://a/realms/","https://a/realms/x/")) {
            var data=values();
            data.put("KEYCLOAK_ISSUER_URI",raw);
            assertThrows(IllegalStateException.class,()->LoginPolicy.from(data));
        }
        for (String path:List.of("https://site.example.test.example/return","https://site.example.test/*",
                "https://site.example.test//return","https://site.example.test/return?x=1")) {
            var data=values();
            data.put("KEYCLOAK_REDIRECT_URI",path);
            assertThrows(IllegalStateException.class,()->LoginPolicy.from(data));
        }
        var data=values();
        data.put("CAYLEYWCS_KEYCLOAK_ENABLED","false");
        assertThrows(IllegalStateException.class,()->LoginPolicy.from(data));
        data.put("CAYLEYWCS_KEYCLOAK_ENABLED","true");
        data.put("CAYLEYWCS_KEYCLOAK_ISSUER_URI","https://other.test/realms/x");
        assertThrows(IllegalStateException.class,()->LoginPolicy.from(data));
        assertThrows(IllegalStateException.class,()->LoginPolicy.from(Map.of("CAYLEYWCS_KEYCLOAK_ENABLED","true")));
    }
}
