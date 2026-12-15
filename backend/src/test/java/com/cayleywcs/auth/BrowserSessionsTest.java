package com.cayleywcs.auth;

import jakarta.servlet.http.Cookie;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.junit.jupiter.api.Assertions.*;

class BrowserSessionsTest {
    private static final String ORIGIN = "https://sessions.invalid";
    private static final class Timer extends Clock {
        long seconds = 1_800_000_000L;
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return Instant.ofEpochSecond(seconds); }
    }
    private static final class Memory implements BrowserSessions.Store {
        String entry;
        int changes;
        boolean broken;
        public synchronized String get(String key) {
            if (broken) throw new IllegalStateException("unavailable");
            return entry;
        }
        public synchronized boolean swap(String id,String old,String next,long deadline) {
            if (!Objects.equals(old,entry==null?"":entry)) return false;
            entry = next;
            changes++;
            return true;
        }
        public synchronized void delete(String key) { entry = null; }
    }
    final Timer clock = new Timer();
    final Memory db = new Memory();
    final BrowserSessions a = new BrowserSessions(db,clock,ORIGIN);
    final BrowserSessions b = new BrowserSessions(db,clock,ORIGIN);
    final AtomicInteger issued = new AtomicInteger();
    final BrowserSessions.Subject account = new BrowserSessions.Subject(1,2,"r1",Map.of("user_name","u"),
            sid -> "issued-"+issued.incrementAndGet()+"-"+sid);
    record Pair(String refresh, String device, String access, long generation) {
        BrowserSessions.Key key() { return new BrowserSessions.Key(1,2,refresh.substring(0,46)); }
    }
    private MockHttpServletRequest input(int seq, Pair pair) {
        var req = new MockHttpServletRequest("POST","/auth/v2/refresh");
        req.addHeader("Origin",ORIGIN);
        req.addHeader("X-Session-Request",String.format("%032x",seq));
        req.setContentType("application/json");
        if (pair!=null) req.addHeader("X-Session-Sid",pair.key().sid());
        if (pair!=null) req.setCookies(new Cookie(BrowserSessions.REFRESH,pair.refresh),
                new Cookie(BrowserSessions.DEVICE,pair.device));
        return req;
    }
    private Pair output(MockHttpServletResponse res, Map<String,Object> data, Pair previous) {
        String refresh = null, device = previous==null?null:previous.device;
        for (String cookie:res.getHeaders("Set-Cookie")) {
            for (String required:List.of("Path=/","Secure","HttpOnly","SameSite=Strict"))
                assertTrue(cookie.contains(required));
            assertFalse(cookie.contains("Domain="));
            String[] pieces = cookie.split(";",2)[0].split("=",2);
            if (pieces[0].equals(BrowserSessions.REFRESH)) refresh = pieces[1];
            if (pieces[0].equals(BrowserSessions.DEVICE)) device = pieces[1];
        }
        assertNotNull(device);
        assertNotNull(refresh);
        assertEquals("no-store",res.getHeader("Cache-Control"));
        assertEquals(2,data.get("session_version"));
        assertEquals(15,data.get("expire"));
        assertFalse(data.containsKey("refresh_token"));
        String access = (String)data.get("access_token");
        assertFalse(db.entry.contains(access));
        assertFalse(db.entry.contains(device));
        assertFalse(db.entry.contains(refresh.substring(47)));
        return new Pair(refresh,device,access,(Long)data.get("generation"));
    }
    private Pair login() {
        var res = new MockHttpServletResponse();
        return output(res,a.login(input(1,null),res,()->account),null);
    }
    private Pair rotate(BrowserSessions app, Pair pair,int seq) {
        var res = new MockHttpServletResponse();
        return output(res,app.refresh(input(seq,pair),res,k->account),pair);
    }
    private void fails(int status,Runnable body) {
        assertEquals(status,assertThrows(BrowserSessions.Failure.class,body::run).status());
    }

    @Test void refreshAfterSixteenMinutesWithoutAccessAndNoReplayFork() {
        var one = login();
        clock.seconds += 16*60;
        var two = rotate(b,one,2);
        assertEquals(2L,two.generation);
        assertNotEquals(one.refresh,two.refresh);
        assertEquals(one.key(),two.key());
        assertEquals(two,rotate(a,one,2));
        assertEquals(two,rotate(b,two,2));
        assertEquals(2,issued.get());
        fails(409,()->rotate(a,one,3));
        clock.seconds += 20;
        fails(401,()->rotate(b,one,2));
        fails(409,()->rotate(a,two,2));
        var three = rotate(a,two,3);
        assertEquals(3L,three.generation);
        fails(401,()->rotate(b,one,4));
        b.logout(input(5,three),new MockHttpServletResponse(),k->assertEquals(k,one.key()));
        assertFalse(a.active(three.key(),"r1"));
        fails(401,()->rotate(a,three,6));
        fails(401,()->rotate(b,two,3));
    }

    @Test void idleDeadlineIsNotExtendedByAccessOrRotation() {
        var one = login();
        clock.seconds += BrowserSessions.IDLE-1;
        assertTrue(b.active(one.key(),"r1"));
        var two = rotate(b,one,2);
        clock.seconds++;
        assertFalse(a.touch(one.key(),"r1"));
        assertFalse(a.active(one.key(),"r1"));
        fails(401,()->rotate(a,two,3));
    }

    @Test void onlyRecordedActivityCanMoveIdleButNeverTheThirtyDayCap() {
        var first = login();
        var current = first;
        for (int i=1;i<=5;i++) {
            clock.seconds += 5*86400;
            assertTrue(a.touch(first.key(),"r1"));
            current = rotate(b,current,100+i);
        }
        clock.seconds += 5*86400-1;
        assertTrue(b.active(first.key(),"r1"));
        clock.seconds++;
        assertFalse(a.active(first.key(),"r1"));
        Pair last = current;
        fails(401,()->rotate(a,last,400));
    }

    @Test void wrongDeviceOriginDuplicateCookiesAndAuthorizationRejectedBeforeMutation() {
        var first = login();
        fails(401,()->rotate(a,new Pair(first.refresh,"x".repeat(43),"",0),3));
        var bad = input(2,first);
        bad.addHeader("Origin","https://foreign.invalid");
        fails(403,()->b.refresh(bad,new MockHttpServletResponse(),k->account));
        var repeated = input(2,first);
        repeated.setCookies(new Cookie(BrowserSessions.REFRESH,first.refresh),
                new Cookie(BrowserSessions.REFRESH,first.refresh),new Cookie(BrowserSessions.DEVICE,first.device));
        fails(401,()->b.refresh(repeated,new MockHttpServletResponse(),k->account));
        var old = input(2,first);
        old.addHeader("Authorization","Bearer "+first.access);
        fails(400,()->b.refresh(old,new MockHttpServletResponse(),k->account));
        var missing = input(2,first);
        missing.removeHeader("X-Session-Request");
        fails(400,()->b.refresh(missing,new MockHttpServletResponse(),k->account));
        assertEquals(1,db.changes);
        assertFalse(a.active(new BrowserSessions.Key(2,2,first.key().sid()),"r1"));
        assertTrue(b.active(first.key(),"r1"));
    }

    @Test void staleTabCannotRotateOrLogOutANewerAccount() {
        var current = login();
        for (int i=0;i<3;i++) {
            var req = input(i+2,current);
            if (i!=2) req.removeHeader("X-Session-Sid");
            if (i!=0) req.addHeader("X-Session-Sid","b2."+"x".repeat(43));
            var response = new MockHttpServletResponse();
            fails(401,()->a.refresh(req,response,k->account));
            fails(401,()->b.logout(req,response,k->fail()));
            assertTrue(response.getHeaders("Set-Cookie").isEmpty());
        }
        assertEquals(1,db.changes);
        assertEquals(2L,rotate(b,current,8).generation);
    }

    @Test void disabledAndMalformedConfiguration() {
        var disabled = new BrowserSessions(db,clock,"");
        fails(404,()->disabled.login(input(1,null),new MockHttpServletResponse(),()->account));
        for (String value:List.of("http://app.invalid","https://user@a.invalid","https://a.invalid/",
                                  "https://a.invalid?x","https://*.invalid","https://a.invalid:0")) {
            assertThrows(IllegalArgumentException.class,()->new BrowserSessions(db,clock,value));
        }
        assertEquals(0,db.changes);
    }

    @Test void unavailableCannotGrantAndChangedRevisionRevokesEvenACachedRetry() {
        var one = login();
        var two = rotate(a,one,2);
        db.broken = true;
        fails(503,()->rotate(b,one,2));
        fails(503,()->a.active(two.key(),"r1"));
        db.broken = false;
        assertTrue(b.active(one.key(),"r1"));
        var other = new BrowserSessions.Subject(1,2,"r2",account.profile(),account.issue());
        fails(401,()->b.refresh(input(2,one),new MockHttpServletResponse(),k->other));
        assertFalse(a.active(two.key(),"r1"));
        fails(401,()->rotate(a,two,3));
    }

    @Test void logoutDuringReloadNeverRecreatesState() {
        var one = login();
        fails(401,()->a.refresh(input(2,one),new MockHttpServletResponse(),k->{
            b.revoke(k.sid());
            return account;
        }));
        assertNull(db.entry);
        assertEquals(1,db.changes);
    }

    @Test void concurrentNodesHaveOneWinningGeneration() throws Exception {
        var first = login();
        var wait = new CyclicBarrier(2);
        Function<BrowserSessions.Key,BrowserSessions.Subject> simultaneous = k->{
            try { wait.await(5,TimeUnit.SECONDS); }
            catch (Exception e) { throw new AssertionError(e); }
            return account;
        };
        try (var executor = Executors.newFixedThreadPool(2)) {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int seq:List.of(3,4)) futures.add(executor.submit(()->{
                try {
                    (seq==3?a:b).refresh(input(seq,first),new MockHttpServletResponse(),simultaneous);
                    return 200;
                } catch (BrowserSessions.Failure ex) { return ex.status(); }
            }));
            int left = futures.getFirst().get(10,TimeUnit.SECONDS);
            int right = futures.getLast().get(10,TimeUnit.SECONDS);
            assertEquals(List.of(200,409),List.of(left,right).stream().sorted().toList());
            assertEquals(2,db.changes);
            Pair current = rotate(a,first,left==200?3:4);
            assertEquals(3,rotate(b,current,5).generation);
        }
    }
}
