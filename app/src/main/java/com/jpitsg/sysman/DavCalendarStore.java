package com.jpitsg.sysman;

import android.accounts.Account;
import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.CalendarContract;
import android.provider.CalendarContract.Attendees;
import android.provider.CalendarContract.Calendars;
import android.provider.CalendarContract.Events;
import android.provider.CalendarContract.Reminders;

import java.io.IOException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * One calendar in Android's calendar storage.
 *
 * <p>A series with its changed occurrences takes several rows there, which are one event here. Every
 * changed occurrence has its own sync ID from the start, because Android forgets about deleted ones
 * without.
 */
final class DavCalendarStore extends DavStore<EventMapper.Unit> {
    /** The version of the file an event was made from, in all of its rows. Empty for "fetch it again". */
    private static final String TAG = Events.SYNC_DATA1;
    /** The file an event comes from, in all of its rows that this app knows of. */
    private static final String FILE = Events.SYNC_DATA2;
    /**
     * The address of the calendar that file is in, in the same rows. An app that moves an event to
     * another calendar changes only its calendar.
     */
    private static final String HOME = Events.SYNC_DATA6;
    // The rest stands only in the first row of an event, which is the series itself if there is one.
    /** A {@link Fingerprint} of what the phone had when both sides were last in step. */
    private static final String SYNCED = Events.SYNC_DATA3;
    /** The same of what the server had then. */
    private static final String KNOWN = Events.SYNC_DATA4;
    private static final String NOTE = Events.SYNC_DATA5;
    private static final String STATE = Calendars.CAL_SYNC1;

    /** All rows of an event, also those an app has just added. */
    private static final String UNIT = "(" + FILE + "=? OR " + Events.ORIGINAL_SYNC_ID + "=?)";
    /** After a fresh insert Android leaves its marks empty, not 0. */
    private static final String DIRTY = "ifnull(" + Events.DIRTY + ",0)!=0";
    private static final String DELETED = "ifnull(" + Events.DELETED + ",0)!=0";
    /** Rows in which something was changed here that isn't settled. */
    private static final String WAITING = DIRTY + " OR " + DELETED + " OR " + NOTE + " IS NOT NULL OR " + FILE
            + " IS NULL";
    /**
     * Rows that belong to this calendar's file, or to none yet. What an app has moved here from another
     * calendar isn't part of it before that has been sorted out.
     */
    private static final String HERE = HOME + " IS NULL OR " + HOME + "=?";

    private final EventMapper mapper;
    private final String owner;
    private long calendarId = -1;

    /** @param owner the address events in there are organised from, "" when it isn't known */
    DavCalendarStore(Context context, Account account, DavAccounts.Place place, String owner) {
        super(context, account, place, CalendarContract.AUTHORITY);
        // Android wants an owner even when there is no address. This can't be taken for one, or events
        // would go out in the name of somebody who doesn't exist.
        this.owner = owner.isEmpty() ? account.name.replace("@", " at ") : owner;
        this.mapper = new EventMapper(ZoneId.systemDefault(), this.owner);
    }

    @Override
    DavFormat<EventMapper.Unit> format() {
        return mapper;
    }

    // ------------------------------------------------------------
    //  The calendar itself
    // ------------------------------------------------------------

    @Override
    void open() throws IOException {
        ContentValues values = new ContentValues();
        values.put(Calendars.CALENDAR_DISPLAY_NAME, place.name);
        values.put(Calendars.CALENDAR_COLOR, place.color == 0 ? 0xff3f7cf4 : place.color);
        values.put(Calendars.CALENDAR_ACCESS_LEVEL, place.readOnly ? Calendars.CAL_ACCESS_READ
                : place.shared ? Calendars.CAL_ACCESS_EDITOR : Calendars.CAL_ACCESS_OWNER);
        values.put(Calendars.OWNER_ACCOUNT, owner);
        values.put(MARKED, "1");
        if (calendarId() < 0) {
            values.put(Calendars.ACCOUNT_NAME, account.name);
            values.put(Calendars.ACCOUNT_TYPE, account.type);
            values.put(Calendars._SYNC_ID, place.uri);
            values.put(Calendars.NAME, place.uri);
            values.put(Calendars.SYNC_EVENTS, 1);
            values.put(Calendars.VISIBLE, 1);
            values.put(Calendars.CAN_ORGANIZER_RESPOND, 1);
            values.put(Calendars.MAX_REMINDERS, 20);
            values.put(Calendars.ALLOWED_REMINDERS, Reminders.METHOD_ALERT + "," + Reminders.METHOD_EMAIL);
            values.put(Calendars.ALLOWED_AVAILABILITY, Events.AVAILABILITY_BUSY + "," + Events.AVAILABILITY_FREE);
            Uri created = resolver.insert(uri(Calendars.CONTENT_URI), values);
            if (created == null) {
                throw new IOException("Android didn't create the calendar");
            }
            calendarId = ContentUris.parseId(created);
            return;
        }
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        String before = owner;
        boolean marked = false;
        try (Cursor cursor = query(Calendars.CONTENT_URI, new String[]{Calendars.OWNER_ACCOUNT, MARKED},
                Calendars._ID + "=?", own(), null)) {
            if (cursor.moveToFirst()) {
                before = text(cursor, 0);
                marked = text(cursor, 1).equals("1");
            }
        }
        if (!before.equals(owner)) {
            // Events that name no organiser go by the owner, whose address has only become known now.
            out.add(ContentProviderOperation.newUpdate(uri(Events.CONTENT_URI))
                    .withSelection(Events.CALENDAR_ID + "=? AND " + Events.ORGANIZER + "=?", own(before))
                    .withValue(Events.ORGANIZER, owner).build());
        }
        if (!marked) {
            // Rows from before the app wrote down where they belong, once.
            out.add(ContentProviderOperation.newUpdate(uri(Events.CONTENT_URI))
                    .withSelection(Events.CALENDAR_ID + "=? AND " + FILE + " IS NOT NULL AND " + HOME + " IS NULL",
                            own()).withValue(HOME, place.uri).build());
        }
        out.add(ContentProviderOperation.newUpdate(uri(Calendars.CONTENT_URI, calendarId)).withValues(values).build());
        carryOut(out);
    }

    /** Where the calendar stands in Android's list, or -1 when it isn't there. */
    private long calendarId() {
        if (calendarId < 0) {
            calendarId = find(resolver, account, place.uri);
        }
        return calendarId;
    }

    private static long find(ContentResolver resolver, Account account, String placeUri) {
        try (Cursor cursor = resolver.query(asSyncAdapter(Calendars.CONTENT_URI, account),
                new String[]{Calendars._ID}, Calendars.ACCOUNT_NAME + "=? AND " + Calendars.ACCOUNT_TYPE + "=? AND "
                        + Calendars._SYNC_ID + "=?", new String[]{account.name, account.type, placeUri}, null)) {
            return cursor != null && cursor.moveToFirst() ? cursor.getLong(0) : -1L;
        }
    }

    /** Removes a calendar with its events from the phone. Nothing is sent to the server. */
    static void delete(ContentResolver resolver, Account account, String placeUri) {
        long id = find(resolver, account, placeUri);
        if (id >= 0) {
            resolver.delete(asSyncAdapter(ContentUris.withAppendedId(Calendars.CONTENT_URI, id), account), null, null);
        }
    }

    /** Whether a calendar account holds anything that hasn't reached the server. */
    static boolean unsent(ContentResolver resolver, Account account) {
        try (Cursor cursor = resolver.query(asSyncAdapter(Events.CONTENT_URI, account), new String[]{Events._ID},
                Calendars.ACCOUNT_NAME + "=? AND " + Calendars.ACCOUNT_TYPE + "=? AND (" + WAITING + ")",
                new String[]{account.name, account.type}, null)) {
            return cursor != null && cursor.getCount() > 0;
        }
    }

    /** Series count once. */
    @Override
    int count() throws IOException {
        try (Cursor cursor = events(new String[]{Events._ID}, "NOT " + DELETED + " AND " + Events.ORIGINAL_SYNC_ID
                + " IS NULL AND " + Events.ORIGINAL_ID + " IS NULL")) {
            return cursor.getCount();
        }
    }

    @Override
    String title(String file) throws IOException {
        try (Cursor cursor = events(new String[]{Events.TITLE}, FILE + "=?", file)) {
            return cursor.moveToFirst() ? DavCopy.title(text(cursor, 0)) : "";
        }
    }

    @Override
    public DavSyncEngine.State state() throws IOException {
        try (Cursor cursor = query(Calendars.CONTENT_URI, new String[]{STATE}, Calendars._ID + "=?", own(), null)) {
            return DavSyncEngine.State.read(cursor.moveToFirst() ? text(cursor, 0) : "");
        }
    }

    @Override
    public void saveState(DavSyncEngine.State state) {
        ContentValues values = new ContentValues();
        values.put(STATE, state.write());
        resolver.update(uri(Calendars.CONTENT_URI, calendarId()), values, null, null);
    }

    // ------------------------------------------------------------
    //  Reading
    // ------------------------------------------------------------

    /** Arguments for a selection that begins with the calendar. */
    private String[] own(String... more) {
        String[] out = new String[more.length + 1];
        out[0] = Long.toString(calendarId());
        System.arraycopy(more, 0, out, 1, more.length);
        return out;
    }

    /** Rows of this calendar, the oldest first. */
    private Cursor events(String[] columns, String selection, String... arguments) throws IOException {
        return events(calendarId(), columns, selection, arguments);
    }

    /** Rows of one of the account's calendars, the oldest first. */
    private Cursor events(long calendar, String[] columns, String selection, String... arguments)
            throws IOException {
        String[] all = new String[arguments.length + 1];
        all[0] = Long.toString(calendar);
        System.arraycopy(arguments, 0, all, 1, arguments.length);
        return query(Events.CONTENT_URI, columns, Events.CALENDAR_ID + "=?"
                + (selection.isEmpty() ? "" : " AND (" + selection + ")"), all, Events._ID);
    }

    /** A row as Android has it, before it is clear which occurrence it stands for. */
    private static final class Found {
        long id;
        String file;
        String syncId;
        /** The series an occurrence belongs to, as far as the row says so. */
        String seriesFile;
        long seriesId;
        boolean dirty;
        boolean deleted;
        String note;
        String tag = "";
        String synced = "";
        String known = "";
        final Map<String, Object> values = new LinkedHashMap<>();

        /** Whether it stands for an event or series as a whole. */
        boolean whole() {
            return syncId.indexOf('#') < 0 && seriesFile.isEmpty() && seriesId == 0;
        }

        private long number(String column, long missing) {
            Object value = values.get(column);
            return value instanceof Number ? ((Number) value).longValue() : missing;
        }

        /** How the occurrence is called. An app that adds one only says which time of the series it is. */
        String occurrence(EventMapper.Row series) {
            int hash = syncId.indexOf('#');
            if (hash >= 0) {
                return syncId.substring(hash + 1);
            }
            boolean allDay = number(Events.ORIGINAL_ALL_DAY, series == null ? number(Events.ALL_DAY, 0)
                    : series.number(Events.ALL_DAY)) != 0;
            return EventMapper.occurrenceKey(series,
                    number(Events.ORIGINAL_INSTANCE_TIME, number(Events.DTSTART, 0)), allDay);
        }
    }

    private static final String[] MARKS = {Events._ID, FILE, Events._SYNC_ID, Events.ORIGINAL_SYNC_ID,
            Events.ORIGINAL_ID, Events.DIRTY, Events.DELETED, NOTE};

    private static Found marks(Cursor cursor) {
        Found row = new Found();
        row.id = cursor.getLong(0);
        row.file = text(cursor, 1);
        row.syncId = text(cursor, 2);
        row.seriesFile = text(cursor, 3);
        row.seriesId = cursor.isNull(4) ? 0 : cursor.getLong(4);
        row.dirty = cursor.getInt(5) != 0;
        row.deleted = cursor.getInt(6) != 0;
        row.note = text(cursor, 7);
        return row;
    }

    /** The rows of one event as they are on the phone. */
    private static final class Rows {
        final EventMapper.Unit unit = new EventMapper.Unit();
        /** Row IDs by occurrence. */
        final Map<String, Long> ids = new LinkedHashMap<>();
        /** The occurrences an app has added. They don't bear the name of the file yet. */
        final Set<String> nameless = new HashSet<>();
        /** The occurrences an app has deleted, which Android only marks. */
        final Set<String> dropped = new HashSet<>();
        /** Rows for an occurrence that has a newer one. */
        final List<Long> doubles = new ArrayList<>();
        /** The first row, which holds what is remembered about the event. */
        Found head;
        /** How many rows have been edited since the last look. */
        int dirty;
        boolean deleted;

        boolean touched() {
            return dirty > 0 || deleted || !dropped.isEmpty() || !nameless.isEmpty() || !head.note.isEmpty();
        }
    }

    /** An event by its file. Null when there is none. */
    private Rows load(String file) throws IOException {
        long first = -1;
        try (Cursor cursor = events(new String[]{Events._ID, Events._SYNC_ID}, FILE + "=?", file)) {
            while (cursor.moveToNext()) {
                first = first < 0 || text(cursor, 1).equals(file) ? cursor.getLong(0) : first;
            }
        }
        return first < 0 ? null : load(UNIT + " OR " + Events.ORIGINAL_ID + "=?", file, file, Long.toString(first));
    }

    /** An event by its first row. Null when there is no such row any more. */
    private Rows load(long id) throws IOException {
        String file = file(id);
        return file == null ? null : !file.isEmpty() ? load(file)
                : load(Events._ID + "=? OR " + Events.ORIGINAL_ID + "=?", Long.toString(id), Long.toString(id));
    }

    /** The file a row belongs to, "" when it has none yet, and null when there is no such row. */
    private String file(long id) throws IOException {
        try (Cursor cursor = events(new String[]{FILE}, Events._ID + "=?", Long.toString(id))) {
            return cursor.moveToFirst() ? text(cursor, 0) : null;
        }
    }

    private Rows load(String selection, String... arguments) throws IOException {
        return loadIn(calendarId(), selection, arguments);
    }

    /** The rows of one event in one of the account's calendars. */
    private Rows loadIn(long calendar, String selection, String... arguments) throws IOException {
        List<String> columns = new ArrayList<>(Arrays.asList(MARKS));
        columns.addAll(Arrays.asList(TAG, SYNCED, KNOWN));
        int first = columns.size();
        columns.addAll(Arrays.asList(EventMapper.COLUMNS));
        List<Found> found = new ArrayList<>();
        try (Cursor cursor = events(calendar, columns.toArray(new String[0]), selection, arguments)) {
            while (cursor.moveToNext()) {
                Found row = marks(cursor);
                row.tag = text(cursor, first - 3);
                row.synced = text(cursor, first - 2);
                row.known = text(cursor, first - 1);
                for (int i = 0; i < EventMapper.COLUMNS.length; i++) {
                    int index = first + i;
                    row.values.put(EventMapper.COLUMNS[i], cursor.isNull(index) ? null
                            : cursor.getType(index) == Cursor.FIELD_TYPE_INTEGER ? (Object) cursor.getLong(index)
                            : cursor.getString(index));
                }
                // The series first, because its occurrences are named after its times.
                found.add(row.whole() ? 0 : found.size(), row);
            }
        }
        if (found.isEmpty()) {
            return null;
        }
        Rows rows = new Rows();
        rows.head = found.get(0);
        rows.unit.detached = !rows.head.whole();
        EventMapper.Row series = null;
        Map<String, Found> best = new LinkedHashMap<>();
        for (Found row : found) {
            String occurrence = row.whole() ? "" : row.occurrence(series);
            if (row.whole()) {
                series = new EventMapper.Row("");
                series.values.putAll(row.values);
            }
            rows.dirty += row.dirty ? 1 : 0;
            Found other = best.get(occurrence);
            boolean better = other == null || (row.dirty == other.dirty ? row.id > other.id : row.dirty);
            if (other != null) {
                rows.doubles.add(better ? other.id : row.id);
            }
            if (better) {
                best.put(occurrence, row);
            }
        }
        rows.deleted = true;
        for (Found row : best.values()) {
            // A series goes as a whole, whatever its occurrences say.
            rows.deleted &= row.deleted || !rows.unit.detached && !row.whole();
        }
        for (Map.Entry<String, Found> entry : best.entrySet()) {
            Found source = entry.getValue();
            EventMapper.Row row = new EventMapper.Row(entry.getKey());
            row.values.putAll(source.values);
            if (source.deleted && !rows.deleted) {
                row.values.put(Events.STATUS, (long) Events.STATUS_CANCELED);
                rows.dropped.add(row.occurrence);
            }
            if (source.file.isEmpty()) {
                rows.nameless.add(row.occurrence);
            }
            readDetails(row, source.id);
            rows.ids.put(row.occurrence, source.id);
            rows.unit.rows.add(row);
        }
        return rows;
    }

    /** In no particular order: Android joins other tables here, so it can't sort by the usual column. */
    private void readDetails(EventMapper.Row row, long id) throws IOException {
        String[] event = {Long.toString(id)};
        try (Cursor cursor = query(Reminders.CONTENT_URI, new String[]{Reminders.MINUTES, Reminders.METHOD},
                Reminders.EVENT_ID + "=?", event, null)) {
            while (cursor.moveToNext()) {
                row.reminders.add(new EventMapper.Reminder(cursor.getInt(0), cursor.getInt(1)));
            }
        }
        try (Cursor cursor = query(Attendees.CONTENT_URI, new String[]{Attendees.ATTENDEE_EMAIL,
                Attendees.ATTENDEE_NAME, Attendees.ATTENDEE_RELATIONSHIP, Attendees.ATTENDEE_TYPE,
                Attendees.ATTENDEE_STATUS}, Attendees.EVENT_ID + "=?", event, null)) {
            while (cursor.moveToNext()) {
                row.guests.add(new EventMapper.Guest(text(cursor, 0), text(cursor, 1), cursor.getInt(2),
                        cursor.getInt(3), cursor.getInt(4)));
            }
        }
    }

    private static DavSyncEngine.Local<EventMapper.Unit> local(Rows rows) {
        return new DavSyncEngine.Local<>(rows.head.id, rows.head.file, rows.head.tag, rows.unit,
                Fingerprint.read(rows.head.synced), Fingerprint.read(rows.head.known), DavNote.read(rows.head.note),
                rows.deleted, rows.touched());
    }

    @Override
    public DavSyncEngine.Local<EventMapper.Unit> read(String file) throws IOException {
        Rows rows = load(file);
        return rows == null ? null : local(rows);
    }

    @Override
    public Map<String, String> tags() throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        Set<String> readable = new HashSet<>();
        Set<String> fresh = new HashSet<>();
        try (Cursor cursor = events(new String[]{FILE, TAG, SYNCED, NOTE}, FILE + " IS NOT NULL AND (" + HERE + ")",
                place.uri)) {
            while (cursor.moveToNext()) {
                String file = cursor.getString(0);
                String tag = text(cursor, 1);
                String other = out.get(file);
                // An event is only up to date when all of its rows are.
                out.put(file, other == null || other.equals(tag) ? tag : "");
                if (text(cursor, 2).startsWith(EventMapper.VERSION + ";")) {
                    readable.add(file);
                }
                DavNote note = DavNote.read(text(cursor, 3));
                if (note != null && note.fresh) {
                    fresh.add(file);
                }
            }
        }
        out.keySet().removeAll(fresh);
        for (Map.Entry<String, String> entry : out.entrySet()) {
            if (!readable.contains(entry.getKey())) {
                entry.setValue("");
            }
        }
        return out;
    }

    // ------------------------------------------------------------
    //  What was changed here
    // ------------------------------------------------------------

    @Override
    public List<DavSyncEngine.Waiting> waiting() throws IOException {
        try (Cursor cursor = events(new String[]{Events._ID}, "(" + WAITING + ") AND (" + HERE + ")", place.uri)) {
            if (cursor.getCount() == 0) {
                // Most of the time. Only otherwise is it worth finding out which rows belong together.
                return new ArrayList<>();
            }
        }
        Map<Long, Found> rows = new LinkedHashMap<>();
        // The first row of every event, by file.
        Map<String, Found> heads = new HashMap<>();
        try (Cursor cursor = events(MARKS, HERE, place.uri)) {
            while (cursor.moveToNext()) {
                Found row = marks(cursor);
                rows.put(row.id, row);
                if (!row.file.isEmpty() && (row.whole() || !heads.containsKey(row.file))) {
                    heads.put(row.file, row);
                }
            }
        }
        Map<Found, List<Found>> events = new LinkedHashMap<>();
        for (Found row : rows.values()) {
            Found head = heads.get(row.file.isEmpty() ? row.seriesFile : row.file);
            if (head == null && rows.containsKey(row.seriesId)) {
                Found series = rows.get(row.seriesId);
                head = series.file.isEmpty() ? series : heads.get(series.file);
            }
            // An occurrence whose series is gone stands by itself.
            head = head == null ? row : head;
            if (!events.containsKey(head)) {
                events.put(head, new ArrayList<Found>());
            }
            events.get(head).add(row);
        }
        List<DavSyncEngine.Waiting> out = new ArrayList<>();
        for (Map.Entry<Found, List<Found>> event : events.entrySet()) {
            Found head = event.getKey();
            boolean any = !head.note.isEmpty();
            boolean dirty = false;
            boolean all = true;
            for (Found row : event.getValue()) {
                any |= row.dirty || row.deleted || row.file.isEmpty();
                dirty |= row.dirty;
                all &= row.deleted;
            }
            if (any) {
                out.add(new DavSyncEngine.Waiting(head.id, head.file, head.whole() ? head.deleted : all, dirty,
                        DavNote.read(head.note)));
            }
        }
        return out;
    }

    /** Gives a row the name of its file, and an occurrence that of its series. */
    private void name(ContentProviderOperation.Builder row, String file, String occurrence, boolean detached) {
        row.withValue(FILE, file).withValue(HOME, place.uri)
                .withValue(Events._SYNC_ID, occurrence.isEmpty() ? file : file + "#" + occurrence);
        if (!occurrence.isEmpty()) {
            row.withValue(Events.ORIGINAL_SYNC_ID, detached ? null : file);
            if (detached) {
                row.withValue(Events.ORIGINAL_ID, null);
            }
        }
    }

    /** Only with its times does Android work out anew on which days it shows an event. */
    private static void fill(ContentProviderOperation.Builder row, Map<String, Object> values) {
        for (Map.Entry<String, Object> value : values.entrySet()) {
            row.withValue(value.getKey(), value.getValue());
        }
    }

    @Override
    public DavSyncEngine.Local<EventMapper.Unit> claim(DavSyncEngine.Waiting item) throws IOException {
        Rows rows = load(item.id);
        if (rows == null) {
            return null;
        }
        boolean isNew = rows.head.file.isEmpty();
        String file = isNew ? UUID.randomUUID() + ".ics" : rows.head.file;
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        for (EventMapper.Row row : rows.unit.rows) {
            long id = rows.ids.get(row.occurrence);
            ContentProviderOperation.Builder builder = ContentProviderOperation
                    .newUpdate(uri(Events.CONTENT_URI, id)).withValue(Events.DIRTY, 0);
            if (rows.nameless.contains(row.occurrence)) {
                name(builder, file, row.occurrence, rows.unit.detached);
            }
            if (rows.dropped.contains(row.occurrence)) {
                // Deleting one occurrence is a change to its series, and no deletion.
                fill(builder, row.values);
                name(builder, file, row.occurrence, rows.unit.detached);
                builder.withValue(Events.DELETED, 0);
            }
            if (id == rows.head.id && rows.head.note.isEmpty()) {
                DavNote note = new DavNote();
                note.fresh = isNew;
                builder.withValue(NOTE, note.toString());
            }
            out.add(builder.build());
        }
        for (Long id : rows.doubles) {
            out.add(ContentProviderOperation.newDelete(uri(Events.CONTENT_URI, id)).build());
        }
        carryOut(out);
        // Only now, so that an edit made a moment ago is in it.
        rows = load(item.id);
        return rows == null ? null : local(rows);
    }

    @Override
    public void note(DavSyncEngine.Local<EventMapper.Unit> item, DavNote note) {
        ContentValues values = new ContentValues();
        values.put(NOTE, note.toString());
        resolver.update(uri(Events.CONTENT_URI, item.id), values, null, null);
    }

    @Override
    public void mark(DavSyncEngine.Local<EventMapper.Unit> item, Fingerprint synced, Fingerprint known, String tag,
                     DavNote note) throws IOException {
        String file = file(item.id);
        if (file == null) {
            return;
        }
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        out.add(ContentProviderOperation.newUpdate(uri(Events.CONTENT_URI))
                .withSelection(Events.CALENDAR_ID + "=? AND " + FILE + "=?", own(file))
                .withValue(TAG, text(tag)).build());
        out.add(ContentProviderOperation.newUpdate(uri(Events.CONTENT_URI, item.id))
                .withValue(SYNCED, synced.toString()).withValue(KNOWN, known.toString())
                .withValue(NOTE, note == null ? null : note.toString()).build());
        carryOut(out);
    }

    @Override
    public void restore(DavSyncEngine.Local<EventMapper.Unit> item) throws IOException {
        Rows rows = load(item.id);
        if (rows == null) {
            return;
        }
        Fingerprint synced = Fingerprint.read(rows.head.synced);
        for (String detail : new ArrayList<>(synced.groups())) {
            if (mapper.staysHere(detail)) {
                // Android drops the reminders of an event as soon as it is marked as deleted. That they
                // are missing now isn't the user's doing.
                synced.remove(detail);
            }
        }
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        for (EventMapper.Row row : rows.unit.rows) {
            long id = rows.ids.get(row.occurrence);
            ContentProviderOperation.Builder builder = ContentProviderOperation.newUpdate(uri(Events.CONTENT_URI, id));
            fill(builder, row.values);
            name(builder, rows.head.file, row.occurrence, rows.unit.detached);
            builder.withValue(Events.DELETED, 0).withValue(Events.DIRTY, 0).withValue(TAG, null);
            if (id == rows.head.id) {
                builder.withValue(SYNCED, synced.toString()).withValue(NOTE, null);
            }
            out.add(builder.build());
        }
        carryOut(out);
    }

    @Override
    public String renew(DavSyncEngine.Local<EventMapper.Unit> item) throws IOException {
        Rows rows = load(item.id);
        if (rows == null) {
            return item.file;
        }
        String file = UUID.randomUUID() + ".ics";
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        for (EventMapper.Row row : rows.unit.rows) {
            long id = rows.ids.get(row.occurrence);
            ContentProviderOperation.Builder builder = ContentProviderOperation
                    .newUpdate(uri(Events.CONTENT_URI, id)).withValue(TAG, null).withValue(Events.UID_2445, null);
            name(builder, file, row.occurrence, rows.unit.detached);
            if (id == rows.head.id) {
                builder.withValue(NOTE, item.note.toString());
            }
            out.add(builder.build());
        }
        carryOut(out);
        return file;
    }

    @Override
    public boolean remove(DavSyncEngine.Local<EventMapper.Unit> item) throws IOException {
        String file = file(item.id);
        if (file == null) {
            return true;
        }
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        out.add(ContentProviderOperation.newAssertQuery(uri(Events.CONTENT_URI))
                .withSelection(Events.CALENDAR_ID + "=? AND " + UNIT + " AND (" + DIRTY + " OR " + FILE + " IS NULL)",
                        own(file, file)).withExpectedCount(0).build());
        out.add(ContentProviderOperation.newDelete(uri(Events.CONTENT_URI))
                .withSelection(Events.CALENDAR_ID + "=? AND " + UNIT, own(file, file)).build());
        return carryOut(out);
    }

    // ------------------------------------------------------------
    //  Events an app has moved here
    // ------------------------------------------------------------

    /** Whether every row that has a file says in which calendar the server has it. */
    private static final String MARKED = Calendars.CAL_SYNC2;

    /** An event that an app moved to this calendar, from another one of the account or from elsewhere. */
    static final class Moved {
        /** The address of its own calendar, "" when it comes from elsewhere. */
        final String home;
        final String file;
        /** Its own calendar on the phone, or -1 when that isn't one of the account's that are synced. */
        final long homeId;
        final EventMapper.Unit content;
        /** Its rows here, and those still in its own calendar. */
        final List<Long> here;
        final List<Long> there;
        /** What its first row holds, for one that takes its place there. */
        final Found head;
        /** Its own calendar has it again by now, which makes this one a copy. */
        final boolean copy;
        final boolean guests;
        /** Deleted here since. */
        final boolean deleted;
        /** Why it can't go along, or 0. */
        final int why;

        Moved(String home, String file, long homeId, EventMapper.Unit content, List<Long> here, List<Long> there,
              Found head, boolean copy, boolean guests, boolean deleted, int why) {
            this.home = home;
            this.file = file;
            this.homeId = homeId;
            this.content = content;
            this.here = here;
            this.there = there;
            this.head = head;
            this.copy = copy;
            this.guests = guests;
            this.deleted = deleted;
            this.why = why;
        }
    }

    /**
     * What apps have moved to this calendar. Android lets them change the calendar of an event and
     * nothing else, so its rows still bear the name of a file in the other one: the sync of this one
     * would take it for deleted on the server, and the other one would get it back from there.
     *
     * @param homes the account's calendars that are synced, by their addresses
     */
    List<Moved> moved(Map<String, DavAccounts.Place> homes) throws IOException {
        List<Moved> out = new ArrayList<>();
        if (calendarId() < 0) {
            return out;
        }
        try (Cursor cursor = query(Calendars.CONTENT_URI, new String[]{MARKED}, Calendars._ID + "=?", own(), null)) {
            if (!cursor.moveToFirst() || !text(cursor, 0).equals("1")) {
                // Until then, a row that doesn't say where it belongs is from before the app wrote it down.
                return out;
            }
        }
        Set<List<String>> events = new LinkedHashSet<>();
        try (Cursor cursor = events(new String[]{HOME, FILE}, FILE + " IS NOT NULL AND (" + HOME + " IS NULL OR "
                + HOME + "!=?)", place.uri)) {
            while (cursor.moveToNext()) {
                events.add(Arrays.asList(text(cursor, 0), text(cursor, 1)));
            }
        }
        for (List<String> event : events) {
            Moved moved = moved(homes.get(event.get(0)), event.get(0), event.get(1));
            if (moved != null) {
                out.add(moved);
            }
        }
        return out;
    }

    private Moved moved(DavAccounts.Place home, String homeUri, String file) throws IOException {
        List<String> arguments = new ArrayList<>();
        if (!homeUri.isEmpty()) {
            arguments.add(homeUri);
        }
        arguments.add(file);
        String which = (homeUri.isEmpty() ? HOME + " IS NULL" : HOME + "=?") + " AND " + FILE + "=?";
        Rows here = load(which, arguments.toArray(new String[0]));
        Long series = here == null ? null : here.ids.get("");
        if (series != null) {
            // With the occurrences that were changed here and haven't been sent yet.
            arguments.add(Long.toString(series));
            here = load("(" + which + ") OR " + Events.ORIGINAL_ID + "=?", arguments.toArray(new String[0]));
        }
        if (here == null) {
            return null;
        }
        long homeId = home == null ? -1 : find(resolver, account, homeUri);
        // What is left there: an app may move only the series, without the occurrences that differ.
        Rows there = homeId < 0 ? null : loadIn(homeId, UNIT + " OR " + Events.ORIGINAL_ID + "=?", file, file,
                Long.toString(series == null ? -1 : series));
        boolean whole = here.head.whole();
        boolean copy = whole && there != null && there.head.whole() && !there.head.deleted;
        boolean guests = guests(here.unit) || there != null && guests(there.unit);
        int why = homeId < 0 || copy ? 0 : !whole ? DavText.MOVE_OCCURRENCE
                : place.readOnly ? DavText.MOVE_READ_ONLY : home.readOnly ? DavText.MOVE_HOME_READ_ONLY
                : home.shared && confidential(here.unit) ? DavText.MOVE_CONFIDENTIAL
                : guests && !home.owner.equals(place.owner) ? DavText.MOVE_OWNER : 0;
        return new Moved(homeUri, file, homeId, here.unit, rowIds(here),
                there == null ? new ArrayList<Long>() : rowIds(there), here.head, copy, guests, here.deleted, why);
    }

    /** It is a new event here: its own calendar isn't synced, or has it again. */
    void adopt(Moved moved) throws IOException {
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        renew(out, moved.here, false, moved.guests);
        carryOut(out);
    }

    /** Back in its own calendar, as it was. */
    void moveBack(Moved moved) throws IOException {
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        for (Long id : moved.here) {
            out.add(ContentProviderOperation.newUpdate(uri(Events.CONTENT_URI, id))
                    .withValue(Events.CALENDAR_ID, moved.homeId).build());
        }
        carryOut(out);
    }

    /** The server has moved its file here, and so are all of its rows. It is fetched again. */
    void arrived(Moved moved) throws IOException {
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        List<Long> all = new ArrayList<>(moved.here);
        all.addAll(moved.there);
        for (Long id : all) {
            ContentProviderOperation.Builder row = ContentProviderOperation.newUpdate(uri(Events.CONTENT_URI, id))
                    .withValue(Events.CALENDAR_ID, calendarId()).withValue(HOME, place.uri).withValue(TAG, null);
            out.add(organized(row, moved.guests).build());
        }
        carryOut(out);
    }

    /**
     * Without guests, an event is organised by whoever owns the calendar it is in, and that may be
     * somebody else here.
     */
    private ContentProviderOperation.Builder organized(ContentProviderOperation.Builder row, boolean guests) {
        return guests ? row : row.withValue(Events.ORGANIZER, owner);
    }

    /**
     * Deleted in its own calendar as if the user had done so, and new here, the way an app does it that
     * copies an event. What the app doesn't understand of it stays behind, in History.
     */
    void replace(Moved moved) throws IOException {
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        // A row takes its place there. It is deleted the way an app does it, so that Android doesn't show
        // it in the meantime.
        ContentProviderOperation.Builder stand = ContentProviderOperation.newInsert(uri(Events.CONTENT_URI));
        fill(stand, moved.head.values);
        stand.withValue(Events.CALENDAR_ID, moved.homeId).withValue(FILE, moved.file).withValue(HOME, moved.home)
                .withValue(Events._SYNC_ID, moved.head.syncId).withValue(TAG, text(moved.head.tag))
                .withValue(SYNCED, text(moved.head.synced)).withValue(KNOWN, text(moved.head.known))
                .withValue(NOTE, text(moved.head.note)).withValue(Events.DIRTY, 0).withValue(Events.DELETED, 0);
        int index = out.size();
        out.add(stand.build());
        out.add(ContentProviderOperation.newDelete(Events.CONTENT_URI)
                .withSelection(Events._ID + "=?", new String[]{""}).withSelectionBackReference(0, index).build());
        List<Long> all = new ArrayList<>(moved.here);
        all.addAll(moved.there);
        renew(out, all, true, moved.guests);
        carryOut(out);
    }

    /** All rows of an event, also those that stand for the same occurrence as another one. */
    private static List<Long> rowIds(Rows rows) {
        List<Long> out = new ArrayList<>(rows.ids.values());
        out.addAll(rows.doubles);
        return out;
    }

    /** Rows that make an event that this calendar has never sent, as if an app had just added it here. */
    private void renew(List<ContentProviderOperation> out, List<Long> ids, boolean move, boolean guests) {
        for (Long id : ids) {
            ContentProviderOperation.Builder row = organized(ContentProviderOperation.newUpdate(
                    uri(Events.CONTENT_URI, id)), guests);
            if (move) {
                row.withValue(Events.CALENDAR_ID, calendarId());
            } else {
                // Its own calendar has it, or may get it back: the two are two events by now.
                row.withValue(Events.UID_2445, null);
            }
            out.add(row.withValue(FILE, null).withValue(HOME, null).withValue(Events._SYNC_ID, null)
                    .withValue(Events.ORIGINAL_SYNC_ID, null).withValue(TAG, null).withValue(SYNCED, null)
                    .withValue(KNOWN, null).withValue(NOTE, null).withValue(Events.DIRTY, 1).build());
        }
    }

    /**
     * Whether anybody takes part besides the one who organises it. Whose calendar it is doesn't count
     * here: it came from another one.
     */
    private static boolean guests(EventMapper.Unit unit) {
        for (EventMapper.Row row : unit.rows) {
            String organizer = CalendarAddress.email(row.string(Events.ORGANIZER));
            for (EventMapper.Guest guest : EventMapper.guestsOf(row)) {
                if (!guest.email.equalsIgnoreCase(organizer)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean confidential(EventMapper.Unit unit) {
        for (EventMapper.Row row : unit.rows) {
            if (row.number(Events.ACCESS_LEVEL) == Events.ACCESS_CONFIDENTIAL) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------
    //  Writing
    // ------------------------------------------------------------

    /** What goes into the rows of an event beside the event itself. */
    private static final class Marks {
        final ContentValues every = new ContentValues();
        final ContentValues added = new ContentValues();
        final ContentValues first = new ContentValues();
    }

    @Override
    public DavSyncEngine.Written<EventMapper.Unit> write(String file, String tag, String text) throws IOException {
        EventMapper.Unit server;
        Fingerprint known;
        try {
            server = mapper.toPhone(text);
            known = mapper.fingerprint(server);
        } catch (ContentLines.DamagedException e) {
            return new DavSyncEngine.Written<>(DavSyncEngine.Written.UNUSABLE);
        } catch (RuntimeException e) {
            // One strange event must never keep all the others from syncing.
            LogStore.append(context, "sync", "An event can't be read: " + e.getClass().getSimpleName());
            return new DavSyncEngine.Written<>(DavSyncEngine.Written.UNUSABLE);
        }
        Rows before = load(file);
        if (before != null && before.touched()) {
            return new DavSyncEngine.Written<>(DavSyncEngine.Written.BUSY);
        }
        // Reminders the user set where nothing can be sent stay. A calendar that is shared without
        // reminders would otherwise lose them with every change.
        Set<String> mine = before == null ? Collections.<String>emptySet() : ownReminders(before, server);
        EventMapper.Unit wanted = mine.isEmpty() ? server : mapper.combine(server, before.unit, mine);
        Marks marks = new Marks();
        for (String column : new String[]{TAG, SYNCED, KNOWN, NOTE}) {
            marks.every.putNull(column);
        }
        marks.every.put(HOME, place.uri);
        marks.first.put(SYNCED, known.toString());
        marks.first.put(KNOWN, known.toString());
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        out.add(untouched(file));
        add(out, file, wanted, before, marks);
        try {
            if (!carryOut(out)) {
                return refused(file);
            }
        } catch (IllegalArgumentException | android.database.SQLException e) {
            // Android refuses some events outright, for instance over a repeat rule it can't follow.
            LogStore.append(context, "sync", "Android refused an event: " + e.getClass().getSimpleName());
            return new DavSyncEngine.Written<>(DavSyncEngine.Written.UNUSABLE);
        }

        // Read back, because what counts is what Android has made of it. The tag goes in last: without
        // it, the event is fetched again.
        Rows after = load(file);
        if (after == null || after.touched()) {
            return new DavSyncEngine.Written<>(DavSyncEngine.Written.BUSY);
        }
        Fingerprint synced = mapper.fingerprint(after.unit);
        if (!mine.isEmpty()) {
            mine = mapper.named(mine, before.unit, server);
            synced = DavSyncEngine.except(mine, synced, known);
        }
        out.clear();
        out.add(untouched(file));
        out.add(ContentProviderOperation.newUpdate(uri(Events.CONTENT_URI))
                .withSelection(Events.CALENDAR_ID + "=? AND " + FILE + "=?", own(file)).withValue(TAG, tag).build());
        ContentProviderOperation.Builder first = ContentProviderOperation
                .newUpdate(uri(Events.CONTENT_URI, after.head.id)).withValue(SYNCED, synced.toString());
        if (!mine.isEmpty() && !place.readOnly) {
            // They can be sent by now.
            first.withValue(Events.DIRTY, 1);
        }
        out.add(first.build());
        if (!carryOut(out)) {
            return new DavSyncEngine.Written<>(DavSyncEngine.Written.BUSY);
        }

        List<String> problems;
        try {
            problems = mapper.selfCheck(text, mine.isEmpty() ? after.unit : mapper.combine(after.unit, server, mine));
        } catch (RuntimeException e) {
            problems = Collections.singletonList("can't be checked (" + e.getClass().getSimpleName() + ")");
        }
        Collection<String> details = before == null ? null
                : mapper.changes(Fingerprint.read(before.head.known), server);
        return new DavSyncEngine.Written<>(before == null ? DavSyncEngine.Written.NEW
                : details != null && details.isEmpty() ? DavSyncEngine.Written.SAME : DavSyncEngine.Written.CHANGED,
                after.unit, details, problems);
    }

    /** Android didn't carry out a change. Either the user was quicker, or it can't be done at all. */
    private DavSyncEngine.Written<EventMapper.Unit> refused(String file) throws IOException {
        Rows rows = load(file);
        if (rows != null && rows.touched()) {
            return new DavSyncEngine.Written<>(DavSyncEngine.Written.BUSY);
        }
        LogStore.append(context, "sync", "Android refused an event as a whole");
        return new DavSyncEngine.Written<>(DavSyncEngine.Written.UNUSABLE);
    }

    private Set<String> ownReminders(Rows shown, EventMapper.Unit server) {
        Fingerprint synced = Fingerprint.read(shown.head.synced);
        if (!shown.head.synced.startsWith("1;") || synced.part(EventMapper.REMINDERS).isEmpty()) {
            return mapper.own(synced, shown.unit, server);
        }
        // The first version of this app sent nothing, so whatever reminder was changed is the user's
        // own. It had one check value for all rows of an event.
        Map<String, String> reminders = new TreeMap<>();
        for (EventMapper.Row row : shown.unit.rows) {
            TreeSet<String> texts = new TreeSet<>();
            for (EventMapper.Reminder reminder : row.reminders) {
                texts.add(reminder.toString());
            }
            reminders.put(row.occurrence, texts.toString());
        }
        StringBuilder content = new StringBuilder();
        for (Map.Entry<String, String> row : reminders.entrySet()) {
            content.append(row.getKey()).append('\u0003').append(row.getValue()).append('\u0004');
        }
        if (synced.part(EventMapper.REMINDERS).equals(Fingerprint.hash(content.toString()))) {
            return Collections.emptySet();
        }
        synced = mapper.fingerprint(shown.unit);
        for (String detail : synced.copy().groups()) {
            if (mapper.staysHere(detail)) {
                synced.put(detail, "something else");
            }
        }
        return mapper.own(synced, shown.unit, server);
    }

    /** Fails when the user has changed an event since it was last looked at, or when it has a note. */
    private ContentProviderOperation untouched(String file) {
        return ContentProviderOperation.newAssertQuery(uri(Events.CONTENT_URI))
                .withSelection(Events.CALENDAR_ID + "=? AND " + UNIT + " AND (" + DIRTY + " OR " + DELETED + " OR "
                        + NOTE + " IS NOT NULL OR " + FILE + " IS NULL)", own(file, file))
                .withExpectedCount(0).build();
    }

    /**
     * Adds everything it takes to bring an event to a new state.
     *
     * @param before null when it isn't there yet
     */
    private void add(List<ContentProviderOperation> out, String file, EventMapper.Unit wanted, Rows before,
                     Marks marks) {
        Uri events = uri(Events.CONTENT_URI);
        List<EventMapper.Row> rows = new ArrayList<>(wanted.rows);
        EventMapper.Row series = wanted.row("");
        if (series != null) {
            rows.remove(series);
            rows.add(0, series);
        }
        // Without a series, the first row is the oldest one, and new ones come after that.
        EventMapper.Row first = rows.get(0);
        long oldest = Long.MAX_VALUE;
        for (EventMapper.Row row : rows) {
            Long id = before == null ? null : before.ids.get(row.occurrence);
            if (series == null && id != null && id < oldest) {
                oldest = id;
                first = row;
            }
        }
        Set<String> kept = new HashSet<>();
        int seriesIndex = -1;
        for (EventMapper.Row row : rows) {
            kept.add(row.occurrence);
            Long id = before == null ? null : before.ids.get(row.occurrence);
            int index = out.size();
            ContentProviderOperation.Builder builder = id == null ? ContentProviderOperation.newInsert(events)
                    : ContentProviderOperation.newUpdate(uri(Events.CONTENT_URI, id));
            fill(builder, row.values);
            builder.withValue(Events.HAS_ATTENDEE_DATA, 1).withValues(marks.every);
            if (id == null) {
                builder.withValue(Events.CALENDAR_ID, calendarId()).withValues(marks.added);
                name(builder, file, row.occurrence, wanted.detached);
            }
            if (row == first) {
                builder.withValues(marks.first);
            }
            if (row == series) {
                seriesIndex = index;
            } else if (series == null) {
                builder.withValue(Events.ORIGINAL_SYNC_ID, null).withValue(Events.ORIGINAL_ID, null);
            } else {
                builder.withValue(Events.ORIGINAL_SYNC_ID, file);
                if (before != null && before.ids.containsKey("")) {
                    builder.withValue(Events.ORIGINAL_ID, before.ids.get(""));
                } else {
                    builder.withValueBackReference(Events.ORIGINAL_ID, seriesIndex);
                }
            }
            out.add(builder.build());
            EventMapper.Row shown = id == null ? null : before.unit.row(row.occurrence);
            if (shown == null || !shown.reminders.toString().equals(row.reminders.toString())) {
                replace(out, Reminders.CONTENT_URI, Reminders.EVENT_ID, id);
                for (EventMapper.Reminder reminder : row.reminders) {
                    out.add(child(Reminders.CONTENT_URI, Reminders.EVENT_ID, id, index)
                            .withValue(Reminders.MINUTES, reminder.minutes)
                            .withValue(Reminders.METHOD, reminder.method).build());
                }
            }
            if (shown == null || !shown.guests.toString().equals(row.guests.toString())) {
                replace(out, Attendees.CONTENT_URI, Attendees.EVENT_ID, id);
                for (EventMapper.Guest guest : row.guests) {
                    out.add(child(Attendees.CONTENT_URI, Attendees.EVENT_ID, id, index)
                            .withValue(Attendees.ATTENDEE_EMAIL, guest.email)
                            .withValue(Attendees.ATTENDEE_NAME, guest.name)
                            .withValue(Attendees.ATTENDEE_RELATIONSHIP, guest.relationship)
                            .withValue(Attendees.ATTENDEE_TYPE, guest.type)
                            .withValue(Attendees.ATTENDEE_STATUS, guest.status).build());
                }
            }
        }
        if (before != null) {
            List<Long> gone = new ArrayList<>(before.doubles);
            for (Map.Entry<String, Long> row : before.ids.entrySet()) {
                if (!kept.contains(row.getKey())) {
                    gone.add(row.getValue());
                }
            }
            for (Long id : gone) {
                out.add(ContentProviderOperation.newDelete(uri(Events.CONTENT_URI, id)).build());
            }
        }
    }

    private void replace(List<ContentProviderOperation> out, Uri table, String eventColumn, Long id) {
        if (id != null) {
            out.add(ContentProviderOperation.newDelete(uri(table))
                    .withSelection(eventColumn + "=?", new String[]{Long.toString(id)}).build());
        }
    }

    private ContentProviderOperation.Builder child(Uri table, String eventColumn, Long id, int parent) {
        ContentProviderOperation.Builder builder = ContentProviderOperation.newInsert(uri(table));
        return id == null ? builder.withValueBackReference(eventColumn, parent) : builder.withValue(eventColumn, id);
    }

    // ------------------------------------------------------------
    //  On the user's behalf
    // ------------------------------------------------------------

    @Override
    boolean apply(DavSyncEngine.Local<EventMapper.Unit> item, EventMapper.Unit content) throws IOException {
        Rows now = load(item.id);
        if (now == null || now.deleted || !now.head.tag.equals(item.tag)
                || !mapper.fingerprint(now.unit).toString().equals(mapper.fingerprint(item.content).toString())) {
            return false;
        }
        String file = now.head.file;
        Marks marks = new Marks();
        // What was deleted may be wanted again; what is still cancelled says so itself.
        marks.every.put(Events.DELETED, 0);
        marks.added.put(TAG, text(item.tag));
        marks.first.put(Events.DIRTY, 1);
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        out.add(ContentProviderOperation.newAssertQuery(uri(Events.CONTENT_URI))
                .withSelection(Events.CALENDAR_ID + "=? AND " + UNIT + " AND " + DIRTY, own(file, file))
                .withExpectedCount(now.dirty).build());
        out.add(ContentProviderOperation.newAssertQuery(uri(Events.CONTENT_URI))
                .withSelection(Events._ID + "=? AND NOT " + DELETED + " AND ifnull(" + TAG + ",'')=?",
                        new String[]{Long.toString(item.id), item.tag}).withExpectedCount(1).build());
        add(out, file, content, now, marks);
        return carryOut(out);
    }

    @Override
    void insert(String file, EventMapper.Unit content) throws IOException {
        List<EventMapper.Unit> events = new ArrayList<>();
        if (!content.detached) {
            events.add(content);
        } else {
            // Single occurrences of something this calendar doesn't have become events of their own.
            for (EventMapper.Row row : content.rows) {
                if (!row.cancelled()) {
                    EventMapper.Row copy = new EventMapper.Row("");
                    copy.values.putAll(row.values);
                    copy.values.put(Events.ORIGINAL_INSTANCE_TIME, null);
                    copy.values.put(Events.ORIGINAL_ALL_DAY, null);
                    copy.reminders.addAll(row.reminders);
                    copy.guests.addAll(row.guests);
                    EventMapper.Unit single = new EventMapper.Unit();
                    single.rows.add(copy);
                    events.add(single);
                }
            }
        }
        Marks marks = new Marks();
        marks.every.putNull(Events.UID_2445);
        DavNote note = new DavNote();
        note.fresh = true;
        marks.first.put(NOTE, note.toString());
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        out.add(ContentProviderOperation.newAssertQuery(uri(Events.CONTENT_URI))
                .withSelection(Events.CALENDAR_ID + "=? AND " + FILE + "=?", own(file)).withExpectedCount(0).build());
        for (int i = 0; i < events.size(); i++) {
            add(out, i == 0 ? file : DavSyncEngine.uidOf(file) + "-" + i + ".ics", events.get(i), null, marks);
        }
        carryOut(out);
    }
}
