package com.subhub.app.tasks;

import static org.junit.Assert.*;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.junit.Test;

public class TaskRepositoryDeadlineTest {
    @Test public void olderOpenTasksRemainActionableBeyondTheTimedLookback() throws Exception {
        LocalDate first = LocalDate.of(2026, 10, 5);
        LocalDate today = first.plusWeeks(6);
        long start = first.atTime(9, 0).toInstant(ZoneOffset.UTC).toEpochMilli();
        long now = today.atTime(10, 0).toInstant(ZoneOffset.UTC).toEpochMilli();
        TaskEngine engine = new TaskEngine();
        TaskDefinition recurring = task("weekly", first, TaskDefinition.NO_DURATION_MILLIS, Set.of(DayOfWeek.MONDAY));
        TaskDefinition oneTime = task("one-time", first, TaskDefinition.NO_DURATION_MILLIS, Set.of());
        TaskDefinition timed = task("timed", first, 3_600_000, Set.of());
        for (TaskDefinition definition : List.of(recurring, oneTime, timed)) {
            engine.apply(new TaskAction("create-" + definition.id, definition.id, TaskAction.Kind.CREATE, null,
                    start - 1_000, "", "", List.of(), definition), true);
        }

        List<TaskEngine.Occurrence> rows = TaskRepository.occurrences(engine, now, false);
        assertTrue(rows.stream().anyMatch(row -> row.id.equals(recurring.occurrenceId(first))
                && row.status == TaskEngine.Status.ACTIVE));
        assertTrue(rows.stream().anyMatch(row -> row.id.equals(recurring.occurrenceId(today))
                && row.status == TaskEngine.Status.ACTIVE));
        assertTrue(rows.stream().anyMatch(row -> row.id.equals(oneTime.occurrenceId(first))
                && row.status == TaskEngine.Status.ACTIVE));
        assertFalse(rows.stream().anyMatch(row -> row.id.equals(timed.occurrenceId(first))));
    }

    private static TaskDefinition task(String id, LocalDate first, long duration, Set<DayOfWeek> days) {
        return new TaskDefinition(id, id, "", first.atTime(9, 0), ZoneOffset.UTC,
                duration, days, false, false, null);
    }
}
