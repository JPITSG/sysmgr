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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Translates between a contact as the server stores it (vCard 3.0 or 4.0) and the rows Android's
 * contacts keep. Works like {@link EventMapper}: only what differs is ever replaced, and in this
 * version the way back only serves the self-check.
 */
final class ContactMapper {
    /** Raised whenever the translation changes, so that every contact is fetched and written again. */
    static final int VERSION = 1;

    static final String NAME = "name";
    static final String PHOTO = "photo";
    static final String LABELS = "labels";

    /** The kinds of details, each with the columns that make it up. The last two columns are type and label. */
    private static final String[][] KINDS = {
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
    private static final String[] NAME_COLUMNS = {StructuredName.FAMILY_NAME, StructuredName.GIVEN_NAME,
            StructuredName.MIDDLE_NAME, StructuredName.PREFIX, StructuredName.SUFFIX};
    private static final String[] PHONETIC_COLUMNS = {StructuredName.PHONETIC_FAMILY_NAME,
            StructuredName.PHONETIC_GIVEN_NAME, StructuredName.PHONETIC_MIDDLE_NAME};
    private static final String[] PHONETIC_LINES = {"X-PHONETIC-LAST-NAME", "X-PHONETIC-FIRST-NAME",
            "X-PHONETIC-MIDDLE-NAME"};
    private static final String[] ADDRESS_COLUMNS = {StructuredPostal.POBOX, StructuredPostal.NEIGHBORHOOD,
            StructuredPostal.STREET, StructuredPostal.CITY, StructuredPostal.REGION, StructuredPostal.POSTCODE,
            StructuredPostal.COUNTRY};
    private static final List<String> MAPPED_LINES = Arrays.asList("N", "FN", "X-PHONETIC-LAST-NAME",
            "X-PHONETIC-FIRST-NAME", "X-PHONETIC-MIDDLE-NAME", "NICKNAME", "ORG", "TITLE", "TEL", "EMAIL", "ADR",
            "URL", "IMPP", "BDAY", "ANNIVERSARY", "X-ANNIVERSARY", "X-ABDATE", "RELATED", "X-ABRELATEDNAMES",
            "NOTE", "CATEGORIES");

    private static final String[] RELATIONS = {"", "assistant", "brother", "child", "domestic partner", "father",
            "friend", "manager", "mother", "parent", "partner", "referred by", "relative", "sister", "spouse"};
    private static final String[] CHAT_SCHEMES = {"aim", "msnim", "ymsgr", "skype", "qq", "gtalk", "icq", "xmpp"};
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
        /** Tells one photo from another on the phone, where the original bytes aren't kept. */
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
    private static final class Entry {
        final Row row;
        final ContentLines.Line line;
        final ContentLines.Line title;

        Entry(Row row, ContentLines.Line line, ContentLines.Line title) {
            this.row = row;
            this.line = line;
            this.title = title;
        }
    }

    private ContactMapper() {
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

    private static String text(ContentLines.Line line) {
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
        for (int i = 0; shown.isEmpty() && i < entries.size(); i++) {
            // Someone without a name: better the company or an address than nothing at all.
            String[] columns = columns(entries.get(i).row.mimeType);
            shown = entries.get(i).row.string(columns[0]);
        }
        row.put(StructuredName.DISPLAY_NAME, shown);
        for (int i = 0; i < PHONETIC_LINES.length; i++) {
            row.put(PHONETIC_COLUMNS[i], text(card.line(PHONETIC_LINES[i])));
        }
        return row;
    }

    private static List<Entry> entries(ContentLines.Block card) {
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
            List<String> units = components(company, ", ");
            StringBuilder department = new StringBuilder();
            for (int k = 1; k < units.size(); k++) {
                if (!units.get(k).isEmpty()) {
                    department.append(department.length() == 0 ? "" : ", ").append(units.get(k));
                }
            }
            Row row = new Row(Organization.CONTENT_ITEM_TYPE)
                    .put(Organization.COMPANY, units.isEmpty() ? null : units.get(0))
                    .put(Organization.DEPARTMENT, department.toString())
                    .put(Organization.TITLE, text(title));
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
                String label = birthday || anniversary ? "" : label(card, line);
                Row row = new Row(Event.CONTENT_ITEM_TYPE).put(Event.START_DATE, date(line));
                boolean custom = !label.isEmpty() && !label.equalsIgnoreCase("anniversary")
                        && !label.equalsIgnoreCase("other");
                row.put(Event.TYPE, birthday ? Event.TYPE_BIRTHDAY
                        : anniversary || label.equalsIgnoreCase("anniversary") ? Event.TYPE_ANNIVERSARY
                        : custom ? Event.TYPE_CUSTOM : Event.TYPE_OTHER);
                row.put(Event.LABEL, custom ? label : null);
                add(out, row, line, date(line));
            }
        }
        for (ContentLines.Line line : card.lines()) {
            boolean apple = line.name.equals("X-ABRELATEDNAMES");
            String name = text(line);
            if (apple || line.name.equals("RELATED") && !name.matches("(?i)[a-z][a-z0-9+.-]*:\\S+")) {
                add(out, relation(line, apple ? label(card, line) : "", name), line, name);
            }
        }
        for (ContentLines.Line line : card.lines("NOTE")) {
            add(out, new Row(Note.CONTENT_ITEM_TYPE).put(Note.NOTE, text(line)), line, text(line));
        }
        return out;
    }

    private static void add(List<Entry> out, Row row, ContentLines.Line line, String content) {
        if (!content.isEmpty()) {
            out.add(new Entry(row, line, null));
        }
    }

    /** The name the user gave a detail, which Apple and others keep in a line beside it. */
    private static String label(ContentLines.Block card, ContentLines.Line line) {
        if (line.group.isEmpty()) {
            return "";
        }
        for (ContentLines.Line label : card.lines("X-ABLABEL")) {
            if (label.group.equalsIgnoreCase(line.group)) {
                String text = text(label);
                return text.startsWith("_$!<") && text.endsWith(">!$_") ? text.substring(4, text.length() - 4) : text;
            }
        }
        return "";
    }

    /** Words that qualify a detail without naming a place for it. */
    private static final List<String> SIDE_WORDS = Arrays.asList("pref", "voice", "msg", "text", "video", "internet",
            "x400", "dom", "intl", "postal", "parcel", "bbs", "modem", "pcs", "other", "quoted-printable", "x-other",
            "sms");

    private static Row typed(ContentLines.Block card, ContentLines.Line line, String mimeType, String column,
                             String value) {
        Row row = new Row(mimeType);
        if (column != null) {
            row.put(column, value);
        }
        List<String> words = line.paramList("TYPE");
        String label = label(card, line);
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

    private static int type(String mimeType, List<String> words) {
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
    private static String[] wordsOf(String mimeType, int type) {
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

    private static Row relation(ContentLines.Line line, String label, String name) {
        Row row = new Row(Relation.CONTENT_ITEM_TYPE).put(Relation.NAME, name);
        List<String> words = new ArrayList<>(line.paramList("TYPE"));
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
    private static String date(ContentLines.Line line) {
        String value = text(line);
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
        return year.equals(line.param("X-APPLE-OMIT-YEAR")) ? "--" + day : year + "-" + day;
    }

    /** How much of a value is the date itself; a time may follow. 0 when it isn't a date. */
    private static int dateLength(String value) {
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

    /** The picture, when the card contains it. One that is only linked to is never fetched. */
    private static byte[] photo(ContentLines.Block card) {
        for (ContentLines.Line line : card.lines("PHOTO")) {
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
                    if (photo.length > 0) {
                        return photo;
                    }
                } catch (IllegalArgumentException ignored) {
                    // Damaged; the contact is shown without it.
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------
    //  From the phone back into the server's text
    // ------------------------------------------------------------

    /** See {@link EventMapper#apply}. Photos are only compared, never rewritten. */
    static void apply(ContentLines.Document document, Contact phone, boolean rewrite)
            throws ContentLines.DamagedException {
        ContentLines.Block card = document.root;
        Contact before = toPhone(document);
        List<Entry> entries = entries(card);
        Row name = phone.name();
        if (name != null) {
            applyName(card, before.name(), name, rewrite);
        }
        for (String[] kind : KINDS) {
            List<Entry> old = new ArrayList<>();
            for (Entry entry : entries) {
                if (entry.row.mimeType.equals(kind[0])) {
                    old.add(entry);
                }
            }
            List<Row> added = new ArrayList<>(phone.rows(kind[0]));
            for (int i = old.size() - 1; i >= 0; i--) {
                int same = indexOf(added, old.get(i).row);
                if (same >= 0) {
                    added.remove(same);
                    Entry entry = old.remove(i);
                    if (rewrite) {
                        change(card, entry, entry.row, true);
                    }
                }
            }
            // What is left on both sides was edited, in the order it stands there.
            while (!old.isEmpty() && !added.isEmpty()) {
                change(card, old.remove(0), added.remove(0), false);
            }
            for (Entry entry : old) {
                remove(card, entry);
            }
            for (Row row : added) {
                create(card, row);
            }
        }
        applyLabels(card, before.labels, phone.labels, rewrite);
    }

    private static void applyName(ContentLines.Block card, Row was, Row now, boolean rewrite) {
        boolean structured = false;
        for (String column : NAME_COLUMNS) {
            structured |= !was.string(column).isEmpty();
        }
        String shown = now.string(StructuredName.DISPLAY_NAME);
        boolean sameShown = shown.equals(was.string(StructuredName.DISPLAY_NAME));
        ContentLines.Line full = card.line("FN");
        if (!sameShown || rewrite && full != null && !full.value().isEmpty()) {
            if (full == null) {
                full = card.add("", "FN", "");
            }
            setText(full, shown);
        }
        // Where the card has no separate parts, Android makes them up from the whole name.
        if (structured || !sameShown) {
            ContentLines.Line parts = card.line("N");
            if (parts == null) {
                parts = card.add("", "N", ";;;;");
            }
            setComponents(parts, NAME_COLUMNS, was, now, rewrite);
        }
        for (int i = 0; i < PHONETIC_LINES.length; i++) {
            String text = now.string(PHONETIC_COLUMNS[i]);
            ContentLines.Line line = card.line(PHONETIC_LINES[i]);
            if (!text.equals(was.string(PHONETIC_COLUMNS[i])) || rewrite && line != null) {
                if (text.isEmpty()) {
                    if (line != null && !text(line).isEmpty()) {
                        card.remove(line);
                    }
                } else {
                    setText(line == null ? card.add("", PHONETIC_LINES[i], "") : line, text);
                }
            }
        }
    }

    private static void setText(ContentLines.Line line, String text) {
        dropQuotedPrintable(line);
        line.setValue(ContentLines.escape(text));
    }

    private static void dropQuotedPrintable(ContentLines.Line line) {
        if (line.paramList("ENCODING").contains("quoted-printable")) {
            line.setParam("ENCODING", null);
            line.setParam("CHARSET", null);
        }
    }

    private static void setComponents(ContentLines.Line line, String[] columns, Row was, Row now, boolean rewrite) {
        boolean changed = rewrite;
        for (String column : columns) {
            changed |= !now.string(column).equals(was.string(column));
        }
        if (!changed) {
            return;
        }
        List<String> parts = ContentLines.split(line.value(), ';');
        boolean encoded = line.paramList("ENCODING").contains("quoted-printable");
        for (int i = 0; i < columns.length; i++) {
            while (parts.size() <= i) {
                parts.add("");
            }
            String text = now.string(columns[i]);
            if (encoded || rewrite || !text.equals(was.string(columns[i]))) {
                parts.set(i, ContentLines.escape(text));
            }
        }
        dropQuotedPrintable(line);
        line.setValue(ContentLines.join(parts, ';'));
    }

    private static int indexOf(List<Row> rows, Row wanted) {
        for (int i = 0; i < rows.size(); i++) {
            if (key(rows.get(i)).equals(key(wanted))) {
                return i;
            }
        }
        return -1;
    }

    private static String key(Row row) {
        StringBuilder out = new StringBuilder();
        for (String column : columns(row.mimeType)) {
            out.append(row.string(column)).append('\u0001');
        }
        return out.toString();
    }

    private static void change(ContentLines.Block card, Entry entry, Row now, boolean rewrite) {
        Row was = entry.row;
        String kind = was.mimeType;
        if (kind.equals(Organization.CONTENT_ITEM_TYPE)) {
            changeCompany(card, entry, now, rewrite);
            return;
        }
        ContentLines.Line line = entry.line;
        if (kind.equals(StructuredPostal.CONTENT_ITEM_TYPE)) {
            setComponents(line, ADDRESS_COLUMNS, was, now, rewrite);
        } else if (kind.equals(Event.CONTENT_ITEM_TYPE)) {
            if (rewrite || !was.string(Event.START_DATE).equals(now.string(Event.START_DATE))) {
                setDate(line, now.string(Event.START_DATE));
            }
        } else if (kind.equals(Im.CONTENT_ITEM_TYPE)) {
            String old = text(line);
            String name = now.string(Im.DATA);
            int colon = old.indexOf(':');
            String lead = colon < 0 ? "" : old.substring(0, old.length() - was.string(Im.DATA).length());
            int protocol = now.number(Im.PROTOCOL);
            if (!now.string(Im.PROTOCOL).equals(was.string(Im.PROTOCOL))
                    || !now.string(Im.CUSTOM_PROTOCOL).equals(was.string(Im.CUSTOM_PROTOCOL))) {
                line.setParam("X-SERVICE-TYPE", protocol >= 0 ? null : now.string(Im.CUSTOM_PROTOCOL));
                lead = protocol >= 0 && protocol < CHAT_SCHEMES.length ? CHAT_SCHEMES[protocol] + ":" : "x-apple:";
            }
            setText(line, lead + name);
        } else {
            String column = columns(kind)[0];
            if (rewrite || !was.string(column).equals(now.string(column))) {
                boolean uri = kind.equals(Phone.CONTENT_ITEM_TYPE) && line.value().regionMatches(true, 0, "tel:", 0, 4);
                setText(line, (uri ? line.value().substring(0, 4) : "") + now.string(column));
            }
        }
        changeType(card, line, was, now, rewrite);
    }

    private static void changeCompany(ContentLines.Block card, Entry entry, Row now, boolean rewrite) {
        Row was = entry.row;
        String company = now.string(Organization.COMPANY);
        String department = now.string(Organization.DEPARTMENT);
        boolean newCompany = !company.equals(was.string(Organization.COMPANY));
        boolean newDepartment = !department.equals(was.string(Organization.DEPARTMENT));
        if (entry.line != null && (rewrite || newCompany || newDepartment)
                || entry.line == null && !(company + department).isEmpty()) {
            ContentLines.Line line = entry.line == null ? card.add("", "ORG", "") : entry.line;
            List<String> units = ContentLines.split(line.value(), ';');
            if (rewrite || newCompany) {
                units.set(0, ContentLines.escape(company));
            }
            if (newDepartment) {
                units = new ArrayList<>(units.subList(0, 1));
                units.add(ContentLines.escape(department));
            }
            dropQuotedPrintable(line);
            line.setValue(ContentLines.join(units, ';'));
        }
        String title = now.string(Organization.TITLE);
        if (rewrite && entry.title != null || !title.equals(was.string(Organization.TITLE))) {
            if (!title.isEmpty()) {
                setText(entry.title == null ? card.add("", "TITLE", "") : entry.title, title);
            } else if (entry.title != null && !text(entry.title).isEmpty()) {
                card.remove(entry.title);
            }
        }
    }

    private static void setDate(ContentLines.Line line, String date) {
        String old = text(line);
        int length = dateLength(old);
        if (length == 0 || !date.matches("([0-9]{4}|-)-[0-9]{2}-[0-9]{2}")) {
            setText(line, date);
            return;
        }
        boolean dashes = old.substring(0, length).matches(".*[0-9]-[0-9].*");
        String next = date;
        if (date.startsWith("--")) {
            String omitted = line.param("X-APPLE-OMIT-YEAR");
            if (!omitted.isEmpty()) {
                next = omitted + date.substring(1);
            }
        } else if (line.hasParam("X-APPLE-OMIT-YEAR")) {
            line.setParam("X-APPLE-OMIT-YEAR", null);
        }
        if (!dashes) {
            next = next.startsWith("--") ? "--" + next.substring(2).replace("-", "") : next.replace("-", "");
        }
        dropQuotedPrintable(line);
        line.setValue(next + old.substring(length));
    }

    /** Replaces the words that name the type and keeps the others, such as the preferred mark. */
    private static void changeType(ContentLines.Block card, ContentLines.Line line, Row was, Row now,
                                   boolean rewrite) {
        String kind = was.mimeType;
        boolean phoneLike = kind.equals(Phone.CONTENT_ITEM_TYPE) || kind.equals(Email.CONTENT_ITEM_TYPE)
                || kind.equals(StructuredPostal.CONTENT_ITEM_TYPE) || kind.equals(Website.CONTENT_ITEM_TYPE);
        boolean same = was.string(Phone.TYPE).equals(now.string(Phone.TYPE))
                && was.string(Phone.LABEL).equals(now.string(Phone.LABEL));
        if (same && !rewrite || !phoneLike && same || kind.equals(Im.CONTENT_ITEM_TYPE)
                || kind.equals(Nickname.CONTENT_ITEM_TYPE) || kind.equals(Note.CONTENT_ITEM_TYPE)) {
            return;
        }
        String label = now.string(Phone.LABEL);
        boolean custom = !label.isEmpty();
        String beside = label(card, line);
        if (!beside.isEmpty()) {
            // The name stands in a line of its own.
            if (!same) {
                for (ContentLines.Line other : card.lines("X-ABLABEL")) {
                    if (other.group.equalsIgnoreCase(line.group)) {
                        if (custom) {
                            setText(other, label);
                        } else {
                            card.remove(other);
                        }
                    }
                }
            }
            if (custom || same) {
                return;
            }
        }
        if (!phoneLike) {
            String word = kind.equals(Relation.CONTENT_ITEM_TYPE) && !custom
                    ? RELATIONS[now.number(Relation.TYPE)] : label.toLowerCase(Locale.US);
            line.setParam("TYPE", word.isEmpty() ? null : word);
            return;
        }
        List<String> words = new ArrayList<>(Arrays.asList(custom ? new String[]{label}
                : wordsOf(kind, now.number(Phone.TYPE))));
        TreeSet<String> had = new TreeSet<>();
        List<String> next = new ArrayList<>();
        for (ContentLines.Param param : line.params) {
            if (param.name.equals("TYPE")) {
                for (String value : param.values) {
                    for (String word : value.split(",")) {
                        String plain = word.trim().toLowerCase(Locale.US);
                        had.add(plain);
                        if (SIDE_WORDS.contains(plain)) {
                            next.add(word.trim());
                        }
                    }
                }
            }
        }
        TreeSet<String> wanted = new TreeSet<>();
        for (String word : next) {
            wanted.add(word.toLowerCase(Locale.US));
        }
        for (String word : words) {
            wanted.add(word.toLowerCase(Locale.US));
            next.add(word);
        }
        if (same && type(kind, new ArrayList<>(had)) == now.number(Phone.TYPE) || had.equals(wanted)) {
            return;
        }
        for (int i = line.params.size() - 1; i > 0; i--) {
            if (line.params.get(i).name.equals("TYPE")) {
                boolean first = true;
                for (int k = 0; k < i; k++) {
                    first &= !line.params.get(k).name.equals("TYPE");
                }
                if (!first) {
                    line.params.remove(i);
                }
            }
        }
        line.setParam("TYPE", null);
        if (!next.isEmpty()) {
            ContentLines.Param param = new ContentLines.Param("TYPE");
            param.values.addAll(next);
            line.params.add(param);
        }
    }

    private static void remove(ContentLines.Block card, Entry entry) {
        for (ContentLines.Line line : new ContentLines.Line[]{entry.line, entry.title}) {
            if (line == null) {
                continue;
            }
            card.remove(line);
            if (!line.group.isEmpty()) {
                for (ContentLines.Line label : card.lines("X-ABLABEL")) {
                    if (label.group.equalsIgnoreCase(line.group)) {
                        card.remove(label);
                    }
                }
            }
        }
    }

    private static void create(ContentLines.Block card, Row row) {
        String kind = row.mimeType;
        Row none = new Row(kind);
        if (kind.equals(Organization.CONTENT_ITEM_TYPE)) {
            changeCompany(card, new Entry(none, null, null), row, false);
            return;
        }
        String name = kind.equals(Phone.CONTENT_ITEM_TYPE) ? "TEL" : kind.equals(Email.CONTENT_ITEM_TYPE) ? "EMAIL"
                : kind.equals(StructuredPostal.CONTENT_ITEM_TYPE) ? "ADR" : kind.equals(Website.CONTENT_ITEM_TYPE) ? "URL"
                : kind.equals(Im.CONTENT_ITEM_TYPE) ? "IMPP" : kind.equals(Relation.CONTENT_ITEM_TYPE) ? "RELATED"
                : kind.equals(Nickname.CONTENT_ITEM_TYPE) ? "NICKNAME" : kind.equals(Note.CONTENT_ITEM_TYPE) ? "NOTE"
                : row.number(Event.TYPE) == Event.TYPE_BIRTHDAY ? "BDAY"
                : row.number(Event.TYPE) == Event.TYPE_ANNIVERSARY ? "ANNIVERSARY" : "X-ABDATE";
        ContentLines.Line line = card.add("", name, "");
        change(card, new Entry(none, line, null), row, false);
    }

    private static void applyLabels(ContentLines.Block card, Set<String> was, Set<String> now, boolean rewrite) {
        if (was.equals(now) && !rewrite) {
            return;
        }
        Set<String> added = new LinkedHashSet<>(now);
        for (ContentLines.Line line : card.lines("CATEGORIES")) {
            List<String> keep = new ArrayList<>();
            for (String part : ContentLines.split(line.value(), ',')) {
                String label = ContentLines.unescape(part).trim();
                if (now.contains(label)) {
                    keep.add(rewrite ? ContentLines.escape(label) : part);
                    added.remove(label);
                }
            }
            if (keep.isEmpty()) {
                if (!text(line).isEmpty()) {
                    card.remove(line);
                }
            } else {
                line.setValue(ContentLines.join(keep, ','));
            }
        }
        if (!added.isEmpty()) {
            List<String> parts = new ArrayList<>();
            for (String label : added) {
                parts.add(ContentLines.escape(label));
            }
            card.add("", "CATEGORIES", ContentLines.join(parts, ','));
        }
    }

    // ------------------------------------------------------------
    //  Comparing
    // ------------------------------------------------------------

    static Fingerprint fingerprint(Contact contact) {
        Fingerprint out = new Fingerprint(VERSION);
        Row name = contact.name();
        out.put(NAME, name == null ? "" : key(name));
        for (String[] kind : KINDS) {
            TreeSet<String> content = new TreeSet<>();
            int at = 0;
            for (Row row : contact.rows(kind[0])) {
                content.add(key(row) + at++);
            }
            out.put(kind[1], content.toString());
        }
        out.put(LABELS, new TreeSet<>(contact.labels).toString());
        out.put(PHOTO, contact.photoKey);
        return out;
    }

    /** See {@link EventMapper#selfCheck}. */
    static List<String> selfCheck(String text, Contact phone) {
        List<String> out = new ArrayList<>();
        try {
            ContentLines.Document original = parse(text);
            if (!original.text().equals(text)) {
                out.add("file");
            }
            Contact expected = toPhone(original);
            if (expected.photo != null && phone.photoKey.isEmpty()) {
                out.add("PHOTO");
            }
            ContentLines.Document untouched = parse(text);
            apply(untouched, phone, false);
            addNames(out, ContentLines.missing(original.root, untouched.root), null);
            addNames(out, ContentLines.missing(untouched.root, original.root), null);

            ContentLines.Document rewritten = parse(text);
            apply(rewritten, phone, true);
            rewritten = parse(rewritten.text());
            addNames(out, ContentLines.missing(original.root, rewritten.root), MAPPED_LINES);
            Contact again = toPhone(rewritten);
            for (String group : fingerprint(expected).differences(fingerprint(again))) {
                addNames(out, Arrays.asList(group), null);
            }
        } catch (ContentLines.DamagedException | RuntimeException e) {
            out.add("error: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        return out;
    }

    private static void addNames(List<String> out, List<String> names, List<String> except) {
        for (String name : names) {
            if ((except == null || !except.contains(name)) && !out.contains(name)) {
                out.add(name);
            }
        }
    }
}
