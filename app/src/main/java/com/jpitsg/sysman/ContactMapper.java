package com.jpitsg.sysman;

import android.provider.ContactsContract.CommonDataKinds.Email;
import android.provider.ContactsContract.CommonDataKinds.Event;
import android.provider.ContactsContract.CommonDataKinds.Im;
import android.provider.ContactsContract.CommonDataKinds.Nickname;
import android.provider.ContactsContract.CommonDataKinds.Note;
import android.provider.ContactsContract.CommonDataKinds.Organization;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.ContactsContract.CommonDataKinds.Relation;
import android.provider.ContactsContract.CommonDataKinds.StructuredName;
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal;
import android.provider.ContactsContract.CommonDataKinds.Website;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Translates a contact as the server stores it (vCard 3.0 or 4.0) into the rows Android's contacts
 * keep, and tells which details differ between two states of it. Works like {@link EventMapper}; the
 * way back is in {@link ContactWriter}.
 */
final class ContactMapper implements DavFormat<ContactMapper.Contact> {
    /** Raised whenever the translation changes, so that every contact is fetched and written again. */
    static final int VERSION = 2;

    static final String NAME = "name";
    static final String PHOTO = "photo";
    static final String LABELS = "labels";

    /** The kinds of details, each with the columns that make it up. The last two columns are type and label. */
    static final String[][] KINDS = {
            {Nickname.CONTENT_ITEM_TYPE, "nickname", Nickname.NAME},
            {Organization.CONTENT_ITEM_TYPE, "company", Organization.COMPANY, Organization.DEPARTMENT, Organization.TITLE},
            {Phone.CONTENT_ITEM_TYPE, "phones", Phone.NUMBER, Phone.TYPE, Phone.LABEL},
            {Email.CONTENT_ITEM_TYPE, "emails", Email.ADDRESS, Email.TYPE, Email.LABEL},
            {StructuredPostal.CONTENT_ITEM_TYPE, "addresses", StructuredPostal.POBOX, StructuredPostal.NEIGHBORHOOD,
                    StructuredPostal.STREET, StructuredPostal.CITY, StructuredPostal.REGION,
                    StructuredPostal.POSTCODE, StructuredPostal.COUNTRY, StructuredPostal.TYPE, StructuredPostal.LABEL},
            {Website.CONTENT_ITEM_TYPE, "websites", Website.URL, Website.TYPE, Website.LABEL},
            {Im.CONTENT_ITEM_TYPE, "chat", Im.DATA, Im.PROTOCOL, Im.CUSTOM_PROTOCOL},
            {Event.CONTENT_ITEM_TYPE, "dates", Event.START_DATE, Event.TYPE, Event.LABEL},
            {Relation.CONTENT_ITEM_TYPE, "relations", Relation.NAME, Relation.TYPE, Relation.LABEL},
            {Note.CONTENT_ITEM_TYPE, "notes", Note.NOTE}};
    static final String[] NAME_COLUMNS = {StructuredName.FAMILY_NAME, StructuredName.GIVEN_NAME,
            StructuredName.MIDDLE_NAME, StructuredName.PREFIX, StructuredName.SUFFIX};
    static final String[] PHONETIC_COLUMNS = {StructuredName.PHONETIC_FAMILY_NAME,
            StructuredName.PHONETIC_GIVEN_NAME, StructuredName.PHONETIC_MIDDLE_NAME};
    static final String[] PHONETIC_LINES = {"X-PHONETIC-LAST-NAME", "X-PHONETIC-FIRST-NAME",
            "X-PHONETIC-MIDDLE-NAME"};
    static final String[] ADDRESS_COLUMNS = {StructuredPostal.POBOX, StructuredPostal.NEIGHBORHOOD,
            StructuredPostal.STREET, StructuredPostal.CITY, StructuredPostal.REGION, StructuredPostal.POSTCODE,
            StructuredPostal.COUNTRY};

    static final String[] RELATIONS = {"", "assistant", "brother", "child", "domestic partner", "father",
            "friend", "manager", "mother", "parent", "partner", "referred by", "relative", "sister", "spouse"};
    static final String[] CHAT_SCHEMES = {"aim", "msnim", "ymsgr", "skype", "qq", "gtalk", "icq", "xmpp"};
    private static final String[] CHAT_NAMES = {"aim", "msn", "yahoo", "skype", "qq", "google talk", "icq", "jabber"};

    /** One detail of a contact: a phone number, an address, a note. */
    static final class Row {
        final String mimeType;
        final Map<String, Object> values = new LinkedHashMap<>();

        Row(String mimeType) {
            this.mimeType = mimeType;
        }

        Row put(String column, Object value) {
            values.put(column, value instanceof String && ((String) value).isEmpty() ? null : value);
            return this;
        }

        String string(String column) {
            Object value = values.get(column);
            return value == null ? "" : value.toString();
        }

        int number(String column) {
            Object value = values.get(column);
            return value instanceof Number ? ((Number) value).intValue() : 0;
        }
    }

    static final class Contact {
        final List<Row> rows = new ArrayList<>();
        final Set<String> labels = new LinkedHashSet<>();
        byte[] photo;
        /**
         * Tells one photo from another on the phone, where the original bytes aren't kept. "" for a
         * contact that comes from the server.
         */
        String photoKey = "";

        Row name() {
            for (Row row : rows) {
                if (row.mimeType.equals(StructuredName.CONTENT_ITEM_TYPE)) {
                    return row;
                }
            }
            return null;
        }

        List<Row> rows(String mimeType) {
            List<Row> out = new ArrayList<>();
            for (Row row : rows) {
                if (row.mimeType.equals(mimeType)) {
                    out.add(row);
                }
            }
            return out;
        }
    }

    /** A detail together with the line it came from; the second line is a company's job title. */
    static final class Entry {
        final Row row;
        final ContentLines.Line line;
        final ContentLines.Line title;

        Entry(Row row, ContentLines.Line line, ContentLines.Line title) {
            this.row = row;
            this.line = line;
            this.title = title;
        }
    }

    /** The columns to read and write for one kind of detail. */
    static String[] columns(String mimeType) {
        if (mimeType.equals(StructuredName.CONTENT_ITEM_TYPE)) {
            List<String> out = new ArrayList<>(Arrays.asList(NAME_COLUMNS));
            out.add(StructuredName.DISPLAY_NAME);
            out.addAll(Arrays.asList(PHONETIC_COLUMNS));
            return out.toArray(new String[0]);
        }
        for (String[] kind : KINDS) {
            if (kind[0].equals(mimeType)) {
                return Arrays.copyOfRange(kind, 2, kind.length);
            }
        }
        return null;
    }

    @Override
    public int version() {
        return VERSION;
    }

    // ------------------------------------------------------------
    //  From the server to the phone
    // ------------------------------------------------------------

    static ContentLines.Document parse(String text) throws ContentLines.DamagedException {
        return ContentLines.parse(text, "VCARD");
    }

    /** Some programs store a group of contacts as a card of its own. That isn't a person. */
    static boolean isGroup(ContentLines.Document document) {
        ContentLines.Line kind = document.root.line("KIND");
        ContentLines.Line apple = document.root.line("X-ADDRESSBOOKSERVER-KIND");
        return kind != null && kind.value().trim().equalsIgnoreCase("group")
                || apple != null && apple.value().trim().equalsIgnoreCase("group");
    }

    @Override
    public Contact toPhone(String text) throws ContentLines.DamagedException {
        return toPhone(parse(text));
    }

    static Contact toPhone(ContentLines.Document document) throws ContentLines.DamagedException {
        try {
            Contact contact = new Contact();
            ContentLines.Block card = document.root;
            List<Entry> entries = entries(card);
            contact.rows.add(name(card, entries));
            for (Entry entry : entries) {
                contact.rows.add(entry.row);
            }
            contact.labels.addAll(labels(card));
            contact.photo = photo(card);
            return contact;
        } catch (RuntimeException e) {
            throw new ContentLines.DamagedException("a detail can't be read");
        }
    }

    static String text(ContentLines.Line line) {
        if (line == null) {
            return "";
        }
        if (line.paramList("ENCODING").contains("quoted-printable")
                || line.paramList("TYPE").contains("quoted-printable")) {
            return ContentLines.decodeQuotedPrintable(line.value()).trim();
        }
        return line.text().trim();
    }

    private static List<String> components(ContentLines.Line line, String separator) {
        List<String> out = new ArrayList<>();
        if (line != null) {
            boolean encoded = line.paramList("ENCODING").contains("quoted-printable")
                    || line.paramList("TYPE").contains("quoted-printable");
            for (String part : ContentLines.split(line.value(), ';')) {
                if (encoded) {
                    out.add(ContentLines.decodeQuotedPrintable(part).trim());
                    continue;
                }
                List<String> values = new ArrayList<>();
                for (String value : ContentLines.split(part, ',')) {
                    if (!value.trim().isEmpty()) {
                        values.add(ContentLines.unescape(value).trim());
                    }
                }
                StringBuilder joined = new StringBuilder();
                for (String value : values) {
                    joined.append(joined.length() == 0 ? "" : separator).append(value);
                }
                out.add(joined.toString());
            }
        }
        return out;
    }

    private static Row name(ContentLines.Block card, List<Entry> entries) {
        Row row = new Row(StructuredName.CONTENT_ITEM_TYPE);
        List<String> parts = components(card.line("N"), " ");
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < NAME_COLUMNS.length; i++) {
            row.put(NAME_COLUMNS[i], i < parts.size() ? parts.get(i) : null);
        }
        // Prefix, given, middle, family, suffix.
        for (int i : new int[]{3, 1, 2, 0, 4}) {
            String part = i < parts.size() ? parts.get(i) : "";
            if (!part.isEmpty()) {
                joined.append(joined.length() == 0 ? "" : " ").append(part);
            }
        }
        String shown = text(card.line("FN"));
        if (shown.isEmpty()) {
            shown = joined.toString();
        }
        if (shown.isEmpty()) {
            List<Row> rows = new ArrayList<>();
            for (Entry entry : entries) {
                rows.add(entry.row);
            }
            shown = insteadOfName(rows);
        }
        row.put(StructuredName.DISPLAY_NAME, shown);
        for (int i = 0; i < PHONETIC_LINES.length; i++) {
            row.put(PHONETIC_COLUMNS[i], text(card.line(PHONETIC_LINES[i])));
        }
        return row;
    }

    /** Someone without a name: better the company or an address than nothing at all. */
    static String insteadOfName(List<Row> rows) {
        for (String[] kind : KINDS) {
            for (Row row : rows) {
                String text = ContentLines.clean(row.string(kind[2])).replace('\n', ' ').trim();
                if (row.mimeType.equals(kind[0]) && !text.isEmpty()) {
                    return text;
                }
            }
        }
        return "";
    }

    static List<Entry> entries(ContentLines.Block card) {
        List<Entry> out = new ArrayList<>();
        for (ContentLines.Line line : card.lines("NICKNAME")) {
            List<String> names = components(line, ", ");
            add(out, new Row(Nickname.CONTENT_ITEM_TYPE).put(Nickname.NAME, names.get(0)), line, names.get(0));
        }
        List<ContentLines.Line> companies = card.lines("ORG");
        List<ContentLines.Line> titles = card.lines("TITLE");
        for (int i = 0; i < Math.max(companies.size(), titles.size()); i++) {
            ContentLines.Line company = i < companies.size() ? companies.get(i) : null;
            ContentLines.Line title = i < titles.size() ? titles.get(i) : null;
            Row row = company(company, title);
            if (!row.string(Organization.COMPANY).isEmpty() || !row.string(Organization.DEPARTMENT).isEmpty()
                    || !row.string(Organization.TITLE).isEmpty()) {
                out.add(new Entry(row, company, title));
            }
        }
        for (ContentLines.Line line : card.lines("TEL")) {
            String number = text(line);
            if (number.regionMatches(true, 0, "tel:", 0, 4)) {
                number = number.substring(4);
            }
            add(out, typed(card, line, Phone.CONTENT_ITEM_TYPE, Phone.NUMBER, number), line, number);
        }
        for (ContentLines.Line line : card.lines("EMAIL")) {
            add(out, typed(card, line, Email.CONTENT_ITEM_TYPE, Email.ADDRESS, text(line)), line, text(line));
        }
        for (ContentLines.Line line : card.lines("ADR")) {
            List<String> parts = components(line, ", ");
            Row row = typed(card, line, StructuredPostal.CONTENT_ITEM_TYPE, null, null);
            boolean any = false;
            for (int i = 0; i < ADDRESS_COLUMNS.length; i++) {
                row.put(ADDRESS_COLUMNS[i], i < parts.size() ? parts.get(i) : null);
                any |= !row.string(ADDRESS_COLUMNS[i]).isEmpty();
            }
            add(out, row, line, any ? "x" : "");
        }
        for (ContentLines.Line line : card.lines("URL")) {
            add(out, typed(card, line, Website.CONTENT_ITEM_TYPE, Website.URL, text(line)), line, text(line));
        }
        for (ContentLines.Line line : card.lines("IMPP")) {
            add(out, chat(line), line, chat(line).string(Im.DATA));
        }
        for (ContentLines.Line line : card.lines()) {
            boolean birthday = line.name.equals("BDAY");
            boolean anniversary = line.name.equals("ANNIVERSARY") || line.name.equals("X-ANNIVERSARY");
            if (birthday || anniversary || line.name.equals("X-ABDATE")) {
                String date = date(text(line), line.param("X-APPLE-OMIT-YEAR"));
                Row row = birthday ? new Row(Event.CONTENT_ITEM_TYPE).put(Event.TYPE, Event.TYPE_BIRTHDAY)
                        : anniversary ? new Row(Event.CONTENT_ITEM_TYPE).put(Event.TYPE, Event.TYPE_ANNIVERSARY)
                        : occasion(label(card, line));
                add(out, row.put(Event.START_DATE, date), line, date);
            }
        }
        for (ContentLines.Line line : card.lines()) {
            boolean apple = line.name.equals("X-ABRELATEDNAMES");
            String name = text(line);
            if (apple || line.name.equals("RELATED") && !name.matches("(?i)[a-z][a-z0-9+.-]*:\\S+")) {
                add(out, relation(line.paramList("TYPE"), label(card, line), name), line, name);
            }
        }
        for (ContentLines.Line line : card.lines("NOTE")) {
            add(out, new Row(Note.CONTENT_ITEM_TYPE).put(Note.NOTE, text(line)), line, text(line));
        }
        return out;
    }

    static Row company(ContentLines.Line company, ContentLines.Line title) {
        List<String> units = components(company, ", ");
        StringBuilder department = new StringBuilder();
        for (int i = 1; i < units.size(); i++) {
            if (!units.get(i).isEmpty()) {
                department.append(department.length() == 0 ? "" : ", ").append(units.get(i));
            }
        }
        return new Row(Organization.CONTENT_ITEM_TYPE)
                .put(Organization.COMPANY, units.isEmpty() ? null : units.get(0))
                .put(Organization.DEPARTMENT, department.toString())
                .put(Organization.TITLE, text(title));
    }

    private static void add(List<Entry> out, Row row, ContentLines.Line line, String content) {
        if (!content.isEmpty()) {
            out.add(new Entry(row, line, null));
        }
    }

    /** A date of which only the name is known. */
    private static Row occasion(String label) {
        boolean custom = !label.isEmpty() && !label.equalsIgnoreCase("anniversary")
                && !label.equalsIgnoreCase("other");
        return new Row(Event.CONTENT_ITEM_TYPE).put(Event.TYPE, label.equalsIgnoreCase("anniversary")
                ? Event.TYPE_ANNIVERSARY : custom ? Event.TYPE_CUSTOM : Event.TYPE_OTHER)
                .put(Event.LABEL, custom ? label : null);
    }

    /** The name the user gave a detail, which Apple and others keep in a line beside it. */
    static String label(ContentLines.Block card, ContentLines.Line line) {
        if (line.group().isEmpty()) {
            return "";
        }
        for (ContentLines.Line label : card.lines("X-ABLABEL")) {
            if (label.group().equalsIgnoreCase(line.group())) {
                String text = text(label);
                return text.startsWith("_$!<") && text.endsWith(">!$_") ? text.substring(4, text.length() - 4) : text;
            }
        }
        return "";
    }

    /** Words that qualify a detail without naming a place for it. */
    static final List<String> SIDE_WORDS = Arrays.asList("pref", "voice", "msg", "text", "video", "internet",
            "x400", "dom", "intl", "postal", "parcel", "bbs", "modem", "pcs", "other", "quoted-printable", "x-other",
            "sms");

    private static Row typed(ContentLines.Block card, ContentLines.Line line, String mimeType, String column,
                             String value) {
        Row row = new Row(mimeType);
        if (column != null) {
            row.put(column, value);
        }
        return typed(row, line.paramList("TYPE"), label(card, line));
    }

    /** Gives a row the type that some words and a name of the user's own stand for. */
    private static Row typed(Row row, List<String> words, String label) {
        String mimeType = row.mimeType;
        if (!label.isEmpty()) {
            String known = label.toLowerCase(Locale.US);
            words = new ArrayList<>(words);
            if (wordsOf(mimeType, type(mimeType, Arrays.asList(known))).length > 0 || known.equals("other")) {
                words.add(known);
                label = "";
            }
        }
        int type = type(mimeType, words);
        if (label.isEmpty() && type == otherType(mimeType)) {
            for (String word : words) {
                if (!SIDE_WORDS.contains(word)) {
                    label = word;
                }
            }
        }
        // The columns for type and label are the same ones for every kind.
        row.put(Phone.TYPE, label.isEmpty() ? type : Phone.TYPE_CUSTOM);
        row.put(Phone.LABEL, label);
        return row;
    }

    private static int otherType(String mimeType) {
        return mimeType.equals(Phone.CONTENT_ITEM_TYPE) ? Phone.TYPE_OTHER
                : mimeType.equals(Website.CONTENT_ITEM_TYPE) ? Website.TYPE_OTHER
                : mimeType.equals(Email.CONTENT_ITEM_TYPE) ? Email.TYPE_OTHER : StructuredPostal.TYPE_OTHER;
    }

    static int type(String mimeType, List<String> words) {
        boolean home = words.contains("home");
        boolean work = words.contains("work");
        if (mimeType.equals(Phone.CONTENT_ITEM_TYPE)) {
            boolean mobile = words.contains("cell") || words.contains("mobile") || words.contains("iphone");
            if (words.contains("fax") || words.contains("home fax") || words.contains("work fax")) {
                return home || words.contains("home fax") ? Phone.TYPE_FAX_HOME
                        : work || words.contains("work fax") ? Phone.TYPE_FAX_WORK : Phone.TYPE_OTHER_FAX;
            }
            if (words.contains("pager")) {
                return work ? Phone.TYPE_WORK_PAGER : Phone.TYPE_PAGER;
            }
            return mobile ? work ? Phone.TYPE_WORK_MOBILE : Phone.TYPE_MOBILE
                    : words.contains("car") ? Phone.TYPE_CAR : words.contains("isdn") ? Phone.TYPE_ISDN
                    : words.contains("main") ? Phone.TYPE_MAIN : words.contains("textphone") ? Phone.TYPE_TTY_TDD
                    : home ? Phone.TYPE_HOME : work ? Phone.TYPE_WORK : Phone.TYPE_OTHER;
        }
        if (mimeType.equals(Website.CONTENT_ITEM_TYPE)) {
            return home ? Website.TYPE_HOME : work ? Website.TYPE_WORK : Website.TYPE_OTHER;
        }
        if (mimeType.equals(Email.CONTENT_ITEM_TYPE)) {
            return home ? Email.TYPE_HOME : work ? Email.TYPE_WORK
                    : words.contains("cell") ? Email.TYPE_MOBILE : Email.TYPE_OTHER;
        }
        return home ? StructuredPostal.TYPE_HOME : work ? StructuredPostal.TYPE_WORK : StructuredPostal.TYPE_OTHER;
    }

    /** The words that stand for a type; empty for "other". */
    static String[] wordsOf(String mimeType, int type) {
        String words = "";
        if (mimeType.equals(Phone.CONTENT_ITEM_TYPE)) {
            words = type == Phone.TYPE_HOME ? "home" : type == Phone.TYPE_WORK ? "work"
                    : type == Phone.TYPE_MOBILE ? "cell" : type == Phone.TYPE_WORK_MOBILE ? "work,cell"
                    : type == Phone.TYPE_FAX_HOME ? "home,fax" : type == Phone.TYPE_FAX_WORK ? "work,fax"
                    : type == Phone.TYPE_OTHER_FAX ? "fax" : type == Phone.TYPE_PAGER ? "pager"
                    : type == Phone.TYPE_WORK_PAGER ? "work,pager" : type == Phone.TYPE_CAR ? "car"
                    : type == Phone.TYPE_ISDN ? "isdn" : type == Phone.TYPE_MAIN ? "main"
                    : type == Phone.TYPE_TTY_TDD ? "textphone" : "";
        } else if (mimeType.equals(Website.CONTENT_ITEM_TYPE)) {
            words = type == Website.TYPE_HOME ? "home" : type == Website.TYPE_WORK ? "work" : "";
        } else if (mimeType.equals(Email.CONTENT_ITEM_TYPE)) {
            words = type == Email.TYPE_HOME ? "home" : type == Email.TYPE_WORK ? "work"
                    : type == Email.TYPE_MOBILE ? "cell" : "";
        } else {
            words = type == StructuredPostal.TYPE_HOME ? "home" : type == StructuredPostal.TYPE_WORK ? "work" : "";
        }
        return words.isEmpty() ? new String[0] : words.split(",");
    }

    private static Row chat(ContentLines.Line line) {
        String value = text(line);
        int colon = value.indexOf(':');
        String service = line.param("X-SERVICE-TYPE");
        String scheme = colon > 0 ? value.substring(0, colon).toLowerCase(Locale.US) : "";
        String name = colon > 0 ? value.substring(colon + 1) : value;
        while (name.startsWith("/")) {
            name = name.substring(1);
        }
        if (service.isEmpty() && (scheme.isEmpty() || scheme.equals("x-apple"))) {
            for (String word : line.paramList("TYPE")) {
                if (!SIDE_WORDS.contains(word) && !word.equals("home") && !word.equals("work")) {
                    service = word;
                }
            }
        }
        int protocol = Im.PROTOCOL_CUSTOM;
        for (int i = 0; i < CHAT_SCHEMES.length; i++) {
            if (CHAT_SCHEMES[i].equals(scheme) && (service.isEmpty() || service.equalsIgnoreCase(CHAT_NAMES[i]))
                    || scheme.isEmpty() && service.equalsIgnoreCase(CHAT_NAMES[i])) {
                protocol = i;
            }
        }
        Row row = new Row(Im.CONTENT_ITEM_TYPE).put(Im.DATA, name).put(Im.PROTOCOL, protocol);
        return row.put(Im.CUSTOM_PROTOCOL, protocol >= 0 ? null
                : !service.isEmpty() ? service : scheme.isEmpty() ? "Chat" : scheme);
    }

    private static Row relation(List<String> types, String label, String name) {
        Row row = new Row(Relation.CONTENT_ITEM_TYPE).put(Relation.NAME, name);
        List<String> words = new ArrayList<>(types);
        if (!label.isEmpty()) {
            words.add(0, label.toLowerCase(Locale.US));
        }
        for (String word : words) {
            for (int i = 1; i < RELATIONS.length; i++) {
                if (RELATIONS[i].equals(word)) {
                    return row.put(Relation.TYPE, i).put(Relation.LABEL, null);
                }
            }
        }
        String custom = label;
        for (String word : words) {
            if (custom.isEmpty() && !SIDE_WORDS.contains(word)) {
                custom = word;
            }
        }
        return row.put(Relation.TYPE, Relation.TYPE_CUSTOM).put(Relation.LABEL, custom.isEmpty() ? "Other" : custom);
    }

    /** "1985-04-12", "--04-12" without a year, or the text as it is when it is no such date. */
    private static String date(String value, String omittedYear) {
        int split = dateLength(value);
        if (split == 0) {
            return value;
        }
        String digits = value.substring(0, split).replace("-", "");
        if (digits.length() == 4) {
            return "--" + digits.substring(0, 2) + "-" + digits.substring(2);
        }
        String year = digits.substring(0, 4);
        String day = digits.substring(4, 6) + "-" + digits.substring(6);
        return year.equals(omittedYear) ? "--" + day : year + "-" + day;
    }

    /** How much of a value is the date itself; a time may follow. 0 when it isn't a date. */
    static int dateLength(String value) {
        for (String form : new String[]{"[0-9]{4}-[0-9]{2}-[0-9]{2}", "[0-9]{8}", "--[0-9]{2}-[0-9]{2}", "--[0-9]{4}"}) {
            java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(form + "(T.*)?").matcher(value);
            if (matcher.matches()) {
                return matcher.group(1) == null ? value.length() : matcher.start(1);
            }
        }
        return 0;
    }

    private static Set<String> labels(ContentLines.Block card) {
        Set<String> out = new LinkedHashSet<>();
        for (ContentLines.Line line : card.lines("CATEGORIES")) {
            for (String part : ContentLines.split(line.value(), ',')) {
                String label = ContentLines.unescape(part).trim();
                if (!label.isEmpty()) {
                    out.add(label);
                }
            }
        }
        return out;
    }

    private static byte[] photo(ContentLines.Block card) {
        for (ContentLines.Line line : card.lines("PHOTO")) {
            byte[] photo = photo(line);
            if (photo != null) {
                return photo;
            }
        }
        return null;
    }

    /** The picture, when the line contains it. One that is only linked to is never fetched. */
    static byte[] photo(ContentLines.Line line) {
        String value = line.value().trim();
        String encoded;
        if (value.regionMatches(true, 0, "data:", 0, 5)) {
            int comma = value.indexOf(',');
            encoded = comma > 0 && value.substring(0, comma).toLowerCase(Locale.US).contains("base64")
                    ? value.substring(comma + 1) : "";
        } else {
            List<String> encoding = line.paramList("ENCODING");
            encoded = encoding.contains("b") || encoding.contains("base64")
                    || line.paramList("TYPE").contains("base64") ? value : "";
        }
        if (!encoded.isEmpty()) {
            try {
                byte[] photo = Base64.getMimeDecoder().decode(encoded.replace("\\", ""));
                return photo.length > 0 ? photo : null;
            } catch (IllegalArgumentException ignored) {
                // Damaged; the contact is shown without it.
            }
        }
        return null;
    }

    // ------------------------------------------------------------
    //  What the phone has, however it happens to store it
    // ------------------------------------------------------------

    /** Types Android has a word for and other programs don't. They travel as the user's own. */
    private static final String[] PHONE_NAMES = {"", "", "", "", "", "", "", "", "Callback", "", "Company main",
            "", "", "", "Radio", "Telex", "", "", "", "Assistant", "MMS"};
    private static final String[] WEBSITE_NAMES = {"", "", "Blog", "Profile", "", "", "FTP"};

    /**
     * A detail in the form it would come back in from the server, or null when there is nothing in
     * it. Contacts apps differ in what they leave behind: empty rows, spaces, types without a name.
     */
    static Row plain(Row row) {
        String kind = row.mimeType;
        Row out = new Row(kind);
        boolean any = false;
        for (String column : columns(kind)) {
            Object value = row.values.get(column);
            if (value instanceof String) {
                value = ContentLines.clean((String) value).trim();
            }
            out.put(column, value);
        }
        if (kind.equals(StructuredPostal.CONTENT_ITEM_TYPE)) {
            for (String column : ADDRESS_COLUMNS) {
                any |= !out.string(column).isEmpty();
            }
        } else if (kind.equals(Organization.CONTENT_ITEM_TYPE)) {
            any = !(out.string(Organization.COMPANY) + out.string(Organization.DEPARTMENT)
                    + out.string(Organization.TITLE)).isEmpty();
        } else {
            any = !out.string(columns(kind)[0]).isEmpty();
        }
        if (!any || kind.equals(Nickname.CONTENT_ITEM_TYPE) || kind.equals(Note.CONTENT_ITEM_TYPE)
                || kind.equals(Organization.CONTENT_ITEM_TYPE)) {
            return any ? out : null;
        }
        if (kind.equals(Im.CONTENT_ITEM_TYPE)) {
            int protocol = row.values.get(Im.PROTOCOL) == null ? Im.PROTOCOL_CUSTOM : row.number(Im.PROTOCOL);
            if (protocol < 0 || protocol >= CHAT_SCHEMES.length) {
                String service = out.string(Im.CUSTOM_PROTOCOL);
                for (int i = 0; i < CHAT_NAMES.length; i++) {
                    protocol = service.equalsIgnoreCase(CHAT_NAMES[i]) ? i : protocol;
                }
            }
            boolean known = protocol >= 0 && protocol < CHAT_SCHEMES.length;
            return out.put(Im.PROTOCOL, known ? protocol : Im.PROTOCOL_CUSTOM).put(Im.CUSTOM_PROTOCOL, known ? null
                    : out.string(Im.CUSTOM_PROTOCOL).isEmpty() ? "Chat" : out.string(Im.CUSTOM_PROTOCOL));
        }
        int type = row.number(Phone.TYPE);
        String label = type == Phone.TYPE_CUSTOM ? out.string(Phone.LABEL) : "";
        if (kind.equals(Event.CONTENT_ITEM_TYPE)) {
            String date = date(out.string(Event.START_DATE), "");
            Row typed = type == Event.TYPE_BIRTHDAY || type == Event.TYPE_ANNIVERSARY
                    ? out.put(Event.LABEL, null) : occasion(label);
            return new Row(kind).put(Event.START_DATE, date).put(Event.TYPE, typed.values.get(Event.TYPE))
                    .put(Event.LABEL, typed.string(Event.LABEL));
        }
        if (kind.equals(Relation.CONTENT_ITEM_TYPE)) {
            String known = type > 0 && type < RELATIONS.length ? RELATIONS[type] : label;
            return relation(new ArrayList<String>(), known, out.string(Relation.NAME));
        }
        String[] names = kind.equals(Phone.CONTENT_ITEM_TYPE) ? PHONE_NAMES
                : kind.equals(Website.CONTENT_ITEM_TYPE) ? WEBSITE_NAMES : new String[0];
        if (type > 0 && type < names.length && !names[type].isEmpty()) {
            label = names[type];
        }
        // The same way the words of a vCard are understood.
        Row typed = typed(new Row(kind), label.isEmpty() ? Arrays.asList(wordsOf(kind, type))
                : new ArrayList<String>(), label);
        return out.put(Phone.TYPE, typed.values.get(Phone.TYPE)).put(Phone.LABEL, typed.string(Phone.LABEL));
    }

    /** The details of one kind that say something. */
    static List<Row> plainRows(Contact contact, String mimeType) {
        List<Row> out = new ArrayList<>();
        for (Row row : contact.rows(mimeType)) {
            Row plain = plain(row);
            if (plain != null) {
                out.add(plain);
            }
        }
        return out;
    }

    /** A contact's name; one without any goes by whatever else is known. */
    static Row plainName(Contact contact) {
        Row row = contact.name();
        Row out = new Row(StructuredName.CONTENT_ITEM_TYPE);
        for (String column : columns(StructuredName.CONTENT_ITEM_TYPE)) {
            out.put(column, row == null ? null : ContentLines.clean(row.string(column)).replace('\n', ' ').trim());
        }
        if (out.string(StructuredName.DISPLAY_NAME).isEmpty()) {
            out.put(StructuredName.DISPLAY_NAME, insteadOfName(contact.rows));
        }
        return out;
    }

    static Set<String> plainLabels(Contact contact) {
        Set<String> out = new LinkedHashSet<>();
        for (String label : contact.labels) {
            String plain = ContentLines.clean(label).replace('\n', ' ').trim();
            if (!plain.isEmpty()) {
                out.add(plain);
            }
        }
        return out;
    }

    static String key(Row row) {
        StringBuilder out = new StringBuilder();
        for (String column : columns(row.mimeType)) {
            out.append(row.string(column)).append('\u0001');
        }
        return out.toString();
    }

    /** What a contact says about one group of details. The order within it doesn't count. */
    static String content(Contact contact, String group) {
        if (group.equals(NAME)) {
            return key(plainName(contact));
        } else if (group.equals(LABELS)) {
            return new TreeSet<>(plainLabels(contact)).toString();
        } else if (group.equals(PHOTO)) {
            return !contact.photoKey.isEmpty() ? contact.photoKey
                    : contact.photo == null ? "" : Fingerprint.hash(contact.photo);
        }
        List<String> out = new ArrayList<>();
        for (String[] kind : KINDS) {
            if (kind[1].equals(group)) {
                for (Row row : plainRows(contact, kind[0])) {
                    out.add(key(row));
                }
            }
        }
        Collections.sort(out);
        return out.toString();
    }

    // ------------------------------------------------------------
    //  Comparing
    // ------------------------------------------------------------

    static List<String> groups() {
        List<String> out = new ArrayList<>();
        out.add(NAME);
        for (String[] kind : KINDS) {
            out.add(kind[1]);
        }
        out.add(LABELS);
        out.add(PHOTO);
        return out;
    }

    @Override
    public Fingerprint fingerprint(Contact contact) {
        Fingerprint out = new Fingerprint(VERSION);
        for (String group : groups()) {
            out.put(group, content(contact, group));
        }
        return out;
    }

    @Override
    public Set<String> changes(Fingerprint before, Contact now) {
        List<String> differences = before.differences(fingerprint(now));
        if (differences == null) {
            return null;
        }
        // What isn't known from before doesn't count as changed.
        Set<String> out = new LinkedHashSet<>(differences);
        out.retainAll(before.groups());
        return out;
    }

    /** Whether two contacts say the same in a group of details, as far as can be told. */
    static boolean same(Contact phone, Contact server, String group) {
        if (content(phone, group).equals(content(server, group))) {
            return true;
        }
        if (!group.equals(NAME)) {
            return false;
        }
        // Where the card has no separate parts of a name, Android makes them up from the whole.
        Row mine = plainName(phone);
        Row theirs = plainName(server);
        for (String column : NAME_COLUMNS) {
            if (!theirs.string(column).isEmpty()) {
                return false;
            }
        }
        for (String column : PHONETIC_COLUMNS) {
            if (!theirs.string(column).equals(mine.string(column))) {
                return false;
            }
        }
        return mine.string(StructuredName.DISPLAY_NAME).equals(theirs.string(StructuredName.DISPLAY_NAME));
    }

    @Override
    public Set<String> unsaved(Set<String> details, Contact phone, Contact server) {
        Set<String> out = new LinkedHashSet<>();
        for (String detail : details) {
            if (server == null || !same(phone, server, detail)) {
                out.add(detail);
            }
        }
        return out;
    }

    @Override
    public Set<String> answered(Set<String> details, Set<String> edits) {
        Set<String> out = new LinkedHashSet<>(details);
        out.retainAll(edits);
        return out;
    }

    @Override
    public Set<String> named(Set<String> details, Contact other, Contact phone) {
        return details;
    }

    @Override
    public Set<String> differing(Set<String> details, Contact other, Contact phone) {
        Set<String> out = unsaved(details, other, phone);
        if (nameless(other) && nameless(phone)) {
            // Both go by something else that is known about them, and that isn't the name.
            out.remove(NAME);
        }
        return out;
    }

    private static boolean nameless(Contact contact) {
        Row row = contact.name();
        for (String column : columns(StructuredName.CONTENT_ITEM_TYPE)) {
            if (row != null && !ContentLines.clean(row.string(column)).trim().isEmpty()) {
                return false;
            }
        }
        return true;
    }

    @Override
    public Set<String> clashes(Set<String> details, Set<String> theirs, Contact phone, Contact server) {
        Set<String> out = new LinkedHashSet<>(details);
        out.retainAll(theirs);
        return out;
    }

    @Override
    public Contact combine(Contact phone, Contact other, Set<String> details) {
        Contact out = new Contact();
        for (Row row : phone.rows) {
            if (!details.contains(group(row.mimeType))) {
                out.rows.add(row);
            }
        }
        for (Row row : other.rows) {
            if (details.contains(group(row.mimeType))) {
                out.rows.add(row);
            }
        }
        out.labels.addAll(details.contains(LABELS) ? other.labels : phone.labels);
        Contact pictured = details.contains(PHOTO) ? other : phone;
        out.photo = pictured.photo;
        out.photoKey = pictured.photoKey;
        return out;
    }

    /** The group of details a kind of row belongs to. */
    static String group(String mimeType) {
        for (String[] kind : KINDS) {
            if (kind[0].equals(mimeType)) {
                return kind[1];
            }
        }
        return NAME;
    }

    @Override
    public Set<String> missing(Set<String> details, Contact other, Contact phone) {
        return Collections.emptySet();
    }

    @Override
    public Set<String> undoing(Set<String> details, Contact before, Contact phone) {
        return details;
    }

    @Override
    public Set<String> own(Fingerprint synced, Contact shown, Contact server) {
        return Collections.emptySet();
    }

    @Override
    public boolean staysHere(String detail) {
        return false;
    }

    @Override
    public boolean minor(String detail) {
        return false;
    }

    @Override
    public boolean regroups(Set<String> details, Contact phone) {
        return false;
    }

    @Override
    public boolean hasGuests(Contact contact) {
        return false;
    }

    @Override
    public boolean confidential(String text) {
        return false;
    }

    @Override
    public String uid(Contact contact) {
        // Android has no place for it; the card keeps it.
        return "";
    }

    @Override
    public String title(Contact contact) {
        return plainName(contact).string(StructuredName.DISPLAY_NAME);
    }

    @Override
    public String merge(String text, Contact phone, Set<String> details, long now, Set<String> homeless)
            throws ContentLines.DamagedException, UnwritableException {
        return ContactWriter.merge(this, text, phone, details, now);
    }

    @Override
    public String create(Contact phone, String uid, long now, Set<String> homeless) throws UnwritableException {
        return ContactWriter.create(this, phone, uid, now);
    }

    @Override
    public String rename(String text, String uid) throws ContentLines.DamagedException {
        ContentLines.Document document = parse(text);
        ContentLines.Line line = document.root.line("UID");
        if (line == null) {
            document.root.add("", "UID", uid);
        } else {
            line.setValue(uid);
        }
        return document.text();
    }

    static List<String> selfCheck(String text, Contact phone) {
        return ContactWriter.selfCheck(text, phone);
    }
}
