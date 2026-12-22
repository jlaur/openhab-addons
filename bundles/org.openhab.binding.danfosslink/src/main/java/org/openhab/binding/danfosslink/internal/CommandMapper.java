/*
 * Copyright (c) 2010-2026 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.binding.danfosslink.internal;

import static org.openhab.binding.danfosslink.internal.DanfossLinkBindingConstants.*;
import static org.openhab.binding.danfosslink.internal.ProtocolJson.GSON;

import java.math.BigDecimal;
import java.math.RoundingMode;

import javax.measure.Unit;
import javax.measure.quantity.Temperature;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.danfosslink.internal.WorldState.Room;
import org.openhab.binding.danfosslink.internal.WorldState.TemperatureSetting;
import org.openhab.binding.danfosslink.internal.protocol.PatchRequest;
import org.openhab.binding.danfosslink.internal.protocol.dto.RegulationType;
import org.openhab.binding.danfosslink.internal.protocol.dto.TemperatureSettingDTO;
import org.openhab.binding.danfosslink.internal.protocol.dto.TemperatureSettingsDTO;
import org.openhab.binding.danfosslink.internal.protocol.dto.Zone;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.types.Command;

import com.google.gson.JsonObject;

/**
 * Validates openHAB commands against a controller snapshot and builds protocol patch requests.
 *
 * @author Jacob Laursen - Initial contribution
 */
@NonNullByDefault
public final class CommandMapper {
    private CommandMapper() {
    }

    public static PatchRequest roomPatch(WorldState snapshot, int roomId, String channel, Command command) {
        Room room = snapshot.rooms().get(roomId);
        if (room == null) {
            throw new IllegalArgumentException("Room unavailable");
        }
        JsonObject body = new JsonObject();
        body.addProperty("id", roomId);
        JsonObject values = new JsonObject();
        if (CHANNEL_MANUAL.equals(channel)) {
            if (!(command instanceof OnOffType onOff)) {
                throw new IllegalArgumentException("Manual mode requires ON or OFF");
            }
            RegulationType type = onOff == OnOffType.ON ? RegulationType.MANUAL : RegulationType.SCHEDULE;
            if (room.zone() == Zone.LIVING) {
                return livingZonePatch(channel, command);
            }
            if (room.zone() != Zone.NONE) {
                throw new IllegalArgumentException("Room zone unavailable or unknown");
            }
            values.add("type", GSON.toJsonTree(type));
            body.add("regulation", values);
        } else {
            String field = switch (channel) {
                case CHANNEL_SETPOINT -> "temperature";
                case CHANNEL_HOME_SETPOINT -> "atHomeSetpoint";
                case CHANNEL_AWAY_SETPOINT -> "awaySetpoint";
                case CHANNEL_MANUAL_SETPOINT -> "manualSetpoint";
                default -> throw new IllegalArgumentException("Unsupported room channel");
            };
            values.addProperty(field, temperatureValue(snapshot.unit(), command, room.minimum(), room.maximum()));
            body.add(CHANNEL_SETPOINT.equals(channel) ? "setpoint" : "regulation", values);
        }
        return new PatchRequest("/api/rooms/" + roomId, body);
    }

    public static PatchRequest livingZonePatch(String channel, Command command) {
        if (!CHANNEL_MANUAL.equals(channel) || !(command instanceof OnOffType onOff)) {
            throw new IllegalArgumentException("Living zone supports manual mode ON or OFF");
        }
        JsonObject body = new JsonObject();
        body.add("name", GSON.toJsonTree(Zone.LIVING));
        body.add("regulationType",
                GSON.toJsonTree(onOff == OnOffType.ON ? RegulationType.MANUAL : RegulationType.SCHEDULE));
        return new PatchRequest("/api/zones/living", body);
    }

    public static PatchRequest vacationTemperaturePatch(WorldState snapshot, Command command) {
        TemperatureSetting setting = snapshot.vacationTemperature();
        var temperature = new TemperatureSettingDTO();
        temperature.setpoint = temperatureValue(snapshot.unit(), command, setting == null ? null : setting.minimum(),
                setting == null ? null : setting.maximum());
        var body = new TemperatureSettingsDTO();
        body.vacationTemperature = temperature;
        return new PatchRequest("/api/settings/temperature", GSON.toJsonTree(body).getAsJsonObject());
    }

    private static BigDecimal temperatureValue(@Nullable Unit<Temperature> scale, Command command,
            @Nullable BigDecimal minimum, @Nullable BigDecimal maximum) {
        if (scale == null || minimum == null || maximum == null) {
            throw new IllegalArgumentException("Temperature scale or limits unavailable");
        }
        BigDecimal value;
        if (command instanceof QuantityType<?> quantity) {
            var converted = quantity.toUnit(scale);
            if (converted == null) {
                throw new IllegalArgumentException("Not a temperature quantity");
            }
            // Remove unit-conversion rounding noise before comparing controller limits.
            value = converted.toBigDecimal().setScale(6, RoundingMode.HALF_UP).stripTrailingZeros();
        } else if (command instanceof DecimalType decimal) {
            value = decimal.toBigDecimal();
        } else {
            throw new IllegalArgumentException("Unsupported setpoint command");
        }
        if (value.compareTo(minimum) < 0 || value.compareTo(maximum) > 0) {
            throw new IllegalArgumentException("Setpoint outside controller limits");
        }
        return value;
    }
}
