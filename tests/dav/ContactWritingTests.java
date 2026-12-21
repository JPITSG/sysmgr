package com.jpitsg.sysman;

import static com.jpitsg.sysman.DavTests.APPLE_CARD;
import static com.jpitsg.sysman.DavTests.card;
import static com.jpitsg.sysman.DavTests.check;
import static com.jpitsg.sysman.DavTests.crlf;
import static com.jpitsg.sysman.DavTests.equal;
import static com.jpitsg.sysman.DavTests.person;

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
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;

/** Changes to contacts made on the phone, put into the server's text. Everybody in here is made up. */
final class ContactWritingTests {
    private static final long NOW = EventWritingTests.NOW;
    private static final ContactMapper MAPPER = new ContactMapper();
    private static final String PHONE = Phone.CONTENT_ITEM_TYPE;
    private static final String EMAIL = Email.CONTENT_ITEM_TYPE;
    private static final String ADDRESS = StructuredPostal.CONTENT_ITEM_TYPE;
    private static final String WEBSITE = Website.CONTENT_ITEM_TYPE;
    private static final String COMPANY = Organization.CONTENT_ITEM_TYPE;
    private static final String DATE = Event.CONTENT_ITEM_TYPE;
    private static final String CHAT = Im.CONTENT_ITEM_TYPE;
    private static final String RELATION = Relation.CONTENT_ITEM_TYPE;

    private ContactWritingTests() {
    }

    static void run() throws Exception {
        names();
        numbers();
        others();
        labelsAndPicture();
        created();
        combining();
        random();
    }

    /** What would be sent after {@code now} was made out of what the phone had. */
    private static String sent(String text, ContactMapper.Contact now) throws Exception {
        Set<String> changes = MAPPER.changes(MAPPER.fingerprint(person(text)), now);
        String out = DavTests.merged(MAPPER, text, now, MAPPER.unsaved(changes, now, MAPPER.toPhone(text)), NOW);
        check(!changes.isEmpty() || out.equals(text), "nothing changed, but something is sent");
        return out;
    }

    /** Compares two cards. Where a long line is broken makes no difference. */
    private static void same(String actual, String expected) {
        equal(actual.replaceAll("\r?\n ", ""), expected.replaceAll("\r?\n ", ""));
    }

    private static String swap(String text, String... pairs) {
        for (int i = 0; i < pairs.length; i += 2) {
            check(text.contains(pairs[i]), "the test's own text lacks " + pairs[i]);
            text = text.replace(pairs[i], pairs[i + 1]);
        }
        return text;
    }

    private static final String STAMPED = APPLE_CARD.replace("REV:20260101T000000Z", "REV:20261220T120000Z");

    private static ContactMapper.Row first(ContactMapper.Contact contact, String kind) {
        return contact.rows(kind).get(0);
    }

    private static ContactMapper.Row row(String kind, Object... values) {
        ContactMapper.Row row = new ContactMapper.Row(kind);
        for (int i = 0; i < values.length; i += 2) {
            row.put((String) values[i], values[i + 1]);
        }
        return row;
    }

    private static void names() throws Exception {
        same(sent(APPLE_CARD, person(APPLE_CARD)), APPLE_CARD);
        ContactMapper.Contact contact = person(APPLE_CARD);
        contact.name().put(StructuredName.FAMILY_NAME, "Sample; Jr").put(StructuredName.DISPLAY_NAME,
                "Dr. Robin Lee Ann Sample; Jr");
        // The two middle names stay two.
        same(sent(APPLE_CARD, contact), swap(STAMPED, "N:Example;Robin;Lee,Ann;Dr.;", "N:Sample\\; Jr;Robin;Lee,Ann;Dr.;",
                "FN:Dr. Robin Lee Ann Example", "FN:Dr. Robin Lee Ann Sample\\; Jr"));
        contact = person(APPLE_CARD);
        contact.name().put(StructuredName.PHONETIC_GIVEN_NAME, null).put(StructuredName.PHONETIC_FAMILY_NAME, "Igzampel");
        same(sent(APPLE_CARD, contact), swap(STAMPED, "X-PHONETIC-FIRST-NAME:Robyn\r\n", "",
                "END:VCARD", "X-PHONETIC-LAST-NAME:Igzampel\r\nEND:VCARD"));

        // A card that has only the whole name. Android splits it up, which is no change.
        String whole = card("FN:Kim Example", "TEL:1");
        contact = person(whole);
        contact.name().put(StructuredName.GIVEN_NAME, "Kim").put(StructuredName.FAMILY_NAME, "Example");
        equal(MAPPER.unsaved(Collections.singleton(ContactMapper.NAME), contact, MAPPER.toPhone(whole)),
                Collections.emptySet());
        contact.name().put(StructuredName.GIVEN_NAME, "Kay").put(StructuredName.DISPLAY_NAME, "Kay Example");
        same(sent(whole, contact), card("FN:Kay Example", "TEL:1", "N:Example;Kay;;;"));

        // Without a name a contact goes by its company, and that isn't written into the name.
        String shop = card("ORG:Example Shop", "FN:", "TEL:555");
        contact = person(shop);
        first(contact, PHONE).put(Phone.NUMBER, "556");
        same(sent(shop, contact), swap(shop, "TEL:555", "TEL:556"));
        contact = person(APPLE_CARD);
        contact.rows.remove(contact.name());
        contact.rows.add(row(StructuredName.CONTENT_ITEM_TYPE));
        check(sent(APPLE_CARD, contact).contains("N:;;;;\r\nFN:Rob\r\n"), "better than nothing");

        // Characters nobody can pass on, and the kind of line break other programs have.
        String note = card("FN:x", "NOTE:old");
        contact = person(note);
        first(contact, Note.CONTENT_ITEM_TYPE).put(Note.NOTE, "a\r\nb\u0007\rc ");
        same(sent(note, contact), swap(note, "NOTE:old", "NOTE:a\\nb\\nc"));
        contact.rows.remove(first(contact, Note.CONTENT_ITEM_TYPE));
        same(sent(note, contact), swap(note, "NOTE:old\r\n", ""));
        String lines = note.replace("\r\n", "\n");
        contact = person(lines);
        contact.rows.add(row(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME, "Ex"));
        same(sent(lines, contact), swap(lines, "END:VCARD", "NICKNAME:Ex\nEND:VCARD"));
    }

    private static void numbers() throws Exception {
        ContactMapper.Contact contact = person(APPLE_CARD);
        first(contact, PHONE).put(Phone.NUMBER, "+1 555 010 0009");
        same(sent(APPLE_CARD, contact), swap(STAMPED, "+1 (555) 010-0001", "+1 555 010 0009"));
        // Another type: the words that say more than that stay.
        contact = person(APPLE_CARD);
        first(contact, PHONE).put(Phone.TYPE, Phone.TYPE_HOME);
        same(sent(APPLE_CARD, contact), swap(STAMPED, "TEL;type=CELL;type=VOICE;type=pref:", "TEL;TYPE=VOICE,pref,home:"));
        // A name of one's own, as Apple and Google write it.
        contact = person(APPLE_CARD);
        first(contact, PHONE).put(Phone.TYPE, Phone.TYPE_CUSTOM).put(Phone.LABEL, "Boat");
        same(sent(APPLE_CARD, contact), swap(STAMPED, "TEL;type=CELL;type=VOICE;type=pref:+1 (555) 010-0001",
                "item6.TEL;TYPE=VOICE,pref:+1 (555) 010-0001\r\nitem6.X-ABLABEL:Boat"));
        contact = person(APPLE_CARD);
        contact.rows(EMAIL).get(1).put(Email.LABEL, "Choir");
        same(sent(APPLE_CARD, contact), swap(STAMPED, "X-ABLabel:Chess club", "X-ABLabel:Choir"));
        contact.rows(EMAIL).get(1).put(Email.TYPE, Email.TYPE_WORK).put(Email.LABEL, null);
        same(sent(APPLE_CARD, contact), swap(STAMPED, "item1.EMAIL;type=INTERNET:club@example.com\r\n"
                + "item1.X-ABLabel:Chess club", "item1.EMAIL;TYPE=INTERNET,work:club@example.com"));
        // Removed, with the name beside it. The other one stays where it is.
        contact = person(APPLE_CARD);
        contact.rows.remove(contact.rows(EMAIL).get(1));
        same(sent(APPLE_CARD, contact), swap(STAMPED,
                "item1.EMAIL;type=INTERNET:club@example.com\r\nitem1.X-ABLabel:Chess club\r\n", ""));
        // Apps write all of them anew, in any order.
        contact = person(APPLE_CARD);
        List<ContactMapper.Row> phones = contact.rows(PHONE);
        contact.rows.removeAll(phones);
        contact.rows.add(row(PHONE, Phone.NUMBER, "+1 555 010 0003", Phone.TYPE, Phone.TYPE_PAGER));
        contact.rows.add(phones.get(1));
        contact.rows.add(row(PHONE, Phone.NUMBER, "", Phone.TYPE, Phone.TYPE_HOME));
        contact.rows.add(phones.get(0));
        same(sent(APPLE_CARD, contact), swap(STAMPED, "+1 555 010 0002\r\n",
                "+1 555 010 0002\r\nTEL;TYPE=pager:+1 555 010 0003\r\n"));

        // Links keep their form as long as that's possible.
        String four = card("FN:x", "TEL;VALUE=uri;TYPE=\"cell,work\";PREF=1:tel:+1-555-010-0003");
        contact = person(four);
        first(contact, PHONE).put(Phone.NUMBER, "+15550100004");
        same(sent(four, contact), swap(four, "+1-555-010-0003", "+15550100004"));
        first(contact, PHONE).put(Phone.NUMBER, "ask for Kim");
        same(sent(four, contact), swap(four, "VALUE=uri;", "", "tel:+1-555-010-0003", "ask for Kim"));
        // Types only Android has travel as names.
        String one = card("FN:x", "TEL;TYPE=home:1");
        contact = person(one);
        first(contact, PHONE).put(Phone.TYPE, Phone.TYPE_ASSISTANT);
        String assistant = sent(one, contact);
        equal(assistant, card("FN:x", "item1.TEL:1", "item1.X-ABLABEL:Assistant"));
        equal(MAPPER.unsaved(Collections.singleton("phones"), contact, MAPPER.toPhone(assistant)), Collections.emptySet());
    }

    private static void others() throws Exception {
        ContactMapper.Contact contact = person(APPLE_CARD);
        first(contact, COMPANY).put(Organization.COMPANY, "Sample Inc.");
        same(sent(APPLE_CARD, contact), swap(STAMPED, "Example Corp\\, Ltd.", "Sample Inc."));
        first(contact, COMPANY).put(Organization.DEPARTMENT, "Sales").put(Organization.TITLE, null);
        same(sent(APPLE_CARD, contact), swap(STAMPED, "Example Corp\\, Ltd.;Research;Team 4", "Sample Inc.;Sales",
                "TITLE:Lead\r\n", ""));
        contact.rows.remove(first(contact, COMPANY));
        same(sent(APPLE_CARD, contact), swap(STAMPED, "ORG:Example Corp\\, Ltd.;Research;Team 4\r\n", "",
                "TITLE:Lead\r\n", ""));

        contact = person(APPLE_CARD);
        first(contact, ADDRESS).put(StructuredPostal.CITY, "Shelbyville");
        same(sent(APPLE_CARD, contact), swap(STAMPED, "Springfield", "Shelbyville"));
        String printed = card("FN:x", "ADR;TYPE=work;LABEL=\"1 Example Rd\":;Floor 3;1 Example Rd;Town;;123;");
        contact = person(printed);
        first(contact, ADDRESS).put(StructuredPostal.STREET, "2 Example Rd");
        same(sent(printed, contact), card("FN:x", "ADR;TYPE=work:;Floor 3;2 Example Rd;Town;;123;"));

        contact = person(APPLE_CARD);
        first(contact, WEBSITE).put(Website.URL, "https://example.org/a;b,c");
        same(sent(APPLE_CARD, contact), swap(STAMPED, "item3.URL;type=pref:https://example.com",
                "item3.URL;type=pref:https://example.org/a\\;b\\,c"));

        // Dates. The birthday has no year, which 3.0 can only say in a roundabout way.
        contact = person(APPLE_CARD);
        contact.rows(DATE).get(0).put(Event.START_DATE, "--04-13");
        same(sent(APPLE_CARD, contact), swap(STAMPED, "1604-04-12", "1604-04-13"));
        contact.rows(DATE).get(0).put(Event.START_DATE, "1990-04-13");
        same(sent(APPLE_CARD, contact), swap(STAMPED, "BDAY;X-APPLE-OMIT-YEAR=1604;VALUE=date:1604-04-12",
                "BDAY;VALUE=date:1990-04-13"));
        contact.rows(DATE).get(1).put(Event.TYPE, Event.TYPE_CUSTOM).put(Event.LABEL, "First day");
        contact.rows(DATE).get(0).put(Event.START_DATE, "--04-12");
        same(sent(APPLE_CARD, contact), swap(STAMPED, "item4.X-ABLabel:_$!<Anniversary>!$_", "item4.X-ABLabel:First day"));
        String four = card("FN:x", "BDAY:19850412T103000Z", "ANNIVERSARY:20100601");
        contact = person(four);
        contact.rows(DATE).get(0).put(Event.START_DATE, "--04-12");
        contact.rows(DATE).get(1).put(Event.START_DATE, "2010-06-02");
        same(sent(four, contact), swap(four, "19850412T103000Z", "--0412T103000Z", "20100601", "20100602"));
        contact.rows.remove(contact.rows(DATE).get(0));
        contact.rows.add(row(DATE, Event.START_DATE, "2001-02-03", Event.TYPE, Event.TYPE_CUSTOM, Event.LABEL, "Moved in"));
        same(sent(four, contact), card("FN:x", "ANNIVERSARY:20100602", "item1.X-ABDATE:20010203",
                "item1.X-ABLABEL:Moved in"));

        contact = person(APPLE_CARD);
        first(contact, RELATION).put(Relation.TYPE, Relation.TYPE_FRIEND);
        same(sent(APPLE_CARD, contact), swap(STAMPED, "item5.X-ABRELATEDNAMES;type=pref:Kim Example\r\n"
                + "item5.X-ABLabel:_$!<Spouse>!$_", "item5.X-ABRELATEDNAMES:Kim Example\r\nitem5.X-ABLabel:_$!<Friend>!$_"));
        String related = card("FN:x", "RELATED;VALUE=text;TYPE=friend:Robin", "RELATED:urn:uuid:1");
        contact = person(related);
        contact.rows.add(row(RELATION, Relation.NAME, "Lee", Relation.TYPE, Relation.TYPE_CUSTOM, Relation.LABEL, "Coach"));
        contact.rows.remove(first(contact, RELATION));
        // Somebody linked to by an address isn't shown on the phone, and stays.
        same(sent(related, contact), card("FN:x", "RELATED:urn:uuid:1", "item1.RELATED;VALUE=text:Lee",
                "item1.X-ABLABEL:Coach"));

        String chats = card("FN:x", "IMPP;TYPE=home:xmpp:kim@example.com", "IMPP;X-SERVICE-TYPE=Signal:x-apple:kim",
                "X-SIP:1");
        contact = person(chats);
        contact.rows(CHAT).get(0).put(Im.DATA, "lee@example.com");
        contact.rows(CHAT).get(1).put(Im.PROTOCOL, Im.PROTOCOL_SKYPE).put(Im.CUSTOM_PROTOCOL, null);
        contact.rows.add(row(CHAT, Im.DATA, "kim", Im.PROTOCOL, Im.PROTOCOL_CUSTOM, Im.CUSTOM_PROTOCOL, "Threema"));
        same(sent(chats, contact), card("FN:x", "IMPP;TYPE=home:xmpp:lee@example.com", "IMPP:skype:kim",
                "IMPP;X-SERVICE-TYPE=Threema:x-apple:kim", "X-SIP:1"));

        String outdated = "BEGIN:VCARD\r\nVERSION:2.1\r\nN:A;B\r\nFN:B A\r\nTEL;HOME:1\r\nEND:VCARD\r\n";
        contact = person(outdated);
        first(contact, PHONE).put(Phone.NUMBER, "2");
        try {
            sent(outdated, contact);
            check(false, "changed an outdated card");
        } catch (DavFormat.UnwritableException expected) {
            check(true, "");
        }
    }

    private static void labelsAndPicture() throws Exception {
        ContactMapper.Contact contact = person(APPLE_CARD);
        contact.labels.remove("Friends");
        contact.labels.add("Choir, old");
        same(sent(APPLE_CARD, contact), swap(STAMPED, "CATEGORIES:Friends,Work\\, old",
                "CATEGORIES:Work\\, old,Choir\\, old"));
        contact.labels.clear();
        same(sent(APPLE_CARD, contact), swap(STAMPED, "CATEGORIES:Friends,Work\\, old\r\n", ""));

        contact = person(APPLE_CARD);
        contact.photo = new byte[]{(byte) 0xff, (byte) 0xd8, 1, 2};
        contact.photoKey = "another";
        String picture = "PHOTO;ENCODING=b;TYPE=JPEG:/9j/4AAQSkZJRgABAQ\r\n ==\r\n";
        same(sent(APPLE_CARD, contact), swap(STAMPED, picture, "", "END:VCARD",
                "PHOTO;ENCODING=b;TYPE=JPEG:/9gBAg==\r\nEND:VCARD"));
        // The same picture, however often it was made smaller, is no change.
        contact = person(APPLE_CARD);
        contact.photo = new byte[]{1};
        same(sent(APPLE_CARD, contact), APPLE_CARD);
        contact.photo = null;
        contact.photoKey = "";
        same(sent(APPLE_CARD, contact), swap(STAMPED, picture, ""));
        // Only known to be there: never to be sent as if it had been removed.
        contact.photoKey = "unreadable";
        try {
            sent(APPLE_CARD, contact);
            check(false, "removed a picture that couldn't be read");
        } catch (DavFormat.UnwritableException expected) {
            check(true, "");
        }
        String linked = card("FN:x", "PHOTO:https://example.com/x.jpg");
        contact = person(linked);
        contact.photo = new byte[]{(byte) 0x89, 'P', 'N', 'G'};
        contact.photoKey = "new";
        same(sent(linked, contact), card("FN:x", "PHOTO:data:image/png;base64,iVBORw=="));
    }

    private static void created() throws Exception {
        ContactMapper.Contact contact = new ContactMapper.Contact();
        contact.rows.add(row(StructuredName.CONTENT_ITEM_TYPE, StructuredName.DISPLAY_NAME, "Kim Example",
                StructuredName.GIVEN_NAME, "Kim", StructuredName.FAMILY_NAME, "Example"));
        contact.rows.add(row(PHONE, Phone.NUMBER, "+1 555 010 0001", Phone.TYPE, Phone.TYPE_MOBILE));
        contact.rows.add(row(PHONE, Phone.NUMBER, "12", Phone.TYPE, Phone.TYPE_CUSTOM, Phone.LABEL, "Boat"));
        contact.rows.add(row(EMAIL, Email.ADDRESS, "kim@example.com", Email.TYPE, Email.TYPE_WORK));
        contact.rows.add(row(ADDRESS, StructuredPostal.STREET, "1 Main Street\nApt 2", StructuredPostal.CITY, "Springfield",
                StructuredPostal.TYPE, StructuredPostal.TYPE_HOME));
        contact.rows.add(row(COMPANY, Organization.COMPANY, "Example, Inc.", Organization.TITLE, "Lead"));
        contact.rows.add(row(DATE, Event.START_DATE, "--04-12", Event.TYPE, Event.TYPE_BIRTHDAY));
        contact.rows.add(row(DATE, Event.START_DATE, "2010-06-01", Event.TYPE, Event.TYPE_ANNIVERSARY));
        contact.rows.add(row(RELATION, Relation.NAME, "Lee", Relation.TYPE, Relation.TYPE_SISTER));
        contact.rows.add(row(CHAT, Im.DATA, "kim", Im.PROTOCOL, Im.PROTOCOL_CUSTOM, Im.CUSTOM_PROTOCOL, "jabber"));
        contact.rows.add(row(WEBSITE, Website.URL, "example.com", Website.TYPE, Website.TYPE_HOMEPAGE));
        contact.rows.add(row(Note.CONTENT_ITEM_TYPE, Note.NOTE, ""));
        contact.labels.add("Friends");
        String made = DavTests.made(MAPPER, contact, "new-1", NOW);
        same(made, crlf("BEGIN:VCARD", "VERSION:3.0", "PRODID:-//System Manager//Contacts sync//EN", "UID:new-1",
                "FN:Kim Example", "N:Example;Kim;;;", "ORG:Example\\, Inc.", "TITLE:Lead",
                "TEL;TYPE=cell:+1 555 010 0001", "item1.TEL:12", "item1.X-ABLABEL:Boat", "EMAIL;TYPE=work:kim@example.com",
                "ADR;TYPE=home:;;1 Main Street\\nApt 2;Springfield;;;", "URL:example.com", "IMPP:xmpp:kim",
                "BDAY;X-APPLE-OMIT-YEAR=1604:1604-04-12", "ANNIVERSARY:2010-06-01", "RELATED;TYPE=sister:Lee",
                "CATEGORIES:Friends", "REV:20261220T120000Z", "END:VCARD"));
        // Nothing about it counts as changed afterwards.
        equal(MAPPER.unsaved(MAPPER.fingerprint(contact).groups(), contact, MAPPER.toPhone(made)), Collections.emptySet());
        // Somebody of whom only a number is known, or nothing at all.
        contact = new ContactMapper.Contact();
        contact.rows.add(row(PHONE, Phone.NUMBER, "12", Phone.TYPE, Phone.TYPE_HOME));
        check(DavTests.made(MAPPER, contact, "u", NOW).contains("\r\nFN:12\r\nN:;;;;\r\nTEL;TYPE=home:12\r\n"), "only a number");
        check(DavTests.made(MAPPER, new ContactMapper.Contact(), "u", NOW).contains("\r\nFN:Unnamed\r\n"), "nothing at all");
        equal(MAPPER.rename(made, "other"), swap(made, "UID:new-1", "UID:other"));
    }

    private static void combining() throws Exception {
        Fingerprint known = MAPPER.fingerprint(person(APPLE_CARD));
        ContactMapper.Contact mine = person(APPLE_CARD);
        first(mine, PHONE).put(Phone.NUMBER, "1");
        mine.labels.add("New");
        String theirs = swap(APPLE_CARD, "NOTE:Line one", "NOTE:Line zero", "CATEGORIES:Friends", "CATEGORIES:Family");
        Set<String> changes = MAPPER.changes(known, mine);
        Set<String> foreign = MAPPER.changes(MAPPER.fingerprint(MAPPER.toPhone(APPLE_CARD)), MAPPER.toPhone(theirs));
        equal(changes.toString(), "[phones, labels]");
        equal(foreign.toString(), "[notes, labels]");
        equal(MAPPER.clashes(changes, foreign, mine, MAPPER.toPhone(theirs)).toString(), "[labels]");
        equal(DavTests.merged(MAPPER, theirs, mine, Collections.singleton("phones"), NOW), swap(theirs, "+1 (555) 010-0001", "1",
                "REV:20260101T000000Z", "REV:20261220T120000Z"));
        // The same change on both sides is nothing to send.
        mine = person(theirs);
        equal(MAPPER.unsaved(MAPPER.changes(known, mine), mine, MAPPER.toPhone(theirs)), Collections.emptySet());
    }

    // ------------------------------------------------------------ anything at all

    private static final String[] WORDS = {"Kim", "a, b; c", "Zoë \\ Co", "two\nlines", "😀", "x", "Lee", "item"};
    private static final int[] PHONE_TYPES = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20};

    private static String word(Random random) {
        return WORDS[random.nextInt(WORDS.length)];
    }

    static String text(Random random) {
        boolean four = random.nextBoolean();
        List<String> lines = new ArrayList<>(Arrays.asList("BEGIN:VCARD", "VERSION:" + (four ? "4.0" : "3.0"), "UID:y",
                "X-UNKNOWN;A=1:" + random.nextInt(99)));
        if (random.nextInt(4) > 0) {
            lines.add("FN:" + ContentLines.escape(word(random)));
        }
        if (random.nextInt(4) > 0) {
            lines.add("N:" + ContentLines.escape(word(random)) + ";" + ContentLines.escape(word(random)) + ";A,B;;");
        }
        if (random.nextBoolean()) {
            lines.add("REV:20260101T000000Z");
        }
        for (int i = 0; i < random.nextInt(4); i++) {
            String[] heads = {"TEL;TYPE=home:", "TEL;TYPE=cell,voice:", "TEL:", "TEL;TYPE=WORK;TYPE=pref:", "item1.TEL:",
                    "TEL;VALUE=uri;TYPE=home:tel:"};
            lines.add(heads[random.nextInt(heads.length)] + "+1555010" + random.nextInt(50));
        }
        if (random.nextBoolean()) {
            lines.add("item1.X-ABLabel:" + (random.nextBoolean() ? "_$!<Mobile>!$_" : "Boat"));
        }
        if (random.nextBoolean()) {
            lines.add("item2.EMAIL;type=INTERNET:a" + random.nextInt(5) + "@example.com");
            lines.add("item2.X-ABLabel:Club");
            lines.add("EMAIL;TYPE=work:b@example.com");
        }
        if (random.nextBoolean()) {
            lines.add("ADR;TYPE=home:;;" + ContentLines.escape(word(random)) + ";Town;;1;Exampleland");
        }
        if (random.nextBoolean()) {
            lines.add("ORG:" + ContentLines.escape(word(random)) + (random.nextBoolean() ? ";Unit;Team" : ""));
            lines.add("TITLE:Boss");
        }
        if (random.nextBoolean()) {
            lines.add(four ? "BDAY:--0412" : "BDAY;X-APPLE-OMIT-YEAR=1604:1604-04-12");
            lines.add("item3.X-ABDATE:2010-06-01");
            lines.add("item3.X-ABLabel:_$!<Anniversary>!$_");
        }
        if (random.nextBoolean()) {
            lines.add(four ? "RELATED;TYPE=friend;VALUE=text:Robin" : "X-ABRELATEDNAMES:Robin");
            lines.add("RELATED:urn:uuid:7");
        }
        if (random.nextBoolean()) {
            lines.add("URL:https://example.com");
            lines.add("IMPP:xmpp:kim@example.com");
            lines.add("NOTE:" + ContentLines.escape(word(random)));
        }
        if (random.nextBoolean()) {
            lines.add("CATEGORIES:One,Two\\, three");
            lines.add("NICKNAME:" + ContentLines.escape(word(random)));
        }
        lines.add("X-SOCIALPROFILE:https://example.com/kim");
        lines.add("END:VCARD");
        return crlf(lines.toArray(new String[0]));
    }

    /** One thing a contacts app can do to a contact. Returns a word for it. */
    static String edit(ContactMapper.Contact contact, Random random) {
        String[] kinds = {PHONE, EMAIL, ADDRESS, WEBSITE, COMPANY, DATE, CHAT, RELATION, Note.CONTENT_ITEM_TYPE,
                Nickname.CONTENT_ITEM_TYPE};
        String kind = kinds[random.nextInt(kinds.length)];
        List<ContactMapper.Row> rows = contact.rows(kind);
        int what = random.nextInt(7);
        String column = ContactMapper.columns(kind)[0];
        if (kind.equals(ADDRESS)) {
            column = StructuredPostal.STREET;
        }
        String text = kind.equals(DATE) ? new String[]{"2001-02-03", "--12-24", "1999-12-31"}[random.nextInt(3)]
                : kind.equals(PHONE) ? "+1 555 010 " + random.nextInt(9) : word(random) + random.nextInt(9);
        if (what == 0) {
            contact.name().put(StructuredName.GIVEN_NAME, text).put(StructuredName.DISPLAY_NAME, text + " Example");
            return "name";
        } else if (what == 1) {
            if (!contact.labels.remove("One")) {
                contact.labels.add("One");
            }
            contact.labels.add("Label " + random.nextInt(4));
            return "labels";
        } else if (what == 2 || rows.isEmpty()) {
            ContactMapper.Row row = row(kind, column, text);
            kinds(row, random);
            contact.rows.add(row);
            return "added " + kind;
        }
        ContactMapper.Row row = rows.get(random.nextInt(rows.size()));
        if (what == 3) {
            contact.rows.remove(row);
            return "removed " + kind;
        } else if (what == 4) {
            kinds(row, random);
            return "type of " + kind;
        } else if (what == 5) {
            Collections.shuffle(contact.rows, random);
            return "order";
        }
        row.put(column, text);
        return "changed " + kind;
    }

    private static void kinds(ContactMapper.Row row, Random random) {
        String kind = row.mimeType;
        int type = kind.equals(PHONE) ? PHONE_TYPES[random.nextInt(PHONE_TYPES.length)]
                : kind.equals(RELATION) ? random.nextInt(15) : kind.equals(DATE) ? random.nextInt(4)
                : kind.equals(WEBSITE) ? random.nextInt(8) : random.nextInt(4);
        if (kind.equals(CHAT)) {
            int protocol = random.nextInt(9) - 1;
            row.put(Im.PROTOCOL, protocol).put(Im.CUSTOM_PROTOCOL, protocol < 0 ? "Chat" + random.nextInt(3) : null);
        } else if (kind.equals(COMPANY)) {
            row.put(Organization.TITLE, random.nextBoolean() ? "Chief" : null);
        } else if (!kind.equals(Note.CONTENT_ITEM_TYPE) && !kind.equals(Nickname.CONTENT_ITEM_TYPE)) {
            row.put(Phone.TYPE, type).put(Phone.LABEL, type == 0 ? "Own " + random.nextInt(3) : null);
        }
    }

    private static void random() throws Exception {
        int rounds = Integer.getInteger("rounds", 20000);
        int written = 0;
        int refused = 0;
        for (int round = 0; round < rounds; round++) {
            Random random = DavTests.random(round + Integer.getInteger("seed", 0));
            String text = text(random);
            ContactMapper.Contact contact = person(text);
            Fingerprint known = MAPPER.fingerprint(contact);
            List<String> edits = new ArrayList<>();
            for (int i = 1 + random.nextInt(3); i > 0; i--) {
                edits.add(edit(contact, random));
            }
            Set<String> changes = MAPPER.unsaved(MAPPER.changes(known, contact), contact, MAPPER.toPhone(text));
            String out;
            try {
                out = DavTests.merged(MAPPER, text, contact, changes, NOW);
            } catch (DavFormat.UnwritableException e) {
                throw new AssertionError("round " + round + " " + edits + " " + changes + ": " + e.getMessage() + "\n" + text);
            }
            written += out.equals(text) ? 0 : 1;
            if (out.equals(text) != changes.isEmpty()) {
                throw new AssertionError("round " + round + " " + edits + " " + changes + " written as\n" + out);
            }
            check(out.contains("X-UNKNOWN;A=1:") && out.contains("X-SOCIALPROFILE:https://example.com/kim")
                    && out.contains("RELATED:urn:uuid:7") == text.contains("RELATED:urn:uuid:7"), "round " + round);
            ContactMapper.Contact after = MAPPER.toPhone(out);
            for (String group : ContactMapper.groups()) {
                boolean mine = changes.contains(group);
                if (!mine && group.equals(ContactMapper.NAME)) {
                    continue;
                }
                equal(ContactMapper.content(after, group), ContactMapper.content(mine ? contact : MAPPER.toPhone(text), group));
            }
            equal(MAPPER.unsaved(changes, contact, after), Collections.emptySet());
            equal(DavTests.merged(MAPPER, out, contact, changes, NOW + 1000L), out);
            String born;
            try {
                born = DavTests.made(MAPPER, contact, "u", NOW);
            } catch (DavFormat.UnwritableException e) {
                throw new AssertionError("round " + round + " " + edits + ": " + e.getMessage() + "\n" + text);
            }
            Set<String> lost = MAPPER.unsaved(MAPPER.fingerprint(contact).groups(), contact, MAPPER.toPhone(born));
            // Nobody can be without any name on the server.
            equal(lost, MAPPER.title(contact).isEmpty() ? Collections.singleton(ContactMapper.NAME)
                    : Collections.emptySet());
        }
        check(written > rounds / 2, "too few of them changed anything: " + written);
        check(refused < rounds / 200 + 1, "too many refused: " + refused);
    }
}
