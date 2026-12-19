package com.jpitsg.sysman;

import android.provider.CalendarContract.Attendees;
import android.provider.CalendarContract.Events;
import android.provider.CalendarContract.Reminders;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * Translates between an event as the server stores it and the rows Android's calendar keeps.
 *
 * <p>An event is always handled as a whole: the series together with its changed and cancelled
 * occurrences. The way back ({@link #apply}) changes only lines whose value is different and leaves
 * everything else as it is. In this version nothing is sent, and the way back only serves the
 * self-check.
 *
 * <p>Only constants of Android's calendar are used here, so it runs and is tested without a phone.
 */
final class EventMapper {
    /** Raised whenever the translation changes, so that every event is fetched and written again. */
    static final int VERSION = 1;

    static final String TITLE = "title";
    static final String PLACE = "place";
    static final String NOTES = "notes";
    static final String TIME = "time";
    static final String REPEATS = "repeats";
    static final String STATUS = "status";
    static final String BUSY = "busy";
    static final String PRIVACY = "privacy";
    static final String COLOR = "color";
    static final String REMINDERS = "reminders";
    static final String GUESTS = "guests";
    /** Which occurrences of a series have details of their own, whatever those are. */
    static final String OCCURRENCES = "occurrences";
    private static final String[] GROUPS =
            {TITLE, PLACE, NOTES, TIME, REPEATS, STATUS, BUSY, PRIVACY, COLOR, REMINDERS, GUESTS};

    private static final String[] TIME_COLUMNS = {Events.DTSTART, Events.DTEND, Events.DURATION,
            Events.ALL_DAY, Events.EVENT_TIMEZONE, Events.EVENT_END_TIMEZONE};
    private static final String[] REPEAT_COLUMNS = {Events.RRULE, Events.RDATE, Events.EXRULE, Events.EXDATE,
            Events.ORIGINAL_INSTANCE_TIME, Events.ORIGINAL_ALL_DAY};
    /** Every column this writes. All of them are written each time, so nothing old stays behind. */
    static final String[] COLUMNS = {Events.TITLE, Events.EVENT_LOCATION, Events.DESCRIPTION,
            Events.DTSTART, Events.DTEND, Events.DURATION, Events.ALL_DAY, Events.EVENT_TIMEZONE,
            Events.EVENT_END_TIMEZONE, Events.RRULE, Events.RDATE, Events.EXRULE, Events.EXDATE,
            Events.ORIGINAL_INSTANCE_TIME, Events.ORIGINAL_ALL_DAY, Events.STATUS, Events.AVAILABILITY,
            Events.ACCESS_LEVEL, Events.EVENT_COLOR, Events.ORGANIZER, Events.UID_2445};
    /** What Android understands of a repeat rule; it refuses the whole event over anything else. */
    private static final List<String> RULE_PARTS = Arrays.asList("FREQ", "UNTIL", "COUNT", "INTERVAL",
            "BYSECOND", "BYMINUTE", "BYHOUR", "BYDAY", "BYMONTHDAY", "BYYEARDAY", "BYWEEKNO", "BYMONTH",
            "BYSETPOS", "WKST");
    private static final List<String> MAPPED_LINES = Arrays.asList("SUMMARY", "LOCATION", "DESCRIPTION",
            "DTSTART", "DTEND", "DURATION", "RRULE", "RDATE", "EXRULE", "EXDATE", "STATUS", "TRANSP", "CLASS",
            "ATTENDEE", "VALARM/TRIGGER");

    static final class Guest {
        final String email;
        final String name;
        final int relationship;
        final int type;
        final int status;

        Guest(String email, String name, int relationship, int type, int status) {
            this.email = email;
            this.name = name == null ? "" : name;
            this.relationship = relationship;
            this.type = type;
            this.status = status;
        }

        @Override
        public String toString() {
            return email + '\u0001' + name + '\u0001' + relationship + '\u0001' + type + '\u0001' + status;
        }
    }

    static final class Reminder {
        final int minutes;
        final int method;

        Reminder(int minutes, int method) {
            this.minutes = minutes;
            this.method = method;
        }

        @Override
        public String toString() {
            return minutes + ":" + method;
        }
    }

    /** One row in Android's calendar: an event, a series, or one changed occurrence. */
    static final class Row {
        /** Which occurrence this is; "" for the event or series itself. */
        final String occurrence;
        final Map<String, Object> values = new LinkedHashMap<>();
        final List<Reminder> reminders = new ArrayList<>();
        final List<Guest> guests = new ArrayList<>();

        Row(String occurrence) {
            this.occurrence = occurrence;
        }

        String string(String column) {
            Object value = values.get(column);
            return value == null ? "" : value.toString();
        }

        long number(String column) {
            Object value = values.get(column);
            return value instanceof Number ? ((Number) value).longValue() : 0L;
        }
    }

    /** An event with all its changed occurrences, the series itself first. */
    static final class Unit {
        final List<Row> rows = new ArrayList<>();
        /**
         * True when the file holds occurrences without their series, as when someone is invited to a
         * single one. They then stand by themselves.
         */
        boolean detached;

        Row row(String occurrence) {
            for (Row row : rows) {
                if (row.occurrence.equals(occurrence)) {
                    return row;
                }
            }
            return null;
        }
    }

    private final ZoneId phoneZone;
    /** The calendar owner's address, the organiser of every event that names none. */
    private final String owner;

    EventMapper(ZoneId phoneZone, String owner) {
        this.phoneZone = phoneZone;
        this.owner = owner == null ? "" : owner;
    }

    // ------------------------------------------------------------
    //  From the server to the phone
    // ------------------------------------------------------------

    static ContentLines.Document parse(String text) throws ContentLines.DamagedException {
        ContentLines.Document document = ContentLines.parse(text, "VCALENDAR");
        if (document.root.blocks("VEVENT").isEmpty()) {
            throw new ContentLines.DamagedException("no event inside");
        }
        return document;
    }

    Unit toPhone(ContentLines.Document document) throws ContentLines.DamagedException {
        Unit unit = new Unit();
        Map<String, ContentLines.Block> blocks = blocks(document);
        ContentLines.Block master = blocks.get("");
        try {
            Moment start = master == null ? null : moment(master.line("DTSTART"), document.root, null);
            unit.detached = master == null;
            for (Map.Entry<String, ContentLines.Block> entry : blocks.entrySet()) {
                unit.rows.add(row(entry.getKey(), entry.getValue(), document.root, start));
            }
        } catch (RuntimeException e) {
            // Dates like 20261345, numbers that aren't, and whatever else turns up in real files.
            throw new ContentLines.DamagedException("a date or number can't be read");
        }
        return unit;
    }

    /** The events of a file by occurrence, the series under "" and first. */
    private Map<String, ContentLines.Block> blocks(ContentLines.Document document)
            throws ContentLines.DamagedException {
        ContentLines.Block master = null;
        List<ContentLines.Block> changed = new ArrayList<>();
        for (ContentLines.Block block : document.root.blocks("VEVENT")) {
            ContentLines.Line recurrence = block.line("RECURRENCE-ID");
            if (recurrence == null) {
                if (master == null || sequence(block) > sequence(master)) {
                    master = block;
                }
            } else if (!"THISANDFUTURE".equalsIgnoreCase(recurrence.param("RANGE"))) {
                // Android has no "this and all following"; such a block stays on the server only.
                changed.add(block);
            }
        }
        Map<String, ContentLines.Block> out = new LinkedHashMap<>();
        if (master != null) {
            out.put("", master);
        }
        try {
            Moment start = master == null ? null : moment(master.line("DTSTART"), document.root, null);
            for (ContentLines.Block block : changed) {
                Moment instance = instance(moment(block.line("RECURRENCE-ID"), document.root, start), start);
                String key = occurrenceKey(instance);
                ContentLines.Block other = out.get(key);
                if (other == null || sequence(block) > sequence(other)) {
                    out.put(key, block);
                }
            }
        } catch (RuntimeException e) {
            throw new ContentLines.DamagedException("a date can't be read");
        }
        if (out.isEmpty()) {
            throw new ContentLines.DamagedException("no event inside");
        }
        return out;
    }

    private static int sequence(ContentLines.Block block) {
        ContentLines.Line line = block.line("SEQUENCE");
        try {
            return line == null ? 0 : Integer.parseInt(line.value().trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String occurrenceKey(Moment instance) {
        return instance.date ? day(instance.local.toLocalDate()) : utc(instance.millis());
    }

    /** Brings the time an occurrence would have had into the form the series uses. */
    private static Moment instance(Moment instance, Moment start) {
        if (start == null || start.date == instance.date) {
            return instance;
        }
        if (start.date) {
            return new Moment(true, instance.local.toLocalDate().atStartOfDay(), ZoneOffset.UTC);
        }
        return new Moment(false, instance.local.toLocalDate().atTime(start.local.toLocalTime()), start.zone);
    }

    private Row row(String occurrence, ContentLines.Block block, ContentLines.Block calendar, Moment masterStart)
            throws ContentLines.DamagedException {
        Row row = new Row(occurrence);
        Map<String, Object> values = row.values;
        for (String column : COLUMNS) {
            values.put(column, null);
        }
        values.put(Events.TITLE, textOf(block, "SUMMARY"));
        values.put(Events.EVENT_LOCATION, textOf(block, "LOCATION"));
        values.put(Events.DESCRIPTION, textOf(block, "DESCRIPTION"));
        ContentLines.Line uid = block.line("UID");
        values.put(Events.UID_2445, uid == null ? null : uid.text());

        if (block.line("DTSTART") == null) {
            throw new ContentLines.DamagedException("no start time");
        }
        Moment start = moment(block.line("DTSTART"), calendar, null);
        Moment end = end(block, calendar, start);
        boolean series = masterStart != null && occurrence.isEmpty();
        String rule = series ? rules(block, "RRULE", start) : null;
        String dates = series ? dates(block, "RDATE", calendar, start) : null;
        boolean repeats = rule != null || dates != null;
        values.put(Events.DTSTART, start.millis());
        values.put(Events.ALL_DAY, start.date ? 1 : 0);
        values.put(Events.EVENT_TIMEZONE, start.date ? "UTC" : start.zoneId());
        if (repeats) {
            long length = end.millis() - start.millis();
            values.put(Events.DURATION, start.date ? "P" + length / 86_400_000L + "D" : "P" + length / 1000L + "S");
            if (rule == null) {
                // With dates alone Android leaves out the start itself.
                dates = utc(start.millis()) + (dates.isEmpty() ? "" : "," + dates);
            }
            values.put(Events.RRULE, rule);
            values.put(Events.RDATE, dates);
            values.put(Events.EXRULE, rules(block, "EXRULE", start));
            values.put(Events.EXDATE, dates(block, "EXDATE", calendar, start));
        } else {
            values.put(Events.DTEND, end.millis());
            if (!start.date && !end.zoneId().equals(start.zoneId())) {
                values.put(Events.EVENT_END_TIMEZONE, end.zoneId());
            }
        }
        if (masterStart != null && !occurrence.isEmpty()) {
            Moment instance = instance(moment(block.line("RECURRENCE-ID"), calendar, masterStart), masterStart);
            values.put(Events.ORIGINAL_INSTANCE_TIME, instance.millis());
            values.put(Events.ORIGINAL_ALL_DAY, masterStart.date ? 1 : 0);
        }

        values.put(Events.STATUS, status(block));
        values.put(Events.AVAILABILITY, "TRANSPARENT".equals(upper(block, "TRANSP"))
                ? Events.AVAILABILITY_FREE : Events.AVAILABILITY_BUSY);
        values.put(Events.ACCESS_LEVEL, access(block));
        ContentLines.Line color = block.line("COLOR");
        values.put(Events.EVENT_COLOR, color == null ? null : CssColors.parse(color.text()));
        addGuests(block, row);
        for (ContentLines.Block alarm : block.blocks("VALARM")) {
            Reminder reminder = reminder(alarm, calendar, start, end, repeats);
            if (reminder != null && !contains(row.reminders, reminder)) {
                row.reminders.add(reminder);
            }
        }
        return row;
    }

    private static String textOf(ContentLines.Block block, String name) {
        ContentLines.Line line = block.line(name);
        return line == null || line.value().isEmpty() ? null : line.text();
    }

    private static String upper(ContentLines.Block block, String name) {
        ContentLines.Line line = block.line(name);
        return line == null ? "" : line.value().trim().toUpperCase(Locale.US);
    }

    private static int status(ContentLines.Block block) {
        String status = upper(block, "STATUS");
        return status.equals("TENTATIVE") ? Events.STATUS_TENTATIVE
                : status.equals("CANCELLED") ? Events.STATUS_CANCELED : Events.STATUS_CONFIRMED;
    }

    private static int access(ContentLines.Block block) {
        String access = upper(block, "CLASS");
        return access.isEmpty() ? Events.ACCESS_DEFAULT : access.equals("PUBLIC") ? Events.ACCESS_PUBLIC
                : access.equals("CONFIDENTIAL") ? Events.ACCESS_CONFIDENTIAL : Events.ACCESS_PRIVATE;
    }

    // ---- Times

    /** A date, or a time in a zone. */
    private static final class Moment {
        final boolean date;
        final LocalDateTime local;
        final ZoneId zone;

        Moment(boolean date, LocalDateTime local, ZoneId zone) {
            this.date = date;
            this.local = local;
            this.zone = zone;
        }

        long millis() {
            return TimeZones.millis(local, date ? ZoneOffset.UTC : zone);
        }

        String zoneId() {
            return date || zone.equals(ZoneOffset.UTC) ? "UTC" : zone.getId();
        }
    }

    private Moment moment(ContentLines.Line line, ContentLines.Block calendar, Moment like) {
        return moment(line.value().trim(), line, calendar, like);
    }

    private Moment moment(String value, ContentLines.Line line, ContentLines.Block calendar, Moment like) {
        LocalDate date = LocalDate.of(Integer.parseInt(value.substring(0, 4)),
                Integer.parseInt(value.substring(4, 6)), Integer.parseInt(value.substring(6, 8)));
        if (value.length() < 15) {
            return new Moment(true, date.atStartOfDay(), ZoneOffset.UTC);
        }
        int second = Integer.parseInt(value.substring(13, 15));
        LocalDateTime local = date.atTime(Integer.parseInt(value.substring(9, 11)),
                Integer.parseInt(value.substring(11, 13)), Math.min(second, 59));
        if (value.endsWith("Z")) {
            return new Moment(false, local, ZoneOffset.UTC);
        }
        String name = line.param("TZID");
        if (name.isEmpty()) {
            // No zone at all means "wherever you are".
            return new Moment(false, local, like == null || like.date ? phoneZone : like.zone);
        }
        return new Moment(false, local, TimeZones.find(name, calendar, local, phoneZone));
    }

    private Moment end(ContentLines.Block block, ContentLines.Block calendar, Moment start) {
        ContentLines.Line line = block.line("DTEND");
        ContentLines.Line duration = block.line("DURATION");
        Moment end;
        if (line != null) {
            end = moment(line, calendar, start);
            if (end.date != start.date) {
                end = new Moment(start.date, start.date ? end.local.toLocalDate().atStartOfDay() : end.local,
                        start.date ? start.zone : end.date ? start.zone : end.zone);
            }
        } else if (duration != null) {
            long seconds = seconds(duration.value());
            end = start.date
                    ? new Moment(true, start.local.plusDays(Math.max(0, seconds / 86_400L)), start.zone)
                    : new Moment(false, TimeZones.local(start.millis() + seconds * 1000L, start.zone), start.zone);
        } else {
            end = start;
        }
        if (start.date && end.millis() <= start.millis()) {
            return new Moment(true, start.local.plusDays(1), start.zone);
        }
        return end.millis() < start.millis() ? start : end;
    }

    /** "-P1DT2H30M" and the like in seconds. */
    static long seconds(String duration) {
        String text = duration.trim().toUpperCase(Locale.US);
        int sign = text.startsWith("-") ? -1 : 1;
        long total = 0;
        long number = 0;
        boolean any = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') {
                number = number * 10 + (c - '0');
                any = true;
                continue;
            }
            total += number * (c == 'W' ? 604_800L : c == 'D' ? 86_400L : c == 'H' ? 3600L : c == 'M' ? 60L
                    : c == 'S' ? 1L : 0L);
            number = 0;
        }
        if (!any) {
            throw new IllegalArgumentException("no duration");
        }
        return sign * total;
    }

    private static String day(LocalDate date) {
        return String.format(Locale.US, "%04d%02d%02d", date.getYear(), date.getMonthValue(), date.getDayOfMonth());
    }

    private static String localText(LocalDateTime time) {
        return day(time.toLocalDate()) + String.format(Locale.US, "T%02d%02d%02d",
                time.getHour(), time.getMinute(), time.getSecond());
    }

    private static String utc(long millis) {
        return localText(TimeZones.local(millis, ZoneOffset.UTC)) + "Z";
    }

    // ---- Repeats

    private String rules(ContentLines.Block block, String name, Moment start) {
        StringBuilder out = new StringBuilder();
        for (ContentLines.Line line : block.lines(name)) {
            String rule = rule(line.value(), start);
            if (!rule.isEmpty()) {
                out.append(out.length() == 0 ? "" : "\n").append(rule);
            }
        }
        return out.length() == 0 ? null : out.toString();
    }

    /** A repeat rule the way Android accepts it. */
    private static String rule(String value, Moment start) {
        StringBuilder out = new StringBuilder();
        String upper = value.trim().toUpperCase(Locale.US);
        boolean monthly = upper.contains("FREQ=MONTHLY") || upper.contains("FREQ=YEARLY");
        for (String part : upper.split(";")) {
            int equals = part.indexOf('=');
            String key = equals < 0 ? "" : part.substring(0, equals).trim();
            String content = equals < 0 ? "" : part.substring(equals + 1).replace(" ", "");
            if (!RULE_PARTS.contains(key) || content.isEmpty()) {
                continue;
            }
            if (key.equals("UNTIL")) {
                content = until(content, start);
            } else if (key.equals("BYDAY") && !monthly) {
                // "The first Monday" only means something within a month or a year.
                content = content.replaceAll("[+-]?[0-9]+(?=[A-Z])", "");
            }
            out.append(out.length() == 0 ? "" : ";").append(key).append('=').append(content);
        }
        return out.indexOf("FREQ=") < 0 ? "" : out.toString();
    }

    /** Android wants the end of a timed series in UTC, and includes a bare date only up to midnight. */
    private static String until(String value, Moment start) {
        LocalDate date = LocalDate.of(Integer.parseInt(value.substring(0, 4)),
                Integer.parseInt(value.substring(4, 6)), Integer.parseInt(value.substring(6, 8)));
        if (start.date) {
            return day(date);
        }
        if (value.length() < 15) {
            return utc(TimeZones.millis(date.atTime(23, 59, 59), start.zone));
        }
        if (value.endsWith("Z")) {
            return value;
        }
        return utc(TimeZones.millis(date.atTime(Integer.parseInt(value.substring(9, 11)),
                Integer.parseInt(value.substring(11, 13)), Integer.parseInt(value.substring(13, 15))), start.zone));
    }

    /** Extra or left-out dates in one line of UTC times, sorted. Null when there are none. */
    private String dates(ContentLines.Block block, String name, ContentLines.Block calendar, Moment start) {
        TreeSet<Long> out = new TreeSet<>();
        List<ContentLines.Line> lines = block.lines(name);
        for (ContentLines.Line line : lines) {
            for (String value : line.value().split(",")) {
                if (!value.trim().isEmpty()) {
                    out.add(dateMillis(value, line, calendar, start));
                }
            }
        }
        if (name.equals("RDATE") && block.line("RRULE") == null) {
            out.remove(start.millis());
        }
        return lines.isEmpty() ? null : out.isEmpty() && !name.equals("RDATE") ? null : utcList(out);
    }

    private long dateMillis(String value, ContentLines.Line line, ContentLines.Block calendar, Moment start) {
        String text = value.trim();
        int slash = text.indexOf('/');
        return instance(moment(slash < 0 ? text : text.substring(0, slash), line, calendar, start), start).millis();
    }

    private static String utcList(Iterable<Long> times) {
        StringBuilder out = new StringBuilder();
        for (Long time : times) {
            out.append(out.length() == 0 ? "" : ",").append(utc(time));
        }
        return out.toString();
    }

    // ---- Guests and reminders

    private void addGuests(ContentLines.Block block, Row row) {
        ContentLines.Line organizerLine = block.line("ORGANIZER");
        String organizer = organizerLine == null ? "" : email(organizerLine);
        row.values.put(Events.ORGANIZER, organizer.isEmpty() ? owner : organizer);
        for (ContentLines.Line line : block.lines("ATTENDEE")) {
            Guest guest = guest(line, organizer);
            if (guest != null && find(row.guests, guest.email) == null) {
                row.guests.add(guest);
            }
        }
    }

    private static String email(ContentLines.Line line) {
        String email = CalendarAddress.email(line.value());
        return email.isEmpty() ? CalendarAddress.email(line.param("EMAIL")) : email;
    }

    private static Guest guest(ContentLines.Line line, String organizer) {
        String email = email(line);
        if (email.isEmpty()) {
            return null;
        }
        String kind = line.param("CUTYPE").toUpperCase(Locale.US);
        String role = line.param("ROLE").toUpperCase(Locale.US);
        int type = kind.equals("RESOURCE") || kind.equals("ROOM") ? Attendees.TYPE_RESOURCE
                : role.equals("OPT-PARTICIPANT") || role.equals("NON-PARTICIPANT") ? Attendees.TYPE_OPTIONAL
                : Attendees.TYPE_REQUIRED;
        String answer = line.param("PARTSTAT").toUpperCase(Locale.US);
        int status = answer.equals("ACCEPTED") ? Attendees.ATTENDEE_STATUS_ACCEPTED
                : answer.equals("DECLINED") ? Attendees.ATTENDEE_STATUS_DECLINED
                : answer.equals("TENTATIVE") ? Attendees.ATTENDEE_STATUS_TENTATIVE
                : Attendees.ATTENDEE_STATUS_INVITED;
        return new Guest(email, line.param("CN"), email.equals(organizer)
                ? Attendees.RELATIONSHIP_ORGANIZER : Attendees.RELATIONSHIP_ATTENDEE, type, status);
    }

    private static Guest find(List<Guest> guests, String email) {
        for (Guest guest : guests) {
            if (guest.email.equalsIgnoreCase(email)) {
                return guest;
            }
        }
        return null;
    }

    private static boolean contains(List<Reminder> reminders, Reminder wanted) {
        for (Reminder reminder : reminders) {
            if (reminder.minutes == wanted.minutes && reminder.method == wanted.method) {
                return true;
            }
        }
        return false;
    }

    /** Null for a reminder Android can't show, such as one after the start. */
    private Reminder reminder(ContentLines.Block alarm, ContentLines.Block calendar, Moment start, Moment end,
                              boolean repeats) {
        ContentLines.Line trigger = alarm.line("TRIGGER");
        String action = upper(alarm, "ACTION");
        if (trigger == null || action.equals("NONE") || action.equals("PROCEDURE")) {
            return null;
        }
        long before;
        try {
            String value = trigger.value().trim();
            if (value.matches("[0-9]{8}T[0-9]{6}Z?")) {
                if (repeats) {
                    return null;
                }
                before = (start.millis() - moment(trigger, calendar, start).millis()) / 1000L;
            } else {
                before = -seconds(value);
                if ("END".equalsIgnoreCase(trigger.param("RELATED"))) {
                    before -= (end.millis() - start.millis()) / 1000L;
                }
            }
        } catch (RuntimeException e) {
            return null;
        }
        long minutes = before / 60L;
        if (before < 0 || minutes > 4 * 7 * 24 * 60 * 13L) {
            return null;
        }
        return new Reminder((int) minutes, action.equals("EMAIL") ? Reminders.METHOD_EMAIL : Reminders.METHOD_ALERT);
    }

    // ------------------------------------------------------------
    //  From the phone back into the server's text
    // ------------------------------------------------------------

    /**
     * Puts what the phone has into the server's own text. A line is only replaced when its value
     * differs from what the text already says.
     *
     * @param rewrite replaces every value the phone has, changed or not, for the self-check
     */
    void apply(ContentLines.Document document, Unit phone, boolean rewrite) throws ContentLines.DamagedException {
        Unit before = toPhone(document);
        for (Map.Entry<String, ContentLines.Block> entry : blocks(document).entrySet()) {
            Row now = phone.row(entry.getKey());
            Row was = before.row(entry.getKey());
            if (now == null) {
                // A missing row is a deleted occurrence, which only sending changes will deal with.
                throw new ContentLines.DamagedException("an occurrence is missing on the phone");
            }
            ContentLines.Block block = entry.getValue();
            applyText(block, "SUMMARY", Events.TITLE, was, now, rewrite);
            applyText(block, "LOCATION", Events.EVENT_LOCATION, was, now, rewrite);
            applyText(block, "DESCRIPTION", Events.DESCRIPTION, was, now, rewrite);
            applyWord(block, "STATUS", Events.STATUS, was, now, rewrite, statusWord(now));
            applyWord(block, "TRANSP", Events.AVAILABILITY, was, now, rewrite,
                    now.number(Events.AVAILABILITY) == Events.AVAILABILITY_FREE ? "TRANSPARENT" : "OPAQUE");
            applyWord(block, "CLASS", Events.ACCESS_LEVEL, was, now, rewrite, accessWord(now));
            applyTimes(block, document.root, was, now, rewrite);
            applyGuests(block, was, now, rewrite);
            applyReminders(block, document.root, was, now, rewrite);
        }
    }

    private static void applyText(ContentLines.Block block, String name, String column, Row was, Row now,
                                  boolean rewrite) {
        String text = now.string(column);
        if (!rewrite && text.equals(was.string(column))) {
            return;
        }
        ContentLines.Line line = block.line(name);
        if (text.isEmpty()) {
            if (line != null && !line.value().isEmpty()) {
                block.remove(line);
            }
        } else if (line == null) {
            block.add("", name, ContentLines.escape(text));
        } else {
            line.setValue(ContentLines.escape(text));
        }
    }

    private static void applyWord(ContentLines.Block block, String name, String column, Row was, Row now,
                                  boolean rewrite, String word) {
        boolean same = was.number(column) == now.number(column);
        ContentLines.Line line = block.line(name);
        if (same && (!rewrite || line == null)) {
            return;
        }
        if (line == null) {
            block.add("", name, word);
        } else {
            line.setValue(word);
        }
    }

    private static String statusWord(Row row) {
        long status = row.number(Events.STATUS);
        return status == Events.STATUS_TENTATIVE ? "TENTATIVE"
                : status == Events.STATUS_CANCELED ? "CANCELLED" : "CONFIRMED";
    }

    private static String accessWord(Row row) {
        long access = row.number(Events.ACCESS_LEVEL);
        return access == Events.ACCESS_PRIVATE ? "PRIVATE"
                : access == Events.ACCESS_CONFIDENTIAL ? "CONFIDENTIAL" : "PUBLIC";
    }

    private void applyTimes(ContentLines.Block block, ContentLines.Block calendar, Row was, Row now,
                            boolean rewrite) {
        Moment start = moment(block.line("DTSTART"), calendar, null);
        Moment end = end(block, calendar, start);
        long startMillis = now.number(Events.DTSTART);
        boolean allDay = now.number(Events.ALL_DAY) != 0;
        long endMillis = now.string(Events.DURATION).isEmpty() ? now.number(Events.DTEND)
                : startMillis + seconds(now.string(Events.DURATION)) * 1000L;
        if (rewrite || !same(TIME_COLUMNS, was, now)) {
            String zone = now.string(Events.EVENT_TIMEZONE);
            String endZone = now.string(Events.EVENT_END_TIMEZONE);
            setMoment(block.line("DTSTART"), start, startMillis, allDay, zone);
            ContentLines.Line endLine = block.line("DTEND");
            ContentLines.Line duration = block.line("DURATION");
            if (endLine != null) {
                boolean own = now.string(Events.DURATION).isEmpty();
                setMoment(endLine, moment(endLine, calendar, start), endMillis, allDay,
                        !endZone.isEmpty() ? endZone : own ? zone : end.zoneId());
            } else if (duration != null) {
                long seconds = (endMillis - startMillis) / 1000L;
                duration.setValue(allDay ? "P" + seconds / 86_400L + "D" : "PT" + seconds + "S");
            } else if (endMillis != end.millis()) {
                setMoment(block.add("", "DTEND", ""), start, endMillis, allDay, zone);
            }
        }
        for (String name : new String[]{"RRULE", "EXRULE"}) {
            String column = name.equals("RRULE") ? Events.RRULE : Events.EXRULE;
            if (rewrite || !now.string(column).equals(was.string(column))) {
                String[] rules = now.string(column).isEmpty() ? new String[0] : now.string(column).split("\n");
                List<ContentLines.Line> lines = block.lines(name);
                for (int i = 0; i < Math.max(rules.length, lines.size()); i++) {
                    if (i >= rules.length) {
                        block.remove(lines.get(i));
                    } else if (i >= lines.size()) {
                        block.add("", name, rules[i]);
                    } else {
                        lines.get(i).setValue(rules[i]);
                    }
                }
            }
        }
        applyDates(block, "EXDATE", calendar, start, was.string(Events.EXDATE), now.string(Events.EXDATE), rewrite);
        applyDates(block, "RDATE", calendar, start, was.string(Events.RDATE), now.string(Events.RDATE), rewrite);
    }

    /** Writes a time in the form the line already has, as far as the zone is still the same one. */
    private void setMoment(ContentLines.Line line, Moment old, long millis, boolean allDay, String zoneId) {
        if (allDay) {
            line.setParam("TZID", null);
            line.setParam("VALUE", "DATE");
            line.setValue(day(TimeZones.local(millis, ZoneOffset.UTC).toLocalDate()));
            return;
        }
        if ("DATE".equalsIgnoreCase(line.param("VALUE"))) {
            line.setParam("VALUE", null);
        }
        boolean sameZone = !old.date && old.zoneId().equals(zoneId);
        if (zoneId.equals("UTC") && (!sameZone || !line.hasParam("TZID"))) {
            line.setParam("TZID", null);
            line.setValue(utc(millis));
            return;
        }
        if (!sameZone) {
            line.setParam("TZID", zoneId);
        }
        ZoneId zone = sameZone ? old.zone : ZoneId.of(zoneId);
        line.setValue(localText(TimeZones.local(millis, zone)));
    }

    /** Takes out the dates that are gone and adds the new ones; the others keep their form. */
    private void applyDates(ContentLines.Block block, String name, ContentLines.Block calendar, Moment start,
                            String was, String now, boolean rewrite) {
        if (was.equals(now) && !rewrite) {
            return;
        }
        TreeSet<Long> wanted = new TreeSet<>();
        for (String value : now.split(",")) {
            if (!value.isEmpty()) {
                LocalDate date = LocalDate.of(Integer.parseInt(value.substring(0, 4)),
                        Integer.parseInt(value.substring(4, 6)), Integer.parseInt(value.substring(6, 8)));
                wanted.add(TimeZones.millis(date.atTime(Integer.parseInt(value.substring(9, 11)),
                        Integer.parseInt(value.substring(11, 13)), Integer.parseInt(value.substring(13, 15))),
                        ZoneOffset.UTC));
            }
        }
        if (name.equals("RDATE")) {
            wanted.remove(start.millis());
        }
        for (ContentLines.Line line : block.lines(name)) {
            List<String> keep = new ArrayList<>();
            for (String value : line.value().split(",")) {
                boolean period = value.indexOf('/') >= 0;
                long millis = value.trim().isEmpty() ? Long.MIN_VALUE : dateMillis(value, line, calendar, start);
                boolean stays = wanted.contains(millis) || name.equals("RDATE") && millis == start.millis();
                if (stays && (!rewrite || period || millis == start.millis())) {
                    keep.add(value);
                    wanted.remove(millis);
                }
            }
            if (keep.isEmpty()) {
                block.remove(line);
            } else {
                line.setValue(ContentLines.join(keep, ','));
            }
        }
        for (Long millis : wanted) {
            ContentLines.Line line = block.add("", name, "");
            ContentLines.Line like = block.line("DTSTART");
            if (like.hasParam("TZID")) {
                line.setParam("TZID", like.param("TZID"));
            }
            setMoment(line, start, millis, start.date, start.zoneId());
        }
    }

    private void applyGuests(ContentLines.Block block, Row was, Row now, boolean rewrite) {
        if (!rewrite && guestText(was).equals(guestText(now))) {
            return;
        }
        for (ContentLines.Line line : block.lines("ATTENDEE")) {
            Guest old = guest(line, was.string(Events.ORGANIZER));
            if (old == null) {
                continue;
            }
            Guest guest = find(now.guests, old.email);
            if (guest == null) {
                block.remove(line);
                continue;
            }
            if (!guest.name.equals(old.name) || rewrite && !guest.name.isEmpty()) {
                line.setParam("CN", guest.name.isEmpty() ? null : guest.name);
            }
            if (guest.status != old.status || rewrite && line.hasParam("PARTSTAT")) {
                line.setParam("PARTSTAT", answerWord(guest.status));
            }
            if (guest.type != old.type) {
                setType(line, guest.type);
            }
        }
        for (Guest guest : now.guests) {
            if (find(was.guests, guest.email) == null) {
                ContentLines.Line line = block.add("", "ATTENDEE", "mailto:" + guest.email);
                if (!guest.name.isEmpty()) {
                    line.setParam("CN", guest.name);
                }
                setType(line, guest.type);
                line.setParam("PARTSTAT", answerWord(guest.status));
            }
        }
    }

    private static void setType(ContentLines.Line line, int type) {
        line.setParam("CUTYPE", type == Attendees.TYPE_RESOURCE ? "RESOURCE" : "INDIVIDUAL");
        line.setParam("ROLE", type == Attendees.TYPE_OPTIONAL ? "OPT-PARTICIPANT" : "REQ-PARTICIPANT");
    }

    private static String answerWord(int status) {
        return status == Attendees.ATTENDEE_STATUS_ACCEPTED ? "ACCEPTED"
                : status == Attendees.ATTENDEE_STATUS_DECLINED ? "DECLINED"
                : status == Attendees.ATTENDEE_STATUS_TENTATIVE ? "TENTATIVE" : "NEEDS-ACTION";
    }

    private void applyReminders(ContentLines.Block block, ContentLines.Block calendar, Row was, Row now,
                                boolean rewrite) {
        if (!rewrite && reminderText(was).equals(reminderText(now))) {
            return;
        }
        Moment start = moment(block.line("DTSTART"), calendar, null);
        Moment end = end(block, calendar, start);
        boolean repeats = !was.string(Events.DURATION).isEmpty();
        List<Reminder> added = new ArrayList<>(now.reminders);
        for (ContentLines.Block alarm : block.blocks("VALARM")) {
            Reminder old = reminder(alarm, calendar, start, end, repeats);
            if (old == null) {
                // Not shown on the phone, so its absence there means nothing.
                continue;
            }
            if (!contains(now.reminders, old)) {
                block.remove(alarm);
                continue;
            }
            for (int i = added.size() - 1; i >= 0; i--) {
                if (added.get(i).minutes == old.minutes && added.get(i).method == old.method) {
                    added.remove(i);
                }
            }
            ContentLines.Line trigger = alarm.line("TRIGGER");
            if (rewrite && !trigger.hasParam("RELATED") && !trigger.hasParam("VALUE")) {
                trigger.setValue("-PT" + old.minutes + "M");
            }
        }
        for (Reminder reminder : added) {
            ContentLines.Block alarm = ContentLines.Block.create("VALARM");
            alarm.add("", "ACTION", reminder.method == Reminders.METHOD_EMAIL ? "EMAIL" : "DISPLAY");
            alarm.add("", "TRIGGER", "-PT" + reminder.minutes + "M");
            alarm.add("", "DESCRIPTION", "Reminder");
            block.add(alarm);
        }
    }

    // ------------------------------------------------------------
    //  Comparing
    // ------------------------------------------------------------

    private static boolean same(String[] columns, Row a, Row b) {
        for (String column : columns) {
            if (!a.string(column).equals(b.string(column))) {
                return false;
            }
        }
        return true;
    }

    private static String guestText(Row row) {
        TreeSet<String> out = new TreeSet<>();
        for (Guest guest : row.guests) {
            out.add(guest.toString());
        }
        return out.toString();
    }

    private static String reminderText(Row row) {
        TreeSet<String> out = new TreeSet<>();
        for (Reminder reminder : row.reminders) {
            out.add(reminder.toString());
        }
        return out.toString();
    }

    private static String group(Row row, String group) {
        StringBuilder out = new StringBuilder();
        String[] columns = group.equals(TITLE) ? new String[]{Events.TITLE}
                : group.equals(PLACE) ? new String[]{Events.EVENT_LOCATION}
                : group.equals(NOTES) ? new String[]{Events.DESCRIPTION}
                : group.equals(TIME) ? TIME_COLUMNS
                : group.equals(REPEATS) ? REPEAT_COLUMNS
                : group.equals(STATUS) ? new String[]{Events.STATUS}
                : group.equals(BUSY) ? new String[]{Events.AVAILABILITY}
                : group.equals(PRIVACY) ? new String[]{Events.ACCESS_LEVEL}
                : group.equals(COLOR) ? new String[]{Events.EVENT_COLOR}
                : group.equals(GUESTS) ? new String[]{Events.ORGANIZER}
                : new String[0];
        for (String column : columns) {
            out.append(row.string(column)).append('\u0002');
        }
        if (group.equals(GUESTS)) {
            out.append(guestText(row));
        } else if (group.equals(REMINDERS)) {
            out.append(reminderText(row));
        }
        return out.toString();
    }

    static Fingerprint fingerprint(Unit unit) {
        java.util.TreeMap<String, Row> rows = new java.util.TreeMap<>();
        for (Row row : unit.rows) {
            rows.put(row.occurrence, row);
        }
        Fingerprint out = new Fingerprint(VERSION);
        for (String group : GROUPS) {
            StringBuilder content = new StringBuilder();
            for (Row row : rows.values()) {
                content.append(row.occurrence).append('\u0003').append(group(row, group)).append('\u0004');
            }
            out.put(group, content.toString());
        }
        out.put(OCCURRENCES, rows.keySet().toString());
        return out;
    }

    /**
     * Works out what sending this event back would do to it, without sending anything: first with
     * nothing changed on the phone, then with every detail written anew. Returns what would be
     * lost or altered, empty when nothing would.
     */
    List<String> selfCheck(String text, Unit phone) {
        List<String> out = new ArrayList<>();
        try {
            ContentLines.Document original = parse(text);
            if (!original.text().equals(text)) {
                out.add("file");
            }
            ContentLines.Document untouched = parse(text);
            apply(untouched, phone, false);
            addNames(out, ContentLines.missing(original.root, untouched.root), null);
            addNames(out, ContentLines.missing(untouched.root, original.root), null);

            ContentLines.Document rewritten = parse(text);
            apply(rewritten, phone, true);
            rewritten = parse(rewritten.text());
            addNames(out, ContentLines.missing(original.root, rewritten.root), MAPPED_LINES);
            List<String> differences = fingerprint(phone).differences(fingerprint(toPhone(rewritten)));
            if (differences != null) {
                addNames(out, differences, null);
            }
            for (ContentLines.Block block : original.root.blocks("VEVENT")) {
                for (ContentLines.Line line : block.lines("RRULE")) {
                    for (String part : line.value().toUpperCase(Locale.US).split(";")) {
                        if (part.indexOf('=') > 0 && !RULE_PARTS.contains(part.substring(0, part.indexOf('=')))) {
                            addNames(out, Arrays.asList("RRULE"), null);
                        }
                    }
                }
            }
        } catch (ContentLines.DamagedException | RuntimeException e) {
            out.add("error: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        return out;
    }

    private static void addNames(List<String> out, List<String> names, List<String> except) {
        for (String name : names) {
            String plain = name.startsWith("VEVENT/") ? name.substring(7) : name;
            if ((except == null || !except.contains(plain)) && !out.contains(plain)) {
                out.add(plain);
            }
        }
    }
}
