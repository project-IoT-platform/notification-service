package com.iotplatform.notification.data;

import com.iotplatform.notification.model.Settings;

/**
 * Общие норма и отклонение по умолчанию (GET/PUT /settings).
 */
public interface SettingsStore {
    Settings defaults();

    Settings saveDefaults(Number norm, Number deviation);
}