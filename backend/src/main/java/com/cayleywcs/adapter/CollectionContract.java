package com.cayleywcs.adapter;

import com.cayleywcs.protocol.entity.ProtocolEntity;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import java.util.*;

/** Protocol identity is independent of native API numbers, addresses and topic names. */
public final class CollectionContract {
    public record Capability(boolean supported,String reason,List<String> modes,List<ProtocolPointEntity> points,boolean faults) {
        public Capability {modes=List.copyOf(modes);points=List.copyOf(points);}
        public static Capability unsupported(String reason){return new Capability(false,reason,List.of(),List.of(),false);}
    }
    public record Operation(long bindingId,ProtocolEntity protocol,List<ProtocolPointEntity> points,String mode,long intervalMs,boolean faults) {
        public Operation {points=List.copyOf(points);}
    }
    public record Plan(long epoch,List<Operation> operations) {
        public Plan {operations=List.copyOf(operations);}
    }
    public record Sample(Map<String,Object> values,Map<String,Long> observedAt,FaultFeedback faults,Map<String,String> qualities) {
        public Sample(Map<String,Object> values,Map<String,Long> observedAt,FaultFeedback faults){this(values,observedAt,faults,Map.of());}
        public Sample {values=Collections.unmodifiableMap(new LinkedHashMap<>(values));observedAt=Map.copyOf(observedAt);qualities=Map.copyOf(qualities);}
    }
    public static String key(long pointId){return "point:"+pointId;}
    private CollectionContract(){ }
}
