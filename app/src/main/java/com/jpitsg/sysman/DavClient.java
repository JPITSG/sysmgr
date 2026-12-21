package com.jpitsg.sysman;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Asks a CalDAV and CardDAV server what it has, and tells it about changes. Whatever changes
 * something there names the version it is meant for, so it can never overwrite anybody's work
 * unseen, and is never sent on to another address.
 */
final class DavClient implements Closeable {
    static final String KIND_CALENDAR = "calendar";
    static final String KIND_CONTACTS = "contacts";
    private static final int EVENTS_PER_REQUEST = 50;
    private static final int CONTACTS_PER_REQUEST = 20;

    private static final String NAMESPACES = " xmlns:d=\"DAV:\" xmlns:c=\"" + DavXml.CALDAV + "\" xmlns:card=\""
            + DavXml.CARDDAV + "\" xmlns:cs=\"" + DavXml.CALSERVER + "\" xmlns:a=\"" + DavXml.APPLE
            + "\" xmlns:nc=\"" + DavXml.NEXTCLOUD + "\" xmlns:oc=\"" + DavXml.OWNCLOUD + "\"";
    private static final String PRINCIPAL = DavXml.name(DavXml.DAV, "current-user-principal");
    private static final String HREF = DavXml.name(DavXml.DAV, "href");
    private static final String TAG = DavXml.name(DavXml.DAV, "getetag");
    private static final String TYPE = DavXml.name(DavXml.DAV, "resourcetype");
    private static final String NAME = DavXml.name(DavXml.DAV, "displayname");
    private static final String OWNER = DavXml.name(DavXml.DAV, "owner");
    private static final String CALENDAR_HOME = DavXml.name(DavXml.CALDAV, "calendar-home-set");
    private static final String CONTACTS_HOME = DavXml.name(DavXml.CARDDAV, "addressbook-home-set");
    private static final String ADDRESSES = DavXml.name(DavXml.CALDAV, "calendar-user-address-set");
    private static final String CALENDAR_DATA = DavXml.name(DavXml.CALDAV, "calendar-data");
    private static final String ADDRESS_DATA = DavXml.name(DavXml.CARDDAV, "address-data");

    /** Where an account's calendars and address books are. */
    static final class Places {
        String principal = "";
        String displayName = "";
        final Set<String> calendarHomes = new LinkedHashSet<>();
        final Set<String> contactHomes = new LinkedHashSet<>();
        /** The user's own email addresses, as guests of events know them. */
        final Set<String> addresses = new LinkedHashSet<>();
    }

    /** One calendar or address book as the server describes it right now. */
    static final class Collection {
        String uri = "";
        String kind = "";
        String name = "";
        /** 0xAARRGGBB, or 0 when the server has none. */
        int color;
        String owner = "";
        String ownerName = "";
        boolean shared;
        boolean birthdays;
        boolean readOnly;
        /** Changes whenever anything inside does. Empty when the server has no such thing. */
        String token = "";
    }

    private final DavHttp http;
    /** False once the server turned out not to hand out contacts the way they are stored. */
    private boolean storedOriginals = true;

    DavClient(DavHttp http) {
        this.http = http;
    }

    @Override
    public void close() {
        http.close();
    }

    // ------------------------------------------------------------
    //  Finding calendars and address books
    // ------------------------------------------------------------

    /**
     * Finds the user's calendars and address books from the address they typed: there, where
     * Nextcloud keeps them below it, and where the standard says to look.
     */
    Places discover(URI typed) throws IOException {
        Set<URI> candidates = new LinkedHashSet<>();
        candidates.add(typed);
        candidates.add(DavUrl.child(typed, "remote.php/dav/"));
        candidates.add(DavUrl.resolve(typed, "/.well-known/caldav"));
        candidates.add(DavUrl.resolve(typed, "/.well-known/carddav"));
        Places places = new Places();
        DavException first = null;
        for (URI candidate : candidates) {
            try {
                lookAt(candidate, places);
            } catch (DavException e) {
                // A refused password is final: every further attempt counts against the user.
                if (e.kind == DavException.SIGN_IN || e.kind == DavException.TEMPORARY) {
                    throw e;
                }
                if (first == null || e.kind == DavException.OTHER_HOST) {
                    first = e;
                }
            }
            if (!places.calendarHomes.isEmpty() && !places.contactHomes.isEmpty()) {
                return places;
            }
        }
        if (places.calendarHomes.isEmpty() && places.contactHomes.isEmpty()) {
            if (first != null && first.kind == DavException.OTHER_HOST) {
                throw first;
            }
            throw new DavException(DavException.NOT_FOUND, "No calendars or address books were found at that address");
        }
        return places;
    }

    private void lookAt(URI uri, Places places) throws IOException {
        String body = "<d:propfind" + NAMESPACES + "><d:prop><d:current-user-principal/><d:displayname/>"
                + "<c:calendar-home-set/><card:addressbook-home-set/><c:calendar-user-address-set/>"
                + "</d:prop></d:propfind>";
        List<DavXml.Entry> entries = propfind(uri, 0, body, "Looking for calendars");
        URI principal = null;
        for (DavXml.Entry entry : entries) {
            addPlaces(entry, places);
            DavXml.Node node = entry.found.get(PRINCIPAL);
            if (node != null && node.has(HREF)) {
                principal = DavUrl.resolve(entry.uri, node.child(HREF).text);
            }
        }
        if (principal != null && !principal.equals(uri)) {
            if (places.principal.isEmpty()) {
                places.principal = principal.toString();
            }
            for (DavXml.Entry entry : propfind(principal, 0, body, "Looking up the account")) {
                addPlaces(entry, places);
            }
        }
    }

    private static void addPlaces(DavXml.Entry entry, Places places) throws DavException {
        addHrefs(entry, CALENDAR_HOME, places.calendarHomes);
        addHrefs(entry, CONTACTS_HOME, places.contactHomes);
        places.addresses.addAll(emails(entry));
        if (entry.found.containsKey(CALENDAR_HOME) || entry.found.containsKey(CONTACTS_HOME)) {
            if (places.displayName.isEmpty()) {
                places.displayName = entry.text(NAME);
            }
        }
    }

    private static void addHrefs(DavXml.Entry entry, String property, Set<String> out) throws DavException {
        DavXml.Node node = entry.found.get(property);
        if (node != null) {
            for (DavXml.Node href : node.children(HREF)) {
                if (!href.text.trim().isEmpty()) {
                    out.add(DavUrl.collection(DavUrl.resolve(entry.uri, href.text)).toString());
                }
            }
        }
    }

    private static Set<String> emails(DavXml.Entry entry) {
        Set<String> out = new LinkedHashSet<>();
        DavXml.Node node = entry.found.get(ADDRESSES);
        if (node != null) {
            for (DavXml.Node href : node.children(HREF)) {
                String email = CalendarAddress.email(href.text);
                if (!email.isEmpty()) {
                    out.add(email);
                }
            }
        }
        return out;
    }

    /** The email addresses of whoever owns a calendar; empty when the server won't tell. */
    Set<String> addressesOf(String principal) throws IOException {
        Set<String> out = new LinkedHashSet<>();
        String body = "<d:propfind" + NAMESPACES + "><d:prop><c:calendar-user-address-set/></d:prop></d:propfind>";
        try {
            for (DavXml.Entry entry : propfind(URI.create(principal), 0, body, "Looking up the owner")) {
                out.addAll(emails(entry));
            }
        } catch (DavException e) {
            if (e.kind == DavException.SIGN_IN || e.kind == DavException.TEMPORARY) {
                throw e;
            }
        }
        return out;
    }

    /** The calendars or address books in one place, with their current tokens. */
    List<Collection> collections(String home, String kind, String principal) throws IOException {
        // The deletion date is always asked for: a deleted Nextcloud calendar otherwise looks
        // like a normal one.
        String body = "<d:propfind" + NAMESPACES + "><d:prop><d:resourcetype/><d:displayname/><d:owner/>"
                + "<d:current-user-privilege-set/><d:sync-token/><cs:getctag/><nc:deleted-at/>"
                + "<nc:owner-displayname/><a:calendar-color/><c:supported-calendar-component-set/>"
                + "</d:prop></d:propfind>";
        boolean calendars = KIND_CALENDAR.equals(kind);
        String wanted = calendars ? DavXml.name(DavXml.CALDAV, "calendar") : DavXml.name(DavXml.CARDDAV, "addressbook");
        List<Collection> out = new ArrayList<>();
        for (DavXml.Entry entry : propfind(URI.create(home), 1, body,
                calendars ? "Listing the calendars" : "Listing the address books")) {
            DavXml.Node type = entry.found.get(TYPE);
            if (type == null || !type.has(wanted)
                    || type.has(DavXml.name(DavXml.NEXTCLOUD, "deleted-calendar"))
                    || !entry.text(DavXml.name(DavXml.NEXTCLOUD, "deleted-at")).isEmpty()
                    || calendars && !holdsEvents(entry)) {
                continue;
            }
            Collection collection = new Collection();
            collection.uri = DavUrl.collection(entry.uri).toString();
            collection.kind = kind;
            collection.ownerName = entry.text(DavXml.name(DavXml.NEXTCLOUD, "owner-displayname"));
            collection.name = entry.text(NAME);
            if (collection.name.isEmpty()) {
                String path = entry.uri.getPath().replaceAll("/+$", "");
                collection.name = path.substring(path.lastIndexOf('/') + 1);
            }
            collection.color = color(entry.text(DavXml.name(DavXml.APPLE, "calendar-color")));
            DavXml.Node owner = entry.found.get(OWNER);
            if (owner != null && owner.has(HREF) && !owner.child(HREF).text.trim().isEmpty()) {
                collection.owner = DavUrl.collection(DavUrl.resolve(entry.uri, owner.child(HREF).text)).toString();
                collection.shared = !principal.isEmpty()
                        && !collection.owner.equals(DavUrl.collection(URI.create(principal)).toString());
            }
            String suffix = " (" + collection.ownerName + ")";
            if (collection.shared && !collection.ownerName.isEmpty() && collection.name.endsWith(suffix)) {
                collection.name = collection.name.substring(0, collection.name.length() - suffix.length());
            }
            collection.birthdays = calendars && collection.uri.endsWith("/contact_birthdays/");
            collection.readOnly = !writable(entry);
            String token = entry.text(DavXml.name(DavXml.DAV, "sync-token"));
            String older = entry.text(DavXml.name(DavXml.CALSERVER, "getctag"));
            collection.token = token.isEmpty() && older.isEmpty() ? "" : token + "|" + older;
            out.add(collection);
        }
        return out;
    }

    private static boolean holdsEvents(DavXml.Entry entry) {
        DavXml.Node set = entry.found.get(DavXml.name(DavXml.CALDAV, "supported-calendar-component-set"));
        if (set == null || set.children.isEmpty()) {
            return true;
        }
        for (DavXml.Node component : set.children) {
            if ("VEVENT".equalsIgnoreCase(component.attributes.get("name"))) {
                return true;
            }
        }
        return false;
    }

    private static boolean writable(DavXml.Entry entry) {
        DavXml.Node set = entry.found.get(DavXml.name(DavXml.DAV, "current-user-privilege-set"));
        if (set == null) {
            return true;
        }
        for (DavXml.Node privilege : set.children(DavXml.name(DavXml.DAV, "privilege"))) {
            if (privilege.has(DavXml.name(DavXml.DAV, "all")) || privilege.has(DavXml.name(DavXml.DAV, "write"))
                    || privilege.has(DavXml.name(DavXml.DAV, "write-content"))) {
                return true;
            }
        }
        return false;
    }

    /** "#RRGGBB" or "#RRGGBBAA" as an opaque Android colour. */
    static int color(String text) {
        String hex = text.trim();
        if (!hex.matches("#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?")) {
            return 0;
        }
        return 0xff000000 | Integer.parseInt(hex.substring(1, 7), 16);
    }

    // ------------------------------------------------------------
    //  Items
    // ------------------------------------------------------------

    /**
     * One calendar or address book, as the sync sees it.
     *
     * @param others the account's other ones of the same kind, where an item may have been moved to
     */
    DavSyncEngine.Server collection(final String uri, final String kind, final List<String> others) {
        return new DavSyncEngine.Server() {
            @Override
            public Map<String, String> tags() throws IOException {
                return DavClient.this.tags(uri, kind);
            }

            @Override
            public int batchSize() {
                return DavClient.this.batchSize(kind);
            }

            @Override
            public Map<String, DavSyncEngine.Item> fetch(List<String> files) throws IOException {
                return DavClient.this.fetch(uri, kind, files);
            }

            @Override
            public DavSyncEngine.Item original(String file) throws IOException {
                return DavClient.this.original(uri, kind, file);
            }

            @Override
            public DavSyncEngine.Answer save(String file, String tag, String text) throws IOException {
                return DavClient.this.save(uri, kind, file, tag, text);
            }

            @Override
            public DavSyncEngine.Answer delete(String file, String tag) throws IOException {
                return DavClient.this.delete(uri, file, tag);
            }

            @Override
            public boolean undelete(String file, String uid) throws IOException {
                return KIND_CALENDAR.equals(kind) && DavClient.this.undelete(uri, file, uid);
            }

            @Override
            public boolean elsewhere(String file, String uid) throws IOException {
                return DavClient.this.elsewhere(others, kind, file, uid);
            }
        };
    }

    Map<String, String> tags(String uri, String kind) throws IOException {
        URI collection = URI.create(uri);
        String what = KIND_CALENDAR.equals(kind) ? "Listing the events" : "Listing the contacts";
        List<DavXml.Entry> entries;
        if (KIND_CALENDAR.equals(kind)) {
            entries = report(collection, 1, "<c:calendar-query" + NAMESPACES + "><d:prop><d:getetag/></d:prop>"
                    + "<c:filter><c:comp-filter name=\"VCALENDAR\"><c:comp-filter name=\"VEVENT\"/>"
                    + "</c:comp-filter></c:filter></c:calendar-query>", what);
        } else {
            entries = propfind(collection, 1, "<d:propfind" + NAMESPACES
                    + "><d:prop><d:getetag/><d:resourcetype/></d:prop></d:propfind>", what);
        }
        Map<String, String> out = new LinkedHashMap<>();
        boolean tagged = false;
        String path = collection.getRawPath();
        for (DavXml.Entry entry : entries) {
            String file = DavUrl.fileName(entry.uri);
            DavXml.Node type = entry.found.get(TYPE);
            if (file.isEmpty() || !entry.uri.getRawPath().equals(path + file)
                    || type != null && type.has(DavXml.name(DavXml.DAV, "collection"))) {
                continue;
            }
            String tag = entry.text(TAG);
            tagged |= !tag.isEmpty();
            // An item without a tag is still there, so it is listed: it must not look deleted.
            out.put(file, tag);
        }
        if (!out.isEmpty() && !tagged) {
            // Without any version tags nothing here could ever be compared safely.
            throw new DavException(DavException.PROTOCOL,
                    "The server gives no version tags, so changes can't be followed");
        }
        return out;
    }

    int batchSize(String kind) {
        return KIND_CALENDAR.equals(kind) ? EVENTS_PER_REQUEST : CONTACTS_PER_REQUEST;
    }

    Map<String, DavSyncEngine.Item> fetch(String uri, String kind, List<String> files) throws IOException {
        URI collection = URI.create(uri);
        boolean calendar = KIND_CALENDAR.equals(kind);
        if (!calendar && storedOriginals) {
            Map<String, DavSyncEngine.Item> out = new LinkedHashMap<>();
            for (String file : files) {
                DavSyncEngine.Item item = storedContact(collection, file, false);
                if (!storedOriginals) {
                    break;
                }
                if (item != null) {
                    out.put(file, item);
                }
            }
            if (storedOriginals) {
                return out;
            }
        }
        try {
            return multiget(collection, calendar, files);
        } catch (DavException e) {
            if (!onlyThisItem(e)) {
                throw e;
            }
        }
        // One damaged item spoils the whole answer, so each is asked for by itself.
        Map<String, DavSyncEngine.Item> out = new LinkedHashMap<>();
        for (String file : files) {
            DavSyncEngine.Item item = single(collection, calendar, file);
            if (item != null) {
                out.put(file, item);
            }
        }
        return out;
    }

    /**
     * A contact as it was stored. Nextcloud converts contacts when they are fetched in the usual
     * way, which changes or drops details while keeping the version tag of the original.
     */
    private DavSyncEngine.Item storedContact(URI collection, String file, boolean patient) throws IOException {
        String body = "<d:propfind" + NAMESPACES + "><d:prop><d:getetag/><card:address-data/></d:prop></d:propfind>";
        try {
            for (DavXml.Entry entry : propfind(DavUrl.child(collection, file), 0, body, "Fetching a contact")) {
                if (!entry.found.containsKey(ADDRESS_DATA)) {
                    storedOriginals = false;
                    return null;
                }
                return new DavSyncEngine.Item(entry.text(TAG), entry.found.get(ADDRESS_DATA).text);
            }
            return null;
        } catch (DavException e) {
            if (e.kind == DavException.NOT_FOUND) {
                return null;
            }
            if (!onlyThisItem(e)) {
                throw e;
            }
            return raw(collection, file, "text/vcard", patient);
        }
    }

    private Map<String, DavSyncEngine.Item> multiget(URI collection, boolean calendar, List<String> files)
            throws IOException {
        String root = calendar ? "c:calendar-multiget" : "card:addressbook-multiget";
        StringBuilder body = new StringBuilder("<").append(root).append(NAMESPACES)
                .append("><d:prop><d:getetag/>").append(calendar ? "<c:calendar-data/>" : "<card:address-data/>")
                .append("</d:prop>");
        for (String file : files) {
            body.append("<d:href>").append(DavXml.escape(DavUrl.child(collection, file).getRawPath()))
                    .append("</d:href>");
        }
        body.append("</").append(root).append(">");
        String data = calendar ? CALENDAR_DATA : ADDRESS_DATA;
        Map<String, DavSyncEngine.Item> out = new LinkedHashMap<>();
        for (DavXml.Entry entry : report(collection, calendar ? 1 : 0, body.toString(), "Fetching changes")) {
            String file = DavUrl.fileName(entry.uri);
            if (files.contains(file) && entry.found.containsKey(data)) {
                out.put(file, new DavSyncEngine.Item(entry.text(TAG), entry.found.get(data).text));
            }
        }
        return out;
    }

    private DavSyncEngine.Item single(URI collection, boolean calendar, String file) throws IOException {
        List<String> one = new ArrayList<>();
        one.add(file);
        try {
            return multiget(collection, calendar, one).get(file);
        } catch (DavException e) {
            if (!onlyThisItem(e)) {
                throw e;
            }
            return raw(collection, file, calendar ? "text/calendar" : "text/vcard", false);
        }
    }

    /**
     * The plain file, for items the server can't wrap into a list.
     *
     * @param patient whether a server error is passed on, to try again later, instead of counting as
     *                damage to the item
     */
    private DavSyncEngine.Item raw(URI collection, String file, String type, boolean patient) throws IOException {
        DavHttp.Response response;
        try {
            response = http.request("GET", DavUrl.child(collection, file), DavHttp.headers("Accept", type),
                    null, DavHttp.MAX_ITEM_BYTES, false, false);
        } catch (DavException e) {
            if (e.kind == DavException.TOO_LARGE) {
                return DavSyncEngine.Item.damaged("larger than 16 MB");
            }
            throw e;
        }
        if (response.status == 200) {
            if (response.header("content-type").toLowerCase(Locale.US).startsWith("text/html")) {
                // A notice from something in between. Taken for the item, it would be skipped for good.
                throw new DavException(DavException.PROTOCOL, 200, "Fetching an item: the answer is a web page");
            }
            return new DavSyncEngine.Item(response.header("etag"), response.text());
        }
        DavException error = DavException.forStatus(response.status, "Fetching an item");
        if (error.kind == DavException.NOT_FOUND) {
            return null;
        }
        if (response.status == 401 || response.status == 429 || response.status == 503
                || patient && error.kind == DavException.TEMPORARY) {
            throw error;
        }
        return DavSyncEngine.Item.damaged("the server answers " + response.status);
    }

    // ------------------------------------------------------------
    //  Changing things
    // ------------------------------------------------------------

    /**
     * The text of an item exactly as the server stores it, for changing it, with a version tag that
     * belongs to this very text. Null only when the server's list doesn't have it, either: a file
     * that can't be read may merely be out of reach.
     */
    DavSyncEngine.Item original(String uri, String kind, String file) throws IOException {
        URI collection = URI.create(uri);
        boolean calendar = KIND_CALENDAR.equals(kind);
        DavSyncEngine.Item item = !calendar && storedOriginals ? storedContact(collection, file, true) : null;
        if (item == null) {
            item = raw(collection, file, calendar ? "text/calendar" : "text/vcard", true);
        }
        if (item != null && (!item.damage.isEmpty() || !strong(item.tag).isEmpty())) {
            return item;
        }
        item = single(collection, calendar, file);
        return item == null || !item.damage.isEmpty() ? item
                : new DavSyncEngine.Item(strong(item.tag), item.text);
    }

    /** A tag that stands for one exact text. The other sort, marked as weak, can't protect anything. */
    private static String strong(String tag) {
        return tag.startsWith("\"") ? tag : "";
    }

    DavSyncEngine.Answer save(String uri, String kind, String file, String tag, String text) throws IOException {
        String type = KIND_CALENDAR.equals(kind) ? "text/calendar; charset=utf-8" : "text/vcard; charset=utf-8";
        Map<String, String> headers = tag.isEmpty() ? DavHttp.headers("Content-Type", type, "If-None-Match", "*")
                : DavHttp.headers("Content-Type", type, "If-Match", tag);
        // The standard wants lines to end like this, whatever the text looked like on its way here.
        String lines = text.replace("\r\n", "\n").replace('\r', '\n').replace("\n", "\r\n");
        DavHttp.Response response = http.request("PUT", DavUrl.child(URI.create(uri), file), headers, lines,
                DavHttp.MAX_ITEM_BYTES, false, false);
        return answer(response, strong(response.header("etag")), "Saving a change");
    }

    DavSyncEngine.Answer delete(String uri, String file, String tag) throws IOException {
        if (tag.isEmpty()) {
            return new DavSyncEngine.Answer(DavSyncEngine.Answer.REFUSED, "");
        }
        return answer(http.request("DELETE", DavUrl.child(URI.create(uri), file), DavHttp.headers("If-Match", tag),
                null, DavHttp.MAX_ITEM_BYTES, false, false), "", "Deleting");
    }

    private static DavSyncEngine.Answer answer(DavHttp.Response response, String tag, String what)
            throws DavException {
        int status = response.status;
        if (status >= 200 && status < 300 && status != 207) {
            return new DavSyncEngine.Answer(DavSyncEngine.Answer.DONE, tag);
        }
        // Nextcloud says "not found" to somebody who may read an item but not change it, so a closer
        // look is needed either way.
        if (status == 404 || status == 409 || status == 410 || status == 412 || status == 207) {
            return new DavSyncEngine.Answer(DavSyncEngine.Answer.CHANGED, "");
        }
        DavException error = DavException.forStatus(status, what);
        if (status != 501 && (error.kind == DavException.SIGN_IN || error.kind == DavException.TEMPORARY)) {
            throw error;
        }
        return new DavSyncEngine.Answer(DavSyncEngine.Answer.REFUSED, "");
    }

    // What has become of an item that was to go to another collection.
    static final int MOVED = 0;
    /** It is neither here nor there. */
    static final int GONE = 1;
    /** The server doesn't move it, for whatever reason. */
    static final int NOT_MOVED = 2;

    /**
     * Moves an item into another collection as it is, under the same name. Never over another item.
     * Moved also when an earlier attempt got it there.
     */
    int move(String from, String file, String to, boolean calendar) throws IOException {
        URI target = DavUrl.child(URI.create(to), file);
        DavHttp.Response response = http.request("MOVE", DavUrl.child(URI.create(from), file),
                DavHttp.headers("Destination", target.toString(), "Overwrite", "F"), null, DavHttp.MAX_ITEM_BYTES,
                false, false);
        int status = response.status;
        if (status == 201 || status == 204) {
            return MOVED;
        }
        if (status == 401 || status == 408 || status == 423 || status == 429 || status == 503) {
            throw DavException.forStatus(status, "Moving to another calendar");
        }
        // An earlier attempt may have got there, although the answer was lost. The server then says
        // "not found" for the item, or that the name is taken there.
        if (single(URI.create(from), calendar, file) != null) {
            return NOT_MOVED;
        }
        return single(URI.create(to), calendar, file) != null ? MOVED : GONE;
    }

    /**
     * Takes an event out of Nextcloud's trash bin. It comes back as it was, under its old name. False
     * when there is no trash bin or the event isn't in it, as with calendars of somebody else.
     */
    private boolean undelete(String uri, String file, String uid) throws IOException {
        if (uid.isEmpty()) {
            return false;
        }
        URI collection = URI.create(uri);
        String path = collection.getRawPath().replaceAll("/+$", "");
        URI trash = DavUrl.resolve(collection, path.substring(0, path.lastIndexOf('/') + 1) + "trashbin/");
        String calendar = path.substring(path.lastIndexOf('/') + 1);
        URI found = null;
        String newest = "";
        try {
            for (DavXml.Entry entry : report(DavUrl.child(trash, "objects/"), 1, "<c:calendar-query" + NAMESPACES
                    + "><d:prop><d:getetag/><nc:calendar-uri/><nc:deleted-at/><c:calendar-data/></d:prop><c:filter>"
                    + "<c:comp-filter name=\"VCALENDAR\"><c:comp-filter name=\"VEVENT\"/></c:comp-filter>"
                    + "</c:filter></c:calendar-query>", "Looking into the trash bin")) {
                String deleted = entry.text(DavXml.name(DavXml.NEXTCLOUD, "deleted-at"));
                if (entry.text(DavXml.name(DavXml.NEXTCLOUD, "calendar-uri")).equals(calendar)
                        && holds(entry, uid) && deleted.compareTo(newest) >= 0) {
                    found = entry.uri;
                    newest = deleted;
                }
            }
            if (found == null) {
                return false;
            }
            DavHttp.Response response = http.request("MOVE", found, DavHttp.headers("Destination",
                    DavUrl.child(trash, "restore/file").toString()), null, DavHttp.MAX_ITEM_BYTES, false, false);
            if (response.status == 401 || response.status == 429 || response.status == 503) {
                throw DavException.forStatus(response.status, "Restoring from the trash bin");
            }
            return response.status < 300 && single(collection, true, file) != null;
        } catch (DavException e) {
            if (onlyThisPlace(e)) {
                return false;
            }
            throw e;
        }
    }

    private boolean elsewhere(List<String> others, String kind, String file, String uid) throws IOException {
        boolean calendar = KIND_CALENDAR.equals(kind);
        for (String other : others) {
            URI collection = URI.create(other);
            try {
                DavSyncEngine.Item same = single(collection, calendar, file);
                if (same != null && same.damage.isEmpty()) {
                    return true;
                }
                if (calendar && !uid.isEmpty()) {
                    for (DavXml.Entry entry : report(collection, 1, "<c:calendar-query" + NAMESPACES
                            + "><d:prop><d:getetag/><c:calendar-data/></d:prop><c:filter>"
                            + "<c:comp-filter name=\"VCALENDAR\"><c:comp-filter name=\"VEVENT\">"
                            + "<c:prop-filter name=\"UID\"><c:text-match collation=\"i;octet\">"
                            + DavXml.escape(uid) + "</c:text-match></c:prop-filter></c:comp-filter>"
                            + "</c:comp-filter></c:filter></c:calendar-query>", "Looking for a moved event")) {
                        if (holds(entry, uid)) {
                            return true;
                        }
                    }
                }
            } catch (DavException e) {
                if (!onlyThisPlace(e)) {
                    throw e;
                }
            }
        }
        return false;
    }

    /** Whether it is the event with this ID. Servers also find those that merely contain it. */
    private static boolean holds(DavXml.Entry entry, String uid) {
        DavXml.Node data = entry.found.get(CALENDAR_DATA);
        try {
            for (ContentLines.Block event : ContentLines.parse(data == null ? "" : data.text, "VCALENDAR")
                    .root.blocks("VEVENT")) {
                ContentLines.Line line = event.line("UID");
                if (line != null && line.text().trim().equals(uid)) {
                    return true;
                }
            }
        } catch (ContentLines.DamagedException ignored) {
            // Then it isn't the one that was read without trouble before.
        }
        return false;
    }

    /** Whether a failure only means that there is nothing to be found in this place. */
    private static boolean onlyThisPlace(DavException e) {
        return e.kind != DavException.SIGN_IN && e.status != 0 && e.status != 429 && e.status != 503
                || e.kind == DavException.TOO_LARGE;
    }

    /** Whether a failure says something about the item asked for, and not about the server. */
    private static boolean onlyThisItem(DavException e) {
        return e.kind == DavException.PROTOCOL || e.kind == DavException.TOO_LARGE || e.status == 500;
    }

    private List<DavXml.Entry> propfind(URI uri, int depth, String body, String what) throws IOException {
        return DavXml.multistatus(http.request("PROPFIND", uri, xmlHeaders(depth), body,
                DavHttp.MAX_LIST_BYTES, true, true), what);
    }

    private List<DavXml.Entry> report(URI uri, int depth, String body, String what) throws IOException {
        return DavXml.multistatus(http.request("REPORT", uri, xmlHeaders(depth), body,
                DavHttp.MAX_LIST_BYTES, true, true), what);
    }

    private static Map<String, String> xmlHeaders(int depth) {
        return DavHttp.headers("Depth", String.format(Locale.US, "%d", depth),
                "Content-Type", "application/xml; charset=utf-8", "Accept", "application/xml, text/xml");
    }
}
