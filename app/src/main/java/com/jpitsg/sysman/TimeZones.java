package com.jpitsg.sysman;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Turns the time zone names found in calendar files into ones Android knows, and writes the
 * definitions a file needs for zones that come from the phone.
 *
 * <p>Most files use the standard names. Outlook uses its own, some programs put a path in front of
 * the standard one, and some make names up. For those, the definition inside the file decides: a
 * standard zone that follows the same rules is used. Only when there is none of that does the
 * phone's own zone have to do.
 */
final class TimeZones {
    /** Outlook's names and what they stand for, from the Unicode CLDR. */
    private static final String WINDOWS = ""
            + "AUS Central Standard Time=Australia/Darwin|AUS Eastern Standard Time=Australia/Sydney|"
            + "Afghanistan Standard Time=Asia/Kabul|Alaskan Standard Time=America/Anchorage|"
            + "Aleutian Standard Time=America/Adak|Altai Standard Time=Asia/Barnaul|"
            + "Arab Standard Time=Asia/Riyadh|Arabian Standard Time=Asia/Dubai|"
            + "Arabic Standard Time=Asia/Baghdad|Argentina Standard Time=America/Buenos_Aires|"
            + "Astrakhan Standard Time=Europe/Astrakhan|Atlantic Standard Time=America/Halifax|"
            + "Aus Central W. Standard Time=Australia/Eucla|Azerbaijan Standard Time=Asia/Baku|"
            + "Azores Standard Time=Atlantic/Azores|Bahia Standard Time=America/Bahia|"
            + "Bangladesh Standard Time=Asia/Dhaka|Belarus Standard Time=Europe/Minsk|"
            + "Bougainville Standard Time=Pacific/Bougainville|Canada Central Standard Time=America/Regina|"
            + "Cape Verde Standard Time=Atlantic/Cape_Verde|Caucasus Standard Time=Asia/Yerevan|"
            + "Cen. Australia Standard Time=Australia/Adelaide|"
            + "Central America Standard Time=America/Guatemala|Central Asia Standard Time=Asia/Almaty|"
            + "Central Brazilian Standard Time=America/Cuiaba|Central Europe Standard Time=Europe/Budapest|"
            + "Central European Standard Time=Europe/Warsaw|"
            + "Central Pacific Standard Time=Pacific/Guadalcanal|Central Standard Time=America/Chicago|"
            + "Central Standard Time (Mexico)=America/Mexico_City|"
            + "Chatham Islands Standard Time=Pacific/Chatham|China Standard Time=Asia/Shanghai|"
            + "Cuba Standard Time=America/Havana|Dateline Standard Time=Etc/GMT+12|"
            + "E. Africa Standard Time=Africa/Nairobi|E. Australia Standard Time=Australia/Brisbane|"
            + "E. Europe Standard Time=Europe/Chisinau|E. South America Standard Time=America/Sao_Paulo|"
            + "Easter Island Standard Time=Pacific/Easter|Eastern Standard Time=America/New_York|"
            + "Eastern Standard Time (Mexico)=America/Cancun|Egypt Standard Time=Africa/Cairo|"
            + "Ekaterinburg Standard Time=Asia/Yekaterinburg|FLE Standard Time=Europe/Kiev|"
            + "Fiji Standard Time=Pacific/Fiji|GMT Standard Time=Europe/London|"
            + "GTB Standard Time=Europe/Bucharest|Georgian Standard Time=Asia/Tbilisi|"
            + "Greenland Standard Time=America/Godthab|Greenwich Standard Time=Atlantic/Reykjavik|"
            + "Haiti Standard Time=America/Port-au-Prince|Hawaiian Standard Time=Pacific/Honolulu|"
            + "India Standard Time=Asia/Calcutta|Iran Standard Time=Asia/Tehran|"
            + "Israel Standard Time=Asia/Jerusalem|Jordan Standard Time=Asia/Amman|"
            + "Kaliningrad Standard Time=Europe/Kaliningrad|Korea Standard Time=Asia/Seoul|"
            + "Libya Standard Time=Africa/Tripoli|Line Islands Standard Time=Pacific/Kiritimati|"
            + "Lord Howe Standard Time=Australia/Lord_Howe|Magadan Standard Time=Asia/Magadan|"
            + "Magallanes Standard Time=America/Punta_Arenas|Marquesas Standard Time=Pacific/Marquesas|"
            + "Mauritius Standard Time=Indian/Mauritius|Middle East Standard Time=Asia/Beirut|"
            + "Montevideo Standard Time=America/Montevideo|Morocco Standard Time=Africa/Casablanca|"
            + "Mountain Standard Time=America/Denver|Mountain Standard Time (Mexico)=America/Chihuahua|"
            + "Myanmar Standard Time=Asia/Rangoon|N. Central Asia Standard Time=Asia/Novosibirsk|"
            + "Namibia Standard Time=Africa/Windhoek|Nepal Standard Time=Asia/Katmandu|"
            + "New Zealand Standard Time=Pacific/Auckland|Newfoundland Standard Time=America/St_Johns|"
            + "Norfolk Standard Time=Pacific/Norfolk|North Asia East Standard Time=Asia/Irkutsk|"
            + "North Asia Standard Time=Asia/Krasnoyarsk|North Korea Standard Time=Asia/Pyongyang|"
            + "Omsk Standard Time=Asia/Omsk|Pacific SA Standard Time=America/Santiago|"
            + "Pacific Standard Time=America/Los_Angeles|Pacific Standard Time (Mexico)=America/Tijuana|"
            + "Pakistan Standard Time=Asia/Karachi|Paraguay Standard Time=America/Asuncion|"
            + "Qyzylorda Standard Time=Asia/Qyzylorda|Romance Standard Time=Europe/Paris|"
            + "Russia Time Zone 10=Asia/Srednekolymsk|Russia Time Zone 11=Asia/Kamchatka|"
            + "Russia Time Zone 3=Europe/Samara|Russian Standard Time=Europe/Moscow|"
            + "SA Eastern Standard Time=America/Cayenne|SA Pacific Standard Time=America/Bogota|"
            + "SA Western Standard Time=America/La_Paz|SE Asia Standard Time=Asia/Bangkok|"
            + "Saint Pierre Standard Time=America/Miquelon|Sakhalin Standard Time=Asia/Sakhalin|"
            + "Samoa Standard Time=Pacific/Apia|Sao Tome Standard Time=Africa/Sao_Tome|"
            + "Saratov Standard Time=Europe/Saratov|Singapore Standard Time=Asia/Singapore|"
            + "South Africa Standard Time=Africa/Johannesburg|Sri Lanka Standard Time=Asia/Colombo|"
            + "Sudan Standard Time=Africa/Khartoum|Syria Standard Time=Asia/Damascus|"
            + "Taipei Standard Time=Asia/Taipei|Tasmania Standard Time=Australia/Hobart|"
            + "Tocantins Standard Time=America/Araguaina|Tokyo Standard Time=Asia/Tokyo|"
            + "Tomsk Standard Time=Asia/Tomsk|Tonga Standard Time=Pacific/Tongatapu|"
            + "Transbaikal Standard Time=Asia/Chita|Turkey Standard Time=Europe/Istanbul|"
            + "Turks And Caicos Standard Time=America/Grand_Turk|"
            + "US Eastern Standard Time=America/Indianapolis|US Mountain Standard Time=America/Phoenix|"
            + "UTC=Etc/GMT|UTC+12=Etc/GMT-12|UTC+13=Etc/GMT-13|UTC-02=Etc/GMT+2|UTC-08=Etc/GMT+8|"
            + "UTC-09=Etc/GMT+9|UTC-11=Etc/GMT+11|Ulaanbaatar Standard Time=Asia/Ulaanbaatar|"
            + "Venezuela Standard Time=America/Caracas|Vladivostok Standard Time=Asia/Vladivostok|"
            + "Volgograd Standard Time=Europe/Volgograd|W. Australia Standard Time=Australia/Perth|"
            + "W. Central Africa Standard Time=Africa/Lagos|W. Europe Standard Time=Europe/Berlin|"
            + "W. Mongolia Standard Time=Asia/Hovd|West Asia Standard Time=Asia/Tashkent|"
            + "West Bank Standard Time=Asia/Hebron|West Pacific Standard Time=Pacific/Port_Moresby|"
            + "Yakutsk Standard Time=Asia/Yakutsk";

    private static Map<String, String> windows;
    private static Map<String, String> standard;

    private TimeZones() {
    }

    /**
     * The zone behind {@code name}.
     *
     * @param calendar the file it was found in, whose definitions are used for unknown names
     * @param near a time the zone is needed for; definitions are compared around it
     */
    static ZoneId find(String name, ContentLines.Block calendar, LocalDateTime near, ZoneId phoneZone) {
        ZoneId named = named(name);
        if (named != null) {
            return named;
        }
        ContentLines.Block definition = null;
        if (calendar != null) {
            for (ContentLines.Block block : calendar.blocks("VTIMEZONE")) {
                ContentLines.Line id = block.line("TZID");
                if (id != null && id.text().trim().equals(name.trim())) {
                    definition = block;
                    break;
                }
            }
        }
        if (definition == null) {
            return phoneZone;
        }
        ContentLines.Line location = definition.line("X-LIC-LOCATION");
        named = location == null ? null : named(location.text());
        if (named != null) {
            return named;
        }
        Rules rules = new Rules(definition);
        if (rules.parts.isEmpty()) {
            return phoneZone;
        }
        return rules.match(near, phoneZone);
    }

    /** The zone a name stands for by itself, or null. */
    static synchronized ZoneId named(String name) {
        String text = name == null ? "" : name.trim();
        while (text.startsWith("\"") && text.endsWith("\"") && text.length() > 1) {
            text = text.substring(1, text.length() - 1);
        }
        if (text.isEmpty()) {
            return null;
        }
        if (standard == null) {
            Map<String, String> names = new HashMap<>();
            for (String id : ZoneId.getAvailableZoneIds()) {
                names.put(id.toLowerCase(Locale.US), id);
            }
            Map<String, String> outlook = new HashMap<>();
            for (String pair : WINDOWS.split("\\|")) {
                int equals = pair.indexOf('=');
                String from = pair.substring(0, equals).toLowerCase(Locale.US);
                outlook.put(from, pair.substring(equals + 1));
                // Older versions leave out "Standard Time" or say "Daylight" in summer.
                if (from.endsWith(" standard time")) {
                    String shortName = from.substring(0, from.length() - 14);
                    outlook.put(shortName + " daylight time", pair.substring(equals + 1));
                    outlook.put(shortName, pair.substring(equals + 1));
                }
            }
            windows = outlook;
            standard = names;
        }
        String key = text.toLowerCase(Locale.US);
        String id = standard.get(key);
        if (id == null) {
            id = windows.get(key);
        }
        // "/freeassociation.sourceforge.net/Europe/Berlin" and the like.
        for (int slash = key.indexOf('/'); id == null && slash >= 0; slash = key.indexOf('/', slash + 1)) {
            String tail = key.substring(slash + 1);
            if (tail.indexOf('/') > 0) {
                id = standard.get(tail);
            }
        }
        if (id == null && (key.equals("z") || key.equals("gmt") || key.equals("utc"))) {
            id = "UTC";
        }
        if (id == null && key.matches("(gmt|utc)[+-][0-9]{1,2}(:?[0-9]{2})?")) {
            String offset = key.substring(3).replace(":", "");
            int digits = offset.length() - 1;
            int hours = Integer.parseInt(offset.substring(1, digits > 2 ? digits - 1 : offset.length()));
            int minutes = digits > 2 ? Integer.parseInt(offset.substring(digits - 1)) : 0;
            if (hours <= 14 && minutes < 60) {
                id = String.format(Locale.US, "GMT%c%02d:%02d", offset.charAt(0), hours, minutes);
            }
        }
        try {
            return id == null ? null : ZoneId.of(id);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The rules written out in a file's VTIMEZONE. */
    private static final class Rules {
        private static final class Part {
            LocalDateTime start;
            int from;
            int to;
            Map<String, String> yearly;
            LocalDateTime until;
            final List<LocalDateTime> dates = new ArrayList<>();
        }

        final List<Part> parts = new ArrayList<>();

        Rules(ContentLines.Block definition) {
            for (ContentLines.Block block : definition.blocks(null)) {
                try {
                    Part part = new Part();
                    part.start = local(block.line("DTSTART").value());
                    part.from = offset(block.line("TZOFFSETFROM").value());
                    part.to = offset(block.line("TZOFFSETTO").value());
                    ContentLines.Line rule = block.line("RRULE");
                    if (rule != null) {
                        part.yearly = new HashMap<>();
                        for (String piece : rule.value().toUpperCase(Locale.US).split(";")) {
                            int equals = piece.indexOf('=');
                            if (equals > 0) {
                                part.yearly.put(piece.substring(0, equals), piece.substring(equals + 1));
                            }
                        }
                        String until = part.yearly.get("UNTIL");
                        if (until != null) {
                            part.until = local(until);
                        }
                    }
                    part.dates.add(part.start);
                    for (ContentLines.Line line : block.lines("RDATE")) {
                        for (String date : line.value().split(",")) {
                            part.dates.add(local(date));
                        }
                    }
                    parts.add(part);
                } catch (RuntimeException ignored) {
                    // An unreadable part; the others may still be enough to recognise the zone.
                }
            }
        }

        /** Seconds east of UTC at a local time. */
        int offsetAt(LocalDateTime time) {
            LocalDateTime latest = null;
            LocalDateTime earliest = null;
            int offset = 0;
            int before = 0;
            for (Part part : parts) {
                LocalDateTime onset = lastOnset(part, time);
                if (onset != null && (latest == null || onset.isAfter(latest))) {
                    latest = onset;
                    offset = part.to;
                }
                if (earliest == null || part.start.isBefore(earliest)) {
                    earliest = part.start;
                    before = part.from;
                }
            }
            return latest == null ? before : offset;
        }

        private static LocalDateTime lastOnset(Part part, LocalDateTime time) {
            LocalDateTime last = null;
            for (LocalDateTime date : part.dates) {
                if (!date.isAfter(time) && (last == null || date.isAfter(last))) {
                    last = date;
                }
            }
            if (part.yearly != null && !part.start.isAfter(time)) {
                for (int year = time.getYear(); year >= time.getYear() - 1; year--) {
                    LocalDate day = dayIn(part, year);
                    LocalDateTime onset = day == null ? null : day.atTime(part.start.toLocalTime());
                    if (onset != null && !onset.isAfter(time) && !onset.isBefore(part.start)
                            && (part.until == null || !onset.isAfter(part.until))) {
                        return last == null || onset.isAfter(last) ? onset : last;
                    }
                }
            }
            return last;
        }

        private static LocalDate dayIn(Part part, int year) {
            int month = part.yearly.containsKey("BYMONTH")
                    ? Integer.parseInt(part.yearly.get("BYMONTH")) : part.start.getMonthValue();
            LocalDate first = LocalDate.of(year, month, 1);
            String byDay = part.yearly.get("BYDAY");
            String byMonthDay = part.yearly.get("BYMONTHDAY");
            if (byDay == null) {
                int day = byMonthDay == null ? part.start.getDayOfMonth() : Integer.parseInt(byMonthDay.split(",")[0]);
                return first.withDayOfMonth(Math.min(day < 0 ? first.lengthOfMonth() : day, first.lengthOfMonth()));
            }
            DayOfWeek weekday = null;
            String code = byDay.substring(byDay.length() - 2);
            for (DayOfWeek candidate : DayOfWeek.values()) {
                if (candidate.name().startsWith(code)) {
                    weekday = candidate;
                }
            }
            if (weekday == null) {
                return null;
            }
            if (byMonthDay != null) {
                for (String text : byMonthDay.split(",")) {
                    int number = Integer.parseInt(text);
                    if (number > 0 && number <= first.lengthOfMonth()
                            && first.withDayOfMonth(number).getDayOfWeek() == weekday) {
                        return first.withDayOfMonth(number);
                    }
                }
                return null;
            }
            String count = byDay.substring(0, byDay.length() - 2).replace("+", "");
            int nth = count.isEmpty() ? 1 : Integer.parseInt(count);
            return first.with(TemporalAdjusters.dayOfWeekInMonth(nth, weekday));
        }

        /**
         * A standard zone with the same offsets all through the years around {@code near}: the
         * phone's own if it fits, else the first that does, else the bare offset.
         */
        ZoneId match(LocalDateTime near, ZoneId phoneZone) {
            List<LocalDateTime> samples = new ArrayList<>();
            List<Integer> offsets = new ArrayList<>();
            LocalDateTime day = near.toLocalDate().withDayOfYear(1).atTime(12, 0);
            for (int i = 0; i < 366 + 365; i += 3) {
                samples.add(day.plusDays(i));
            }
            // Some countries change their clocks only a day or two apart from each other.
            for (Part part : parts) {
                List<LocalDate> onsets = new ArrayList<>();
                for (LocalDateTime date : part.dates) {
                    onsets.add(date.toLocalDate());
                }
                for (int year = near.getYear(); part.yearly != null && year <= near.getYear() + 1; year++) {
                    onsets.add(dayIn(part, year));
                }
                for (LocalDate onset : onsets) {
                    if (onset != null && onset.getYear() >= near.getYear() && onset.getYear() <= near.getYear() + 1) {
                        samples.add(onset.atTime(12, 0));
                        samples.add(onset.minusDays(1).atTime(12, 0));
                    }
                }
            }
            for (LocalDateTime sample : samples) {
                offsets.add(offsetAt(sample));
            }
            if (fits(phoneZone, samples, offsets)) {
                return phoneZone;
            }
            Set<String> ids = new TreeSet<>(ZoneId.getAvailableZoneIds());
            for (String id : ids) {
                if (id.indexOf('/') > 0 && !id.startsWith("Etc/") && !id.startsWith("SystemV/")
                        && fits(ZoneId.of(id), samples, offsets)) {
                    return ZoneId.of(id);
                }
            }
            return ZoneId.ofOffset("GMT", ZoneOffset.ofTotalSeconds(offsetAt(near) / 60 * 60));
        }

        private static boolean fits(ZoneId zone, List<LocalDateTime> samples, List<Integer> offsets) {
            for (int i = 0; i < samples.size(); i++) {
                if (zone.getRules().getOffset(samples.get(i)).getTotalSeconds() != offsets.get(i)) {
                    return false;
                }
            }
            return true;
        }

        private static LocalDateTime local(String value) {
            String text = value.trim();
            int year = Integer.parseInt(text.substring(0, 4));
            int month = Integer.parseInt(text.substring(4, 6));
            int day = Integer.parseInt(text.substring(6, 8));
            if (text.length() < 15) {
                return LocalDateTime.of(year, month, day, 0, 0);
            }
            return LocalDateTime.of(year, month, day, Integer.parseInt(text.substring(9, 11)),
                    Integer.parseInt(text.substring(11, 13)));
        }

        private static int offset(String value) {
            String text = value.trim();
            int sign = text.startsWith("-") ? -1 : 1;
            text = text.replace("+", "").replace("-", "").replace(":", "");
            int seconds = text.length() >= 6 ? Integer.parseInt(text.substring(4, 6)) : 0;
            return sign * (Integer.parseInt(text.substring(0, 2)) * 3600
                    + Integer.parseInt(text.substring(2, 4)) * 60 + seconds);
        }
    }

    // ------------------------------------------------------------
    //  Writing
    // ------------------------------------------------------------

    /**
     * The definition of a zone for everything from {@code from} on. Whoever reads a calendar file
     * is meant to find the rules of its zones inside.
     */
    static ContentLines.Block definition(String id, ZoneId zone, LocalDateTime from) {
        ContentLines.Block out = ContentLines.Block.create("VTIMEZONE");
        out.add("", "TZID", ContentLines.escape(id));
        ZoneRules rules = zone.getRules();
        Instant start = from.minusDays(2).toInstant(ZoneOffset.UTC);
        List<ZoneOffsetTransition> changes = new ArrayList<>();
        ZoneOffsetTransition change = rules.previousTransition(start);
        int until = Math.max(from.getYear() + 30, 2060);
        for (ZoneOffsetTransition next = rules.nextTransition(start);
                next != null && next.getDateTimeBefore().getYear() <= until;
                next = rules.nextTransition(next.getInstant())) {
            changes.add(next);
        }
        if (change != null && !changes.isEmpty()) {
            changes.add(0, change);
        } else {
            // Nothing changes any more, or nothing ever did before: one offset since forever.
            int offset = rules.getOffset(start).getTotalSeconds();
            out.add(observance(false, offset, offset, Arrays.asList(LocalDateTime.of(
                    Math.min(1970, from.getYear() - 1), 1, 1, 0, 0)), null));
        }
        // Summer and winter time each have their own days; a country that changed its mind has more.
        Map<String, List<ZoneOffsetTransition>> kinds = new LinkedHashMap<>();
        for (ZoneOffsetTransition one : changes) {
            String kind = one.getOffsetBefore() + ">" + one.getOffsetAfter();
            List<ZoneOffsetTransition> same = kinds.get(kind);
            if (same == null) {
                kinds.put(kind, same = new ArrayList<>());
            }
            same.add(one);
        }
        for (List<ZoneOffsetTransition> kind : kinds.values()) {
            List<LocalDateTime> onsets = new ArrayList<>();
            for (ZoneOffsetTransition one : kind) {
                onsets.add(one.getDateTimeBefore());
            }
            int regular = 0;
            String rule = null;
            while (rule == null && onsets.size() - regular >= 5) {
                rule = yearly(onsets.subList(regular, onsets.size()));
                regular += rule == null ? 1 : 0;
            }
            if (rule == null) {
                regular = onsets.size();
            }
            ZoneOffsetTransition first = kind.get(0);
            boolean summer = rules.isDaylightSavings(first.getInstant());
            int before = first.getOffsetBefore().getTotalSeconds();
            int after = first.getOffsetAfter().getTotalSeconds();
            if (regular > 0) {
                out.add(observance(summer, before, after, onsets.subList(0, regular), null));
            }
            if (rule != null) {
                out.add(observance(summer, before, after, onsets.subList(regular, regular + 1), rule));
            }
        }
        return out;
    }

    private static ContentLines.Block observance(boolean summer, int before, int after, List<LocalDateTime> onsets,
                                                 String rule) {
        ContentLines.Block out = ContentLines.Block.create(summer ? "DAYLIGHT" : "STANDARD");
        out.add("", "DTSTART", text(onsets.get(0)));
        out.add("", "TZOFFSETFROM", offsetText(before));
        out.add("", "TZOFFSETTO", offsetText(after));
        if (rule != null) {
            out.add("", "RRULE", rule);
        }
        StringBuilder more = new StringBuilder();
        for (LocalDateTime onset : onsets.subList(1, onsets.size())) {
            more.append(more.length() == 0 ? "" : ",").append(text(onset));
        }
        if (more.length() > 0) {
            out.add("", "RDATE", more.toString());
        }
        return out;
    }

    /** The yearly rule behind a row of days, such as "last Sunday in March", or null when there is none. */
    private static String yearly(List<LocalDateTime> onsets) {
        LocalDateTime first = onsets.get(0);
        int earliest = 31;
        int latest = 1;
        boolean last = true;
        for (int i = 0; i < onsets.size(); i++) {
            LocalDateTime onset = onsets.get(i);
            if (onset.getYear() != first.getYear() + i || onset.getMonth() != first.getMonth()
                    || onset.getDayOfWeek() != first.getDayOfWeek()
                    || !onset.toLocalTime().equals(first.toLocalTime())) {
                return null;
            }
            earliest = Math.min(earliest, onset.getDayOfMonth());
            latest = Math.max(latest, onset.getDayOfMonth());
            last &= onset.getDayOfMonth() > onset.toLocalDate().lengthOfMonth() - 7;
        }
        if (latest - earliest > 6) {
            return null;
        }
        String day = first.getDayOfWeek().name().substring(0, 2);
        String rule = "FREQ=YEARLY;BYMONTH=" + first.getMonthValue();
        if (last) {
            return rule + ";BYDAY=-1" + day;
        }
        if ((earliest - 1) / 7 == (latest - 1) / 7) {
            return rule + ";BYDAY=" + ((earliest - 1) / 7 + 1) + day;
        }
        StringBuilder days = new StringBuilder();
        for (int i = earliest; i <= latest; i++) {
            days.append(days.length() == 0 ? "" : ",").append(i);
        }
        return rule + ";BYMONTHDAY=" + days + ";BYDAY=" + day;
    }

    private static String text(LocalDateTime time) {
        return String.format(Locale.US, "%04d%02d%02dT%02d%02d%02d", time.getYear(), time.getMonthValue(),
                time.getDayOfMonth(), time.getHour(), time.getMinute(), time.getSecond());
    }

    private static String offsetText(int seconds) {
        int size = Math.abs(seconds);
        return String.format(Locale.US, size % 60 == 0 ? "%c%02d%02d" : "%c%02d%02d%02d", seconds < 0 ? '-' : '+',
                size / 3600, size / 60 % 60, size % 60);
    }

    /** Milliseconds since 1970 for a local time in a zone, as Android stores times. */
    static long millis(LocalDateTime time, ZoneId zone) {
        return time.atZone(zone).toInstant().toEpochMilli();
    }

    static LocalDateTime local(long millis, ZoneId zone) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), zone);
    }
}
