package br.plannerpro;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
class PlannerStore {
    private static final Set<String> STATUSES = Set.of("todo", "doing", "reminder", "history");
    private static final Schedule LEGACY_SCHEDULE = new Schedule("15:00", "22:00");
    private final Path database;
    private final Clock clock;

    record Task(long id, String title, String notes, String status, String time, boolean done, Long completedAt) {}
    record TaskInput(String title, String notes, String status, String time) {}
    record Schedule(String start, String end, Integer pauseMinutes) {
        Schedule {
            pauseMinutes = pauseMinutes == null ? 0 : pauseMinutes;
        }

        Schedule(String start, String end) {
            this(start, end, 0);
        }
    }
    record Shift(long id, long startedAt, long expectedEnd, Long endedAt, Long overtimeSeconds,
                 String scheduledStart, String scheduledEnd, int pauseMinutes, Long pausedAt,
                 long workedSeconds, long pausedSeconds, String observation, boolean overtimeExcluded) {}
    private record ShiftEntry(long id, long started, long expectedStart, long expectedEnd, Long ended,
                              Long overtime, String scheduledStart, String scheduledEnd, int pauseMinutes,
                              String observation, boolean overtimeExcluded) {
        Shift view(long now, List<ShiftTime.Pause> pauses) {
            ShiftTime time = ShiftTime.calculate(started, ended == null ? now : ended,
                    expectedStart, expectedEnd, pauseMinutes, pauses);
            long shownOvertime = overtimeExcluded ? 0 : overtime == null ? time.overtimeSeconds() : overtime;
            return new Shift(id, started, expectedEnd, ended,
                    shownOvertime, scheduledStart, scheduledEnd, pauseMinutes, time.pausedAt(),
                    time.workedSeconds(), time.pausedSeconds(), observation, overtimeExcluded);
        }
    }

    private static final String SHIFTS = """
            SELECT shifts.*, coalesce(expected_start, expected_end) AS planned_start,
                   coalesce(pause_minutes, 0) AS planned_pause,
                   coalesce(observation, '') AS history_note, coalesce(excluded, 0) AS overtime_excluded
            FROM shifts LEFT JOIN shift_break_plans ON shifts.id = shift_break_plans.shift_id
            LEFT JOIN shift_overtime_details ON shifts.id = shift_overtime_details.shift_id
            """;
    record Extra(long id, String date, String duration, String end, String observation) {}
    record ShiftDetails(Shift shift, List<ShiftTime.Pause> pauses) {}
    record State(List<Task> tasks, Shift activeShift, List<Shift> shifts, List<Extra> legacyExtras) {}
    record ImportResult(int tasks, int extras, boolean activeShift, boolean alreadyImported) {}

    PlannerStore(@Value("${planner.db}") String database, Clock clock) throws Exception {
        this.database = Path.of(database).toAbsolutePath().normalize();
        this.clock = clock;
        Files.createDirectories(this.database.getParent());
        try (Connection conn = connect(); var sql = conn.createStatement()) {
            sql.execute("PRAGMA journal_mode = WAL");
            sql.execute("""
                    CREATE TABLE IF NOT EXISTS tasks (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        legacy_id INTEGER UNIQUE,
                        title TEXT NOT NULL,
                        notes TEXT NOT NULL,
                        status TEXT NOT NULL CHECK (status IN ('todo','doing','reminder','history')),
                        reminder_time TEXT NOT NULL,
                        done INTEGER NOT NULL DEFAULT 0,
                        completed_at INTEGER
                    )
                    """);
            sql.execute("""
                    CREATE TABLE IF NOT EXISTS shifts (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        started_at INTEGER NOT NULL,
                        expected_end INTEGER NOT NULL,
                        ended_at INTEGER,
                        overtime_seconds INTEGER,
                        scheduled_start TEXT NOT NULL,
                        scheduled_end TEXT NOT NULL
                    )
                    """);
            sql.execute("CREATE UNIQUE INDEX IF NOT EXISTS one_active_shift ON shifts ((1)) WHERE ended_at IS NULL");
            sql.execute("""
                    CREATE TABLE IF NOT EXISTS shift_break_plans (
                        shift_id INTEGER PRIMARY KEY REFERENCES shifts(id),
                        expected_start INTEGER NOT NULL,
                        pause_minutes INTEGER NOT NULL CHECK (pause_minutes >= 0)
                    )
                    """);
            sql.execute("""
                    CREATE TABLE IF NOT EXISTS shift_pauses (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        shift_id INTEGER NOT NULL REFERENCES shifts(id),
                        started_at INTEGER NOT NULL,
                        ended_at INTEGER CHECK (ended_at >= started_at)
                    )
                    """);
            sql.execute("CREATE INDEX IF NOT EXISTS shift_pause_history ON shift_pauses (shift_id, id)");
            sql.execute("CREATE UNIQUE INDEX IF NOT EXISTS one_open_pause ON shift_pauses (shift_id) WHERE ended_at IS NULL");
            sql.execute("""
                    CREATE TABLE IF NOT EXISTS legacy_extras (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        entry_key TEXT NOT NULL UNIQUE,
                        date_label TEXT NOT NULL,
                        duration_label TEXT NOT NULL,
                        end_label TEXT NOT NULL
                    )
                    """);
            sql.execute("""
                    CREATE TABLE IF NOT EXISTS shift_overtime_details (
                        shift_id INTEGER PRIMARY KEY REFERENCES shifts(id),
                        observation TEXT NOT NULL DEFAULT '',
                        excluded INTEGER NOT NULL DEFAULT 0 CHECK (excluded IN (0, 1))
                    )
                    """);
            sql.execute("""
                    CREATE TABLE IF NOT EXISTS legacy_overtime_details (
                        extra_id INTEGER PRIMARY KEY REFERENCES legacy_extras(id),
                        observation TEXT NOT NULL DEFAULT '',
                        excluded INTEGER NOT NULL DEFAULT 0 CHECK (excluded IN (0, 1))
                    )
                    """);
            sql.execute("CREATE TABLE IF NOT EXISTS imports (fingerprint TEXT PRIMARY KEY)");
        }
    }

    State state() throws SQLException {
        try (Connection conn = connect(); var sql = conn.createStatement()) {
            conn.setAutoCommit(false);
            List<Task> tasks = new ArrayList<>();
            try (var rows = sql.executeQuery("SELECT * FROM tasks ORDER BY id DESC")) {
                while (rows.next()) {
                    tasks.add(task(rows));
                }
            }
            List<Shift> shifts = new ArrayList<>();
            Shift active = null;
            Map<Long, List<ShiftTime.Pause>> pauses = pauses(conn, null);
            long now = clock.millis();
            try (var rows = sql.executeQuery(SHIFTS + " ORDER BY shifts.started_at DESC, shifts.id DESC")) {
                while (rows.next()) {
                    ShiftEntry entry = shiftEntry(rows);
                    Shift shift = entry.view(now, pauses.getOrDefault(entry.id(), List.of()));
                    if (shift.endedAt() == null) {
                        active = shift;
                    } else {
                        shifts.add(shift);
                    }
                }
            }
            List<Extra> extras = new ArrayList<>();
            try (var rows = sql.executeQuery("""
                    SELECT legacy_extras.*, coalesce(observation, '') AS history_note
                    FROM legacy_extras LEFT JOIN legacy_overtime_details ON legacy_extras.id = extra_id
                    WHERE coalesce(excluded, 0) = 0
                    ORDER BY legacy_extras.id DESC
                    """)) {
                while (rows.next()) {
                    extras.add(new Extra(rows.getLong("id"), rows.getString("date_label"),
                            rows.getString("duration_label"), rows.getString("end_label"), rows.getString("history_note")));
                }
            }
            conn.commit();
            return new State(tasks, active, shifts, extras);
        }
    }

    synchronized Task saveTask(Long id, TaskInput input) throws SQLException {
        TaskInput validated = validateTask(input);
        String query = id == null ? """
                INSERT INTO tasks (title, notes, status, reminder_time, completed_at) VALUES (?, ?, ?, ?, ?)
                RETURNING *
                """ : """
                UPDATE tasks SET title = ?, notes = ?, done = CASE WHEN status = ? THEN done ELSE 0 END,
                    completed_at = CASE WHEN status = 'history' AND ? = 'history' THEN completed_at ELSE ? END,
                    status = ?, reminder_time = ? WHERE id = ? RETURNING *
                """;
        Long completion = "history".equals(validated.status()) ? clock.millis() : null;
        try (Connection conn = connect(); var sql = conn.prepareStatement(query)) {
            sql.setString(1, validated.title());
            sql.setString(2, validated.notes());
            sql.setString(3, validated.status());
            if (id == null) {
                sql.setString(4, validated.time());
                sql.setObject(5, completion);
            } else {
                sql.setString(4, validated.status());
                sql.setObject(5, completion);
                sql.setString(6, validated.status());
                sql.setString(7, validated.time());
                sql.setLong(8, id);
            }
            try (var rows = sql.executeQuery()) {
                if (rows.next()) {
                    return task(rows);
                }
            }
        }
        throw new IllegalStateException("A tarefa não está mais disponível.");
    }

    synchronized void checkTask(long id) throws SQLException {
        try (Connection conn = connect(); var sql = conn.prepareStatement("""
                UPDATE tasks SET status = CASE status WHEN 'reminder' THEN 'reminder'
                    WHEN 'history' THEN 'todo' ELSE 'history' END,
                    done = CASE WHEN status = 'reminder' THEN 1 - done ELSE 0 END,
                    completed_at = CASE WHEN status IN ('todo', 'doing') THEN ? ELSE NULL END
                WHERE id = ?
                """)) {
            sql.setLong(1, clock.millis());
            sql.setLong(2, id);
            if (sql.executeUpdate() == 0) {
                throw new IllegalStateException("A tarefa não está mais disponível.");
            }
        }
    }

    synchronized void deleteTask(long id) throws SQLException {
        try (Connection conn = connect(); var sql = conn.prepareStatement("DELETE FROM tasks WHERE id = ?")) {
            sql.setLong(1, id);
            sql.executeUpdate();
        }
    }

    synchronized Shift startShift(Schedule schedule) throws SQLException {
        long now = clock.millis();
        long expected = expectedEnd(now, schedule, clock.getZone());
        var plannedEnd = Instant.ofEpochMilli(expected).atZone(clock.getZone());
        LocalTime scheduledStart = parseTime(schedule.start());
        var startDay = plannedEnd.toLocalDate().minusDays(scheduledStart.isAfter(parseTime(schedule.end())) ? 1 : 0);
        long plannedStart = startDay.atTime(scheduledStart).atZone(clock.getZone()).toInstant().toEpochMilli();
        if (schedule.pauseMinutes() < 0 || schedule.pauseMinutes() * 60_000L >= expected - plannedStart) {
            throw new IllegalArgumentException("A pausa prevista deve ser menor que a duração do turno.");
        }
        try (Connection conn = connect(); var sql = conn.prepareStatement("""
                INSERT INTO shifts (started_at, expected_end, scheduled_start, scheduled_end)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING RETURNING id
                """)) {
            conn.setAutoCommit(false);
            setSchedule(sql, now, expected, schedule);
            long id;
            try (var rows = sql.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalStateException("Já existe um turno em andamento.");
                }
                id = rows.getLong(1);
            }
            try (var plan = conn.prepareStatement("INSERT INTO shift_break_plans VALUES (?, ?, ?)")) {
                plan.setLong(1, id);
                plan.setLong(2, plannedStart);
                plan.setInt(3, schedule.pauseMinutes());
                plan.executeUpdate();
            }
            conn.commit();
            return new ShiftEntry(id, now, plannedStart, expected, null, null, schedule.start(),
                    schedule.end(), schedule.pauseMinutes(), "", false).view(now, List.of());
        }
    }

    Shift activeShift() throws SQLException {
        try (Connection conn = connect()) {
            conn.setAutoCommit(false);
            ShiftEntry entry = activeEntry(conn);
            Shift shift = entry == null ? null : view(conn, entry, clock.millis());
            conn.commit();
            return shift;
        }
    }

    enum ShiftAction { PAUSE, RESUME, FINISH }

    synchronized Shift changeShift(long id, ShiftAction action) throws SQLException {
        try (Connection conn = connect()) {
            conn.setAutoCommit(false);
            ShiftEntry entry = activeEntry(conn);
            if (entry == null || entry.id() != id) {
                throw new IllegalStateException("O turno já foi encerrado ou não está disponível.");
            }
            List<ShiftTime.Pause> intervals = pauses(conn, id).getOrDefault(id, List.of());
            long now = Math.max(clock.millis(), entry.started());
            if (!intervals.isEmpty()) {
                var last = intervals.getLast();
                now = Math.max(now, last.end() == null ? last.start() : last.end());
            }
            Shift before = entry.view(now, intervals);
            Shift updated;
            if (action == ShiftAction.PAUSE) {
                if (before.pausedAt() != null) {
                    throw new IllegalStateException("O turno já está em pausa.");
                }
                try (var sql = conn.prepareStatement("INSERT INTO shift_pauses (shift_id, started_at) VALUES (?, ?)")) {
                    sql.setLong(1, id);
                    sql.setLong(2, now);
                    sql.executeUpdate();
                }
                updated = view(conn, entry, now);
            } else {
                if (action == ShiftAction.RESUME && before.pausedAt() == null) {
                    throw new IllegalStateException("O turno não está em pausa.");
                }
                if (before.pausedAt() != null) {
                    try (var sql = conn.prepareStatement("""
                            UPDATE shift_pauses SET ended_at = ? WHERE shift_id = ? AND ended_at IS NULL
                            """)) {
                        sql.setLong(1, now);
                        sql.setLong(2, id);
                        sql.executeUpdate();
                    }
                }
                if (action == ShiftAction.FINISH) {
                    try (var sql = conn.prepareStatement("UPDATE shifts SET ended_at = ?, overtime_seconds = ? WHERE id = ?")) {
                        sql.setLong(1, now);
                        sql.setLong(2, before.overtimeSeconds());
                        sql.setLong(3, id);
                        sql.executeUpdate();
                    }
                    updated = new Shift(id, entry.started(), entry.expectedEnd(), now, before.overtimeSeconds(),
                            entry.scheduledStart(), entry.scheduledEnd(), entry.pauseMinutes(), null,
                            before.workedSeconds(), before.pausedSeconds(), entry.observation(), entry.overtimeExcluded());
                } else {
                    updated = view(conn, entry, now);
                }
            }
            conn.commit();
            return updated;
        }
    }

    synchronized Shift finishShift(long id) throws SQLException {
        return changeShift(id, ShiftAction.FINISH);
    }

    ShiftDetails shiftDetails(long id) throws SQLException {
        try (Connection conn = connect(); var sql = conn.prepareStatement(
                SHIFTS + " WHERE shifts.id = ? AND ended_at IS NOT NULL")) {
            conn.setAutoCommit(false);
            sql.setLong(1, id);
            ShiftEntry entry;
            try (var rows = sql.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalStateException("O turno não está disponível no histórico.");
                }
                entry = shiftEntry(rows);
            }
            var intervals = pauses(conn, id).getOrDefault(id, List.of());
            conn.commit();
            return new ShiftDetails(entry.view(clock.millis(), intervals), intervals);
        }
    }

    synchronized void saveShiftObservation(long id, String observation) throws SQLException {
        changeHistory("""
                INSERT INTO shift_overtime_details (shift_id, observation)
                SELECT id, ? FROM shifts WHERE id = ? AND ended_at IS NOT NULL
                ON CONFLICT (shift_id) DO UPDATE SET observation = excluded.observation
                """, id, validateObservation(observation));
    }

    synchronized void saveExtraObservation(long id, String observation) throws SQLException {
        changeHistory("""
                INSERT INTO legacy_overtime_details (extra_id, observation)
                SELECT id, ? FROM legacy_extras WHERE id = ?
                ON CONFLICT (extra_id) DO UPDATE SET observation = excluded.observation
                    WHERE legacy_overtime_details.excluded = 0
                """, id, validateObservation(observation));
    }

    synchronized void excludeShiftOvertime(long id) throws SQLException {
        changeHistory("""
                INSERT INTO shift_overtime_details (shift_id, excluded)
                SELECT id, 1 FROM shifts WHERE id = ? AND ended_at IS NOT NULL AND overtime_seconds > 0
                ON CONFLICT (shift_id) DO UPDATE SET excluded = 1
                """, id, null);
    }

    synchronized void excludeLegacyExtra(long id) throws SQLException {
        changeHistory("""
                INSERT INTO legacy_overtime_details (extra_id, excluded)
                SELECT id, 1 FROM legacy_extras WHERE id = ?
                ON CONFLICT (extra_id) DO UPDATE SET excluded = 1
                """, id, null);
    }

    private void changeHistory(String command, long id, String observation) throws SQLException {
        try (Connection conn = connect(); var sql = conn.prepareStatement(command)) {
            if (observation == null) {
                sql.setLong(1, id);
            } else {
                sql.setString(1, observation);
                sql.setLong(2, id);
            }
            if (sql.executeUpdate() == 0) {
                throw new IllegalStateException("O registro não está disponível para essa alteração.");
            }
        }
    }

    private static String validateObservation(String observation) {
        if (observation == null) {
            return "";
        }
        if (observation.length() > 4000) {
            throw new IllegalArgumentException("A observação pode ter até 4.000 caracteres.");
        }
        return observation;
    }

    synchronized ImportResult importLegacy(LegacyBackup backup) throws SQLException {
        if (backup.fingerprint() == null || !backup.fingerprint().matches("[a-f0-9]{64}")
                || backup.tasks() == null || backup.extras() == null) {
            throw new IllegalArgumentException("Arquivo de backup inválido.");
        }
        try (Connection conn = connect()) {
            conn.setAutoCommit(false);
            try (var receipt = conn.prepareStatement("INSERT OR IGNORE INTO imports VALUES (?)")) {
                receipt.setString(1, backup.fingerprint());
                if (receipt.executeUpdate() == 0) {
                    conn.rollback();
                    return new ImportResult(0, 0, false, true);
                }
            }
            int tasks = importTasks(conn, backup.tasks());
            int extras = importExtras(conn, backup.extras());
            boolean work = importWork(conn, backup.work());
            conn.commit();
            return new ImportResult(tasks, extras, work, false);
        }
    }

    synchronized Path backup() throws Exception {
        Path directory = database.getParent().resolve("backups");
        Files.createDirectories(directory);
        Path copy = directory.resolve("planner-" + clock.millis() + ".sqlite3");
        try (Connection conn = connect(); var sql = conn.prepareStatement("VACUUM INTO ?")) {
            sql.setString(1, copy.toString());
            sql.execute();
        }
        return copy;
    }

    static long expectedEnd(long startedAt, Schedule schedule, ZoneId zone) {
        LocalTime start = parseTime(schedule.start());
        LocalTime end = parseTime(schedule.end());
        if (start.equals(end)) {
            throw new IllegalArgumentException("Informe horários de início e fim diferentes.");
        }
        var actual = Instant.ofEpochMilli(startedAt).atZone(zone);
        var day = actual.toLocalDate();
        if (end.isBefore(start) && actual.toLocalTime().isAfter(end)) {
            day = day.plusDays(1);
        }
        return day.atTime(end).atZone(zone).toInstant().toEpochMilli();
    }

    private static LocalTime parseTime(String value) {
        if (value == null || !value.matches("[0-9]{2}:[0-9]{2}")) {
            throw new IllegalArgumentException("Use o formato HH:mm para o horário.");
        }
        try {
            return LocalTime.parse(value);
        } catch (DateTimeParseException error) {
            throw new IllegalArgumentException("Informe um horário válido.");
        }
    }

    private static TaskInput validateTask(TaskInput input) {
        String title = input.title();
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("Informe o título da tarefa.");
        }
        if (input.status() == null || !STATUSES.contains(input.status())) {
            throw new IllegalArgumentException("Status de tarefa inválido.");
        }
        String time = input.time() == null ? "" : input.time();
        if (!time.isEmpty()) {
            parseTime(time);
        }
        return new TaskInput(title, input.notes() == null ? "" : input.notes(), input.status(), time);
    }

    private static int importTasks(Connection conn, List<LegacyBackup.Task> tasks) throws SQLException {
        int count = 0;
        try (var sql = conn.prepareStatement("""
                INSERT INTO tasks (legacy_id, title, notes, status, reminder_time, done)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (legacy_id) DO NOTHING
                """)) {
            for (var raw : tasks) {
                var task = validateTask(new TaskInput(raw.title(), raw.notes(), raw.status(), raw.time()));
                sql.setLong(1, raw.id());
                sql.setString(2, task.title());
                sql.setString(3, task.notes());
                sql.setString(4, task.status());
                sql.setString(5, task.time());
                sql.setBoolean(6, raw.done());
                count += sql.executeUpdate();
            }
        }
        return count;
    }

    private static int importExtras(Connection conn, List<LegacyBackup.Extra> extras) throws SQLException {
        int count = 0;
        try (var sql = conn.prepareStatement("""
                INSERT INTO legacy_extras (entry_key, date_label, duration_label, end_label)
                VALUES (?, ?, ?, ?) ON CONFLICT (entry_key) DO NOTHING
                """)) {
            for (var item : extras) {
                sql.setString(1, item.key());
                sql.setString(2, item.date());
                sql.setString(3, item.duration());
                sql.setString(4, item.end());
                count += sql.executeUpdate();
            }
        }
        return count;
    }

    private boolean importWork(Connection conn, LegacyBackup.Work work) throws SQLException {
        if (work == null || !work.active() || work.start() == null) {
            return false;
        }
        long started = work.start();
        try (var sql = conn.prepareStatement("""
                INSERT INTO shifts (started_at, expected_end, scheduled_start, scheduled_end)
                SELECT ?, ?, ?, ? WHERE NOT EXISTS (SELECT 1 FROM shifts WHERE started_at = ?)
                ON CONFLICT DO NOTHING
                """)) {
            setSchedule(sql, started, expectedEnd(started, LEGACY_SCHEDULE, clock.getZone()), LEGACY_SCHEDULE);
            sql.setLong(5, started);
            return sql.executeUpdate() != 0;
        }
    }

    private Connection connect() throws SQLException {
        Connection conn = DriverManager.getConnection("jdbc:sqlite:" + database);
        try (var sql = conn.createStatement()) {
            sql.execute("PRAGMA busy_timeout = 5000");
            sql.execute("PRAGMA foreign_keys = ON");
        } catch (SQLException error) {
            conn.close();
            throw error;
        }
        return conn;
    }

    private static void setSchedule(PreparedStatement sql, long started, long expected, Schedule schedule)
            throws SQLException {
        sql.setLong(1, started);
        sql.setLong(2, expected);
        sql.setString(3, schedule.start());
        sql.setString(4, schedule.end());
    }

    private static Task task(ResultSet row) throws SQLException {
        return new Task(row.getLong("id"), row.getString("title"), row.getString("notes"),
                row.getString("status"), row.getString("reminder_time"), row.getBoolean("done"),
                nullableLong(row, "completed_at"));
    }

    private static ShiftEntry shiftEntry(ResultSet row) throws SQLException {
        return new ShiftEntry(row.getLong("id"), row.getLong("started_at"), row.getLong("planned_start"),
                row.getLong("expected_end"), nullableLong(row, "ended_at"), nullableLong(row, "overtime_seconds"),
                row.getString("scheduled_start"), row.getString("scheduled_end"), row.getInt("planned_pause"),
                row.getString("history_note"), row.getBoolean("overtime_excluded"));
    }

    private static ShiftEntry activeEntry(Connection conn) throws SQLException {
        try (var sql = conn.createStatement(); var rows = sql.executeQuery(SHIFTS + " WHERE shifts.ended_at IS NULL")) {
            return rows.next() ? shiftEntry(rows) : null;
        }
    }

    private static Shift view(Connection conn, ShiftEntry entry, long now) throws SQLException {
        return entry.view(now, pauses(conn, entry.id()).getOrDefault(entry.id(), List.of()));
    }

    private static Map<Long, List<ShiftTime.Pause>> pauses(Connection conn, Long shiftId) throws SQLException {
        String filter = shiftId == null ? "" : " WHERE shift_id = ?";
        Map<Long, List<ShiftTime.Pause>> result = new HashMap<>();
        try (var sql = conn.prepareStatement("SELECT * FROM shift_pauses" + filter + " ORDER BY id")) {
            if (shiftId != null) {
                sql.setLong(1, shiftId);
            }
            try (var rows = sql.executeQuery()) {
                while (rows.next()) {
                    result.computeIfAbsent(rows.getLong("shift_id"), ignored -> new ArrayList<>())
                            .add(new ShiftTime.Pause(rows.getLong("started_at"), nullableLong(rows, "ended_at")));
                }
            }
        }
        return result;
    }

    private static Long nullableLong(ResultSet row, String name) throws SQLException {
        long value = row.getLong(name);
        return row.wasNull() ? null : value;
    }
}
