package br.plannerpro;

import java.util.List;

record LegacyBackup(String fingerprint, List<Task> tasks, List<Extra> extras, Work work) {
    record Task(long id, String title, String notes, String status, String time, boolean done) {}

    record Extra(String key, String date, String duration, String end) {}

    record Work(boolean active, Long start) {}
}
