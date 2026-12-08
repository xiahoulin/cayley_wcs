package com.cayleywcs.adapter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;

/** One protocol-step occurrence. Only a continuous exception consumes the wait window. */
public final class ProtocolRecovery {
    public record Observation(String code,String severity,String reason) {}
    public static final class Abnormal extends RuntimeException {
        public final Observation observation;
        public Abnormal(Observation o){super(o.reason());observation=o;}
    }
    public static final class Expired extends RuntimeException {
        public final Observation observation;
        Expired(Observation o){super("协议异常等待超时："+o.reason());observation=o;}
    }
    private static final ThreadLocal<LongFunction<String>> CLASSIFIER=new ThreadLocal<>();
    public interface Binding extends AutoCloseable { @Override void close(); }
    public static Binding classifier(LongFunction<String> classifier){
        var old=CLASSIFIER.get(); CLASSIFIER.set(classifier); return ()->{if(old==null)CLASSIFIER.remove();else CLASSIFIER.set(old);};
    }
    public static boolean managed(){return CLASSIFIER.get()!=null;}
    public static void anomaly(String code,String message){throw new Abnormal(new Observation(code,"error",message));}
    public static void assessFatal(List<FaultFeedback.Signal> raw){
        var c=CLASSIFIER.get();if(c==null)return;
        for(var s:raw)if("fatal".equals(s.severity()) || "fatal".equals(c.apply(s.code())))
            throw new Abnormal(new Observation(Long.toString(s.code()),"fatal","设备严重故障 "+s.code()));
    }
    public static void assess(List<FaultFeedback.Signal> raw) {
        var classifier=CLASSIFIER.get();
        if(classifier==null)return;
        Observation chosen=null;
        for(var item:raw){
            String configured=classifier.apply(item.code());
            String severity="fatal".equals(item.severity())?"fatal":configured;
            if("info".equals(severity))continue;
            var candidate=new Observation(Long.toString(item.code()),severity,"设备活动故障码 "+item.code());
            if("fatal".equals(severity))throw new Abnormal(candidate);
            if(chosen==null || "warn".equals(chosen.severity()))chosen=candidate;
        }
        if(chosen!=null)throw new Abnormal(chosen);
    }
    private final int ms;
    private final LongSupplier nanos,wall;
    private final Consumer<Map<String,Object>> journal;
    private long since,startedAt;
    private Observation active;
    private boolean autoContinue=true;
    public void allowAutoContinue(boolean permitted){autoContinue=permitted;}
    public void guardAutomaticContinuation(){if(active!=null && !autoContinue)anomaly("SITE_ACCEPTANCE_REQUIRED","设备未经异常恢复签收，保留原动作待核对");}
    public ProtocolRecovery(int ms,Consumer<Map<String,Object>> journal){
        this(ms,System::nanoTime,System::currentTimeMillis,journal);
    }
    public ProtocolRecovery(int ms,LongSupplier nanos,LongSupplier wall,Consumer<Map<String,Object>> journal){
        this.ms=ms;this.nanos=nanos;this.wall=wall;this.journal=journal;
    }
    public boolean waiting(){return active!=null;}
    public long now(){return nanos.getAsLong();}
    public void signal(Observation o,long observedFrom){
        boolean priorExpired=expiredAt(now());
        boolean first=active==null;
        if(first){ since=observedFrom;startedAt=wall.getAsLong()-TimeUnit.NANOSECONDS.toMillis(Math.max(0,now()-since)); }
        if(first || !o.equals(active)) {
            active=o;
            journal.accept(Map.of("phase","WAITING_RECOVERY","rawCode",o.code(),"severity",o.severity(),"reason",o.reason(),
                "startedAt",startedAt,"deadlineAt",startedAt+ms));
        }
        if(priorExpired)throw new Expired(o);
        if("fatal".equals(o.severity()))throw new Abnormal(o);
        check();
    }
    public boolean expiredAt(long stamp){return active!=null && stamp-since>=TimeUnit.MILLISECONDS.toNanos(ms);}
    public void check(){if(expiredAt(now()))throw new Expired(active);}
    public Observation reason(){return active;}
    public int remaining(){check();return active==null?ms:(int)Math.max(1,ms-TimeUnit.NANOSECONDS.toMillis(now()-since));}
    public void terminal(String phase, boolean possiblySent){
        if(active==null)return;
        journal.accept(Map.of("phase",phase,"rawCode",active.code(),"severity",active.severity(),"reason",active.reason(),
            "startedAt",startedAt,"deadlineAt",startedAt+ms,"businessFinishedAt","EXCEPTION_TIMEOUT".equals(phase)?startedAt+ms:wall.getAsLong(),"physicalDisposition",possiblySent?"RECONCILIATION_REQUIRED":"NOT_SENT"));
    }
    public void healthy(){
        check();
        if(active!=null){guardAutomaticContinuation();journal.accept(Map.of("phase","IN_PROGRESS"));check();active=null;}
    }
}
