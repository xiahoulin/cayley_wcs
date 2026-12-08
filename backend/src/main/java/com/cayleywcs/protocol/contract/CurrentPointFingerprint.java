package com.cayleywcs.protocol.contract;

import com.fasterxml.jackson.databind.*;
import com.cayleywcs.protocol.contract.impl.ProtocolContractServiceImpl;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** Digest of the effective interface and physical mappings. Audit and presentation data are excluded. */
public final class CurrentPointFingerprint {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final List<String> FIELDS = List.of("field_name", "symbol_name", "address", "data_type",
            "value_range", "scale", "template_code", "template_version", "operation", "direction", "point_scope",
            "logical_type", "required", "nullable", "constraints", "default_value");
    private CurrentPointFingerprint() {}
    public static String compute(long protocol, String type, Iterable<? extends JsonNode> points) {
        var content = new ArrayList<String>();
        for (var point : points) {
            var shape = JSON.createObjectNode();
            for (var key : FIELDS) shape.set(key, normalized(point.path(key)));
            content.add(shape.toString());
        }
        Collections.sort(content);
        return ProtocolContractServiceImpl.hash(JSON.valueToTree(List.of(protocol, type, content)).toString());
    }
    private static JsonNode normalized(JsonNode n) {
        if (n.isMissingNode() || n.isNull()) return NullNode.getInstance();
        if (n.isNumber()) return DecimalNode.valueOf(n.decimalValue().stripTrailingZeros());
        if (n.isObject()) {
            var object=JSON.createObjectNode();
            var keys=new TreeSet<String>(); n.fieldNames().forEachRemaining(keys::add);
            keys.forEach(k -> object.set(k, normalized(n.get(k))));
            return object;
        }
        if (n.isArray()) {
            var array=JSON.createArrayNode();
            n.forEach(v -> array.add(normalized(v)));
            return array;
        }
        return n;
    }
}
