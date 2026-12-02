package com.cayleywcs.adapter;

/** Pause and resume control the original execution without submitting a new action. */
public final class ExecutionPause {
    private ExecutionPause() { }

    public record Request(String operation, String requestId, String station) { }

    public enum State { CONFIRMED, FINISHED, REJECTED, UNCONFIRMED }

    public record Result(State state, String code, String source, String message) {
        public static Result confirmed(String message) {
            return new Result(State.CONFIRMED,"0","",message);
        }

        public static Result finished() {
            return new Result(State.FINISHED,"0","","当前设备动作已结束");
        }

        public static Result rejected(String code,String source,String message) {
            return new Result(State.REJECTED,code,source,message);
        }

        public static Result unconfirmed(String code,String source,String message) {
            return new Result(State.UNCONFIRMED,code,source,message);
        }
    }
}
