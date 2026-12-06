package br.plannerpro;

import java.util.List;

record ShiftTime(long workedSeconds, long pausedSeconds, long overtimeSeconds, Long pausedAt) {
    record Pause(long start, Long end) {}

    static ShiftTime calculate(long started, long ended, long expectedStart, long expectedEnd,
                               int pauseMinutes, List<Pause> pauses) {
        long afterStart = Math.max(started, expectedEnd);
        long regularStart = Math.max(started, expectedStart);
        long regularEnd = Math.min(ended, expectedEnd);
        long paused = 0;
        long pausedAfter = 0;
        long pausedRegular = 0;
        Long pausedAt = null;
        for (Pause pause : pauses) {
            long pauseEnd = pause.end() == null ? ended : pause.end();
            if (pause.end() == null) {
                pausedAt = pause.start();
            }
            paused += overlap(started, ended, pause.start(), pauseEnd);
            pausedRegular += overlap(regularStart, regularEnd, pause.start(), pauseEnd);
            pausedAfter += overlap(afterStart, ended, pause.start(), pauseEnd);
        }

        long plannedPause = pauseMinutes * 60_000L;
        long plannedWork = expectedEnd - expectedStart - plannedPause;
        long workedRegular = Math.max(0, regularEnd - regularStart) - pausedRegular;
        long skippedPause = Math.min(Math.max(0, plannedPause - paused), Math.max(0, workedRegular - plannedWork));
        long workedAfter = Math.max(0, ended - afterStart) - pausedAfter;
        return new ShiftTime(Math.max(0, ended - started - paused) / 1000, paused / 1000,
                (workedAfter + skippedPause) / 1000, pausedAt);
    }

    private static long overlap(long start, long end, long otherStart, long otherEnd) {
        return Math.max(0, Math.min(end, otherEnd) - Math.max(start, otherStart));
    }
}
