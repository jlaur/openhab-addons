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
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.Socket;
import java.util.HashMap;
import java.util.Map;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;
import org.openhab.binding.danfosslink.internal.exception.MalformedResponseException;
import org.openhab.binding.danfosslink.internal.protocol.Identity;
import org.openhab.binding.danfosslink.internal.protocol.Operation;
import org.openhab.binding.danfosslink.internal.protocol.dto.ModeState;
import org.openhab.binding.danfosslink.internal.protocol.dto.RegulationType;
import org.openhab.binding.danfosslink.internal.protocol.dto.Zone;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.unit.SIUnits;
import org.openhab.core.storage.Storage;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Unit conversion, input validation, persistence, and cancellation boundaries.
 *
 * @author Jacob Laursen - Initial contribution
 */
@NonNullByDefault
class WorldStateTest {
    private interface StringStorage extends Storage<String> {
    }

    private static JsonObject world() {
        return JsonParser.parseString("""
                {"temperatureSettings":{"temperatureScale":"Celcius"},
                 "systemInfo":{"serialNo":"123","version":"4.2"},
                 "allRooms":[{"id":0,"name":"Room","ambientTemperature":20.5,
                 "setpoint":{"temperature":21},"minSetpoint":6,"maxSetpoint":28,
                 "regulationState":"Heating"}]}
                """).getAsJsonObject();
    }

    @Test
    void roomTemperaturesAndSystemInformationAreParsed() throws Exception {
        var state = WorldState.parse(world());
        assertEquals(SIUnits.CELSIUS, state.unit());
        assertEquals("123", state.serialNumber());
        assertEquals("4.2", state.firmware());
        assertEquals(new BigDecimal("20.5"), java.util.Objects.requireNonNull(state.rooms().get(0)).temperature());
    }

    @Test
    void persistentSetpointsAreParsedIndependently() throws Exception {
        var json = world();
        var room = json.getAsJsonArray("allRooms").get(0).getAsJsonObject();
        room.add("regulation", JsonParser.parseString("""
                {"type":"Schedule","atHomeSetpoint":22,"awaySetpoint":17,"manualSetpoint":20}
                """));
        room.addProperty("zone", "Living");
        var parsed = java.util.Objects.requireNonNull(WorldState.parse(json).rooms().get(0));
        assertEquals(new BigDecimal("22"), parsed.homeSetpoint());
        assertEquals(new BigDecimal("17"), parsed.awaySetpoint());
        assertEquals(new BigDecimal("20"), parsed.manualSetpoint());
        assertEquals(RegulationType.SCHEDULE, parsed.regulationType());
        assertEquals(Zone.LIVING, parsed.zone());
    }

    @Test
    void vacationTemperatureUsesReportedScaleAndPreservesMissingValues() throws Exception {
        var json = world();
        var settings = json.getAsJsonObject("temperatureSettings");
        assertEquals(org.openhab.core.types.UnDefType.UNDEF, WorldState.parse(json).vacationTemperatureState());
        settings.add("vacationTemperature", JsonParser.parseString("""
                {"setpoint":15,"minSetpoint":5,"maxSetpoint":35}
                """));
        assertEquals(new QuantityType<>("15 °C"), WorldState.parse(json).vacationTemperatureState());
        settings.addProperty("temperatureScale", "Fahrenheit");
        settings.add("vacationTemperature", JsonParser.parseString("""
                {"setpoint":59,"minSetpoint":41,"maxSetpoint":95}
                """));
        assertEquals(new QuantityType<>("59 °F"), WorldState.parse(json).vacationTemperatureState());
        settings.addProperty("temperatureScale", "Unknown");
        assertEquals(org.openhab.core.types.UnDefType.UNDEF, WorldState.parse(json).vacationTemperatureState());
    }

    @Test
    void outdoorTemperatureUsesReportedScaleAndPreservesMissingValues() throws Exception {
        var json = world();
        assertEquals(org.openhab.core.types.UnDefType.UNDEF, WorldState.parse(json).outdoorTemperatureState());
        var status = new JsonObject();
        json.add("systemStatus", status);
        assertEquals(org.openhab.core.types.UnDefType.UNDEF, WorldState.parse(json).outdoorTemperatureState());
        for (String value : new String[] { "-4.5", "0", "12.3" }) {
            status.addProperty("outdoorTemperature", new BigDecimal(value));
            assertEquals(new QuantityType<>(new BigDecimal(value), SIUnits.CELSIUS),
                    WorldState.parse(json).outdoorTemperatureState());
        }
        json.getAsJsonObject("temperatureSettings").addProperty("temperatureScale", "Fahrenheit");
        assertEquals(new QuantityType<>(new BigDecimal("12.3"), org.openhab.core.library.unit.ImperialUnits.FAHRENHEIT),
                WorldState.parse(json).outdoorTemperatureState());
        json.getAsJsonObject("temperatureSettings").addProperty("temperatureScale", "Unknown");
        assertEquals(org.openhab.core.types.UnDefType.UNDEF, WorldState.parse(json).outdoorTemperatureState());
        json.remove("temperatureSettings");
        assertEquals(org.openhab.core.types.UnDefType.UNDEF, WorldState.parse(json).outdoorTemperatureState());
        status.add("outdoorTemperature", com.google.gson.JsonNull.INSTANCE);
        json.add("temperatureSettings", world().get("temperatureSettings"));
        assertEquals(org.openhab.core.types.UnDefType.UNDEF, WorldState.parse(json).outdoorTemperatureState());
    }

    @Test
    void currentStateIsIndependentOfHomeOverrideAndAcceptsFutureValues() throws Exception {
        var json = world();
        assertNull(WorldState.parse(json).currentState());
        json.add("modes", JsonParser.parseString("""
                [{"type":"AtHome","state":"Inactive"}]
                """));
        var status = new JsonObject();
        json.add("systemStatus", status);
        assertNull(WorldState.parse(json).currentState());
        for (String value : new String[] { "AtHome", "Away", "Asleep", "Vacation", "Pause", "Manual", "FutureState" }) {
            status.addProperty("currentState", value);
            var snapshot = WorldState.parse(json);
            assertEquals(value, snapshot.currentState());
            assertEquals(ModeState.INACTIVE, java.util.Objects.requireNonNull(snapshot.home()).state());
        }
        status.addProperty("currentState", "AtHome, Away");
        assertEquals("AtHome", WorldState.parse(json).currentState());
        status.addProperty("currentState", " ");
        assertNull(WorldState.parse(json).currentState());
        status.add("currentState", com.google.gson.JsonNull.INSTANCE);
        assertNull(WorldState.parse(json).currentState());
    }

    @Test
    void missingAndUnknownValuesAreNotInvented() throws Exception {
        var json = world();
        json.getAsJsonObject("temperatureSettings").addProperty("temperatureScale", "Unknown");
        var room = json.getAsJsonArray("allRooms").get(0).getAsJsonObject();
        room.remove("ambientTemperature");
        room.remove("setpoint");
        var state = WorldState.parse(json);
        assertNull(state.unit());
        assertNull(java.util.Objects.requireNonNull(state.rooms().get(0)).temperature());
        assertNull(java.util.Objects.requireNonNull(state.rooms().get(0)).setpoint());
        json.getAsJsonArray("allRooms").add(room.deepCopy());
        assertThrows(MalformedResponseException.class, () -> WorldState.parse(json));
        assertThrows(MalformedResponseException.class, () -> WorldState.parse(new JsonObject()));
    }

    @Test
    void pairingSurvivesNewStoreInstance() throws Exception {
        Storage<String> storage = mock(StringStorage.class);
        Map<String, String> values = new HashMap<>();
        when(storage.get(anyString())).thenAnswer(call -> values.get(call.getArgument(0)));
        when(storage.put(anyString(), anyString()))
                .thenAnswer(call -> values.put(call.getArgument(0), call.getArgument(1)));
        var first = new PairingStore(storage).load("controller");
        var controller = Identity.generate().certificate;
        new PairingStore(storage).save("controller", new PairingStore.Credentials(first.identity, controller));
        var loaded = new PairingStore(storage).load("controller");
        assertEquals(first.identity.encode(), loaded.identity.encode());
        assertEquals(controller, loaded.controller);
        for (String invalid : new String[] { "{}", "null", "[]", "{\"identity\":null}", "{\"identity\":{}}",
                "{\"identity\":42}", "not JSON" }) {
            values.put("broken", invalid);
            assertThrows(IOException.class, () -> new PairingStore(storage).load("broken"));
        }
        var invalidCertificate = new JsonObject();
        invalidCertificate.addProperty("identity", first.identity.encode());
        for (String invalid : new String[] { "null", "{}", "\"%%%\"" }) {
            invalidCertificate.add("controller", JsonParser.parseString(invalid));
            values.put("broken", invalidCertificate.toString());
            assertThrows(IOException.class, () -> new PairingStore(storage).load("broken"));
        }
    }

    @Test
    void cancellationClosesExistingAndFutureSockets() throws Exception {
        var operation = new Operation();
        var socket = new Socket();
        operation.add(socket);
        operation.close();
        assertTrue(socket.isClosed());
        assertThrows(IOException.class, operation::check);
        var later = new Socket();
        assertThrows(IOException.class, () -> operation.add(later));
        assertTrue(later.isClosed());
        operation.close();
    }

    @Test
    void roomEnumsPreserveUnknownAndMissingValuesAsUnavailable() throws Exception {
        var json = world();
        var room = json.getAsJsonArray("allRooms").get(0).getAsJsonObject();
        for (String value : new String[] { "\"Unexpected\"", "null" }) {
            room.add("zone", JsonParser.parseString(value));
            room.add("regulation", JsonParser.parseString("{\"type\":" + value + "}"));
            var state = WorldState.parse(json);
            var parsed = java.util.Objects.requireNonNull(state.rooms().get(0));
            assertNull(parsed.zone());
            assertNull(parsed.regulationType());
            assertEquals(new BigDecimal("20.5"), parsed.temperature());
        }
        room.addProperty("zone", "None");
        room.add("regulation", JsonParser.parseString("{\"type\":\"Manual\"}"));
        var parsed = java.util.Objects.requireNonNull(WorldState.parse(json).rooms().get(0));
        assertEquals(Zone.NONE, parsed.zone());
        assertEquals(RegulationType.MANUAL, parsed.regulationType());
    }

    @Test
    void absentRegulationDoesNotInventPersistentSettings() throws Exception {
        var parsed = java.util.Objects.requireNonNull(WorldState.parse(world()).rooms().get(0));
        assertNull(parsed.homeSetpoint());
        assertNull(parsed.awaySetpoint());
        assertNull(parsed.manualSetpoint());
        assertNull(parsed.regulationType());
        assertNull(parsed.zone());
    }

    @Test
    void livingZoneStateRequiresConsistentKnownMemberModes() throws Exception {
        var json = JsonParser.parseString("""
                {"allRooms":[
                {"id":0,"zone":"Living","regulation":{"type":"Manual"}},
                {"id":1,"zone":"Living","regulation":{"type":"Manual"}},
                {"id":2,"zone":"None","regulation":{"type":"Schedule"}}]}
                """).getAsJsonObject();
        assertEquals(org.openhab.core.library.types.OnOffType.ON, WorldState.parse(json).livingZoneManualState());
        var rooms = json.getAsJsonArray("allRooms");
        rooms.get(0).getAsJsonObject().getAsJsonObject("regulation").addProperty("type", "Schedule");
        assertEquals(org.openhab.core.types.UnDefType.UNDEF, WorldState.parse(json).livingZoneManualState());
        rooms.get(1).getAsJsonObject().getAsJsonObject("regulation").addProperty("type", "Schedule");
        assertEquals(org.openhab.core.library.types.OnOffType.OFF, WorldState.parse(json).livingZoneManualState());
        rooms.get(1).getAsJsonObject().getAsJsonObject("regulation").addProperty("type", "Unknown");
        assertEquals(org.openhab.core.types.UnDefType.UNDEF, WorldState.parse(json).livingZoneManualState());
        rooms.get(1).getAsJsonObject().remove("regulation");
        assertEquals(org.openhab.core.types.UnDefType.UNDEF, WorldState.parse(json).livingZoneManualState());
        rooms.get(0).getAsJsonObject().addProperty("zone", "None");
        rooms.get(1).getAsJsonObject().addProperty("zone", "None");
        assertEquals(org.openhab.core.types.UnDefType.UNDEF, WorldState.parse(json).livingZoneManualState());
    }

    @Test
    void vacationModesAreOptionalAndLocalTimestampsUseControllerOffset() throws Exception {
        var json = world();
        assertNull(WorldState.parse(json).vacation());
        json.getAsJsonObject("systemInfo").addProperty("systemTime", "2026-10-16T14:00:00+02:00");
        json.add("modes", JsonParser.parseString("""
                [{"type":"Pause","state":"Inactive"},{"type":"Vacation","state":"Planned",
                "startTime":"2026-10-20T14:00:00","endTime":"2026-10-22T14:00:00"}]
                """));
        var vacation = java.util.Objects.requireNonNull(WorldState.parse(json).vacation());
        assertEquals(ModeState.PLANNED, vacation.state());
        assertEquals(java.time.Instant.parse("2026-10-20T12:00:00Z"), vacation.start());
        var mode = json.getAsJsonArray("modes").get(1).getAsJsonObject();
        mode.addProperty("state", "Unknown");
        assertNull(WorldState.parse(json).vacation());
        mode.addProperty("state", "Planned");
        mode.addProperty("startTime", "not-a-date");
        assertThrows(MalformedResponseException.class, () -> WorldState.parse(json));
        mode.remove("startTime");
        mode.remove("endTime");
        mode.addProperty("state", "Inactive");
        vacation = java.util.Objects.requireNonNull(WorldState.parse(json).vacation());
        assertNull(vacation.start());
        assertNull(vacation.end());
        json.getAsJsonArray("modes").add(mode.deepCopy());
        assertNull(WorldState.parse(json).vacation());
        assertFalse(WorldState.parse(json).rooms().isEmpty());
    }

    @Test
    void localVacationDatesUseControllerOffsetAndLegacyDatesUseUtc() throws Exception {
        var json = world();
        json.add("systemInfo", JsonParser.parseString("{\"systemTime\":\"2026-10-16T14:00:00+02:00\"}"));
        json.add("modes", JsonParser.parseString("""
                [{"type":"Vacation","state":"Planned", "startTime":"2026-10-20T14:00:00",
                "endTime":"2026-10-22T14:00:00"}]
                """));
        var vacation = java.util.Objects.requireNonNull(WorldState.parse(json).vacation());
        assertEquals(java.time.Instant.parse("2026-10-20T12:00:00Z"), vacation.start());
        assertEquals(java.time.ZoneOffset.ofHours(2), vacation.localZone());
        json.getAsJsonObject("systemInfo").addProperty("systemTime", "2026-10-16T12:00:00Z");
        vacation = java.util.Objects.requireNonNull(WorldState.parse(json).vacation());
        assertNull(vacation.localZone());
        assertNull(vacation.start());
        assertNull(vacation.end());
    }

    @Test
    void legacyUtcFieldsAndUnspecifiedDateSentinelsAreRecognized() throws Exception {
        var json = world();
        json.add("systemInfo", JsonParser.parseString("{\"systemTime\":\"2026-10-16T12:00:00Z\"}"));
        json.add("modes", JsonParser.parseString(
                """
                        [{"type":"Vacation","state":"Planned", "startTimeUtc":"2026-10-20T14:00:00Z",
                        "endTimeUtc":"2026-10-22T14:00:00Z", "startTime":"2026-10-20T16:00:00", "endTime":"2026-10-22T16:00:00"}]
                        """));
        var vacation = java.util.Objects.requireNonNull(WorldState.parse(json).vacation());
        assertEquals(java.time.Instant.parse("2026-10-20T14:00:00Z"), vacation.start());
        var mode = json.getAsJsonArray("modes").get(0).getAsJsonObject();
        mode.addProperty("state", "Active");
        mode.addProperty("startTimeUtc", "0001-01-01T00:00:00Z");
        mode.addProperty("endTimeUtc", "9999-12-31T23:59:59Z");
        vacation = java.util.Objects.requireNonNull(WorldState.parse(json).vacation());
        assertEquals(ModeState.ACTIVE, vacation.state());
        assertNull(vacation.start());
        assertNull(vacation.end());
    }

    @Test
    void controllerTimePreservesReportedOffsetAndRemainsOptional() throws Exception {
        var json = world();
        assertNull(WorldState.parse(json).systemTime());
        json.getAsJsonObject("systemInfo").addProperty("systemTime", "2026-10-16T14:30:00+02:00");
        assertEquals(java.time.ZonedDateTime.parse("2026-10-16T14:30:00+02:00"), WorldState.parse(json).systemTime());
        json.getAsJsonObject("systemInfo").add("systemTime", com.google.gson.JsonNull.INSTANCE);
        assertNull(WorldState.parse(json).systemTime());
        json.remove("systemInfo");
        assertNull(WorldState.parse(json).systemTime());
    }

    @Test
    void malformedClockDoesNotPreventRoomPolling() throws Exception {
        for (String value : new String[] { "\"invalid\"", "{}", "42", "null" }) {
            var json = world();
            json.getAsJsonObject("systemInfo").add("systemTime", JsonParser.parseString(value));
            var state = WorldState.parse(json);
            assertNull(state.systemTime());
            assertEquals(1, state.rooms().size());
        }
    }

    @Test
    void roomIdentifiersMustBePresentNonnegativeIntegersInRange() {
        for (String room : new String[] { "{}", "{\"id\":null}", "{\"id\":1.5}", "{\"id\":-1}", "{\"id\":2147483648}",
                "null" }) {
            var json = JsonParser.parseString("{\"allRooms\":[" + room + "]}").getAsJsonObject();
            assertThrows(MalformedResponseException.class, () -> WorldState.parse(json));
        }
    }

    @Test
    void systemInfoTimestampRoundTripsThroughGson() {
        var gson = org.openhab.binding.danfosslink.internal.ProtocolJson.GSON;
        var json = JsonParser.parseString("""
                {"systemTime":"2026-10-16T14:30:00+02:00","serialNo":"0000521691"}
                """);
        var info = java.util.Objects.requireNonNull(
                gson.fromJson(json, org.openhab.binding.danfosslink.internal.protocol.dto.SystemInfoDTO.class));
        assertEquals(java.time.ZonedDateTime.parse("2026-10-16T14:30:00+02:00"), info.getSystemTime());
        assertEquals(json, gson.toJsonTree(info));
    }

    @Test
    void pauseParsingIsOptionalAndIndependentOfVacation() throws Exception {
        var json = world();
        assertNull(WorldState.parse(json).pause());
        json.add("systemInfo", JsonParser.parseString("{\"systemTime\":\"2026-10-17T14:00:00+02:00\"}"));
        json.add("modes", JsonParser.parseString("""
                [{"type":"Vacation","state":"Inactive"},
                {"type":"Pause","state":"Active","endTime":"2026-10-17T14:05:00"}]
                """));
        var state = WorldState.parse(json);
        assertEquals(java.time.Instant.parse("2026-10-17T12:05:00Z"),
                java.util.Objects.requireNonNull(state.pause()).end());
        var mode = json.getAsJsonArray("modes").get(1).getAsJsonObject();
        for (String bad : new String[] { "Unknown", "Planned" }) {
            mode.addProperty("state", bad);
            assertNull(WorldState.parse(json).pause());
            assertNotNull(WorldState.parse(json).vacation());
        }
        mode.addProperty("state", "Active");
        mode.addProperty("endTime", "bad-date");
        assertThrows(MalformedResponseException.class, () -> WorldState.parse(json));
        json.getAsJsonObject("systemInfo").addProperty("systemTime", "2026-10-17T12:00:00Z");
        mode.addProperty("endTime", "2026-10-17T14:05:00");
        mode.addProperty("endTimeUtc", "2026-10-17T12:05:00Z");
        assertEquals(java.time.Instant.parse("2026-10-17T12:05:00Z"),
                java.util.Objects.requireNonNull(WorldState.parse(json).pause()).end());
        mode.addProperty("endTimeUtc", "9999-12-31T23:59:59Z");
        assertNull(java.util.Objects.requireNonNull(WorldState.parse(json).pause()).end());
        json.getAsJsonArray("modes").add(mode.deepCopy());
        assertNull(WorldState.parse(json).pause());
        assertFalse(WorldState.parse(json).rooms().isEmpty());
    }

    @Test
    void homeOverrideParsingIsOptionalAndRejectsUnknownOrDuplicateModes() throws Exception {
        var json = world();
        assertNull(WorldState.parse(json).home());
        json.add("modes", JsonParser.parseString("[{\"type\":\"AtHome\",\"state\":\"Active\",\"rooms\":[0]}]"));
        assertEquals(ModeState.ACTIVE, java.util.Objects.requireNonNull(WorldState.parse(json).home()).state());
        var mode = json.getAsJsonArray("modes").get(0).getAsJsonObject();
        for (String invalid : new String[] { "Planned", "Unknown" }) {
            mode.addProperty("state", invalid);
            assertNull(WorldState.parse(json).home());
        }
        mode.addProperty("state", "Inactive");
        assertEquals(ModeState.INACTIVE, java.util.Objects.requireNonNull(WorldState.parse(json).home()).state());
        json.getAsJsonArray("modes").add(mode.deepCopy());
        assertNull(WorldState.parse(json).home());
        assertFalse(WorldState.parse(json).rooms().isEmpty());
    }

    @Test
    void missingAndNullUtcBoundariesDoNotFallBackToLocalDates() throws Exception {
        var json = world();
        json.add("modes", JsonParser.parseString("""
                [{"type":"Vacation","state":"Active","startTimeUtc":null,"endTimeUtc":null,
                "startTime":"2026-10-20T14:00:00","endTime":"2026-10-22T14:00:00"}]
                """));
        var mode = java.util.Objects.requireNonNull(WorldState.parse(json).vacation());
        assertNull(mode.start());
        assertNull(mode.end());
        var payload = json.getAsJsonArray("modes").get(0).getAsJsonObject();
        payload.remove("startTimeUtc");
        payload.remove("endTimeUtc");
        mode = java.util.Objects.requireNonNull(WorldState.parse(json).vacation());
        assertNull(mode.start());
        assertNull(mode.end());
        json.getAsJsonObject("systemInfo").addProperty("systemTime", "2026-10-16T14:00:00+00:00");
        mode = java.util.Objects.requireNonNull(WorldState.parse(json).vacation());
        assertEquals(java.time.ZoneOffset.UTC, mode.localZone());
        assertEquals(java.time.Instant.parse("2026-10-20T14:00:00Z"), mode.start());
        assertEquals(java.time.Instant.parse("2026-10-22T14:00:00Z"), mode.end());
    }

    @Test
    void malformedModesFailTheResponseAndAValidResponseRecovers() throws Exception {
        for (String modes : new String[] { "{}", "[null]", "[42]", "[{\"type\":\"Vacation\",\"state\":{}}]",
                "[{\"type\":\"Pause\",\"state\":\"Active\",\"endTime\":\"bad-date\"}]",
                "[{\"type\":\"FutureMode\",\"endTime\":\"bad-date\"}]",
                "[{\"type\":\"Vacation\",\"state\":\"Planned\",\"endTimeUtc\":\"+1000000000-12-31T23:59:59Z\"}]" }) {
            var json = world();
            json.add("modes", JsonParser.parseString(modes));
            assertThrows(MalformedResponseException.class, () -> WorldState.parse(json));
            json.add("modes", JsonParser.parseString("""
                    [{"type":"Vacation","state":"Inactive"}]
                    """));
            var recovered = WorldState.parse(json);
            assertEquals(ModeState.INACTIVE, java.util.Objects.requireNonNull(recovered.vacation()).state());
            assertFalse(recovered.rooms().isEmpty());
        }
    }

    @Test
    void nullModesAndUnknownEnumsRemainOptional() throws Exception {
        var json = world();
        json.add("modes", com.google.gson.JsonNull.INSTANCE);
        assertNull(WorldState.parse(json).vacation());
        json.add("modes", JsonParser.parseString("""
                [{"type":"Vacation","state":"Inactive"},
                 {"type":"Pause","state":"FutureState"},
                 {"type":"FutureMode","state":"Active"}]
                """));
        var state = WorldState.parse(json);
        assertEquals(ModeState.INACTIVE, java.util.Objects.requireNonNull(state.vacation()).state());
        assertNull(state.pause());
        assertFalse(state.rooms().isEmpty());
    }

    @Test
    void vacationBoundariesUseDateSpecificOffsetsAndPreserveClockSkew() throws Exception {
        var zone = java.time.ZoneId.of("Europe/Copenhagen");
        String[][] periods = { { "2026-10-22T12:00:00Z", "2026-12-23T08:00:00", "2026-12-24T16:00:00" },
                { "2026-10-22T12:00:00Z", "2026-10-23T08:00:00", "2026-12-24T16:00:00" },
                { "2026-03-26T12:00:00Z", "2026-03-27T08:00:00", "2026-03-30T16:00:00" } };
        for (var period : periods) {
            for (long skew : new long[] { -1492, 0, 1492 }) {
                var now = java.time.Instant.parse(period[0]);
                var start = java.time.LocalDateTime.parse(period[1]);
                var end = java.time.LocalDateTime.parse(period[2]);
                var controllerNow = now.plusSeconds(skew).atZone(zone);
                var time = org.openhab.binding.danfosslink.internal.protocol.ControllerTime.observed(controllerNow,
                        now);
                var request = new org.openhab.binding.danfosslink.internal.protocol.dto.ModeRequestDTO(
                        org.openhab.binding.danfosslink.internal.protocol.dto.ModeType.VACATION, ModeState.ACTIVE);
                request.startTime = time.toControllerLocal(start.atZone(zone).toInstant(), zone);
                request.endTime = time.toControllerLocal(end.atZone(zone).toInstant(), zone);
                var body = CloudClient.modeContent(request);
                assertEquals(start.plusSeconds(skew),
                        java.time.LocalDateTime.parse(body.get("startTime").getAsString()));
                assertEquals(end.plusSeconds(skew), java.time.LocalDateTime.parse(body.get("endTime").getAsString()));
                var json = world();
                json.getAsJsonObject("systemInfo").addProperty("systemTime",
                        controllerNow.toOffsetDateTime().toString());
                var modes = new com.google.gson.JsonArray();
                modes.add(body);
                json.add("modes", modes);
                var reported = java.util.Objects
                        .requireNonNull(time.toOpenHab(WorldState.parse(json, zone).vacation()));
                assertEquals(start.atZone(zone).toInstant(), reported.start());
                assertEquals(end.atZone(zone).toInstant(), reported.end());
                assertEquals(zone, reported.localZone());
            }
        }
    }

    @Test
    void modeDtoRetainsLocalAndUtcFieldsAndSentinelsWithoutConversion() {
        var gson = org.openhab.binding.danfosslink.internal.ProtocolJson.GSON;
        var json = JsonParser.parseString("""
                {"type":"Vacation","state":"Planned",
                "startTime":"2026-12-23T08:24:52","endTime":"9999-12-31T23:59:59",
                "startTimeUtc":"2026-12-23T07:24:52Z","endTimeUtc":"0001-01-01T00:00:00Z"}
                """);
        var mode = java.util.Objects.requireNonNull(
                gson.fromJson(json, org.openhab.binding.danfosslink.internal.protocol.dto.ModeDTO.class));
        assertEquals(java.time.LocalDateTime.parse("2026-12-23T08:24:52"), mode.startTime());
        assertEquals(java.time.LocalDateTime.parse("9999-12-31T23:59:59"), mode.endTime());
        assertEquals(java.time.Instant.parse("2026-12-23T07:24:52Z"), mode.startTimeUtc());
        assertEquals(java.time.Instant.parse("0001-01-01T00:00:00Z"), mode.endTimeUtc());
        assertEquals(json, gson.toJsonTree(mode));
    }

    @Test
    void capturedPlannedAndCancelledVacationPayloadsUseLocalDates() throws Exception {
        var json = world();
        json.getAsJsonObject("systemInfo").addProperty("systemTime", "2026-10-29T19:01:31+01:00");
        json.add("modes", JsonParser.parseString("""
                [{"endTime":"2026-12-24T16:25:14","startTime":"2026-12-24T08:25:14",
                  "state":"Planned","type":"Vacation"}]
                """));
        var vacation = java.util.Objects
                .requireNonNull(WorldState.parse(json, java.time.ZoneId.of("Europe/Copenhagen")).vacation());
        assertEquals(ModeState.PLANNED, vacation.state());
        assertEquals(java.time.Instant.parse("2026-12-24T07:25:14Z"), vacation.start());
        assertEquals(java.time.Instant.parse("2026-12-24T15:25:14Z"), vacation.end());
        json.add("modes", JsonParser.parseString("""
                [{"state":"Inactive","type":"Vacation"}]
                """));
        vacation = java.util.Objects.requireNonNull(WorldState.parse(json).vacation());
        assertEquals(ModeState.INACTIVE, vacation.state());
        assertNull(vacation.start());
        assertNull(vacation.end());
    }

    @Test
    void timestampSpellingSurvivesDtoRoundTripAndSelectsTheContract() {
        for (String suffix : new String[] { "Z", "+00:00", "+01:00", "-05:00" }) {
            var json = new JsonObject();
            json.addProperty("systemTime", "2026-10-29T19:01:31" + suffix);
            var info = java.util.Objects.requireNonNull(ProtocolJson.GSON.fromJson(json,
                    org.openhab.binding.danfosslink.internal.protocol.dto.SystemInfoDTO.class));
            assertEquals(json, ProtocolJson.GSON.toJsonTree(info));
            assertNotNull(info.getSystemTime());
            if ("Z".equals(suffix)) {
                assertNull(info.getLocalTimeOffset());
            } else {
                assertEquals(java.time.ZoneOffset.of(suffix), info.getLocalTimeOffset());
            }
        }
    }

    @Test
    void detailedScheduleDataDoesNotAffectWorldPolling() throws Exception {
        var json = world();
        json.getAsJsonArray("allRooms").get(0).getAsJsonObject().add("schedule", JsonParser.parseString("""
                {"monday":[{"state":"FutureState","startTimeFromMidnight":"unknown"}]}
                """));
        assertEquals(new BigDecimal("20.5"),
                java.util.Objects.requireNonNull(WorldState.parse(json).rooms().get(0)).temperature());
    }
}
