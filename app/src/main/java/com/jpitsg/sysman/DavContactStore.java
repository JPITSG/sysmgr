package com.jpitsg.sysman;

import android.accounts.Account;
import android.content.ContentProviderClient;
import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.OperationApplicationException;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.DeadObjectException;
import android.os.RemoteException;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.GroupMembership;
import android.provider.ContactsContract.CommonDataKinds.Photo;
import android.provider.ContactsContract.CommonDataKinds.StructuredName;
import android.provider.ContactsContract.Data;
import android.provider.ContactsContract.Groups;
import android.provider.ContactsContract.RawContacts;
import android.provider.ContactsContract.RawContactsEntity;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One address book in Android's contacts storage, written as its sync adapter. Works like
 * {@link DavCalendarStore}: file name, version tag and fingerprint stand in the contact's own row.
 */
final class DavContactStore implements DavSyncEngine.Store {
    private static final String FILE = RawContacts.SOURCE_ID;
    private static final String TAG = RawContacts.SYNC1;
    private static final String FINGERPRINT = RawContacts.SYNC2;
    /** Tells whether the server's picture is the one that was stored; Android keeps its own version of it. */
    private static final String PHOTO = RawContacts.SYNC3;
    private static final String NOT_TOUCHED = RawContacts.DIRTY + "=0 AND " + RawContacts.DELETED + "=0";
    /** Android shows pictures no larger than this, and a single write can't hold a much larger one. */
    private static final int MAX_PHOTO_EDGE = 720;
    private static final int MAX_PHOTO_BYTES = 250 * 1024;

    private final Context context;
    private final ContentResolver resolver;
    private final Account account;
    private final DavAccounts.Place place;
    private final List<DavHistoryStore.Entry> received = new ArrayList<>();

    DavContactStore(Context context, Account account, DavAccounts.Place place) {
        this.context = context.getApplicationContext();
        this.resolver = context.getContentResolver();
        this.account = account;
        this.place = place;
    }

    private static Uri asSyncAdapter(Uri uri, Account account) {
        return uri.buildUpon().appendQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER, "true")
                .appendQueryParameter(RawContacts.ACCOUNT_NAME, account.name)
                .appendQueryParameter(RawContacts.ACCOUNT_TYPE, account.type).build();
    }

    private Uri uri(Uri uri) {
        return asSyncAdapter(uri, account);
    }

    /** Makes contacts without a label visible; Android hides them in new accounts. */
    void open() {
        ContentValues values = new ContentValues();
        values.put(ContactsContract.Settings.ACCOUNT_NAME, account.name);
        values.put(ContactsContract.Settings.ACCOUNT_TYPE, account.type);
        values.put(ContactsContract.Settings.UNGROUPED_VISIBLE, 1);
        values.put(ContactsContract.Settings.SHOULD_SYNC, 1);
        resolver.insert(uri(ContactsContract.Settings.CONTENT_URI), values);
    }

    static int count(ContentResolver resolver, Account account) {
        try (Cursor cursor = resolver.query(asSyncAdapter(RawContacts.CONTENT_URI, account),
                new String[]{RawContacts._ID}, RawContacts.DELETED + "=0", null, null)) {
            return cursor == null ? 0 : cursor.getCount();
        }
    }

    static String title(ContentResolver resolver, Account account, String file) {
        try (Cursor cursor = resolver.query(asSyncAdapter(RawContacts.CONTENT_URI, account),
                new String[]{RawContacts.DISPLAY_NAME_PRIMARY}, FILE + "=?", new String[]{file}, null)) {
            return cursor != null && cursor.moveToFirst() ? shownName(cursor.getString(0)) : "";
        }
    }

    static DavSyncEngine.State readState(ContentResolver resolver, Account account) throws IOException {
        ContentProviderClient client = resolver.acquireContentProviderClient(ContactsContract.AUTHORITY);
        if (client == null) {
            throw new IOException("Android's contacts storage isn't available");
        }
        try {
            byte[] state = ContactsContract.SyncState.get(client, account);
            return DavSyncEngine.State.read(state == null ? "" : new String(state, StandardCharsets.UTF_8));
        } catch (RemoteException e) {
            throw new IOException("Android's contacts storage stopped", e);
        } finally {
            client.close();
        }
    }

    @Override
    public DavSyncEngine.State state() throws IOException {
        return readState(resolver, account);
    }

    @Override
    public void saveState(DavSyncEngine.State state) throws IOException {
        DavHistoryStore.append(context, received);
        received.clear();
        removeEmptyLabels();
        ContentProviderClient client = resolver.acquireContentProviderClient(ContactsContract.AUTHORITY);
        if (client == null) {
            throw new IOException("Android's contacts storage isn't available");
        }
        try {
            ContactsContract.SyncState.set(client, account, state.write().getBytes(StandardCharsets.UTF_8));
        } catch (RemoteException e) {
            throw new IOException("Android's contacts storage stopped", e);
        } finally {
            client.close();
        }
    }

    @Override
    public Map<String, String> tags() {
        Map<String, String> out = new LinkedHashMap<>();
        try (Cursor cursor = resolver.query(uri(RawContacts.CONTENT_URI), new String[]{FILE, TAG},
                FILE + " IS NOT NULL", null, null)) {
            while (cursor != null && cursor.moveToNext()) {
                out.put(cursor.getString(0), cursor.isNull(1) ? "" : cursor.getString(1));
            }
        }
        return out;
    }

    // ------------------------------------------------------------
    //  Labels, which Android keeps as groups
    // ------------------------------------------------------------

    private Map<Long, String> labelNames() {
        Map<Long, String> out = new HashMap<>();
        try (Cursor cursor = resolver.query(uri(Groups.CONTENT_URI), new String[]{Groups._ID, Groups.TITLE},
                Groups.DELETED + "=0", null, null)) {
            while (cursor != null && cursor.moveToNext()) {
                out.put(cursor.getLong(0), cursor.isNull(1) ? "" : cursor.getString(1));
            }
        }
        return out;
    }

    private long labelId(String name) throws IOException {
        for (Map.Entry<Long, String> label : labelNames().entrySet()) {
            if (label.getValue().equals(name)) {
                return label.getKey();
            }
        }
        ContentValues values = new ContentValues();
        values.put(Groups.ACCOUNT_NAME, account.name);
        values.put(Groups.ACCOUNT_TYPE, account.type);
        values.put(Groups.TITLE, name);
        // The name the server knows, to fall back on when it is changed here.
        values.put(Groups.SOURCE_ID, name);
        values.put(Groups.GROUP_VISIBLE, 1);
        values.put(Groups.GROUP_IS_READ_ONLY, 1);
        Uri created = resolver.insert(uri(Groups.CONTENT_URI), values);
        if (created == null) {
            throw new IOException("Android didn't create a label");
        }
        return ContentUris.parseId(created);
    }

    private void removeEmptyLabels() {
        Set<Long> used = new HashSet<>();
        try (Cursor cursor = resolver.query(uri(Data.CONTENT_URI), new String[]{GroupMembership.GROUP_ROW_ID},
                Data.MIMETYPE + "=?", new String[]{GroupMembership.CONTENT_ITEM_TYPE}, null)) {
            while (cursor != null && cursor.moveToNext()) {
                used.add(cursor.getLong(0));
            }
        }
        for (Long id : labelNames().keySet()) {
            if (!used.contains(id)) {
                resolver.delete(uri(ContentUris.withAppendedId(Groups.CONTENT_URI, id)), null, null);
            }
        }
    }

    // ------------------------------------------------------------
    //  Contacts
    // ------------------------------------------------------------

    private static final class Local {
        long id = -1;
        boolean touched;
        boolean deleted;
        String fingerprint = "";
        String photoHash = "";
        final ContactMapper.Contact contact = new ContactMapper.Contact();
        /** The data row behind each entry of {@link ContactMapper.Contact#rows}. */
        final List<Long> rowIds = new ArrayList<>();
        final Map<String, Long> labelRows = new LinkedHashMap<>();
        long photoRow = -1;
    }

    private Local read(String selection, String... arguments) {
        Local local = new Local();
        try (Cursor cursor = resolver.query(uri(RawContacts.CONTENT_URI), new String[]{RawContacts._ID,
                RawContacts.DIRTY, RawContacts.DELETED, FINGERPRINT, PHOTO}, selection, arguments, null)) {
            if (cursor == null || !cursor.moveToFirst()) {
                return local;
            }
            local.id = cursor.getLong(0);
            local.touched = cursor.getInt(1) != 0 || cursor.getInt(2) != 0;
            local.deleted = cursor.getInt(2) != 0;
            local.fingerprint = cursor.isNull(3) ? "" : cursor.getString(3);
            local.photoHash = cursor.isNull(4) ? "" : cursor.getString(4);
        }
        Map<Long, String> labels = labelNames();
        // Not from Data, which leaves out contacts the user has deleted.
        try (Cursor cursor = resolver.query(uri(RawContactsEntity.CONTENT_URI), null, RawContactsEntity._ID + "=?",
                new String[]{Long.toString(local.id)}, RawContactsEntity.DATA_ID)) {
            while (cursor != null && cursor.moveToNext()) {
                long rowId = cursor.getLong(cursor.getColumnIndexOrThrow(RawContactsEntity.DATA_ID));
                String kind = cursor.getString(cursor.getColumnIndexOrThrow(Data.MIMETYPE));
                if (kind == null) {
                    continue;
                }
                if (GroupMembership.CONTENT_ITEM_TYPE.equals(kind)) {
                    String label = labels.get(cursor.getLong(cursor.getColumnIndexOrThrow(GroupMembership.GROUP_ROW_ID)));
                    if (label != null) {
                        local.contact.labels.add(label);
                        local.labelRows.put(label, rowId);
                    }
                } else if (Photo.CONTENT_ITEM_TYPE.equals(kind)) {
                    int thumbnail = cursor.getColumnIndexOrThrow(Photo.PHOTO);
                    int file = cursor.getColumnIndexOrThrow(Photo.PHOTO_FILE_ID);
                    if (!cursor.isNull(thumbnail)) {
                        local.photoRow = rowId;
                        local.contact.photo = cursor.getBlob(thumbnail);
                        local.contact.photoKey = (cursor.isNull(file) ? "" : cursor.getLong(file)) + ":"
                                + Fingerprint.hash(local.contact.photo);
                    }
                } else {
                    String[] columns = ContactMapper.columns(kind);
                    if (columns == null) {
                        continue;
                    }
                    ContactMapper.Row row = new ContactMapper.Row(kind);
                    for (String column : columns) {
                        int index = cursor.getColumnIndexOrThrow(column);
                        row.put(column, cursor.isNull(index) ? null : cursor.getString(index));
                    }
                    numbers(row, columns);
                    local.contact.rows.add(row);
                    local.rowIds.add(rowId);
                }
            }
        }
        return local;
    }

    /** Android's generic columns hold text; types are numbers again here. */
    private static void numbers(ContactMapper.Row row, String[] columns) {
        for (String column : columns) {
            String value = row.string(column);
            boolean type = column.equals(ContactsContract.CommonDataKinds.Phone.TYPE)
                    || column.equals(ContactsContract.CommonDataKinds.Im.PROTOCOL)
                    && row.mimeType.equals(ContactsContract.CommonDataKinds.Im.CONTENT_ITEM_TYPE);
            if (type && !row.mimeType.equals(StructuredName.CONTENT_ITEM_TYPE) && value.matches("-?[0-9]+")) {
                row.put(column, Integer.parseInt(value));
            }
        }
    }

    private static String key(ContactMapper.Row row) {
        StringBuilder out = new StringBuilder(row.mimeType);
        for (String column : ContactMapper.columns(row.mimeType)) {
            out.append('\u0001').append(row.string(column));
        }
        return out.toString();
    }

    @Override
    public DavSyncEngine.Written write(String file, String tag, String text, boolean announce) throws IOException {
        ContactMapper.Contact wanted;
        try {
            ContentLines.Document document = ContactMapper.parse(text);
            if (ContactMapper.isGroup(document)) {
                return new DavSyncEngine.Written(DavSyncEngine.Written.IGNORED, null);
            }
            wanted = ContactMapper.toPhone(document);
        } catch (ContentLines.DamagedException e) {
            return new DavSyncEngine.Written(DavSyncEngine.Written.UNUSABLE, null);
        } catch (RuntimeException e) {
            // One strange contact must never keep all the others from syncing.
            LogStore.append(context, "sync", "A contact can't be read: " + e.getClass().getSimpleName());
            return new DavSyncEngine.Written(DavSyncEngine.Written.UNUSABLE, null);
        }
        Local before = read(FILE + "=?", file);
        if (before.touched) {
            return new DavSyncEngine.Written(DavSyncEngine.Written.BUSY, null);
        }
        boolean isNew = before.id < 0;
        String photoHash = wanted.photo == null ? "" : Fingerprint.hash(wanted.photo);
        boolean samePhoto = photoHash.equals(before.photoHash) && (photoHash.isEmpty() || before.photoRow >= 0);
        byte[] photo = wanted.photo == null || samePhoto ? null : fitted(wanted.photo);
        boolean unreadable = wanted.photo != null && !samePhoto && photo == null;
        try {
            resolver.applyBatch(ContactsContract.AUTHORITY,
                    operations(file, wanted, before, samePhoto, photo, photoHash));
        } catch (OperationApplicationException e) {
            return new DavSyncEngine.Written(DavSyncEngine.Written.BUSY, null);
        } catch (DeadObjectException e) {
            throw new IOException("Android's contacts storage stopped", e);
        } catch (RemoteException | IllegalArgumentException | android.database.SQLException e) {
            LogStore.append(context, "sync", "Android refused a contact: " + e.getClass().getSimpleName());
            return new DavSyncEngine.Written(DavSyncEngine.Written.UNUSABLE, null);
        }

        Local after = read(FILE + "=?", file);
        Fingerprint now = ContactMapper.fingerprint(after.contact);
        ContentValues values = new ContentValues();
        values.put(TAG, tag);
        values.put(FINGERPRINT, now.toString());
        // Last, and only where the user hasn't been quicker; see DavCalendarStore.
        resolver.update(uri(RawContacts.CONTENT_URI), values, FILE + "=? AND " + NOT_TOUCHED, new String[]{file});

        if (unreadable) {
            // A picture Android can't show is left alone on the server, so nothing is lost.
            after.contact.photoKey = "unreadable";
        }
        List<String> problems;
        try {
            problems = ContactMapper.selfCheck(text, after.contact);
        } catch (RuntimeException e) {
            problems = Collections.singletonList("can't be checked (" + e.getClass().getSimpleName() + ")");
        }
        List<String> differences = Fingerprint.read(before.fingerprint).differences(now);
        boolean same = !isNew && differences != null && differences.isEmpty();
        if (announce && !same) {
            received.add(new DavHistoryStore.Entry(place.name, name(after.contact),
                    isNew ? "New on the server" : "Changed on the server" + DavCopy.changes(differences), ""));
        }
        return new DavSyncEngine.Written(isNew ? DavSyncEngine.Written.NEW : same ? DavSyncEngine.Written.SAME
                : DavSyncEngine.Written.CHANGED, problems);
    }

    private ArrayList<ContentProviderOperation> operations(String file, ContactMapper.Contact wanted, Local before,
                                                           boolean samePhoto, byte[] photo, String photoHash)
            throws IOException {
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        Uri contacts = uri(RawContacts.CONTENT_URI);
        Uri data = uri(Data.CONTENT_URI);
        boolean isNew = before.id < 0;
        ContentProviderOperation.Builder contact;
        if (isNew) {
            contact = ContentProviderOperation.newInsert(contacts)
                    .withValue(RawContacts.ACCOUNT_NAME, account.name)
                    .withValue(RawContacts.ACCOUNT_TYPE, account.type)
                    .withValue(FILE, file);
        } else {
            out.add(ContentProviderOperation.newAssertQuery(contacts)
                    .withSelection(FILE + "=? AND NOT (" + NOT_TOUCHED + ")", new String[]{file})
                    .withExpectedCount(0).build());
            contact = ContentProviderOperation.newUpdate(contacts)
                    .withSelection(RawContacts._ID + "=?", new String[]{Long.toString(before.id)});
        }
        int index = out.size();
        // This version only receives, so contacts are marked as not editable.
        out.add(contact.withValue(RawContacts.RAW_CONTACT_IS_READ_ONLY, 1).withValue(TAG, null)
                .withValue(FINGERPRINT, null).withValue(PHOTO, photoHash).build());

        // Rows that are already right stay, and with them what Android attached to them.
        List<ContactMapper.Row> missing = new ArrayList<>(wanted.rows);
        for (int i = 0; i < before.contact.rows.size(); i++) {
            int at = -1;
            for (int k = 0; k < missing.size() && at < 0; k++) {
                at = key(missing.get(k)).equals(key(before.contact.rows.get(i))) ? k : -1;
            }
            if (at >= 0) {
                missing.remove(at);
            } else {
                out.add(delete(before.rowIds.get(i)));
            }
        }
        for (ContactMapper.Row row : missing) {
            ContentProviderOperation.Builder insert = child(data, before.id, index, row.mimeType);
            for (Map.Entry<String, Object> value : row.values.entrySet()) {
                insert.withValue(value.getKey(), value.getValue());
            }
            out.add(insert.build());
        }
        for (Map.Entry<String, Long> label : before.labelRows.entrySet()) {
            if (!wanted.labels.contains(label.getKey())) {
                out.add(delete(label.getValue()));
            }
        }
        for (String label : wanted.labels) {
            if (!before.labelRows.containsKey(label)) {
                out.add(child(data, before.id, index, GroupMembership.CONTENT_ITEM_TYPE)
                        .withValue(GroupMembership.GROUP_ROW_ID, labelId(label)).build());
            }
        }
        if (!samePhoto) {
            if (before.photoRow >= 0) {
                out.add(delete(before.photoRow));
            }
            if (photo != null) {
                out.add(child(data, before.id, index, Photo.CONTENT_ITEM_TYPE).withValue(Photo.PHOTO, photo).build());
            }
        }
        return out;
    }

    private ContentProviderOperation delete(long rowId) {
        return ContentProviderOperation.newDelete(uri(ContentUris.withAppendedId(Data.CONTENT_URI, rowId))).build();
    }

    private static ContentProviderOperation.Builder child(Uri data, long contactId, int index, String kind) {
        ContentProviderOperation.Builder builder = ContentProviderOperation.newInsert(data)
                .withValue(Data.MIMETYPE, kind);
        return contactId < 0 ? builder.withValueBackReference(Data.RAW_CONTACT_ID, index)
                : builder.withValue(Data.RAW_CONTACT_ID, contactId);
    }

    /** The picture no larger than Android shows it, or null when it isn't one Android can read. */
    private static byte[] fitted(byte[] photo) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(photo, 0, photo.length, options);
        int edge = Math.max(options.outWidth, options.outHeight);
        if (edge <= 0) {
            return null;
        }
        if (edge <= MAX_PHOTO_EDGE && photo.length <= MAX_PHOTO_BYTES) {
            return photo;
        }
        options.inJustDecodeBounds = false;
        options.inSampleSize = Integer.highestOneBit(Math.max(1, edge / MAX_PHOTO_EDGE));
        Bitmap bitmap = null;
        try {
            bitmap = BitmapFactory.decodeByteArray(photo, 0, photo.length, options);
            if (bitmap == null) {
                return null;
            }
            float scale = Math.min(1f, MAX_PHOTO_EDGE / (float) Math.max(bitmap.getWidth(), bitmap.getHeight()));
            Bitmap small = Bitmap.createScaledBitmap(bitmap, Math.max(1, Math.round(bitmap.getWidth() * scale)),
                    Math.max(1, Math.round(bitmap.getHeight() * scale)), true);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (int quality = 90; quality >= 50; quality -= 20) {
                out.reset();
                small.compress(Bitmap.CompressFormat.JPEG, quality, out);
                if (out.size() <= MAX_PHOTO_BYTES) {
                    break;
                }
            }
            if (small != bitmap) {
                small.recycle();
            }
            return out.toByteArray();
        } catch (OutOfMemoryError e) {
            return null;
        } finally {
            if (bitmap != null) {
                bitmap.recycle();
            }
        }
    }

    @Override
    public boolean remove(String file) throws IOException {
        Local local = read(FILE + "=?", file);
        if (local.touched) {
            return false;
        }
        keep(local, "Deleted on the server", file);
        resolver.delete(uri(RawContacts.CONTENT_URI), FILE + "=? AND " + NOT_TOUCHED, new String[]{file});
        return true;
    }

    // ------------------------------------------------------------
    //  Changes made on the phone
    // ------------------------------------------------------------

    @Override
    public int undoLocalChanges() throws IOException {
        undoLabels();
        List<Long> ids = new ArrayList<>();
        List<String> files = new ArrayList<>();
        try (Cursor cursor = resolver.query(uri(RawContacts.CONTENT_URI), new String[]{RawContacts._ID, FILE},
                "NOT (" + NOT_TOUCHED + ") OR " + FILE + " IS NULL", null, null)) {
            while (cursor != null && cursor.moveToNext()) {
                ids.add(cursor.getLong(0));
                files.add(cursor.isNull(1) ? "" : cursor.getString(1));
            }
        }
        int undone = 0;
        for (int i = 0; i < ids.size(); i++) {
            undone += undo(ids.get(i), files.get(i)) ? 1 : 0;
        }
        return undone;
    }

    private boolean undo(long id, String file) throws IOException {
        Local local = read(RawContacts._ID + "=?", Long.toString(id));
        Uri row = uri(ContentUris.withAppendedId(RawContacts.CONTENT_URI, id));
        if (file.isEmpty()) {
            if (!local.deleted) {
                keep(local, "Made on this phone. Not sent, because this version only receives", "");
            }
            resolver.delete(row, null, null);
            return !local.deleted;
        }
        List<String> differences = Fingerprint.read(local.fingerprint)
                .differences(ContactMapper.fingerprint(local.contact));
        boolean same = !local.deleted && differences != null && differences.isEmpty();
        ContentValues values = new ContentValues();
        values.put(RawContacts.DIRTY, 0);
        if (!same) {
            keep(local, (local.deleted ? "Deleted on this phone"
                    : "Changed on this phone" + DavCopy.changes(differences))
                    + ". Not sent, because this version only receives. The server's version is back", file);
            values.put(RawContacts.DELETED, 0);
            values.putNull(TAG);
        }
        resolver.update(row, values, null, null);
        return !same;
    }

    /** Renamed or deleted labels don't mark the contacts that carry them, so they are looked at by themselves. */
    private void undoLabels() {
        boolean lost = false;
        try (Cursor cursor = resolver.query(uri(Groups.CONTENT_URI), new String[]{Groups._ID, Groups.SOURCE_ID,
                Groups.DELETED}, Groups.DIRTY + "!=0 OR " + Groups.DELETED + "!=0 OR " + Groups.SOURCE_ID + " IS NULL",
                null, null)) {
            while (cursor != null && cursor.moveToNext()) {
                Uri row = uri(ContentUris.withAppendedId(Groups.CONTENT_URI, cursor.getLong(0)));
                if (cursor.isNull(1) || cursor.getInt(2) != 0) {
                    resolver.delete(row, null, null);
                    lost = true;
                } else {
                    ContentValues values = new ContentValues();
                    values.put(Groups.TITLE, cursor.getString(1));
                    values.put(Groups.DIRTY, 0);
                    resolver.update(row, values, null, null);
                }
            }
        }
        if (lost) {
            // Android took the label off its contacts without a trace, so all of them are fetched again.
            ContentValues values = new ContentValues();
            values.putNull(TAG);
            resolver.update(uri(RawContacts.CONTENT_URI), values, NOT_TOUCHED, null);
        }
    }

    private void keep(Local local, String detail, String file) throws IOException {
        DavHistoryStore.append(context, Collections.singletonList(new DavHistoryStore.Entry(place.name,
                name(local.contact), detail, DavCopy.of(file, local.contact))));
    }

    private static String name(ContactMapper.Contact contact) {
        ContactMapper.Row name = contact.name();
        return shownName(name == null ? "" : name.string(StructuredName.DISPLAY_NAME));
    }

    private static String shownName(String name) {
        return name == null || name.trim().isEmpty() ? "(No name)" : name.trim();
    }
}
