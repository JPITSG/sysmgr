package com.jpitsg.sysman;

import android.accounts.Account;
import android.app.Service;
import android.content.AbstractThreadedSyncAdapter;
import android.content.ContentProviderClient;
import android.content.Context;
import android.content.Intent;
import android.content.SyncResult;
import android.os.Bundle;
import android.os.IBinder;

/**
 * Lets Android's sync scheduling run {@link DavSyncRun}. Android wants one such service per kind of
 * data, so there are two, alike but for the kind.
 */
public abstract class DavSyncService extends Service {
    /** Syncs the calendars of an account. */
    public static final class Calendars extends DavSyncService {
        public Calendars() {
            super(DavClient.KIND_CALENDAR);
        }
    }

    /** Syncs one address book. */
    public static final class Contacts extends DavSyncService {
        public Contacts() {
            super(DavClient.KIND_CONTACTS);
        }
    }

    private final String kind;
    private Adapter adapter;

    DavSyncService(String kind) {
        this.kind = kind;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        adapter = new Adapter(getApplicationContext(), kind);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return adapter.getSyncAdapterBinder();
    }

    private static final class Adapter extends AbstractThreadedSyncAdapter {
        private final String kind;
        private volatile DavSyncRun current;

        Adapter(Context context, String kind) {
            super(context, true, false);
            this.kind = kind;
        }

        @Override
        public void onPerformSync(Account account, Bundle extras, String authority, ContentProviderClient provider,
                                  SyncResult result) {
            DavSyncRun run = new DavSyncRun(getContext(), account, kind);
            current = run;
            try {
                run.run(result);
            } finally {
                current = null;
            }
        }

        @Override
        public void onSyncCanceled() {
            DavSyncRun run = current;
            if (run != null) {
                run.stop();
            }
            super.onSyncCanceled();
        }
    }
}
