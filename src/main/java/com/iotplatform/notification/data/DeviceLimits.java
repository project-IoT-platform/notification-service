package com.iotplatform.notification.data;
import com.iotplatform.notification.model.TelemetryLimit;
import java.util.*;

public interface DeviceLimits {
    record Snapshot(Integer batteryLimit, List<TelemetryLimit> telemetryLimits) {}
    Snapshot getLimits(UUID id);
    void replaceLimits(UUID id, Integer battery, List<TelemetryLimit> telemetry);
}
