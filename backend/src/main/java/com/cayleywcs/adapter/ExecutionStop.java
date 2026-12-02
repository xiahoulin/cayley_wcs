package com.cayleywcs.adapter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** A stop targets the current execution, and succeeds only with physical feedback or proof of no dispatch. */
public final class ExecutionStop {
    private ExecutionStop() { }

    public record Request(String operation, String requestId) { }

    public record Result(boolean confirmed, String code, String source, String message, Map<String,Object> evidence) {
        public static Result stopped(String message, Map<String,Object> evidence) {
            return new Result(true,"CANCELLED","engine",message,evidence);
        }

        public static Result failed(String code, String source, String message, Map<String,Object> evidence) {
            return new Result(false,code,source,message,evidence);
        }

        public static Result unsupported(String message) {
            return failed("APPLICATION_STOP_UNSUPPORTED","protocol",message,Map.of());
        }
    }

    @FunctionalInterface public interface Write { void send() throws IOException; }
    @FunctionalInterface public interface Dispatch { void send(Write write) throws IOException; }

    /** One program step. Serialize sends with stop and measure time outside device pauses. */
    public static final class Scope {
        private volatile boolean requested;
        private boolean attempted;
        private boolean finished;
        private long holdStarted;
        private long heldNanos;
        private Supplier<Result> stop;
        private CompletableFuture<Result> result;

        public synchronized void onStop(Supplier<Result> action) {
            stop=action;
        }

        public synchronized void request() {
            requested=true;
            if (finished || !attempted || result!=null) return;
            result=new CompletableFuture<>();
            var completion=result;
            Thread.ofVirtual().name("wcs-device-stop").start(()->{
                try {
                    completion.complete(stop.get());
                } catch (ProtocolException e) {
                    completion.complete(Result.failed(String.valueOf(e.getCode()),"protocol",e.getMessage(),e.details()));
                } catch (RuntimeException e) {
                    completion.complete(Result.failed("APPLICATION_STOP_UNCONFIRMED","engine",
                            "设备停止结果待核对："+e.getMessage(),Map.of()));
                }
            });
        }

        public void checkpoint() {
            if (requested) throw new CancellationException("程序已请求停止");
        }

        /** Used by a driver whose whole transaction already holds the device coordinator. */
        public synchronized void beginDispatch() {
            checkpoint();
            attempted=true;
        }

        public synchronized void dispatch(Write write) throws IOException {
            beginDispatch();
            write.send();
        }

        public synchronized void dispatchControl(Write write) throws IOException {
            checkpoint();
            if (!attempted || finished) throw new CancellationException("当前步骤已结束或尚未下发");
            write.send();
        }

        public synchronized boolean attempted() { return attempted; }

        public synchronized void holdClock() { holdStarted=System.nanoTime(); }

        public synchronized void releaseClock() {
            heldNanos+=System.nanoTime()-holdStarted;
            holdStarted=0;
        }

        public synchronized long activeTime() {
            return (holdStarted==0?System.nanoTime():holdStarted)-heldNanos;
        }

        /** Called by the execution owner before releasing any device reservation. */
        public Result finish() {
            CompletableFuture<Result> stopping;
            synchronized (this) {
                finished=true;
                if (requested && !attempted) return Result.stopped("任务已停止，当前步骤未下发",Map.of("dispatched",false));
                stopping=result;
            }
            return stopping==null?null:stopping.join();
        }
    }

    public static Result confirm(Supplier<ExecutionIdleFeedback> sample, long sentAt, Map<String,Object> receipt) {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
        ExecutionIdleFeedback previous=null;
        while (System.nanoTime()<deadline) {
            var current=sample.get();
            if (current.fresh(System.currentTimeMillis()) && current.idle() && current.observedAt()>=sentAt) {
                if (previous!=null && current.observedAt()>previous.observedAt() && current.state().equals(previous.state())
                        && System.nanoTime()<deadline) {
                    return Result.stopped("设备已确认停稳",Map.of("receipt",receipt,"feedback",current.evidence()));
                }
                if (previous==null || current.observedAt()>previous.observedAt()) previous=current;
            } else {
                previous=null;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return Result.failed("APPLICATION_STOP_UNCONFIRMED","protocol","未取得连续的设备停稳反馈",Map.of("receipt",receipt));
    }
}
