package com.cayleywcs.adapter;

import java.util.*;

/** Raw device feedback only. Names, alarm levels and remedies belong to the application fault-code table. */
public record FaultFeedback(boolean supported, String quality, List<Signal> signals, Long receivedAt, String source) {
    public record Signal(long code, String severity) { }
    public FaultFeedback { signals=List.copyOf(signals); }
    public static FaultFeedback unsupported() { return new FaultFeedback(false,"UNSUPPORTED",List.of(),null,""); }
    public static FaultFeedback unknown(String source) { return new FaultFeedback(true,"UNKNOWN",List.of(),null,source); }
    public static FaultFeedback good(Collection<Signal> signals,String source) {
        return new FaultFeedback(true,"GOOD",signals.stream().distinct().toList(),System.currentTimeMillis(),source);
    }
    public boolean valid() { return supported && "GOOD".equals(quality) && receivedAt!=null; }
}
