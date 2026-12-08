package com.cayleywcs.openapi;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/** Local deployment grants for read-only display projections. */
@Component
public class DisplayOnlyGrants {
    private record Grant(long tenant, long caller, long device) {}
    private final Set<Grant> grants;

    public DisplayOnlyGrants(@Value("${CAYLEYWCS_DISPLAY_ONLY_GRANTS:}") String configuration) {
        grants = Arrays.stream(configuration.split(",")).map(String::trim).filter(entry -> !entry.isEmpty())
                .map(entry -> {
                    var parts = entry.split(":", -1);
                    if (parts.length != 3 || Arrays.stream(parts).anyMatch(part -> !part.matches("[1-9]\\d*"))) {
                        throw new IllegalArgumentException("CAYLEYWCS_DISPLAY_ONLY_GRANTS expects tenant:caller:device");
                    }
                    return new Grant(Long.parseLong(parts[0]), Long.parseLong(parts[1]), Long.parseLong(parts[2]));
                }).collect(Collectors.toUnmodifiableSet());
    }

    public boolean allows(Long tenant, Long caller, long device) {
        return tenant != null && caller != null && grants.contains(new Grant(tenant, caller, device));
    }
}
