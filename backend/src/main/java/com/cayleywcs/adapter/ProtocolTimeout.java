package com.cayleywcs.adapter;

import com.cayleywcs.common.exception.WcsException;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Value belongs to an execution protocol. A synchronous step may override its own I/O only. */
public final class ProtocolTimeout {
    public static final int DEFAULT_MS = 60_000, MIN_MS = 100, MAX_MS = 3_600_000;
    public static final Set<String> LEGACY_KEYS = Set.of("timeoutMs","timeout_ms","requestTimeoutMs","connectTimeoutMs");
    private static final ThreadLocal<Integer> OPERATION = new ThreadLocal<>();
    private ProtocolTimeout() { }
    public static int resolve(Integer protocolMs, Integer overrideMs) {
        if(protocolMs == null) throw new WcsException(4223, "执行协议缺少有效超时，请在协议管理确认");
        check(protocolMs);
        return overrideMs == null ? protocolMs : check(overrideMs);
    }
    public static int check(int value) {
        if(value < MIN_MS || value > MAX_MS) throw new WcsException(4223,"协议超时必须为 100～3600000 毫秒的整数");
        return value;
    }
    public static int current(long fallback) {
        Integer active = OPERATION.get();
        return active == null ? Math.toIntExact(fallback) : active;
    }
    public static <T> T withValue(int ms, Supplier<T> action) {
        return withRemaining(check(ms),action);
    }
    public static <T> T withRemaining(int ms, Supplier<T> action) {
        if(ms<1 || ms>MAX_MS)throw new WcsException(4223,"当前协议操作无可用等待时间");
        Integer previous=OPERATION.get(); OPERATION.set(ms);
        try { return action.get(); } finally { if(previous==null) OPERATION.remove(); else OPERATION.set(previous); }
    }
    public interface Scope extends AutoCloseable { @Override void close(); }
    public static Scope limitIo(int ms) {
        if(ms<=0||ms>MAX_MS)throw new ProtocolException(4222,"协议通信剩余时间无效");
        Integer prior=OPERATION.get(); OPERATION.set(ms);
        return ()->{if(prior==null)OPERATION.remove();else OPERATION.set(prior);};
    }
    public static final class Budget {
        private final long end;
        public Budget(long ms) {end=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(current(ms));}
        public int remaining() {
            long ns=end-System.nanoTime();
            if(ns<=0)throw new ProtocolException(4222,"协议通信等待超时");
            return (int)((ns+999999)/1000000);
        }
        public void lock(java.util.concurrent.locks.Lock lock) {
            try { if(!lock.tryLock(remaining(),java.util.concurrent.TimeUnit.MILLISECONDS))throw new ProtocolException(4222,"等待协议通信通道超时"); }
            catch(InterruptedException ex){Thread.currentThread().interrupt();throw new ProtocolException(4222,"协议通信等待已中断");}
        }
    }
    public static void rejectApplicationKeys(Map<String,Object> params) {
        if(params==null) return;
        Object gate=params.get("recoverySiteAccepted");
        if(gate!=null && !(gate instanceof Boolean))throw new WcsException(4223,"现场签收开关必须为布尔值");
        if(Boolean.TRUE.equals(gate) && (!(params.get("recoverySiteEvidence") instanceof String proof) || proof.isBlank() || proof.length()>160))
            throw new WcsException(4223,"启用异常恢复前须填写现场签收记录编号（最多 160 字）");
        for(String key: LEGACY_KEYS) if(params.containsKey(key)) throw new WcsException(4223,"请在协议管理维护超时，应用连接参数不接受 "+key);
        Object url=params.get("plc4xConnectionString");
        if(url!=null && java.net.URLDecoder.decode(url.toString(),java.nio.charset.StandardCharsets.UTF_8).toLowerCase(java.util.Locale.ROOT).matches(".*[?&][^=&]*timeout[^=&]*=.*"))
            throw new WcsException(4223,"PLC 连接串不能覆盖协议超时");
    }
}
