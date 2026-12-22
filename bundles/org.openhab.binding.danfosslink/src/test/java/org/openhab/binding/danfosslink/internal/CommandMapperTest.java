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

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.types.Command;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Command routing, unit conversion, limits, and serialized patch bodies.
 *
 * @author Jacob Laursen - Initial contribution
 */
@NonNullByDefault
class CommandMapperTest {
    private static JsonObject world() {
        return JsonParser.parseString("""
                {"temperatureSettings":{"temperatureScale":"Celcius"},
                 "systemInfo":{"serialNo":"123","version":"4.2"},
                 "allRooms":[{"id":0,"name":"Room","ambientTemperature":20.5,
                 "setpoint":{"temperature":21},"minSetpoint":6,"maxSetpoint":28,
                 "regulationState":"Heating"}]}
                """).getAsJsonObject();
    }

    private static void assertRoomSetpoint(WorldState snapshot, Command command, int expected) {
        var request = CommandMapper.roomPatch(snapshot, 0, "setpoint", command);
        assertEquals("/api/rooms/0", request.uri());
        assertEquals(JsonParser.parseString("{\"id\":0,\"setpoint\":{\"temperature\":" + expected + "}}"),
                request.body());
    }

    @Test
    void roomCommandsRespectScaleAndLimits() throws Exception {
        var state = WorldState.parse(world());
        assertRoomSetpoint(state, new QuantityType<>("82.4 °F"), 28);
        assertRoomSetpoint(state, new QuantityType<>("42.8 °F"), 6);
        assertRoomSetpoint(state, new QuantityType<>("68 °F"), 20);
        assertRoomSetpoint(state, new DecimalType(6), 6);
        assertRoomSetpoint(state, new DecimalType(28), 28);
        assertThrows(IllegalArgumentException.class,
                () -> CommandMapper.roomPatch(state, 0, "setpoint", new DecimalType(29)));
        assertThrows(IllegalArgumentException.class,
                () -> CommandMapper.roomPatch(state, 1, "setpoint", new DecimalType(20)));
        assertThrows(IllegalArgumentException.class,
                () -> CommandMapper.roomPatch(state, 0, "setpoint", new QuantityType<>("20 W")));
        var json = world();
        json.getAsJsonObject("temperatureSettings").addProperty("temperatureScale", "Fahrenheit");
        var room = json.getAsJsonArray("allRooms").get(0).getAsJsonObject();
        room.addProperty("minSetpoint", 40);
        room.addProperty("maxSetpoint", 85);
        assertRoomSetpoint(WorldState.parse(json), new QuantityType<>("20 °C"), 68);
    }

    @Test
    void persistentSetpointsArePatchedIndependently() throws Exception {
        var json = world();
        var room = json.getAsJsonArray("allRooms").get(0).getAsJsonObject();
        room.add("regulation", JsonParser.parseString("""
                {"type":"Schedule","atHomeSetpoint":22,"awaySetpoint":17,"manualSetpoint":20}
                """));
        room.addProperty("zone", "Living");
        var state = WorldState.parse(json);
        for (var entry : Map.of("home-setpoint", "atHomeSetpoint", "away-setpoint", "awaySetpoint", "manual-setpoint",
                "manualSetpoint").entrySet()) {
            var patch = CommandMapper.roomPatch(state, 0, entry.getKey(), new QuantityType<>("68 °F"));
            assertEquals("/api/rooms/0", patch.uri());
            assertEquals(JsonParser.parseString("{\"id\":0,\"regulation\":{\"" + entry.getValue() + "\":20}}"),
                    patch.body());
            assertThrows(IllegalArgumentException.class,
                    () -> CommandMapper.roomPatch(state, 0, entry.getKey(), new DecimalType(40)));
        }
        assertEquals(JsonParser.parseString("{\"id\":0,\"setpoint\":{\"temperature\":21}}"),
                CommandMapper.roomPatch(state, 0, "setpoint", new DecimalType(21)).body());
    }

    @Test
    void manualModeUsesDifferentRoomAndZoneRequests() throws Exception {
        var json = world();
        var room = json.getAsJsonArray("allRooms").get(0).getAsJsonObject();
        room.addProperty("zone", "None");
        for (var mode : OnOffType.values()) {
            String type = mode == OnOffType.ON ? "Manual" : "Schedule";
            room.addProperty("zone", "None");
            var patch = CommandMapper.roomPatch(WorldState.parse(json), 0, "manual", mode);
            assertEquals("/api/rooms/0", patch.uri());
            assertEquals(JsonParser.parseString("{\"id\":0,\"regulation\":{\"type\":\"" + type + "\"}}"), patch.body());
            room.addProperty("zone", "Living");
            patch = CommandMapper.roomPatch(WorldState.parse(json), 0, "manual", mode);
            assertEquals("/api/zones/living", patch.uri());
            assertEquals(JsonParser.parseString("{\"name\":\"Living\",\"regulationType\":\"" + type + "\"}"),
                    patch.body());
        }
        assertThrows(IllegalArgumentException.class,
                () -> CommandMapper.roomPatch(WorldState.parse(json), 0, "manual", new DecimalType(1)));
        room.remove("zone");
        assertThrows(IllegalArgumentException.class,
                () -> CommandMapper.roomPatch(WorldState.parse(json), 0, "manual", OnOffType.ON));
        room.addProperty("zone", "Unexpected");
        assertThrows(IllegalArgumentException.class,
                () -> CommandMapper.roomPatch(WorldState.parse(json), 0, "manual", OnOffType.OFF));
    }

    @Test
    void roomMembershipCommandsAreNotSupported() throws Exception {
        var state = WorldState.parse(world());
        assertThrows(IllegalArgumentException.class,
                () -> CommandMapper.roomPatch(state, 0, "living-zone", OnOffType.ON));
    }

    @Test
    void vacationTemperatureUsesSettingsLimitsAndSerializesOnlyTheSetpoint() throws Exception {
        var json = world();
        var settings = json.getAsJsonObject("temperatureSettings");
        settings.add("vacationTemperature", JsonParser.parseString("""
                {"setpoint":15,"minSetpoint":5,"maxSetpoint":35}
                """));
        var state = WorldState.parse(json);
        for (var entry : Map.of("41 °F", 5, "95 °F", 35).entrySet()) {
            var patch = CommandMapper.vacationTemperaturePatch(state, new QuantityType<>(entry.getKey()));
            assertEquals("/api/settings/temperature", patch.uri());
            assertEquals(JsonParser.parseString("{\"vacationTemperature\":{\"setpoint\":" + entry.getValue() + "}}"),
                    patch.body());
        }
        assertThrows(IllegalArgumentException.class,
                () -> CommandMapper.vacationTemperaturePatch(state, new DecimalType(4)));
        assertThrows(IllegalArgumentException.class,
                () -> CommandMapper.vacationTemperaturePatch(state, new DecimalType(36)));
        assertThrows(IllegalArgumentException.class,
                () -> CommandMapper.vacationTemperaturePatch(state, new QuantityType<>("15 W")));
        assertThrows(IllegalArgumentException.class, () -> CommandMapper.vacationTemperaturePatch(state, OnOffType.ON));
        settings.addProperty("temperatureScale", "Fahrenheit");
        settings.add("vacationTemperature", JsonParser.parseString("""
                {"setpoint":59,"minSetpoint":41,"maxSetpoint":95}
                """));
        var fahrenheit = WorldState.parse(json);
        assertEquals(JsonParser.parseString("{\"vacationTemperature\":{\"setpoint\":59}}"),
                CommandMapper.vacationTemperaturePatch(fahrenheit, new QuantityType<>("15 °C")).body());
    }

    @Test
    void vacationTemperatureRequiresKnownScaleAndLimitsForCommands() throws Exception {
        var json = world();
        var settings = json.getAsJsonObject("temperatureSettings");
        for (String value : new String[] { "null", "{}", "{\"setpoint\":15}", "{\"minSetpoint\":5}",
                "{\"maxSetpoint\":35}", "{\"minSetpoint\":35,\"maxSetpoint\":5}" }) {
            settings.add("vacationTemperature", JsonParser.parseString(value));
            var state = WorldState.parse(json);
            assertThrows(IllegalArgumentException.class,
                    () -> CommandMapper.vacationTemperaturePatch(state, new DecimalType(15)));
        }
        settings.remove("vacationTemperature");
        assertThrows(IllegalArgumentException.class,
                () -> CommandMapper.vacationTemperaturePatch(WorldState.parse(json), new DecimalType(15)));
        settings.add("vacationTemperature",
                JsonParser.parseString("{\"setpoint\":15,\"minSetpoint\":5,\"maxSetpoint\":35}"));
        settings.addProperty("temperatureScale", "Unknown");
        var state = WorldState.parse(json);
        assertThrows(IllegalArgumentException.class,
                () -> CommandMapper.vacationTemperaturePatch(state, new DecimalType(15)));
    }

    @Test
    void roomTemperatureRequiresKnownScaleAndLimits() throws Exception {
        for (String missing : new String[] { "minSetpoint", "maxSetpoint" }) {
            var json = world();
            json.getAsJsonArray("allRooms").get(0).getAsJsonObject().remove(missing);
            var state = WorldState.parse(json);
            assertThrows(IllegalArgumentException.class,
                    () -> CommandMapper.roomPatch(state, 0, "setpoint", new DecimalType(20)));
        }
        var json = world();
        json.getAsJsonObject("temperatureSettings").addProperty("temperatureScale", "Unknown");
        var state = WorldState.parse(json);
        assertThrows(IllegalArgumentException.class,
                () -> CommandMapper.roomPatch(state, 0, "setpoint", new DecimalType(20)));
    }

    @Test
    void livingZoneManualCommandsSerializeExpectedRequests() {
        for (var mode : OnOffType.values()) {
            var patch = CommandMapper.livingZonePatch("manual", mode);
            assertEquals("/api/zones/living", patch.uri());
            assertEquals("Living", patch.body().get("name").getAsString());
            assertEquals(mode == OnOffType.ON ? "Manual" : "Schedule",
                    patch.body().get("regulationType").getAsString());
        }
        assertThrows(IllegalArgumentException.class, () -> CommandMapper.livingZonePatch("manual", new DecimalType(1)));
        assertThrows(IllegalArgumentException.class, () -> CommandMapper.livingZonePatch("setpoint", OnOffType.ON));
    }
}
