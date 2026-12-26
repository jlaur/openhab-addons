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

import static org.openhab.binding.danfosslink.internal.ProtocolJson.GSON;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.measure.Unit;
import javax.measure.quantity.Temperature;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.danfosslink.internal.exception.MalformedResponseException;
import org.openhab.binding.danfosslink.internal.protocol.Alarms;
import org.openhab.binding.danfosslink.internal.protocol.dto.ModeDTO;
import org.openhab.binding.danfosslink.internal.protocol.dto.ModeState;
import org.openhab.binding.danfosslink.internal.protocol.dto.ModeType;
import org.openhab.binding.danfosslink.internal.protocol.dto.RegulationType;
import org.openhab.binding.danfosslink.internal.protocol.dto.RoomDTO;
import org.openhab.binding.danfosslink.internal.protocol.dto.SystemInfoDTO;
import org.openhab.binding.danfosslink.internal.protocol.dto.SystemStatusDTO;
import org.openhab.binding.danfosslink.internal.protocol.dto.TemperatureSettingDTO;
import org.openhab.binding.danfosslink.internal.protocol.dto.WorldDTO;
import org.openhab.binding.danfosslink.internal.protocol.dto.Zone;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.unit.ImperialUnits;
import org.openhab.core.library.unit.SIUnits;
import org.openhab.core.types.State;
import org.openhab.core.types.UnDefType;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;

/**
 * A consistent controller snapshot with parsed values and derived channel states.
 *
 * @author Jacob Laursen - Initial contribution
 */
@NonNullByDefault
public record WorldState(Map<Integer, Room> rooms, @Nullable Unit<Temperature> unit, @Nullable String brandingType,
        @Nullable String serialNumber, @Nullable String firmware, @Nullable ZonedDateTime systemTime,
        @Nullable Mode vacation, @Nullable Mode pause, @Nullable Mode home, @Nullable String currentState,
        @Nullable TemperatureSetting vacationTemperature, @Nullable Alarms alarms,
        @Nullable BigDecimal outdoorTemperature) {

    public record TemperatureSetting(@Nullable BigDecimal setpoint, @Nullable BigDecimal minimum,
            @Nullable BigDecimal maximum) {
    }

    public record Mode(ModeState state, @Nullable Instant start, @Nullable Instant end, @Nullable ZoneId localZone) {
    }

    public record Room(int id, String name, @Nullable BigDecimal temperature, @Nullable BigDecimal setpoint,
            @Nullable BigDecimal minimum, @Nullable BigDecimal maximum, @Nullable String regulationState,
            @Nullable BigDecimal homeSetpoint, @Nullable BigDecimal awaySetpoint, @Nullable BigDecimal manualSetpoint,
            @Nullable RegulationType regulationType, @Nullable Zone zone) {
    }

    public static WorldState parse(JsonObject world) throws IOException {
        return parse(world, null);
    }

    public static WorldState parse(JsonObject world, @Nullable ZoneId zone) throws IOException {
        WorldDTO response;
        try {
            response = GSON.fromJson(world, WorldDTO.class);
        } catch (JsonParseException e) {
            throw new MalformedResponseException("Malformed world response", e);
        }
        if (response == null) {
            throw new MalformedResponseException("Missing world response");
        }
        var modes = response.modes;
        if (modes != null && modes.contains(null)) {
            throw new MalformedResponseException("Null mode entry in world response");
        }
        var settings = response.temperatureSettings;
        Unit<Temperature> unit = temperatureUnit(settings == null ? null : settings.temperatureScale);
        Map<Integer, Room> rooms = rooms(response.allRooms);
        SystemInfoDTO info = response.systemInfo;
        SystemStatusDTO status = response.systemStatus;
        return new WorldState(rooms, unit, info == null ? null : info.brandingType(),
                info == null ? null : info.serialNo(), info == null ? null : info.version(),
                info == null ? null : info.getSystemTime(), mode(response, ModeType.VACATION, zone),
                activeMode(response, ModeType.PAUSE, zone), activeMode(response, ModeType.AT_HOME, zone),
                currentState(status == null ? null : status.currentState),
                temperatureSetting(settings == null ? null : settings.vacationTemperature),
                alarms(response.allUnresolvedAlarms), status == null ? null : status.outdoorTemperature);
    }

    private static @Nullable Unit<Temperature> temperatureUnit(@Nullable String scale) {
        if ("Celcius".equals(scale)) {
            return SIUnits.CELSIUS;
        }
        if ("Fahrenheit".equals(scale)) {
            return ImperialUnits.FAHRENHEIT;
        }
        return null;
    }

    private static Map<Integer, Room> rooms(@Nullable List<? extends @Nullable RoomDTO> allRooms) throws IOException {
        Map<Integer, Room> rooms = new LinkedHashMap<>();
        if (allRooms == null) {
            throw new MalformedResponseException("Missing room list");
        }
        for (@Nullable
        RoomDTO room : allRooms) {
            if (room == null) {
                throw new MalformedResponseException("Null room entry in world response");
            }
            var identifier = room.id;
            if (identifier == null) {
                throw new MalformedResponseException("Missing room ID");
            }
            int id;
            try {
                id = identifier.intValueExact();
            } catch (ArithmeticException e) {
                throw new MalformedResponseException("Room ID is not an integer in range", e);
            }
            if (id < 0 || rooms.containsKey(id)) {
                throw new MalformedResponseException("Invalid or duplicate room ID");
            }
            String name = room.name;
            var setpoint = room.setpoint;
            var regulation = room.regulation;
            BigDecimal temperature = Boolean.FALSE.equals(room.hasTemperatureSensor) ? null : room.ambientTemperature;
            rooms.put(id,
                    new Room(id, name == null ? "Room " + id : name, temperature,
                            setpoint == null ? null : setpoint.temperature, room.minSetpoint, room.maxSetpoint,
                            room.regulationState, regulation == null ? null : regulation.atHomeSetpoint,
                            regulation == null ? null : regulation.awaySetpoint,
                            regulation == null ? null : regulation.manualSetpoint,
                            regulation == null ? null : regulation.type, room.zone));
        }
        return Map.copyOf(rooms);
    }

    private static @Nullable String currentState(@Nullable String value) {
        if (value == null) {
            return null;
        }
        // The app uses the first component when the controller reports a composite state.
        String state = value.split(",", 2)[0].trim();
        return state.isEmpty() ? null : state;
    }

    private static @Nullable TemperatureSetting temperatureSetting(@Nullable TemperatureSettingDTO setting) {
        return setting == null ? null
                : new TemperatureSetting(setting.setpoint, setting.minSetpoint, setting.maxSetpoint);
    }

    private static @Nullable Alarms alarms(@Nullable JsonElement value) {
        try {
            return Alarms.parse(value);
        } catch (IOException e) {
            LoggerFactory.getLogger(WorldState.class).debug("Unresolved alarms unavailable: {}", e.getMessage());
            return null;
        }
    }

    private static @Nullable Mode activeMode(WorldDTO world, ModeType type, @Nullable ZoneId zone)
            throws MalformedResponseException {
        Mode mode = mode(world, type, zone);
        return mode == null || mode.state() == ModeState.PLANNED ? null : mode;
    }

    private static @Nullable Mode mode(WorldDTO world, ModeType type, @Nullable ZoneId zone)
            throws MalformedResponseException {
        var modes = world.modes;
        if (modes == null) {
            return null;
        }
        var info = world.systemInfo;
        if (info != null && info.systemTime() != null && info.getSystemTime() == null) {
            return null;
        }
        ZoneOffset localOffset = info == null ? null : info.getLocalTimeOffset();
        ZoneId localZone = localOffset == null ? null : zone == null ? localOffset : zone;
        Mode result = null;
        for (ModeDTO response : modes) {
            if (type == response.type()) {
                ModeState state = response.state();
                if (result != null || state == null) {
                    return null;
                }
                try {
                    result = new Mode(state, response.getStartTime(localZone), response.getEndTime(localZone),
                            localZone);
                } catch (DateTimeException e) {
                    throw new MalformedResponseException("Mode timestamp cannot be converted", e);
                }
            }
        }
        return result;
    }

    public State livingZoneManualState() {
        RegulationType type = null;
        for (Room room : rooms.values()) {
            if (room.zone() == Zone.LIVING) {
                RegulationType memberType = room.regulationType();
                if (memberType == null || (type != null && type != memberType)) {
                    return UnDefType.UNDEF;
                }
                type = memberType;
            }
        }
        return switch (type) {
            case MANUAL -> OnOffType.ON;
            case SCHEDULE -> OnOffType.OFF;
            case null -> UnDefType.UNDEF;
        };
    }

    public State outdoorTemperatureState() {
        BigDecimal value = outdoorTemperature;
        Unit<Temperature> scale = unit;
        return value == null || scale == null ? UnDefType.UNDEF : new QuantityType<>(value, scale);
    }

    public State vacationTemperatureState() {
        TemperatureSetting setting = vacationTemperature;
        BigDecimal value = setting == null ? null : setting.setpoint();
        Unit<Temperature> scale = unit;
        return value == null || scale == null ? UnDefType.UNDEF : new QuantityType<>(value, scale);
    }
}
