package com.jpitsg.sysman;

import android.accounts.Account;
import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.OperationApplicationException;
import android.database.Cursor;
import android.net.Uri;
import android.os.DeadObjectException;
import android.os.RemoteException;
import android.provider.CalendarContract;
import android.provider.CalendarContract.Attendees;
import android.provider.CalendarContract.Calendars;
import android.provider.CalendarContract.Events;
import android.provider.CalendarContract.Reminders;

import java.io.IOException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One calendar in Android's calendar storage, written as its sync adapter.
 *
 * <p>What is known about an event stands in its own rows: the file it comes from, the version tag
 * and a {@link Fingerprint} of what was written. Every changed occurrence has its own sync ID from
 * the start, because Android forgets about deleted ones without.
 */
final class DavCalendarStore implements DavSyncEngine.Store {
    private static final String TAG = Events.SYNC_DATA1;
    /** The file an event comes from, in all of its rows. */
    private static final String FILE = Events.SYNC_DATA2;
    private static final String FINGERPRINT = Events.SYNC_DATA3;
    private static final String STATE = Calendars.CAL_SYNC1;

    private final Context context;
    private final ContentResolver resolver;
    private final Account account;
    private final DavAccounts.Place place;
    private final EventMapper mapper;
    private final String owner;
    private long calendarId;
    /** Received changes waiting to be listed in History together. */
    private final List<DavHistoryStore.Entry> received = new ArrayList<>();

    DavCalendarStore(Context context, Account account, DavAccounts.Place place, String owner) {
        this.context = context.getApplicationContext();
        this.resolver = context.getContentResolver();
        this.account = account;
        this.place = place;
        this.owner = owner.isEmpty() ? account.name : owner;
        this.mapper = new EventMapper(ZoneId.systemDefault(), this.owner);
    }

    static Uri asSyncAdapter(Uri uri, Account account) {
        return uri.buildUpon().appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
                .appendQueryParameter(Calendars.ACCOUNT_NAME, account.name)
                .appendQueryParameter(Calendars.ACCOUNT_TYPE, account.type).build();
    }

    private Uri uri(Uri uri) {
        return asSyncAdapter(uri, account);
    }

    // ------------------------------------------------------------
    //  The calendar itself
    // ------------------------------------------------------------

    /** Finds the calendar or creates it, and brings its name and colour up to date. */
    void open() throws IOException {
        ContentValues values = new ContentValues();
        values.put(Calendars.CALENDAR_DISPLAY_NAME, place.name);
        values.put(Calendars.CALENDAR_COLOR, place.color == 0 ? 0xff3f7cf4 : place.color);
        // This version only receives, so no calendar offers editing.
        values.put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_READ);
        values.put(Calendars.OWNER_ACCOUNT, owner);
        calendarId = find(resolver, account, place.uri);
        if (calendarId < 0) {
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
        } else {
            resolver.update(uri(ContentUris.withAppendedId(Calendars.CONTENT_URI, calendarId)), values, null, null);
        }
    }

    static long find(ContentResolver resolver, Account account, String placeUri) {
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

    /** How many events a calendar holds on the phone, series counted once, and what is remembered about it. */
    static int count(ContentResolver resolver, Account account, String placeUri) {
        long id = find(resolver, account, placeUri);
        if (id < 0) {
            return 0;
        }
        try (Cursor cursor = resolver.query(asSyncAdapter(Events.CONTENT_URI, account), new String[]{Events._ID},
                Events.CALENDAR_ID + "=? AND " + Events.DELETED + "=0 AND " + Events.ORIGINAL_SYNC_ID + " IS NULL",
                new String[]{Long.toString(id)}, null)) {
            return cursor == null ? 0 : cursor.getCount();
        }
    }

    static DavSyncEngine.State readState(ContentResolver resolver, Account account, String placeUri) {
        try (Cursor cursor = resolver.query(asSyncAdapter(Calendars.CONTENT_URI, account), new String[]{STATE},
                Calendars.ACCOUNT_NAME + "=? AND " + Calendars.ACCOUNT_TYPE + "=? AND " + Calendars._SYNC_ID + "=?",
                new String[]{account.name, account.type, placeUri}, null)) {
            return DavSyncEngine.State.read(cursor != null && cursor.moveToFirst() ? cursor.getString(0) : "");
        }
    }

    /** The title of an event by its file, for naming it in a list. */
    static String title(ContentResolver resolver, Account account, String placeUri, String file) {
        try (Cursor cursor = resolver.query(asSyncAdapter(Events.CONTENT_URI, account), new String[]{Events.TITLE},
                Events.CALENDAR_ID + "=? AND " + FILE + "=?",
                new String[]{Long.toString(find(resolver, account, placeUri)), file}, Events._ID)) {
            return cursor != null && cursor.moveToFirst() ? shownTitle(cursor.getString(0)) : "";
        }
    }

    @Override
    public DavSyncEngine.State state() {
        return readState(resolver, account, place.uri);
    }

    @Override
    public void saveState(DavSyncEngine.State state) throws IOException {
        DavHistoryStore.append(context, received);
        received.clear();
        ContentValues values = new ContentValues();
        values.put(STATE, state.write());
        resolver.update(uri(ContentUris.withAppendedId(Calendars.CONTENT_URI, calendarId)), values, null, null);
    }

    // ------------------------------------------------------------
    //  Events
    // ------------------------------------------------------------

    /** The rows of one event as they are on the phone. */
    private static final class Local {
        final EventMapper.Unit unit = new EventMapper.Unit();
        /** Row IDs by occurrence. */
        final Map<String, Long> ids = new LinkedHashMap<>();
        String fingerprint = "";
        boolean touched;
        boolean deleted;
        /** Android drops the reminders of a row as soon as it is marked as deleted. */
        boolean remindersLost;
        /** Whether the user changed, cancelled or deleted a single occurrence here. */
        boolean occurrences;
    }

    @Override
    public Map<String, String> tags() {
        Map<String, String> out = new LinkedHashMap<>();
        try (Cursor cursor = resolver.query(uri(Events.CONTENT_URI), new String[]{FILE, TAG},
                Events.CALENDAR_ID + "=? AND " + FILE + " IS NOT NULL", own(), Events._ID)) {
            while (cursor != null && cursor.moveToNext()) {
                String file = cursor.getString(0);
                String tag = cursor.isNull(1) ? "" : cursor.getString(1);
                String other = out.get(file);
                // An event is only up to date when all of its rows are.
                out.put(file, other == null || other.equals(tag) ? tag : "");
            }
        }
        return out;
    }

    private String[] own(String... more) {
        String[] out = new String[more.length + 1];
        out[0] = Long.toString(calendarId);
        System.arraycopy(more, 0, out, 1, more.length);
        return out;
    }

    /** Reads all rows of an event with their reminders and guests. */
    private Local read(String selection, String... arguments) {
        Local local = new Local();
        List<String> columns = new ArrayList<>(Arrays.asList(Events._ID, Events._SYNC_ID, Events.DIRTY,
                Events.DELETED, FINGERPRINT, FILE));
        int first = columns.size();
        columns.addAll(Arrays.asList(EventMapper.COLUMNS));
        try (Cursor cursor = resolver.query(uri(Events.CONTENT_URI), columns.toArray(new String[0]),
                Events.CALENDAR_ID + "=? AND (" + selection + ")", own(arguments), Events._ID)) {
            while (cursor != null && cursor.moveToNext()) {
                String syncId = cursor.isNull(1) ? "" : cursor.getString(1);
                int hash = syncId.indexOf('#');
                String occurrence = hash < 0 ? syncId.isEmpty() ? "new" + cursor.getLong(0) : "" : syncId.substring(hash + 1);
                EventMapper.Row row = new EventMapper.Row(occurrence);
                for (int i = 0; i < EventMapper.COLUMNS.length; i++) {
                    int index = first + i;
                    row.values.put(EventMapper.COLUMNS[i], cursor.isNull(index) ? null
                            : cursor.getType(index) == Cursor.FIELD_TYPE_INTEGER ? (Object) cursor.getLong(index)
                            : cursor.getString(index));
                }
                local.touched |= cursor.getInt(2) != 0 || cursor.getInt(3) != 0;
                local.deleted |= cursor.getInt(3) != 0 && occurrence.isEmpty();
                local.remindersLost |= cursor.getInt(3) != 0;
                local.occurrences |= syncId.isEmpty() || cursor.getInt(3) != 0 && !occurrence.isEmpty();
                if (local.fingerprint.isEmpty() && !cursor.isNull(4)) {
                    local.fingerprint = cursor.getString(4);
                }
                local.ids.put(occurrence, cursor.getLong(0));
                local.unit.rows.add(row);
            }
        }
        for (EventMapper.Row row : local.unit.rows) {
            readDetails(row, local.ids.get(row.occurrence));
        }
        return local;
    }

    /** In no particular order: Android joins other tables here, so it can't sort by the usual column. */
    private void readDetails(EventMapper.Row row, long id) {
        String[] event = {Long.toString(id)};
        try (Cursor cursor = resolver.query(uri(Reminders.CONTENT_URI),
                new String[]{Reminders.MINUTES, Reminders.METHOD}, Reminders.EVENT_ID + "=?", event, null)) {
            while (cursor != null && cursor.moveToNext()) {
                row.reminders.add(new EventMapper.Reminder(cursor.getInt(0), cursor.getInt(1)));
            }
        }
        try (Cursor cursor = resolver.query(uri(Attendees.CONTENT_URI), new String[]{Attendees.ATTENDEE_EMAIL,
                        Attendees.ATTENDEE_NAME, Attendees.ATTENDEE_RELATIONSHIP, Attendees.ATTENDEE_TYPE,
                        Attendees.ATTENDEE_STATUS}, Attendees.EVENT_ID + "=?", event, null)) {
            while (cursor != null && cursor.moveToNext()) {
                row.guests.add(new EventMapper.Guest(cursor.getString(0), cursor.getString(1), cursor.getInt(2),
                        cursor.getInt(3), cursor.getInt(4)));
            }
        }
    }

    @Override
    public DavSyncEngine.Written write(String file, String tag, String text, boolean announce) throws IOException {
        EventMapper.Unit wanted;
        try {
            wanted = mapper.toPhone(EventMapper.parse(text));
        } catch (ContentLines.DamagedException e) {
            return new DavSyncEngine.Written(DavSyncEngine.Written.UNUSABLE, null);
        } catch (RuntimeException e) {
            // One strange event must never keep all the others from syncing.
            LogStore.append(context, "sync", "An event can't be read: " + e.getClass().getSimpleName());
            return new DavSyncEngine.Written(DavSyncEngine.Written.UNUSABLE, null);
        }
        Local before = read(FILE + "=?", file);
        if (before.touched) {
            return new DavSyncEngine.Written(DavSyncEngine.Written.BUSY, null);
        }
        boolean isNew = before.ids.isEmpty();
        Fingerprint old = Fingerprint.read(before.fingerprint);
        Fingerprint server = EventMapper.fingerprint(wanted);
        // Reminders the user set on this phone stay: the server never learns of them, and a
        // calendar shared without reminders would otherwise lose them with every change.
        boolean ownReminders = !isNew && !old.part(EventMapper.REMINDERS).isEmpty()
                && !old.part(EventMapper.REMINDERS).equals(
                EventMapper.fingerprint(before.unit).part(EventMapper.REMINDERS));
        Map<String, List<EventMapper.Reminder>> reminders = new LinkedHashMap<>();
        for (EventMapper.Row row : wanted.rows) {
            EventMapper.Row shown = before.unit.row(row.occurrence);
            reminders.put(row.occurrence, ownReminders && shown != null ? shown.reminders : row.reminders);
        }
        try {
            resolver.applyBatch(CalendarContract.AUTHORITY, operations(file, wanted, before, reminders));
        } catch (OperationApplicationException e) {
            // The check at the start of the batch failed: the event was edited a moment ago.
            return new DavSyncEngine.Written(DavSyncEngine.Written.BUSY, null);
        } catch (DeadObjectException e) {
            throw new IOException("Android's calendar storage stopped", e);
        } catch (RemoteException | IllegalArgumentException | android.database.SQLException e) {
            // Android refuses some events outright, for instance over a repeat rule it can't follow.
            LogStore.append(context, "sync", "Android refused an event: " + e.getClass().getSimpleName());
            return new DavSyncEngine.Written(DavSyncEngine.Written.UNUSABLE, null);
        }

        Local after = read(FILE + "=?", file);
        Fingerprint now = EventMapper.fingerprint(after.unit);
        now.copy(EventMapper.REMINDERS, server);
        ContentValues values = new ContentValues();
        values.put(TAG, tag);
        values.put(FINGERPRINT, now.toString());
        // The tag goes in last, and only where the user hasn't been quicker. Without it, the event
        // counts as unknown and is fetched again.
        resolver.update(uri(Events.CONTENT_URI), values, Events.CALENDAR_ID + "=? AND " + FILE + "=? AND "
                + notTouched(), own(file));

        EventMapper.Unit checked = after.unit;
        if (ownReminders) {
            for (EventMapper.Row row : checked.rows) {
                EventMapper.Row sent = wanted.row(row.occurrence);
                if (sent != null) {
                    row.reminders.clear();
                    row.reminders.addAll(sent.reminders);
                }
            }
        }
        List<String> problems;
        try {
            problems = mapper.selfCheck(text, checked);
        } catch (RuntimeException e) {
            problems = Collections.singletonList("can't be checked (" + e.getClass().getSimpleName() + ")");
        }
        List<String> differences = old.differences(now);
        boolean same = !isNew && differences != null && differences.isEmpty();
        if (announce && !same) {
            received.add(new DavHistoryStore.Entry(place.name, title(after.unit),
                    isNew ? "New on the server" : "Changed on the server" + DavCopy.changes(differences), ""));
        }
        return new DavSyncEngine.Written(isNew ? DavSyncEngine.Written.NEW : same ? DavSyncEngine.Written.SAME
                : DavSyncEngine.Written.CHANGED, problems);
    }

    /** Not edited since the last sync. After a fresh insert Android leaves the mark empty, not 0. */
    private static String notTouched() {
        return "ifnull(" + Events.DIRTY + ",0)=0 AND ifnull(" + Events.DELETED + ",0)=0";
    }

    /** Everything needed to bring an event to its new state, carried out as a whole or not at all. */
    private ArrayList<ContentProviderOperation> operations(String file, EventMapper.Unit wanted, Local before,
                                                           Map<String, List<EventMapper.Reminder>> reminders) {
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        Uri events = uri(Events.CONTENT_URI);
        out.add(ContentProviderOperation.newAssertQuery(events).withSelection(Events.CALENDAR_ID + "=? AND "
                + FILE + "=? AND NOT (" + notTouched() + ")", own(file)).withExpectedCount(0).build());
        Set<String> kept = new HashSet<>();
        int mainIndex = -1;
        Long mainId = before.ids.get("");
        for (EventMapper.Row row : wanted.rows) {
            kept.add(row.occurrence);
            Long id = before.ids.get(row.occurrence);
            int index = out.size();
            ContentProviderOperation.Builder builder = id == null ? ContentProviderOperation.newInsert(events)
                    : ContentProviderOperation.newUpdate(uri(ContentUris.withAppendedId(Events.CONTENT_URI, id)));
            for (Map.Entry<String, Object> value : row.values.entrySet()) {
                builder.withValue(value.getKey(), value.getValue());
            }
            builder.withValue(FILE, file).withValue(TAG, null).withValue(FINGERPRINT, null)
                    .withValue(Events.HAS_ATTENDEE_DATA, 1);
            if (id == null) {
                builder.withValue(Events.CALENDAR_ID, calendarId)
                        .withValue(Events._SYNC_ID, row.occurrence.isEmpty() ? file : file + "#" + row.occurrence);
            }
            if (row.occurrence.isEmpty()) {
                mainIndex = index;
            } else if (!wanted.detached) {
                builder.withValue(Events.ORIGINAL_SYNC_ID, file);
                if (mainId != null) {
                    builder.withValue(Events.ORIGINAL_ID, mainId);
                } else {
                    builder.withValueBackReference(Events.ORIGINAL_ID, mainIndex);
                }
            }
            out.add(builder.build());
            EventMapper.Row shown = before.unit.row(row.occurrence);
            List<EventMapper.Reminder> alerts = reminders.get(row.occurrence);
            if (shown == null || !shown.reminders.toString().equals(alerts.toString())) {
                replace(out, Reminders.CONTENT_URI, Reminders.EVENT_ID, id);
                for (EventMapper.Reminder reminder : alerts) {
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
        for (Map.Entry<String, Long> row : before.ids.entrySet()) {
            if (!kept.contains(row.getKey())) {
                out.add(ContentProviderOperation.newDelete(
                        uri(ContentUris.withAppendedId(Events.CONTENT_URI, row.getValue()))).build());
            }
        }
        return out;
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

    @Override
    public boolean remove(String file) throws IOException {
        Local local = read(FILE + "=?", file);
        if (local.touched) {
            return false;
        }
        DavHistoryStore.append(context, Collections.singletonList(new DavHistoryStore.Entry(place.name,
                title(local.unit), "Deleted on the server", DavCopy.of(file, local.unit))));
        resolver.delete(uri(Events.CONTENT_URI), Events.CALENDAR_ID + "=? AND " + FILE + "=? AND " + notTouched(),
                own(file));
        return true;
    }

    // ------------------------------------------------------------
    //  Changes made on the phone
    // ------------------------------------------------------------

    @Override
    public int undoLocalChanges() throws IOException {
        Set<String> files = new HashSet<>();
        List<Long> created = new ArrayList<>();
        try (Cursor cursor = resolver.query(uri(Events.CONTENT_URI),
                new String[]{Events._ID, FILE, Events.ORIGINAL_SYNC_ID, Events._SYNC_ID}, Events.CALENDAR_ID
                        + "=? AND (NOT (" + notTouched() + ") OR " + Events._SYNC_ID + " IS NULL)", own(), null)) {
            while (cursor != null && cursor.moveToNext()) {
                String file = !cursor.isNull(1) ? cursor.getString(1) : cursor.getString(2);
                if (file != null) {
                    files.add(file);
                } else {
                    created.add(cursor.getLong(0));
                }
            }
        }
        int undone = 0;
        for (String file : files) {
            undone += undo(file) ? 1 : 0;
        }
        for (Long id : created) {
            Local local = read(Events._ID + "=?", Long.toString(id));
            if (!local.unit.rows.isEmpty()) {
                keep(local.unit, "Made on this phone. Not sent, because this version only receives", "");
                resolver.delete(uri(ContentUris.withAppendedId(Events.CONTENT_URI, id)), null, null);
                undone++;
            }
        }
        return undone;
    }

    /** Returns whether anything but reminders had been changed. */
    private boolean undo(String file) throws IOException {
        Local local = read(FILE + "=? OR " + Events.ORIGINAL_SYNC_ID + "=?", file, file);
        if (local.unit.rows.isEmpty()) {
            return false;
        }
        Fingerprint synced = Fingerprint.read(local.fingerprint);
        List<String> differences = synced.differences(EventMapper.fingerprint(local.unit));
        boolean onlyReminders = !local.deleted && !local.occurrences && differences != null
                && (differences.isEmpty() || differences.equals(Collections.singletonList(EventMapper.REMINDERS)));
        ContentValues values = new ContentValues();
        values.put(Events.DIRTY, 0);
        String rows = Events.CALENDAR_ID + "=? AND " + FILE + "=?";
        if (onlyReminders) {
            // Reminders belong to this phone as long as nothing is sent.
            resolver.update(uri(Events.CONTENT_URI), values, rows, own(file));
            return false;
        }
        keep(local.unit, (local.deleted ? "Deleted on this phone"
                : "Changed on this phone" + DavCopy.changes(differences))
                + ". Not sent, because this version only receives. The server's version is back", file);
        resolver.delete(uri(Events.CONTENT_URI), Events.CALENDAR_ID + "=? AND " + Events.ORIGINAL_SYNC_ID
                + "=? AND " + Events._SYNC_ID + " IS NULL", own(file));
        values.put(Events.DELETED, 0);
        values.putNull(TAG);
        if (local.remindersLost) {
            // Or the missing reminders would pass for the user's own choice and stay missing.
            synced.remove(EventMapper.REMINDERS);
            values.put(FINGERPRINT, synced.toString());
        }
        resolver.update(uri(Events.CONTENT_URI), values, rows, own(file));
        return true;
    }

    private void keep(EventMapper.Unit unit, String detail, String file) throws IOException {
        DavHistoryStore.append(context, Collections.singletonList(new DavHistoryStore.Entry(place.name, title(unit),
                detail, DavCopy.of(file, unit))));
    }

    private static String title(EventMapper.Unit unit) {
        return unit.rows.isEmpty() ? "" : shownTitle(unit.rows.get(0).string(Events.TITLE));
    }

    private static String shownTitle(String title) {
        return title == null || title.trim().isEmpty() ? "(No title)" : title.trim();
    }
}
