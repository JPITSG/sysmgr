package com.jpitsg.sysman;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The calendar and contacts accounts, which calendars and address books are switched on, and the
 * options that go for all of them. Passwords are kept apart, in {@link DavSecretStore}.
 */
final class DavAccounts {
    /** The Android account that holds all calendars of one server account. */
    static final String TYPE_CALENDARS = "com.jpitsg.sysman.sync";
    /**
     * Used once per address book, because Android can't have several in one account. It is a type of
     * its own so that the contacts app never offers the calendars' account for saving contacts.
     */
    static final String TYPE_CONTACTS = "com.jpitsg.sysman.addressbook";

    static final int[] INTERVALS_MINUTES = {15, 60, 4 * 60, 24 * 60};
    private static final int DEFAULT_INTERVAL_MINUTES = 60;

    private static final String PREFS = "system_manager_sync_config";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_INTERVAL = "interval_minutes";
    private static final String KEY_WIFI_ONLY = "wifi_only";
    private static final String KEY_ACCOUNTS = "accounts";
    private static final Object LOCK = new Object();

    /** A calendar or address book, as the server last described it, and whether it is wanted. */
    static final class Place {
        String uri = "";
        String kind = DavClient.KIND_CALENDAR;
        String name = "";
        int color;
        String owner = "";
        String ownerName = "";
        /** The owner's email address, for calendars someone else shares. */
        String ownerAddress = "";
        boolean shared;
        boolean birthdays;
        boolean readOnly;
        boolean enabled;
        /** No longer on the server. Its copy on the phone stays until the user removes it. */
        boolean gone;
        /** The name of its Android account; only address books have one of their own. */
        String androidName = "";

        boolean isCalendar() {
            return DavClient.KIND_CALENDAR.equals(kind);
        }
    }

    static final class Account {
        String id = UUID.randomUUID().toString();
        /** The address the account was found at. */
        String server = "";
        String username = "";
        String displayName = "";
        String principal = "";
        /** True when the password is an app password this app got for itself and can give back. */
        boolean appPassword;
        /** The server in short, as shown. */
        String host = "";
        /** The name of the Android account that holds the calendars. */
        String androidName = "";
        /** Where the password may be sent. */
        final Set<String> trustedHosts = new LinkedHashSet<>();
        final Set<String> calendarHomes = new LinkedHashSet<>();
        final Set<String> contactHomes = new LinkedHashSet<>();
        final Set<String> addresses = new LinkedHashSet<>();
        /** When the email addresses, also those of others who share, were last looked up. */
        long addressesAt;
        final List<Place> places = new ArrayList<>();

        Place place(String uri) {
            for (Place place : places) {
                if (place.uri.equals(uri)) {
                    return place;
                }
            }
            return null;
        }

        boolean wantsCalendars() {
            return wants(DavClient.KIND_CALENDAR);
        }

        boolean wantsContacts() {
            return wants(DavClient.KIND_CONTACTS);
        }

        private boolean wants(String kind) {
            for (Place place : places) {
                if (place.enabled && place.kind.equals(kind)) {
                    return true;
                }
            }
            return false;
        }

        private String address() {
            return addresses.isEmpty() ? "" : addresses.iterator().next();
        }

        /**
         * The address that events in a calendar are organised from: its owner's, whoever that is. ""
         * when the server doesn't know one.
         */
        String organizer(Place place) {
            return place.shared && !place.owner.isEmpty() ? place.ownerAddress : address();
        }
    }

    /** Changes one account as it is stored right now, so that two threads never undo each other's work. */
    interface Change {
        void apply(Account account);
    }

    private DavAccounts() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean enabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    static int intervalMinutes(Context context) {
        int minutes = prefs(context).getInt(KEY_INTERVAL, DEFAULT_INTERVAL_MINUTES);
        for (int allowed : INTERVALS_MINUTES) {
            if (allowed == minutes) {
                return minutes;
            }
        }
        return DEFAULT_INTERVAL_MINUTES;
    }

    static void setIntervalMinutes(Context context, int minutes) {
        prefs(context).edit().putInt(KEY_INTERVAL, minutes).apply();
    }

    static boolean wifiOnly(Context context) {
        return prefs(context).getBoolean(KEY_WIFI_ONLY, false);
    }

    static void setWifiOnly(Context context, boolean wifiOnly) {
        prefs(context).edit().putBoolean(KEY_WIFI_ONLY, wifiOnly).apply();
    }

    /** Every account, in the order they were added. */
    static List<Account> read(Context context) {
        synchronized (LOCK) {
            List<Account> out = new ArrayList<>();
            try {
                JSONArray array = new JSONArray(prefs(context).getString(KEY_ACCOUNTS, "[]"));
                for (int i = 0; i < array.length(); i++) {
                    out.add(readAccount(array.getJSONObject(i)));
                }
            } catch (JSONException e) {
                LogStore.append(context, "sync", "The saved accounts can't be read: " + e.getMessage());
            }
            return out;
        }
    }

    static Account find(Context context, String id) {
        for (Account account : read(context)) {
            if (account.id.equals(id)) {
                return account;
            }
        }
        return null;
    }

    static void add(Context context, Account account) {
        synchronized (LOCK) {
            List<Account> accounts = read(context);
            accounts.add(account);
            write(context, accounts);
        }
    }

    static void change(Context context, String id, Change change) {
        synchronized (LOCK) {
            List<Account> accounts = read(context);
            for (Account account : accounts) {
                if (account.id.equals(id)) {
                    change.apply(account);
                }
            }
            write(context, accounts);
        }
    }

    static void remove(Context context, String id) {
        synchronized (LOCK) {
            List<Account> accounts = read(context);
            for (int i = accounts.size() - 1; i >= 0; i--) {
                if (accounts.get(i).id.equals(id)) {
                    accounts.remove(i);
                }
            }
            write(context, accounts);
        }
    }

    /**
     * Takes over what the server just said about one kind of collections. New ones are switched off,
     * except the user's own right after signing in; ones that are gone are only marked.
     */
    static void merge(Context context, String id, final String kind, final List<DavClient.Collection> found,
                      final boolean firstTime) {
        final Set<String> taken = androidNames(context);
        change(context, id, new Change() {
            @Override
            public void apply(Account account) {
                merge(account, kind, found, firstTime, taken);
            }
        });
    }

    static void merge(Account account, String kind, List<DavClient.Collection> found, boolean firstTime,
                      Set<String> takenNames) {
        Set<String> present = new HashSet<>();
        for (DavClient.Collection collection : found) {
            present.add(collection.uri);
            Place place = account.place(collection.uri);
            if (place == null) {
                place = new Place();
                place.uri = collection.uri;
                place.kind = kind;
                place.enabled = firstTime && !collection.shared && !collection.birthdays;
                account.places.add(place);
            }
            place.name = collection.name;
            place.color = collection.color;
            if (!place.owner.equals(collection.owner)) {
                place.owner = collection.owner;
                place.ownerAddress = "";
            }
            place.ownerName = collection.ownerName;
            place.shared = collection.shared;
            place.birthdays = collection.birthdays;
            place.readOnly = collection.readOnly;
            place.gone = false;
            if (!place.isCalendar() && place.androidName.isEmpty()) {
                place.androidName = free(place.name + " (" + account.androidName + ")", takenNames);
            }
        }
        for (int i = account.places.size() - 1; i >= 0; i--) {
            Place place = account.places.get(i);
            if (place.kind.equals(kind) && !present.contains(place.uri)) {
                place.gone = true;
                if (!place.enabled) {
                    account.places.remove(i);
                }
            }
        }
    }

    /** {@code wanted}, or with a number behind it when an Android account of that name exists. */
    static String free(String wanted, Set<String> taken) {
        String name = wanted;
        for (int i = 2; !taken.add(name); i++) {
            name = wanted + " " + i;
        }
        return name;
    }

    static Set<String> androidNames(Context context) {
        Set<String> out = new HashSet<>();
        for (Account account : read(context)) {
            out.add(account.androidName);
            for (Place place : account.places) {
                if (!place.androidName.isEmpty()) {
                    out.add(place.androidName);
                }
            }
        }
        return out;
    }

    private static Account readAccount(JSONObject object) throws JSONException {
        Account account = new Account();
        account.id = object.getString("id");
        account.server = object.optString("server");
        account.username = object.optString("username");
        account.displayName = object.optString("display_name");
        account.principal = object.optString("principal");
        account.appPassword = object.optBoolean("app_password");
        account.host = object.optString("host");
        account.androidName = object.optString("android_name");
        readStrings(object, "trusted_hosts", account.trustedHosts);
        readStrings(object, "calendar_homes", account.calendarHomes);
        readStrings(object, "contact_homes", account.contactHomes);
        readStrings(object, "addresses", account.addresses);
        account.addressesAt = object.optLong("addresses_at");
        JSONArray places = object.getJSONArray("places");
        for (int i = 0; i < places.length(); i++) {
            JSONObject item = places.getJSONObject(i);
            Place place = new Place();
            place.uri = item.getString("uri");
            place.kind = item.getString("kind");
            place.name = item.optString("name");
            place.color = item.optInt("color");
            place.owner = item.optString("owner");
            place.ownerName = item.optString("owner_name");
            place.ownerAddress = item.optString("owner_address");
            place.shared = item.optBoolean("shared");
            place.birthdays = item.optBoolean("birthdays");
            place.readOnly = item.optBoolean("read_only");
            place.enabled = item.optBoolean("enabled");
            place.gone = item.optBoolean("gone");
            place.androidName = item.optString("android_name");
            account.places.add(place);
        }
        return account;
    }

    private static void write(Context context, List<Account> accounts) {
        JSONArray array = new JSONArray();
        try {
            for (Account account : accounts) {
                JSONObject object = new JSONObject();
                object.put("id", account.id);
                object.put("server", account.server);
                object.put("username", account.username);
                object.put("display_name", account.displayName);
                object.put("principal", account.principal);
                object.put("app_password", account.appPassword);
                object.put("host", account.host);
                object.put("android_name", account.androidName);
                object.put("trusted_hosts", new JSONArray(account.trustedHosts));
                object.put("calendar_homes", new JSONArray(account.calendarHomes));
                object.put("contact_homes", new JSONArray(account.contactHomes));
                object.put("addresses", new JSONArray(account.addresses));
                object.put("addresses_at", account.addressesAt);
                JSONArray places = new JSONArray();
                for (Place place : account.places) {
                    JSONObject item = new JSONObject();
                    item.put("uri", place.uri);
                    item.put("kind", place.kind);
                    item.put("name", place.name);
                    item.put("color", place.color);
                    item.put("owner", place.owner);
                    item.put("owner_name", place.ownerName);
                    item.put("owner_address", place.ownerAddress);
                    item.put("shared", place.shared);
                    item.put("birthdays", place.birthdays);
                    item.put("read_only", place.readOnly);
                    item.put("enabled", place.enabled);
                    item.put("gone", place.gone);
                    item.put("android_name", place.androidName);
                    places.put(item);
                }
                object.put("places", places);
                array.put(object);
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        prefs(context).edit().putString(KEY_ACCOUNTS, array.toString()).apply();
    }

    private static void readStrings(JSONObject object, String name, Set<String> out) {
        JSONArray array = object.optJSONArray(name);
        for (int i = 0; array != null && i < array.length(); i++) {
            out.add(array.optString(i));
        }
    }
}
