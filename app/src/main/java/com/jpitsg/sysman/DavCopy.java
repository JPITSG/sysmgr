package com.jpitsg.sysman;

import android.content.Context;
import android.provider.CalendarContract.Events;
import android.provider.ContactsContract.CommonDataKinds.Email;
import android.provider.ContactsContract.CommonDataKinds.Event;
import android.provider.ContactsContract.CommonDataKinds.Note;
import android.provider.ContactsContract.CommonDataKinds.Organization;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.ContactsContract.CommonDataKinds.StructuredName;
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal;
import android.provider.ContactsContract.CommonDataKinds.Website;
import android.text.format.DateUtils;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Formatter;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/**
 * Copies of events and contacts for History: complete enough to bring an item back later, and
 * readable for a person.
 */
final class DavCopy {
    private DavCopy() {
    }

    static String of(String file, EventMapper.Unit unit) {
        try {
            JSONObject out = new JSONObject().put("type", DavClient.KIND_CALENDAR).put("file", file);
            JSONArray rows = new JSONArray();
            for (EventMapper.Row row : unit.rows) {
                JSONObject item = new JSONObject().put("occurrence", row.occurrence).put("values", values(row.values));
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
                rows.put(item.put("reminders", reminders).put("guests", guests));
            }
            return out.put("rows", rows).toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    static String of(String file, ContactMapper.Contact contact) {
        try {
            JSONObject out = new JSONObject().put("type", DavClient.KIND_CONTACTS).put("file", file);
            JSONArray rows = new JSONArray();
            for (ContactMapper.Row row : contact.rows) {
                rows.put(new JSONObject().put("kind", row.mimeType).put("values", values(row.values)));
            }
            out.put("rows", rows).put("labels", new JSONArray(contact.labels));
            if (contact.photo != null) {
                out.put("photo", android.util.Base64.encodeToString(contact.photo, android.util.Base64.NO_WRAP));
            }
            return out.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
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

    /** The details of a copy, one per line, for showing. Empty when there is nothing to tell. */
    static String describe(Context context, String copy) {
        StringBuilder out = new StringBuilder();
        try {
            JSONObject object = new JSONObject(copy);
            JSONArray rows = object.getJSONArray("rows");
            boolean event = DavClient.KIND_CALENDAR.equals(object.optString("type"));
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                JSONObject values = row.getJSONObject("values");
                if (!event) {
                    describeContact(out, row.optString("kind"), values);
                } else if (i == 0) {
                    describeEvent(context, out, row, values);
                    if (rows.length() > 1) {
                        line(out, "Changed occurrences", Integer.toString(rows.length() - 1));
                    }
                }
            }
            JSONArray labels = object.optJSONArray("labels");
            if (labels != null && labels.length() > 0) {
                line(out, "Labels", labels.join(", ").replace("\"", ""));
            }
        } catch (JSONException e) {
            return "";
        }
        return out.toString();
    }

    private static void describeEvent(Context context, StringBuilder out, JSONObject row, JSONObject values)
            throws JSONException {
        line(out, "When", when(context, values));
        String rule = values.optString(Events.RRULE);
        if (!rule.isEmpty() || !values.optString(Events.RDATE).isEmpty()) {
            String word = rule.contains("FREQ=DAILY") ? "Daily" : rule.contains("FREQ=WEEKLY") ? "Weekly"
                    : rule.contains("FREQ=MONTHLY") ? "Monthly" : rule.contains("FREQ=YEARLY") ? "Yearly" : "Yes";
            line(out, "Repeats", word);
        }
        line(out, "Where", values.optString(Events.EVENT_LOCATION));
        StringBuilder guests = new StringBuilder();
        JSONArray list = row.getJSONArray("guests");
        for (int i = 0; i < list.length(); i++) {
            JSONObject guest = list.getJSONObject(i);
            guests.append(i == 0 ? "" : ", ")
                    .append(guest.optString("name").isEmpty() ? guest.optString("email") : guest.optString("name"));
        }
        line(out, "Guests", guests.toString());
        line(out, "Notes", values.optString(Events.DESCRIPTION));
    }

    private static String when(Context context, JSONObject values) {
        long start = values.optLong(Events.DTSTART);
        long end = values.optLong(Events.DTEND);
        if (end == 0) {
            try {
                end = start + EventMapper.seconds(values.optString(Events.DURATION, "PT0S")) * 1000L;
            } catch (IllegalArgumentException e) {
                end = start;
            }
        }
        boolean allDay = values.optInt(Events.ALL_DAY) != 0;
        int flags = DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_YEAR | DateUtils.FORMAT_SHOW_WEEKDAY
                | (allDay ? 0 : DateUtils.FORMAT_SHOW_TIME);
        return DateUtils.formatDateRange(context, new Formatter(new StringBuilder(), Locale.getDefault()), start, end,
                flags, allDay ? "UTC" : null).toString();
    }

    private static void describeContact(StringBuilder out, String kind, JSONObject values) {
        if (kind.equals(StructuredName.CONTENT_ITEM_TYPE)) {
            return;
        }
        String label = kind.equals(Phone.CONTENT_ITEM_TYPE) ? "Phone" : kind.equals(Email.CONTENT_ITEM_TYPE) ? "Email"
                : kind.equals(StructuredPostal.CONTENT_ITEM_TYPE) ? "Address"
                : kind.equals(Organization.CONTENT_ITEM_TYPE) ? "Company"
                : kind.equals(Website.CONTENT_ITEM_TYPE) ? "Website" : kind.equals(Note.CONTENT_ITEM_TYPE) ? "Notes"
                : kind.equals(Event.CONTENT_ITEM_TYPE)
                ? values.optInt(Event.TYPE) == Event.TYPE_BIRTHDAY ? "Birthday" : "Date" : "Other";
        StringBuilder text = new StringBuilder();
        String[] columns = ContactMapper.columns(kind);
        for (String column : columns == null ? new String[0] : columns) {
            boolean type = column.equals(Phone.TYPE) && !kind.equals(StructuredPostal.CONTENT_ITEM_TYPE)
                    && !kind.equals(Organization.CONTENT_ITEM_TYPE);
            Object value = values.opt(column);
            if (value instanceof String && !type && !((String) value).isEmpty()) {
                text.append(text.length() == 0 ? "" : ", ").append(((String) value).replace('\n', ' '));
            }
        }
        line(out, label, text.toString());
    }

    private static void line(StringBuilder out, String label, String value) {
        if (!value.trim().isEmpty()) {
            out.append(out.length() == 0 ? "" : "\n").append(label).append(": ").append(value.trim());
        }
    }

    /**
     * ": the time and the place", to go behind "Changed on the server". Empty when it can't be told
     * what changed, for which {@code groups} may be null.
     */
    static String changes(java.util.List<String> groups) {
        if (groups == null || groups.isEmpty()) {
            return "";
        }
        if (groups.contains(EventMapper.OCCURRENCES)) {
            // An occurrence more or less makes every other detail differ too.
            return ", including single occurrences";
        }
        java.util.List<String> names = new java.util.ArrayList<>();
        for (String group : groups) {
            names.add("the " + name(group));
        }
        StringBuilder out = new StringBuilder();
        Iterator<String> it = names.iterator();
        while (it.hasNext()) {
            String name = it.next();
            out.append(out.length() == 0 ? "" : it.hasNext() ? ", " : " and ").append(name);
        }
        return ": " + out;
    }

    private static String name(String group) {
        switch (group) {
            case EventMapper.BUSY:
                return "busy or free setting";
            case EventMapper.PRIVACY:
                return "privacy setting";
            case "phones":
                return "phone numbers";
            case "emails":
                return "email addresses";
            case "chat":
                return "chat names";
            default:
                return group;
        }
    }
}
