package com.jpitsg.sysman;

import android.provider.CalendarContract.Attendees;
import android.provider.CalendarContract.Events;
import android.provider.CalendarContract.Reminders;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Translates an event as the server stores it into the rows Android's calendar keeps, and tells
 * which details differ between two states of it. The way back is in {@link EventWriter}.
 *
 * <p>An event is always handled as a whole: the series together with its changed and cancelled
 * occurrences.
 *
 * <p>Only constants of Android's calendar are used here, so it runs and is tested without a phone.
 */
final class EventMapper implements DavFormat<EventMapper.Unit> {
    /** Raised whenever the translation changes, so that every event is fetched and written again. */
    static final int VERSION = 2;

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
    /** Who is invited, and by whom. */
    static final String GUESTS = "guests";
    /** The calendar owner's own answer to an invitation. */
    static final String REPLY = "reply";
    /** What the other guests answered. Never sent: only they can change it. */
    static final String ANSWERS = "answers";
    /** The dates a series leaves out and the extra ones it has, as a whole. */
    static final String SKIPS = "skips";
    /** With an occurrence behind it: this one is cancelled. */
    static final String SKIP = "skip";
    /** With an occurrence behind it: this one had details of its own and no longer does. */
    static final String OWN = "own";
    /** The details any event has. */
    private static final String[] GROUPS =
            {TITLE, PLACE, NOTES, TIME, STATUS, BUSY, PRIVACY, COLOR, REMINDERS, GUESTS, REPLY, ANSWERS};
    /** The details only a series has. */
    private static final String[] SERIES_GROUPS = {REPEATS, SKIPS};
    /** Every column this writes. All of them are written each time, so nothing old stays behind. */
    static final String[] COLUMNS = {Events.TITLE, Events.EVENT_LOCATION, Events.DESCRIPTION,
            Events.DTSTART, Events.DTEND, Events.DURATION, Events.ALL_DAY, Events.EVENT_TIMEZONE,
            Events.EVENT_END_TIMEZONE, Events.RRULE, Events.RDATE, Events.EXRULE, Events.EXDATE,
            Events.ORIGINAL_INSTANCE_TIME, Events.ORIGINAL_ALL_DAY, Events.STATUS, Events.AVAILABILITY,
            Events.ACCESS_LEVEL, Events.EVENT_COLOR, Events.ORGANIZER, Events.UID_2445};
    /** What Android understands of a repeat rule; it refuses the whole event over anything else. */
    static final List<String> RULE_PARTS = Arrays.asList("FREQ", "UNTIL", "COUNT", "INTERVAL",
            "BYSECOND", "BYMINUTE", "BYHOUR", "BYDAY", "BYMONTHDAY", "BYYEARDAY", "BYWEEKNO", "BYMONTH",
            "BYSETPOS", "WKST");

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
            return number(column, 0L);
        }

        long number(String column, long missing) {
            Object value = values.get(column);
            return value instanceof Number ? ((Number) value).longValue() : missing;
        }

        /** Whether this is an occurrence that doesn't take place. */
        boolean cancelled() {
            return !occurrence.isEmpty() && number(Events.STATUS, Events.STATUS_CONFIRMED) == Events.STATUS_CANCELED;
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

    final ZoneId phoneZone;
    /**
     * The calendar owner's address, the organiser of every event that names none. Android wants
     * something here even when there is no address, so it need not be one.
     */
    final String owner;

    EventMapper(ZoneId phoneZone, String owner) {
        this.phoneZone = phoneZone;
        this.owner = owner == null ? "" : owner;
    }

    @Override
    public int version() {
        return VERSION;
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

    @Override
    public Unit toPhone(String text) throws ContentLines.DamagedException {
        return toPhone(parse(text));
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
    Map<String, ContentLines.Block> blocks(ContentLines.Document document)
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

    static int sequence(ContentLines.Block block) {
        ContentLines.Line line = block.line("SEQUENCE");
        try {
            return line == null ? 0 : Integer.parseInt(line.value().trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** How an occurrence is called: by the time the series has for it. */
    static String occurrenceKey(Moment instance) {
        return instance.date ? day(instance.local.toLocalDate()) : utc(instance.millis());
    }

    /** The same from what Android keeps about it. */
    static String occurrenceKey(long instanceMillis, boolean allDay) {
        String time = utc(instanceMillis);
        return allDay ? time.substring(0, 8) : time;
    }

    /** The same for an occurrence of one of the phone's series. */
    static String occurrenceKey(Row series, long instanceMillis, boolean allDay) {
        return occurrenceKey(allDay || series == null ? instanceMillis : first(instanceMillis, span(series).zone),
                allDay);
    }

    /**
     * When summer time ends, an hour happens twice. A calendar file can only name the first of the
     * two, so a time in the second one has to count as the same time.
     */
    static long first(long millis, String zoneName) {
        ZoneId zone = zoneName.equals("UTC") ? ZoneOffset.UTC : ZoneId.of(zoneName);
        return TimeZones.millis(TimeZones.local(millis, zone), zone);
    }

    /** The time behind such a name. */
    static long occurrenceMillis(String key) {
        LocalDate date = LocalDate.of(Integer.parseInt(key.substring(0, 4)), Integer.parseInt(key.substring(4, 6)),
                Integer.parseInt(key.substring(6, 8)));
        return TimeZones.millis(key.length() < 15 ? date.atStartOfDay() : date.atTime(
                Integer.parseInt(key.substring(9, 11)), Integer.parseInt(key.substring(11, 13)),
                Integer.parseInt(key.substring(13, 15))), ZoneOffset.UTC);
    }

    /**
     * Whether a series has an occurrence at this time. Where a rule is too complicated to say so for
     * certain, the answer is yes: a change that could be meant for it must not get lost.
     *
     * @param dates the extra dates of the series
     */
    static boolean occurs(Moment start, List<String> rules, Set<Long> dates, long instance) {
        if (instance == start.millis() || dates.contains(instance)) {
            return true;
        }
        if (instance < start.millis()) {
            return false;
        }
        LocalDateTime local = TimeZones.local(instance, start.date ? ZoneOffset.UTC : start.zone);
        LocalDate day = local.toLocalDate();
        for (String rule : rules) {
            Map<String, List<String>> parts = new LinkedHashMap<>();
            for (String part : rule.split(";")) {
                int equals = part.indexOf('=');
                if (equals > 0) {
                    parts.put(part.substring(0, equals), Arrays.asList(part.substring(equals + 1).split(",")));
                }
            }
            String frequency = parts.containsKey("FREQ") ? parts.get("FREQ").get(0) : "";
            boolean hours = parts.containsKey("BYHOUR") || parts.containsKey("BYMINUTE")
                    || parts.containsKey("BYSECOND") || frequency.endsWith("LY") && "HOURLY MINUTELY SECONDLY"
                    .contains(frequency);
            if (!hours && TimeZones.millis(day.atTime(start.local.toLocalTime()),
                    start.date ? ZoneOffset.UTC : start.zone) != instance) {
                continue;
            }
            if (parts.containsKey("UNTIL") && occurrenceMillis(parts.get("UNTIL").get(0)) < instance) {
                continue;
            }
            if (onDay(parts, frequency, start.local.toLocalDate(), day)
                    && !over(parts, frequency, start.local.toLocalDate(), day)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a series that takes place a number of times is over before this day. That is only said of
     * daily and weekly ones, where it is enough to count the days.
     */
    private static boolean over(Map<String, List<String>> parts, String frequency, LocalDate start, LocalDate day) {
        boolean weekly = frequency.equals("WEEKLY");
        int interval = parts.containsKey("INTERVAL") ? Integer.parseInt(parts.get("INTERVAL").get(0)) : 1;
        if (!parts.containsKey("COUNT") || !weekly && !frequency.equals("DAILY") || !Arrays.asList("FREQ", "COUNT",
                "UNTIL", "INTERVAL", "WKST", "BYDAY").containsAll(parts.keySet()) || weekly && interval > 1
                && parts.containsKey("BYDAY") && !parts.get("BYDAY").equals(Collections.singletonList(
                start.getDayOfWeek().name().substring(0, 2)))) {
            return false;
        }
        int left = Integer.parseInt(parts.get("COUNT").get(0));
        for (LocalDate next = start; left > 0 && next.isBefore(day); next = next.plusDays(1)) {
            if (onDay(parts, frequency, start, next)
                    && (!weekly || ChronoUnit.DAYS.between(start, next) / 7 % Math.max(1, interval) == 0)) {
                left--;
            }
        }
        return left <= 0;
    }

    private static boolean onDay(Map<String, List<String>> parts, String frequency, LocalDate start, LocalDate day) {
        if (parts.containsKey("BYMONTH")) {
            boolean found = false;
            for (String number : parts.get("BYMONTH")) {
                found |= Integer.parseInt(number) == day.getMonthValue();
            }
            if (!found) {
                return false;
            }
        }
        if (parts.containsKey("BYDAY")) {
            boolean found = false;
            for (String code : parts.get("BYDAY")) {
                found |= code.endsWith(day.getDayOfWeek().name().substring(0, 2));
            }
            if (!found) {
                return false;
            }
        }
        if (parts.containsKey("BYMONTHDAY")) {
            boolean found = false;
            for (String number : parts.get("BYMONTHDAY")) {
                int wanted = Integer.parseInt(number.replace("+", ""));
                found |= (wanted < 0 ? day.lengthOfMonth() + 1 + wanted : wanted) == day.getDayOfMonth();
            }
            return found;
        }
        if (parts.containsKey("BYDAY") || parts.containsKey("BYYEARDAY") || parts.containsKey("BYWEEKNO")) {
            return true;
        }
        if (frequency.equals("DAILY") && parts.containsKey("INTERVAL")) {
            int interval = Math.max(1, Integer.parseInt(parts.get("INTERVAL").get(0)));
            return ChronoUnit.DAYS.between(start, day) % interval == 0;
        }
        return frequency.equals("WEEKLY") ? day.getDayOfWeek() == start.getDayOfWeek()
                : frequency.equals("MONTHLY") ? day.getDayOfMonth() == start.getDayOfMonth()
                : !frequency.equals("YEARLY") || day.getDayOfMonth() == start.getDayOfMonth()
                && (parts.containsKey("BYMONTH") || day.getMonth() == start.getMonth());
    }

    /** The same for a series on the phone. Whether it leaves this occurrence out makes no difference. */
    static boolean occurs(Row series, String occurrence) {
        Moment start = startOf(series);
        return start.date == occurrence.length() < 15 && repeats(series) && occurs(start, rulesOf(series,
                Events.RRULE), times(series, Events.RDATE), occurrenceMillis(occurrence));
    }

    /**
     * How far a series was moved, by the clock on the wall: an hour later stays that across a change to
     * summer time.
     */
    static final class Shift {
        final Moment from;
        final Moment to;

        Shift(Moment from, Moment to) {
            this.from = from;
            this.to = to;
        }

        Moment of(Moment moment) {
            LocalDateTime local = moment.date ? moment.local : from.date
                    ? TimeZones.local(moment.millis(), moment.zone) : meant(moment.millis(), from);
            if (to.date) {
                long days = ChronoUnit.DAYS.between(from.local.toLocalDate(), to.local.toLocalDate());
                return new Moment(true, local.toLocalDate().plusDays(days).atStartOfDay(), ZoneOffset.UTC);
            }
            return new Moment(false, local.plus(Duration.between(from.local, to.local)), to.zone);
        }

        /** Where an occurrence of the series went. */
        Moment of(long instance) {
            ZoneId zone = from.date ? ZoneOffset.UTC : from.zone;
            return of(new Moment(from.date, TimeZones.local(instance, zone), zone));
        }
    }

    /**
     * The time on the clock that an occurrence goes by. When summer time begins, an hour is skipped: what
     * should take place then does so an hour later, but is still called after the time it should have had.
     */
    static LocalDateTime meant(long instance, Moment start) {
        LocalDateTime local = TimeZones.local(instance, start.zone);
        LocalDateTime usual = local.toLocalDate().atTime(start.local.toLocalTime());
        return TimeZones.millis(usual, start.zone) == instance ? usual : local;
    }

    /** Brings the time an occurrence would have had into the form the series uses. */
    static Moment instance(Moment instance, Moment start) {
        if (start == null || start.date && instance.date) {
            return instance;
        }
        if (start.date) {
            return new Moment(true, instance.local.toLocalDate().atStartOfDay(), ZoneOffset.UTC);
        }
        return new Moment(false, instance.date ? instance.local.toLocalDate().atTime(start.local.toLocalTime())
                : TimeZones.local(instance.millis(), start.zone), start.zone);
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

    static String textOf(ContentLines.Block block, String name) {
        ContentLines.Line line = block.line(name);
        return line == null || line.value().isEmpty() ? null : line.text();
    }

    static String upper(ContentLines.Block block, String name) {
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
    static final class Moment {
        final boolean date;
        final LocalDateTime local;
        final ZoneId zone;
        private final long millis;

        Moment(boolean date, LocalDateTime local, ZoneId zone) {
            this.date = date;
            this.local = local;
            this.zone = zone;
            this.millis = TimeZones.millis(local, date ? ZoneOffset.UTC : zone);
        }

        /** A certain moment, also when the clock shows the same time twice. */
        Moment(long millis, ZoneId zone) {
            this.date = false;
            this.local = TimeZones.local(millis, zone);
            this.zone = zone;
            this.millis = millis;
        }

        long millis() {
            return millis;
        }

        String zoneId() {
            return date || zone.equals(ZoneOffset.UTC) ? "UTC" : zone.getId();
        }
    }

    Moment moment(ContentLines.Line line, ContentLines.Block calendar, Moment like) {
        return moment(line.value().trim(), line, calendar, like);
    }

    Moment moment(String value, ContentLines.Line line, ContentLines.Block calendar, Moment like) {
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

    Moment end(ContentLines.Block block, ContentLines.Block calendar, Moment start) {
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
                    : new Moment(start.millis() + seconds * 1000L, start.zone);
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

    static String day(LocalDate date) {
        return String.format(Locale.US, "%04d%02d%02d", date.getYear(), date.getMonthValue(), date.getDayOfMonth());
    }

    static String localText(LocalDateTime time) {
        return day(time.toLocalDate()) + String.format(Locale.US, "T%02d%02d%02d",
                time.getHour(), time.getMinute(), time.getSecond());
    }

    static String utc(long millis) {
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
    static String rule(String value, Moment start) {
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

    long dateMillis(String value, ContentLines.Line line, ContentLines.Block calendar, Moment start) {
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

    static String email(ContentLines.Line line) {
        String email = CalendarAddress.email(line.value());
        return email.isEmpty() ? CalendarAddress.email(line.param("EMAIL")) : email;
    }

    static Guest guest(ContentLines.Line line, String organizer) {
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

    static Guest find(List<Guest> guests, String email) {
        for (Guest guest : guests) {
            if (guest.email.equalsIgnoreCase(email)) {
                return guest;
            }
        }
        return null;
    }

    static boolean contains(List<Reminder> reminders, Reminder wanted) {
        for (Reminder reminder : reminders) {
            if (reminder.minutes == wanted.minutes && reminder.method == wanted.method) {
                return true;
            }
        }
        return false;
    }

    /** Null for a reminder Android can't show, such as one after the start. */
    Reminder reminder(ContentLines.Block alarm, ContentLines.Block calendar, Moment start, Moment end,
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
    //  What the phone has, however it happens to store it
    // ------------------------------------------------------------

    /** When a row takes place. */
    static final class Span {
        final boolean allDay;
        final long start;
        final long end;
        final String zone;
        /** "" when it is the same as {@link #zone}. */
        final String endZone;

        Span(boolean allDay, long start, long end, String zone, String endZone) {
            this.allDay = allDay;
            this.start = start;
            this.end = end;
            this.zone = zone;
            this.endZone = endZone;
        }
    }

    /** A series stores its length and a single event its end, and either may lack its zones. */
    static Span span(Row row) {
        boolean allDay = row.number(Events.ALL_DAY) != 0;
        long start = row.number(Events.DTSTART);
        long end = row.number(Events.DTEND, start);
        if (!row.string(Events.DURATION).isEmpty()) {
            try {
                end = start + seconds(row.string(Events.DURATION)) * 1000L;
            } catch (IllegalArgumentException e) {
                end = Math.max(start, end);
            }
        }
        String zone = allDay ? "UTC" : zoneName(row.string(Events.EVENT_TIMEZONE));
        String endZone = row.string(Events.EVENT_END_TIMEZONE);
        endZone = allDay || endZone.isEmpty() ? "" : zoneName(endZone);
        return new Span(allDay, start, Math.max(start, end), zone, endZone.equals(zone) ? "" : endZone);
    }

    /** Android takes a zone it doesn't know for UTC, and so must everything that is made from its rows. */
    private static String zoneName(String zone) {
        ZoneId known = TimeZones.named(zone);
        String name = known == null ? "UTC" : known.getId();
        return name.equals("Z") || name.equals("GMT") || name.equals("UCT") || name.equals("Zulu")
                || name.equals("Etc/UTC") || name.equals("Etc/GMT") || name.equals("Etc/UCT") ? "UTC" : name;
    }

    static Moment startOf(Row row) {
        Span span = span(row);
        ZoneId zone = span.allDay || span.zone.equals("UTC") ? ZoneOffset.UTC : ZoneId.of(span.zone);
        return new Moment(span.allDay, TimeZones.local(span.start, zone), zone);
    }

    static boolean repeats(Row row) {
        TreeSet<Long> dates = usable(row, Events.RDATE);
        dates.remove(first(row.number(Events.DTSTART), span(row).zone));
        return !row.string(Events.RRULE).isEmpty() || !dates.isEmpty();
    }

    /** A row's repeat rules the way they go into the server's text. */
    static List<String> rulesOf(Row row, String column) {
        List<String> out = new ArrayList<>();
        Moment start = startOf(row);
        for (String value : row.string(column).split("\n")) {
            String rule = "";
            try {
                rule = value.trim().isEmpty() ? "" : rule(value, start);
            } catch (RuntimeException ignored) {
                // A date that isn't one. Android ignores such a rule, too.
            }
            if (!rule.isEmpty()) {
                out.add(rule);
            }
        }
        return out;
    }

    /**
     * The times in one of a row's date lists, as far as they mean something: nothing is left out of
     * an event that doesn't repeat, and an all-day series has days and no times. Android passes over
     * the rest, too, which stays behind when an app turns one into the other.
     */
    static TreeSet<Long> times(Row row, String column) {
        return repeats(row) ? usable(row, column) : new TreeSet<Long>();
    }

    private static TreeSet<Long> usable(Row row, String column) {
        TreeSet<Long> out = new TreeSet<>();
        Span span = span(row);
        for (Long time : times(row.string(column))) {
            if (!span.allDay) {
                out.add(first(time, span.zone));
            } else if (time % 86_400_000L == 0) {
                out.add(time);
            }
        }
        return out;
    }

    /** The times in one of Android's date lists, which may name a zone in front. */
    static TreeSet<Long> times(String list) {
        TreeSet<Long> out = new TreeSet<>();
        int semicolon = list.indexOf(';');
        ZoneId named = semicolon < 0 ? null : TimeZones.named(list.substring(0, semicolon));
        ZoneId zone = named == null ? ZoneOffset.UTC : named;
        for (String value : list.substring(semicolon + 1).split("[,\n]")) {
            String text = value.trim();
            try {
                if (text.length() == 15 && !zone.equals(ZoneOffset.UTC)) {
                    out.add(TimeZones.millis(TimeZones.local(occurrenceMillis(text), ZoneOffset.UTC), zone));
                } else if (text.length() >= 8) {
                    out.add(occurrenceMillis(text));
                }
            } catch (RuntimeException ignored) {
                // Not a date. Android doesn't use it, either.
            }
        }
        return out;
    }

    /** The guests that can be written down, each once: those with an email address. */
    static List<Guest> guestsOf(Row row) {
        List<Guest> out = new ArrayList<>();
        for (Guest guest : row.guests) {
            String email = CalendarAddress.email(guest.email);
            if (!email.isEmpty() && find(out, email) == null) {
                out.add(new Guest(email, ContentLines.clean(guest.name).replace('\n', ' '), guest.relationship,
                        guest.type == Attendees.TYPE_OPTIONAL || guest.type == Attendees.TYPE_RESOURCE ? guest.type
                                : Attendees.TYPE_REQUIRED,
                        guest.status == Attendees.ATTENDEE_STATUS_ACCEPTED
                                || guest.status == Attendees.ATTENDEE_STATUS_DECLINED
                                || guest.status == Attendees.ATTENDEE_STATUS_TENTATIVE ? guest.status
                                : Attendees.ATTENDEE_STATUS_INVITED));
            }
        }
        return out;
    }

    /** The reminders that can be written down, each once: not the ones left to the calendar app's settings. */
    static List<Reminder> remindersOf(Row row) {
        List<Reminder> out = new ArrayList<>();
        for (Reminder reminder : row.reminders) {
            Reminder plain = new Reminder(reminder.minutes, reminder.method == Reminders.METHOD_EMAIL
                    ? Reminders.METHOD_EMAIL : Reminders.METHOD_ALERT);
            if (plain.minutes >= 0 && !contains(out, plain)) {
                out.add(plain);
            }
        }
        return out;
    }

    boolean isOwner(String email) {
        return email.trim().equalsIgnoreCase(owner.trim());
    }

    /** "" when the calendar's owner organises the event, else who does. */
    String organizer(Row row) {
        String organizer = row.string(Events.ORGANIZER).trim().toLowerCase(Locale.US);
        return isOwner(organizer) ? "" : organizer;
    }

    /** What a row says about one detail, in a form that doesn't depend on how Android stores it. */
    String content(Row row, String group) {
        if (group.equals(TITLE)) {
            return ContentLines.clean(row.string(Events.TITLE));
        } else if (group.equals(PLACE)) {
            return ContentLines.clean(row.string(Events.EVENT_LOCATION));
        } else if (group.equals(NOTES)) {
            return ContentLines.clean(row.string(Events.DESCRIPTION));
        } else if (group.equals(TIME)) {
            Span span = span(row);
            return first(span.start, span.zone) + "|" + first(span.end, span.endZone.isEmpty() ? span.zone
                    : span.endZone) + "|" + span.allDay + "|" + span.zone + "|" + span.endZone;
        } else if (group.equals(REPEATS)) {
            return ruleContent(row);
        } else if (group.equals(SKIPS)) {
            // The start takes place anyhow. Only Android's list has it, as long as there is no rule.
            return dates(row, first(row.number(Events.DTSTART), span(row).zone));
        } else if (group.equals(STATUS)) {
            return Long.toString(row.number(Events.STATUS, Events.STATUS_CONFIRMED));
        } else if (group.equals(BUSY)) {
            return row.number(Events.AVAILABILITY) == Events.AVAILABILITY_FREE ? "free" : "busy";
        } else if (group.equals(PRIVACY)) {
            return Long.toString(row.number(Events.ACCESS_LEVEL));
        } else if (group.equals(COLOR)) {
            return row.string(Events.EVENT_COLOR);
        } else if (group.equals(REMINDERS)) {
            TreeSet<String> out = new TreeSet<>();
            for (Reminder reminder : remindersOf(row)) {
                out.add(reminder.toString());
            }
            return out.toString();
        }
        TreeSet<String> out = new TreeSet<>();
        for (Guest guest : guestsOf(row)) {
            if (group.equals(GUESTS)) {
                out.add(guest.email + '\u0001' + guest.name + '\u0001' + guest.type);
            } else if (isOwner(guest.email) == group.equals(REPLY)) {
                out.add(guest.email + '\u0001' + guest.status);
            }
        }
        return (group.equals(GUESTS) ? organizer(row) : "") + out;
    }

    private static String ruleContent(Row row) {
        return ruleContent(rulesOf(row, Events.RRULE)) + "|" + ruleContent(rulesOf(row, Events.EXRULE));
    }

    /** Rules that mean the same give the same, whatever order their parts are in. */
    private static String ruleContent(List<String> rules) {
        TreeSet<String> out = new TreeSet<>();
        for (String rule : rules) {
            Map<String, String> parts = new TreeMap<>();
            for (String part : rule.split(";")) {
                int equals = part.indexOf('=');
                List<String> values = Arrays.asList(part.substring(equals + 1).replace("+", "").split(","));
                Collections.sort(values);
                parts.put(part.substring(0, equals), values.toString());
            }
            if ("[1]".equals(parts.get("INTERVAL"))) {
                parts.remove("INTERVAL");
            }
            boolean weeksCount = parts.containsKey("BYWEEKNO")
                    || "[WEEKLY]".equals(parts.get("FREQ")) && parts.containsKey("INTERVAL");
            if (!weeksCount) {
                // The first day of the week only matters to somebody who counts weeks.
                parts.remove("WKST");
            }
            out.add(parts.toString());
        }
        return out.toString();
    }

    // ------------------------------------------------------------
    //  Comparing
    // ------------------------------------------------------------

    static String group(String detail) {
        int at = detail.indexOf('@');
        return at < 0 ? detail : detail.substring(0, at);
    }

    /** Which occurrence a detail belongs to, "" for the event or series itself. */
    static String occurrence(String detail) {
        int at = detail.indexOf('@');
        return at < 0 ? "" : detail.substring(at + 1);
    }

    private static String detail(String group, String occurrence) {
        return occurrence.isEmpty() ? group : group + "@" + occurrence;
    }

    /** The groups among {@code details} that belong to one occurrence. */
    static Set<String> groups(Set<String> details, String occurrence) {
        Set<String> out = new LinkedHashSet<>();
        for (String detail : details) {
            if (occurrence(detail).equals(occurrence)) {
                out.add(group(detail));
            }
        }
        return out;
    }

    static Set<String> occurrences(Set<String> details) {
        Set<String> out = new TreeSet<>();
        for (String detail : details) {
            if (!occurrence(detail).isEmpty()) {
                out.add(occurrence(detail));
            }
        }
        return out;
    }

    @Override
    public Fingerprint fingerprint(Unit unit) {
        Map<String, Row> rows = new TreeMap<>();
        for (Row row : unit.rows) {
            rows.put(row.occurrence, row);
        }
        Fingerprint out = new Fingerprint(VERSION);
        for (Row row : rows.values()) {
            if (row.cancelled()) {
                out.put(detail(SKIP, row.occurrence), "");
                continue;
            }
            for (String group : GROUPS) {
                out.put(detail(group, row.occurrence), content(row, group));
            }
            if (row.occurrence.isEmpty()) {
                for (String group : SERIES_GROUPS) {
                    out.put(group, content(row, group));
                }
            }
        }
        return out;
    }

    /** What an occurrence looks like as long as nobody has given it details of its own. */
    static Row usual(Row series, String occurrence) {
        Row row = new Row(occurrence);
        row.values.putAll(series.values);
        Span span = span(series);
        long start = occurrenceMillis(occurrence);
        for (String column : new String[]{Events.DURATION, Events.RRULE, Events.RDATE, Events.EXRULE, Events.EXDATE}) {
            row.values.put(column, null);
        }
        row.values.put(Events.DTSTART, start);
        row.values.put(Events.DTEND, start + (span.end - span.start));
        row.reminders.addAll(series.reminders);
        row.guests.addAll(series.guests);
        return row;
    }

    @Override
    public Set<String> changes(Fingerprint before, Unit now) {
        Fingerprint after = fingerprint(now);
        if (!before.comparable(after)) {
            return null;
        }
        Set<String> out = new LinkedHashSet<>();
        Set<String> all = new LinkedHashSet<>(before.groups());
        all.addAll(after.groups());
        Row series = now.row("");
        boolean moved = !before.part(TIME).equals(after.part(TIME));
        for (String detail : all) {
            // What isn't known from before doesn't count as changed.
            if (occurrence(detail).isEmpty() && (before.has(detail) || !before.has(TITLE))
                    && !before.part(detail).equals(after.part(detail))
                    && !(moved && (before.part(detail).equals(otherwise(series, detail))
                    || detail.equals(SKIPS) && leftBehind(series, before.part(SKIPS))))) {
                out.add(detail);
            }
        }
        for (String occurrence : occurrences(all)) {
            String skip = detail(SKIP, occurrence);
            if (before.has(skip) != after.has(skip)) {
                out.add(skip);
            }
            boolean had = before.has(detail(TITLE, occurrence));
            Row row = now.row(occurrence);
            if (row == null || row.cancelled()) {
                if (had && row == null) {
                    out.add(detail(OWN, occurrence));
                }
                continue;
            }
            // An occurrence that is new here began as a copy of its series; only where it
            // differs from that has somebody changed it.
            Row usual = had || series == null ? null : usual(series, occurrence);
            for (String group : GROUPS) {
                String detail = detail(group, occurrence);
                if (had ? before.has(detail) && !before.part(detail).equals(after.part(detail))
                        : usual == null || !content(usual, group).equals(content(row, group))) {
                    out.add(detail);
                }
            }
        }
        return out;
    }

    /**
     * The rules or dates of a series as they would read if it hadn't just become an all-day one, or
     * stopped being one. They mean something else then, without anybody having changed them.
     */
    private String otherwise(Row series, String group) {
        if (series == null || !Arrays.asList(SERIES_GROUPS).contains(group)) {
            return null;
        }
        Row other = new Row("");
        other.values.putAll(series.values);
        other.values.put(Events.ALL_DAY, series.number(Events.ALL_DAY) == 0 ? 1L : 0L);
        return Fingerprint.hash(content(other, group));
    }

    /**
     * Whether the dates of a series are the same as before but for its old start. Android has that among
     * them as long as there is no rule, and it stays there when an app moves the start.
     */
    private static boolean leftBehind(Row series, String before) {
        for (Long date : series == null || !series.string(Events.RRULE).isEmpty() ? new TreeSet<Long>()
                : times(series, Events.RDATE)) {
            if (Fingerprint.hash(dates(series, date)).equals(before)) {
                return true;
            }
        }
        return false;
    }

    /** The dates a series leaves out and those it has in addition, except for its start. */
    private static String dates(Row series, long start) {
        TreeSet<Long> extra = times(series, Events.RDATE);
        extra.remove(start);
        return times(series, Events.EXDATE) + "|" + extra;
    }

    /** Whether an event leaves this occurrence out, in either of the two ways there are. */
    static boolean skipped(Unit unit, String occurrence) {
        Row row = unit.row(occurrence);
        Row series = unit.row("");
        return row != null ? row.cancelled()
                : series == null || times(series, Events.EXDATE).contains(occurrenceMillis(occurrence));
    }

    @Override
    public Set<String> unsaved(Set<String> details, Unit phone, Unit server) {
        Set<String> out = new LinkedHashSet<>();
        for (String detail : details) {
            String group = group(detail);
            String occurrence = occurrence(detail);
            Row mine = phone.row(occurrence);
            if (mine == null || group.equals(COLOR) || group.equals(ANSWERS) || group.equals(OWN)) {
                // Colours and other people's answers aren't the phone's to change, and an
                // occurrence that is merely missing here wasn't deleted by anybody.
                continue;
            }
            if (server == null) {
                out.add(detail);
                continue;
            }
            boolean skipped = !occurrence.isEmpty() && skipped(server, occurrence);
            if (group.equals(SKIP)) {
                if (skipped != mine.cancelled()) {
                    out.add(detail);
                }
                continue;
            }
            Row theirs = server.row(occurrence);
            if (theirs == null && !occurrence.isEmpty() && server.row("") != null) {
                theirs = usual(server.row(""), occurrence);
            }
            if (skipped || theirs == null || !content(theirs, group).equals(content(mine, group))) {
                out.add(detail);
            }
        }
        return out;
    }

    @Override
    public Set<String> answered(Set<String> details, Set<String> edits) {
        Set<String> out = new LinkedHashSet<>();
        Set<String> touched = occurrences(edits);
        for (String detail : details) {
            String occurrence = occurrence(detail);
            // Whoever edits an occurrence wants it to take place, and whoever cancels it needs no title.
            if (edits.contains(detail) || touched.contains(occurrence)
                    && (group(detail).equals(SKIP) || edits.contains(detail(SKIP, occurrence)))) {
                out.add(detail);
            }
        }
        return out;
    }

    @Override
    public Set<String> clashes(Set<String> details, Set<String> theirs, Unit phone, Unit server) {
        Set<String> out = new LinkedHashSet<>();
        Set<String> touchedThere = occurrences(theirs);
        Set<String> editedThere = new TreeSet<>();
        for (String occurrence : touchedThere) {
            if (!groups(theirs, occurrence).equals(Collections.singleton(SKIP))) {
                editedThere.add(occurrence);
            }
        }
        // A time and how it repeats only make sense together.
        boolean movedThere = theirs.contains(TIME) || theirs.contains(REPEATS);
        boolean movedHere = details.contains(TIME) || details.contains(REPEATS);
        boolean dropsTheirs = details.contains(REPEATS) && !editedThere.isEmpty();
        boolean moveClashes = movedHere && (movedThere || dropsTheirs);
        // Dates to leave out mean nothing to an event that happens only once from now on.
        Row series = phone.row("");
        boolean once = details.contains(REPEATS) && series != null && !repeats(series);
        Row ownRow = server.row("");
        for (String detail : details) {
            String group = group(detail);
            String occurrence = occurrence(detail);
            boolean clash;
            if (!occurrence.isEmpty()) {
                // The occurrence a change was meant for may not exist any more.
                clash = movedThere || moveClashes || theirs.contains(detail)
                        || theirs.contains(detail(SKIP, occurrence)) || theirs.contains(detail(OWN, occurrence))
                        || group.equals(SKIP) && touchedThere.contains(occurrence)
                        || !group.equals(SKIP) && skipped(server, occurrence)
                        && !details.contains(detail(SKIP, occurrence))
                        && !broughtBack(occurrence, details, theirs, phone, server);
            } else if (group.equals(TIME) || group.equals(REPEATS)) {
                clash = moveClashes;
            } else if (group.equals(SKIPS)) {
                clash = moveClashes || !once && (movedThere || theirs.contains(SKIPS));
            } else if (group.equals(REPLY)) {
                clash = theirs.contains(REPLY) || !details.contains(GUESTS)
                        && (ownRow == null || content(ownRow, REPLY).equals("[]"));
            } else {
                clash = theirs.contains(group);
            }
            if (clash) {
                out.add(detail);
            }
        }
        return out;
    }

    /**
     * Whether the user took an occurrence off the list of those the series leaves out, and nobody else
     * touched that list.
     */
    private static boolean broughtBack(String occurrence, Set<String> details, Set<String> theirs, Unit phone,
                                       Unit server) {
        Row series = phone.row("");
        return details.contains(SKIPS) && !theirs.contains(SKIPS) && server.row(occurrence) == null && series != null
                && !times(series, Events.EXDATE).contains(occurrenceMillis(occurrence));
    }

    // ------------------------------------------------------------
    //  Taking over details from another copy
    // ------------------------------------------------------------

    /**
     * Which occurrence of the phone's series is meant when another copy of the event names one. They
     * go by their times, so they are called something else once the series has been moved.
     */
    private static final class Names {
        private final Unit other;
        private final Unit phone;
        /** How far the phone's series is from the one in the other copy, or null. */
        private final Shift shift;
        /** The other way round. */
        private final Shift back;
        /** What the series itself is to take over. */
        final Set<String> general;
        /** More than 0 when the occurrences seem to have kept their names when the series was moved, less when not. */
        private final int still;

        Names(Unit other, Unit phone, Set<String> details) {
            this.other = other;
            this.phone = phone;
            Row before = other.row("");
            Row series = phone.row("");
            Moment from = before == null || series == null ? null : startOf(before);
            Moment to = from == null ? null : startOf(series);
            boolean same = from == null || from.date == to.date && from.zoneId().equals(to.zoneId())
                    && from.local.equals(to.local);
            shift = same ? null : new Shift(from, to);
            back = same ? null : new Shift(to, from);
            general = groups(details, "");
            if (general.contains(REPEATS) && otherDay() && !ruleContent(series()).equals(ruleContent(series))) {
                // "Every Tuesday" doesn't go with a series that begins on a Wednesday by now.
                general.add(TIME);
            }
            int kept = 0;
            Set<String> here = shift == null ? Collections.<String>emptySet() : mentioned(phone);
            for (String occurrence : shift == null ? here : mentioned(other)) {
                kept += (here.contains(occurrence) ? 1 : 0) - (here.contains(moved(occurrence)) ? 1 : 0);
            }
            still = kept;
        }

        private String moved(String occurrence) {
            return occurrenceKey(shift.of(occurrenceMillis(occurrence)));
        }

        /** Whether the phone's series is to go back to where it is in the other copy. */
        boolean returns() {
            return general.contains(TIME);
        }

        /** What the phone calls it. */
        String here(String occurrence) {
            if (shift == null || occurrence.isEmpty() || mine(occurrence)) {
                return occurrence;
            }
            String moved = moved(occurrence);
            boolean known = mentions(phone, occurrence);
            if (known != mentions(phone, moved)) {
                return known ? occurrence : moved;
            }
            if (known && still != 0) {
                // Every day was moved by some days, so that both could be meant. The others tell.
                return still > 0 ? occurrence : moved;
            }
            // The phone has nothing special to say about either of them, or about both. An app leaves the
            // occurrences alone when it moves their series, so a name may be older than the series' start.
            return occurs(other.row(""), occurrence) ? moved : occurrence;
        }

        /**
         * Whether a name can only be one of the phone's: one of the series takes all day and the other one
         * doesn't, and the name is of the phone's kind. The changes in History go by the names on both sides.
         */
        private boolean mine(String occurrence) {
            return shift.from.date != shift.to.date && occurrence.length() < 15 == shift.to.date;
        }

        /** What the other copy calls it. */
        String there(String occurrence) {
            return shift == null || mentions(other, occurrence) || !here(occurrence).equals(occurrence) ? occurrence
                    : occurrenceKey(back.of(occurrenceMillis(occurrence)));
        }

        /** The time the series has for it, when the phone has taken over what it is to take over. */
        String usual(String occurrence) {
            return returns() ? there(occurrence) : here(occurrence);
        }

        /** What it is called then: a row that is there keeps its name. */
        String name(String occurrence) {
            String here = here(occurrence);
            return occurrence.isEmpty() || phone.row(here) != null ? here : usual(occurrence);
        }

        /**
         * Whether the phone has no place for an occurrence any more: the series ends before it, or takes
         * place on other days by now.
         *
         * @param series the phone's once it has taken over what it is to take over
         */
        boolean gone(String occurrence, Row series) {
            return phone.row(here(occurrence)) == null && (series == null || !occurs(series, usual(occurrence)));
        }

        /**
         * Whether the phone leaves an occurrence out, or will do so again: the dates a series leaves out
         * mean nothing while it is an all-day one, if it wasn't before.
         *
         * @param series as for {@link #gone}
         */
        boolean skipped(String occurrence, Row series) {
            String here = here(occurrence);
            long time = occurrenceMillis(usual(occurrence));
            return EventMapper.skipped(phone, here) || series != null && phone.row(here) == null
                    && times(series, Events.EXDATE).contains(time)
                    && !times(phone.row(""), Events.EXDATE).contains(time);
        }

        /** Whether the dates the other copy leaves out mean nothing here, because the event takes place only once. */
        boolean once(Row series) {
            Row before = other.row("");
            return series != null && before != null && repeats(before) && !repeats(series);
        }

        /** Whether the series would begin on another day. */
        boolean otherDay() {
            return shift != null && !shift.from.local.toLocalDate().equals(shift.to.local.toLocalDate());
        }

        /** The series of the other copy the way it would read if it began when the phone's does. */
        Row series() {
            Row before = plainly(other);
            if (shift == null || returns()) {
                return before;
            }
            Row out = copy(before, "");
            move(out, shift);
            for (String column : new String[]{Events.RRULE, Events.EXRULE}) {
                List<String> rules = new ArrayList<>();
                for (String rule : rulesOf(before, column)) {
                    rules.add(moved(rule, shift));
                }
                out.values.put(column, rules.isEmpty() ? null : ContentLines.join(rules, '\n'));
            }
            for (String column : new String[]{Events.DTSTART, Events.ALL_DAY, Events.EVENT_TIMEZONE}) {
                out.values.put(column, phone.row("").values.get(column));
            }
            return out;
        }

        /**
         * Brings the dates a series of the phone's leaves out to where the series goes back to. A
         * calendar app doesn't take them along when it moves a series; they are only put right once
         * the server's version is here. Until then, they are still where they have to be.
         */
        void moveBack(Row series) {
            Row before = other.row("");
            for (String column : new String[]{Events.EXDATE, Events.RDATE}) {
                Set<Long> dates = times(series, column);
                for (Long date : times(before, column)) {
                    boolean still = dates.contains(date);
                    if (still != dates.contains(shift.of(date).millis())) {
                        if (!still) {
                            move(series, back);
                        }
                        return;
                    }
                }
            }
            for (Long date : times(series, Events.EXDATE)) {
                String name = occurrenceKey(date, back.from.date);
                if (occurs(before, name) && !occurs(phone.row(""), name)) {
                    return;
                }
            }
            move(series, back);
        }

        private static void move(Row series, Shift shift) {
            for (String column : new String[]{Events.EXDATE, Events.RDATE}) {
                TreeSet<Long> dates = new TreeSet<>();
                for (Long date : times(series, column)) {
                    dates.add(shift.of(date).millis());
                }
                series.values.put(column, dates.isEmpty() ? null : utcList(dates));
            }
        }

        private static String moved(String rule, Shift shift) {
            List<String> parts = new ArrayList<>();
            for (String part : rule.split(";")) {
                if (part.startsWith("UNTIL=")) {
                    Moment until = shift.of(occurrenceMillis(part.substring(6)));
                    part = "UNTIL=" + (until.date ? day(until.local.toLocalDate()) : utc(until.millis()));
                }
                parts.add(part);
            }
            return ContentLines.join(parts, ';');
        }
    }

    /**
     * The series of a copy without the dates it leaves out in vain: some programs list an occurrence
     * there and give it details of its own as well, and then it takes place.
     */
    private static Row plainly(Unit unit) {
        Row series = unit.row("");
        TreeSet<Long> dates = series == null ? new TreeSet<Long>() : times(series, Events.EXDATE);
        int all = dates.size();
        for (Row row : unit.rows) {
            if (!row.occurrence.isEmpty() && !row.cancelled()) {
                dates.remove(occurrenceMillis(row.occurrence));
            }
        }
        if (dates.size() == all) {
            return series;
        }
        Row out = copy(series, "");
        out.values.put(Events.EXDATE, dates.isEmpty() ? null : utcList(dates));
        return out;
    }

    /** The occurrences a copy says something special about. */
    private static Set<String> mentioned(Unit unit) {
        Set<String> out = new HashSet<>();
        for (Row row : unit.rows) {
            if (!row.occurrence.isEmpty()) {
                out.add(row.occurrence);
            }
        }
        Row series = unit.row("");
        for (Long time : series == null ? Collections.<Long>emptySet() : times(series, Events.EXDATE)) {
            out.add(occurrenceKey(time, startOf(series).date));
        }
        return out;
    }

    /** Whether a copy says anything special about an occurrence. */
    private static boolean mentions(Unit unit, String occurrence) {
        return unit.row(occurrence) != null || unit.row("") != null && skipped(unit, occurrence);
    }

    @Override
    public Set<String> named(Set<String> details, Unit other, Unit phone) {
        Names names = new Names(other, phone, details);
        Set<String> out = new LinkedHashSet<>();
        for (String detail : details) {
            out.add(detail(group(detail), names.name(occurrence(detail))));
        }
        return out;
    }

    @Override
    public Set<String> differing(Set<String> details, Unit other, Unit phone) {
        Names names = new Names(other, phone, details);
        Row series = phone.row("");
        Row next = series(names);
        Set<String> all = new LinkedHashSet<>(names.general);
        all.addAll(details);
        Set<String> out = new LinkedHashSet<>();
        for (String detail : all) {
            String group = group(detail);
            if (group.equals(COLOR) || group.equals(ANSWERS) || group.equals(OWN)) {
                // None of them is the phone's to change.
                continue;
            }
            String occurrence = occurrence(detail);
            if (occurrence.isEmpty()) {
                if (series != null && other.row("") != null && !(group.equals(SKIPS) && names.once(next))
                        && !content(names.series(), group).equals(content(plainly(phone), group))) {
                    out.add(detail);
                }
                continue;
            }
            String here = names.here(occurrence);
            String there = names.there(occurrence);
            Row then = other.row(there);
            Row now = phone.row(here);
            if (then == null && (other.row("") == null || series == null) || names.gone(occurrence, next)) {
                // One of them only has some occurrences of the series, and this isn't one of those.
                continue;
            }
            boolean skippedThen = skipped(other, there);
            boolean skippedNow = names.skipped(occurrence, next);
            if (skippedThen || skippedNow) {
                // Details of its own are reason enough for an occurrence to take place again.
                if (skippedThen != skippedNow && (skippedThen || group.equals(SKIP) || then != null)) {
                    out.add(detail);
                }
            } else if (!group.equals(SKIP) && (then != null || now != null)) {
                // Where one of them has nothing special, the occurrence is like all the others: the way
                // these are then, in case the series is to be changed as well.
                Row usual = then != null && now != null ? null : usual(next, names.usual(occurrence));
                if (!content(then != null ? then : usual, group).equals(content(now != null ? now : usual, group))) {
                    out.add(detail);
                }
            }
        }
        return out;
    }

    @Override
    public Unit combine(Unit phone, Unit other, Set<String> details) {
        Unit out = new Unit();
        out.detached = phone.detached;
        for (Row row : phone.rows) {
            out.rows.add(copy(row, row.occurrence));
        }
        Names names = new Names(other, phone, details);
        Row before = other.row("");
        Row series = series(names);
        Row next = series == null ? null : copy(series, "");
        if (series != null) {
            out.rows.set(out.rows.indexOf(out.row("")), series);
        }
        if (series != null && before != null && details.contains(SKIPS)) {
            // What was left out then is so again, whatever details it has been given since.
            for (Long time : times(plainly(other), Events.EXDATE)) {
                Row mine = out.row(names.here(occurrenceKey(time, startOf(before).date)));
                if (mine != null) {
                    mine.values.put(Events.STATUS, (long) Events.STATUS_CANCELED);
                }
            }
        }
        // Whether the dates the series leaves out are still those from before it went back.
        boolean late = names.returns() && names.shift != null && !details.contains(SKIPS);
        for (String occurrence : occurrences(details)) {
            Set<String> groups = groups(details, occurrence);
            groups.removeAll(Arrays.asList(OWN, COLOR, ANSWERS));
            String there = names.there(occurrence);
            Row theirs = other.row(there);
            if (groups.isEmpty() || theirs == null && (before == null || series == null)) {
                continue;
            }
            String name = names.name(occurrence);
            String usual = names.usual(occurrence);
            Row mine = out.row(name);
            if (series != null && names.gone(occurrence, series)) {
                continue;
            }
            boolean skipped = names.skipped(occurrence, next);
            if (skipped(other, there)) {
                if (!skipped) {
                    out.rows.remove(mine);
                    Row gone = theirs != null ? copy(theirs, name) : plain(series, name, usual);
                    gone.values.put(Events.STATUS, (long) Events.STATUS_CANCELED);
                    out.rows.add(gone);
                }
            } else if (!skipped) {
                if (mine == null && theirs != null) {
                    mine = series == null ? copy(theirs, name) : plain(series, name, usual);
                    out.rows.add(mine);
                }
                if (mine != null) {
                    take(mine, theirs != null ? theirs : plain(series, name, usual), groups);
                }
            } else if (groups.contains(SKIP) || theirs != null) {
                // It takes place again. Whoever wants details for it wants that, too.
                out.rows.remove(mine);
                if (series != null) {
                    if (late) {
                        names.moveBack(series);
                        late = false;
                    }
                    include(series, usual);
                }
                if (theirs != null || mine != null) {
                    Row row = series == null ? copy(theirs, name) : plain(series, name, usual);
                    if (theirs != null) {
                        take(row, theirs, groups.contains(SKIP) ? special(theirs, before) : groups);
                    }
                    out.rows.add(row);
                }
            }
        }
        return out;
    }

    @Override
    public Set<String> undoing(Set<String> details, Unit before, Unit phone) {
        Set<String> out = new LinkedHashSet<>(details);
        if (details.contains(REPEATS)) {
            // When a series was made to end earlier, what was special about the occurrences after that
            // went with them, and comes back with them.
            Names names = new Names(before, phone, details);
            Row next = series(names);
            for (Row row : before.rows) {
                if (!row.occurrence.isEmpty() && phone.row(names.here(row.occurrence)) == null
                        && !names.skipped(row.occurrence, next)) {
                    for (String group : row.cancelled() ? new String[]{SKIP} : GROUPS) {
                        out.add(detail(group, row.occurrence));
                    }
                }
            }
        }
        return out;
    }

    @Override
    public Set<String> missing(Set<String> details, Unit other, Unit phone) {
        Names names = new Names(other, phone, details);
        Row next = series(names);
        Set<String> out = new LinkedHashSet<>();
        for (String detail : details) {
            if (detail.equals(SKIPS) ? names.once(next) && !times(other.row(""), Events.EXDATE).isEmpty()
                    : !occurrence(detail).isEmpty() && names.gone(occurrence(detail), next)) {
                out.add(detail);
            }
        }
        return out;
    }

    /** The phone's series once it has taken over what it is to take over, or null. */
    private Row series(Names names) {
        Row series = names.phone.row("");
        if (series != null) {
            series = copy(series, "");
            if (names.other.row("") != null) {
                take(series, names.series(), names.general);
            }
        }
        return series;
    }

    /** A row for an occurrence that has nothing special about it yet. */
    private static Row plain(Row series, String name, String instance) {
        Row row = copy(usual(series, instance), name);
        row.values.put(Events.ORIGINAL_INSTANCE_TIME, occurrenceMillis(name));
        row.values.put(Events.ORIGINAL_ALL_DAY, name.length() < 15 ? 1L : 0L);
        return row;
    }

    /** The details in which an occurrence isn't like the others. */
    private Set<String> special(Row row, Row series) {
        Set<String> out = new LinkedHashSet<>(Arrays.asList(GROUPS));
        if (series != null) {
            Row usual = usual(series, row.occurrence);
            for (String group : GROUPS) {
                if (content(usual, group).equals(content(row, group))) {
                    out.remove(group);
                }
            }
        }
        return out;
    }

    private static Row copy(Row row, String name) {
        Row out = new Row(name);
        out.values.putAll(row.values);
        out.reminders.addAll(row.reminders);
        out.guests.addAll(row.guests);
        if (!name.equals(row.occurrence)) {
            out.values.put(Events.ORIGINAL_INSTANCE_TIME, occurrenceMillis(name));
            out.values.put(Events.ORIGINAL_ALL_DAY, name.length() < 15 ? 1L : 0L);
        }
        return out;
    }

    /** Takes an occurrence off the list of those that are left out. */
    private static void include(Row series, String occurrence) {
        if (!series.string(Events.EXDATE).isEmpty()) {
            TreeSet<Long> dates = times(series.string(Events.EXDATE));
            dates.remove(occurrenceMillis(occurrence));
            series.values.put(Events.EXDATE, dates.isEmpty() ? null : utcList(dates));
        }
    }

    private void take(Row to, Row from, Set<String> groups) {
        Span span = span(groups.contains(TIME) ? from : to);
        for (String group : groups) {
            String[] columns = group.equals(TITLE) ? new String[]{Events.TITLE}
                    : group.equals(PLACE) ? new String[]{Events.EVENT_LOCATION}
                    : group.equals(NOTES) ? new String[]{Events.DESCRIPTION}
                    : group.equals(TIME) ? new String[]{Events.DTSTART, Events.ALL_DAY, Events.EVENT_TIMEZONE,
                            Events.EVENT_END_TIMEZONE}
                    : group.equals(REPEATS) ? new String[]{Events.RRULE, Events.EXRULE}
                    : group.equals(SKIPS) ? new String[]{Events.EXDATE, Events.RDATE}
                    : group.equals(STATUS) ? new String[]{Events.STATUS}
                    : group.equals(BUSY) ? new String[]{Events.AVAILABILITY}
                    : group.equals(PRIVACY) ? new String[]{Events.ACCESS_LEVEL}
                    : group.equals(COLOR) ? new String[]{Events.EVENT_COLOR}
                    : group.equals(GUESTS) ? new String[]{Events.ORGANIZER} : new String[0];
            for (String column : columns) {
                to.values.put(column, from.values.get(column));
            }
            if (group.equals(REMINDERS)) {
                to.reminders.clear();
                to.reminders.addAll(from.reminders);
            } else if (group.equals(GUESTS)) {
                takeGuests(to, from);
            } else if (group.equals(REPLY)) {
                takeReply(to, from);
            }
        }
        if (to.occurrence.isEmpty() && groups.contains(SKIPS) && !repeats(from)) {
            // An event that takes place once leaves nothing out, whatever Android's lists still say.
            to.values.put(Events.EXDATE, null);
            to.values.put(Events.RDATE, null);
        }
        if (groups.contains(TIME) || groups.contains(REPEATS) || groups.contains(SKIPS)) {
            // A series stores its length, anything else its end.
            boolean repeats = to.occurrence.isEmpty() && repeats(to);
            long length = span.end - span.start;
            to.values.put(Events.DTEND, repeats ? null : to.number(Events.DTSTART) + length);
            to.values.put(Events.DURATION, !repeats ? null : span.allDay ? "P" + length / 86_400_000L + "D"
                    : "P" + length / 1000L + "S");
        }
    }

    /** Who is invited comes from the other copy, what they answered stays the way it is. */
    private void takeGuests(Row to, Row from) {
        List<Guest> before = new ArrayList<>(to.guests);
        to.guests.clear();
        for (Guest guest : from.guests) {
            Guest known = find(before, guest.email);
            to.guests.add(known == null ? guest
                    : new Guest(guest.email, guest.name, guest.relationship, guest.type, known.status));
        }
    }

    private void takeReply(Row to, Row from) {
        for (int i = 0; i < to.guests.size(); i++) {
            Guest guest = to.guests.get(i);
            Guest other = isOwner(guest.email) ? find(from.guests, guest.email) : null;
            if (other != null) {
                to.guests.set(i, new Guest(guest.email, guest.name, guest.relationship, guest.type, other.status));
            }
        }
    }

    @Override
    public boolean staysHere(String detail) {
        // Reminders are nobody else's business: they can be set for an event one may only look at.
        return group(detail).equals(REMINDERS);
    }

    @Override
    public Set<String> own(Fingerprint synced, Unit shown, Unit server) {
        Names names = new Names(shown, server, Collections.<String>emptySet());
        Set<String> changed = changes(synced, shown);
        if (changed == null || shown.row("") != null && !synced.has(REMINDERS)) {
            // A deletion was taken back, which had cost the series its reminders. An occurrence that still
            // has them only looks like a special one.
            changed = Collections.emptySet();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String detail : changed) {
            String occurrence = names.here(occurrence(detail));
            Row row = server.row(occurrence);
            Row series = server.row("");
            // A reminder doesn't bring back what was cancelled.
            if (staysHere(detail) && (row != null ? !row.cancelled() : series != null
                    && !occurrence.isEmpty() && occurs(series, occurrence) && !skipped(server, occurrence))) {
                out.add(detail);
            }
        }
        return out;
    }

    @Override
    public boolean minor(String detail) {
        return group(detail).equals(ANSWERS);
    }

    @Override
    public boolean regroups(Set<String> details, Unit phone) {
        Row series = phone.row("");
        return !occurrences(details).isEmpty() || details.contains(REPEATS) || details.contains(SKIPS)
                || details.contains(TIME) && series != null && repeats(series);
    }

    @Override
    public boolean hasGuests(Unit unit) {
        for (Row row : unit.rows) {
            for (Guest guest : guestsOf(row)) {
                if (!isOwner(guest.email)) {
                    return true;
                }
            }
            if (!organizer(row).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** Whether the server writes to other people in the name of the calendar's owner when this changes. */
    boolean writesToGuests(Unit unit) {
        return hosts(unit) && !CalendarAddress.email(owner).isEmpty();
    }

    /** Whether there are guests who won't hear of this, because nobody knows the owner's address. */
    boolean cannotInvite(Unit unit) {
        return hosts(unit) && CalendarAddress.email(owner).isEmpty();
    }

    private boolean hosts(Unit unit) {
        for (Row row : unit.rows) {
            if (organizer(row).isEmpty() && !row.cancelled()) {
                for (Guest guest : guestsOf(row)) {
                    if (!isOwner(guest.email)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * The people the server couldn't send an email to about an event, as it notes down itself.
     *
     * @param sent the text before the server got it, or "". What it says of the kind is from earlier on
     */
    static List<String> unreached(String sent, String text) {
        Map<String, String> people = unreached(text);
        people.keySet().removeAll(unreached(sent).keySet());
        return new ArrayList<>(new LinkedHashSet<>(people.values()));
    }

    /** Names by occurrence and email address. */
    private static Map<String, String> unreached(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            for (ContentLines.Block event : text.isEmpty() ? new ArrayList<ContentLines.Block>()
                    : parse(text).root.blocks("VEVENT")) {
                ContentLines.Line occurrence = event.line("RECURRENCE-ID");
                List<ContentLines.Line> people = new ArrayList<>(event.lines("ATTENDEE"));
                people.addAll(event.lines("ORGANIZER"));
                for (ContentLines.Line line : people) {
                    // 3 stands for an address that can't be right, 5 for a delivery that failed.
                    String status = line.param("SCHEDULE-STATUS").trim();
                    String name = line.param("CN").trim().isEmpty() ? email(line) : line.param("CN").trim();
                    if ((status.startsWith("3.") || status.startsWith("5.")) && !name.isEmpty()) {
                        out.put((occurrence == null ? "" : occurrence.value()) + ' ' + line.name + ' ' + email(line),
                                name);
                    }
                }
            }
        } catch (ContentLines.DamagedException e) {
            out.clear();
        }
        return out;
    }

    @Override
    public boolean confidential(String text) throws ContentLines.DamagedException {
        for (ContentLines.Block block : parse(text).root.blocks("VEVENT")) {
            if (upper(block, "CLASS").equals("CONFIDENTIAL")) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String uid(Unit unit) {
        return unit.rows.isEmpty() ? "" : unit.rows.get(0).string(Events.UID_2445).trim();
    }

    @Override
    public String title(Unit unit) {
        return unit.rows.isEmpty() ? "" : unit.rows.get(0).string(Events.TITLE);
    }

    @Override
    public String merge(String text, Unit phone, Set<String> details, long now, Set<String> homeless)
            throws ContentLines.DamagedException, UnwritableException {
        return EventWriter.merge(this, text, phone, details, now, homeless);
    }

    @Override
    public String create(Unit phone, String uid, long now, Set<String> homeless) throws UnwritableException {
        return EventWriter.create(this, phone, uid, now, homeless);
    }

    @Override
    public String rename(String text, String uid) throws ContentLines.DamagedException {
        ContentLines.Document document = parse(text);
        for (ContentLines.Block block : document.root.blocks("VEVENT")) {
            ContentLines.Line line = block.line("UID");
            if (line == null) {
                block.add("", "UID", uid);
            } else {
                line.setValue(uid);
            }
        }
        return document.text();
    }

    List<String> selfCheck(String text, Unit phone) {
        return EventWriter.selfCheck(this, text, phone);
    }
}
