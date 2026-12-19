package com.jpitsg.sysman;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.xml.parsers.SAXParserFactory;

/**
 * Reads the replies of calendar and contacts servers.
 *
 * <p>A reply only counts as a list when it is complete: status 207, readable to its last tag, and
 * with the right outermost element. Anything else (an error page, a Wi-Fi login page, a cut
 * connection) is an error and never an empty list, because an empty list would mean "everything was
 * deleted".
 */
final class DavXml {
    static final String DAV = "DAV:";
    static final String CALDAV = "urn:ietf:params:xml:ns:caldav";
    static final String CARDDAV = "urn:ietf:params:xml:ns:carddav";
    static final String CALSERVER = "http://calendarserver.org/ns/";
    static final String APPLE = "http://apple.com/ns/ical/";
    static final String NEXTCLOUD = "http://nextcloud.com/ns";
    static final String OWNCLOUD = "http://owncloud.org/ns";
    private static final int MAX_DEPTH = 64;

    /** One XML element with everything inside it. Names are "{namespace}name". */
    static final class Node {
        final String name;
        final List<Node> children = new ArrayList<>();
        final Map<String, String> attributes = new LinkedHashMap<>();
        String text = "";

        Node(String name) {
            this.name = name;
        }

        Node child(String childName) {
            for (Node child : children) {
                if (child.name.equals(childName)) {
                    return child;
                }
            }
            return null;
        }

        List<Node> children(String childName) {
            List<Node> out = new ArrayList<>();
            for (Node child : children) {
                if (child.name.equals(childName)) {
                    out.add(child);
                }
            }
            return out;
        }

        boolean has(String childName) {
            return child(childName) != null;
        }
    }

    /** What the server says about one address. */
    static final class Entry {
        final URI uri;
        /** The status of the address itself when the server gives one instead of details; else 0. */
        final int status;
        /** The details it did return (status 200), by name. */
        final Map<String, Node> found = new LinkedHashMap<>();
        /** Details it refused or doesn't have, with the status. */
        final Map<String, Integer> missing = new LinkedHashMap<>();

        Entry(URI uri, int status) {
            this.uri = uri;
            this.status = status;
        }

        String text(String name) {
            Node node = found.get(name);
            return node == null ? "" : node.text.trim();
        }
    }

    private DavXml() {
    }

    static String name(String namespace, String local) {
        return "{" + namespace + "}" + local;
    }

    static List<Entry> multistatus(DavHttp.Response response, String what) throws IOException {
        if (response.status != 207) {
            if (response.status >= 200 && response.status < 400) {
                throw new DavException(DavException.PROTOCOL, response.status,
                        what + ": the answer isn't a list");
            }
            throw DavException.forStatus(response.status, what);
        }
        Node root = parse(response.text());
        if (!root.name.equals(name(DAV, "multistatus"))) {
            throw new DavException(DavException.PROTOCOL, 207, what + ": the answer isn't a list");
        }
        List<Entry> out = new ArrayList<>();
        for (Node item : root.children(name(DAV, "response"))) {
            int status = 0;
            Node statusNode = item.child(name(DAV, "status"));
            if (statusNode != null) {
                status = status(statusNode.text);
            }
            if (status == 507) {
                throw new DavException(DavException.PROTOCOL, 507, what + ": the server cut the list short");
            }
            List<Node> propstats = item.children(name(DAV, "propstat"));
            for (Node href : item.children(name(DAV, "href"))) {
                Entry entry = new Entry(DavUrl.resolve(response.uri, href.text), status);
                for (Node propstat : propstats) {
                    Node state = propstat.child(name(DAV, "status"));
                    int code = state == null ? 200 : status(state.text);
                    Node props = propstat.child(name(DAV, "prop"));
                    if (props == null) {
                        continue;
                    }
                    for (Node prop : props.children) {
                        if (code >= 200 && code < 300) {
                            entry.found.put(prop.name, prop);
                        } else {
                            entry.missing.put(prop.name, code);
                        }
                    }
                }
                out.add(entry);
            }
        }
        return out;
    }

    private static int status(String line) {
        String[] parts = line.trim().split("\\s+");
        try {
            return Integer.parseInt(parts.length > 1 ? parts[1] : parts[0]);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static Node parse(String xml) throws IOException {
        String text = xml;
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        if (declaresTypes(text)) {
            // Document types are how XML pulls in files or unfolds into gigabytes. No such
            // server needs them.
            throw new DavException(DavException.PROTOCOL, "The server's answer can't be read safely");
        }
        Builder builder = new Builder();
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            org.xml.sax.XMLReader reader = factory.newSAXParser().getXMLReader();
            reader.setContentHandler(builder);
            reader.setErrorHandler(builder);
            reader.setEntityResolver(builder);
            reader.parse(new InputSource(new StringReader(text)));
        } catch (SAXException | javax.xml.parsers.ParserConfigurationException e) {
            throw new DavException(DavException.PROTOCOL, 0, "The server's answer can't be read", "", e);
        }
        if (builder.root == null) {
            throw new DavException(DavException.PROTOCOL, "The server's answer is empty");
        }
        return builder.root;
    }

    /** Whether a document type comes before the first element, the only place it may be. */
    private static boolean declaresTypes(String text) {
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c != '<') {
                i++;
            } else if (text.startsWith("<?", i)) {
                i = end(text, "?>", i);
            } else if (text.startsWith("<!--", i)) {
                i = end(text, "-->", i);
            } else {
                return text.startsWith("<!", i);
            }
        }
        return false;
    }

    private static int end(String text, String mark, int from) {
        int at = text.indexOf(mark, from);
        return at < 0 ? text.length() : at + mark.length();
    }

    private static final class Builder extends DefaultHandler {
        Node root;
        private final ArrayList<Node> open = new ArrayList<>();
        private final ArrayList<StringBuilder> texts = new ArrayList<>();

        @Override
        public void startElement(String uri, String local, String qualified, Attributes attributes)
                throws SAXException {
            if (open.size() >= MAX_DEPTH) {
                throw new SAXException("nested too deeply");
            }
            Node node = new Node(name(uri == null ? "" : uri, local));
            for (int i = 0; i < attributes.getLength(); i++) {
                node.attributes.put(attributes.getLocalName(i), attributes.getValue(i));
            }
            if (open.isEmpty()) {
                root = node;
            } else {
                open.get(open.size() - 1).children.add(node);
            }
            open.add(node);
            texts.add(new StringBuilder());
        }

        @Override
        public void characters(char[] chars, int start, int length) {
            if (!texts.isEmpty()) {
                texts.get(texts.size() - 1).append(chars, start, length);
            }
        }

        @Override
        public void endElement(String uri, String local, String qualified) {
            int last = open.size() - 1;
            open.remove(last).text = texts.remove(last).toString();
        }

        @Override
        public InputSource resolveEntity(String publicId, String systemId) {
            return new InputSource(new StringReader(""));
        }

        @Override
        public void fatalError(org.xml.sax.SAXParseException e) throws SAXException {
            throw e;
        }
    }

    static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
