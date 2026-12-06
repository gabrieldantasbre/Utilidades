package br.plannerpro;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class PlannerStoreTest {
    private static final ZoneId ZONE = ZoneId.of("America/Sao_Paulo");
    @TempDir Path temporary;

    @Test
    void resumesAndFinishesShiftAfterMidnight() throws Exception {
        Path file = temporary.resolve("planner.sqlite3");
        var store = new PlannerStore(file.toString(), clock("2026-12-05T23:00:00Z"));
        var schedule = new PlannerStore.Schedule("15:00", "22:00");
        var shift = store.startShift(schedule);
        assertThrows(IllegalStateException.class, () -> store.startShift(schedule));

        var reopened = new PlannerStore(file.toString(), clock("2026-12-06T03:30:00Z"));
        assertEquals(shift.id(), reopened.state().activeShift().id());
        var closed = reopened.finishShift(shift.id());
        assertEquals(9_000L, closed.overtimeSeconds());
        assertNull(reopened.state().activeShift());
        assertThrows(IllegalStateException.class, () -> reopened.finishShift(shift.id()));
        assertEquals(List.of(closed), reopened.state().shifts());
        assertTrue(Files.isRegularFile(reopened.backup()));
    }

    @Test
    void overnightScheduleUsesMorningCutoffWhenStartedAfterMidnight() {
        var schedule = new PlannerStore.Schedule("22:00", "06:00");
        long expected = Instant.parse("2026-12-06T09:00:00Z").toEpochMilli();
        assertEquals(expected, PlannerStore.expectedEnd(
                Instant.parse("2026-12-06T01:00:00Z").toEpochMilli(), schedule, ZONE));
        assertEquals(expected, PlannerStore.expectedEnd(
                Instant.parse("2026-12-06T05:00:00Z").toEpochMilli(), schedule, ZONE));
    }

    @Test
    void skippedPauseDuringFullShiftCountsAsOvertime() throws Exception {
        Path file = temporary.resolve("ponto.sqlite3");
        var store = new PlannerStore(file.toString(), clock("2026-12-05T18:00:00Z"));
        var schedule = new PlannerStore.Schedule("15:00", "22:00", 60);
        assertThrows(IllegalArgumentException.class, () -> store.startShift(
                new PlannerStore.Schedule("15:00", "22:00", 420)));
        var shift = store.startShift(schedule);

        var exit = new PlannerStore(file.toString(), clock("2026-12-06T01:00:00Z"));
        var finished = exit.finishShift(shift.id());
        assertEquals(25_200, finished.workedSeconds());
        assertEquals(0, finished.pausedSeconds());
        assertEquals(3_600, finished.overtimeSeconds());
    }

    @Test
    void pauseSurvivesReopeningAndOnlyTimeWorkedCounts() throws Exception {
        Path file = temporary.resolve("ponto.sqlite3");
        var store = new PlannerStore(file.toString(), clock("2026-12-05T18:00:00Z"));
        var shift = store.startShift(new PlannerStore.Schedule("15:00", "22:00", 60));
        var afternoon = new PlannerStore(file.toString(), clock("2026-12-05T21:00:00Z"));
        var paused = afternoon.changeShift(shift.id(), PlannerStore.ShiftAction.PAUSE);
        assertThrows(IllegalStateException.class, () ->
                afternoon.changeShift(shift.id(), PlannerStore.ShiftAction.PAUSE));

        var reopened = new PlannerStore(file.toString(), clock("2026-12-05T21:30:00Z"));
        var active = reopened.activeShift();
        assertEquals(paused.pausedAt(), active.pausedAt());
        assertEquals(paused.workedSeconds(), active.workedSeconds());
        assertEquals(1_800, active.pausedSeconds());
        var resumed = reopened.changeShift(shift.id(), PlannerStore.ShiftAction.RESUME);
        assertNull(resumed.pausedAt());
        assertThrows(IllegalStateException.class, () ->
                reopened.changeShift(shift.id(), PlannerStore.ShiftAction.RESUME));

        var evening = new PlannerStore(file.toString(), clock("2026-12-06T01:00:00Z"));
        evening.changeShift(shift.id(), PlannerStore.ShiftAction.PAUSE);
        var later = new PlannerStore(file.toString(), clock("2026-12-06T01:10:00Z"));
        var finished = later.finishShift(shift.id());
        assertEquals(23_400, finished.workedSeconds());
        assertEquals(2_400, finished.pausedSeconds());
        assertEquals(1_200, finished.overtimeSeconds());
        assertNull(finished.pausedAt());
        assertEquals(finished, later.state().shifts().getFirst());
    }

    @Test
    void fullPauseAndShortShiftDoNotGenerateExtraAndLateWorkStillCounts() {
        long hour = 3_600_000L;
        var fullPause = ShiftTime.calculate(0, 8 * hour, 0, 7 * hour, 60,
                List.of(new ShiftTime.Pause(3 * hour, 4 * hour)));
        assertEquals(3_600, fullPause.overtimeSeconds());
        var shortShift = ShiftTime.calculate(hour, 6 * hour, 0, 7 * hour, 60, List.of());
        assertEquals(0, shortShift.overtimeSeconds());
    }

    @Test
    void shiftDetailsKeepPauseTimelineAndObservationWhenOvertimeIsExcluded() throws Exception {
        String file = temporary.resolve("ponto.sqlite3").toString();
        var morning = new PlannerStore(file, clock("2026-12-05T18:00:00Z"));
        long id = morning.startShift(new PlannerStore.Schedule("15:00", "22:00", 60)).id();
        var breakTime = new PlannerStore(file, clock("2026-12-05T21:00:00Z"));
        breakTime.changeShift(id, PlannerStore.ShiftAction.PAUSE);
        var resumeTime = new PlannerStore(file, clock("2026-12-05T21:30:00Z"));
        resumeTime.changeShift(id, PlannerStore.ShiftAction.RESUME);
        var end = new PlannerStore(file, clock("2026-12-06T01:00:00Z"));
        var finished = end.finishShift(id);
        assertEquals(1800, finished.overtimeSeconds());
        end.saveShiftObservation(id, "Atendimento pendente.");
        var before = end.shiftDetails(id);
        assertEquals(1, before.pauses().size());
        assertNotNull(before.pauses().getFirst().end());
        assertEquals("Atendimento pendente.", before.shift().observation());

        end.excludeShiftOvertime(id);
        end.excludeShiftOvertime(id);
        var persisted = new PlannerStore(file, clock("2026-12-06T01:05:00Z"));
        var after = persisted.shiftDetails(id);
        assertTrue(after.shift().overtimeExcluded());
        assertEquals(0, after.shift().overtimeSeconds());
        assertEquals(finished.startedAt(), after.shift().startedAt());
        assertEquals(finished.endedAt(), after.shift().endedAt());
        assertEquals(before.pauses(), after.pauses());
        assertEquals(before.shift().observation(), after.shift().observation());
        assertEquals(List.of(after.shift()), persisted.state().shifts());
    }

    @Test
    void legacyExtraCanBeAnnotatedAndStaysExcludedWhenImportedAgain() throws Exception {
        String file = temporary.resolve("legacy.sqlite3").toString();
        var store = new PlannerStore(file, clock("2026-12-05T21:00:00Z"));
        var extra = new LegacyBackup.Extra("record-1", "01/01/2000", "30min", "22:30:00");
        store.importLegacy(new LegacyBackup("a".repeat(64), List.of(), List.of(extra), null));
        long id = store.state().legacyExtras().getFirst().id();
        store.saveExtraObservation(id, "Fechamento da loja");
        assertEquals("Fechamento da loja", store.state().legacyExtras().getFirst().observation());
        store.excludeLegacyExtra(id);

        var reopened = new PlannerStore(file, clock("2026-12-05T22:00:00Z"));
        reopened.importLegacy(new LegacyBackup("b".repeat(64), List.of(), List.of(extra), null));
        assertTrue(reopened.state().legacyExtras().isEmpty());
        assertThrows(IllegalStateException.class, () -> reopened.saveExtraObservation(id, "Outra nota"));
    }

    @Test
    void importsOnceAndRollsBackInvalidBackup() throws Exception {
        var store = new PlannerStore(temporary.resolve("planner.sqlite3").toString(),
                clock("2026-12-05T23:00:00Z"));
        var task = new LegacyBackup.Task(100, "Cartão antigo", "Nota", "history", "", false);
        var invalid = new LegacyBackup.Task(101, "Cartão inválido", "", "unknown", "", false);
        var extra = new LegacyBackup.Extra("record-1", "01/01/2000", "30min", "22:30:00");
        String fingerprint = "a".repeat(64);
        assertThrows(IllegalArgumentException.class, () -> store.importLegacy(
                new LegacyBackup(fingerprint, List.of(task, invalid), List.of(extra), null)));
        assertTrue(store.state().tasks().isEmpty());

        var backup = new LegacyBackup(fingerprint, List.of(task), List.of(extra), null);
        assertEquals(new PlannerStore.ImportResult(1, 1, false, false), store.importLegacy(backup));
        assertTrue(store.importLegacy(backup).alreadyImported());
        var imported = store.state().tasks().getFirst();
        assertNull(imported.completedAt());
        store.checkTask(imported.id());
        assertEquals("todo", store.state().tasks().getFirst().status());
        store.checkTask(imported.id());
        assertNotNull(store.state().tasks().getFirst().completedAt());
        assertEquals(1, store.state().legacyExtras().size());
    }

    private static Clock clock(String instant) {
        return Clock.fixed(Instant.parse(instant), ZONE);
    }
}
