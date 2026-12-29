package com.subhub.app.tasks;

import com.subhub.app.remote.RemoteProtocol;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.time.*;
import java.util.*;

/** A recurring task keeps its wall clock and IANA zone, independently of either device's zone. */
public final class TaskDefinition {
    public static final int MAX_TITLE_LENGTH = 160;
    public static final int MAX_POINTS_REFUSAL_COST = 1_000_000;
    public static final long NO_DURATION_MILLIS = 0;
    public static final long MAX_DURATION_MILLIS = 30L * 24 * 60 * 60 * 1000;
    public final String id, title, text;
    public final LocalDateTime firstStart;
    public final ZoneId zone;
    public final long durationMillis;
    public final Set<DayOfWeek> weekdays;
    public final boolean allowRefusal, failureTribute, autoApprove, allowLateSubmission;
    public final TaskAttachment attachment;
    public final int pointsReward, pointsRefusalCost;

    public TaskDefinition(String id, String title, String text, LocalDateTime firstStart, ZoneId zone,
            long durationMillis, Set<DayOfWeek> weekdays, boolean allowRefusal, boolean failureTribute,
            TaskAttachment attachment) {
        this(id, title, text, firstStart, zone, durationMillis, weekdays, allowRefusal, failureTribute, attachment, 0);
    }

    public TaskDefinition(String id, String title, String text, LocalDateTime firstStart, ZoneId zone,
            long durationMillis, Set<DayOfWeek> weekdays, boolean allowRefusal, boolean failureTribute,
            TaskAttachment attachment, int pointsReward) {
        this(id, title, text, firstStart, zone, durationMillis, weekdays, allowRefusal, failureTribute,
                attachment, pointsReward, 0);
    }

    public TaskDefinition(String id, String title, String text, LocalDateTime firstStart, ZoneId zone,
            long durationMillis, Set<DayOfWeek> weekdays, boolean allowRefusal, boolean failureTribute,
            TaskAttachment attachment, int pointsReward, int pointsRefusalCost) {
        this(id, title, text, firstStart, zone, durationMillis, weekdays, allowRefusal, failureTribute,
                attachment, pointsReward, pointsRefusalCost, false);
    }

    public TaskDefinition(String id, String title, String text, LocalDateTime firstStart, ZoneId zone,
            long durationMillis, Set<DayOfWeek> weekdays, boolean allowRefusal, boolean failureTribute,
            TaskAttachment attachment, int pointsReward, int pointsRefusalCost, boolean autoApprove) {
        this(id, title, text, firstStart, zone, durationMillis, weekdays, allowRefusal, failureTribute,
                attachment, pointsReward, pointsRefusalCost, autoApprove, false);
    }

    public TaskDefinition(String id, String title, String text, LocalDateTime firstStart, ZoneId zone,
            long durationMillis, Set<DayOfWeek> weekdays, boolean allowRefusal, boolean failureTribute,
            TaskAttachment attachment, int pointsReward, int pointsRefusalCost, boolean autoApprove,
            boolean allowLateSubmission) {
        this.id = RemoteProtocol.identifier(id);
        if (pointsReward < 0) throw new IllegalArgumentException("Invalid task points reward");
        if (pointsRefusalCost < 0 || pointsRefusalCost > MAX_POINTS_REFUSAL_COST || pointsRefusalCost > 0 && !allowRefusal)
            throw new IllegalArgumentException("Invalid task refusal cost");
        if (title == null || title.trim().isEmpty() || title.length() > MAX_TITLE_LENGTH || text == null
                || text.length() > 8000 || firstStart == null || zone == null || weekdays == null
                || firstStart.getYear() < 2000 || firstStart.getYear() > 2100
                || firstStart.getSecond() != 0 || firstStart.getNano() != 0
                || durationMillis != NO_DURATION_MILLIS
                        && (durationMillis < 60_000 || durationMillis > MAX_DURATION_MILLIS))
            throw new IllegalArgumentException("Check the title, start time and duration");
        this.title = title.trim(); this.text = text; this.firstStart = firstStart; this.zone = zone;
        this.durationMillis = durationMillis;
        EnumSet<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class); days.addAll(weekdays);
        this.weekdays = Collections.unmodifiableSet(days);
        this.allowRefusal = allowRefusal; this.failureTribute = failureTribute; this.attachment = attachment;
        this.pointsReward = pointsReward; this.pointsRefusalCost = pointsRefusalCost;
        this.autoApprove = autoApprove;
        this.allowLateSubmission = allowLateSubmission;
    }
    public boolean recurring() { return !weekdays.isEmpty(); }
    boolean sameTerms(TaskDefinition other) {
        return id.equals(other.id) && firstStart.equals(other.firstStart) && zone.equals(other.zone)
                && durationMillis == other.durationMillis && weekdays.equals(other.weekdays)
                && allowRefusal == other.allowRefusal && failureTribute == other.failureTribute
                && pointsReward == other.pointsReward && pointsRefusalCost == other.pointsRefusalCost
                && autoApprove == other.autoApprove && allowLateSubmission == other.allowLateSubmission;
    }
    public boolean occursOn(LocalDate date) {
        return !date.isBefore(firstStart.toLocalDate()) && date.getYear() <= 2100
                && (recurring() ? weekdays.contains(date.getDayOfWeek()) : date.equals(firstStart.toLocalDate()));
    }
    /** Gaps move forward by the DST gap; overlaps use the earlier offset, once per calendar day. */
    public Instant start(LocalDate date) {
        if (!occursOn(date)) throw new IllegalArgumentException("Not a scheduled task day");
        return date.atTime(firstStart.toLocalTime()).atZone(zone).withEarlierOffsetAtOverlap().toInstant();
    }
    public boolean hasDeadline() { return durationMillis != NO_DURATION_MILLIS; }
    /** Returns the deadline, or null when the task has no time limit. */
    public Instant end(LocalDate date) { return hasDeadline() ? start(date).plusMillis(durationMillis) : null; }
    /** The exclusive end of the deadline's calendar day in the saved schedule zone. */
    public Instant lateSubmissionCutoff(LocalDate date) {
        if (!allowLateSubmission || !hasDeadline()) return null;
        LocalDate dueDate = end(date).atZone(zone).toLocalDate();
        return dueDate.plusDays(1).atStartOfDay(zone).toInstant();
    }
    public boolean isExpired(LocalDate date, long now) { return hasDeadline() && now >= end(date).toEpochMilli(); }
    public String occurrenceId(LocalDate date) {
        if (!occursOn(date)) throw new IllegalArgumentException("Not a scheduled task day");
        return id + ":" + date;
    }
    public LocalDate nextDate(LocalDate from) {
        LocalDate date = from.isBefore(firstStart.toLocalDate()) ? firstStart.toLocalDate() : from;
        for (int i = 0; i < 8; i++, date = date.plusDays(1)) if (occursOn(date)) return date;
        return null;
    }
    public JSONObject json() throws JSONException { return json(true, true); }

    JSONObject json(boolean includeReward, boolean includeLocalPolicy) throws JSONException {
        JSONArray days = new JSONArray(); for (DayOfWeek day : weekdays) days.put(day.getValue());
        JSONObject value = new JSONObject().put("id", id).put("title", title).put("text", text)
                .put("start", firstStart.toString()).put("zone", zone.getId()).put("duration", durationMillis)
                .put("weekdays", days).put("allowRefusal", allowRefusal).put("failureTribute", failureTribute)
                .put("attachment", attachment == null ? JSONObject.NULL : attachment.json());
        if (includeReward && pointsReward > 0) value.put("pointsReward", pointsReward);
        if (pointsRefusalCost > 0) value.put("pointsRefusalCost", pointsRefusalCost);
        if (includeLocalPolicy && autoApprove) value.put("autoApprove", true);
        if (allowLateSubmission) value.put("allowLateSubmission", true);
        return value;
    }
    public static TaskDefinition parse(JSONObject value) throws JSONException {
        Set<String> fields = new HashSet<>(Set.of("id", "title", "text", "start", "zone", "duration",
                "weekdays", "allowRefusal", "failureTribute", "attachment"));
        long reward = 0, refusalCost = 0;
        if (value.has("pointsReward")) {
            fields.add("pointsReward");
            reward = RemoteProtocol.integer(value, "pointsReward");
            if (reward < 1 || reward > Integer.MAX_VALUE) throw new JSONException("Invalid task points reward");
        }
        if (value.has("pointsRefusalCost")) {
            fields.add("pointsRefusalCost");
            refusalCost = RemoteProtocol.integer(value, "pointsRefusalCost");
            if (refusalCost < 1 || refusalCost > MAX_POINTS_REFUSAL_COST) throw new JSONException("Invalid task refusal cost");
        }
        boolean autoApprove = false;
        if (value.has("autoApprove")) {
            fields.add("autoApprove");
            autoApprove = TaskJson.bool(value, "autoApprove");
        }
        boolean allowLateSubmission = false;
        if (value.has("allowLateSubmission")) {
            fields.add("allowLateSubmission");
            allowLateSubmission = TaskJson.bool(value, "allowLateSubmission");
        }
        TaskJson.keys(value, fields);
        JSONArray rows = value.getJSONArray("weekdays");
        if (rows.length() > 7) throw new JSONException("Too many weekdays");
        Set<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class);
        for (int i = 0; i < rows.length(); i++) {
            Object raw = rows.get(i);
            if (!(raw instanceof Integer) && !(raw instanceof Long)) throw new JSONException("Invalid weekday");
            long number = ((Number) raw).longValue();
            if (number < 1 || number > 7) throw new JSONException("Invalid weekday");
            DayOfWeek day = DayOfWeek.of((int) number);
            if (!days.add(day)) throw new JSONException("Duplicate weekday");
        }
        return new TaskDefinition(TaskJson.text(value, "id", 128), TaskJson.text(value, "title", MAX_TITLE_LENGTH),
                TaskJson.text(value, "text", 8000), LocalDateTime.parse(TaskJson.text(value, "start", 32)),
                ZoneId.of(TaskJson.text(value, "zone", 80)), RemoteProtocol.integer(value, "duration"), days,
                TaskJson.bool(value, "allowRefusal"), TaskJson.bool(value, "failureTribute"),
                value.isNull("attachment") ? null : TaskAttachment.parse(value.getJSONObject("attachment")),
                (int) reward, (int) refusalCost, autoApprove, allowLateSubmission);
    }
}
