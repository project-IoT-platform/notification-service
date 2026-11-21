package com.iotplatform.notification.data;

import com.iotplatform.notification.db.Db;

import java.util.List;
import java.util.UUID;

/**
 * НОВОЕ: снятие ограничений устройства («—» в настройках = ограничение не задано).
 * PostgresDeviceLimits умеет только сохранять значения, поэтому удаление вынесено сюда
 * (его код не менялся). Работает с теми же таблицами: rute (заряд) и rule + device_to_rule (телеметрия).
 * Нижняя граница = правила GE/GT, верхняя = LE/LT (так их сохраняют настройки и команда /norm).
 */
public class LimitsEraser {
    private final Db db;

    public LimitsEraser(Db db) {
        this.db = db;
    }

    /** Убирает нижнюю границу заряда (battery_limit = NULL). */
    public void clearBatteryLimit(UUID deviceId) {
        db.update("UPDATE rute SET battery_limit = NULL WHERE device_id = ?", deviceId);
    }

    /**
     * Убирает одну границу телеметрии устройства. Правило отвязывается от устройства,
     * а само правило удаляется, только если оно больше не привязано ни к одному устройству
     * (чужие устройства и правила, созданные через /api/rules, не страдают).
     */
    public void clearTelemetryBound(UUID deviceId, short telemetryType, boolean lower) {
        String operators = lower ? "('GE', 'GT')" : "('LE', 'LT')";
        List<UUID> ruleIds = db.query(
                "SELECT r.id FROM rule r JOIN device_to_rule d ON d.rule_id = r.id "
                        + "WHERE d.device_id = ? AND r.telemetry_type = ? AND r.operator::text IN " + operators,
                rs -> rs.getObject("id", UUID.class), deviceId, telemetryType);
        for (UUID ruleId : ruleIds) {
            db.update("DELETE FROM device_to_rule WHERE device_id = ? AND rule_id = ?", deviceId, ruleId);
            db.update("DELETE FROM rule WHERE id = ? "
                    + "AND NOT EXISTS (SELECT 1 FROM device_to_rule WHERE rule_id = rule.id)", ruleId);
        }
    }
}