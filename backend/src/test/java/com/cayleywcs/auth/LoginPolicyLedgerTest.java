package com.cayleywcs.auth;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

class LoginPolicyLedgerTest {
    private static final String EMPTY = LoginPolicyLedger.NO_BINDING;

    static class MemoryLedger extends LoginPolicyLedger {
        State deployed = new State(0,"UNSET",EMPTY,0,0);
        MemoryLedger() { super(null); }

        @Override public State activate(long v, String mode, String binding, boolean reauthenticate) {
            return deployed = deployed.next(v,mode,binding,reauthenticate);
        }
        @Override public boolean current(State expected) { return expected.equals(deployed); }
    }

    private static LoginPolicy node(MemoryLedger ledger, long version, String mode, String client) {
        return node(ledger,version,mode,client,null);
    }

    private static LoginPolicy node(MemoryLedger ledger, long version, String mode, String client, String reauth) {
        var env = new MockEnvironment();
        LoginPolicyTest.values().forEach(env::setProperty);
        env.setProperty("KEYCLOAK_CLIENT_ID",client);
        env.setProperty("AUTH_MODE",mode);
        env.setProperty("AUTH_POLICY_VERSION",Long.toString(version));
        if (reauth != null) env.setProperty("AUTH_REAUTH_VERSION",reauth);
        var result = new LoginPolicy(env,ledger);
        assertFalse(result.local());
        assertFalse(result.sso());
        result.afterSingletonsInstantiated();
        return result;
    }

    @Test void closingOneSourcePermanentlyInvalidatesThatSourceOnly() {
        var db = new MemoryLedger();
        var hybrid = node(db,1,"HYBRID","web");
        assertEquals(0,hybrid.localEpoch());
        var identity = hybrid.fingerprint();
        var only = node(db,2,"SSO_ONLY","web");
        assertFalse(only.local());
        assertTrue(only.sso());
        assertEquals(identity,only.fingerprint());
        assertFalse(hybrid.local());
        assertFalse(hybrid.sso());
        assertThrows(org.springframework.web.server.ResponseStatusException.class,hybrid::options);

        var again = node(db,3,"HYBRID","web");
        assertEquals(2,again.localEpoch());
        assertEquals(identity,again.fingerprint());
        var local = node(db,4,"LOCAL","web");
        assertEquals(again.localEpoch(),local.localEpoch());
        assertFalse(local.sso());
        var end = node(db,5,"HYBRID","web");
        assertEquals(local.localEpoch(),end.localEpoch());
        assertNotEquals(identity,end.fingerprint());
        assertFalse(again.sso());
        assertTrue(end.sso());
        assertTrue(end.local());
    }

    @Test void neitherChangingBackNorRestartingRestoresAnOldBinding() {
        var db = new MemoryLedger();
        var first = node(db,1,"HYBRID","a");
        var other = node(db,2,"HYBRID","b");
        var back = node(db,3,"HYBRID","a");
        var state = db.deployed;
        var peer = node(db,3,"HYBRID","a");
        assertSame(state,db.deployed);
        assertNotEquals(first.fingerprint(),back.fingerprint());
        assertEquals(back.fingerprint(),peer.fingerprint());
        assertFalse(other.sso());
        assertTrue(back.sso());
        assertEquals(0,back.localEpoch());
        var unchanged = node(db,4,"HYBRID","a");
        assertEquals(peer.fingerprint(),unchanged.fingerprint());
    }

    @Test void configurationLossCannotOpenLocalLoginAndConflictsLeaveCurrentNodeAlone() {
        var db = new MemoryLedger();
        var only = node(db,1,"SSO_ONLY","web");
        var accidental = new LoginPolicy(new MockEnvironment(),db);
        assertThrows(IllegalStateException.class,accidental::afterSingletonsInstantiated);
        assertThrows(IllegalStateException.class,()->node(db,1,"HYBRID","web"));
        assertThrows(IllegalStateException.class,()->node(db,1,"SSO_ONLY","other"));
        assertThrows(IllegalStateException.class,()->node(db,3,"LOCAL","web"));
        assertTrue(only.sso());
        assertFalse(only.local());
        assertEquals(1,only.localEpoch());
        var active = node(db,2,"HYBRID","web");
        assertThrows(IllegalStateException.class,()->node(db,1,"SSO_ONLY","web"));
        assertTrue(active.local());
        assertEquals(1,active.localEpoch());
    }

    @Test void validateDeploymentVersionsBeforeAnyWrite() {
        for (String version:List.of(""," 1","1.0","-1","0","01","9007199254740992","10000000000000000")) {
            assertThrows(IllegalStateException.class,()->LoginPolicy.from(
                    Map.of("AUTH_MODE","LOCAL","AUTH_POLICY_VERSION",version)));
        }
        assertThrows(IllegalStateException.class,()->LoginPolicy.from(Map.of("AUTH_POLICY_VERSION","2")));
        assertThrows(IllegalStateException.class,()->node(new MemoryLedger(),2,"LOCAL","web"));
        assertEquals(0,node(new MemoryLedger(),1,"LOCAL","web").localEpoch());
    }

    @Test void forcedSignInAdvancesBothEpochsOnceWithoutChangingModeOrBinding() {
        for (String mode : List.of("LOCAL","HYBRID","SSO_ONLY")) {
            var db = new MemoryLedger();
            var first = node(db,1,mode,"web","0");
            var original = db.deployed;
            var fresh = node(db,2,mode,"web","2");
            var applied = db.deployed;
            assertEquals(new LoginPolicyLedger.State(2,mode,original.binding(),2,2),applied);
            assertFalse(first.local());
            assertFalse(first.sso());
            assertEquals(!mode.equals("SSO_ONLY"),fresh.local());
            assertEquals(!mode.equals("LOCAL"),fresh.sso());
            assertEquals(2,fresh.localEpoch());
            assertNotEquals(first.fingerprint(),fresh.fingerprint());
            var peer = node(db,2,mode,"web","2");
            assertSame(applied,db.deployed);
            assertEquals(fresh.fingerprint(),peer.fingerprint());
            node(db,2,mode,"web");
            assertSame(applied,db.deployed);
            var ordinary = node(db,3,mode,"web","0");
            assertEquals(2,ordinary.localEpoch());
            assertEquals(peer.fingerprint(),ordinary.fingerprint());
            var repeated = node(db,4,mode,"web","4");
            assertEquals(4,repeated.localEpoch());
            assertNotEquals(ordinary.fingerprint(),repeated.fingerprint());
        }
    }

    @Test void forcedSignInRejectsUninitializedStaleOrChangedReleasesBeforeUpdating() {
        var db = new MemoryLedger();
        assertThrows(IllegalStateException.class,()->node(db,2,"HYBRID","web","2"));
        assertThrows(IllegalStateException.class,()->node(db,1,"HYBRID","web","1"));
        node(db,1,"HYBRID","web");
        var first = db.deployed;
        for (String bad : List.of("","00","02","+2"," 2","2 ","1","3","2.0","9007199254740992")) {
            assertThrows(IllegalStateException.class,()->node(db,2,"HYBRID","web",bad));
        }
        assertThrows(IllegalStateException.class,()->node(db,2,"SSO_ONLY","web","2"));
        assertThrows(IllegalStateException.class,()->node(db,2,"HYBRID","other","2"));
        assertThrows(IllegalStateException.class,()->node(db,3,"HYBRID","web","3"));
        assertSame(first,db.deployed);
        node(db,2,"HYBRID","web");
        assertThrows(IllegalStateException.class,()->node(db,2,"HYBRID","web","2"));
        node(db,3,"SSO_ONLY","web");
        assertThrows(IllegalStateException.class,()->node(db,3,"SSO_ONLY","web","3"));
        node(db,4,"LOCAL","web");
        assertThrows(IllegalStateException.class,()->node(db,4,"LOCAL","web","4"));
        node(db,5,"HYBRID","web");
        var active = node(db,6,"HYBRID","web","6");
        assertThrows(IllegalStateException.class,()->node(db,6,"HYBRID","other","6"));
        assertThrows(IllegalStateException.class,()->node(db,6,"SSO_ONLY","web","6"));
        assertThrows(IllegalStateException.class,()->node(db,5,"HYBRID","web","5"));
        assertTrue(active.local());
        assertTrue(active.sso());
    }

    @Test void rejectInconsistentDatabaseRows() {
        assertThrows(IllegalStateException.class,()->new LoginPolicyLedger.State(1,"SSO_ONLY","f".repeat(64),0,0));
        assertThrows(IllegalStateException.class,()->new LoginPolicyLedger.State(1,"LOCAL",EMPTY,0,0));
        assertThrows(IllegalStateException.class,()->new LoginPolicyLedger.State(1,"HYBRID",EMPTY,0,1));
        assertThrows(IllegalStateException.class,()->new LoginPolicyLedger.State(2,"LOCAL",EMPTY,3,2));
        assertThrows(IllegalStateException.class,()->new LoginPolicyLedger.State(2,"LOCAL",EMPTY,-1,2));
        assertThrows(IllegalStateException.class,()->new LoginPolicyLedger.State(1,"UNSET",EMPTY,0,0));
    }
}
