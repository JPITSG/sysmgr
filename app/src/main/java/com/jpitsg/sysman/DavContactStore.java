package com.jpitsg.sysman;

import android.accounts.Account;
import android.content.ContentProviderClient;
import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.RemoteException;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.GroupMembership;
import android.provider.ContactsContract.CommonDataKinds.Im;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.ContactsContract.CommonDataKinds.Photo;
import android.provider.ContactsContract.CommonDataKinds.StructuredName;
import android.provider.ContactsContract.Data;
import android.provider.ContactsContract.Groups;
import android.provider.ContactsContract.RawContacts;
import android.provider.ContactsContract.RawContactsEntity;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** One address book in Android's contacts storage, which has an Android account to itself. */
final class DavContactStore extends DavStore<ContactMapper.Contact> {
    private static final String FILE = RawContacts.SOURCE_ID;
    /** The version of the file a contact was made from. Empty for "fetch it again". */
    private static final String TAG = RawContacts.SYNC1;
    /** A {@link Fingerprint} of what the phone had when both sides were last in step. */
    private static final String SYNCED = RawContacts.SYNC2;
    /** The same of what the server had then. */
    private static final String KNOWN = RawContacts.SYNC3;
    private static final String NOTE = RawContacts.SYNC4;
    /** Set for labels that were made on this phone. They stay when nobody has them any more. */
    private static final String MADE_HERE = Groups.SYNC1;

    private static final String DIRTY = "ifnull(" + RawContacts.DIRTY + ",0)!=0";
    private static final String DELETED = "ifnull(" + RawContacts.DELETED + ",0)!=0";
    /**
     * What was changed here and isn't settled. Android doesn't mark every contact an app creates, but
     * those have no file name.
     */
    private static final String WAITING = DIRTY + " OR " + DELETED + " OR " + NOTE + " IS NOT NULL OR " + FILE
            + " IS NULL";
    /** Android shows pictures no larger than this, and a single write can't hold a much larger one. */
    private static final int MAX_PHOTO_EDGE = 720;
    private static final int MAX_PHOTO_BYTES = 250 * 1024;
    /** Android's own limit for changes in one go is 500. */
    private static final int MAX_OPERATIONS = 400;

    private final ContactMapper mapper = new ContactMapper();

    DavContactStore(Context context, Account account, DavAccounts.Place place) {
        super(context, account, place, ContactsContract.AUTHORITY);
    }

    @Override
    DavFormat<ContactMapper.Contact> format() {
        return mapper;
    }

    // ------------------------------------------------------------
    //  The address book itself
    // ------------------------------------------------------------

    @Override
    void open() {
        // Android hides contacts without a label in new accounts.
        ContentValues values = new ContentValues();
        values.put(ContactsContract.Settings.ACCOUNT_NAME, account.name);
        values.put(ContactsContract.Settings.ACCOUNT_TYPE, account.type);
        values.put(ContactsContract.Settings.UNGROUPED_VISIBLE, 1);
        values.put(ContactsContract.Settings.SHOULD_SYNC, 1);
        resolver.insert(uri(ContactsContract.Settings.CONTENT_URI), values);

        // Whether one may change it can be different today.
        String[] wrong = {place.readOnly ? "0" : "1"};
        ContentValues contacts = new ContentValues();
        contacts.put(RawContacts.RAW_CONTACT_IS_READ_ONLY, place.readOnly ? 1 : 0);
        resolver.update(uri(RawContacts.CONTENT_URI), contacts, RawContacts.RAW_CONTACT_IS_READ_ONLY + "=?", wrong);
        ContentValues labels = new ContentValues();
        labels.put(Groups.GROUP_IS_READ_ONLY, place.readOnly ? 1 : 0);
        resolver.update(uri(Groups.CONTENT_URI), labels, Groups.GROUP_IS_READ_ONLY + "=?", wrong);
    }

    /** Whether an address book holds anything that hasn't reached the server. */
    static boolean unsent(ContentResolver resolver, Account account) {
        try (Cursor cursor = resolver.query(asSyncAdapter(RawContacts.CONTENT_URI, account),
                new String[]{RawContacts._ID}, WAITING, null, null)) {
            return cursor != null && cursor.getCount() > 0;
        }
    }

    @Override
    int count() throws IOException {
        try (Cursor cursor = contacts(new String[]{RawContacts._ID}, "NOT " + DELETED)) {
            return cursor.getCount();
        }
    }

    @Override
    String title(String file) throws IOException {
        try (Cursor cursor = contacts(new String[]{RawContacts.DISPLAY_NAME_PRIMARY}, FILE + "=?", file)) {
            return cursor.moveToFirst() ? DavCopy.name(text(cursor, 0)) : "";
        }
    }

    private interface WithClient {
        void run(ContentProviderClient client) throws RemoteException;
    }

    private void withClient(WithClient task) throws IOException {
        ContentProviderClient client = resolver.acquireContentProviderClient(ContactsContract.AUTHORITY);
        if (client == null) {
            throw new IOException("Android's storage isn't available");
        }
        try {
            task.run(client);
        } catch (RemoteException e) {
            throw new IOException("Android's storage stopped", e);
        } finally {
            client.close();
        }
    }

    @Override
    public DavSyncEngine.State state() throws IOException {
        final byte[][] out = {null};
        withClient(new WithClient() {
            @Override
            public void run(ContentProviderClient client) throws RemoteException {
                out[0] = ContactsContract.SyncState.get(client, account);
            }
        });
        return DavSyncEngine.State.read(out[0] == null ? "" : new String(out[0], StandardCharsets.UTF_8));
    }

    @Override
    public void saveState(final DavSyncEngine.State state) throws IOException {
        removeEmptyLabels();
        withClient(new WithClient() {
            @Override
            public void run(ContentProviderClient client) throws RemoteException {
                ContactsContract.SyncState.set(client, account, state.write().getBytes(StandardCharsets.UTF_8));
            }
        });
    }

    // ------------------------------------------------------------
    //  Labels, which Android keeps as groups
    // ------------------------------------------------------------

    private Map<Long, String> labelNames(String selection) throws IOException {
        Map<Long, String> out = new HashMap<>();
        try (Cursor cursor = query(Groups.CONTENT_URI, new String[]{Groups._ID, Groups.TITLE},
                Groups.DELETED + "=0" + selection, null, null)) {
            while (cursor.moveToNext()) {
                if (!text(cursor, 1).trim().isEmpty()) {
                    out.put(cursor.getLong(0), text(cursor, 1));
                }
            }
        }
        return out;
    }

    private long labelId(String name) throws IOException {
        for (Map.Entry<Long, String> label : labelNames("").entrySet()) {
            if (label.getValue().equals(name)) {
                return label.getKey();
            }
        }
        ContentValues values = new ContentValues();
        values.put(Groups.ACCOUNT_NAME, account.name);
        values.put(Groups.ACCOUNT_TYPE, account.type);
        values.put(Groups.TITLE, name);
        values.put(Groups.SOURCE_ID, name);
        values.put(Groups.GROUP_VISIBLE, 1);
        values.put(Groups.GROUP_IS_READ_ONLY, place.readOnly ? 1 : 0);
        Uri created = resolver.insert(uri(Groups.CONTENT_URI), values);
        if (created == null) {
            throw new IOException("Android didn't create a label");
        }
        return ContentUris.parseId(created);
    }

    /** The server knows labels only by the contacts that have them, so one nobody has is no more. */
    private void removeEmptyLabels() throws IOException {
        Set<Long> empty = new HashSet<>(labelNames(" AND " + Groups.DIRTY + "=0 AND " + Groups.SOURCE_ID
                + " IS NOT NULL AND " + MADE_HERE + " IS NULL").keySet());
        if (empty.isEmpty()) {
            return;
        }
        String[] kind = {GroupMembership.CONTENT_ITEM_TYPE};
        try (Cursor cursor = query(Data.CONTENT_URI, new String[]{GroupMembership.GROUP_ROW_ID},
                Data.MIMETYPE + "=?", kind, null)) {
            while (cursor.moveToNext()) {
                empty.remove(cursor.getLong(0));
            }
        }
        for (Long id : empty) {
            ArrayList<ContentProviderOperation> out = new ArrayList<>();
            out.add(ContentProviderOperation.newAssertQuery(uri(Data.CONTENT_URI))
                    .withSelection(Data.MIMETYPE + "=? AND " + GroupMembership.GROUP_ROW_ID + "=?",
                            new String[]{kind[0], Long.toString(id)}).withExpectedCount(0).build());
            out.add(ContentProviderOperation.newDelete(uri(Groups.CONTENT_URI, id)).build());
            carryOut(out);
        }
    }

    /**
     * Renaming or deleting a label changes every contact that has it, but Android marks only the label.
     * So the labels of all contacts are compared then, and those that differ are marked themselves.
     */
    private void followLabels() throws IOException {
        Map<Long, String> changed = new LinkedHashMap<>();
        Set<Long> made = new HashSet<>();
        Set<Long> gone = new HashSet<>();
        try (Cursor cursor = query(Groups.CONTENT_URI, new String[]{Groups._ID, Groups.TITLE, Groups.SOURCE_ID,
                Groups.DELETED}, Groups.DIRTY + "!=0 OR " + Groups.DELETED + "!=0 OR " + Groups.SOURCE_ID + " IS NULL",
                null, null)) {
            while (cursor.moveToNext()) {
                changed.put(cursor.getLong(0), text(cursor, 1));
                if (cursor.getInt(3) != 0) {
                    gone.add(cursor.getLong(0));
                } else if (cursor.isNull(2)) {
                    made.add(cursor.getLong(0));
                }
            }
        }
        if (changed.isEmpty()) {
            return;
        }
        Map<Long, String> names = labelNames("");
        Map<Long, ContactMapper.Contact> labels = new HashMap<>();
        try (Cursor cursor = query(Data.CONTENT_URI, new String[]{Data.RAW_CONTACT_ID, GroupMembership.GROUP_ROW_ID},
                Data.MIMETYPE + "=?", new String[]{GroupMembership.CONTENT_ITEM_TYPE}, null)) {
            while (cursor.moveToNext()) {
                String name = names.get(cursor.getLong(1));
                if (name != null) {
                    if (!labels.containsKey(cursor.getLong(0))) {
                        labels.put(cursor.getLong(0), new ContactMapper.Contact());
                    }
                    labels.get(cursor.getLong(0)).labels.add(name);
                }
            }
        }
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        try (Cursor cursor = contacts(new String[]{RawContacts._ID, SYNCED}, "NOT " + DELETED + " AND NOT " + DIRTY
                + " AND " + FILE + " IS NOT NULL")) {
            while (cursor.moveToNext()) {
                Fingerprint synced = Fingerprint.read(text(cursor, 1));
                ContactMapper.Contact contact = labels.get(cursor.getLong(0));
                Set<String> changes = mapper.changes(synced, contact == null ? new ContactMapper.Contact() : contact);
                if (changes != null && changes.contains(ContactMapper.LABELS)) {
                    out.add(ContentProviderOperation.newUpdate(uri(RawContacts.CONTENT_URI, cursor.getLong(0)))
                            .withValue(RawContacts.DIRTY, 1).build());
                }
            }
        }
        for (Map.Entry<Long, String> label : changed.entrySet()) {
            Uri row = uri(Groups.CONTENT_URI, label.getKey());
            ContentProviderOperation.Builder builder = gone.contains(label.getKey())
                    ? ContentProviderOperation.newDelete(row)
                    : ContentProviderOperation.newUpdate(row).withValue(Groups.SOURCE_ID, label.getValue())
                            .withValue(Groups.DIRTY, 0);
            if (made.contains(label.getKey())) {
                builder.withValue(MADE_HERE, "1");
            }
            out.add(builder.build());
        }
        // The contacts come first: if this is cut short, the labels are still marked and it is done again.
        for (int from = 0; from < out.size(); from += MAX_OPERATIONS) {
            carryOut(new ArrayList<>(out.subList(from, Math.min(out.size(), from + MAX_OPERATIONS))));
        }
    }

    // ------------------------------------------------------------
    //  Reading
    // ------------------------------------------------------------

    private Cursor contacts(String[] columns, String selection, String... arguments) throws IOException {
        return query(RawContacts.CONTENT_URI, columns, selection, arguments, RawContacts._ID);
    }

    /** A contact as it is on the phone, with what is remembered about it. */
    private static final class Stored {
        long id;
        /** Android counts every change. */
        int version;
        String file;
        boolean dirty;
        boolean deleted;
        String tag;
        String synced;
        String known;
        String note;
        final ContactMapper.Contact contact = new ContactMapper.Contact();
        /** The data row behind each entry of {@link ContactMapper.Contact#rows}. */
        final List<Long> rowIds = new ArrayList<>();
        /** The label each of these data rows gives to the contact. */
        final Map<Long, String> labelRows = new LinkedHashMap<>();
        final List<Long> photoRows = new ArrayList<>();

        boolean touched() {
            return dirty || deleted || !note.isEmpty() || file.isEmpty();
        }
    }

    /** @param picture whether the picture is wanted in full size */
    private Stored load(boolean picture, String selection, String... arguments) throws IOException {
        Stored out = new Stored();
        try (Cursor cursor = contacts(new String[]{RawContacts._ID, RawContacts.VERSION, FILE, RawContacts.DIRTY,
                RawContacts.DELETED, TAG, SYNCED, KNOWN, NOTE}, selection, arguments)) {
            if (!cursor.moveToFirst()) {
                return null;
            }
            out.id = cursor.getLong(0);
            out.version = cursor.getInt(1);
            out.file = text(cursor, 2);
            out.dirty = cursor.getInt(3) != 0;
            out.deleted = cursor.getInt(4) != 0;
            out.tag = text(cursor, 5);
            out.synced = text(cursor, 6);
            out.known = text(cursor, 7);
            out.note = text(cursor, 8);
        }
        Map<Long, String> labels = labelNames("");
        boolean large = false;
        // Not from Data, which leaves out contacts the user has deleted.
        try (Cursor cursor = query(RawContactsEntity.CONTENT_URI, null, RawContactsEntity._ID + "=?",
                new String[]{Long.toString(out.id)}, RawContactsEntity.DATA_ID)) {
            while (cursor.moveToNext()) {
                long rowId = cursor.getLong(cursor.getColumnIndexOrThrow(RawContactsEntity.DATA_ID));
                String kind = cursor.getString(cursor.getColumnIndexOrThrow(Data.MIMETYPE));
                if (kind == null) {
                    continue;
                }
                if (GroupMembership.CONTENT_ITEM_TYPE.equals(kind)) {
                    String label = labels.get(cursor.getLong(cursor.getColumnIndexOrThrow(GroupMembership.GROUP_ROW_ID)));
                    if (label != null) {
                        out.contact.labels.add(label);
                        out.labelRows.put(rowId, label);
                    }
                } else if (Photo.CONTENT_ITEM_TYPE.equals(kind)) {
                    int thumbnail = cursor.getColumnIndexOrThrow(Photo.PHOTO);
                    out.photoRows.add(rowId);
                    if (!cursor.isNull(thumbnail) && out.contact.photo == null) {
                        out.contact.photo = cursor.getBlob(thumbnail);
                        out.contact.photoKey = Fingerprint.hash(out.contact.photo);
                        large = !cursor.isNull(cursor.getColumnIndexOrThrow(Photo.PHOTO_FILE_ID));
                    }
                } else if (ContactMapper.columns(kind) != null) {
                    ContactMapper.Row row = new ContactMapper.Row(kind);
                    for (String column : ContactMapper.columns(kind)) {
                        int index = cursor.getColumnIndexOrThrow(column);
                        row.put(column, cursor.isNull(index) ? null : cursor.getString(index));
                    }
                    numbers(row);
                    out.contact.rows.add(row);
                    out.rowIds.add(rowId);
                }
            }
        }
        if (large) {
            // Better no picture than a tiny one: it can't be mistaken for the real one then.
            out.contact.photo = picture ? largePhoto(out.id) : null;
        }
        return out;
    }

    /** Android's generic columns hold text; types are numbers again here. */
    private static void numbers(ContactMapper.Row row) {
        for (String column : ContactMapper.columns(row.mimeType)) {
            String value = row.string(column);
            boolean type = column.equals(Phone.TYPE)
                    || column.equals(Im.PROTOCOL) && row.mimeType.equals(Im.CONTENT_ITEM_TYPE);
            if (type && !row.mimeType.equals(StructuredName.CONTENT_ITEM_TYPE) && value.matches("-?[0-9]+")) {
                row.put(column, Integer.parseInt(value));
            }
        }
    }

    /** The picture itself. What stands in the contact is a thumbnail of it. */
    private byte[] largePhoto(long id) {
        Uri photo = Uri.withAppendedPath(ContentUris.withAppendedId(RawContacts.CONTENT_URI, id),
                RawContacts.DisplayPhoto.CONTENT_DIRECTORY);
        try (AssetFileDescriptor file = resolver.openAssetFileDescriptor(photo, "r")) {
            if (file == null) {
                return null;
            }
            try (InputStream in = file.createInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[16 * 1024];
                for (int count = in.read(buffer); count > 0; count = in.read(buffer)) {
                    out.write(buffer, 0, count);
                }
                return out.size() == 0 ? null : out.toByteArray();
            }
        } catch (IOException | RuntimeException e) {
            // Gone, or of a contact that is deleted. Then it simply can't be sent.
            return null;
        }
    }

    private static DavSyncEngine.Local<ContactMapper.Contact> local(Stored stored) {
        return new DavSyncEngine.Local<>(stored.id, stored.file, stored.tag, stored.contact,
                Fingerprint.read(stored.synced), Fingerprint.read(stored.known), DavNote.read(stored.note),
                stored.deleted, stored.touched());
    }

    @Override
    public DavSyncEngine.Local<ContactMapper.Contact> read(String file) throws IOException {
        Stored stored = load(true, FILE + "=?", file);
        return stored == null ? null : local(stored);
    }

    private Stored load(long id, boolean picture) throws IOException {
        return load(picture, RawContacts._ID + "=?", Long.toString(id));
    }

    @Override
    public Map<String, String> tags() throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        try (Cursor cursor = contacts(new String[]{FILE, TAG, SYNCED, NOTE}, FILE + " IS NOT NULL")) {
            while (cursor.moveToNext()) {
                DavNote note = DavNote.read(text(cursor, 3));
                if (note == null || !note.fresh) {
                    out.put(cursor.getString(0), text(cursor, 2).startsWith(ContactMapper.VERSION + ";")
                            ? text(cursor, 1) : "");
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------
    //  What was changed here
    // ------------------------------------------------------------

    @Override
    public List<DavSyncEngine.Waiting> waiting() throws IOException {
        followLabels();
        List<DavSyncEngine.Waiting> out = new ArrayList<>();
        try (Cursor cursor = contacts(new String[]{RawContacts._ID, FILE, RawContacts.DELETED, RawContacts.DIRTY, NOTE},
                WAITING)) {
            while (cursor.moveToNext()) {
                out.add(new DavSyncEngine.Waiting(cursor.getLong(0), text(cursor, 1), cursor.getInt(2) != 0,
                        cursor.getInt(3) != 0, DavNote.read(text(cursor, 4))));
            }
        }
        return out;
    }

    private ContentProviderOperation.Builder update(long id) {
        return ContentProviderOperation.newUpdate(uri(RawContacts.CONTENT_URI, id));
    }

    private void carryOut(ContentProviderOperation.Builder operation) throws IOException {
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        out.add(operation.build());
        carryOut(out);
    }

    @Override
    public DavSyncEngine.Local<ContactMapper.Contact> claim(DavSyncEngine.Waiting item) throws IOException {
        Stored stored = load(item.id, false);
        if (stored == null) {
            return null;
        }
        ContentProviderOperation.Builder builder = update(item.id).withValue(RawContacts.DIRTY, 0);
        if (stored.note.isEmpty()) {
            DavNote note = new DavNote();
            note.fresh = stored.file.isEmpty();
            builder.withValue(NOTE, note.toString());
        }
        if (stored.file.isEmpty()) {
            builder.withValue(FILE, UUID.randomUUID() + ".vcf");
        }
        carryOut(builder);
        // Only now, so that an edit made a moment ago is in it.
        stored = load(item.id, true);
        return stored == null ? null : local(stored);
    }

    @Override
    public void note(DavSyncEngine.Local<ContactMapper.Contact> item, DavNote note) throws IOException {
        carryOut(update(item.id).withValue(NOTE, note.toString()));
    }

    @Override
    public void mark(DavSyncEngine.Local<ContactMapper.Contact> item, Fingerprint synced, Fingerprint known,
                     String tag, DavNote note) throws IOException {
        carryOut(update(item.id).withValue(SYNCED, synced.toString()).withValue(KNOWN, known.toString())
                .withValue(TAG, text(tag)).withValue(NOTE, note == null ? null : note.toString()));
    }

    @Override
    public void restore(DavSyncEngine.Local<ContactMapper.Contact> item) throws IOException {
        carryOut(update(item.id).withValue(RawContacts.DELETED, 0).withValue(RawContacts.DIRTY, 0)
                .withValue(TAG, null).withValue(NOTE, null));
    }

    @Override
    public String renew(DavSyncEngine.Local<ContactMapper.Contact> item) throws IOException {
        String file = UUID.randomUUID() + ".vcf";
        carryOut(update(item.id).withValue(FILE, file).withValue(TAG, null).withValue(NOTE, item.note.toString()));
        return file;
    }

    @Override
    public boolean remove(DavSyncEngine.Local<ContactMapper.Contact> item) throws IOException {
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        out.add(ContentProviderOperation.newAssertQuery(uri(RawContacts.CONTENT_URI))
                .withSelection(RawContacts._ID + "=? AND " + DIRTY, new String[]{Long.toString(item.id)})
                .withExpectedCount(0).build());
        out.add(ContentProviderOperation.newDelete(uri(RawContacts.CONTENT_URI, item.id)).build());
        return carryOut(out);
    }

    // ------------------------------------------------------------
    //  Writing
    // ------------------------------------------------------------

    /** Fails when the user has changed a contact since it was last looked at, or when it has a note. */
    private ContentProviderOperation untouched(String file) {
        return ContentProviderOperation.newAssertQuery(uri(RawContacts.CONTENT_URI))
                .withSelection(FILE + "=? AND (" + DIRTY + " OR " + DELETED + " OR " + NOTE + " IS NOT NULL)",
                        new String[]{file}).withExpectedCount(0).build();
    }

    private boolean isTouched(String file) throws IOException {
        Stored stored = load(false, FILE + "=?", file);
        return stored != null && stored.touched();
    }

    @Override
    public DavSyncEngine.Written<ContactMapper.Contact> write(String file, String tag, String text)
            throws IOException {
        ContactMapper.Contact server;
        Fingerprint known;
        try {
            ContentLines.Document document = ContactMapper.parse(text);
            if (ContactMapper.isGroup(document)) {
                return new DavSyncEngine.Written<>(DavSyncEngine.Written.IGNORED);
            }
            server = ContactMapper.toPhone(document);
            known = mapper.fingerprint(server);
        } catch (ContentLines.DamagedException e) {
            return new DavSyncEngine.Written<>(DavSyncEngine.Written.UNUSABLE);
        } catch (RuntimeException e) {
            // One strange contact must never keep all the others from syncing.
            LogStore.append(context, "sync", "A contact can't be read: " + e.getClass().getSimpleName());
            return new DavSyncEngine.Written<>(DavSyncEngine.Written.UNUSABLE);
        }
        Stored before = load(false, FILE + "=?", file);
        if (before != null && before.touched()) {
            return new DavSyncEngine.Written<>(DavSyncEngine.Written.BUSY);
        }
        // Android keeps its own version of a picture, so it is only written when it has to be.
        boolean samePhoto = before != null && !before.tag.isEmpty()
                && known.part(ContactMapper.PHOTO).equals(Fingerprint.read(before.known).part(ContactMapper.PHOTO))
                && mapper.fingerprint(before.contact).part(ContactMapper.PHOTO)
                .equals(Fingerprint.read(before.synced).part(ContactMapper.PHOTO));
        byte[] photo = server.photo == null || samePhoto ? null : fitted(server.photo);
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        out.add(untouched(file));
        int index = out.size();
        out.add((before == null ? newContact(file) : update(before.id)).withValue(TAG, null)
                .withValue(SYNCED, known.toString()).withValue(KNOWN, known.toString()).build());
        addDetails(out, server, before, index);
        if (!samePhoto) {
            addPhoto(out, photo, before, index);
        }
        try {
            if (!carryOut(out)) {
                if (isTouched(file)) {
                    return new DavSyncEngine.Written<>(DavSyncEngine.Written.BUSY);
                }
                LogStore.append(context, "sync", "Android refused a contact as a whole");
                return new DavSyncEngine.Written<>(DavSyncEngine.Written.UNUSABLE);
            }
        } catch (IllegalArgumentException | android.database.SQLException e) {
            LogStore.append(context, "sync", "Android refused a contact: " + e.getClass().getSimpleName());
            return new DavSyncEngine.Written<>(DavSyncEngine.Written.UNUSABLE);
        }

        // Read back, because what counts is what Android has made of it; see DavCalendarStore.
        Stored after = load(false, FILE + "=?", file);
        if (after == null || after.touched()) {
            return new DavSyncEngine.Written<>(DavSyncEngine.Written.BUSY);
        }
        out.clear();
        out.add(untouched(file));
        out.add(update(after.id).withValue(TAG, tag)
                .withValue(SYNCED, mapper.fingerprint(after.contact).toString()).build());
        if (!carryOut(out)) {
            return new DavSyncEngine.Written<>(DavSyncEngine.Written.BUSY);
        }

        if (server.photo != null && after.contact.photoKey.isEmpty()) {
            // A picture Android can't show is left alone on the server, so nothing is lost.
            after.contact.photoKey = "unreadable";
        }
        List<String> problems;
        try {
            problems = ContactMapper.selfCheck(text, after.contact);
        } catch (RuntimeException e) {
            problems = Collections.singletonList("can't be checked (" + e.getClass().getSimpleName() + ")");
        }
        Collection<String> details = before == null ? null : mapper.changes(Fingerprint.read(before.known), server);
        return new DavSyncEngine.Written<>(before == null ? DavSyncEngine.Written.NEW
                : details != null && details.isEmpty() ? DavSyncEngine.Written.SAME : DavSyncEngine.Written.CHANGED,
                after.contact, details, problems);
    }

    private ContentProviderOperation.Builder newContact(String file) {
        return ContentProviderOperation.newInsert(uri(RawContacts.CONTENT_URI))
                .withValue(RawContacts.ACCOUNT_NAME, account.name)
                .withValue(RawContacts.ACCOUNT_TYPE, account.type)
                .withValue(RawContacts.RAW_CONTACT_IS_READ_ONLY, place.readOnly ? 1 : 0)
                .withValue(FILE, file);
    }

    private static String key(ContactMapper.Row row) {
        return row.mimeType + '\u0002' + ContactMapper.key(row);
    }

    /**
     * Adds everything it takes to give a contact these details, all but the picture.
     *
     * @param before null for a new one, which is created by the operation at {@code index}
     */
    private void addDetails(List<ContentProviderOperation> out, ContactMapper.Contact wanted, Stored before, int index)
            throws IOException {
        // Rows that are already right stay, and with them what Android attached to them.
        List<ContactMapper.Row> missing = new ArrayList<>(wanted.rows);
        for (int i = 0; before != null && i < before.contact.rows.size(); i++) {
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
            ContentProviderOperation.Builder insert = child(before, index, row.mimeType);
            for (Map.Entry<String, Object> value : row.values.entrySet()) {
                insert.withValue(value.getKey(), value.getValue());
            }
            out.add(insert.build());
        }
        Set<String> labels = new HashSet<>();
        for (Map.Entry<Long, String> row : before == null ? Collections.<Long, String>emptyMap().entrySet()
                : before.labelRows.entrySet()) {
            if (wanted.labels.contains(row.getValue())) {
                labels.add(row.getValue());
            } else {
                out.add(delete(row.getKey()));
            }
        }
        for (String label : wanted.labels) {
            if (!labels.contains(label)) {
                out.add(child(before, index, GroupMembership.CONTENT_ITEM_TYPE)
                        .withValue(GroupMembership.GROUP_ROW_ID, labelId(label)).build());
            }
        }
    }

    private void addPhoto(List<ContentProviderOperation> out, byte[] photo, Stored before, int index) {
        for (Long row : before == null ? Collections.<Long>emptyList() : before.photoRows) {
            out.add(delete(row));
        }
        if (photo != null) {
            out.add(child(before, index, Photo.CONTENT_ITEM_TYPE).withValue(Photo.PHOTO, photo).build());
        }
    }

    private ContentProviderOperation delete(long rowId) {
        return ContentProviderOperation.newDelete(uri(Data.CONTENT_URI, rowId)).build();
    }

    private ContentProviderOperation.Builder child(Stored before, int index, String kind) {
        ContentProviderOperation.Builder builder = ContentProviderOperation.newInsert(uri(Data.CONTENT_URI))
                .withValue(Data.MIMETYPE, kind);
        return before == null ? builder.withValueBackReference(Data.RAW_CONTACT_ID, index)
                : builder.withValue(Data.RAW_CONTACT_ID, before.id);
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

    // ------------------------------------------------------------
    //  On the user's behalf
    // ------------------------------------------------------------

    @Override
    boolean apply(DavSyncEngine.Local<ContactMapper.Contact> item, ContactMapper.Contact content)
            throws IOException {
        Stored now = load(item.id, false);
        Fingerprint before = mapper.fingerprint(item.content);
        if (now == null || now.deleted || !now.tag.equals(item.tag)
                || !mapper.fingerprint(now.contact).toString().equals(before.toString())) {
            return false;
        }
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        out.add(ContentProviderOperation.newAssertQuery(uri(RawContacts.CONTENT_URI))
                .withSelection(RawContacts._ID + "=? AND " + RawContacts.VERSION + "=?",
                        new String[]{Long.toString(now.id), Integer.toString(now.version)})
                .withExpectedCount(1).build());
        out.add(update(now.id).withValue(RawContacts.DIRTY, 1).build());
        addDetails(out, content, now, 0);
        boolean samePhoto = mapper.fingerprint(content).part(ContactMapper.PHOTO)
                .equals(before.part(ContactMapper.PHOTO));
        if (!samePhoto && (content.photo != null || content.photoKey.isEmpty())) {
            addPhoto(out, content.photo == null ? null : fitted(content.photo), now, 0);
        }
        return carryOut(out);
    }

    @Override
    void insert(String file, ContactMapper.Contact content) throws IOException {
        DavNote note = new DavNote();
        note.fresh = true;
        ArrayList<ContentProviderOperation> out = new ArrayList<>();
        out.add(ContentProviderOperation.newAssertQuery(uri(RawContacts.CONTENT_URI))
                .withSelection(FILE + "=?", new String[]{file}).withExpectedCount(0).build());
        int index = out.size();
        out.add(newContact(file).withValue(NOTE, note.toString()).build());
        addDetails(out, content, null, index);
        addPhoto(out, content.photo == null ? null : fitted(content.photo), null, index);
        carryOut(out);
    }
}
