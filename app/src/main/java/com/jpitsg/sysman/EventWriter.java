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
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Puts changes made on the phone into the server's text of an event, and writes new events.
 *
 * <p>Only the lines behind a changed detail are touched. Whatever comes out is read again before it
 * is used: the changed details have to be what the phone shows, and everything else has to be what
 * it was. If not, the change is refused, because a change that isn't sent does less harm than one
 * that spoils an event.
 */
final class EventWriter {
    private static final String PRODUCT = "-//System Manager//Calendar sync//EN";
    /** Lines that say when something was changed. They go along with every change. */
    private static final List<String> STAMPS = Arrays.asList("DTSTAMP", "LAST-MODIFIED", "SEQUENCE");
    private static final List<String> MAPPED_LINES = Arrays.asList("SUMMARY", "LOCATION", "DESCRIPTION",
            "DTSTART", "DTEND", "DURATION", "RRULE", "RDATE", "EXRULE", "EXDATE", "STATUS", "TRANSP", "CLASS",
            "ATTENDEE", "VALARM/TRIGGER");

    private final EventMapper mapper;
    private final ContentLines.Document document;
    private final ContentLines.Block root;
    private final long now;
    /** Replaces every value the phone has, changed or not, for the self-check. */
    private final boolean rewrite;
    /** The event is a new one, so that nobody knows what came first. */
    private boolean made;
    /** How far the series was moved, or null. */
    private EventMapper.Shift shift;
    /** Where the occurrences that had details of their own ended up, by where they were. */
    private final Map<String, String> moved = new LinkedHashMap<>();
    /** Occurrences whose own details are gone from the text, named as they were in it before. */
    private final Set<String> dropped = new HashSet<>();
    /** Occurrences that got details of their own. */
    private final Set<String> created = new HashSet<>();
    /** What the phone calls the occurrences that were changed, by what the text calls them now. */
    private final Map<String, String> sources = new LinkedHashMap<>();
    /** The details of occurrences for which there is no place in the series. */
    private final Set<String> homeless = new LinkedHashSet<>();
    private final Set<ContentLines.Block> touched = Collections.newSetFromMap(
            new IdentityHashMap<ContentLines.Block, Boolean>());
    /** Changed in a way guests have to answer again. */
    private final Set<ContentLines.Block> rearranged = Collections.newSetFromMap(
            new IdentityHashMap<ContentLines.Block, Boolean>());

    private EventWriter(EventMapper mapper, ContentLines.Document document, long now, boolean rewrite) {
        this.mapper = mapper;
        this.document = document;
        this.root = document.root;
        this.now = now;
        this.rewrite = rewrite;
    }

    static String merge(EventMapper mapper, String text, EventMapper.Unit phone, Set<String> details, long now,
                        Set<String> homeless) throws ContentLines.DamagedException, DavFormat.UnwritableException {
        ContentLines.Document document = EventMapper.parse(text);
        EventWriter writer = new EventWriter(mapper, document, now, false);
        try {
            writer.apply(phone, details);
            writer.stamp();
        } catch (RuntimeException e) {
            throw new DavFormat.UnwritableException("a date or number can't be read");
        }
        String out = document.text();
        writer.check(text, out, phone, details);
        homeless.addAll(writer.homeless);
        return out;
    }

    // ------------------------------------------------------------
    //  Changing
    // ------------------------------------------------------------

    private void apply(EventMapper.Unit phone, Set<String> details)
            throws ContentLines.DamagedException, DavFormat.UnwritableException {
        EventMapper.Unit there = mapper.toPhone(document);
        ContentLines.Block series = mapper.blocks(document).get("");
        EventMapper.Row mine = phone.row("");
        Set<String> had = new HashSet<>();
        for (EventMapper.Row row : there.rows) {
            had.add(row.occurrence);
        }
        EventMapper.Moment before = series == null ? null : mapper.moment(series.line("DTSTART"), root, null);
        Set<String> general = EventMapper.groups(details, "");
        if (!general.isEmpty()) {
            if (series == null || mine == null) {
                throw new DavFormat.UnwritableException("the event itself is missing");
            }
            change(series, there.row(""), mine, general);
            if (general.contains(EventMapper.TIME)) {
                move(series, before, !general.contains(EventMapper.REPEATS), !general.contains(EventMapper.SKIPS));
            }
            repeat(series, there.row(""), mine, general);
        }
        Set<String> occurrences = EventMapper.occurrences(details);
        if (occurrences.isEmpty()) {
            return;
        }
        for (String occurrence : occurrences) {
            boolean known = had.contains(occurrence);
            // What is left over from a time when the event was a series on the phone has no place, either.
            String place = series != null && !known && !repeats(series) ? null
                    : place(occurrence, series, before, known);
            if (place == null) {
                EventMapper.Row row = phone.row(occurrence);
                if ((made || !general.contains(EventMapper.REPEATS)) && !(row != null && row.cancelled())) {
                    // Otherwise the user has done away with it. An occurrence that doesn't belong to the
                    // series would stand in everybody's calendar as one too many.
                    for (String group : EventMapper.groups(details, occurrence)) {
                        homeless.add(group + "@" + occurrence);
                    }
                }
                continue;
            }
            if (dropped.contains(occurrence)) {
                // The series doesn't have it any more. Android leaves such an occurrence behind.
                continue;
            }
            String other = sources.get(place);
            if (other != null && EventMapper.occurrenceMillis(other) == EventMapper.occurrenceMillis(place)) {
                // Both are the same occurrence, once before the series was moved and once after. The
                // later one is what the user saw last.
                continue;
            }
            if (other != null && EventMapper.occurrenceMillis(occurrence) != EventMapper.occurrenceMillis(place)) {
                throw new DavFormat.UnwritableException("two changes to the same occurrence");
            }
            sources.put(place, occurrence);
        }
        EventMapper.Unit current = mapper.toPhone(document);
        Map<String, ContentLines.Block> blocks = mapper.blocks(document);
        for (Map.Entry<String, String> source : sources.entrySet()) {
            EventMapper.Row row = phone.row(source.getValue());
            String place = source.getKey();
            if (row == null) {
                throw new DavFormat.UnwritableException("an occurrence is missing on the phone");
            }
            if (row.cancelled()) {
                cancel(series, place);
                continue;
            }
            ContentLines.Block block = blocks.get(place);
            EventMapper.Row was = current.row(place);
            if (block != null && series != null && (was.cancelled() || !had.contains(source.getValue()))) {
                // It takes place again, or was changed anew after the series was moved onto it. What
                // the text says about it has nothing to do with what the phone shows.
                dropOccurrence(place);
                block = null;
            }
            if (block == null && series == null) {
                throw new DavFormat.UnwritableException("the event itself is missing");
            }
            if (series != null) {
                include(series, place);
            }
            if (block == null) {
                block = occurrence(series, place);
                was = EventMapper.usual(current.row(""), place);
                created.add(place);
                touched.add(block);
            }
            change(block, was, row, EventMapper.groups(details, source.getValue()));
            if (series != null && !created.contains(place) && touched.contains(block)
                    && plain(block, plain(series, place))) {
                // Changed back to what the others are like. It goes along with them again, as before.
                dropOccurrence(place);
            }
        }
    }

    /** Whether the text has nothing to say about an occurrence that isn't true for the others, too. */
    private static boolean plain(ContentLines.Block block, ContentLines.Block plain) {
        List<String> names = ContentLines.missing(block, plain);
        names.addAll(ContentLines.missing(plain, block));
        names.removeAll(STAMPS);
        names.removeAll(Arrays.asList("CREATED", "RECURRENCE-ID"));
        return names.isEmpty();
    }

    /** Changes one event, series or occurrence in some of its details. */
    private void change(ContentLines.Block block, EventMapper.Row was, EventMapper.Row now, Set<String> groups)
            throws DavFormat.UnwritableException {
        boolean changed = false;
        for (String group : groups) {
            if (!rewrite && mapper.content(was, group).equals(mapper.content(now, group))) {
                continue;
            }
            if (group.equals(EventMapper.TITLE)) {
                text(block, "SUMMARY", now.string(Events.TITLE));
            } else if (group.equals(EventMapper.PLACE)) {
                text(block, "LOCATION", now.string(Events.EVENT_LOCATION));
                // The same place once more, as a point on the map. It would keep pointing at the old one.
                removeLines(block, "X-APPLE-STRUCTURED-LOCATION");
            } else if (group.equals(EventMapper.NOTES)) {
                text(block, "DESCRIPTION", now.string(Events.DESCRIPTION));
                // The same notes once more, as a web page. Outlook would keep showing the old ones.
                removeLines(block, "X-ALT-DESC");
            } else if (group.equals(EventMapper.STATUS)) {
                long status = now.number(Events.STATUS, Events.STATUS_CONFIRMED);
                word(block, "STATUS", status == Events.STATUS_TENTATIVE ? "TENTATIVE"
                        : status == Events.STATUS_CANCELED ? "CANCELLED" : "CONFIRMED");
                rearranged.add(block);
            } else if (group.equals(EventMapper.BUSY)) {
                word(block, "TRANSP", now.number(Events.AVAILABILITY) == Events.AVAILABILITY_FREE
                        ? "TRANSPARENT" : "OPAQUE");
            } else if (group.equals(EventMapper.PRIVACY)) {
                long access = now.number(Events.ACCESS_LEVEL);
                if (access == Events.ACCESS_DEFAULT) {
                    removeLines(block, "CLASS");
                } else {
                    word(block, "CLASS", access == Events.ACCESS_PRIVATE ? "PRIVATE"
                            : access == Events.ACCESS_CONFIDENTIAL ? "CONFIDENTIAL" : "PUBLIC");
                }
            } else if (group.equals(EventMapper.TIME)) {
                times(block, now);
                rearranged.add(block);
            } else if (group.equals(EventMapper.REMINDERS)) {
                reminders(block, now);
            } else if (group.equals(EventMapper.GUESTS)) {
                guests(block, now);
            } else if (group.equals(EventMapper.REPLY)) {
                reply(block, now);
            } else {
                continue;
            }
            changed = true;
        }
        if (changed) {
            touched.add(block);
        }
    }

    private void text(ContentLines.Block block, String name, String value) {
        String text = ContentLines.clean(value);
        ContentLines.Line line = block.line(name);
        if (text.isEmpty()) {
            if (line != null && (!line.value().isEmpty() || !rewrite)) {
                removeLines(block, name);
            }
        } else if (line == null) {
            block.add("", name, ContentLines.escape(text));
        } else {
            line.setValue(ContentLines.escape(text));
            if (!rewrite) {
                // Where a web page with the old text could be found.
                line.setParam("ALTREP", null);
            }
        }
    }

    private void word(ContentLines.Block block, String name, String word) {
        ContentLines.Line line = block.line(name);
        if (line != null) {
            line.setValue(word);
        } else if (!rewrite) {
            block.add("", name, word);
        }
    }

    private void removeLines(ContentLines.Block block, String name) {
        if (!rewrite) {
            for (ContentLines.Line line : block.lines(name)) {
                block.remove(line);
            }
        }
    }

    // ---- Times

    private void times(ContentLines.Block block, EventMapper.Row row) {
        EventMapper.Span span = EventMapper.span(row);
        EventMapper.Moment start = mapper.moment(block.line("DTSTART"), root, null);
        EventMapper.Moment end = mapper.end(block, root, start);
        Map<ContentLines.Block, Integer> shown = new IdentityHashMap<>();
        boolean repeats = repeats(block);
        for (ContentLines.Block alarm : block.blocks("VALARM")) {
            EventMapper.Reminder reminder = mapper.reminder(alarm, root, start, end, repeats);
            if (reminder != null) {
                shown.put(alarm, reminder.minutes);
            }
        }
        // Android keeps no zone of its own for the end of a series.
        String endZone = !span.endZone.isEmpty() ? span.endZone
                : EventMapper.repeats(row) && !end.date && !end.zoneId().equals(start.zoneId()) ? end.zoneId()
                : span.zone;
        ContentLines.Line startLine = block.line("DTSTART");
        set(startLine, start, span.start, span.allDay, span.zone);
        ContentLines.Line endLine = block.line("DTEND");
        ContentLines.Line length = block.line("DURATION");
        if (!rewrite && length == null && !span.allDay && span.endZone.isEmpty()
                && EventMapper.first(span.end, span.zone) != span.end) {
            // It ends in the hour that happens twice when summer time is over. Only its length says
            // which of the two is meant.
            removeLines(block, "DTEND");
            endLine = null;
            length = block.add("", "DURATION", "PT0S");
        }
        if (endLine == null && length != null && span.endZone.isEmpty()) {
            // Counted from the start as it was just written.
            long seconds = (span.end - EventMapper.first(span.start, span.zone)) / 1000L;
            if (rewrite || start.date != span.allDay || EventMapper.seconds(length.value()) != seconds) {
                length.setValue(span.allDay ? "P" + seconds / 86_400L + "D" : "PT" + seconds + "S");
            }
        } else if (endLine != null) {
            set(endLine, mapper.moment(endLine, root, start), span.end, span.allDay, endZone);
        } else if (span.end != span.start + (span.allDay ? 86_400_000L : 0L) || length != null) {
            removeLines(block, "DURATION");
            set(block.add("", "DTEND", ""), start, span.end, span.allDay, endZone);
        }
        // Reminders count from the start on the phone. One that was set to a certain time, or from
        // the end, would otherwise go off at another distance than the phone shows.
        EventMapper.Moment startNow = mapper.moment(startLine, root, null);
        EventMapper.Moment endNow = mapper.end(block, root, startNow);
        for (ContentLines.Block alarm : block.blocks("VALARM")) {
            ContentLines.Line trigger = alarm.line("TRIGGER");
            Integer minutes = shown.get(alarm);
            if (trigger == null || rewrite) {
                continue;
            }
            if (minutes != null) {
                EventMapper.Reminder reminder = mapper.reminder(alarm, root, startNow, endNow, repeats);
                if (reminder == null || reminder.minutes != minutes) {
                    before(trigger, minutes);
                }
            } else if (trigger.value().trim().matches("[0-9]{8}T[0-9]{6}Z?")) {
                long time = mapper.moment(trigger, root, start).millis() + startNow.millis() - start.millis();
                trigger.setParam("TZID", null);
                trigger.setValue(EventMapper.utc(time));
            }
        }
    }

    /** Writes a time in the form the line already has, as far as the zone is still the same one. */
    private void set(ContentLines.Line line, EventMapper.Moment old, long millis, boolean allDay, String zoneId) {
        if (allDay) {
            line.setParam("TZID", null);
            line.setParam("VALUE", "DATE");
            line.setValue(EventMapper.day(TimeZones.local(millis, ZoneOffset.UTC).toLocalDate()));
            return;
        }
        if ("DATE".equalsIgnoreCase(line.param("VALUE"))) {
            line.setParam("VALUE", null);
        }
        boolean sameZone = !old.date && old.zoneId().equals(zoneId);
        if (zoneId.equals("UTC") && (!sameZone || !line.hasParam("TZID"))) {
            line.setParam("TZID", null);
            line.setValue(EventMapper.utc(millis));
            return;
        }
        ZoneId zone = sameZone ? old.zone : ZoneId.of(zoneId);
        LocalDateTime local = TimeZones.local(millis, zone);
        if (!sameZone) {
            line.setParam("TZID", zoneId);
            define(zoneId, zone, local);
        } else if (line.value().isEmpty()) {
            // A new line for the same zone as the start says so in the same way.
            like(line, old, null);
        }
        line.setValue(EventMapper.localText(local));
    }

    /** Adds the rules of a zone the file didn't need until now. */
    private void define(String zoneId, ZoneId zone, LocalDateTime from) {
        for (ContentLines.Block known : root.blocks("VTIMEZONE")) {
            ContentLines.Line id = known.line("TZID");
            if (id != null && id.text().trim().equals(zoneId)) {
                return;
            }
        }
        root.addBefore("VEVENT", TimeZones.definition(zoneId, zone, from));
    }

    /** Gives a line the zone of {@code start}, the way the start of {@code series} names it. */
    private void like(ContentLines.Line line, EventMapper.Moment start, ContentLines.Block series) {
        ContentLines.Line model = null;
        for (ContentLines.Block block : series == null ? root.blocks("VEVENT") : Collections.singletonList(series)) {
            ContentLines.Line candidate = block.line("DTSTART");
            if (candidate != null && model == null) {
                EventMapper.Moment moment = mapper.moment(candidate, root, null);
                model = moment.date == start.date && moment.zoneId().equals(start.zoneId()) ? candidate : null;
            }
        }
        line.setParam("TZID", model != null && model.hasParam("TZID") ? model.param("TZID") : null);
        line.setParam("VALUE", start.date ? "DATE" : null);
    }

    /** A time in the form the start of its series has. */
    private static String form(EventMapper.Moment moment, ContentLines.Line start) {
        return moment.date ? EventMapper.day(moment.local.toLocalDate())
                : start.value().trim().endsWith("Z") ? EventMapper.utc(moment.millis())
                : EventMapper.localText(moment.local);
    }

    /**
     * After the start of a series was changed: takes everything along that counts from it, except
     * for rules and dates that were changed themselves.
     */
    private void move(ContentLines.Block series, EventMapper.Moment before, boolean rules, boolean skips) {
        ContentLines.Line startLine = series.line("DTSTART");
        EventMapper.Moment start = mapper.moment(startLine, root, null);
        boolean same = before.date == start.date && before.zoneId().equals(start.zoneId())
                && before.local.equals(start.local);
        if (same || rewrite) {
            return;
        }
        shift = new EventMapper.Shift(before, start);
        for (ContentLines.Block block : root.blocks("VEVENT")) {
            ContentLines.Line id = block.line("RECURRENCE-ID");
            if (id != null) {
                EventMapper.Moment instance = EventMapper.instance(mapper.moment(id, root, before), before);
                EventMapper.Moment next = shift.of(instance);
                moved.put(EventMapper.occurrenceKey(instance), EventMapper.occurrenceKey(next));
                like(id, start, series);
                id.setValue(form(next, startLine));
            }
        }
        if (rules) {
            for (ContentLines.Line line : series.lines("RRULE")) {
                line.setValue(movedUntil(line, before));
            }
        }
        if (skips) {
            moveDates(series, "RDATE", before, start);
            moveDates(series, "EXDATE", before, start);
        }
    }

    private void moveDates(ContentLines.Block series, String name, EventMapper.Moment before,
                           EventMapper.Moment start) {
        ContentLines.Line startLine = series.line("DTSTART");
        for (ContentLines.Line line : series.lines(name)) {
            List<String> values = new ArrayList<>();
            boolean period = false;
            for (String value : line.value().split(",")) {
                if (value.trim().isEmpty()) {
                    continue;
                }
                String[] parts = value.trim().split("/", 2);
                EventMapper.Moment first = EventMapper.instance(mapper.moment(parts[0], line, root, before), before);
                String text = form(shift.of(first), startLine);
                if (parts.length > 1 && !start.date) {
                    period = true;
                    text += "/" + (parts[1].toUpperCase(Locale.US).startsWith("P") ? parts[1]
                            : form(shift.of(mapper.moment(parts[1], line, root, before)), startLine));
                }
                values.add(text);
            }
            like(line, start, series);
            if (period) {
                line.setParam("VALUE", "PERIOD");
            }
            line.setValue(ContentLines.join(values, ','));
        }
    }

    /** A rule that ends on a certain day still ends with the same occurrence after it was moved. */
    private String movedUntil(ContentLines.Line line, EventMapper.Moment before) {
        List<String> parts = new ArrayList<>(Arrays.asList(line.value().split(";")));
        for (int i = 0; i < parts.size(); i++) {
            String part = parts.get(i).trim();
            if (!part.toUpperCase(Locale.US).startsWith("UNTIL=")) {
                continue;
            }
            String value = part.substring(6).trim();
            boolean day = value.length() < 15;
            EventMapper.Moment until = mapper.moment(value, line, root, before);
            if (day && !before.date) {
                until = new EventMapper.Moment(false, until.local.toLocalDate().atTime(23, 59, 59), before.zone);
            }
            EventMapper.Moment next = shift.of(until);
            parts.set(i, "UNTIL=" + (next.date || day && !before.date ? EventMapper.day(next.local.toLocalDate())
                    : EventMapper.utc(next.millis())));
        }
        return ContentLines.join(parts, ';');
    }

    // ---- Repeats

    private void repeat(ContentLines.Block series, EventMapper.Row was, EventMapper.Row now, Set<String> groups) {
        EventMapper.Moment start = mapper.moment(series.line("DTSTART"), root, null);
        boolean rules = groups.contains(EventMapper.REPEATS) && (rewrite
                || !mapper.content(was, EventMapper.REPEATS).equals(mapper.content(now, EventMapper.REPEATS)));
        boolean skips = groups.contains(EventMapper.SKIPS) && (rewrite
                || !mapper.content(was, EventMapper.SKIPS).equals(mapper.content(now, EventMapper.SKIPS)));
        if (rules || skips) {
            touched.add(series);
            rearranged.add(series);
            if (!EventMapper.repeats(now)) {
                for (String name : new String[]{"RRULE", "RDATE", "EXRULE", "EXDATE"}) {
                    removeLines(series, name);
                }
                dropGone(series, was);
                return;
            }
        }
        if (rules) {
            rules(series, "RRULE", EventMapper.rulesOf(now, Events.RRULE));
            rules(series, "EXRULE", EventMapper.rulesOf(now, Events.EXRULE));
        }
        if (skips) {
            dates(series, "RDATE", start, EventMapper.times(now, Events.RDATE));
            dates(series, "EXDATE", start, EventMapper.times(now, Events.EXDATE));
        }
        if (rules) {
            dropGone(series, was);
        }
    }

    private void rules(ContentLines.Block block, String name, List<String> rules) {
        List<ContentLines.Line> lines = block.lines(name);
        for (int i = 0; i < Math.max(rules.size(), lines.size()); i++) {
            if (i >= rules.size()) {
                block.remove(lines.get(i));
            } else if (i >= lines.size()) {
                block.add("", name, rules.get(i));
            } else {
                lines.get(i).setValue(rules.get(i));
            }
        }
    }

    /**
     * Removes what a series has to say about occurrences it no longer has. One that never fitted in
     * stays: somebody will have had a reason for it.
     *
     * @param was the series as it was before
     */
    private void dropGone(ContentLines.Block series, EventMapper.Row was) {
        EventMapper.Moment start = mapper.moment(series.line("DTSTART"), root, null);
        for (ContentLines.Block block : root.blocks("VEVENT")) {
            String occurrence = occurrenceOf(root, block);
            if (!occurrence.isEmpty() && !rewrite && (!repeats(series) || EventMapper.occurs(was, origin(occurrence))
                    && !occurs(series, start, EventMapper.occurrenceMillis(occurrence)))) {
                dropped.add(origin(occurrence));
                root.remove(block);
            }
        }
    }

    /** Which occurrence a block is about, "" for the series itself. */
    private String occurrenceOf(ContentLines.Block calendar, ContentLines.Block block) {
        ContentLines.Line id = block.line("RECURRENCE-ID");
        if (id == null) {
            return "";
        }
        ContentLines.Block series = null;
        for (ContentLines.Block other : calendar.blocks("VEVENT")) {
            if (other.line("RECURRENCE-ID") == null
                    && (series == null || EventMapper.sequence(other) > EventMapper.sequence(series))) {
                series = other;
            }
        }
        EventMapper.Moment start = series == null ? null : mapper.moment(series.line("DTSTART"), calendar, null);
        return EventMapper.occurrenceKey(EventMapper.instance(mapper.moment(id, calendar, start), start));
    }

    /** Removes every block about one occurrence; some files have an outdated one beside the current one. */
    private boolean removeBlocks(ContentLines.Block calendar, String occurrence) {
        List<ContentLines.Block> found = new ArrayList<>();
        for (ContentLines.Block block : calendar.blocks("VEVENT")) {
            if (block.line("RECURRENCE-ID") != null && occurrenceOf(calendar, block).equals(occurrence)) {
                found.add(block);
            }
        }
        for (ContentLines.Block block : found) {
            calendar.remove(block);
        }
        return !found.isEmpty();
    }

    /** What an occurrence was called before the series was moved. */
    private String origin(String occurrence) {
        for (Map.Entry<String, String> entry : moved.entrySet()) {
            if (entry.getValue().equals(occurrence)) {
                return entry.getKey();
            }
        }
        return occurrence;
    }

    /** Takes out the dates that are gone and adds the new ones; the others keep their form. */
    private void dates(ContentLines.Block block, String name, EventMapper.Moment start, Set<Long> times) {
        TreeSet<Long> wanted = new TreeSet<>(times);
        boolean extra = name.equals("RDATE");
        if (extra) {
            // Android's list may begin with the first occurrence; in the file that is the start.
            wanted.remove(start.millis());
        }
        for (ContentLines.Line line : block.lines(name)) {
            List<String> keep = new ArrayList<>();
            for (String value : line.value().split(",")) {
                boolean period = value.indexOf('/') >= 0;
                long millis = value.trim().isEmpty() ? Long.MIN_VALUE : mapper.dateMillis(value, line, root, start);
                boolean first = extra && millis == start.millis();
                if ((first || wanted.contains(millis)) && (!rewrite || period || first)) {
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
            addDate(block, name, start, millis);
        }
    }

    private void addDate(ContentLines.Block block, String name, EventMapper.Moment start, long millis) {
        ContentLines.Line line = block.add("", name, "");
        like(line, start, block);
        if (name.equals("EXDATE")) {
            name(line, start, millis);
        } else {
            set(line, start, millis, start.date, start.zoneId());
        }
    }

    /** Fills a line that names one of the occurrences of a series. */
    private void name(ContentLines.Line line, EventMapper.Moment start, long millis) {
        set(line, start, millis, start.date, start.zoneId());
        if (!start.date && !line.value().endsWith("Z")) {
            line.setValue(EventMapper.localText(EventMapper.meant(millis, start)));
        }
    }

    // ---- Single occurrences

    private static boolean repeats(ContentLines.Block block) {
        return !block.lines("RRULE").isEmpty() || !block.lines("RDATE").isEmpty();
    }

    /**
     * Finds out which occurrence the phone means, after the series may have been moved: it can have
     * been changed before that or after. Null when it is neither, as when the series was moved twice
     * since it was last fetched.
     */
    private String place(String occurrence, ContentLines.Block series, EventMapper.Moment before, boolean known) {
        if (series == null || shift == null && known) {
            return occurrence;
        }
        if (moved.containsKey(occurrence)) {
            return moved.get(occurrence);
        }
        EventMapper.Moment start = mapper.moment(series.line("DTSTART"), root, null);
        long millis = EventMapper.occurrenceMillis(occurrence);
        if (shift == null) {
            // A series of days has no occurrence at a certain time, nor the other way round.
            return start.date == occurrence.length() < 15 && occurs(series, start, millis) ? occurrence : null;
        }
        if (known || occurs(series, start, millis)) {
            return EventMapper.occurrenceKey(millis, start.date);
        }
        EventMapper.Moment next = shift.of(millis);
        return occurs(series, start, next.millis()) ? EventMapper.occurrenceKey(next) : null;
    }

    private boolean occurs(ContentLines.Block series, EventMapper.Moment start, long instance) {
        List<String> rules = new ArrayList<>();
        for (ContentLines.Line line : series.lines("RRULE")) {
            rules.add(EventMapper.rule(line.value(), start));
        }
        Set<Long> dates = new HashSet<>();
        for (ContentLines.Line line : series.lines("RDATE")) {
            for (String value : line.value().split(",")) {
                if (!value.trim().isEmpty()) {
                    dates.add(mapper.dateMillis(value, line, root, start));
                }
            }
        }
        return EventMapper.occurs(start, rules, dates, instance);
    }

    /** Cancels one occurrence: the series leaves it out, and what was said about it goes. */
    private void cancel(ContentLines.Block series, String place) throws DavFormat.UnwritableException {
        dropOccurrence(place);
        if (series == null) {
            if (root.blocks("VEVENT").isEmpty()) {
                throw new DavFormat.UnwritableException("nothing would be left");
            }
            return;
        }
        EventMapper.Moment start = mapper.moment(series.line("DTSTART"), root, null);
        long millis = EventMapper.occurrenceMillis(place);
        for (ContentLines.Line line : series.lines("EXDATE")) {
            for (String value : line.value().split(",")) {
                if (!value.trim().isEmpty() && mapper.dateMillis(value, line, root, start) == millis) {
                    return;
                }
            }
        }
        addDate(series, "EXDATE", start, millis);
        touched.add(series);
        rearranged.add(series);
    }

    private void dropOccurrence(String place) {
        if (removeBlocks(root, place)) {
            dropped.add(origin(place));
        }
    }

    /** Takes a date out of those the series leaves out. */
    private void include(ContentLines.Block series, String place) {
        EventMapper.Moment start = mapper.moment(series.line("DTSTART"), root, null);
        long millis = EventMapper.occurrenceMillis(place);
        for (ContentLines.Line line : series.lines("EXDATE")) {
            List<String> keep = new ArrayList<>();
            for (String value : line.value().split(",")) {
                if (value.trim().isEmpty() || mapper.dateMillis(value, line, root, start) != millis) {
                    keep.add(value);
                }
            }
            if (keep.isEmpty()) {
                series.remove(line);
                touched.add(series);
            } else if (keep.size() < line.value().split(",").length) {
                line.setValue(ContentLines.join(keep, ','));
                touched.add(series);
            }
        }
    }

    /** A new set of details for one occurrence, which begins as a copy of everything the series says. */
    private ContentLines.Block occurrence(ContentLines.Block series, String place) {
        ContentLines.Block block = plain(series, place);
        root.addAfter("VEVENT", block);
        return block;
    }

    /** What a file would say about an occurrence that is like all the others. */
    private ContentLines.Block plain(ContentLines.Block series, String place) {
        ContentLines.Block block = series.copy();
        for (String name : new String[]{"RRULE", "RDATE", "EXRULE", "EXDATE"}) {
            removeLines(block, name);
        }
        for (ContentLines.Block alarm : block.blocks("VALARM")) {
            // These name one particular reminder and when somebody has seen it.
            for (String name : new String[]{"UID", "X-WR-ALARMUID", "ACKNOWLEDGED", "X-MOZ-LASTACK"}) {
                removeLines(alarm, name);
            }
        }
        EventMapper.Moment start = mapper.moment(series.line("DTSTART"), root, null);
        EventMapper.Moment end = mapper.end(series, root, start);
        long millis = EventMapper.occurrenceMillis(place);
        ContentLines.Line id = block.add("", "RECURRENCE-ID", "");
        like(id, start, series);
        name(id, start, millis);
        set(block.line("DTSTART"), start, millis, start.date, start.zoneId());
        ContentLines.Line endLine = block.line("DTEND");
        if (endLine != null) {
            set(endLine, mapper.moment(endLine, root, start), millis + end.millis() - start.millis(), start.date,
                    end.zoneId());
        }
        return block;
    }

    // ---- Guests and reminders

    private void guests(ContentLines.Block block, EventMapper.Row now) {
        List<EventMapper.Guest> wanted = EventMapper.guestsOf(now);
        List<EventMapper.Guest> found = new ArrayList<>();
        for (ContentLines.Line line : block.lines("ATTENDEE")) {
            EventMapper.Guest old = EventMapper.guest(line, "");
            if (old == null) {
                // Somebody without an email address. The phone can't show them, so it can't remove them.
                continue;
            }
            EventMapper.Guest guest = EventMapper.find(wanted, old.email);
            if (guest == null) {
                block.remove(line);
                continue;
            }
            found.add(guest);
            if (!guest.name.equals(old.name) || rewrite && !guest.name.isEmpty()) {
                line.setParam("CN", guest.name.isEmpty() ? null : guest.name);
            }
            if (guest.type != old.type) {
                type(line, guest.type);
            }
        }
        ContentLines.Line organizer = block.line("ORGANIZER");
        boolean hosting = !CalendarAddress.email(mapper.owner).isEmpty() && mapper.organizer(now).isEmpty();
        for (EventMapper.Guest guest : wanted) {
            if (found.contains(guest)) {
                continue;
            }
            ContentLines.Line line = block.add("", "ATTENDEE", "mailto:" + guest.email);
            if (!guest.name.isEmpty()) {
                line.setParam("CN", guest.name);
            }
            type(line, guest.type);
            if (mapper.isOwner(guest.email) && hosting) {
                line.setParam("PARTSTAT", "ACCEPTED");
            } else {
                line.setParam("PARTSTAT", "NEEDS-ACTION");
                line.setParam("RSVP", "TRUE");
            }
        }
        if (organizer == null && !wanted.isEmpty()) {
            // Without somebody who invites, the server writes to nobody. An invitation that was
            // added on the phone names who sent it.
            String host = CalendarAddress.email(hosting ? mapper.owner : mapper.organizer(now));
            if (!host.isEmpty()) {
                block.add("", "ORGANIZER", "mailto:" + host);
            }
        }
    }

    private static void type(ContentLines.Line line, int type) {
        line.setParam("CUTYPE", type == Attendees.TYPE_RESOURCE ? "RESOURCE" : "INDIVIDUAL");
        line.setParam("ROLE", type == Attendees.TYPE_OPTIONAL ? "OPT-PARTICIPANT" : "REQ-PARTICIPANT");
    }

    private void reply(ContentLines.Block block, EventMapper.Row now) throws DavFormat.UnwritableException {
        EventMapper.Guest mine = EventMapper.find(EventMapper.guestsOf(now), mapper.owner.trim());
        if (mine == null) {
            // Taken off the list, which the guests take care of.
            return;
        }
        for (ContentLines.Line line : block.lines("ATTENDEE")) {
            EventMapper.Guest guest = EventMapper.guest(line, "");
            if (guest != null && mapper.isOwner(guest.email)) {
                line.setParam("PARTSTAT", mine.status == Attendees.ATTENDEE_STATUS_ACCEPTED ? "ACCEPTED"
                        : mine.status == Attendees.ATTENDEE_STATUS_DECLINED ? "DECLINED"
                        : mine.status == Attendees.ATTENDEE_STATUS_TENTATIVE ? "TENTATIVE" : "NEEDS-ACTION");
                return;
            }
        }
        if (!rewrite) {
            throw new DavFormat.UnwritableException("the owner isn't among the guests");
        }
    }

    private void reminders(ContentLines.Block block, EventMapper.Row now) {
        EventMapper.Moment start = mapper.moment(block.line("DTSTART"), root, null);
        EventMapper.Moment end = mapper.end(block, root, start);
        boolean repeats = repeats(block);
        List<EventMapper.Reminder> added = EventMapper.remindersOf(now);
        List<EventMapper.Reminder> wanted = EventMapper.remindersOf(now);
        List<ContentLines.Block> gone = new ArrayList<>();
        for (ContentLines.Block alarm : block.blocks("VALARM")) {
            EventMapper.Reminder old = mapper.reminder(alarm, root, start, end, repeats);
            if (old == null) {
                // Not shown on the phone, so its absence there means nothing.
                continue;
            }
            if (!EventMapper.contains(wanted, old)) {
                gone.add(alarm);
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
        for (ContentLines.Block alarm : gone) {
            // A reminder that was only set to another time keeps its sound and whatever else it has.
            boolean mail = EventMapper.upper(alarm, "ACTION").equals("EMAIL");
            EventMapper.Reminder next = null;
            for (EventMapper.Reminder reminder : added) {
                if (next == null && mail == (reminder.method == Reminders.METHOD_EMAIL)) {
                    next = reminder;
                }
            }
            if (next == null) {
                block.remove(alarm);
                continue;
            }
            added.remove(next);
            before(alarm.line("TRIGGER"), next.minutes);
            for (String name : new String[]{"ACKNOWLEDGED", "X-MOZ-LASTACK"}) {
                removeLines(alarm, name);
            }
        }
        for (EventMapper.Reminder reminder : added) {
            boolean mail = reminder.method == Reminders.METHOD_EMAIL;
            ContentLines.Block alarm = ContentLines.Block.create("VALARM");
            alarm.add("", "ACTION", mail ? "EMAIL" : "DISPLAY");
            alarm.add("", "TRIGGER", "-PT" + reminder.minutes + "M");
            if (mail) {
                alarm.add("", "SUMMARY", "Reminder");
            }
            alarm.add("", "DESCRIPTION", "Reminder");
            block.add(alarm);
        }
    }

    private static void before(ContentLines.Line trigger, int minutes) {
        trigger.setParam("VALUE", null);
        trigger.setParam("TZID", null);
        trigger.setParam("RELATED", null);
        trigger.setValue("-PT" + minutes + "M");
    }

    // ------------------------------------------------------------
    //  Finishing
    // ------------------------------------------------------------

    /**
     * Notes that something was changed. Guests' calendars tell a new arrangement from an old one by
     * the sequence number, which only the one who invites may raise.
     */
    private void stamp() {
        String time = EventMapper.utc(now / 1000L * 1000L);
        for (ContentLines.Block block : touched) {
            ContentLines.Line line = block.line("LAST-MODIFIED");
            if (line != null) {
                line.setValue(time);
            }
            ContentLines.Line organizer = block.line("ORGANIZER");
            if (!rearranged.contains(block) || organizer == null
                    || !mapper.isOwner(EventMapper.email(organizer)) || block.lines("ATTENDEE").isEmpty()) {
                continue;
            }
            line = block.line("SEQUENCE");
            String next = Integer.toString(EventMapper.sequence(block) + 1);
            if (line == null) {
                block.add("", "SEQUENCE", next);
            } else {
                line.setValue(next);
            }
            line = block.line("DTSTAMP");
            if (line != null) {
                line.setValue(time);
            }
        }
    }

    /** Reads the result again. Nothing may be different that nobody changed. */
    private void check(String before, String after, EventMapper.Unit phone, Set<String> details)
            throws ContentLines.DamagedException, DavFormat.UnwritableException {
        ContentLines.Document old = EventMapper.parse(before);
        ContentLines.Document next = EventMapper.parse(after);
        EventMapper.Unit was = mapper.toPhone(old);
        EventMapper.Unit is = mapper.toPhone(next);
        for (String occurrence : dropped) {
            removeBlocks(old.root, occurrence);
        }
        for (String occurrence : created) {
            removeBlocks(next.root, occurrence);
        }
        Set<String> allowed = lines(details);
        for (String name : ContentLines.missing(old.root, next.root)) {
            if (!allowed(name, allowed)) {
                throw new DavFormat.UnwritableException("would lose " + name);
            }
        }
        for (String name : ContentLines.missing(next.root, old.root)) {
            if (!allowed(name, allowed) && !name.startsWith("VTIMEZONE/")) {
                throw new DavFormat.UnwritableException("would add " + name);
            }
        }

        EventMapper.Row series = is.row("");
        Set<String> expected = new HashSet<>(created);
        for (EventMapper.Row row : was.rows) {
            if (!dropped.contains(row.occurrence)) {
                expected.add(moved.containsKey(row.occurrence) ? moved.get(row.occurrence) : row.occurrence);
            }
        }
        for (EventMapper.Row row : is.rows) {
            if (!expected.remove(row.occurrence)) {
                throw new DavFormat.UnwritableException("would change another occurrence");
            }
            String origin = created.contains(row.occurrence) ? row.occurrence : origin(row.occurrence);
            EventMapper.Row source = created.contains(row.occurrence) ? null : was.row(origin);
            String name = row.occurrence.isEmpty() ? "" : sources.get(row.occurrence);
            EventMapper.Row mine = name == null ? null : phone.row(name);
            Set<String> groups = name == null ? Collections.<String>emptySet() : EventMapper.groups(details, name);
            for (String group : new String[]{EventMapper.TITLE, EventMapper.PLACE, EventMapper.NOTES,
                    EventMapper.TIME, EventMapper.STATUS, EventMapper.BUSY, EventMapper.PRIVACY, EventMapper.COLOR,
                    EventMapper.REMINDERS, EventMapper.GUESTS, EventMapper.REPLY, EventMapper.ANSWERS,
                    EventMapper.REPEATS, EventMapper.SKIPS}) {
                boolean rows = group.equals(EventMapper.REPEATS) || group.equals(EventMapper.SKIPS);
                EventMapper.Row wanted = mine != null && groups.contains(group) ? mine
                        : source != null ? source : EventMapper.usual(series, row.occurrence);
                if (rows && !(row.occurrence.isEmpty() && compares(group, groups, details))) {
                    continue;
                }
                if (group.equals(EventMapper.ANSWERS) && groups.contains(EventMapper.GUESTS)
                        || group.equals(EventMapper.REPLY) && groups.contains(EventMapper.GUESTS)
                        && !groups.contains(EventMapper.REPLY)
                        || group.equals(EventMapper.REMINDERS) && groups.contains(EventMapper.TIME)
                        && !groups.contains(EventMapper.REMINDERS)) {
                    // These follow from the others.
                    continue;
                }
                if (!mapper.content(wanted, group).equals(mapper.content(row, group))) {
                    throw new DavFormat.UnwritableException("would change the " + group + " wrongly");
                }
            }
        }
        if (!expected.isEmpty()) {
            throw new DavFormat.UnwritableException("would lose an occurrence");
        }
        if (series != null) {
            checkSkips(was.row(""), series, phone, EventMapper.groups(details, ""));
        }
    }

    /**
     * The dates a series leaves out have to be the ones it left out before, or those the phone has
     * if they were changed there, apart from the occurrences that were cancelled or that take place
     * after all.
     */
    private void checkSkips(EventMapper.Row was, EventMapper.Row is, EventMapper.Unit phone, Set<String> groups)
            throws DavFormat.UnwritableException {
        Set<Long> expected = EventMapper.times(groups.contains(EventMapper.SKIPS) ? phone.row("") : was,
                Events.EXDATE);
        if (shift != null && !groups.contains(EventMapper.SKIPS)) {
            Set<Long> next = new TreeSet<>();
            for (Long time : expected) {
                next.add(shift.of(time).millis());
            }
            expected = next;
        }
        if (!EventMapper.repeats(is)) {
            expected.clear();
        }
        for (Map.Entry<String, String> changed : sources.entrySet()) {
            long time = EventMapper.occurrenceMillis(changed.getKey());
            if (phone.row(changed.getValue()).cancelled()) {
                expected.add(time);
            } else {
                expected.remove(time);
            }
        }
        if (!EventMapper.times(is, Events.EXDATE).equals(expected)) {
            throw new DavFormat.UnwritableException("would leave out the wrong dates");
        }
    }

    /** Whether a series' rules or left-out dates should come out as they went in. */
    private boolean compares(String group, Set<String> groups, Set<String> details) {
        if (group.equals(EventMapper.REPEATS)) {
            return shift == null || groups.contains(group);
        }
        return EventMapper.occurrences(details).isEmpty()
                && (groups.contains(group) || shift == null && !groups.contains(EventMapper.REPEATS));
    }

    /** The lines that belong to some details, and those that go along with every change. */
    private static Set<String> lines(Set<String> details) {
        Set<String> out = new HashSet<>(STAMPS);
        for (String detail : details) {
            String group = EventMapper.group(detail);
            String names = group.equals(EventMapper.TITLE) ? "SUMMARY"
                    : group.equals(EventMapper.PLACE) ? "LOCATION X-APPLE-STRUCTURED-LOCATION"
                    : group.equals(EventMapper.NOTES) ? "DESCRIPTION X-ALT-DESC"
                    : group.equals(EventMapper.TIME)
                    ? "DTSTART DTEND DURATION RRULE RDATE EXDATE RECURRENCE-ID VALARM/TRIGGER"
                    : group.equals(EventMapper.REPEATS) ? "RRULE EXRULE RDATE EXDATE"
                    : group.equals(EventMapper.STATUS) ? "STATUS"
                    : group.equals(EventMapper.BUSY) ? "TRANSP"
                    : group.equals(EventMapper.PRIVACY) ? "CLASS"
                    : group.equals(EventMapper.REMINDERS) ? "VALARM/"
                    : group.equals(EventMapper.GUESTS) ? "ATTENDEE ORGANIZER"
                    : group.equals(EventMapper.REPLY) ? "ATTENDEE"
                    : group.equals(EventMapper.SKIPS) ? "EXDATE RDATE" : "EXDATE";
            out.addAll(Arrays.asList(names.split(" ")));
            if (!EventMapper.occurrence(detail).isEmpty()) {
                // One that was cancelled may take place again.
                out.add("EXDATE");
            }
        }
        return out;
    }

    private static boolean allowed(String name, Set<String> allowed) {
        String plain = name.startsWith("VEVENT/") ? name.substring(7) : "";
        return allowed.contains(plain) || plain.startsWith("VALARM/") && allowed.contains("VALARM/");
    }

    // ------------------------------------------------------------
    //  New events
    // ------------------------------------------------------------

    static String create(EventMapper mapper, EventMapper.Unit phone, String uid, long now, Set<String> homeless)
            throws DavFormat.UnwritableException {
        EventMapper.Row first = phone.row("");
        if (first == null) {
            throw new DavFormat.UnwritableException("the event itself is missing");
        }
        ContentLines.Block root = ContentLines.Block.create("VCALENDAR");
        root.add("", "VERSION", "2.0");
        root.add("", "PRODID", PRODUCT);
        root.add("", "CALSCALE", "GREGORIAN");
        ContentLines.Block event = ContentLines.Block.create("VEVENT");
        String time = EventMapper.utc(now / 1000L * 1000L);
        event.add("", "UID", ContentLines.escape(uid));
        event.add("", "DTSTAMP", time);
        event.add("", "CREATED", time);
        event.add("", "LAST-MODIFIED", time);
        root.add(event);
        EventWriter writer = new EventWriter(mapper, new ContentLines.Document(root), now, false);
        writer.made = true;
        try {
            // A start to begin with. All the rest is then one big change.
            EventMapper.Span span = EventMapper.span(first);
            writer.set(event.add("", "DTSTART", ""), new EventMapper.Moment(true, LocalDate.of(1970, 1, 1)
                    .atStartOfDay(), ZoneOffset.UTC), span.start, span.allDay, span.zone);
            EventMapper.Unit blank = mapper.toPhone(writer.document);
            Set<String> details = mapper.unsaved(mapper.fingerprint(phone).groups(), phone, blank);
            for (String detail : new ArrayList<>(details)) {
                // Occurrences count as changed where they differ from the series, not from nothing.
                String occurrence = EventMapper.occurrence(detail);
                String group = EventMapper.group(detail);
                if (!occurrence.isEmpty() && !group.equals(EventMapper.SKIP) && mapper.content(EventMapper.usual(
                        first, occurrence), group).equals(mapper.content(phone.row(occurrence), group))) {
                    details.remove(detail);
                }
            }
            String before = writer.document.text();
            writer.apply(phone, details);
            String out = writer.document.text();
            writer.check(before, out, phone, details);
            homeless.addAll(writer.homeless);
            return out;
        } catch (ContentLines.DamagedException e) {
            throw new DavFormat.UnwritableException(String.valueOf(e.getMessage()));
        } catch (RuntimeException e) {
            throw new DavFormat.UnwritableException("a date or number can't be read");
        }
    }

    // ------------------------------------------------------------
    //  The self-check
    // ------------------------------------------------------------

    /**
     * Works out what sending an event back would do to it, without sending anything: first with
     * nothing changed on the phone, then with every detail written anew. Returns what would be
     * lost or altered, empty when nothing would.
     */
    static List<String> selfCheck(EventMapper mapper, String text, EventMapper.Unit phone) {
        List<String> out = new ArrayList<>();
        try {
            ContentLines.Document original = EventMapper.parse(text);
            if (!original.text().equals(text)) {
                out.add("file");
            }
            EventMapper.Unit there = mapper.toPhone(original);
            Set<String> details = mapper.unsaved(mapper.fingerprint(phone).groups(), phone, there);
            for (String detail : details) {
                addNames(out, Collections.singletonList(EventMapper.group(detail)), null);
            }

            ContentLines.Document rewritten = EventMapper.parse(text);
            EventWriter writer = new EventWriter(mapper, rewritten, 0L, true);
            for (Map.Entry<String, ContentLines.Block> entry : mapper.blocks(rewritten).entrySet()) {
                EventMapper.Row row = phone.row(entry.getKey());
                if (row == null) {
                    throw new ContentLines.DamagedException("an occurrence is missing on the phone");
                }
                Set<String> groups = new TreeSet<>(Arrays.asList(EventMapper.TITLE, EventMapper.PLACE,
                        EventMapper.NOTES, EventMapper.TIME, EventMapper.STATUS, EventMapper.BUSY,
                        EventMapper.PRIVACY, EventMapper.REMINDERS, EventMapper.GUESTS, EventMapper.REPLY));
                if (entry.getKey().isEmpty() && EventMapper.repeats(row)) {
                    groups.add(EventMapper.REPEATS);
                    groups.add(EventMapper.SKIPS);
                }
                writer.change(entry.getValue(), there.row(entry.getKey()), row, groups);
                writer.repeat(entry.getValue(), there.row(entry.getKey()), row, groups);
            }
            rewritten = EventMapper.parse(rewritten.text());
            addNames(out, ContentLines.missing(original.root, rewritten.root), MAPPED_LINES);
            List<String> differences = mapper.fingerprint(there).differences(
                    mapper.fingerprint(mapper.toPhone(rewritten)));
            if (differences != null) {
                for (String detail : differences) {
                    addNames(out, Collections.singletonList(EventMapper.group(detail)), null);
                }
            }
            for (ContentLines.Block block : original.root.blocks("VEVENT")) {
                for (ContentLines.Line line : block.lines("RRULE")) {
                    for (String part : line.value().toUpperCase(Locale.US).split(";")) {
                        if (part.indexOf('=') > 0
                                && !EventMapper.RULE_PARTS.contains(part.substring(0, part.indexOf('=')))) {
                            addNames(out, Collections.singletonList("RRULE"), null);
                        }
                    }
                }
            }
        } catch (ContentLines.DamagedException | DavFormat.UnwritableException | RuntimeException e) {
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
