package com.cayleywcs.connection.event;

import com.cayleywcs.adapter.FaultFeedback;

/** A complete valid sample replaces the previous active device-fault set. Unknown samples never clear it. */
public record DeviceFaultFeedbackEvent(Long appId, FaultFeedback feedback, boolean alarmOnUnknownCode) {
    public DeviceFaultFeedbackEvent(Long appId, FaultFeedback feedback) {
        this(appId, feedback, false);
    }
}
