package com.jpitsg.sysman;

import static com.jpitsg.sysman.DavTests.at;
import static com.jpitsg.sysman.DavTests.check;
import static com.jpitsg.sysman.DavTests.crlf;
import static com.jpitsg.sysman.DavTests.equal;
import static com.jpitsg.sysman.DavTests.event;
import static com.jpitsg.sysman.DavTests.mapper;
import static com.jpitsg.sysman.DavTests.phone;

import android.provider.CalendarContract.Attendees;
import android.provider.CalendarContract.Events;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

/** Changes to events made on the phone, put into the server's text. All names and addresses are made up. */
final class EventWritingTests {
    /** 20 December 2026, 12:00 UTC. */
    static final long NOW = Instant.parse("2026-12-20T12:00:00Z").toEpochMilli();
    static final String VIENNA = String.join("\r\n", "BEGIN:VTIMEZONE", "TZID:Europe/Vienna", "BEGIN:DAYLIGHT",
            "TZOFFSETFROM:+0100", "TZOFFSETTO:+0200", "TZNAME:CEST", "DTSTART:19700329T020000",
            "RRULE:FREQ=YEARLY;BYMONTH=3;BYDAY=-1SU", "END:DAYLIGHT", "BEGIN:STANDARD", "TZOFFSETFROM:+0200",
            "TZOFFSETTO:+0100", "TZNAME:CET", "DTSTART:19701025T030000", "RRULE:FREQ=YEARLY;BYMONTH=10;BYDAY=-1SU",
            "END:STANDARD", "END:VTIMEZONE");

    private EventWritingTests() {
    }

    static void run() throws Exception {
        zones();
        details();
        times();
        series();
        occurrences();
        occurring();
        reminders();
        guests();
        created();
        combining();
        refused();
        random();
    }

    /** What would be sent after {@code now} was made out of what the phone had. */
    static String sent(String text, EventMapper.Unit now) throws Exception {
        EventMapper.Unit server = phone(text);
        Set<String> changes = mapper().changes(mapper().fingerprint(server), now);
        return DavTests.merged(mapper(), text, now, mapper().unsaved(changes, now, server), NOW);
    }

    static EventMapper.Unit with(String text, String column, Object value) throws Exception {
        EventMapper.Unit unit = phone(text);
        unit.rows.get(0).values.put(column, value);
        return unit;
    }

    /** The event as it starts, with the lines around it that all tests have in common. */
    private static String swap(String text, String... pairs) {
        for (int i = 0; i < pairs.length; i += 2) {
            check(text.contains(pairs[i]), "the test's own text lacks " + pairs[i]);
            text = text.replace(pairs[i], pairs[i + 1]);
        }
        return text;
    }

    /** How a calendar app cancels or changes one occurrence: with a row of its own that starts as a copy. */
    static EventMapper.Row exception(EventMapper.Unit unit, long instance) {
        EventMapper.Row series = unit.row("");
        EventMapper.Row row = EventMapper.usual(series, EventMapper.occurrenceKey(series, instance,
                series.number(Events.ALL_DAY) != 0));
        row.values.put(Events.ORIGINAL_INSTANCE_TIME, instance);
        row.values.put(Events.ORIGINAL_ALL_DAY, series.number(Events.ALL_DAY));
        unit.rows.add(row);
        return row;
    }

    static void cancel(EventMapper.Unit unit, long instance) {
        exception(unit, instance).values.put(Events.STATUS, (long) Events.STATUS_CANCELED);
    }

    // ------------------------------------------------------------ time zones

    private static void zones() throws Exception {
        Random random = new Random(1);
        for (String id : ZoneId.getAvailableZoneIds()) {
            ZoneId zone = ZoneId.of(id);
            for (int year : new int[]{1990, 2026}) {
                LocalDateTime from = LocalDateTime.of(year, 1 + random.nextInt(12), 1 + random.nextInt(28), 12, 0);
                ContentLines.Block calendar = ContentLines.Block.create("VCALENDAR");
                calendar.add(TimeZones.definition("Made up", zone, from));
                // Read again under a name nobody knows, so that only the rules inside count.
                ZoneId found = TimeZones.find("Made up", calendar, from, ZoneId.of("Pacific/Marquesas"));
                for (int day = 0; day < 365; day += 5) {
                    LocalDateTime time = from.plusDays(day);
                    if (zone.getRules().getValidOffsets(time).size() == 1
                            && zone.getRules().getOffset(time).getTotalSeconds() % 60 == 0) {
                        boolean regular = found.getRules().getOffset(time).equals(zone.getRules().getOffset(time));
                        check(regular || !found.getId().contains("/"), id + " at " + time);
                    }
                }
            }
        }
        equal(new ContentLines.Document(TimeZones.definition("Europe/Vienna", ZoneId.of("Europe/Vienna"),
                LocalDateTime.of(2026, 12, 20, 12, 0))).text(), crlf("BEGIN:VTIMEZONE", "TZID:Europe/Vienna",
                "BEGIN:STANDARD", "DTSTART:20261025T030000", "TZOFFSETFROM:+0200", "TZOFFSETTO:+0100",
                "RRULE:FREQ=YEARLY;BYMONTH=10;BYDAY=-1SU", "END:STANDARD", "BEGIN:DAYLIGHT",
                "DTSTART:20270328T020000", "TZOFFSETFROM:+0100", "TZOFFSETTO:+0200",
                "RRULE:FREQ=YEARLY;BYMONTH=3;BYDAY=-1SU", "END:DAYLIGHT", "END:VTIMEZONE"));
        String london = new ContentLines.Document(TimeZones.definition("x", ZoneId.of("America/New_York"),
                LocalDateTime.of(2005, 6, 1, 12, 0))).text();
        check(london.contains("RRULE:FREQ=YEARLY;BYMONTH=3;BYDAY=2SU"), "the rule since 2007: " + london);
        check(london.contains("RDATE:20060402T020000"), "the years before it: " + london);
        equal(new ContentLines.Document(TimeZones.definition("Asia/Tokyo", ZoneId.of("Asia/Tokyo"),
                LocalDateTime.of(2026, 12, 20, 12, 0))).text(), crlf("BEGIN:VTIMEZONE", "TZID:Asia/Tokyo",
                "BEGIN:STANDARD", "DTSTART:19700101T000000", "TZOFFSETFROM:+0900", "TZOFFSETTO:+0900",
                "END:STANDARD", "END:VTIMEZONE"));
    }

    // ------------------------------------------------------------ single details

    private static void details() throws Exception {
        String plain = event("DTSTAMP:20260101T000000Z", "LAST-MODIFIED:20260101T000000Z",
                "DTSTART:20260601T100000Z", "DTEND:20260601T110000Z", "SUMMARY;LANGUAGE=en:Old title",
                "LOCATION;ALTREP=\"https://example.com/map\":Old place", "X-APPLE-STRUCTURED-LOCATION;VALUE=URI:geo:1,2",
                "DESCRIPTION:Old notes", "X-ALT-DESC;FMTTYPE=text/html:<b>Old notes</b>", "CATEGORIES:A,B",
                "X-ODD;A=\"1;2\":kept", "ATTACH:https://example.com/a.pdf");
        String stamped = swap(plain, "LAST-MODIFIED:20260101T000000Z", "LAST-MODIFIED:20261220T120000Z");
        // Nothing changed: nothing to send, to the byte.
        equal(sent(plain, phone(plain)), plain);
        equal(sent(plain, with(plain, Events.TITLE, "New, title; \\ with\r\nall")),
                swap(stamped, "Old title", "New\\, title\\; \\\\ with\\nall"));
        equal(sent(plain, with(plain, Events.TITLE, null)), swap(stamped, "SUMMARY;LANGUAGE=en:Old title\r\n", ""));
        // The same place and notes in another form would go on showing what was there before.
        equal(sent(plain, with(plain, Events.EVENT_LOCATION, "New place")),
                swap(stamped, "LOCATION;ALTREP=\"https://example.com/map\":Old place", "LOCATION:New place",
                        "X-APPLE-STRUCTURED-LOCATION;VALUE=URI:geo:1,2\r\n", ""));
        equal(sent(plain, with(plain, Events.DESCRIPTION, "New notes")),
                swap(stamped, "DESCRIPTION:Old notes", "DESCRIPTION:New notes",
                        "X-ALT-DESC;FMTTYPE=text/html:<b>Old notes</b>\r\n", ""));
        equal(sent(plain, with(plain, Events.AVAILABILITY, (long) Events.AVAILABILITY_FREE)),
                swap(stamped, "a.pdf\r\n", "a.pdf\r\nTRANSP:TRANSPARENT\r\n"));
        String privately = sent(plain, with(plain, Events.ACCESS_LEVEL, (long) Events.ACCESS_PRIVATE));
        equal(privately, swap(stamped, "a.pdf\r\n", "a.pdf\r\nCLASS:PRIVATE\r\n"));
        equal(sent(privately, with(privately, Events.ACCESS_LEVEL, (long) Events.ACCESS_DEFAULT)), stamped);
        equal(sent(plain, with(plain, Events.STATUS, (long) Events.STATUS_TENTATIVE)),
                swap(stamped, "a.pdf\r\n", "a.pdf\r\nSTATUS:TENTATIVE\r\n"));
        // Several at once, and an event that had none of them.
        EventMapper.Unit unit = with(event("DTSTART:20260601T100000Z"), Events.TITLE, "T");
        unit.rows.get(0).values.put(Events.EVENT_LOCATION, "L");
        unit.rows.get(0).values.put(Events.DESCRIPTION, "D");
        equal(sent(event("DTSTART:20260601T100000Z"), unit),
                event("DTSTART:20260601T100000Z", "SUMMARY:T", "LOCATION:L", "DESCRIPTION:D"));
        // Different line ends stay what they are.
        equal(sent(plain.replace("\r\n", "\n"), with(plain, Events.TITLE, "New")),
                swap(stamped, "Old title", "New").replace("\r\n", "\n"));
        // How Android stores it makes no difference: an empty status, an end zone like the start's.
        unit = phone(plain);
        unit.rows.get(0).values.put(Events.STATUS, null);
        unit.rows.get(0).values.put(Events.AVAILABILITY, null);
        unit.rows.get(0).values.put(Events.ACCESS_LEVEL, null);
        unit.rows.get(0).values.put(Events.EVENT_TIMEZONE, "Etc/UTC");
        unit.rows.get(0).values.put(Events.EVENT_END_TIMEZONE, "GMT");
        unit.rows.get(0).values.put(Events.EVENT_LOCATION, "Old place");
        equal(mapper().changes(mapper().fingerprint(phone(plain)), unit), Collections.emptySet());
        // Colours are shown and never sent.
        equal(sent(plain, with(plain, Events.EVENT_COLOR, 0xff00ff00)), plain);
        // Characters no server can pass on.
        equal(sent(plain, with(plain, Events.TITLE, "a\u0000b\u001fc\ud800d")), swap(stamped, "Old title", "abcd"));
    }

    // ------------------------------------------------------------ times

    private static EventMapper.Unit moved(String text, long start, long end, String zone, boolean allDay)
            throws Exception {
        EventMapper.Unit unit = with(text, Events.DTSTART, start);
        EventMapper.Row row = unit.rows.get(0);
        if (EventMapper.repeats(row)) {
            row.values.put(Events.DURATION, allDay ? "P" + (end - start) / 86_400_000L + "D"
                    : "P" + (end - start) / 1000L + "S");
        } else {
            row.values.put(Events.DTEND, end);
        }
        row.values.put(Events.EVENT_TIMEZONE, zone);
        row.values.put(Events.ALL_DAY, allDay ? 1L : 0L);
        return unit;
    }

    private static void times() throws Exception {
        String zoned = event("DTSTART;TZID=Europe/Vienna:20260601T100000", "DTEND;TZID=Europe/Vienna:20260601T110000",
                "SUMMARY:x").replace("BEGIN:VEVENT", VIENNA + "\r\nBEGIN:VEVENT");
        long ten = at("Europe/Vienna", 2026, 6, 1, 10, 0);
        long hour = 3_600_000L;
        equal(sent(zoned, moved(zoned, ten + hour, ten + 3 * hour, "Europe/Vienna", false)),
                swap(zoned, "20260601T100000", "20260601T110000", "DTEND;TZID=Europe/Vienna:20260601T110000",
                        "DTEND;TZID=Europe/Vienna:20260601T130000"));
        equal(sent(zoned, moved(zoned, ten, ten + 2 * hour, "Europe/Vienna", false)),
                swap(zoned, "DTEND;TZID=Europe/Vienna:20260601T110000", "DTEND;TZID=Europe/Vienna:20260601T120000"));
        // Another zone brings its definition along.
        String tokyo = sent(zoned, moved(zoned, ten, ten + hour, "Asia/Tokyo", false));
        equal(tokyo, swap(zoned, "DTSTART;TZID=Europe/Vienna:20260601T100000", "DTSTART;TZID=Asia/Tokyo:20260601T170000",
                "DTEND;TZID=Europe/Vienna:20260601T110000", "DTEND;TZID=Asia/Tokyo:20260601T180000",
                "BEGIN:VEVENT", crlf("BEGIN:VTIMEZONE", "TZID:Asia/Tokyo", "BEGIN:STANDARD", "DTSTART:19700101T000000",
                        "TZOFFSETFROM:+0900", "TZOFFSETTO:+0900", "END:STANDARD", "END:VTIMEZONE") + "BEGIN:VEVENT"));
        equal(sent(zoned, moved(zoned, ten, ten + hour, "UTC", false)),
                swap(zoned, "DTSTART;TZID=Europe/Vienna:20260601T100000", "DTSTART:20260601T080000Z",
                        "DTEND;TZID=Europe/Vienna:20260601T110000", "DTEND:20260601T090000Z"));
        // An end in another zone.
        EventMapper.Unit flight = phone(zoned);
        flight.rows.get(0).values.put(Events.DTEND, at("Europe/London", 2026, 6, 1, 12, 0));
        flight.rows.get(0).values.put(Events.EVENT_END_TIMEZONE, "Europe/London");
        check(sent(zoned, flight).contains("DTEND;TZID=Europe/London:20260601T120000"), "end zone");
        check(sent(zoned, flight).contains("TZID:Europe/London"), "end zone's rules");

        // All day and back.
        long day = 86_400_000L;
        long june = at("UTC", 2026, 6, 1, 0, 0);
        String allDay = swap(zoned, "DTSTART;TZID=Europe/Vienna:20260601T100000", "DTSTART;VALUE=DATE:20260601",
                "DTEND;TZID=Europe/Vienna:20260601T110000", "DTEND;VALUE=DATE:20260603");
        equal(sent(zoned, moved(zoned, june, june + 2 * day, "UTC", true)), allDay);
        equal(sent(allDay, moved(allDay, ten, ten + hour, "Europe/Vienna", false)), zoned);

        // Every other form a time can have stays in that form.
        equal(sent(event("DTSTART:20260601T100000Z", "DURATION:PT1H"), moved(event("DTSTART:20260601T100000Z",
                "DURATION:PT1H"), june, june + 90 * 60_000L, "UTC", false)),
                event("DTSTART:20260601T000000Z", "DURATION:PT5400S"));
        equal(sent(event("DTSTART:20260601T100000Z", "DURATION:PT1H"), moved(event("DTSTART:20260601T100000Z",
                "DURATION:PT1H"), june, june + 60 * 60_000L, "UTC", false)),
                event("DTSTART:20260601T000000Z", "DURATION:PT1H"));
        equal(sent(event("DTSTART;VALUE=DATE:20260601"), moved(event("DTSTART;VALUE=DATE:20260601"), june + day,
                june + 2 * day, "UTC", true)), event("DTSTART;VALUE=DATE:20260602"));
        equal(sent(event("DTSTART;VALUE=DATE:20260601"), moved(event("DTSTART;VALUE=DATE:20260601"), june,
                june + 2 * day, "UTC", true)), event("DTSTART;VALUE=DATE:20260601", "DTEND;VALUE=DATE:20260603"));
        equal(sent(event("DTSTART:20260601T100000"), moved(event("DTSTART:20260601T100000"), ten + hour,
                ten + 2 * hour, "Europe/Vienna", false)), event("DTSTART:20260601T110000", "DTEND:20260601T120000"));
        String outlook = event("DTSTART;TZID=W. Europe Standard Time:20260601T100000",
                "DTEND;TZID=W. Europe Standard Time:20260601T110000");
        long berlin = at("Europe/Berlin", 2026, 6, 2, 9, 30);
        equal(sent(outlook, moved(outlook, berlin, berlin + hour, "Europe/Berlin", false)),
                event("DTSTART;TZID=W. Europe Standard Time:20260602T093000",
                        "DTEND;TZID=W. Europe Standard Time:20260602T103000"));
    }

    // ------------------------------------------------------------ series

    /** Every Thursday at 14:00 from 15 January to 30 April, across the change to summer time. */
    private static final String WEEKLY = event("DTSTAMP:20260101T000000Z",
            "DTSTART;TZID=Europe/Vienna:20260115T140000", "DTEND;TZID=Europe/Vienna:20260115T150000",
            "SUMMARY:Choir", "CATEGORIES:Music", "RRULE:FREQ=WEEKLY;BYDAY=TH;UNTIL=20260430T120000Z",
            "EXDATE;TZID=Europe/Vienna:20260122T140000,20260402T140000", "RDATE:20260120T130000Z",
            "BEGIN:VALARM", "ACTION:DISPLAY", "UID:alarm-1", "TRIGGER:-PT15M", "END:VALARM", "END:VEVENT",
            "BEGIN:VEVENT", "UID:x", "RECURRENCE-ID;TZID=Europe/Vienna:20260409T140000",
            "DTSTART;TZID=Europe/Vienna:20260410T180000", "DTEND;TZID=Europe/Vienna:20260410T190000",
            "SUMMARY:Choir, moved once").replace("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Example//EN\r\n",
            "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Example//EN\r\n" + VIENNA + "\r\n");

    private static void series() throws Exception {
        long start = at("Europe/Vienna", 2026, 1, 15, 14, 0);
        long hour = 3_600_000L;
        // An hour later. Everything that counts from the start goes along, by the clock on the wall.
        equal(sent(WEEKLY, moved(WEEKLY, start + hour, start + 2 * hour, "Europe/Vienna", false)), swap(WEEKLY,
                "DTSTART;TZID=Europe/Vienna:20260115T140000", "DTSTART;TZID=Europe/Vienna:20260115T150000",
                "DTEND;TZID=Europe/Vienna:20260115T150000", "DTEND;TZID=Europe/Vienna:20260115T160000",
                "UNTIL=20260430T120000Z", "UNTIL=20260430T130000Z",
                "20260122T140000,20260402T140000", "20260122T150000,20260402T150000",
                "RDATE:20260120T130000Z", "RDATE;TZID=Europe/Vienna:20260120T150000",
                "RECURRENCE-ID;TZID=Europe/Vienna:20260409T140000", "RECURRENCE-ID;TZID=Europe/Vienna:20260409T150000"));
        // Only longer: nothing to take along.
        equal(sent(WEEKLY, moved(WEEKLY, start, start + 2 * hour, "Europe/Vienna", false)),
                swap(WEEKLY, "DTEND;TZID=Europe/Vienna:20260115T150000", "DTEND;TZID=Europe/Vienna:20260115T160000"));
        // All day from now on.
        long midnight = at("UTC", 2026, 1, 15, 0, 0);
        String allDay = sent(WEEKLY, moved(WEEKLY, midnight, midnight + 24 * hour, "UTC", true));
        for (String line : new String[]{"DTSTART;VALUE=DATE:20260115", "DTEND;VALUE=DATE:20260116",
                "RRULE:FREQ=WEEKLY;BYDAY=TH;UNTIL=20260430", "EXDATE;VALUE=DATE:20260122,20260402",
                "RDATE;VALUE=DATE:20260120", "RECURRENCE-ID;VALUE=DATE:20260409",
                "DTSTART;TZID=Europe/Vienna:20260410T180000"}) {
            check(allDay.contains("\r\n" + line + "\r\n"), line + " in " + allDay);
        }
        // To another zone and back.
        String tokyo = sent(WEEKLY, moved(WEEKLY, start, start + hour, "Asia/Tokyo", false));
        check(tokyo.contains("EXDATE;TZID=Asia/Tokyo:20260122T220000,20260402T220000"), "in Tokyo: " + tokyo);
        check(tokyo.contains("RECURRENCE-ID;TZID=Asia/Tokyo:20260409T220000"), "in Tokyo: " + tokyo);

        // In the night when an hour is skipped, what should take place then does so an hour later. It is
        // still called after the time it should have had, wherever its series goes.
        String night = event("DTSTART;TZID=Europe/Berlin:20260327T021500", "DURATION:PT30M", "SUMMARY:Backup",
                "RRULE:FREQ=DAILY;COUNT=9", "EXDATE;TZID=Europe/Berlin:20260329T021500,20260401T021500");
        String morning = sent(night, moved(night, at("Europe/Berlin", 2026, 3, 26, 9, 30),
                at("Europe/Berlin", 2026, 3, 26, 10, 0), "Europe/Berlin", false));
        equal(morning, swap(night, "20260327T021500", "20260326T093000",
                "20260329T021500,20260401T021500", "20260328T093000,20260331T093000"));
        equal(sent(morning, moved(morning, at("Europe/Berlin", 2026, 3, 27, 2, 15),
                at("Europe/Berlin", 2026, 3, 27, 2, 45), "Europe/Berlin", false)), night);
        String plain = swap(night, "EXDATE;TZID=Europe/Berlin:20260329T021500,20260401T021500\r\n", "");
        EventMapper.Unit other = phone(plain);
        exception(other, at("Europe/Berlin", 2026, 3, 29, 3, 15)).values.put(Events.TITLE, "Another backup");
        String changed = sent(plain, other);
        equal(changed, plain.replace("END:VCALENDAR\r\n", "") + event("SUMMARY:Another backup")
                .replaceAll("(?s)^.*?BEGIN:VEVENT", "BEGIN:VEVENT").replace("UID:x\r\n", "UID:x\r\n"
                        + "DTSTART;TZID=Europe/Berlin:20260329T031500\r\nDURATION:PT30M\r\n")
                .replace("END:VEVENT", "RECURRENCE-ID;TZID=Europe/Berlin:20260329T021500\r\nEND:VEVENT"));
        equal(sent(changed, moved(changed, at("Europe/Berlin", 2026, 3, 27, 9, 30), at("Europe/Berlin", 2026, 3, 27, 10, 0),
                "Europe/Berlin", false)).contains("RECURRENCE-ID;TZID=Europe/Berlin:20260329T093000\r\n"), true);
        other = phone(plain);
        cancel(other, at("Europe/Berlin", 2026, 3, 29, 3, 15));
        equal(sent(plain, other), swap(night, ",20260401T021500", ""));

        // Another rule. Occurrences with details of their own stay as long as the series lasts that long.
        equal(sent(WEEKLY, with(WEEKLY, Events.RRULE, "FREQ=WEEKLY;INTERVAL=2;WKST=MO;BYDAY=TH")),
                swap(WEEKLY, "RRULE:FREQ=WEEKLY;BYDAY=TH;UNTIL=20260430T120000Z",
                        "RRULE:FREQ=WEEKLY;INTERVAL=2;WKST=MO;BYDAY=TH"));
        String fixed = swap(WEEKLY, "RDATE:20260120T130000Z\r\n", "");
        for (String text : new String[]{WEEKLY, fixed}) {
            for (String rule : new String[]{"FREQ=WEEKLY;BYDAY=TH;UNTIL=20260326T125959Z", "FREQ=WEEKLY;BYDAY=FR"}) {
                equal(sent(text, with(text, Events.RRULE, rule)), swap(text, "FREQ=WEEKLY;BYDAY=TH;UNTIL=20260430T120000Z",
                        rule).replaceAll("(?s)BEGIN:VEVENT\r\nUID:x\r\nRECURRENCE-ID.*?END:VEVENT\r\n", ""));
            }
        }
        // As an extra date it still takes place. And what never belonged to the series isn't ours to remove.
        for (String text : new String[]{swap(WEEKLY, "RDATE:20260120T130000Z", "RDATE:20260409T120000Z"),
                swap(WEEKLY, "RECURRENCE-ID;TZID=Europe/Vienna:20260409T140000", "RECURRENCE-ID:20260408T060000Z")}) {
            equal(sent(text, with(text, Events.RRULE, "FREQ=WEEKLY;BYDAY=TH;UNTIL=20260326T125959Z")),
                    swap(text, "UNTIL=20260430T120000Z", "UNTIL=20260326T125959Z"));
        }
        // No longer a series at all.
        EventMapper.Unit once = with(fixed, Events.RRULE, null);
        once.rows.get(0).values.put(Events.DTEND, start + hour);
        once.rows.get(0).values.put(Events.DURATION, null);
        equal(sent(fixed, once), fixed.replaceAll("(?s)BEGIN:VEVENT\r\nUID:x\r\nRECURRENCE-ID.*?END:VEVENT\r\n", "")
                .replaceAll("RRULE:FREQ=WEEKLY[^\r]*\r\n|EXDATE[^\r]*\r\n", ""));
        // Nothing but single dates: Android has the start among them, and keeps the old one when it is moved.
        String odd = event("DTSTART;VALUE=DATE:20260926", "DTEND;VALUE=DATE:20260927", "SUMMARY:Odd days",
                "RDATE;VALUE=DATE:20260927,20261003", "EXDATE;VALUE=DATE:20261003").replace("END:VCALENDAR\r\n", "")
                + event("RECURRENCE-ID;VALUE=DATE:20260927", "DTSTART;VALUE=DATE:20260927", "SUMMARY:One of them")
                .replaceAll("(?s)^.*?BEGIN:VEVENT", "BEGIN:VEVENT");
        EventMapper.Unit later = moved(odd, at("UTC", 2026, 9, 28, 0, 0), at("UTC", 2026, 9, 29, 0, 0), "UTC", true);
        equal(mapper().changes(mapper().fingerprint(phone(odd)), later), set("time"));
        equal(sent(odd, later), swap(odd, "DTSTART;VALUE=DATE:20260926", "DTSTART;VALUE=DATE:20260928",
                "DTEND;VALUE=DATE:20260927", "DTEND;VALUE=DATE:20260929",
                "RDATE;VALUE=DATE:20260927,20261003", "RDATE;VALUE=DATE:20260929,20261005",
                "EXDATE;VALUE=DATE:20261003", "EXDATE;VALUE=DATE:20261005",
                "RECURRENCE-ID;VALUE=DATE:20260927", "RECURRENCE-ID;VALUE=DATE:20260929"));
        // A date more or less is still a change.
        later.row("").values.put(Events.RDATE, "20260926T000000Z,20260927T000000Z,20261003T000000Z,20261004T000000Z");
        equal(mapper().changes(mapper().fingerprint(phone(odd)), later), set("time", "skips"));
        // And the other way round.
        String single = event("DTSTART:20260601T100000Z", "DTEND:20260601T110000Z");
        EventMapper.Unit often = with(single, Events.RRULE, "FREQ=DAILY;COUNT=5");
        often.rows.get(0).values.put(Events.DTEND, null);
        often.rows.get(0).values.put(Events.DURATION, "P3600S");
        equal(sent(single, often), event("DTSTART:20260601T100000Z", "DTEND:20260601T110000Z",
                "RRULE:FREQ=DAILY;COUNT=5"));
        // The same rule in another order, with parts that say nothing, is no change.
        EventMapper.Unit same = with(WEEKLY, Events.RRULE, "FREQ=WEEKLY;UNTIL=20260430T120000Z;INTERVAL=1;WKST=MO;BYDAY=TH");
        equal(mapper().changes(mapper().fingerprint(phone(WEEKLY)), same), Collections.emptySet());
        // Android writes the end of an all-day series with a time.
        String birthday = event("DTSTART;VALUE=DATE:20260301", "RRULE:FREQ=DAILY");
        equal(sent(birthday, with(birthday, Events.RRULE, "FREQ=DAILY;UNTIL=20260310T235959Z")),
                event("DTSTART;VALUE=DATE:20260301", "RRULE:FREQ=DAILY;UNTIL=20260310"));
    }

    // ------------------------------------------------------------ single occurrences

    private static void occurrences() throws Exception {
        String series = WEEKLY;
        long february = at("Europe/Vienna", 2026, 2, 5, 14, 0);
        long june = at("Europe/Vienna", 2026, 4, 16, 14, 0);
        // Cancelled.
        EventMapper.Unit unit = phone(series);
        cancel(unit, february);
        cancel(unit, june);
        equal(sent(series, unit), swap(series, "20260122T140000,20260402T140000\r\n", "20260122T140000,20260402T140000\r\n"
                + "EXDATE;TZID=Europe/Vienna:20260205T140000\r\nEXDATE;TZID=Europe/Vienna:20260416T140000\r\n"));
        // Cancelled, although it had details of its own.
        unit = phone(series);
        unit.rows.get(1).values.put(Events.STATUS, (long) Events.STATUS_CANCELED);
        equal(sent(series, unit), swap(series, "20260402T140000\r\n", "20260402T140000\r\n"
                + "EXDATE;TZID=Europe/Vienna:20260409T140000\r\n").replaceAll(
                "(?s)BEGIN:VEVENT\r\nUID:x\r\nRECURRENCE-ID.*?END:VEVENT\r\n", ""));
        // Changed: it gets everything the series has, also what this app doesn't know.
        unit = phone(series);
        EventMapper.Row row = exception(unit, june);
        row.values.put(Events.TITLE, "Concert");
        row.values.put(Events.DTSTART, june + 5 * 3_600_000L);
        row.values.put(Events.DTEND, june + 7 * 3_600_000L);
        equal(mapper().changes(mapper().fingerprint(phone(series)), unit).toString(),
                "[title@20260416T120000Z, time@20260416T120000Z]");
        equal(sent(series, unit), swap(series, "END:VEVENT\r\nEND:VCALENDAR", crlf("END:VEVENT", "BEGIN:VEVENT", "UID:x",
                "DTSTAMP:20260101T000000Z", "DTSTART;TZID=Europe/Vienna:20260416T190000",
                "DTEND;TZID=Europe/Vienna:20260416T210000", "SUMMARY:Concert", "CATEGORIES:Music",
                "RECURRENCE-ID;TZID=Europe/Vienna:20260416T140000", "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT15M",
                "END:VALARM", "END:VEVENT") + "END:VCALENDAR"));
        // A copy without any change of its own is no change.
        unit = phone(series);
        exception(unit, june);
        equal(mapper().changes(mapper().fingerprint(phone(series)), unit), Collections.emptySet());
        // Changed once more.
        unit = phone(series);
        unit.rows.get(1).values.put(Events.TITLE, "Again");
        equal(sent(series, unit), swap(series, "Choir, moved once", "Again"));
        // All day.
        String daily = event("DTSTART;VALUE=DATE:20260301", "DTEND;VALUE=DATE:20260302", "RRULE:FREQ=DAILY", "SUMMARY:x");
        unit = phone(daily);
        cancel(unit, at("UTC", 2026, 3, 5, 0, 0));
        exception(unit, at("UTC", 2026, 3, 7, 0, 0)).values.put(Events.TITLE, "y");
        equal(sent(daily, unit), event("DTSTART;VALUE=DATE:20260301", "DTEND;VALUE=DATE:20260302", "RRULE:FREQ=DAILY",
                "SUMMARY:x", "EXDATE;VALUE=DATE:20260305", "END:VEVENT", "BEGIN:VEVENT", "UID:x",
                "DTSTART;VALUE=DATE:20260307", "DTEND;VALUE=DATE:20260308", "SUMMARY:y",
                "RECURRENCE-ID;VALUE=DATE:20260307"));
        // With a length instead of an end, and in the zone Outlook invented.
        String outlook = event("DTSTART;TZID=W. Europe Standard Time:20260601T100000", "DURATION:PT1H",
                "RRULE:FREQ=DAILY", "SUMMARY:x");
        unit = phone(outlook);
        exception(unit, at("Europe/Berlin", 2026, 6, 3, 10, 0)).values.put(Events.TITLE, "y");
        equal(sent(outlook, unit), event("DTSTART;TZID=W. Europe Standard Time:20260601T100000", "DURATION:PT1H",
                "RRULE:FREQ=DAILY", "SUMMARY:x", "END:VEVENT", "BEGIN:VEVENT", "UID:x",
                "DTSTART;TZID=W. Europe Standard Time:20260603T100000", "DURATION:PT1H", "SUMMARY:y",
                "RECURRENCE-ID;TZID=W. Europe Standard Time:20260603T100000"));

        // An occurrence that was cancelled takes place after all, as when a saved version is put back.
        EventMapper.Unit back = phone(series);
        back.rows.get(0).values.put(Events.EXDATE, back.rows.get(0).string(Events.EXDATE));
        long cancelled = at("Europe/Vienna", 2026, 1, 22, 14, 0);
        exception(back, cancelled).values.put(Events.TITLE, "After all");
        String taken = sent(series, back);
        check(taken.contains("EXDATE;TZID=Europe/Vienna:20260402T140000\r\n"), "left out no more: " + taken);
        check(taken.contains("RECURRENCE-ID;TZID=Europe/Vienna:20260122T140000"), "takes place: " + taken);
        equal(phone(taken).row("20260122T130000Z").string(Events.TITLE), "After all");

        // The series moved and an occurrence changed, in either order.
        long start = at("Europe/Vienna", 2026, 1, 15, 14, 0);
        for (int later = 0; later < 2; later++) {
            unit = moved(series, start + 3_600_000L, start + 7_200_000L, "Europe/Vienna", false);
            cancel(unit, february + later * 3_600_000L);
            unit.rows.get(1).values.put(Events.TITLE, "Own");
            row = exception(unit, june + later * 3_600_000L);
            row.values.put(Events.TITLE, "Concert");
            String sent = sent(series, unit);
            check(sent.contains("EXDATE;TZID=Europe/Vienna:20260205T150000"), "cancelled: " + sent);
            check(sent.contains("RECURRENCE-ID;TZID=Europe/Vienna:20260416T150000"), "changed: " + sent);
            check(sent.contains("RECURRENCE-ID;TZID=Europe/Vienna:20260409T150000"), "had its own: " + sent);
            check(sent.contains("SUMMARY:Own"), "had its own: " + sent);
        }
        // Moved by a day: the occurrence itself tells which of the two it belongs to.
        for (int later = 0; later < 2; later++) {
            unit = moved(series, start + 86_400_000L, start + 90_000_000L, "Europe/Vienna", false);
            unit.rows.get(0).values.put(Events.RRULE, "FREQ=WEEKLY;BYDAY=FR;UNTIL=20260430T120000Z");
            cancel(unit, february + later * 86_400_000L);
            check(sent(series, unit).contains("EXDATE;TZID=Europe/Vienna:20260206T140000"), "moved by a day");
        }
        // Cut short after an occurrence beyond the end was changed: there is nothing left to change.
        String fixed = swap(WEEKLY, "RDATE:20260120T130000Z\r\n", "");
        unit = with(fixed, Events.RRULE, "FREQ=WEEKLY;BYDAY=TH;UNTIL=20260326T125959Z");
        unit.rows.get(1).values.put(Events.TITLE, "Own");
        cancel(unit, june);
        check(!sent(fixed, unit).contains("RECURRENCE-ID"), "beyond the end");

        // Invited to single occurrences only.
        String alone = event("RECURRENCE-ID:20260601T100000Z", "DTSTART:20260601T120000Z", "SUMMARY:a", "END:VEVENT",
                "BEGIN:VEVENT", "UID:x", "RECURRENCE-ID:20260602T100000Z", "DTSTART:20260602T120000Z", "SUMMARY:b");
        unit = phone(alone);
        unit.rows.get(0).values.put(Events.STATUS, (long) Events.STATUS_CANCELED);
        unit.rows.get(1).values.put(Events.TITLE, "c");
        equal(sent(alone, unit), event("RECURRENCE-ID:20260602T100000Z", "DTSTART:20260602T120000Z", "SUMMARY:c"));
    }

    /** Whether a series takes place at a time. Where that is hard to tell, it is taken to. */
    private static void occurring() {
        // Monday, 5 January 2026, at nine.
        EventMapper.Moment start = new EventMapper.Moment(false, LocalDateTime.of(2026, 1, 5, 9, 0),
                ZoneId.of("Europe/Berlin"));
        String[][] cases = {
                // rule, day and hour, whether it takes place then
                {"FREQ=WEEKLY;BYDAY=MO,WE;COUNT=4", "2026-01-14 09", "yes"},
                {"FREQ=WEEKLY;BYDAY=MO,WE;COUNT=4", "2026-01-19 09", "no"},
                {"FREQ=WEEKLY;BYDAY=MO,WE", "2026-01-13 09", "no"},
                {"FREQ=WEEKLY;BYDAY=MO,WE", "2026-01-07 10", "no"},
                {"FREQ=WEEKLY;BYDAY=MO,WE", "2026-01-04 09", "no"},
                {"FREQ=DAILY;COUNT=3", "2026-01-07 09", "yes"},
                {"FREQ=DAILY;COUNT=3", "2026-01-08 09", "no"},
                {"FREQ=DAILY;INTERVAL=2", "2026-01-09 09", "yes"},
                {"FREQ=DAILY;INTERVAL=2", "2026-01-08 09", "no"},
                {"FREQ=DAILY;UNTIL=20260110T080000Z", "2026-01-10 09", "yes"},
                {"FREQ=DAILY;UNTIL=20260110T080000Z", "2026-01-11 09", "no"},
                // Counting isn't done month by month, so later ones are taken to happen.
                {"FREQ=MONTHLY;COUNT=2", "2026-03-05 09", "yes"},
                {"FREQ=MONTHLY", "2026-03-06 09", "no"},
                {"FREQ=MONTHLY;BYMONTHDAY=-1", "2026-02-28 09", "yes"},
                {"FREQ=MONTHLY;BYMONTHDAY=-1", "2026-02-27 09", "no"},
                {"FREQ=MONTHLY;BYDAY=1MO", "2026-02-02 09", "yes"},
                {"FREQ=MONTHLY;BYDAY=1MO", "2026-02-03 09", "no"},
                // Which Monday of the month isn't worked out.
                {"FREQ=MONTHLY;BYDAY=1MO", "2026-02-09 09", "yes"},
                {"FREQ=YEARLY", "2027-01-05 09", "yes"},
                {"FREQ=YEARLY", "2027-02-05 09", "no"},
                {"FREQ=YEARLY;BYMONTH=1,7", "2026-07-05 09", "yes"},
                {"FREQ=YEARLY;BYMONTH=1,7", "2026-08-05 09", "no"},
                {"FREQ=HOURLY;INTERVAL=5", "2026-01-05 14", "yes"},
        };
        for (String[] one : cases) {
            String[] when = one[1].split("[- ]");
            long instance = at("Europe/Berlin", Integer.parseInt(when[0]), Integer.parseInt(when[1]),
                    Integer.parseInt(when[2]), Integer.parseInt(when[3]), 0);
            check(EventMapper.occurs(start, Collections.singletonList(one[0]), Collections.<Long>emptySet(),
                    instance) == one[2].equals("yes"), one[0] + " at " + one[1]);
        }
        // An extra date counts, and the start does whatever the rule says.
        long extra = at("Europe/Berlin", 2026, 1, 6, 15, 30);
        check(EventMapper.occurs(start, Collections.singletonList("FREQ=WEEKLY"), Collections.singleton(extra), extra)
                && EventMapper.occurs(start, Collections.singletonList("FREQ=YEARLY;BYMONTH=7"),
                Collections.<Long>emptySet(), start.millis()), "extra dates");
        // All-day series.
        EventMapper.Moment day = new EventMapper.Moment(true, LocalDateTime.of(2026, 1, 5, 0, 0), ZoneOffset.UTC);
        check(EventMapper.occurs(day, Collections.singletonList("FREQ=WEEKLY;UNTIL=20260119"),
                Collections.<Long>emptySet(), at("UTC", 2026, 1, 19, 0, 0)), "the last day");
        check(!EventMapper.occurs(day, Collections.singletonList("FREQ=WEEKLY;UNTIL=20260119"),
                Collections.<Long>emptySet(), at("UTC", 2026, 1, 26, 0, 0)), "after the last day");
    }

    // ------------------------------------------------------------ reminders

    private static void reminders() throws Exception {
        String text = event("DTSTART:20260601T100000Z", "DTEND:20260601T110000Z",
                "BEGIN:VALARM", "ACTION:AUDIO", "TRIGGER:-PT15M", "ATTACH:Basso", "ACKNOWLEDGED:20260601T090000Z",
                "END:VALARM", "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:PT5M", "X-AFTER:start", "END:VALARM",
                "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER;VALUE=DATE-TIME:20260601T083000Z", "END:VALARM",
                "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER;RELATED=END:-PT3H", "END:VALARM");
        EventMapper.Unit unit = phone(text);
        equal(unit.rows.get(0).reminders.toString(), "[15:1, 90:1, 120:1]");
        // Another time for the first: it keeps its sound. Apps delete and insert, so order says nothing.
        unit.rows.get(0).reminders.clear();
        unit.rows.get(0).reminders.addAll(Arrays.asList(new EventMapper.Reminder(120, 1),
                new EventMapper.Reminder(30, 1), new EventMapper.Reminder(90, 0)));
        equal(sent(text, unit), swap(text, "TRIGGER:-PT15M", "TRIGGER:-PT30M", "ACKNOWLEDGED:20260601T090000Z\r\n", ""));
        // All gone, except the one the phone never showed.
        unit.rows.get(0).reminders.clear();
        equal(sent(text, unit), event("DTSTART:20260601T100000Z", "DTEND:20260601T110000Z", "BEGIN:VALARM",
                "ACTION:DISPLAY", "TRIGGER:PT5M", "X-AFTER:start", "END:VALARM"));
        // New ones.
        String bare = event("DTSTART:20260601T100000Z");
        unit = phone(bare);
        unit.rows.get(0).reminders.addAll(Arrays.asList(new EventMapper.Reminder(0, 1), new EventMapper.Reminder(60, 2),
                new EventMapper.Reminder(-1, 0), new EventMapper.Reminder(0, 4)));
        equal(sent(bare, unit), event("DTSTART:20260601T100000Z", "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT0M",
                "DESCRIPTION:Reminder", "END:VALARM", "BEGIN:VALARM", "ACTION:EMAIL", "TRIGGER:-PT60M",
                "SUMMARY:Reminder", "DESCRIPTION:Reminder", "END:VALARM"));
        // The event moves: the phone's reminders stay as far from the start as they were.
        long start = at("UTC", 2026, 6, 2, 12, 0);
        equal(sent(text, moved(text, start, start + 7_200_000L, "UTC", false)), swap(text,
                "DTSTART:20260601T100000Z", "DTSTART:20260602T120000Z", "DTEND:20260601T110000Z",
                "DTEND:20260602T140000Z", "20260601T083000Z", "20260602T103000Z", "TRIGGER;RELATED=END:-PT3H",
                "TRIGGER:-PT120M").replace("TRIGGER;VALUE=DATE-TIME:20260602T103000Z",
                "TRIGGER;VALUE=DATE-TIME:20260601T083000Z").replace("TRIGGER;VALUE=DATE-TIME:20260601T083000Z",
                "TRIGGER:-PT90M"));
        String after = event("DTSTART:20260601T100000Z", "BEGIN:VALARM", "ACTION:DISPLAY",
                "TRIGGER;VALUE=DATE-TIME:20260601T103000Z", "END:VALARM");
        equal(sent(after, moved(after, start, start, "UTC", false)), event("DTSTART:20260602T120000Z", "BEGIN:VALARM",
                "ACTION:DISPLAY", "TRIGGER;VALUE=DATE-TIME:20260602T123000Z", "END:VALARM"));
    }

    // ------------------------------------------------------------ guests

    private static EventMapper.Guest guest(String email, String name, int status) {
        return new EventMapper.Guest(email, name, Attendees.RELATIONSHIP_ATTENDEE, Attendees.TYPE_REQUIRED, status);
    }

    private static void guests() throws Exception {
        String text = event("DTSTAMP:20260101T000000Z", "DTSTART:20260601T100000Z", "DTEND:20260601T110000Z");
        EventMapper.Unit unit = phone(text);
        unit.rows.get(0).guests.add(new EventMapper.Guest("Owner@example.com", "", Attendees.RELATIONSHIP_ORGANIZER,
                Attendees.TYPE_REQUIRED, Attendees.ATTENDEE_STATUS_ACCEPTED));
        unit.rows.get(0).guests.add(guest("kim@example.com", "Kim, E.", Attendees.ATTENDEE_STATUS_NONE));
        unit.rows.get(0).guests.add(new EventMapper.Guest("lee@example.com", null, Attendees.RELATIONSHIP_ATTENDEE,
                Attendees.TYPE_OPTIONAL, Attendees.ATTENDEE_STATUS_INVITED));
        unit.rows.get(0).guests.add(guest("no address", "Nobody", 0));
        String invited = sent(text, unit);
        equal(ContentLines.parse(invited, "VCALENDAR").root.blocks("VEVENT").get(0).lines().size(), 8);
        equal(invited.replace("\r\n ", ""), event("DTSTAMP:20260101T000000Z", "DTSTART:20260601T100000Z", "DTEND:20260601T110000Z",
                "ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=ACCEPTED:mailto:owner@example.com",
                "ATTENDEE;CN=\"Kim, E.\";CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION;RSVP=TRUE:mailto:kim@example.com",
                "ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=OPT-PARTICIPANT;PARTSTAT=NEEDS-ACTION;RSVP=TRUE:mailto:lee@example.com",
                "ORGANIZER:mailto:owner@example.com"));

        // Answers of others aren't the phone's to change, and stay when somebody else is removed.
        String answered = swap(invited.replace("\r\n ", ""), "PARTSTAT=NEEDS-ACTION;RSVP=TRUE:mailto:lee", "PARTSTAT=DECLINED;X-A=1:mailto:lee");
        unit = phone(answered);
        unit.rows.get(0).guests.set(2, new EventMapper.Guest("lee@example.com", "", 1, Attendees.TYPE_OPTIONAL, 1));
        equal(sent(answered, unit), answered);
        unit.rows.get(0).guests.remove(1);
        equal(sent(answered, unit).replace("\r\n ", ""), swap(answered,
                "ATTENDEE;CN=\"Kim, E.\";CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION;RSVP=TRUE:mailto:kim@example.com\r\n",
                ""));
        // A new time is a new arrangement; a new title isn't.
        long start = at("UTC", 2026, 6, 2, 12, 0);
        String later = sent(answered, moved(answered, start, start + 3_600_000L, "UTC", false));
        check(later.contains("SEQUENCE:1\r\n") && later.contains("DTSTAMP:20261220T120000Z"), later);
        check(!sent(answered, with(answered, Events.TITLE, "x")).contains("SEQUENCE"), "only a title");
        // Cancelling one occurrence is, too.
        String often = swap(answered, "DTEND:20260601T110000Z", "DTEND:20260601T110000Z\r\nSEQUENCE:4\r\nRRULE:FREQ=DAILY");
        unit = phone(often);
        cancel(unit, at("UTC", 2026, 6, 3, 10, 0));
        check(sent(often, unit).contains("SEQUENCE:5\r\n"), "cancelled");

        // Somebody else's invitation: only the own answer goes out, and the sequence is theirs.
        String theirs = event("DTSTAMP:20260101T000000Z", "DTSTART:20260601T100000Z", "SEQUENCE:3",
                "RRULE:FREQ=DAILY;COUNT=9", "ORGANIZER:mailto:robin@example.com",
                "ATTENDEE;PARTSTAT=ACCEPTED:mailto:robin@example.com",
                "ATTENDEE;CN=Me;PARTSTAT=NEEDS-ACTION;RSVP=TRUE:MAILTO:Owner@Example.com");
        unit = phone(theirs);
        unit.rows.get(0).guests.set(1, guest("owner@example.com", "Me", Attendees.ATTENDEE_STATUS_ACCEPTED));
        equal(mapper().changes(mapper().fingerprint(phone(theirs)), unit).toString(), "[reply]");
        equal(sent(theirs, unit), swap(theirs, "PARTSTAT=NEEDS-ACTION", "PARTSTAT=ACCEPTED"));
        // The answer for a single occurrence.
        unit = phone(theirs);
        EventMapper.Row once = exception(unit, at("UTC", 2026, 6, 3, 10, 0));
        once.guests.set(1, guest("owner@example.com", "Me", Attendees.ATTENDEE_STATUS_DECLINED));
        String declined = sent(theirs, unit);
        check(declined.contains("RECURRENCE-ID:20260603T100000Z") && declined.contains("PARTSTAT=DECLINED")
                && !declined.contains("SEQUENCE:4"), declined);

        // An owner without an address can't invite anybody. The guests are still noted.
        EventMapper nameless = new EventMapper(DavTests.ZONE, "someone");
        unit = nameless.toPhone(text);
        EventMapper.Unit before = nameless.toPhone(text);
        unit.rows.get(0).guests.add(guest("kim@example.com", "", 0));
        String noted = DavTests.merged(nameless, text, unit, nameless.changes(nameless.fingerprint(before), unit), NOW);
        check(noted.contains("mailto:kim@example.com") && !noted.contains("ORGANIZER"), noted);
        check(nameless.hasGuests(unit) && !nameless.hasGuests(before), "guests");
        // The server writes to guests only about events the owner hosts, and only from the owner's address.
        check(nameless.cannotInvite(unit) && !nameless.writesToGuests(unit), "no address to write from");
        check(!nameless.cannotInvite(before) && !nameless.writesToGuests(before), "nobody to write to");
        EventMapper.Unit hosted = phone(text);
        hosted.rows.get(0).guests.add(guest("kim@example.com", "", 0));
        check(mapper().writesToGuests(hosted) && !mapper().cannotInvite(hosted), "hosted");
        check(!mapper().writesToGuests(phone(theirs)) && !mapper().cannotInvite(phone(theirs)), "somebody else's");

        // The server notes down whom it couldn't write to. What it said about others before is no news.
        String[] failed = {"ATTENDEE;CN=Kim;SCHEDULE-STATUS=5.0:mailto:kim@example.com",
                "ATTENDEE;SCHEDULE-STATUS=3.7:mailto:lee@example.com",
                "ATTENDEE;CN=Max;SCHEDULE-STATUS=1.2:mailto:max@example.com", "RECURRENCE-ID:20260602T100000Z"};
        String mails = event("DTSTART:20260601T100000Z", failed[0], failed[1], failed[2]);
        equal(EventMapper.unreached("", mails).toString(), "[Kim, lee@example.com]");
        equal(EventMapper.unreached(event("DTSTART:20260601T100000Z", failed[0]), mails).toString(), "[lee@example.com]");
        equal(EventMapper.unreached(mails.replace("SCHEDULE-STATUS=5.0", "PARTSTAT=ACCEPTED"), mails).toString(), "[Kim]");
        equal(EventMapper.unreached(mails, mails).toString(), "[]");
        equal(EventMapper.unreached(mails, event("DTSTART:20260601T100000Z", failed[3], failed[0])).toString(), "[Kim]");
        equal(EventMapper.unreached(mails, "no calendar").toString(), "[]");
    }

    // ------------------------------------------------------------ new events

    static EventMapper.Unit made(Object... values) {
        EventMapper.Unit unit = new EventMapper.Unit();
        EventMapper.Row row = new EventMapper.Row("");
        row.values.put(Events.ORGANIZER, "owner@example.com");
        for (int i = 0; i < values.length; i += 2) {
            row.values.put((String) values[i], values[i + 1]);
        }
        unit.rows.add(row);
        return unit;
    }

    private static void created() throws Exception {
        long start = at("Europe/Vienna", 2026, 12, 24, 18, 0);
        EventMapper.Unit unit = made(Events.TITLE, "Dinner", Events.DTSTART, start, Events.DTEND, start + 7_200_000L,
                Events.EVENT_TIMEZONE, "Europe/Vienna", Events.EVENT_LOCATION, "At home");
        unit.rows.get(0).reminders.add(new EventMapper.Reminder(10, 1));
        String definition = new ContentLines.Document(TimeZones.definition("Europe/Vienna", ZoneId.of("Europe/Vienna"),
                LocalDateTime.of(2026, 12, 24, 18, 0))).text();
        equal(DavTests.made(mapper(), unit, "new-1", NOW), "BEGIN:VCALENDAR\r\nVERSION:2.0\r\n"
                + "PRODID:-//System Manager//Calendar sync//EN\r\nCALSCALE:GREGORIAN\r\n" + definition
                + crlf("BEGIN:VEVENT", "UID:new-1", "DTSTAMP:20261220T120000Z", "CREATED:20261220T120000Z",
                "LAST-MODIFIED:20261220T120000Z", "DTSTART;TZID=Europe/Vienna:20261224T180000", "SUMMARY:Dinner",
                "LOCATION:At home", "DTEND;TZID=Europe/Vienna:20261224T200000", "BEGIN:VALARM", "ACTION:DISPLAY",
                "TRIGGER:-PT10M", "DESCRIPTION:Reminder", "END:VALARM", "END:VEVENT", "END:VCALENDAR"));
        // All day, with nothing but a date. Zones Android doesn't know are UTC to it.
        long day = at("UTC", 2026, 12, 25, 0, 0);
        check(DavTests.made(mapper(), made(Events.DTSTART, day, Events.DTEND, day + 86_400_000L, Events.ALL_DAY, 1L,
                Events.EVENT_TIMEZONE, "UTC"), "u", NOW).contains("DTSTART;VALUE=DATE:20261225\r\nEND:VEVENT"), "all day");
        check(DavTests.made(mapper(), made(Events.DTSTART, day, Events.DTEND, day, Events.EVENT_TIMEZONE, "Mars/Base"), "u", NOW)
                .contains("DTSTART:20261225T000000Z"), "unknown zone");
        // A series with everything that can happen to it before its first sync.
        unit = made(Events.TITLE, "Run", Events.DTSTART, start, Events.DURATION, "PT1H", Events.EVENT_TIMEZONE,
                "Europe/Vienna", Events.RRULE, "FREQ=DAILY;COUNT=10");
        cancel(unit, start + 86_400_000L);
        exception(unit, start + 2 * 86_400_000L).values.put(Events.TITLE, "Long run");
        String series = DavTests.made(mapper(), unit, "new-2", NOW);
        check(series.contains("EXDATE;TZID=Europe/Vienna:20261225T180000"), series);
        EventMapper.Unit again = phone(series);
        equal(again.rows.size(), 2);
        equal(again.rows.get(1).string(Events.TITLE), "Long run");
        equal(again.rows.get(1).string(Events.UID_2445), "new-2");
        equal(mapper().uid(again), "new-2");
        // An invitation somebody added on the phone keeps the one who sent it.
        unit = made(Events.DTSTART, start, Events.DTEND, start, Events.EVENT_TIMEZONE, "Europe/Vienna");
        unit.rows.get(0).values.put(Events.ORGANIZER, "robin@example.com");
        unit.rows.get(0).guests.add(guest("robin@example.com", "", 1));
        unit.rows.get(0).guests.add(guest("owner@example.com", "", 4));
        String invitation = DavTests.made(mapper(), unit, "u", NOW).replace("\r\n ", "");
        check(invitation.contains("ORGANIZER:mailto:robin@example.com"), invitation);
        check(invitation.contains("PARTSTAT=TENTATIVE;RSVP=TRUE:mailto:owner@example.com"), invitation);
        equal(mapper().rename(series, "other").replace("UID:other", "UID:new-2"), series);
    }

    // ------------------------------------------------------------ changes on both sides

    private static Set<String> set(String... names) {
        return new LinkedHashSet<>(Arrays.asList(names));
    }

    private static void combining() throws Exception {
        String base = WEEKLY;
        Fingerprint known = mapper().fingerprint(phone(base));
        // A title here, a place there: both stay.
        String theirs = swap(base, "SUMMARY:Choir\r\n", "SUMMARY:Choir\r\nLOCATION:Hall\r\nX-NEW:1\r\n");
        EventMapper.Unit mine = with(base, Events.TITLE, "Singing");
        EventMapper.Unit there = phone(theirs);
        Set<String> changes = mapper().changes(known, mine);
        Set<String> foreign = mapper().changes(known, there);
        equal(changes.toString(), "[title]");
        equal(foreign.toString(), "[place]");
        equal(mapper().clashes(changes, foreign, mine, there), Collections.emptySet());
        equal(DavTests.merged(mapper(), theirs, mine, changes, NOW), swap(theirs, "SUMMARY:Choir\r\n", "SUMMARY:Singing\r\n"));
        // A new occurrence here takes over what was changed there for all.
        mine = phone(base);
        exception(mine, at("Europe/Vienna", 2026, 4, 16, 14, 0)).values.put(Events.TITLE, "Concert");
        String merged = DavTests.merged(mapper(), theirs, mine, mapper().changes(known, mine), NOW);
        equal(phone(merged).row("20260416T120000Z").string(Events.EVENT_LOCATION), "Hall");
        equal(phone(merged).row("20260416T120000Z").string(Events.TITLE), "Concert");

        String[][] cases = {
                // what changed here, what changed there, what clashes
                {"title", "title", "title"},
                {"title place", "title notes", "title"},
                {"time", "repeats", "time"},
                {"time repeats title", "time", "time repeats"},
                {"title@20260129T130000Z", "time", "title@20260129T130000Z"},
                {"title@20260129T130000Z", "title", ""},
                {"title@20260129T130000Z", "title@20260129T130000Z place@20260129T130000Z", "title@20260129T130000Z"},
                {"title@20260129T130000Z", "title@20260205T130000Z", ""},
                {"title@20260129T130000Z", "skip@20260129T130000Z", "title@20260129T130000Z"},
                {"skip@20260129T130000Z", "title@20260129T130000Z", "skip@20260129T130000Z"},
                {"title@20260409T120000Z", "own@20260409T120000Z", "title@20260409T120000Z"},
                {"repeats", "title@20260409T120000Z", "repeats"},
                {"time", "title@20260409T120000Z", ""},
                {"guests", "answers", ""},
                {"reminders", "guests answers title", ""}};
        for (String[] one : cases) {
            Set<String> found = mapper().clashes(set(one[0].split(" ")), set(one[1].split(" ")), phone(base), phone(base));
            equal(found, one[2].isEmpty() ? Collections.emptySet() : set(one[2].split(" ")));
        }
        // Where it happens only once from now on, it doesn't matter who has cancelled an occurrence.
        EventMapper.Unit once = phone(base);
        once.row("").values.put(Events.RRULE, null);
        // It still has an extra date of its own.
        equal(mapper().clashes(set("repeats", "skips"), set("skips"), once, phone(base)), set("skips"));
        once.row("").values.put(Events.RDATE, null);
        equal(mapper().clashes(set("repeats", "skips"), set("skips", "skip@20260205T130000Z"), once, phone(base)),
                Collections.emptySet());
        equal(mapper().clashes(set("repeats", "skips"), set("skips", "time"), once, phone(base)), set("repeats", "skips"));
        equal(mapper().clashes(set("repeats", "skips"), set("title@20260205T130000Z"), once, phone(base)),
                set("repeats", "skips"));
        // Android keeps the dates left out when an app has a series take place only once. They mean nothing
        // then, and they are not what is taken over as the dates left out.
        String daily = event("DTSTART:20261201T090000Z", "DTEND:20261201T100000Z", "RRULE:FREQ=DAILY;COUNT=10",
                "SUMMARY:Run");
        EventMapper.Unit single = phone(daily);
        single.row("").values.put(Events.RRULE, null);
        single.row("").values.put(Events.DURATION, null);
        single.row("").values.put(Events.DTEND, single.row("").number(Events.DTSTART) + 3_600_000L);
        single.row("").values.put(Events.EXDATE, "20261203T090000Z");
        equal(mapper().changes(mapper().fingerprint(phone(daily)), single), set("repeats"));
        EventMapper.Unit back = mapper().combine(single, phone(daily), set("repeats", "skips"));
        equal(mapper().changes(mapper().fingerprint(phone(daily)), back), Collections.emptySet());
        EventMapper.Unit skipping = phone(swap(daily, "SUMMARY:Run", "EXDATE:20261205T090000Z\r\nSUMMARY:Run"));
        equal(mapper().differing(set("skips"), single, skipping), set("skips"));
        EventMapper.Unit kept = mapper().combine(skipping, single, set("skips"));
        equal(mapper().changes(mapper().fingerprint(phone(daily)), kept), Collections.emptySet());
        // Left out there by a date instead of a cancelled occurrence.
        EventMapper.Unit gone = phone(swap(base, "EXDATE;TZID=Europe/Vienna:20260122T140000",
                "EXDATE;TZID=Europe/Vienna:20260129T140000,20260122T140000"));
        equal(mapper().clashes(set("title@20260129T130000Z"), set("skips"), phone(base), gone).toString(),
                "[title@20260129T130000Z]");
        // Nothing to send where the server has it already, however it says so.
        mine = phone(base);
        cancel(mine, at("Europe/Vienna", 2026, 1, 29, 14, 0));
        equal(mapper().unsaved(mapper().changes(known, mine), mine, gone), Collections.emptySet());
        equal(mapper().unsaved(mapper().changes(known, mine), mine, phone(base)).toString(), "[skip@20260129T130000Z]");
        // What only disappeared from the phone was never deleted there.
        mine = phone(base);
        mine.rows.remove(1);
        equal(mapper().unsaved(mapper().changes(known, mine), mine, phone(base)), Collections.emptySet());
        check(mapper().regroups(set("title@20260129T130000Z"), phone(base)), "fetched again");
        check(mapper().regroups(set("time"), phone(base)), "fetched again");
        check(!mapper().regroups(set("title"), phone(base)), "nothing to fetch");
        check(mapper().confidential(event("DTSTART:20260601T100000Z", "CLASS:Confidential")), "confidential");
        check(!mapper().confidential(base), "not confidential");
    }

    private static void refused() throws Exception {
        // A change to something the phone doesn't have.
        EventMapper.Unit missing = phone(WEEKLY);
        missing.rows.remove(0);
        for (Object[] one : new Object[][]{{missing, "title"}, {phone(WEEKLY), "title@20260416T120000Z"}}) {
            try {
                DavTests.merged(mapper(), WEEKLY, (EventMapper.Unit) one[0], Collections.singleton((String) one[1]), NOW);
                check(false, "accepted " + one[1]);
            } catch (DavFormat.UnwritableException expected) {
                check(true, "");
            }
        }
        String uninvited = event("DTSTART:20260601T100000Z", "ORGANIZER:mailto:robin@example.com");
        EventMapper.Unit answer = phone(uninvited);
        answer.rows.get(0).guests.add(guest("owner@example.com", "", 1));
        try {
            DavTests.merged(mapper(), uninvited, answer, Collections.singleton(EventMapper.REPLY), NOW);
            check(false, "answered without an invitation");
        } catch (DavFormat.UnwritableException expected) {
            check(true, "");
        }
    }

    // ------------------------------------------------------------ anything at all

    /** The names of all occurrences of a series, counted one by one. Good for the rules these tests use. */
    static Set<String> expand(EventMapper.Row series) {
        EventMapper.Span span = EventMapper.span(series);
        ZoneId zone = span.allDay ? ZoneOffset.UTC : ZoneId.of(span.zone);
        LocalDateTime start = TimeZones.local(span.start, zone);
        Set<Long> times = new TreeSet<>(EventMapper.times(series, Events.RDATE));
        times.add(TimeZones.millis(start, zone));
        for (String rule : series.string(Events.RRULE).split("\n")) {
            int count = rule.isEmpty() ? 0 : 500;
            long until = Long.MAX_VALUE;
            for (String part : rule.split(";")) {
                if (part.startsWith("COUNT=")) {
                    count = Integer.parseInt(part.substring(6));
                } else if (part.startsWith("UNTIL=")) {
                    until = EventMapper.occurrenceMillis(part.substring(6));
                }
            }
            for (int i = 0; i < count; i++) {
                long time = TimeZones.millis(start.plusDays(i * (rule.contains("=WEEKLY") ? 7 : 1)), zone);
                if (time <= until) {
                    times.add(time);
                }
            }
        }
        Set<String> out = new TreeSet<>();
        for (Long time : times) {
            out.add(EventMapper.occurrenceKey(time, span.allDay));
        }
        return out;
    }

    /**
     * The occurrences with details of their own that don't belong to their series. Now and then a
     * server has such a one, but the app must never make one up.
     */
    static Set<String> phantoms(EventMapper.Unit unit) {
        Set<String> out = new TreeSet<>();
        for (EventMapper.Row row : unit.rows) {
            if (!row.occurrence.isEmpty()) {
                out.add(row.occurrence);
            }
        }
        if (!out.isEmpty() && unit.row("") != null) {
            out.removeAll(EventMapper.repeats(unit.row("")) ? expand(unit.row("")) : Collections.<String>emptySet());
        }
        return out;
    }

    private static final String[] ZONES = {"Europe/Vienna", "America/New_York", "Asia/Tokyo", "UTC", "Australia/Sydney"};
    private static final String[] WORDS = {"Lunch", "a, b; c", "Zürich \\ Bern", "line\nbreak", "😀 emoji", "", "x"};

    /** A text with about everything servers have in store. */
    static String text(Random random) {
        boolean allDay = random.nextInt(4) == 0;
        String zone = ZONES[random.nextInt(3)];
        LocalDateTime start = LocalDateTime.of(2026, 1 + random.nextInt(12), 1 + random.nextInt(28),
                allDay ? 0 : 5 + random.nextInt(14), random.nextInt(4) * 15);
        int form = random.nextInt(4);
        List<String> lines = new ArrayList<>(Arrays.asList("DTSTAMP:20260101T000000Z", "X-UNKNOWN;A=1:" + random.nextInt(99)));
        if (random.nextBoolean()) {
            lines.add("LAST-MODIFIED:20260101T000000Z");
        }
        lines.add(time("DTSTART", start, zone, allDay, form));
        int length = 1 + random.nextInt(3);
        int ending = random.nextInt(3);
        if (ending == 0) {
            lines.add(time("DTEND", allDay ? start.plusDays(length) : start.plusHours(length), zone, allDay, form));
        } else if (ending == 1) {
            lines.add("DURATION:" + (allDay ? "P" + length + "D" : "PT" + length + "H"));
        }
        for (String name : new String[]{"SUMMARY", "LOCATION", "DESCRIPTION"}) {
            if (random.nextInt(3) > 0) {
                lines.add(name + ":" + ContentLines.escape(WORDS[random.nextInt(WORDS.length)]));
            }
        }
        if (random.nextInt(4) == 0) {
            lines.add("CATEGORIES:One,Two");
            lines.add("CLASS:PRIVATE");
            lines.add("TRANSP:TRANSPARENT");
        }
        boolean hosted = random.nextInt(4) == 0;
        if (hosted) {
            lines.add("ORGANIZER:mailto:" + (random.nextBoolean() ? "owner" : "robin") + "@example.com");
            lines.add("ATTENDEE;PARTSTAT=ACCEPTED:mailto:owner@example.com");
            lines.add("ATTENDEE;CN=Kim;PARTSTAT=TENTATIVE;RSVP=TRUE:mailto:kim@example.com");
            lines.add("SEQUENCE:2");
        }
        boolean repeats = random.nextBoolean();
        List<String> others = new ArrayList<>();
        if (repeats) {
            int step = random.nextBoolean() ? 1 : 7;
            int lasts = random.nextInt(4);
            LocalDateTime until = start.plusDays(30 * step);
            lines.add("RRULE:FREQ=" + (step == 1 ? "DAILY" : "WEEKLY") + (lasts == 0 ? ";COUNT=40" : lasts > 1 ? ""
                    : ";UNTIL=" + (allDay ? EventMapper.day(until.toLocalDate()) : form == 1
                    ? EventMapper.localText(until) : EventMapper.utc(TimeZones.millis(until, ZoneId.of(zone))))));
            if (random.nextBoolean()) {
                lines.add(time("EXDATE", start.plusDays(3 * step), zone, allDay, form));
            }
            if (random.nextInt(4) == 0) {
                // In another form than the start, as some programs do.
                lines.add(time("RDATE", start.plusDays(1).plusHours(allDay ? 0 : 2), zone, allDay, 0));
                lines.add(time("EXDATE", start.plusDays(4 * step), zone, allDay, random.nextInt(3)));
            }
            for (int i = random.nextInt(3); i > 0; i--) {
                LocalDateTime instance = start.plusDays((4 + i) * step);
                others.addAll(Arrays.asList("END:VEVENT", "BEGIN:VEVENT", "UID:x", "DTSTAMP:20260101T000000Z",
                        time("RECURRENCE-ID", instance, zone, allDay, form),
                        time("DTSTART", allDay ? instance : instance.plusMinutes(30), zone, allDay, form),
                        "SUMMARY:own " + i, "X-OWN:" + i));
            }
        }
        for (int i = random.nextInt(3); i > 0; i--) {
            lines.addAll(Arrays.asList("BEGIN:VALARM", "ACTION:" + (i == 1 ? "EMAIL" : "DISPLAY"),
                    i == 1 ? "TRIGGER;RELATED=START:-PT" + i + "H" : "TRIGGER;RELATED=END:-PT5H", "X-ALARM:" + i,
                    "END:VALARM"));
        }
        lines.addAll(others);
        return event(lines.toArray(new String[0]));
    }

    private static String time(String name, LocalDateTime time, String zone, boolean allDay, int form) {
        String local = EventMapper.localText(time);
        return allDay ? name + ";VALUE=DATE:" + local.substring(0, 8)
                : form == 0 ? name + ":" + EventMapper.utc(TimeZones.millis(time, ZoneId.of(zone)))
                : form == 1 ? name + ":" + local : name + ";TZID=" + zone + ":" + local;
    }

    /** One thing a calendar app can do to an event. Returns a word for it. */
    static String edit(EventMapper.Unit unit, Random random) {
        EventMapper.Row main = unit.row("");
        EventMapper.Span span = EventMapper.span(main);
        boolean repeats = EventMapper.repeats(main);
        int what = random.nextInt(12);
        EventMapper.Row any = unit.rows.get(random.nextInt(unit.rows.size()));
        if (any.cancelled()) {
            any = main;
        }
        switch (what) {
            case 0:
                any.values.put(Events.TITLE, WORDS[random.nextInt(WORDS.length)]);
                return "title";
            case 1:
                any.values.put(Events.EVENT_LOCATION, WORDS[random.nextInt(WORDS.length)]);
                any.values.put(Events.DESCRIPTION, WORDS[random.nextInt(WORDS.length)]);
                return "place and notes";
            case 2:
                any.reminders.clear();
                for (int i = random.nextInt(3); i > 0; i--) {
                    any.reminders.add(new EventMapper.Reminder(random.nextInt(5) * 15, random.nextInt(4)));
                }
                return "reminders";
            case 3: {
                // Later by some minutes or days, as when dragged.
                long by = span.allDay ? random.nextInt(5) * 86_400_000L : (random.nextInt(200) - 60) * 900_000L;
                place(main, span.start + by, span.end - span.start, span.zone, span.allDay);
                return "moved";
            }
            case 4:
                place(main, span.start, span.allDay ? 2 * 86_400_000L : random.nextInt(10) * 1_800_000L, span.zone,
                        span.allDay);
                return "length";
            case 5: {
                if (span.allDay) {
                    long start = TimeZones.millis(TimeZones.local(span.start, ZoneOffset.UTC).withHour(9),
                            ZoneId.of("Europe/Vienna"));
                    place(main, start, 3_600_000L, "Europe/Vienna", false);
                    return "no longer all day";
                }
                if (random.nextBoolean()) {
                    LocalDateTime local = TimeZones.local(span.start, ZoneId.of(span.zone)).withHour(0).withMinute(0);
                    place(main, TimeZones.millis(local, ZoneOffset.UTC), 86_400_000L, "UTC", true);
                    return "all day";
                }
                place(main, span.start, span.end - span.start, ZONES[random.nextInt(ZONES.length)], false);
                return "another zone";
            }
            case 6:
                if (!repeats) {
                    main.values.put(Events.RRULE, "FREQ=WEEKLY;COUNT=4");
                } else {
                    main.values.put(Events.RRULE, random.nextBoolean() ? null : "FREQ=DAILY;UNTIL="
                            + EventMapper.utc(span.start + 10 * 86_400_000L - 1000L));
                }
                place(main, span.start, span.end - span.start, span.zone, span.allDay);
                return "repeats";
            case 7:
            case 8:
            case 9: {
                if (!repeats || !main.string(Events.RRULE).startsWith("FREQ=")) {
                    main.values.put(Events.AVAILABILITY, (long) random.nextInt(2));
                    return "busy";
                }
                ZoneId zone = span.allDay ? ZoneOffset.UTC : ZoneId.of(span.zone);
                int step = main.string(Events.RRULE).contains("WEEKLY") ? 7 : 1;
                long instance = TimeZones.millis(TimeZones.local(span.start, zone).plusDays(step * (1 + random.nextInt(2))), zone);
                String key = EventMapper.occurrenceKey(instance, span.allDay);
                if (unit.row(key) != null || EventMapper.times(main.string(Events.EXDATE)).contains(instance)) {
                    return "nothing";
                }
                if (what == 7) {
                    cancel(unit, instance);
                    return "cancelled " + key;
                }
                EventMapper.Row row = exception(unit, instance);
                row.values.put(Events.TITLE, "one " + random.nextInt(9));
                if (what == 9 && !span.allDay) {
                    row.values.put(Events.DTSTART, instance + 1_800_000L);
                    row.values.put(Events.DTEND, instance + 5_400_000L);
                }
                return "changed " + key;
            }
            case 10: {
                EventMapper.Row last = unit.rows.get(unit.rows.size() - 1);
                if (last.occurrence.isEmpty()) {
                    main.values.put(Events.ACCESS_LEVEL, (long) Events.ACCESS_PRIVATE);
                    return "private";
                }
                last.values.put(Events.STATUS, (long) Events.STATUS_CANCELED);
                return "cancelled a changed one";
            }
            default:
                if (EventMapper.find(any.guests, "lee@example.com") == null) {
                    any.guests.add(guest("lee@example.com", "Lee", 0));
                } else {
                    any.guests.remove(EventMapper.find(any.guests, "lee@example.com"));
                }
                return "guests";
        }
    }

    private static void place(EventMapper.Row row, long start, long length, String zone, boolean allDay) {
        boolean repeats = EventMapper.repeats(row);
        row.values.put(Events.DTSTART, start);
        row.values.put(Events.DTEND, repeats ? null : start + length);
        row.values.put(Events.DURATION, !repeats ? null : "P" + length / 1000L + "S");
        row.values.put(Events.EVENT_TIMEZONE, zone);
        row.values.put(Events.EVENT_END_TIMEZONE, null);
        row.values.put(Events.ALL_DAY, allDay ? 1L : 0L);
    }

    private static void random() throws Exception {
        int written = 0;
        int nowhere = 0;
        int rounds = Integer.getInteger("rounds", 20000);
        for (int round = 0; round < rounds; round++) {
            Random random = DavTests.random(round + Integer.getInteger("seed", 0));
            String text = text(random);
            EventMapper.Unit unit = phone(text);
            Fingerprint known = mapper().fingerprint(unit);
            List<String> edits = new ArrayList<>();
            for (int i = 1 + random.nextInt(3); i > 0; i--) {
                edits.add(edit(unit, random));
            }
            Set<String> changes = mapper().unsaved(mapper().changes(known, unit), unit, phone(text));
            Set<String> homeless = new TreeSet<>();
            String out;
            try {
                out = mapper().merge(text, unit, changes, NOW, homeless);
            } catch (DavFormat.UnwritableException e) {
                throw new AssertionError("round " + round + " " + edits + " " + changes + ": " + e.getMessage() + "\n" + text);
            }
            written += out.equals(text) ? 0 : 1;
            EventMapper.Unit after = phone(out);
            check(phantoms(after).size() <= phantoms(phone(text)).size(), "round " + round + " " + edits + " makes "
                    + phantoms(after) + " up\n" + text + out);
            // An occurrence only has no place when the series doesn't have it, whether it was changed
            // before the series was moved or after. Who cancels such a one needn't hear of it.
            Set<String> placed = new TreeSet<>(changes);
            for (String occurrence : EventMapper.occurrences(changes)) {
                Set<String> all = EventMapper.repeats(after.row("")) ? expand(after.row("")) : Collections.<String>emptySet();
                boolean real = phone(text).row(occurrence) != null || all.contains(occurrence)
                        || !same(start(text), start(out)) && all.contains(EventMapper.occurrenceKey(
                        new EventMapper.Shift(start(text), start(out)).of(EventMapper.occurrenceMillis(occurrence))));
                boolean quiet = unit.row(occurrence).cancelled() || changes.contains(EventMapper.REPEATS);
                for (String group : EventMapper.groups(changes, occurrence)) {
                    boolean missing = homeless.contains(group + "@" + occurrence);
                    check(missing ? !real && !quiet : real || quiet, "round " + round + " " + edits + " " + changes
                            + " without a place: " + homeless + "\n" + text + out);
                    if (!real) {
                        placed.remove(group + "@" + occurrence);
                        nowhere++;
                    }
                }
            }
            if (out.equals(text) != placed.isEmpty()) {
                throw new AssertionError("round " + round + " " + edits + " " + changes + " written as\n" + out);
            }
            // What the app doesn't know about is all still there, once for each event that is left.
            check(out.contains("X-UNKNOWN;A=1:"), "round " + round);
            for (String group : EventMapper.groups(changes, "")) {
                if (!group.equals(EventMapper.SKIPS) || EventMapper.occurrences(changes).isEmpty()) {
                    equal(mapper().content(after.row(""), group), mapper().content(unit.row(""), group));
                }
            }
            // Sending the same again finds nothing to do, unless occurrences have moved.
            if (!mapper().regroups(changes, unit)) {
                equal(mapper().unsaved(changes, unit, after), Collections.emptySet());
                equal(DavTests.merged(mapper(), out, unit, changes, NOW + 1000L), out);
            }
            // And the same event made on the phone comes out as it went in.
            for (EventMapper.Row row : unit.rows) {
                if (row.cancelled() || !row.occurrence.isEmpty()) {
                    continue;
                }
                EventMapper.Unit alone = new EventMapper.Unit();
                alone.rows.add(row);
                EventMapper.Unit born;
                try {
                    born = phone(DavTests.made(mapper(), alone, "u", NOW));
                } catch (DavFormat.UnwritableException e) {
                    throw new AssertionError("round " + round + " " + edits + ": " + e.getMessage() + "\n" + row.values
                            + "\n" + text);
                }
                Set<String> lost = mapper().changes(mapper().fingerprint(alone), born);
                lost.removeAll(new TreeSet<>(Arrays.asList(EventMapper.COLOR, EventMapper.ANSWERS)));
                if (!lost.isEmpty()) {
                    throw new AssertionError("round " + round + " " + edits + " lost " + lost + "\n" + text);
                }
            }
        }
        check(written > rounds / 2, "too few of them changed anything: " + written);
        check(nowhere < rounds / 50, "too many without a place: " + nowhere);
    }

    private static boolean same(EventMapper.Moment one, EventMapper.Moment other) {
        return one.date == other.date && one.local.equals(other.local) && one.zoneId().equals(other.zoneId());
    }

    private static EventMapper.Moment start(String text) throws Exception {
        EventMapper.Span span = EventMapper.span(phone(text).row(""));
        ZoneId zone = span.allDay ? ZoneOffset.UTC : ZoneId.of(span.zone);
        return new EventMapper.Moment(span.allDay, TimeZones.local(span.start, zone), zone);
    }
}
