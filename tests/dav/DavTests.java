package com.jpitsg.sysman;

import android.provider.CalendarContract.Events;
import android.provider.ContactsContract.CommonDataKinds.Email;
import android.provider.ContactsContract.CommonDataKinds.Event;
import android.provider.ContactsContract.CommonDataKinds.Im;
import android.provider.ContactsContract.CommonDataKinds.Organization;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.ContactsContract.CommonDataKinds.Relation;
import android.provider.ContactsContract.CommonDataKinds.StructuredName;
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.GZIPOutputStream;

/** All names, addresses and hosts in here are made up. */
public final class DavTests {
    static final ZoneId ZONE = ZoneId.of("Europe/Vienna");
    private static int checks;

    public static void main(String[] args) throws Exception {
        addresses();
        lines();
        timeZones();
        events();
        contacts();
        EventWritingTests.run();
        ContactWritingTests.run();
        xml();
        http();
        changing();
        SyncTests.run();
        System.out.println("OK, " + checks + " checks");
    }

    /** Puts changes into a text, where all of them have to find a place. */
    static <C> String merged(DavFormat<C> format, String text, C content, Set<String> changes, long now)
            throws Exception {
        Set<String> homeless = new TreeSet<>();
        String out = format.merge(text, content, changes, now, homeless);
        equal(homeless, Collections.emptySet());
        return out;
    }

    static <C> String made(DavFormat<C> format, C content, String uid, long now) throws Exception {
        Set<String> homeless = new TreeSet<>();
        String out = format.create(content, uid, now, homeless);
        equal(homeless, Collections.emptySet());
        return out;
    }

    static void equal(Object actual, Object expected) {
        checks++;
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("expected <" + expected + "> but got <" + actual + ">");
        }
    }

    /** Java's own generator begins almost the same for neighbouring numbers, so these are spread out first. */
    static Random random(int round) {
        return new Random(round * 0x9E3779B97F4A7C15L);
    }

    static void check(boolean condition, String what) {
        checks++;
        if (!condition) {
            throw new AssertionError(what);
        }
    }

    static String crlf(String... lines) {
        return String.join("\r\n", lines) + "\r\n";
    }

    // ------------------------------------------------------------ addresses

    private static void addresses() throws Exception {
        equal(DavUrl.fromTyped("cloud.example.com").toString(), "https://cloud.example.com/");
        equal(DavUrl.fromTyped(" http://cloud.example.com/nextcloud ").toString(), "https://cloud.example.com/nextcloud");
        equal(DavUrl.fromTyped("https://cloud.example.com/nc/index.php/apps/dashboard/").toString(),
                "https://cloud.example.com/nc/");
        equal(DavUrl.fromTyped("cloud.example.com:8443/dav/").toString(), "https://cloud.example.com:8443/dav/");
        equal(DavUrl.fromTyped("ftp://cloud.example.com"), null);
        equal(DavUrl.fromTyped("not a host"), null);
        equal(DavUrl.fromTyped("https://user:secret@cloud.example.com"), null);
        equal(DavUrl.fromTyped(""), null);
        URI base = URI.create("https://cloud.example.com/dav/cal/");
        equal(DavUrl.resolve(base, "/dav/cal/a%40b.ics"), DavUrl.resolve(base, "a@b.ics"));
        equal(DavUrl.resolve(base, "/dav/%63al/x%20y.ics").toString(), "https://cloud.example.com/dav/cal/x%20y.ics");
        equal(DavUrl.resolve(base, "/d/%2f.ics").toString(), "https://cloud.example.com/d/%2F.ics");
        equal(DavUrl.resolve(base, "../x/./y").toString(), "https://cloud.example.com/dav/x/y");
        equal(DavUrl.resolve(base, "https://Other.example.com/p").getHost(), "other.example.com");
        equal(DavUrl.fileName(DavUrl.child(base, "ü.ics")), "%C3%BC.ics");
        equal(DavUrl.shownHost(URI.create("https://cloud.example.com:443/")), "cloud.example.com");
        equal(CalendarAddress.email("MAILTO:Alex%2Btest@Example.com"), "alex+test@example.com");
        equal(CalendarAddress.email("urn:uuid:1234"), "");
        equal(CalendarAddress.email("/principals/users/alex/"), "");
    }

    // ------------------------------------------------------------ lines

    private static void lines() throws Exception {
        String odd = "BEGIN:VCARD\r\nVERSION:3.0\nX-ODD;A=\"x;y:z\",b:va\r\n l\r\n\tue\r\n\r\nno colon here\r\n"
                + "item1.TEL;TYPE=\"home,voice\":+1 555\r\nX-N;LABEL=a^nb^'c^^:1\r\nEND:VCARD\r\n\r\n";
        ContentLines.Document document = ContentLines.parse(odd, "VCARD");
        equal(document.text(), odd);
        ContentLines.Line line = document.root.line("X-ODD");
        equal(line.value(), "value");
        equal(line.param("A"), "x;y:z");
        equal(document.root.line("TEL").group(), "item1");
        equal(document.root.line("TEL").paramList("TYPE"), Arrays.asList("home", "voice"));
        equal(document.root.line("X-N").param("LABEL"), "a\nb\"c^");
        line.setValue("new");
        equal(document.text(), odd.replace("X-ODD;A=\"x;y:z\",b:va\r\n l\r\n\tue\r\n", "X-ODD;A=\"x;y:z\",b:new\r\n"));
        equal(ContentLines.unescape("a\\, b\\; c\\\\ d\\ne\\Nf"), "a, b; c\\ d\ne\nf");
        equal(ContentLines.unescape(ContentLines.escape("a, b; c\\ d\ne")), "a, b; c\\ d\ne");
        equal(ContentLines.split("a\\;b;c;;", ';'), Arrays.asList("a\\;b", "c", "", ""));
        String longLine = "NOTE:" + new String(new char[60]).replace("\0", "é😀x");
        for (String part : ContentLines.fold(longLine, "\r\n").split("\r\n")) {
            check(part.getBytes(StandardCharsets.UTF_8).length <= 75, "folded too long");
        }
        equal(ContentLines.parse("BEGIN:VCARD\r\n" + ContentLines.fold(longLine, "\r\n") + "END:VCARD\r\n", "VCARD")
                .root.line("NOTE").value(), longLine.substring(5));
        for (String bad : new String[]{"", "<html>", "BEGIN:VCARD\r\nFN:x\r\n", "BEGIN:VEVENT\r\nEND:VEVENT\r\n",
                "BEGIN:VCARD\r\nEND:VCALENDAR\r\n"}) {
            try {
                ContentLines.parse(bad, "VCARD");
                check(false, "accepted: " + bad);
            } catch (ContentLines.DamagedException expected) {
                checks++;
            }
        }
        // A copy kept only to put other details back leaves out whole files, but not where to find one.
        String photo = ContentLines.fold("photo;ENCODING=b;TYPE=JPEG:" + new String(new char[5000]).replace("\0", "A"),
                "\r\n");
        String card = crlf("BEGIN:VCARD", "VERSION:3.0", "FN:Kim") + photo
                + crlf("LOGO;VALUE=uri:https://example.com/logo.png", "END:VCARD");
        equal(ContentLines.slim(ContentLines.parse(card, "VCARD")), card.replace(photo, ""));
        String file = ContentLines.fold("ATTACH;ENCODING=BASE64;VALUE=BINARY:"
                + new String(new char[5000]).replace("\0", "B"), "\r\n");
        String calendar = crlf("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a", "ATTACH:https://example.com/a.pdf") + file
                + crlf("END:VEVENT", "END:VCALENDAR");
        equal(ContentLines.slim(ContentLines.parse(calendar, "VCALENDAR")), calendar.replace(file, ""));
    }

    // ------------------------------------------------------------ time zones

    private static void timeZones() throws Exception {
        equal(TimeZones.named("Europe/Vienna").getId(), "Europe/Vienna");
        equal(TimeZones.named("W. Europe Standard Time").getId(), "Europe/Berlin");
        equal(TimeZones.named("Pacific Daylight Time").getId(), "America/Los_Angeles");
        equal(TimeZones.named("/freeassociation.sourceforge.net/Europe/Oslo").getId(), "Europe/Oslo");
        equal(TimeZones.named("/softwarestudio.org/Tzfile/America/Argentina/Salta").getId(), "America/Argentina/Salta");
        equal(TimeZones.named("UTC+5:30").getId(), "GMT+05:30");
        equal(TimeZones.named("GMT-0300").getId(), "GMT-03:00");
        equal(TimeZones.named("Somewhere"), null);
        ContentLines.Block calendar = ContentLines.parse(crlf("BEGIN:VCALENDAR",
                "BEGIN:VTIMEZONE", "TZID:Custom", "BEGIN:STANDARD", "DTSTART:16010101T030000",
                "TZOFFSETFROM:+0200", "TZOFFSETTO:+0100", "RRULE:FREQ=YEARLY;INTERVAL=1;BYDAY=-1SU;BYMONTH=10",
                "END:STANDARD", "BEGIN:DAYLIGHT", "DTSTART:16010101T020000", "TZOFFSETFROM:+0100",
                "TZOFFSETTO:+0200", "RRULE:FREQ=YEARLY;INTERVAL=1;BYDAY=-1SU;BYMONTH=3", "END:DAYLIGHT",
                "END:VTIMEZONE",
                "BEGIN:VTIMEZONE", "TZID:New York-ish", "BEGIN:STANDARD", "DTSTART:20071104T020000",
                "TZOFFSETFROM:-0400", "TZOFFSETTO:-0500", "RRULE:FREQ=YEARLY;BYMONTH=11;BYDAY=1SU", "END:STANDARD",
                "BEGIN:DAYLIGHT", "DTSTART:20070311T020000", "TZOFFSETFROM:-0500", "TZOFFSETTO:-0400",
                "RRULE:FREQ=YEARLY;BYMONTH=3;BYDAY=SU;BYMONTHDAY=8,9,10,11,12,13,14", "END:DAYLIGHT", "END:VTIMEZONE",
                "BEGIN:VTIMEZONE", "TZID:Odd", "BEGIN:STANDARD", "DTSTART:19700101T000000", "TZOFFSETFROM:+0017",
                "TZOFFSETTO:+0017", "END:STANDARD", "END:VTIMEZONE", "END:VCALENDAR"), "VCALENDAR").root;
        LocalDateTime near = LocalDateTime.of(2026, 7, 1, 9, 0);
        equal(TimeZones.find("Custom", calendar, near, ZONE), ZONE);
        ZoneId america = TimeZones.find("New York-ish", calendar, near, ZONE);
        for (int month = 1; month <= 12; month++) {
            LocalDateTime time = LocalDateTime.of(2026, month, 9, 12, 0);
            equal(TimeZones.millis(time, america), TimeZones.millis(time, ZoneId.of("America/New_York")));
        }
        equal(TimeZones.find("Odd", calendar, near, ZONE).getRules().getOffset(near).getTotalSeconds(), 17 * 60);
        equal(TimeZones.find("Missing", calendar, near, ZONE), ZONE);
    }

    // ------------------------------------------------------------ events

    static final String NEXTCLOUD_EVENT = crlf("BEGIN:VCALENDAR", "CALSCALE:GREGORIAN", "VERSION:2.0",
            "PRODID:-//IDN nextcloud.com//Calendar app 3.5.0//EN", "BEGIN:VEVENT", "CREATED:20260102T080000Z",
            "DTSTAMP:20260102T080100Z", "LAST-MODIFIED:20260102T080100Z", "SEQUENCE:2", "UID:event-1@example.com",
            "DTSTART;TZID=Europe/Berlin:20260115T140000", "DTEND;TZID=Europe/Berlin:20260115T153000",
            "STATUS:CONFIRMED", "SUMMARY:Team meeting\\, weekly", "LOCATION:Room 1\\; upstairs",
            "DESCRIPTION:First line\\nSecond line with a rather long text that has to be broken",
            "  somewhere", "CATEGORIES:Work,Other", "ATTACH;FMTTYPE=application/pdf:https://example.com/a.pdf",
            "X-CUSTOM;X=1:keep me", "RRULE:FREQ=WEEKLY;BYDAY=TH;UNTIL=20260430T215959Z",
            "EXDATE;TZID=Europe/Berlin:20260122T140000",
            "ORGANIZER;CN=Robin Example:mailto:robin@example.com",
            "ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION;RSVP=TRUE;CN=Kim Example;LANGUAGE=en;S",
            " CHEDULE-STATUS=1.1:mailto:kim@example.com",
            "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER;RELATED=START:-PT15M", "END:VALARM",
            "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER;RELATED=START:PT1H", "END:VALARM", "END:VEVENT",
            "BEGIN:VEVENT", "UID:event-1@example.com", "DTSTAMP:20260102T080100Z",
            "RECURRENCE-ID;TZID=Europe/Berlin:20260129T140000", "DTSTART;TZID=Europe/Berlin:20260130T100000",
            "DTEND;TZID=Europe/Berlin:20260130T110000", "SUMMARY:Moved once", "SEQUENCE:3", "END:VEVENT",
            "BEGIN:VTIMEZONE", "TZID:Europe/Berlin", "BEGIN:DAYLIGHT", "TZOFFSETFROM:+0100", "TZOFFSETTO:+0200",
            "TZNAME:CEST", "DTSTART:19700329T020000", "RRULE:FREQ=YEARLY;BYMONTH=3;BYDAY=-1SU", "END:DAYLIGHT",
            "BEGIN:STANDARD", "TZOFFSETFROM:+0200", "TZOFFSETTO:+0100", "TZNAME:CET", "DTSTART:19701025T030000",
            "RRULE:FREQ=YEARLY;BYMONTH=10;BYDAY=-1SU", "END:STANDARD", "END:VTIMEZONE", "END:VCALENDAR");

    static String event(String... lines) {
        return "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Example//EN\r\nBEGIN:VEVENT\r\nUID:x\r\n"
                + crlf(lines) + "END:VEVENT\r\nEND:VCALENDAR\r\n";
    }

    static EventMapper.Unit phone(String text) throws Exception {
        return mapper().toPhone(EventMapper.parse(text));
    }

    static EventMapper mapper() {
        return new EventMapper(ZONE, "owner@example.com");
    }

    static long at(String zone, int year, int month, int day, int hour, int minute) {
        return TimeZones.millis(LocalDateTime.of(year, month, day, hour, minute), ZoneId.of(zone));
    }

    private static void events() throws Exception {
        EventMapper.Unit unit = phone(NEXTCLOUD_EVENT);
        EventMapper.Row row = unit.rows.get(0);
        equal(unit.rows.size(), 2);
        equal(row.string(Events.TITLE), "Team meeting, weekly");
        equal(row.string(Events.EVENT_LOCATION), "Room 1; upstairs");
        equal(row.string(Events.DESCRIPTION),
                "First line\nSecond line with a rather long text that has to be broken somewhere");
        equal(row.number(Events.DTSTART), at("Europe/Berlin", 2026, 1, 15, 14, 0));
        equal(row.string(Events.DURATION), "P5400S");
        equal(row.values.get(Events.DTEND), null);
        equal(row.string(Events.EVENT_TIMEZONE), "Europe/Berlin");
        equal(row.string(Events.RRULE), "FREQ=WEEKLY;BYDAY=TH;UNTIL=20260430T215959Z");
        equal(row.string(Events.EXDATE), "20260122T130000Z");
        equal(row.string(Events.ORGANIZER), "robin@example.com");
        equal(row.guests.size(), 1);
        equal(row.guests.get(0).name, "Kim Example");
        equal(row.reminders.toString(), "[15:1]");
        EventMapper.Row moved = unit.rows.get(1);
        equal(moved.occurrence, "20260129T130000Z");
        equal(moved.number(Events.ORIGINAL_INSTANCE_TIME), at("Europe/Berlin", 2026, 1, 29, 14, 0));
        equal(moved.number(Events.DTEND), at("Europe/Berlin", 2026, 1, 30, 11, 0));
        equal(moved.string(Events.DURATION), "");

        // All day, without an end; a colour by name; private and free.
        row = phone(event("DTSTART;VALUE=DATE:20260301", "SUMMARY:Day off", "COLOR:tomato", "CLASS:PRIVATE",
                "TRANSP:TRANSPARENT", "STATUS:TENTATIVE")).rows.get(0);
        equal(row.number(Events.ALL_DAY), 1L);
        equal(row.string(Events.EVENT_TIMEZONE), "UTC");
        equal(row.number(Events.DTEND) - row.number(Events.DTSTART), 86_400_000L);
        equal(row.values.get(Events.EVENT_COLOR), 0xffff6347);
        equal(row.number(Events.ACCESS_LEVEL), (long) Events.ACCESS_PRIVATE);
        equal(row.number(Events.AVAILABILITY), (long) Events.AVAILABILITY_FREE);
        equal(row.number(Events.STATUS), (long) Events.STATUS_TENTATIVE);
        equal(row.string(Events.ORGANIZER), "owner@example.com");

        // A yearly all-day event with a left-out day and an end given as a time.
        row = phone(event("DTSTART;VALUE=DATE:20200229", "DTEND;VALUE=DATE:20200301",
                "RRULE:FREQ=YEARLY;UNTIL=20300301T000000Z", "EXDATE;VALUE=DATE:20240229")).rows.get(0);
        equal(row.string(Events.DURATION), "P1D");
        equal(row.string(Events.RRULE), "FREQ=YEARLY;UNTIL=20300301");
        equal(row.string(Events.EXDATE), "20240229T000000Z");

        // Outlook's zone name, a date-only exception, a bare end date, an ordinal where none belongs.
        row = phone(event("DTSTART;TZID=W. Europe Standard Time:20260105T090000", "DURATION:PT45M",
                "RRULE:FREQ=WEEKLY;BYDAY=1MO;UNTIL=20260301;X-PART=1", "EXDATE;VALUE=DATE:20260112")).rows.get(0);
        equal(row.string(Events.EVENT_TIMEZONE), "Europe/Berlin");
        equal(row.string(Events.RRULE), "FREQ=WEEKLY;BYDAY=MO;UNTIL=20260301T225959Z");
        equal(row.string(Events.EXDATE), "20260112T080000Z");
        equal(row.string(Events.DURATION), "P2700S");

        // Dates alone: Android needs the start among them.
        row = phone(event("DTSTART:20260105T090000Z", "DTEND:20260105T100000Z",
                "RDATE:20260107T090000Z,20260109T090000Z")).rows.get(0);
        equal(row.string(Events.RDATE), "20260105T090000Z,20260107T090000Z,20260109T090000Z");
        equal(row.string(Events.EVENT_TIMEZONE), "UTC");

        // Different zones for start and end, and no zone at all.
        row = phone(event("DTSTART;TZID=Europe/Vienna:20260601T100000",
                "DTEND;TZID=America/New_York:20260601T123000")).rows.get(0);
        equal(row.string(Events.EVENT_END_TIMEZONE), "America/New_York");
        equal(row.number(Events.DTEND), at("America/New_York", 2026, 6, 1, 12, 30));
        row = phone(event("DTSTART:20260601T100000", "DTEND:20260601T090000")).rows.get(0);
        equal(row.string(Events.EVENT_TIMEZONE), "Europe/Vienna");
        equal(row.number(Events.DTEND), row.number(Events.DTSTART));

        // Reminders before the end, at a fixed time, by mail, and ones Android can't show.
        row = phone(event("DTSTART:20260601T100000Z", "DTEND:20260601T110000Z",
                "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER;RELATED=END:-PT90M", "END:VALARM",
                "BEGIN:VALARM", "ACTION:EMAIL", "TRIGGER:-P1D", "END:VALARM",
                "BEGIN:VALARM", "ACTION:AUDIO", "TRIGGER;VALUE=DATE-TIME:20260601T090000Z", "END:VALARM",
                "BEGIN:VALARM", "ACTION:NONE", "TRIGGER:-PT5M", "END:VALARM")).rows.get(0);
        equal(row.reminders.toString(), "[30:1, 1440:2, 60:1]");

        // Invited to one occurrence only: it stands by itself.
        unit = phone(event("RECURRENCE-ID:20260601T100000Z", "DTSTART:20260601T120000Z", "DTEND:20260601T130000Z"));
        check(unit.detached, "detached");
        equal(unit.rows.get(0).values.get(Events.ORIGINAL_INSTANCE_TIME), null);

        String[] samples = {NEXTCLOUD_EVENT,
                event("DTSTART;VALUE=DATE:20200229", "DTEND;VALUE=DATE:20200301", "SUMMARY:x",
                        "RRULE:FREQ=YEARLY;UNTIL=20300301T000000Z", "EXDATE;VALUE=DATE:20240229"),
                event("DTSTART;TZID=W. Europe Standard Time:20260105T090000", "DURATION:PT45M",
                        "RRULE:FREQ=WEEKLY;BYDAY=MO;UNTIL=20260301", "EXDATE;VALUE=DATE:20260112",
                        "EXDATE;TZID=W. Europe Standard Time:20260119T090000,20260126T090000"),
                event("DTSTART:20260105T090000Z", "DTEND:20260105T100000Z",
                        "RDATE:20260107T090000Z,20260109T090000Z"),
                event("DTSTART;TZID=Europe/Vienna:20260601T100000",
                        "DTEND;TZID=America/New_York:20260601T123000", "CLASS:X-SECRET"),
                event("DTSTART:20260601T100000", "SUMMARY:", "ATTENDEE;PARTSTAT=DELEGATED:mailto:a@example.com",
                        "ATTENDEE:urn:uuid:1", "GEO:1;2", "URL:https://example.com/x"),
                event("DTSTART:20260601T100000Z", "DTEND:20260601T110000Z",
                        "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT15M", "X-ID:1", "END:VALARM",
                        "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER;RELATED=END:-PT90M", "END:VALARM")};
        for (String sample : samples) {
            equal(EventMapper.parse(sample).text(), sample);
            equal(mapper().selfCheck(sample, phone(sample)), Collections.<String>emptyList());
            equal(mapper().selfCheck(sample.replace("\r\n", "\n"), phone(sample)), Collections.<String>emptyList());
        }
        equal(mapper().selfCheck(event("DTSTART:20260105T090000Z", "RRULE:FREQ=DAILY;SKIP=OMIT"),
                phone(event("DTSTART:20260105T090000Z", "RRULE:FREQ=DAILY;SKIP=OMIT"))), Arrays.asList("RRULE"));

        // The self-check has to notice what the phone altered by itself.
        unit = phone(NEXTCLOUD_EVENT);
        unit.rows.get(0).values.put(Events.EVENT_LOCATION, "Room 1");
        equal(mapper().selfCheck(NEXTCLOUD_EVENT, unit), Arrays.asList("place"));
        unit = phone(NEXTCLOUD_EVENT);
        unit.rows.get(0).reminders.clear();
        check(mapper().selfCheck(NEXTCLOUD_EVENT, unit).contains("reminders"), "lost reminder unnoticed");

        // Which details differ.
        unit = phone(NEXTCLOUD_EVENT);
        Fingerprint before = mapper().fingerprint(unit);
        unit.rows.get(1).values.put(Events.TITLE, "Other");
        unit.rows.get(0).reminders.add(new EventMapper.Reminder(5, 1));
        equal(mapper().changes(Fingerprint.read(before.toString()), unit).toString(),
                "[reminders, title@20260129T130000Z]");
        unit = phone(NEXTCLOUD_EVENT);
        unit.rows.remove(1);
        equal(mapper().changes(before, unit).toString(), "[own@20260129T130000Z]");
        equal(Fingerprint.read("").differences(before), null);
        Fingerprint forgotten = Fingerprint.read(before.toString());
        forgotten.remove(EventMapper.REMINDERS);
        equal(forgotten.part(EventMapper.REMINDERS), "");
        equal(Fingerprint.read(forgotten.toString()).differences(before), Arrays.asList(EventMapper.REMINDERS));

        for (String bad : new String[]{"BEGIN:VCALENDAR\r\nBEGIN:VTODO\r\nEND:VTODO\r\nEND:VCALENDAR\r\n",
                event("SUMMARY:No start"), event("DTSTART:20261345T000000Z"), event("DTSTART:soon")}) {
            try {
                phone(bad);
                check(false, "accepted: " + bad);
            } catch (ContentLines.DamagedException expected) {
                checks++;
            }
        }
    }

    // ------------------------------------------------------------ contacts

    static final String APPLE_CARD = crlf("BEGIN:VCARD", "VERSION:3.0", "PRODID:-//Example Inc.//EN",
            "N:Example;Robin;Lee,Ann;Dr.;", "FN:Dr. Robin Lee Ann Example", "NICKNAME:Rob",
            "ORG:Example Corp\\, Ltd.;Research;Team 4", "TITLE:Lead",
            "EMAIL;type=INTERNET;type=HOME;type=pref:robin@example.com",
            "item1.EMAIL;type=INTERNET:club@example.com", "item1.X-ABLabel:Chess club",
            "TEL;type=CELL;type=VOICE;type=pref:+1 (555) 010-0001", "TEL;type=WORK;type=FAX:+1 555 010 0002",
            "item2.ADR;type=HOME;type=pref:;;1 Main Street\\nApt 2;Springfield;XX;00001;Exampleland",
            "item2.X-ABADR:xx", "item3.URL;type=pref:https://example.com", "item3.X-ABLabel:_$!<HomePage>!$_",
            "BDAY;X-APPLE-OMIT-YEAR=1604;VALUE=date:1604-04-12",
            "item4.X-ABDATE;type=pref:2010-06-01", "item4.X-ABLabel:_$!<Anniversary>!$_",
            "item5.X-ABRELATEDNAMES;type=pref:Kim Example", "item5.X-ABLabel:_$!<Spouse>!$_",
            "NOTE:Line one\\nLine two", "CATEGORIES:Friends,Work\\, old", "X-PHONETIC-FIRST-NAME:Robyn",
            "X-SOCIALPROFILE;type=example:https://example.com/robin",
            "PHOTO;ENCODING=b;TYPE=JPEG:/9j/4AAQSkZJRgABAQ", " ==", "UID:card-1", "REV:20260101T000000Z", "END:VCARD");

    static String card(String... lines) {
        return "BEGIN:VCARD\r\nVERSION:4.0\r\nUID:y\r\n" + crlf(lines) + "END:VCARD\r\n";
    }

    static ContactMapper.Contact person(String text) throws Exception {
        ContactMapper.Contact contact = ContactMapper.toPhone(ContactMapper.parse(text));
        contact.photoKey = contact.photo == null ? "" : "photo";
        return contact;
    }

    private static void contacts() throws Exception {
        ContactMapper.Contact contact = person(APPLE_CARD);
        ContactMapper.Row name = contact.name();
        equal(name.string(StructuredName.FAMILY_NAME), "Example");
        equal(name.string(StructuredName.MIDDLE_NAME), "Lee Ann");
        equal(name.string(StructuredName.PREFIX), "Dr.");
        equal(name.string(StructuredName.PHONETIC_GIVEN_NAME), "Robyn");
        ContactMapper.Row company = contact.rows(Organization.CONTENT_ITEM_TYPE).get(0);
        equal(company.string(Organization.COMPANY), "Example Corp, Ltd.");
        equal(company.string(Organization.DEPARTMENT), "Research, Team 4");
        equal(company.string(Organization.TITLE), "Lead");
        equal(contact.rows(Phone.CONTENT_ITEM_TYPE).get(0).number(Phone.TYPE), Phone.TYPE_MOBILE);
        equal(contact.rows(Phone.CONTENT_ITEM_TYPE).get(1).number(Phone.TYPE), Phone.TYPE_FAX_WORK);
        equal(contact.rows(Email.CONTENT_ITEM_TYPE).get(0).number(Email.TYPE), Email.TYPE_HOME);
        equal(contact.rows(Email.CONTENT_ITEM_TYPE).get(1).string(Email.LABEL), "Chess club");
        equal(contact.rows(StructuredPostal.CONTENT_ITEM_TYPE).get(0).string(StructuredPostal.STREET),
                "1 Main Street\nApt 2");
        List<ContactMapper.Row> dates = contact.rows(Event.CONTENT_ITEM_TYPE);
        equal(dates.get(0).string(Event.START_DATE), "--04-12");
        equal(dates.get(1).number(Event.TYPE), Event.TYPE_ANNIVERSARY);
        equal(contact.rows(Relation.CONTENT_ITEM_TYPE).get(0).number(Relation.TYPE), Relation.TYPE_SPOUSE);
        equal(contact.labels.toString(), "[Friends, Work, old]");
        equal(contact.labels.size(), 2);
        equal(contact.photo.length, 13);

        String four = card("FN:Kim Example", "TEL;VALUE=uri;TYPE=\"cell,work\";PREF=1:tel:+1-555-010-0003",
                "TEL;TYPE=Cabin:+1 555 010 0004", "IMPP;TYPE=home:xmpp:kim@example.com", "IMPP;TYPE=SKYPE:kim.example",
                "IMPP;X-SERVICE-TYPE=Signal:x-apple:kim", "BDAY:19850412", "ANNIVERSARY:20100601T120000Z",
                "RELATED;VALUE=text;TYPE=friend:Robin", "RELATED:urn:uuid:1", "PHOTO:data:image/png;base64,iVBORw0KGgo=",
                "ADR;TYPE=work;LABEL=\"1 Example Rd\":;Floor 3;1 Example Rd;Town;;123;", "ROLE:Boss", "GENDER:F");
        contact = person(four);
        equal(contact.name().string(StructuredName.DISPLAY_NAME), "Kim Example");
        equal(contact.rows(Phone.CONTENT_ITEM_TYPE).get(0).string(Phone.NUMBER), "+1-555-010-0003");
        equal(contact.rows(Phone.CONTENT_ITEM_TYPE).get(0).number(Phone.TYPE), Phone.TYPE_WORK_MOBILE);
        equal(contact.rows(Phone.CONTENT_ITEM_TYPE).get(1).string(Phone.LABEL), "cabin");
        List<ContactMapper.Row> chats = contact.rows(Im.CONTENT_ITEM_TYPE);
        equal(chats.get(0).number(Im.PROTOCOL), Im.PROTOCOL_JABBER);
        equal(chats.get(0).string(Im.DATA), "kim@example.com");
        equal(chats.get(1).number(Im.PROTOCOL), Im.PROTOCOL_SKYPE);
        equal(chats.get(2).string(Im.CUSTOM_PROTOCOL), "Signal");
        equal(contact.rows(Event.CONTENT_ITEM_TYPE).get(0).string(Event.START_DATE), "1985-04-12");
        equal(contact.rows(Event.CONTENT_ITEM_TYPE).get(1).string(Event.START_DATE), "2010-06-01");
        equal(contact.rows(Relation.CONTENT_ITEM_TYPE).size(), 1);
        equal(contact.photo.length, 8);

        String old = "BEGIN:VCARD\r\nVERSION:2.1\r\nN;CHARSET=UTF-8;ENCODING=QUOTED-PRINTABLE:M=C3=BCller;J=\r\n=C3=B6rg\r\n"
                + "FN;CHARSET=UTF-8;ENCODING=QUOTED-PRINTABLE:J=C3=B6rg M=C3=BCller\r\nTEL;HOME;VOICE:555\r\nEND:VCARD\r\n";
        contact = person(old);
        equal(contact.name().string(StructuredName.GIVEN_NAME), "Jörg");
        equal(contact.name().string(StructuredName.DISPLAY_NAME), "Jörg Müller");
        equal(contact.rows(Phone.CONTENT_ITEM_TYPE).get(0).number(Phone.TYPE), Phone.TYPE_HOME);

        String nameless = card("ORG:Example Shop", "TEL:555");
        equal(person(nameless).name().string(StructuredName.DISPLAY_NAME), "Example Shop");
        check(ContactMapper.isGroup(ContactMapper.parse(card("KIND:group", "FN:Team"))), "group");

        for (String sample : new String[]{APPLE_CARD, four, old, nameless,
                card("N:;;;;", "FN:Just One", "TEL;TYPE=home,voice:1", "TEL;TYPE=home;TYPE=fax:2", "NOTE: spaced \\n",
                        "EMAIL:", "ADR:;;;;;;", "TITLE:Only a title", "URL:HTTPS://Example.com/A"),
                card("FN:x", "TEL;TYPE=WORK:1", "TEL;TYPE=WORK:1", "BDAY;VALUE=text:circa 1800", "BDAY:1985-04",
                        "RELATED;TYPE=x-mentor:Lee", "NICKNAME:A,B", "X-ABDATE:2001-02-03")}) {
            equal(ContactMapper.parse(sample).text(), sample);
            equal(ContactMapper.selfCheck(sample, person(sample)), Collections.<String>emptyList());
        }

        // Names made up by the phone are no edit.
        contact = person(four);
        contact.name().put(StructuredName.GIVEN_NAME, "Kim").put(StructuredName.FAMILY_NAME, "Example");
        equal(ContactMapper.selfCheck(four, contact), Collections.<String>emptyList());
        contact = person(APPLE_CARD);
        contact.rows.remove(contact.rows(Email.CONTENT_ITEM_TYPE).get(1));
        equal(ContactMapper.selfCheck(APPLE_CARD, contact), Arrays.asList("emails"));
        contact = person(APPLE_CARD);
        contact.photoKey = "";
        equal(ContactMapper.selfCheck(APPLE_CARD, contact), Arrays.asList("PHOTO"));
    }

    // ------------------------------------------------------------ replies

    private static DavHttp.Response reply(int status, String body) {
        return new DavHttp.Response(status, URI.create("https://cloud.example.com/dav/cal/"),
                new LinkedHashMap<String, List<String>>(), body.getBytes(StandardCharsets.UTF_8));
    }

    private static void xml() throws Exception {
        String good = "<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>/dav/cal/a.ics</d:href>"
                + "<d:propstat><d:prop><d:getetag>\"1\"</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status>"
                + "</d:propstat><d:propstat><d:prop><d:owner/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status>"
                + "</d:propstat></d:response></d:multistatus>";
        List<DavXml.Entry> entries = DavXml.multistatus(reply(207, good), "Test");
        equal(entries.size(), 1);
        equal(entries.get(0).text("{DAV:}getetag"), "\"1\"");
        equal(entries.get(0).missing.get("{DAV:}owner"), 404);
        String[] bad = {"", "<html><body>Sign in to this Wi-Fi</body></html>", good.substring(0, good.length() - 16),
                good.replace("</d:multistatus>", ""), "<!DOCTYPE x [<!ENTITY a \"b\">]>" + good,
                "<?xml version=\"1.0\"?><!-- x --><!DOCTYPE x>" + good,
                "<d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>/dav/cal/</d:href><d:status>HTTP/1.1 507 "
                        + "Insufficient Storage</d:status></d:response></d:multistatus>"};
        for (String body : bad) {
            try {
                DavXml.multistatus(reply(207, body), "Test");
                check(false, "accepted: " + body);
            } catch (DavException e) {
                equal(e.kind, DavException.PROTOCOL);
            }
        }
        int[][] statuses = {{200, DavException.PROTOCOL}, {302, DavException.PROTOCOL}, {401, DavException.SIGN_IN},
                {404, DavException.NOT_FOUND}, {503, DavException.TEMPORARY}, {429, DavException.TEMPORARY}};
        for (int[] status : statuses) {
            try {
                DavXml.multistatus(reply(status[0], good), "Test");
                check(false, "accepted status " + status[0]);
            } catch (DavException e) {
                equal(e.kind, status[1]);
            }
        }
    }

    /** Answers each request with the next of the prepared replies and remembers what was asked. */
    private static final class Script implements Runnable, DavHttp.Connector {
        final ServerSocket server = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
        final List<byte[]> replies = Collections.synchronizedList(new ArrayList<byte[]>());
        final List<String> requests = Collections.synchronizedList(new ArrayList<String>());
        final List<String> bodies = Collections.synchronizedList(new ArrayList<String>());
        volatile int connections;

        Script() throws IOException {
            Thread thread = new Thread(this);
            thread.setDaemon(true);
            thread.start();
        }

        Script then(String reply) {
            replies.add(reply.getBytes(StandardCharsets.UTF_8));
            return this;
        }

        Script then(int status, String body, String... headers) {
            StringBuilder out = new StringBuilder("HTTP/1.1 " + status + " x\r\n");
            for (String header : headers) {
                out.append(header).append("\r\n");
            }
            return then(out + "Content-Length: " + body.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + body);
        }

        /** The last request, with its body behind it. Every reply has to be used up by then. */
        String last() {
            equal(replies.size(), 0);
            return requests.get(requests.size() - 1) + bodies.get(bodies.size() - 1);
        }

        @Override
        public Socket open(String host, int port, int connectTimeout, int readTimeout) throws IOException {
            Socket socket = new Socket(server.getInetAddress(), server.getLocalPort());
            socket.setSoTimeout(5000);
            return socket;
        }

        @Override
        public void run() {
            while (true) {
                try (Socket socket = server.accept()) {
                    connections++;
                    InputStream in = socket.getInputStream();
                    while (true) {
                        ByteArrayOutputStream head = new ByteArrayOutputStream();
                        int c;
                        while (!head.toString("UTF-8").endsWith("\r\n\r\n") && (c = in.read()) >= 0) {
                            head.write(c);
                        }
                        String text = head.toString("UTF-8");
                        if (text.isEmpty()) {
                            break;
                        }
                        java.util.regex.Matcher length = java.util.regex.Pattern.compile("Content-Length: (\\d+)")
                                .matcher(text);
                        ByteArrayOutputStream body = new ByteArrayOutputStream();
                        for (int i = length.find() ? Integer.parseInt(length.group(1)) : 0; i > 0; i--) {
                            body.write(in.read());
                        }
                        requests.add(text);
                        bodies.add(body.toString("UTF-8"));
                        byte[] reply = replies.remove(0);
                        if (reply.length == 0) {
                            break;
                        }
                        socket.getOutputStream().write(reply);
                        if (new String(reply, StandardCharsets.UTF_8).contains("Connection: close")) {
                            break;
                        }
                    }
                } catch (IOException e) {
                    return;
                }
            }
        }
    }

    private static DavHttp client(Script script) {
        return new DavHttp(script, "Test", "alex", "pässword", new HashSet<>(Arrays.asList("cloud.example.com")));
    }

    private static void http() throws Exception {
        Map<String, String> challenge = DavHttp.challenges(Arrays.asList("Basic realm=\"a, b\", Digest realm="
                + "\"http-auth@example.org\", qop=\"auth, auth-int\", algorithm=MD5, "
                + "nonce=\"7ypf/xlj9XXwfDPEoM4URrv/xwf94BcCAzFZH4GiTo0v\", opaque=\"FQhe/qaU925kfnzjCev0ciny7QMkPqMAFRtzCUYo5tdS\""))
                .get(1);
        // The example from RFC 7616.
        String answer = DavHttp.digestAnswer("Mufasa", "Circle of Life", "GET", "/dir/index.html", challenge, 1,
                "f2/wE4q74E6zIJEtWaHKaf5wv/H5QzzpXusqGemxURZJ");
        check(answer.contains("response=\"8ca523f5e9506fed4657c9700eebdbec\""), answer);

        URI uri = URI.create("https://cloud.example.com/dav/");
        Script script = new Script();
        script.then("HTTP/1.1 401 x\r\nWWW-Authenticate: Basic realm=\"x\"\r\nContent-Length: 2\r\n\r\nno")
                .then("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 207 x\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n"
                        + "2;x=y\r\nde\r\n0\r\nTrailer: 1\r\n\r\n");
        DavHttp http = client(script);
        DavHttp.Response response = http.request("PROPFIND", uri, DavHttp.headers("Depth", "0"), "<x/>", 100, true, true);
        equal(response.text(), "abcde");
        equal(script.connections, 1);
        check(!script.requests.get(0).contains("Authorization"), "password sent unasked");
        check(script.requests.get(1).contains("Authorization: Basic YWxleDpww6Rzc3dvcmQ="), script.requests.get(1));

        // Compressed, and a limit on what comes out of it.
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(packed)) {
            gzip.write(new byte[5000]);
        }
        for (int limit : new int[]{5000, 4999}) {
            ByteArrayOutputStream reply = new ByteArrayOutputStream();
            reply.write(("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: " + packed.size() + "\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            packed.writeTo(reply);
            script.replies.add(reply.toByteArray());
            try {
                equal(http.request("GET", uri, null, null, limit, true, true).body.length, 5000);
                equal(limit, 5000);
            } catch (DavException e) {
                equal(e.kind, DavException.TOO_LARGE);
                equal(limit, 4999);
            }
        }

        // An address that refuses without saying how to sign in.
        Script silent = new Script();
        silent.then("HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nx");
        DavHttp unasked = client(silent);
        unasked.signInUnasked();
        equal(unasked.request("DELETE", uri, null, null, 10, false, true).status, 200);
        check(silent.requests.get(0).contains("Authorization: Basic YWxleDpww6Rzc3dvcmQ="), silent.requests.get(0));

        // Cut off, refused, and a kept connection the server has closed.
        script.then("HTTP/1.1 200 OK\r\nContent-Length: 10\r\nConnection: close\r\n\r\nabc");
        expect(DavException.TEMPORARY, http, uri);
        script.then("HTTP/1.1 401 x\r\nWWW-Authenticate: Basic realm=\"x\"\r\nContent-Length: 0\r\n\r\n");
        equal(http.request("GET", uri, null, null, 10, true, true).status, 401);
        equal(script.replies.size(), 0);
        script.then("").then("HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nx");
        equal(http.request("GET", uri, null, null, 10, true, true).text(), "x");

        // Redirects: within the host, down to http on the same host, and to a stranger.
        script.then("HTTP/1.1 301 x\r\nLocation: http://cloud.example.com/dav/new/\r\nContent-Length: 0\r\n\r\n")
                .then("HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\ny");
        response = http.request("PROPFIND", uri, null, null, 10, true, true);
        equal(response.uri.toString(), "https://cloud.example.com/dav/new/");
        script.then("HTTP/1.1 301 x\r\nLocation: https://elsewhere.example.net/\r\nContent-Length: 0\r\n\r\n");
        int asked = script.requests.size();
        expect(DavException.OTHER_HOST, http, uri);
        equal(script.requests.size(), asked + 1);
        script.then("HTTP/1.1 301 x\r\nLocation: http://elsewhere.example.net/\r\nContent-Length: 0\r\n\r\n");
        expect(DavException.PROTOCOL, http, uri);
        script.then("HTTP/1.1 302 x\r\nLocation: /else\r\nContent-Length: 0\r\n\r\n");
        equal(http.request("PUT", uri, null, "x", 10, false, false).status, 302);
        script.then("SSH-2.0-OpenSSH_9.6\r\n\r\n");
        expect(DavException.PROTOCOL, http, uri);

        // Digest, and a one-time value that runs out on the way.
        Script digest = new Script();
        String ask = "HTTP/1.1 401 x\r\nWWW-Authenticate: Digest realm=\"r\", nonce=\"%s\", qop=\"auth\"\r\nContent-Length: 0\r\n\r\n";
        String fine = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n";
        digest.then(String.format(ask, "n1")).then(fine).then(String.format(ask, "n2")).then(fine)
                .then(fine);
        http = client(digest);
        equal(http.request("GET", uri, null, null, 10, true, true).status, 200);
        equal(http.request("GET", uri, null, null, 10, true, true).status, 200);
        check(digest.requests.get(3).contains("nonce=\"n2\"") && digest.requests.get(3).contains("nc=00000001"), "nonce");
        equal(http.request("GET", uri, null, null, 10, true, true).status, 200);
        digest.then(String.format(ask, "n3"));
        // The pretend server talks to one client at a time.
        http.close();
        http = client(digest);
        digest.then(String.format(ask, "n4"));
        equal(http.request("GET", uri, null, null, 10, true, true).status, 401);

        try {
            http.request("GET", URI.create("http://cloud.example.com/"), null, null, 10, true, true);
            check(false, "unencrypted address accepted");
        } catch (DavException e) {
            equal(e.kind, DavException.PROTOCOL);
        }
    }

    /** A list of answers: an address and its properties, one after the other. */
    private static String listed(String... hrefsAndProperties) {
        StringBuilder out = new StringBuilder("<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\" "
                + "xmlns:c=\"urn:ietf:params:xml:ns:caldav\" xmlns:card=\"urn:ietf:params:xml:ns:carddav\" "
                + "xmlns:nc=\"http://nextcloud.com/ns\">");
        for (int i = 0; i < hrefsAndProperties.length; i += 2) {
            out.append("<d:response><d:href>").append(hrefsAndProperties[i]).append("</d:href><d:propstat><d:prop>")
                    .append(hrefsAndProperties[i + 1])
                    .append("</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>");
        }
        return out.append("</d:multistatus>").toString();
    }

    /** How changes are sent, and what the answers are taken for. */
    private static void changing() throws Exception {
        Script script = new Script();
        DavHttp http = client(script);
        http.signInUnasked();
        DavClient client = new DavClient(http);
        DavSyncEngine.Server events = client.collection("https://cloud.example.com/dav/alex/home/",
                DavClient.KIND_CALENDAR, Collections.singletonList("https://cloud.example.com/dav/alex/work/"));
        DavSyncEngine.Server people = client.collection("https://cloud.example.com/dav/alex/people/",
                DavClient.KIND_CONTACTS, Collections.singletonList("https://cloud.example.com/dav/alex/clients/"));

        // Only this version is replaced, and lines end the way the standard wants it.
        script.then(204, "", "ETag: \"2\"");
        DavSyncEngine.Answer answer = events.save("a%20b.ics", "\"1\"", "BEGIN:VCALENDAR\nSUMMARY:Grüße\r\nEND:VCALENDAR\r\n");
        equal(answer.outcome + " " + answer.tag, DavSyncEngine.Answer.DONE + " \"2\"");
        String sent = script.last();
        check(sent.startsWith("PUT /dav/alex/home/a%20b.ics HTTP/1.1\r\n") && sent.contains("\r\nIf-Match: \"1\"\r\n")
                && !sent.contains("If-None-Match") && sent.contains("\r\nContent-Type: text/calendar; charset=utf-8\r\n")
                && sent.endsWith("\r\n\r\nBEGIN:VCALENDAR\r\nSUMMARY:Grüße\r\nEND:VCALENDAR\r\n"), sent);
        // A new one must not be there yet. Not every server says what version it has made of it.
        for (String tag : new String[]{"X-Nothing: 1", "ETag: W/\"3\""}) {
            script.then(201, "", tag);
            answer = people.save("new.vcf", "", "BEGIN:VCARD\r\nEND:VCARD\r\n");
            equal(answer.outcome + " " + answer.tag, DavSyncEngine.Answer.DONE + " ");
            sent = script.last();
            check(sent.startsWith("PUT /dav/alex/people/new.vcf ") && sent.contains("\r\nIf-None-Match: *\r\n")
                    && !sent.contains("If-Match") && sent.contains("Content-Type: text/vcard; charset=utf-8"), sent);
        }
        script.then(204, "");
        equal(events.delete("a.ics", "\"1\"").outcome, DavSyncEngine.Answer.DONE);
        sent = script.last();
        check(sent.startsWith("DELETE /dav/alex/home/a.ics ") && sent.contains("\r\nIf-Match: \"1\"\r\n"), sent);
        int asked = script.requests.size();
        equal(events.delete("a.ics", "").outcome, DavSyncEngine.Answer.REFUSED);
        equal(script.requests.size(), asked);

        int[][] outcomes = {{200, DavSyncEngine.Answer.DONE}, {207, DavSyncEngine.Answer.CHANGED},
                {301, DavSyncEngine.Answer.REFUSED}, {302, DavSyncEngine.Answer.REFUSED},
                {400, DavSyncEngine.Answer.REFUSED}, {403, DavSyncEngine.Answer.REFUSED},
                {404, DavSyncEngine.Answer.CHANGED}, {405, DavSyncEngine.Answer.REFUSED},
                {409, DavSyncEngine.Answer.CHANGED}, {410, DavSyncEngine.Answer.CHANGED},
                {412, DavSyncEngine.Answer.CHANGED}, {413, DavSyncEngine.Answer.REFUSED},
                {415, DavSyncEngine.Answer.REFUSED}, {501, DavSyncEngine.Answer.REFUSED}};
        for (int[] outcome : outcomes) {
            for (int i = 0; i < 2; i++) {
                script.then(outcome[0], "", "Location: https://cloud.example.com/else/");
                asked = script.requests.size();
                equal(outcome[0] + " " + (i == 0 ? events.save("a.ics", "\"1\"", "x") : people.delete("a.vcf", "\"1\"")).outcome,
                        outcome[0] + " " + outcome[1]);
                // Never sent on to somewhere else.
                equal(script.requests.size(), asked + 1);
            }
        }
        int[][] troubles = {{408, DavException.TEMPORARY}, {423, DavException.TEMPORARY}, {429, DavException.TEMPORARY},
                {500, DavException.TEMPORARY}, {502, DavException.TEMPORARY}, {503, DavException.TEMPORARY},
                {504, DavException.TEMPORARY}, {507, DavException.TEMPORARY}, {401, DavException.SIGN_IN}};
        for (int[] trouble : troubles) {
            for (int i = 0; i < 2; i++) {
                script.then(trouble[0], "");
                try {
                    if (i == 0) {
                        events.save("a.ics", "", "x");
                    } else {
                        events.delete("a.ics", "\"1\"");
                    }
                    check(false, "no trouble with " + trouble[0]);
                } catch (DavException e) {
                    equal(e.status + " " + e.kind, trouble[0] + " " + trouble[1]);
                }
                equal(script.replies.size(), 0);
            }
        }

        // A kept connection the server has given up meanwhile: once more, with the same condition. A new
        // one that breaks is another matter.
        script.then(204, "").then("").then(412, "");
        equal(events.delete("a.ics", "\"1\"").outcome, DavSyncEngine.Answer.DONE);
        asked = script.requests.size();
        equal(events.save("a.ics", "\"1\"", "x").outcome, DavSyncEngine.Answer.CHANGED);
        equal(script.requests.size(), asked + 2);
        equal(script.requests.get(asked), script.requests.get(asked + 1));
        equal(script.bodies.get(asked), "x");
        script.then(204, "", "Connection: close").then("");
        events.delete("a.ics", "\"1\"");
        asked = script.requests.size();
        try {
            events.save("a.ics", "\"1\"", "x");
            check(false, "no answer, yet no trouble");
        } catch (DavException e) {
            equal(e.kind, DavException.TEMPORARY);
        }
        equal(script.requests.size(), asked + 1);

        // The text to change: never compressed on the way, since that alters the version tag.
        String text = event("DTSTART:20261224T090000Z", "SUMMARY:Dentist");
        script.then(200, text, "ETag: \"1\"", "Content-Type: text/calendar");
        DavSyncEngine.Item item = events.original("a.ics");
        equal(item.tag + item.text, "\"1\"" + text);
        sent = script.last();
        check(sent.startsWith("GET /dav/alex/home/a.ics ") && sent.contains("Accept-Encoding: identity"), sent);
        // With a weak tag the list is asked. Without a real one there, either, nothing can be replaced.
        for (String tag : new String[]{"\"1\"", "W/\"1\"", ""}) {
            script.then(200, text, "ETag: W/\"1\"").then(207, listed("/dav/alex/home/a.ics", "<d:getetag>" + tag
                    + "</d:getetag><c:calendar-data>" + DavXml.escape(text) + "</c:calendar-data>"));
            equal(events.original("a.ics").tag, tag.startsWith("\"") ? tag : "");
            check(script.last().startsWith("REPORT /dav/alex/home/ "), script.last());
        }
        // Gone only when the list says so, too. A file may merely be out of reach.
        script.then(404, "").then(207, listed("/dav/alex/home/a.ics", "<d:getetag>\"1\"</d:getetag><c:calendar-data>"
                + DavXml.escape(text) + "</c:calendar-data>"));
        equal(events.original("a.ics").tag, "\"1\"");
        script.then(404, "").then(207, listed());
        equal(events.original("a.ics"), null);
        for (int status : new int[]{500, 503, 401, 429}) {
            script.then(status, "");
            try {
                events.original("a.ics");
                check(false, "read with " + status);
            } catch (DavException e) {
                equal(e.status, status);
            }
        }
        script.then(200, "<html>Sign in to this Wi-Fi</html>", "Content-Type: text/html; charset=utf-8");
        try {
            events.original("a.ics");
            check(false, "a web page taken for an event");
        } catch (DavException e) {
            equal(e.kind, DavException.PROTOCOL);
        }
        // Contacts are asked for in the way that gives the stored text.
        script.then(207, listed("/dav/alex/people/a.vcf", "<d:getetag>\"1\"</d:getetag><card:address-data>BEGIN:VCARD"
                + "</card:address-data>"));
        item = people.original("a.vcf");
        equal(item.tag + item.text, "\"1\"BEGIN:VCARD");
        sent = script.last();
        check(sent.startsWith("PROPFIND /dav/alex/people/a.vcf ") && sent.contains("Depth: 0")
                && sent.contains("<card:address-data/>"), sent);

        // Out of the trash bin: the right event of the right calendar, the one deleted last.
        String own = "<nc:calendar-uri>home</nc:calendar-uri><nc:deleted-at>2026-12-2%d</nc:deleted-at>"
                + "<c:calendar-data>" + DavXml.escape(text) + "</c:calendar-data>";
        String trash = "/dav/alex/trashbin/objects/";
        script.then(207, listed(trash + "1.ics", String.format(own, 1), trash + "2.ics", String.format(own, 3),
                trash + "3.ics", String.format(own, 2), trash + "4.ics", String.format(own, 4).replace("home<", "work<"),
                trash + "5.ics", String.format(own, 5).replace("UID:", "UID:another-")))
                .then(201, "").then(207, listed("/dav/alex/home/a.ics", "<d:getetag>\"1\"</d:getetag><c:calendar-data>"
                + DavXml.escape(text) + "</c:calendar-data>"));
        String uid = mapper().toPhone(text).row("").string(Events.UID_2445);
        check(events.undelete("a.ics", uid), "not restored");
        equal(script.replies.size(), 0);
        sent = script.requests.get(script.requests.size() - 2);
        check(sent.startsWith("MOVE " + trash + "2.ics ") && sent.contains(
                "\r\nDestination: https://cloud.example.com/dav/alex/trashbin/restore/file\r\n"), sent);
        check(script.requests.get(script.requests.size() - 3).startsWith("REPORT " + trash + " "), "the trash bin");
        // Not in there, no such thing, or it doesn't let go of it.
        script.then(207, listed(trash + "5.ics", String.format(own, 5).replace("UID:", "UID:another-")));
        check(!events.undelete("a.ics", uid), "another event restored");
        for (int status : new int[]{404, 405, 500, 501}) {
            script.then(status, "");
            check(!events.undelete("a.ics", uid), "restored with " + status);
            script.then(207, listed(trash + "1.ics", String.format(own, 1))).then(status, "");
            check(!events.undelete("a.ics", uid), "moved with " + status);
        }
        script.then(503, "");
        try {
            events.undelete("a.ics", uid);
            check(false, "restored during maintenance");
        } catch (DavException e) {
            equal(e.kind, DavException.TEMPORARY);
        }
        asked = script.requests.size();
        check(!people.undelete("a.vcf", "") && !events.undelete("a.ics", ""), "nothing to look for");
        equal(script.requests.size(), asked);

        // In another calendar, by name or by ID.
        script.then(207, listed("/dav/alex/work/a.ics", "<d:getetag>\"1\"</d:getetag><c:calendar-data>x</c:calendar-data>"));
        check(events.elsewhere("a.ics", uid), "moved, name kept");
        script.then(207, listed()).then(207, listed("/dav/alex/work/z.ics", "<d:getetag>\"1\"</d:getetag><c:calendar-data>"
                + DavXml.escape(text) + "</c:calendar-data>"));
        check(events.elsewhere("a.ics", uid), "moved under another name");
        check(script.last().contains("<c:text-match collation=\"i;octet\">" + uid + "</c:text-match>"), script.last());
        script.then(207, listed()).then(207, listed("/dav/alex/work/z.ics", "<d:getetag>\"1\"</d:getetag><c:calendar-data>"
                + DavXml.escape(text.replace("UID:", "UID:another-")) + "</c:calendar-data>"));
        check(!events.elsewhere("a.ics", uid), "another event with a similar ID");
        for (int status : new int[]{403, 404, 500}) {
            // Not as a list, not as a file, and not by its ID; or there is no such calendar any more.
            for (int i = status == 404 ? 2 : 0; i < 3; i++) {
                script.then(status, "");
            }
            check(!events.elsewhere("a.ics", uid), "out of reach");
            equal(script.replies.size(), 0);
        }
        script.then(207, listed());
        check(!people.elsewhere("a.vcf", "x"), "contacts have no ID to look for");
        equal(script.replies.size(), 0);
    }

    private static void expect(int kind, DavHttp http, URI uri) throws IOException {
        try {
            http.request("GET", uri, null, null, 100, true, true);
            check(false, "no error");
        } catch (DavException e) {
            equal(e.kind, kind);
        }
    }
}
