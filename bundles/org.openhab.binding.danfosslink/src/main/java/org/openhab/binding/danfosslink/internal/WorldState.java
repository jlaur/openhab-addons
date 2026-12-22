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
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import javax.measure.Unit;
import javax.measure.quantity.Temperature;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.danfosslink.internal.protocol.Alarms;
import org.openhab.binding.danfosslink.internal.protocol.dto.ModeDTO;
import org.openhab.binding.danfosslink.internal.protocol.dto.ModeState;
import org.openhab.binding.danfosslink.internal.protocol.dto.ModeType;
import org.openhab.binding.danfosslink.internal.protocol.dto.RegulationType;
import org.openhab.binding.danfosslink.internal.protocol.dto.RoomDTO;
import org.openhab.binding.danfosslink.internal.protocol.dto.SystemInfoDTO;
import org.openhab.binding.danfosslink.internal.protocol.dto.SystemStatusDTO;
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
        try {
            WorldDTO response = Objects.requireNonNull(GSON.fromJson(world, WorldDTO.class));
            var modes = response.modes;
            if (modes != null && modes.contains(null)) {
                throw new IOException("Null mode entry in world response");
            }
            Unit<Temperature> unit = null;
            var settings = response.temperatureSettings;
            String scale = settings == null ? null : settings.temperatureScale;
            if ("Celcius".equals(scale)) {
                unit = SIUnits.CELSIUS;
            } else if ("Fahrenheit".equals(scale)) {
                unit = ImperialUnits.FAHRENHEIT;
            }
            Map<Integer, Room> rooms = new LinkedHashMap<>();
            var allRooms = response.allRooms;
            if (allRooms == null) {
                throw new IOException("Missing room list");
            }
            for (RoomDTO room : allRooms) {
                var identifier = room.id;
                if (identifier == null) {
                    throw new IOException("Missing room ID");
                }
                int id = identifier.intValueExact();
                if (id < 0 || rooms.containsKey(id)) {
                    throw new IOException("Invalid or duplicate room ID");
                }
                String name = room.name;
                var setpoint = room.setpoint;
                var regulation = room.regulation;
                BigDecimal temperature = Boolean.FALSE.equals(room.hasTemperatureSensor) ? null
                        : room.ambientTemperature;
                rooms.put(id,
                        new Room(id, name == null ? "Room " + id : name, temperature,
                                setpoint == null ? null : setpoint.temperature, room.minSetpoint, room.maxSetpoint,
                                room.regulationState, regulation == null ? null : regulation.atHomeSetpoint,
                                regulation == null ? null : regulation.awaySetpoint,
                                regulation == null ? null : regulation.manualSetpoint,
                                regulation == null ? null : regulation.type, room.zone));
            }
            SystemInfoDTO info = response.systemInfo;
            SystemStatusDTO status = response.systemStatus;
            String currentState = status == null ? null : status.currentState;
            if (currentState != null) {
                // The app uses the first component when the controller reports a composite state.
                currentState = currentState.split(",", 2)[0].trim();
                if (currentState.isEmpty()) {
                    currentState = null;
                }
            }
            var vacationTemperature = settings == null ? null : settings.vacationTemperature;
            return new WorldState(Map.copyOf(rooms), unit, info == null ? null : info.brandingType(),
                    info == null ? null : info.serialNo(), info == null ? null : info.version(),
                    info == null ? null : info.getSystemTime(), mode(response, ModeType.VACATION, zone),
                    activeMode(response, ModeType.PAUSE, zone), activeMode(response, ModeType.AT_HOME, zone),
                    currentState,
                    vacationTemperature == null ? null
                            : new TemperatureSetting(vacationTemperature.setpoint, vacationTemperature.minSetpoint,
                                    vacationTemperature.maxSetpoint),
                    alarms(response.allUnresolvedAlarms), status == null ? null : status.outdoorTemperature);
        } catch (RuntimeException e) {
            throw new IOException("Malformed world response", e);
        }
    }

    private static @Nullable Alarms alarms(@Nullable JsonElement value) {
        try {
            return Alarms.parse(value);
        } catch (IOException e) {
            LoggerFactory.getLogger(WorldState.class).debug("Unresolved alarms unavailable: {}", e.getMessage());
            return null;
        }
    }

    private static @Nullable Mode activeMode(WorldDTO world, ModeType type, @Nullable ZoneId zone) {
        Mode mode = mode(world, type, zone);
        return mode == null || mode.state() == ModeState.PLANNED ? null : mode;
    }

    private static @Nullable Mode mode(WorldDTO world, ModeType type, @Nullable ZoneId zone) {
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
                result = new Mode(state, response.getStartTime(localZone), response.getEndTime(localZone), localZone);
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
        return type == RegulationType.MANUAL ? OnOffType.ON
                : type == RegulationType.SCHEDULE ? OnOffType.OFF : UnDefType.UNDEF;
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
