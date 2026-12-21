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
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Puts changes made on the phone into the server's text of a contact, and writes new contacts.
 * Follows the same rules as {@link EventWriter}: only the lines behind a changed detail are touched,
 * and the result is read again and compared before it is used.
 */
final class ContactWriter {
    private static final String PRODUCT = "-//System Manager//Contacts sync//EN";
    /** What a contact is called about whom nothing at all is known; the format insists on a name. */
    private static final String NO_NAME = "Unnamed";
    private static final List<String> MAPPED_LINES = Arrays.asList("N", "FN", "X-PHONETIC-LAST-NAME",
            "X-PHONETIC-FIRST-NAME", "X-PHONETIC-MIDDLE-NAME", "NICKNAME", "ORG", "TITLE", "TEL", "EMAIL", "ADR",
            "URL", "IMPP", "BDAY", "ANNIVERSARY", "X-ANNIVERSARY", "X-ABDATE", "RELATED", "X-ABRELATEDNAMES",
            "NOTE", "CATEGORIES");
    /** The names of relations Apple's programs translate. */
    private static final List<String> APPLE_RELATIONS = Arrays.asList("father", "mother", "parent", "brother",
            "sister", "child", "friend", "spouse", "partner", "assistant", "manager");

    private final ContentLines.Block card;
    /** Whether this is vCard 4.0, which writes pictures, dates and relations in another way. */
    private final boolean four;
    /** Replaces every value the phone has, changed or not, for the self-check. */
    private final boolean rewrite;

    private ContactWriter(ContentLines.Block card, boolean rewrite) {
        this.card = card;
        this.four = version(card).startsWith("4");
        this.rewrite = rewrite;
    }

    private static String version(ContentLines.Block card) {
        ContentLines.Line line = card.line("VERSION");
        return line == null ? "" : line.value().trim();
    }

    static String merge(ContactMapper mapper, String text, ContactMapper.Contact phone, Set<String> details,
                        long now) throws ContentLines.DamagedException, DavFormat.UnwritableException {
        ContentLines.Document document = ContactMapper.parse(text);
        if (version(document.root).startsWith("2")) {
            // Its rules for special characters are different ones, and no server should have any left.
            throw new DavFormat.UnwritableException("the contact is stored in an outdated format");
        }
        try {
            ContactMapper.Contact before = ContactMapper.toPhone(document);
            ContactWriter writer = new ContactWriter(document.root, false);
            boolean changed = false;
            for (String group : details) {
                if (!ContactMapper.same(phone, before, group)) {
                    writer.apply(before, phone, group);
                    changed = true;
                }
            }
            ContentLines.Line revised = document.root.line("REV");
            if (changed && revised != null) {
                revised.setValue(time(now, revised.value().indexOf('-') > 0));
            }
        } catch (RuntimeException e) {
            throw new DavFormat.UnwritableException("a detail can't be read");
        }
        String out = document.text();
        check(text, out, phone, details);
        return out;
    }

    static String create(ContactMapper mapper, ContactMapper.Contact phone, String uid, long now)
            throws DavFormat.UnwritableException {
        ContentLines.Block card = ContentLines.Block.create("VCARD");
        card.add("", "VERSION", "3.0");
        card.add("", "PRODID", PRODUCT);
        card.add("", "UID", ContentLines.escape(uid));
        card.add("", "FN", "");
        card.add("", "N", ";;;;");
        ContentLines.Document document = new ContentLines.Document(card);
        try {
            String before = document.text();
            ContactMapper.Contact blank = ContactMapper.toPhone(document);
            Set<String> details = new LinkedHashSet<>();
            for (String group : ContactMapper.groups()) {
                if (!ContactMapper.same(phone, blank, group)) {
                    details.add(group);
                    new ContactWriter(card, false).apply(blank, phone, group);
                }
            }
            check(before, document.text(), phone, details);
        } catch (ContentLines.DamagedException e) {
            throw new DavFormat.UnwritableException(String.valueOf(e.getMessage()));
        } catch (RuntimeException e) {
            throw new DavFormat.UnwritableException("a detail can't be read");
        }
        if (ContactMapper.text(card.line("FN")).isEmpty()) {
            setText(card.line("FN"), NO_NAME);
        }
        card.add("", "REV", time(now, false));
        return document.text();
    }

    private static String time(long now, boolean dashes) {
        String time = EventMapper.utc(now / 1000L * 1000L);
        return !dashes ? time : time.substring(0, 4) + "-" + time.substring(4, 6) + "-" + time.substring(6, 11) + ":"
                + time.substring(11, 13) + ":" + time.substring(13);
    }

    // ------------------------------------------------------------
    //  Changing
    // ------------------------------------------------------------

    private void apply(ContactMapper.Contact before, ContactMapper.Contact phone, String group)
            throws DavFormat.UnwritableException {
        if (group.equals(ContactMapper.NAME)) {
            name(ContactMapper.plainName(before), ContactMapper.plainName(phone));
        } else if (group.equals(ContactMapper.LABELS)) {
            labels(ContactMapper.plainLabels(phone));
        } else if (group.equals(ContactMapper.PHOTO)) {
            if (phone.photo == null && !phone.photoKey.isEmpty()) {
                // There is one. Sending nothing would remove it everywhere.
                throw new DavFormat.UnwritableException("the picture can't be read");
            }
            photo(phone.photo);
        } else {
            for (String[] kind : ContactMapper.KINDS) {
                if (kind[1].equals(group)) {
                    rows(kind[0], ContactMapper.plainRows(phone, kind[0]));
                }
            }
        }
    }

    private void name(ContactMapper.Row was, ContactMapper.Row now) {
        boolean structured = false;
        for (String column : ContactMapper.NAME_COLUMNS) {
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
        if (structured || !rewrite) {
            ContentLines.Line parts = card.line("N");
            if (parts == null) {
                parts = card.add("", "N", ";;;;");
            }
            setComponents(parts, ContactMapper.NAME_COLUMNS, was, now);
        }
        for (int i = 0; i < ContactMapper.PHONETIC_LINES.length; i++) {
            String column = ContactMapper.PHONETIC_COLUMNS[i];
            String text = now.string(column);
            ContentLines.Line line = card.line(ContactMapper.PHONETIC_LINES[i]);
            if (!text.equals(was.string(column)) || rewrite && line != null) {
                if (text.isEmpty()) {
                    if (line != null && !ContactMapper.text(line).isEmpty()) {
                        card.remove(line);
                    }
                } else {
                    setText(line == null ? card.add("", ContactMapper.PHONETIC_LINES[i], "") : line, text);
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

    private void setComponents(ContentLines.Line line, String[] columns, ContactMapper.Row was,
                               ContactMapper.Row now) {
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

    // ---- Phone numbers, addresses and the like

    private void rows(String kind, List<ContactMapper.Row> now) {
        List<ContactMapper.Entry> old = new ArrayList<>();
        for (ContactMapper.Entry entry : ContactMapper.entries(card)) {
            // What the phone can't show is missing there without anybody having removed it.
            if (entry.row.mimeType.equals(kind) && ContactMapper.plain(entry.row) != null) {
                old.add(entry);
            }
        }
        List<ContentLines.Line> companies = new ArrayList<>();
        for (ContentLines.Line line : kind.equals(Organization.CONTENT_ITEM_TYPE) ? card.lines("ORG")
                : new ArrayList<ContentLines.Line>()) {
            companies.add(line.copy());
        }
        List<ContactMapper.Row> added = new ArrayList<>(now);
        // What is the same on both sides stays as it is. What is left was edited, added or deleted:
        // the same number under another type and another number under the same type are edits.
        for (int likeness = 3; likeness > 0; likeness--) {
            for (int i = 0; i < old.size(); i++) {
                ContactMapper.Row was = ContactMapper.plain(old.get(i).row);
                for (int k = 0; k < added.size(); k++) {
                    if (likeness(was, added.get(k), old.get(i).line) == likeness) {
                        ContactMapper.Entry entry = old.remove(i--);
                        if (likeness < 3 || rewrite) {
                            change(entry, was, added.get(k));
                        }
                        added.remove(k);
                        break;
                    }
                }
            }
        }
        if (rewrite) {
            return;
        }
        for (ContactMapper.Entry entry : old) {
            remove(entry);
        }
        for (ContactMapper.Row row : added) {
            create(row);
        }
        if (kind.equals(Organization.CONTENT_ITEM_TYPE)) {
            pairTitles(now, companies);
        }
    }

    /**
     * A job title belongs to the company at the same place in the list, which is all that connects
     * the two. Where that doesn't work out with several of them, they are written in an order in
     * which it does.
     */
    private void pairTitles(List<ContactMapper.Row> now, List<ContentLines.Line> companies) {
        List<String> is = new ArrayList<>();
        List<String> wanted = new ArrayList<>();
        for (ContactMapper.Entry entry : ContactMapper.entries(card)) {
            if (entry.row.mimeType.equals(Organization.CONTENT_ITEM_TYPE)) {
                is.add(ContactMapper.key(ContactMapper.plain(entry.row)));
            }
        }
        for (ContactMapper.Row row : now) {
            wanted.add(ContactMapper.key(row));
        }
        Collections.sort(is);
        Collections.sort(wanted);
        if (is.equals(wanted)) {
            return;
        }
        removeAll("ORG");
        removeAll("TITLE");
        // Those with both, then companies without a title, then titles without a company.
        for (int round = 0; round < 3; round++) {
            for (ContactMapper.Row row : now) {
                String company = row.string(Organization.COMPANY);
                String department = row.string(Organization.DEPARTMENT);
                boolean named = !(company + department).isEmpty();
                String title = row.string(Organization.TITLE);
                if (round != (named ? title.isEmpty() ? 1 : 0 : 2)) {
                    continue;
                }
                if (named) {
                    addCompany(company, department, companies);
                }
                if (!title.isEmpty() || named) {
                    card.add("", "TITLE", ContentLines.escape(title));
                }
            }
        }
    }

    /** Adds a company, in the words the card had for it as far as it was there before. */
    private void addCompany(String company, String department, List<ContentLines.Line> before) {
        for (ContentLines.Line line : before) {
            ContactMapper.Row row = ContactMapper.company(line, null);
            if (row.string(Organization.COMPANY).equals(company)
                    && row.string(Organization.DEPARTMENT).equals(department)) {
                card.add(line.group(), "ORG", line.value()).params.addAll(line.params);
                return;
            }
        }
        card.add("", "ORG", ContentLines.escape(company)
                + (department.isEmpty() ? "" : ";" + ContentLines.escape(department)));
    }

    private void removeAll(String name) {
        for (ContentLines.Line line : card.lines(name)) {
            card.remove(line);
        }
    }

    /** 3 for the same detail, 2 and 1 for one that was edited, 0 for another one. */
    private static int likeness(ContactMapper.Row was, ContactMapper.Row now, ContentLines.Line line) {
        if (ContactMapper.key(was).equals(ContactMapper.key(now))) {
            return 3;
        }
        String kind = was.mimeType;
        if (kind.equals(Event.CONTENT_ITEM_TYPE)) {
            // Birthdays and anniversaries have a line of their own, which can't say anything else.
            // Every other date has a name beside it, and may become an anniversary, too.
            int type = now.number(Event.TYPE);
            if (line.name.equals("BDAY") ? type != Event.TYPE_BIRTHDAY : line.name.endsWith("ANNIVERSARY")
                    ? type != Event.TYPE_ANNIVERSARY : type == Event.TYPE_BIRTHDAY) {
                return 0;
            }
        }
        if (kind.equals(Nickname.CONTENT_ITEM_TYPE) || kind.equals(Note.CONTENT_ITEM_TYPE)
                || kind.equals(Organization.CONTENT_ITEM_TYPE)) {
            return 1;
        }
        String first = kind.equals(StructuredPostal.CONTENT_ITEM_TYPE) ? StructuredPostal.STREET
                : ContactMapper.columns(kind)[0];
        if (!was.string(first).isEmpty() && was.string(first).equals(now.string(first))) {
            return 2;
        }
        String type = kind.equals(Im.CONTENT_ITEM_TYPE) ? Im.PROTOCOL : Phone.TYPE;
        String label = kind.equals(Im.CONTENT_ITEM_TYPE) ? Im.CUSTOM_PROTOCOL : Phone.LABEL;
        return was.string(type).equals(now.string(type)) && was.string(label).equals(now.string(label)) ? 1 : 0;
    }

    private static String lineFor(ContactMapper.Row row) {
        String kind = row.mimeType;
        return kind.equals(Phone.CONTENT_ITEM_TYPE) ? "TEL" : kind.equals(Email.CONTENT_ITEM_TYPE) ? "EMAIL"
                : kind.equals(StructuredPostal.CONTENT_ITEM_TYPE) ? "ADR"
                : kind.equals(Website.CONTENT_ITEM_TYPE) ? "URL"
                : kind.equals(Im.CONTENT_ITEM_TYPE) ? "IMPP" : kind.equals(Relation.CONTENT_ITEM_TYPE) ? "RELATED"
                : kind.equals(Nickname.CONTENT_ITEM_TYPE) ? "NICKNAME" : kind.equals(Note.CONTENT_ITEM_TYPE) ? "NOTE"
                : row.number(Event.TYPE) == Event.TYPE_BIRTHDAY ? "BDAY"
                : row.number(Event.TYPE) == Event.TYPE_ANNIVERSARY ? "ANNIVERSARY" : "X-ABDATE";
    }

    private void change(ContactMapper.Entry entry, ContactMapper.Row was, ContactMapper.Row now) {
        String kind = now.mimeType;
        ContentLines.Line line = entry.line;
        if (kind.equals(Organization.CONTENT_ITEM_TYPE)) {
            company(entry, now);
            return;
        }
        if (kind.equals(StructuredPostal.CONTENT_ITEM_TYPE)) {
            setComponents(line, ContactMapper.ADDRESS_COLUMNS, was, now);
            if (!rewrite) {
                // The address as it is printed on a letter, which is no longer right.
                line.setParam("LABEL", null);
            }
        } else if (kind.equals(Event.CONTENT_ITEM_TYPE)) {
            if (rewrite || !was.string(Event.START_DATE).equals(now.string(Event.START_DATE))) {
                setDate(line, now.string(Event.START_DATE));
            }
        } else if (kind.equals(Im.CONTENT_ITEM_TYPE)) {
            chat(line, was, now);
        } else {
            String column = ContactMapper.columns(kind)[0];
            String text = now.string(column);
            if (rewrite || !was.string(column).equals(text)) {
                boolean link = kind.equals(Phone.CONTENT_ITEM_TYPE)
                        && line.value().regionMatches(true, 0, "tel:", 0, 4);
                if (link && !text.matches("[+0-9().*#-]+") && !rewrite) {
                    // Not possible in a link, but as plain text.
                    line.setParam("VALUE", null);
                    link = false;
                }
                setText(line, (link ? line.value().substring(0, 4) : "") + text);
            }
        }
        if (kind.equals(Phone.CONTENT_ITEM_TYPE) || kind.equals(Email.CONTENT_ITEM_TYPE)
                || kind.equals(StructuredPostal.CONTENT_ITEM_TYPE) || kind.equals(Website.CONTENT_ITEM_TYPE)
                || kind.equals(Relation.CONTENT_ITEM_TYPE) || kind.equals(Event.CONTENT_ITEM_TYPE)) {
            boolean sameType = was.string(Phone.TYPE).equals(now.string(Phone.TYPE))
                    && was.string(Phone.LABEL).equals(now.string(Phone.LABEL));
            if (!sameType) {
                type(line, now);
            }
        }
    }

    /** Replaces the words that name the type and keeps the others, such as the preferred mark. */
    private void type(ContentLines.Line line, ContactMapper.Row now) {
        String kind = now.mimeType;
        String label = now.string(Phone.LABEL);
        int type = now.number(Phone.TYPE);
        List<String> words = new ArrayList<>();
        if (kind.equals(Event.CONTENT_ITEM_TYPE)) {
            setLabel(line, line.name.equals("X-ABDATE") && type == Event.TYPE_ANNIVERSARY
                    ? "_$!<Anniversary>!$_" : label);
            return;
        } else if (kind.equals(Relation.CONTENT_ITEM_TYPE)) {
            String word = label.isEmpty() && type > 0 && type < ContactMapper.RELATIONS.length
                    ? ContactMapper.RELATIONS[type] : "";
            if (line.name.equals("X-ABRELATEDNAMES")) {
                line.setParam("TYPE", null);
                setLabel(line, APPLE_RELATIONS.contains(word) ? "_$!<" + word.substring(0, 1).toUpperCase(Locale.US)
                        + word.substring(1) + ">!$_" : label + word);
                return;
            }
            if (!word.isEmpty()) {
                words.add(word);
            }
        } else {
            for (ContentLines.Param param : line.params) {
                for (String value : param.name.equals("TYPE") ? param.values : new ArrayList<String>()) {
                    for (String word : value.split(",")) {
                        if (ContactMapper.SIDE_WORDS.contains(word.trim().toLowerCase(Locale.US))) {
                            words.add(word.trim());
                        }
                    }
                }
            }
            if (label.isEmpty()) {
                words.addAll(Arrays.asList(ContactMapper.wordsOf(kind, type)));
            }
        }
        List<String> plain = new ArrayList<>();
        for (String word : words) {
            plain.add(word.toLowerCase(Locale.US));
        }
        if (!plain.equals(line.paramList("TYPE"))) {
            line.setParam("TYPE", null);
            if (!words.isEmpty()) {
                line.setParam("TYPE", words.get(0));
                for (ContentLines.Param param : line.params) {
                    if (param.name.equals("TYPE")) {
                        param.values.addAll(words.subList(1, words.size()));
                    }
                }
            }
        }
        // The user's own name for it stands beside it, where Apple, Google and others look for it.
        setLabel(line, label);
    }

    /** Lines that only say more about the others in their group. */
    private static final List<String> SIDE_LINES = Arrays.asList("X-ABLABEL", "X-ABADR");

    /** Whether the name beside a line is that of another line as well. */
    private boolean shares(ContentLines.Line line) {
        for (ContentLines.Line other : card.lines()) {
            if (other != line && !line.group().isEmpty() && other.group().equalsIgnoreCase(line.group())
                    && !SIDE_LINES.contains(other.name)) {
                return true;
            }
        }
        return false;
    }

    private void setLabel(ContentLines.Line line, String label) {
        if (shares(line)) {
            line.setGroup("");
        }
        ContentLines.Line beside = null;
        for (ContentLines.Line other : card.lines("X-ABLABEL")) {
            if (!line.group().isEmpty() && other.group().equalsIgnoreCase(line.group())) {
                beside = other;
            }
        }
        if (label.isEmpty()) {
            if (beside != null) {
                card.remove(beside);
            }
            return;
        }
        if (beside != null) {
            setText(beside, label);
            return;
        }
        if (line.group().isEmpty()) {
            Set<String> used = new HashSet<>();
            for (ContentLines.Line other : card.lines()) {
                used.add(other.group().toLowerCase(Locale.US));
            }
            int number = 1;
            while (used.contains("item" + number)) {
                number++;
            }
            line.setGroup("item" + number);
        }
        card.addBehind(line, line.group(), "X-ABLABEL", ContentLines.escape(label));
    }

    private void company(ContactMapper.Entry entry, ContactMapper.Row now) {
        ContactMapper.Row was = entry.row;
        String company = now.string(Organization.COMPANY);
        String department = now.string(Organization.DEPARTMENT);
        boolean newCompany = !company.equals(was.string(Organization.COMPANY));
        boolean newDepartment = !department.equals(was.string(Organization.DEPARTMENT));
        ContentLines.Line line = entry.line;
        if (line != null && !rewrite && (company + department).isEmpty()) {
            card.remove(line);
        } else if (line != null ? rewrite || newCompany || newDepartment : !(company + department).isEmpty()) {
            line = line == null ? card.add("", "ORG", "") : line;
            List<String> units = ContentLines.split(line.value(), ';');
            if (rewrite || newCompany) {
                units.set(0, ContentLines.escape(company));
            }
            if (newDepartment) {
                units = new ArrayList<>(units.subList(0, 1));
                if (!department.isEmpty()) {
                    units.add(ContentLines.escape(department));
                }
            }
            dropQuotedPrintable(line);
            line.setValue(ContentLines.join(units, ';'));
        }
        String title = now.string(Organization.TITLE);
        if (rewrite && entry.title != null || !title.equals(was.string(Organization.TITLE))) {
            if (!title.isEmpty()) {
                setText(entry.title == null ? card.add("", "TITLE", "") : entry.title, title);
            } else if (entry.title != null && !ContactMapper.text(entry.title).isEmpty()) {
                card.remove(entry.title);
            }
        }
    }

    private void chat(ContentLines.Line line, ContactMapper.Row was, ContactMapper.Row now) {
        String old = ContactMapper.text(line);
        String name = now.string(Im.DATA);
        int protocol = now.number(Im.PROTOCOL);
        String lead = old.indexOf(':') < 0 ? "" : old.substring(0, old.length() - was.string(Im.DATA).length());
        if (!now.string(Im.PROTOCOL).equals(was.string(Im.PROTOCOL))
                || !now.string(Im.CUSTOM_PROTOCOL).equals(was.string(Im.CUSTOM_PROTOCOL))) {
            boolean known = protocol >= 0 && protocol < ContactMapper.CHAT_SCHEMES.length;
            line.setParam("X-SERVICE-TYPE", known ? null : now.string(Im.CUSTOM_PROTOCOL));
            lead = known ? ContactMapper.CHAT_SCHEMES[protocol] + ":" : "x-apple:";
        }
        setText(line, lead + name);
    }

    private void setDate(ContentLines.Line line, String date) {
        String old = ContactMapper.text(line);
        int length = ContactMapper.dateLength(old);
        if (!date.matches("([0-9]{4}|-)-[0-9]{2}-[0-9]{2}")) {
            setText(line, date);
            return;
        }
        // A new line is written the way its version of the format wants it.
        boolean dashes = length == 0 ? !four : old.substring(0, length).matches(".*[0-9]-[0-9].*");
        String next = date;
        if (date.startsWith("--")) {
            String omitted = line.param("X-APPLE-OMIT-YEAR");
            if (length == 0 && !four) {
                // Before 4.0 a date can't do without a year. This is how everybody says so.
                omitted = "1604";
                line.setParam("X-APPLE-OMIT-YEAR", omitted);
            }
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
        line.setValue(next + (length == 0 ? "" : old.substring(length)));
    }

    private void remove(ContactMapper.Entry entry) {
        for (ContentLines.Line line : new ContentLines.Line[]{entry.line, entry.title}) {
            if (line == null) {
                continue;
            }
            boolean shared = shares(line);
            card.remove(line);
            for (String name : SIDE_LINES) {
                for (ContentLines.Line beside : card.lines(name)) {
                    if (!shared && !line.group().isEmpty() && beside.group().equalsIgnoreCase(line.group())) {
                        card.remove(beside);
                    }
                }
            }
        }
    }

    private void create(ContactMapper.Row row) {
        String kind = row.mimeType;
        ContactMapper.Row none = new ContactMapper.Row(kind);
        if (kind.equals(Organization.CONTENT_ITEM_TYPE)) {
            company(new ContactMapper.Entry(none, null, null), row);
            return;
        }
        ContentLines.Line line = card.add("", lineFor(row), "");
        if (kind.equals(Relation.CONTENT_ITEM_TYPE) && four) {
            line.setParam("VALUE", "text");
        }
        change(new ContactMapper.Entry(none, line, null), none, row);
    }

    // ---- Labels and the picture

    private void labels(Set<String> now) {
        Set<String> added = new LinkedHashSet<>(now);
        ContentLines.Line kept = null;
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
                if (!ContactMapper.text(line).isEmpty()) {
                    card.remove(line);
                }
            } else {
                line.setValue(ContentLines.join(keep, ','));
                kept = kept == null ? line : kept;
            }
        }
        List<String> parts = new ArrayList<>();
        for (String label : added) {
            parts.add(ContentLines.escape(label));
        }
        if (parts.isEmpty()) {
            return;
        }
        // Some programs only look at the first such line.
        if (kept == null) {
            card.add("", "CATEGORIES", ContentLines.join(parts, ','));
        } else {
            kept.setValue(kept.value() + ',' + ContentLines.join(parts, ','));
        }
    }

    private void photo(byte[] photo) {
        for (ContentLines.Line line : card.lines("PHOTO")) {
            // One that is only linked to was never shown on the phone, so nobody removed it there.
            if (photo != null || ContactMapper.photo(line) != null) {
                card.remove(line);
            }
        }
        if (photo == null) {
            return;
        }
        boolean png = photo.length > 3 && (photo[0] & 0xff) == 0x89 && photo[1] == 'P';
        String text = Base64.getEncoder().encodeToString(photo);
        if (four) {
            card.add("", "PHOTO", "data:image/" + (png ? "png" : "jpeg") + ";base64," + text);
        } else {
            ContentLines.Line line = card.add("", "PHOTO", text);
            line.setParam("ENCODING", "b");
            line.setParam("TYPE", png ? "PNG" : "JPEG");
        }
    }

    // ------------------------------------------------------------
    //  Finishing
    // ------------------------------------------------------------

    /** Reads the result again. Nothing may be different that nobody changed. */
    private static void check(String before, String after, ContactMapper.Contact phone, Set<String> details)
            throws ContentLines.DamagedException, DavFormat.UnwritableException {
        ContentLines.Document old = ContactMapper.parse(before);
        ContentLines.Document next = ContactMapper.parse(after);
        Set<String> allowed = lines(details);
        for (String name : ContentLines.missing(old.root, next.root)) {
            if (!allowed.contains(name)) {
                throw new DavFormat.UnwritableException("would lose " + name);
            }
        }
        for (String name : ContentLines.missing(next.root, old.root)) {
            if (!allowed.contains(name)) {
                throw new DavFormat.UnwritableException("would add " + name);
            }
        }
        ContactMapper.Contact was = ContactMapper.toPhone(old);
        ContactMapper.Contact is = ContactMapper.toPhone(next);
        for (String group : ContactMapper.groups()) {
            boolean mine = details.contains(group);
            if (!mine && group.equals(ContactMapper.NAME)
                    && (next.root.line("FN") == null || ContactMapper.text(next.root.line("FN")).isEmpty())) {
                // Without a name, the contact goes by one of the other details.
                continue;
            }
            boolean good = mine && group.equals(ContactMapper.PHOTO) ? Arrays.equals(phone.photo, is.photo)
                    : ContactMapper.same(mine ? phone : was, is, group);
            if (!good) {
                throw new DavFormat.UnwritableException("would change the " + group + " wrongly");
            }
        }
    }

    /** The lines that belong to some details, and the one that goes along with every change. */
    private static Set<String> lines(Set<String> details) {
        Set<String> out = new HashSet<>(Arrays.asList("REV"));
        for (String group : details) {
            String names = group.equals(ContactMapper.NAME)
                    ? "N FN X-PHONETIC-LAST-NAME X-PHONETIC-FIRST-NAME X-PHONETIC-MIDDLE-NAME"
                    : group.equals(ContactMapper.LABELS) ? "CATEGORIES" : group.equals(ContactMapper.PHOTO) ? "PHOTO"
                    : group.equals("nickname") ? "NICKNAME" : group.equals("company") ? "ORG TITLE X-ABLABEL"
                    : group.equals("phones") ? "TEL X-ABLABEL" : group.equals("emails") ? "EMAIL X-ABLABEL"
                    : group.equals("addresses") ? "ADR X-ABADR X-ABLABEL"
                    : group.equals("websites") ? "URL X-ABLABEL" : group.equals("chat") ? "IMPP X-ABLABEL"
                    : group.equals("dates") ? "BDAY ANNIVERSARY X-ANNIVERSARY X-ABDATE X-ABLABEL"
                    : group.equals("relations") ? "RELATED X-ABRELATEDNAMES X-ABLABEL" : "NOTE";
            out.addAll(Arrays.asList(names.split(" ")));
        }
        return out;
    }

    // ------------------------------------------------------------
    //  The self-check
    // ------------------------------------------------------------

    /** See {@link EventWriter#selfCheck}. */
    static List<String> selfCheck(String text, ContactMapper.Contact phone) {
        List<String> out = new ArrayList<>();
        try {
            ContentLines.Document original = ContactMapper.parse(text);
            if (!original.text().equals(text)) {
                out.add("file");
            }
            ContactMapper.Contact expected = ContactMapper.toPhone(original);
            if (expected.photo != null && phone.photoKey.isEmpty()) {
                out.add("PHOTO");
            }
            for (String group : ContactMapper.groups()) {
                if (!group.equals(ContactMapper.PHOTO) && !ContactMapper.same(phone, expected, group)) {
                    out.add(group);
                }
            }

            ContentLines.Document rewritten = ContactMapper.parse(text);
            ContactWriter writer = new ContactWriter(rewritten.root, true);
            for (String group : ContactMapper.groups()) {
                if (!group.equals(ContactMapper.PHOTO)) {
                    writer.apply(expected, phone, group);
                }
            }
            rewritten = ContactMapper.parse(rewritten.text());
            addNames(out, ContentLines.missing(original.root, rewritten.root));
            ContactMapper.Contact again = ContactMapper.toPhone(rewritten);
            for (String group : ContactMapper.groups()) {
                if (!ContactMapper.same(expected, again, group) && !out.contains(group)) {
                    out.add(group);
                }
            }
        } catch (ContentLines.DamagedException | DavFormat.UnwritableException | RuntimeException e) {
            out.add("error: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        return out;
    }

    private static void addNames(List<String> out, List<String> names) {
        for (String name : names) {
            if (!MAPPED_LINES.contains(name) && !out.contains(name)) {
                out.add(name);
            }
        }
    }
}
