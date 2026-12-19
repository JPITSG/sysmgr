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
 * Asks a CalDAV and CardDAV server what it has. This version only ever reads: there is no request
 * in here that could change anything on the server.
 */
final class DavClient implements DavSyncEngine.Server, Closeable {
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

    @Override
    public Map<String, String> tags(String uri, String kind) throws IOException {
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

    @Override
    public int batchSize(String kind) {
        return KIND_CALENDAR.equals(kind) ? EVENTS_PER_REQUEST : CONTACTS_PER_REQUEST;
    }

    @Override
    public Map<String, DavSyncEngine.Item> fetch(String uri, String kind, List<String> files) throws IOException {
        URI collection = URI.create(uri);
        boolean calendar = KIND_CALENDAR.equals(kind);
        if (!calendar && storedOriginals) {
            Map<String, DavSyncEngine.Item> out = new LinkedHashMap<>();
            for (String file : files) {
                DavSyncEngine.Item item = storedContact(collection, file);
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
    private DavSyncEngine.Item storedContact(URI collection, String file) throws IOException {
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
            return raw(collection, file, "text/vcard");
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
            return raw(collection, file, calendar ? "text/calendar" : "text/vcard");
        }
    }

    /** The plain file, for items the server can't wrap into a list. */
    private DavSyncEngine.Item raw(URI collection, String file, String type) throws IOException {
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
        if (response.status == 401 || response.status == 429 || response.status == 503) {
            throw error;
        }
        return DavSyncEngine.Item.damaged("the server answers " + response.status);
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
