package com.jpitsg.sysman;

import android.content.Context;
import android.provider.CalendarContract.Attendees;
import android.provider.CalendarContract.Events;
import android.provider.CalendarContract.Reminders;
import android.provider.ContactsContract.CommonDataKinds.Event;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.text.format.DateUtils;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Formatter;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Copies of events and contacts for History and questions: complete enough to bring an item or a
 * single detail back later, and readable for a person.
 *
 * <p>A copy holds what the phone had, what the server had, or both. The server's text goes in as it
 * was, because only that has everything in it.
 */
final class DavCopy {
    /** The item as it was on the phone, or null. */
    final EventMapper.Unit event;
    final ContactMapper.Contact contact;
    /** The server's own text, or "". */
    final String original;

    private DavCopy(EventMapper.Unit event, ContactMapper.Contact contact, String original) {
        this.event = event;
        this.contact = contact;
        this.original = original;
    }

    // ------------------------------------------------------------
    //  Writing and reading
    // ------------------------------------------------------------

    /**
     * @param content an event or a contact as the phone has it; null to keep only the server's text
     * @param original the server's text, or ""
     */
    static String write(Object content, String original) {
        try {
            JSONObject out = new JSONObject();
            if (content instanceof EventMapper.Unit) {
                write(out, (EventMapper.Unit) content);
            } else if (content instanceof ContactMapper.Contact) {
                write(out, (ContactMapper.Contact) content);
            }
            if (!original.isEmpty()) {
                out.put("original", original);
            }
            return out.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The server's text for a copy that only has to bring back these details. Pictures and other
     * files in it are left out then: they weren't touched, and would be saved over and over.
     */
    static String slim(String text, Set<String> details) {
        if (details.contains(ContactMapper.PHOTO)) {
            return text;
        }
        try {
            return ContentLines.slim(ContentLines.parse(text, text.trim().regionMatches(true, 0, "BEGIN:VCARD", 0, 11)
                    ? "VCARD" : "VCALENDAR"));
        } catch (ContentLines.DamagedException e) {
            return text;
        }
    }

    private static void write(JSONObject out, EventMapper.Unit unit) throws JSONException {
        JSONArray rows = new JSONArray();
        for (EventMapper.Row row : unit.rows) {
            JSONArray reminders = new JSONArray();
            for (EventMapper.Reminder reminder : row.reminders) {
                reminders.put(new JSONObject().put("minutes", reminder.minutes).put("method", reminder.method));
            }
            JSONArray guests = new JSONArray();
            for (EventMapper.Guest guest : row.guests) {
                guests.put(new JSONObject().put("email", guest.email).put("name", guest.name)
                        .put("relationship", guest.relationship).put("type", guest.type)
                        .put("status", guest.status));
            }
            rows.put(new JSONObject().put("occurrence", row.occurrence).put("values", values(row.values))
                    .put("reminders", reminders).put("guests", guests));
        }
        out.put("type", DavClient.KIND_CALENDAR).put("detached", unit.detached).put("rows", rows);
    }

    private static void write(JSONObject out, ContactMapper.Contact contact) throws JSONException {
        JSONArray rows = new JSONArray();
        for (ContactMapper.Row row : contact.rows) {
            rows.put(new JSONObject().put("kind", row.mimeType).put("values", values(row.values)));
        }
        out.put("type", DavClient.KIND_CONTACTS).put("rows", rows).put("labels", new JSONArray(contact.labels))
                .put("photo_key", contact.photoKey);
        if (contact.photo != null) {
            out.put("photo", Base64.encodeToString(contact.photo, Base64.NO_WRAP));
        }
    }

    private static JSONObject values(Map<String, Object> values) throws JSONException {
        JSONObject out = new JSONObject();
        for (Map.Entry<String, Object> value : values.entrySet()) {
            if (value.getValue() != null) {
                out.put(value.getKey(), value.getValue());
            }
        }
        return out;
    }

    /** Null when the text is no copy, or a damaged one. */
    static DavCopy read(String text) {
        try {
            JSONObject in = new JSONObject(text);
            JSONArray rows = in.optJSONArray("rows");
            String type = in.optString("type");
            return new DavCopy(rows != null && type.equals(DavClient.KIND_CALENDAR) ? event(in, rows) : null,
                    rows != null && type.equals(DavClient.KIND_CONTACTS) ? contact(in, rows) : null,
                    in.optString("original"));
        } catch (JSONException | IllegalArgumentException e) {
            return null;
        }
    }

    private static EventMapper.Unit event(JSONObject in, JSONArray rows) throws JSONException {
        EventMapper.Unit unit = new EventMapper.Unit();
        unit.detached = in.optBoolean("detached");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject item = rows.getJSONObject(i);
            EventMapper.Row row = new EventMapper.Row(item.getString("occurrence"));
            for (String column : EventMapper.COLUMNS) {
                row.values.put(column, null);
            }
            read(item.getJSONObject("values"), row.values);
            JSONArray reminders = item.getJSONArray("reminders");
            for (int k = 0; k < reminders.length(); k++) {
                JSONObject reminder = reminders.getJSONObject(k);
                row.reminders.add(new EventMapper.Reminder(reminder.getInt("minutes"), reminder.getInt("method")));
            }
            JSONArray guests = item.getJSONArray("guests");
            for (int k = 0; k < guests.length(); k++) {
                JSONObject guest = guests.getJSONObject(k);
                row.guests.add(new EventMapper.Guest(guest.optString("email"), guest.optString("name"),
                        guest.optInt("relationship"), guest.optInt("type"), guest.optInt("status")));
            }
            unit.rows.add(row);
        }
        return unit;
    }

    private static ContactMapper.Contact contact(JSONObject in, JSONArray rows) throws JSONException {
        ContactMapper.Contact contact = new ContactMapper.Contact();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject item = rows.getJSONObject(i);
            ContactMapper.Row row = new ContactMapper.Row(item.getString("kind"));
            read(item.getJSONObject("values"), row.values);
            if (ContactMapper.columns(row.mimeType) != null) {
                contact.rows.add(row);
            }
        }
        JSONArray labels = in.optJSONArray("labels");
        for (int i = 0; labels != null && i < labels.length(); i++) {
            contact.labels.add(labels.getString(i));
        }
        contact.photoKey = in.optString("photo_key");
        String photo = in.optString("photo");
        contact.photo = photo.isEmpty() ? null : Base64.decode(photo, Base64.NO_WRAP);
        return contact;
    }

    private static void read(JSONObject in, Map<String, Object> values) throws JSONException {
        for (Iterator<String> it = in.keys(); it.hasNext(); ) {
            String name = it.next();
            values.put(name, in.get(name));
        }
    }

    /** What the copy holds of an item, preferably the phone's own. Null when neither can be read. */
    @SuppressWarnings("unchecked")
    <C> C content(DavFormat<C> format) {
        Object content = event != null ? event : contact;
        if (content != null) {
            return (C) content;
        }
        try {
            return original.isEmpty() ? null : format.toPhone(original);
        } catch (ContentLines.DamagedException e) {
            return null;
        }
    }

    // ------------------------------------------------------------
    //  Showing
    // ------------------------------------------------------------

    /**
     * What a copy says, one detail per line. Empty when there is nothing to tell.
     *
     * @param format the one of the calendar or address book it comes from
     * @param details only these, with the title among them if it is; null for everything but the title
     */
    static String describe(Context context, DavCopy copy, DavFormat<?> format, Collection<String> details) {
        Object content = copy == null ? null : copy.content(format);
        if (content == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        Set<String> groups = new LinkedHashSet<>();
        if (details == null) {
            groups.addAll(content instanceof EventMapper.Unit ? Arrays.asList(EventMapper.TIME, EventMapper.REPEATS,
                    EventMapper.PLACE, EventMapper.GUESTS, EventMapper.REMINDERS, EventMapper.NOTES)
                    : ContactMapper.groups());
            groups.remove(ContactMapper.NAME);
            groups.remove(ContactMapper.PHOTO);
        } else {
            groups.addAll(details);
        }
        for (String detail : groups) {
            if (EventMapper.occurrence(detail).isEmpty()) {
                String value = value(context, content, detail, format);
                line(out, DavText.heading(detail), value.isEmpty() && details != null ? "Nothing" : value);
            }
        }
        if (content instanceof EventMapper.Unit) {
            EventMapper.Unit unit = (EventMapper.Unit) content;
            Set<String> occurrences = new TreeSet<>();
            for (EventMapper.Row row : unit.rows) {
                occurrences.add(row.occurrence);
            }
            for (String occurrence : details == null ? occurrences
                    : EventMapper.occurrences(new LinkedHashSet<>(details))) {
                EventMapper.Row row = occurrence.isEmpty() ? null : row(unit, occurrence);
                if (row != null) {
                    line(out, DavText.day(occurrence, ZoneId.systemDefault()), row.cancelled() ? "Cancelled"
                            : title(row.string(Events.TITLE)) + ", " + when(context, row));
                }
            }
        }
        return out.toString();
    }

    /** What an event says about one occurrence, or null when it has none like that. */
    private static EventMapper.Row row(EventMapper.Unit unit, String occurrence) {
        EventMapper.Row row = unit.row(occurrence);
        EventMapper.Row series = unit.row("");
        if (row == null && series != null && EventMapper.occurs(series, occurrence)) {
            row = EventMapper.usual(series, occurrence);
            if (EventMapper.skipped(unit, occurrence)) {
                row.values.put(Events.STATUS, (long) Events.STATUS_CANCELED);
            }
        }
        return row;
    }

    private static void line(StringBuilder out, String label, String value) {
        if (!value.trim().isEmpty()) {
            out.append(out.length() == 0 ? "" : "\n").append(label).append(": ").append(value.trim());
        }
    }

    /** One detail of an event or contact the way a person reads it, or "" when it says nothing about it. */
    static String value(Context context, Object content, String detail, DavFormat<?> format) {
        return content instanceof ContactMapper.Contact ? value((ContactMapper.Contact) content, detail)
                : value(context, (EventMapper.Unit) content, detail, (EventMapper) format);
    }

    private static String value(Context context, EventMapper.Unit unit, String detail, EventMapper mapper) {
        String occurrence = EventMapper.occurrence(detail);
        String group = EventMapper.group(detail);
        EventMapper.Row row = row(unit, occurrence);
        if (row == null) {
            return "";
        }
        if (row.cancelled()) {
            return "Cancelled";
        }
        switch (group) {
            case EventMapper.TITLE:
                return title(row.string(Events.TITLE));
            case EventMapper.PLACE:
                return row.string(Events.EVENT_LOCATION);
            case EventMapper.NOTES:
                return row.string(Events.DESCRIPTION);
            case EventMapper.TIME:
            case EventMapper.SKIP:
            case EventMapper.OWN:
                return when(context, row);
            case EventMapper.REPEATS:
                return repeats(row);
            case EventMapper.SKIPS:
                return days(EventMapper.times(row, Events.EXDATE), row.number(Events.ALL_DAY) != 0);
            case EventMapper.STATUS:
                long status = row.number(Events.STATUS, Events.STATUS_CONFIRMED);
                return status == Events.STATUS_TENTATIVE ? "Tentative" : status == Events.STATUS_CANCELED ? "Cancelled"
                        : "Confirmed";
            case EventMapper.BUSY:
                return row.number(Events.AVAILABILITY) == Events.AVAILABILITY_FREE ? "Free" : "Busy";
            case EventMapper.PRIVACY:
                long access = row.number(Events.ACCESS_LEVEL);
                return access == Events.ACCESS_PRIVATE ? "Private" : access == Events.ACCESS_PUBLIC ? "Public"
                        : access == Events.ACCESS_CONFIDENTIAL ? "Confidential" : "Like the calendar";
            case EventMapper.REMINDERS:
                return reminders(row);
            case EventMapper.GUESTS:
            case EventMapper.ANSWERS:
                return guests(row);
            case EventMapper.REPLY:
                return reply(row, mapper);
            default:
                return "";
        }
    }

    /** The words of the repeat rule's frequency. The whole rule would take a paragraph to explain. */
    private static String repeats(EventMapper.Row row) {
        String rule = row.string(Events.RRULE);
        String word = rule.contains("FREQ=DAILY") ? "Daily" : rule.contains("FREQ=WEEKLY") ? "Weekly"
                : rule.contains("FREQ=MONTHLY") ? "Monthly" : rule.contains("FREQ=YEARLY") ? "Yearly"
                : EventMapper.repeats(row) ? "On certain days" : "";
        for (String part : rule.split("[;\n]")) {
            if (part.startsWith("INTERVAL=") && !part.equals("INTERVAL=1")) {
                word += ", every " + part.substring(9) + (word.equals("Daily") ? " days" : word.equals("Weekly")
                        ? " weeks" : word.equals("Monthly") ? " months" : " years");
            } else if (part.startsWith("COUNT=")) {
                word += ", " + part.substring(6) + " times";
            } else if (part.startsWith("UNTIL=") && part.length() >= 14) {
                word += ", until " + DavText.day(part.length() > 14 ? part.substring(6) : part.substring(6, 14),
                        ZoneId.systemDefault()) + " " + part.substring(6, 10);
            }
        }
        return word;
    }

    private static String days(TreeSet<Long> times, boolean allDay) {
        StringBuilder out = new StringBuilder();
        for (Long time : times) {
            out.append(out.length() == 0 ? "" : ", ")
                    .append(DavText.day(EventMapper.occurrenceKey(time, allDay), ZoneId.systemDefault()));
        }
        return out.toString();
    }

    private static String reminders(EventMapper.Row row) {
        StringBuilder out = new StringBuilder();
        for (EventMapper.Reminder reminder : EventMapper.remindersOf(row)) {
            int minutes = reminder.minutes;
            String time = minutes == 0 ? "At the start"
                    : minutes % (7 * 24 * 60) == 0 ? plural(minutes / (7 * 24 * 60), "week")
                    : minutes % (24 * 60) == 0 ? plural(minutes / (24 * 60), "day")
                    : minutes % 60 == 0 ? plural(minutes / 60, "hour") : plural(minutes, "minute");
            out.append(out.length() == 0 ? "" : ", ").append(minutes == 0 ? time : time + " before")
                    .append(reminder.method == Reminders.METHOD_EMAIL ? " by email" : "");
        }
        return out.toString();
    }

    private static String plural(int count, String unit) {
        return count + " " + unit + (count == 1 ? "" : "s");
    }

    private static String guests(EventMapper.Row row) {
        StringBuilder out = new StringBuilder();
        for (EventMapper.Guest guest : row.guests) {
            out.append(out.length() == 0 ? "" : ", ").append(guest.name.isEmpty() ? guest.email : guest.name);
        }
        return out.toString();
    }

    private static String reply(EventMapper.Row row, EventMapper mapper) {
        for (EventMapper.Guest guest : row.guests) {
            if (mapper.isOwner(guest.email)) {
                return guest.status == Attendees.ATTENDEE_STATUS_ACCEPTED ? "Yes"
                        : guest.status == Attendees.ATTENDEE_STATUS_DECLINED ? "No"
                        : guest.status == Attendees.ATTENDEE_STATUS_TENTATIVE ? "Maybe" : "None yet";
            }
        }
        return "";
    }

    private static String when(Context context, EventMapper.Row row) {
        EventMapper.Span span = EventMapper.span(row);
        int flags = DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_YEAR | DateUtils.FORMAT_SHOW_WEEKDAY
                | (span.allDay ? 0 : DateUtils.FORMAT_SHOW_TIME);
        return DateUtils.formatDateRange(context, new Formatter(new StringBuilder(), Locale.getDefault()), span.start,
                span.end, flags, span.allDay ? "UTC" : null).toString();
    }

    private static String value(ContactMapper.Contact contact, String group) {
        if (group.equals(ContactMapper.PHOTO)) {
            return contact.photo == null && contact.photoKey.isEmpty() ? "No photo" : "A photo";
        }
        List<String> values = new ArrayList<>();
        if (group.equals(ContactMapper.LABELS)) {
            values.addAll(contact.labels);
        } else if (group.equals(ContactMapper.NAME)) {
            values.add(ContactMapper.plainName(contact).string(
                    android.provider.ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME));
        }
        for (ContactMapper.Row row : contact.rows) {
            if (!group.equals(ContactMapper.NAME) && ContactMapper.group(row.mimeType).equals(group)) {
                StringBuilder text = new StringBuilder();
                for (String column : ContactMapper.columns(row.mimeType)) {
                    Object value = row.values.get(column);
                    boolean kind = value instanceof Number || column.equals(Phone.LABEL) && !group.equals("company");
                    if (value != null && !kind && !value.toString().trim().isEmpty()) {
                        text.append(text.length() == 0 ? "" : ", ").append(value.toString().trim().replace('\n', ' '));
                    }
                }
                if (text.length() > 0) {
                    values.add(text + (row.mimeType.equals(Event.CONTENT_ITEM_TYPE)
                            && row.number(Event.TYPE) == Event.TYPE_BIRTHDAY ? " (birthday)" : ""));
                }
            }
        }
        StringBuilder out = new StringBuilder();
        for (String value : values) {
            out.append(out.length() == 0 ? "" : ", ").append(value);
        }
        return out.toString();
    }

    // ------------------------------------------------------------
    //  Names
    // ------------------------------------------------------------

    static String title(String title) {
        return title == null || title.trim().isEmpty() ? "(No title)" : title.trim();
    }

    static String name(String name) {
        return name == null || name.trim().isEmpty() ? "(No name)" : name.trim();
    }
}
