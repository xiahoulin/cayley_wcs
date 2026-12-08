package com.cayleywcs.openapi;

import java.util.List;
import java.util.Set;

public interface DisplayStatusService {
    record Metric(String key, String label, String value, String unit, String quality) {}
    record Device(long scopeAppId, long appId, String name, String kind, String state, Long observedAt, String detail,
                  List<Metric> points) {
        public Device(long scopeAppId, long appId, String name, String kind, String state, Long observedAt, String detail) {
            this(scopeAppId, appId, name, kind, state, observedAt, detail, List.of());
        }

        public Device withPoints(List<Metric> points) {
            return new Device(scopeAppId, appId, name, kind, state, observedAt, detail, points);
        }
    }

    List<Device> devices(long tenant, Set<Long> authorizedTargets);
}
