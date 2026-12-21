package com.jpitsg.sysman;

import android.accounts.Account;
import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.OperationApplicationException;
import android.database.Cursor;
import android.database.sqlite.SQLiteAbortException;
import android.database.sqlite.SQLiteDatabaseCorruptException;
import android.database.sqlite.SQLiteDiskIOException;
import android.database.sqlite.SQLiteFullException;
import android.net.Uri;
import android.os.DeadObjectException;
import android.os.RemoteException;
import android.provider.CalendarContract;

import java.io.IOException;
import java.util.ArrayList;

/**
 * One calendar or address book in Android's own storage, written as its sync adapter.
 *
 * <p>What is remembered about an item stands in its own rows, so that the two can't disagree: the
 * file it comes from, its version tag, what phone and server said when both were last in step, and
 * a {@link DavNote} while a change to it is on its way. Every step is carried out as a whole or not
 * at all, and steps aside when the user has just changed the same item.
 *
 * @param <C> what the phone keeps of one item
 */
abstract class DavStore<C> implements DavSyncEngine.Store<C> {
    final Context context;
    final ContentResolver resolver;
    final Account account;
    final DavAccounts.Place place;
    private final String authority;

    DavStore(Context context, Account account, DavAccounts.Place place, String authority) {
        this.context = context.getApplicationContext();
        this.resolver = this.context.getContentResolver();
        this.account = account;
        this.place = place;
        this.authority = authority;
    }

    /** Where a calendar or address book is kept on this phone, whether or not it is there yet. */
    static DavStore<?> of(Context context, DavAccounts.Account account, DavAccounts.Place place) {
        Account android = DavManager.android(account, place);
        return place.isCalendar() ? new DavCalendarStore(context, android, place, account.organizer(place))
                : new DavContactStore(context, android, place);
    }

    abstract DavFormat<C> format();

    /** Finds the calendar or address book or creates it, and brings its name and the like up to date. */
    abstract void open() throws IOException;

    /** How many items it holds. */
    abstract int count() throws IOException;

    /** What an item is called, or "". */
    abstract String title(String file) throws IOException;

    /**
     * Gives an item other contents the way an edit of the user's would, so that the next sync sends
     * them. False when it has changed since it was read.
     */
    abstract boolean apply(DavSyncEngine.Local<C> item, C content) throws IOException;

    /** Adds an item as if the user had made it, under this name. Does nothing when there is one already. */
    abstract void insert(String file, C content) throws IOException;

    // ------------------------------------------------------------
    //  Android's storage
    // ------------------------------------------------------------

    /** Calendars and contacts use the same words for this. */
    static Uri asSyncAdapter(Uri uri, Account account) {
        return uri.buildUpon().appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
                .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, account.name)
                .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, account.type).build();
    }

    Uri uri(Uri uri) {
        return asSyncAdapter(uri, account);
    }

    Uri uri(Uri table, long id) {
        return uri(ContentUris.withAppendedId(table, id));
    }

    /** Never null: an empty answer and none at all must not be taken for each other. */
    Cursor query(Uri table, String[] columns, String selection, String[] arguments, String order) throws IOException {
        Cursor cursor = resolver.query(uri(table), columns, selection, arguments, order);
        if (cursor == null) {
            throw new IOException("Android's storage isn't available");
        }
        return cursor;
    }

    static String text(Cursor cursor, int column) {
        return cursor.isNull(column) ? "" : cursor.getString(column);
    }

    static String text(String value) {
        return value.isEmpty() ? null : value;
    }

    /**
     * Carries out all of these or none. False when a check among them failed because somebody was
     * quicker.
     */
    boolean carryOut(ArrayList<ContentProviderOperation> operations) throws IOException {
        if (operations.isEmpty()) {
            return true;
        }
        try {
            resolver.applyBatch(authority, operations);
            return true;
        } catch (OperationApplicationException e) {
            return false;
        } catch (DeadObjectException e) {
            throw new IOException("Android's storage stopped", e);
        } catch (RemoteException e) {
            // It is too large to be handed over, which is nobody's fault but this one item's.
            throw new IllegalArgumentException("too large", e);
        } catch (SQLiteFullException | SQLiteDiskIOException | SQLiteDatabaseCorruptException
                 | SQLiteAbortException e) {
            throw new IOException("Android's storage is full or broken", e);
        }
    }
}
