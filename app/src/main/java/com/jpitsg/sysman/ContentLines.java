package com.jpitsg.sysman;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * The line format calendar events (iCalendar) and contacts (vCard) are stored in, read so that
 * nothing is ever lost: a line nobody changed is written back exactly as it came, to the byte,
 * whether or not this app understands it.
 */
final class ContentLines {
    /** Thrown for text that isn't a usable event or contact. The item is then skipped, not guessed at. */
    static final class DamagedException extends Exception {
        DamagedException(String message) {
            super(message);
        }
    }

    static final class Param {
        /** In capitals, which make no difference in names. */
        final String name;
        /** The name as it was written. */
        private final String spelling;
        final List<String> values = new ArrayList<>();

        Param(String spelling) {
            this.name = spelling.toUpperCase(Locale.US);
            this.spelling = spelling;
        }
    }

    static final class Line {
        /** The line as it was read, with its folds and line ending. Null once it was changed. */
        private String raw;
        private String group;
        /** In capitals, which make no difference in names. */
        final String name;
        /** The name as it was written. */
        private final String spelling;
        final List<Param> params = new ArrayList<>();
        /** Everything after the colon, unfolded but still escaped. */
        private String value;

        Line(String raw, String group, String spelling, String value) {
            this.raw = raw;
            this.group = group;
            this.name = spelling.toUpperCase(Locale.US);
            this.spelling = spelling;
            this.value = value;
        }

        String value() {
            return value;
        }

        /** What ties this line to others that say more about the same thing, or "". */
        String group() {
            return group;
        }

        void setGroup(String next) {
            if (!next.equals(group)) {
                group = next;
                raw = null;
            }
        }

        /** The value as plain text. */
        String text() {
            return unescape(value);
        }

        void setValue(String next) {
            if (!next.equals(value)) {
                value = next;
                raw = null;
            }
        }

        /** The first value of a parameter, or "". */
        String param(String paramName) {
            for (Param param : params) {
                if (param.name.equals(paramName) && !param.values.isEmpty()) {
                    return param.values.get(0);
                }
            }
            return "";
        }

        boolean hasParam(String paramName) {
            for (Param param : params) {
                if (param.name.equals(paramName)) {
                    return true;
                }
            }
            return false;
        }

        /** Every value of a parameter, lower case, however the list was written. */
        List<String> paramList(String paramName) {
            List<String> out = new ArrayList<>();
            for (Param param : params) {
                if (param.name.equals(paramName)) {
                    for (String one : param.values) {
                        for (String part : one.split(",")) {
                            if (!part.trim().isEmpty()) {
                                out.add(part.trim().toLowerCase(Locale.US));
                            }
                        }
                    }
                }
            }
            return out;
        }

        /** Replaces a parameter, or removes it when {@code next} is null. */
        void setParam(String paramName, String next) {
            if (next != null && next.equals(param(paramName)) || next == null && !hasParam(paramName)) {
                return;
            }
            Param target = null;
            for (int i = params.size() - 1; i >= 0; i--) {
                if (params.get(i).name.equals(paramName)) {
                    target = params.get(i);
                    if (next == null) {
                        params.remove(i);
                    }
                }
            }
            if (next != null) {
                if (target == null) {
                    target = new Param(paramName);
                    params.add(target);
                }
                target.values.clear();
                target.values.add(next);
            }
            raw = null;
        }

        /** An independent copy; as long as neither is changed, both are written as they were read. */
        Line copy() {
            Line line = new Line(raw, group, spelling, value);
            for (Param param : params) {
                Param copy = new Param(param.spelling);
                copy.values.addAll(param.values);
                line.params.add(copy);
            }
            return line;
        }

        /** The line in one piece, for comparing. */
        String logical() {
            return logical(false);
        }

        private String logical(boolean asWritten) {
            StringBuilder out = new StringBuilder();
            if (!group.isEmpty()) {
                out.append(group).append('.');
            }
            out.append(asWritten ? spelling : name);
            for (Param param : params) {
                out.append(';').append(asWritten ? param.spelling : param.name);
                if (param.values.isEmpty()) {
                    continue;
                }
                out.append('=');
                for (int i = 0; i < param.values.size(); i++) {
                    out.append(i == 0 ? "" : ",").append(quoteParam(param.values.get(i)));
                }
            }
            return out.append(':').append(value).toString();
        }
    }

    /** Everything between a BEGIN and its END. */
    static final class Block {
        final String name;
        private final Line begin;
        private Line end;
        /** {@link Line}s and {@link Block}s in their order. */
        private final List<Object> content = new ArrayList<>();

        Block(String name, Line begin) {
            this.name = name;
            this.begin = begin;
        }

        static Block create(String name) {
            Block block = new Block(name, new Line(null, "", "BEGIN", name));
            block.end = new Line(null, "", "END", name);
            return block;
        }

        List<Line> lines() {
            List<Line> out = new ArrayList<>();
            for (Object item : content) {
                if (item instanceof Line) {
                    out.add((Line) item);
                }
            }
            return out;
        }

        List<Line> lines(String lineName) {
            List<Line> out = new ArrayList<>();
            for (Object item : content) {
                if (item instanceof Line && ((Line) item).name.equals(lineName)) {
                    out.add((Line) item);
                }
            }
            return out;
        }

        Line line(String lineName) {
            for (Object item : content) {
                if (item instanceof Line && ((Line) item).name.equals(lineName)) {
                    return (Line) item;
                }
            }
            return null;
        }

        List<Block> blocks(String blockName) {
            List<Block> out = new ArrayList<>();
            for (Object item : content) {
                if (item instanceof Block && (blockName == null || ((Block) item).name.equals(blockName))) {
                    out.add((Block) item);
                }
            }
            return out;
        }

        /** Adds a line after the last of its kind, else before the first inner block, else at the end. */
        Line add(String group, String lineName, String value) {
            Line line = new Line(null, group, lineName, value);
            int at = content.size();
            for (int i = content.size() - 1; i >= 0; i--) {
                Object item = content.get(i);
                if (item instanceof Line && ((Line) item).name.equals(lineName)) {
                    at = i + 1;
                    break;
                }
                if (item instanceof Block) {
                    at = i;
                }
            }
            content.add(at, line);
            return line;
        }

        /** Adds a line right behind another one. */
        Line addBehind(Line other, String group, String lineName, String value) {
            Line line = new Line(null, group, lineName, value);
            int at = content.indexOf(other);
            content.add(at < 0 ? content.size() : at + 1, line);
            return line;
        }

        void add(Block block) {
            content.add(block);
        }

        /** Adds a block in front of the first one called {@code blockName}, or at the end. */
        void addBefore(String blockName, Block block) {
            for (int i = 0; i < content.size(); i++) {
                if (content.get(i) instanceof Block && ((Block) content.get(i)).name.equals(blockName)) {
                    content.add(i, block);
                    return;
                }
            }
            content.add(block);
        }

        /** Adds a block right behind the last one called {@code blockName}, or at the end. */
        void addAfter(String blockName, Block block) {
            for (int i = content.size() - 1; i >= 0; i--) {
                if (content.get(i) instanceof Block && ((Block) content.get(i)).name.equals(blockName)) {
                    content.add(i + 1, block);
                    return;
                }
            }
            content.add(block);
        }

        /** An independent copy with everything inside. */
        Block copy() {
            Block block = new Block(name, begin.copy());
            block.end = end.copy();
            for (Object item : content) {
                block.content.add(item instanceof Line ? ((Line) item).copy() : ((Block) item).copy());
            }
            return block;
        }

        void remove(Object item) {
            for (int i = 0; i < content.size(); i++) {
                if (content.get(i) == item) {
                    content.remove(i);
                    return;
                }
            }
        }
    }

    /** Lines that can hold whole files: pictures, sounds, documents. */
    private static final List<String> ATTACHMENTS = Arrays.asList("ATTACH", "KEY", "LOGO", "PHOTO", "SOUND");
    /** An address of one is shorter than this. */
    private static final int MAX_ADDRESS = 4000;

    /** A text without the files in it, for a copy that only serves to put back other details. */
    static String slim(Document document) {
        slim(document.root);
        return document.text();
    }

    private static void slim(Block block) {
        for (Line line : block.lines()) {
            if (ATTACHMENTS.contains(line.name) && line.value.length() > MAX_ADDRESS) {
                block.remove(line);
            }
        }
        for (Block inner : block.blocks(null)) {
            slim(inner);
        }
    }

    /** A whole file. */
    static final class Document {
        private final String before;
        final Block root;
        private final String after;
        private final String lineEnding;

        /** A new file around {@code root}, with the line endings both formats ask for. */
        Document(Block root) {
            this("", root, "", "\r\n");
        }

        Document(String before, Block root, String after, String lineEnding) {
            this.before = before;
            this.root = root;
            this.after = after;
            this.lineEnding = lineEnding;
        }

        String text() {
            StringBuilder out = new StringBuilder(before);
            write(root, out);
            return out.append(after).toString();
        }

        private void write(Block block, StringBuilder out) {
            write(block.begin, out);
            for (Object item : block.content) {
                if (item instanceof Line) {
                    write((Line) item, out);
                } else {
                    write((Block) item, out);
                }
            }
            write(block.end, out);
        }

        private void write(Line line, StringBuilder out) {
            out.append(line.raw != null ? line.raw : fold(line.logical(true), lineEnding));
        }
    }

    private ContentLines() {
    }

    // ------------------------------------------------------------
    //  Reading
    // ------------------------------------------------------------

    /** Reads the first {@code rootName} in {@code text}; whatever surrounds it is kept as it is. */
    static Document parse(String text, String rootName) throws DamagedException {
        List<String> raws = logicalLines(text);
        StringBuilder before = new StringBuilder();
        StringBuilder after = new StringBuilder();
        ArrayList<Block> open = new ArrayList<>();
        Block root = null;
        boolean done = false;
        boolean quotedPrintable = text.contains("QUOTED-PRINTABLE") || text.contains("quoted-printable");
        for (int i = 0; i < raws.size(); i++) {
            String raw = raws.get(i);
            if (done) {
                after.append(raw);
                continue;
            }
            Line line = line(raw);
            if (quotedPrintable && isQuotedPrintable(line)) {
                // vCard 2.1 continues such a line with a "=" at its end.
                while (line.value.endsWith("=") && i + 1 < raws.size()) {
                    raw = raw + raws.get(++i);
                    line = line(raw.replaceAll("=\\r?\\n", ""));
                    line.raw = raw;
                }
            }
            if (line.name.equals("BEGIN")) {
                Block block = new Block(line.value.trim().toUpperCase(Locale.US), line);
                if (open.isEmpty()) {
                    if (!block.name.equals(rootName)) {
                        throw new DamagedException("not a " + rootName);
                    }
                    root = block;
                } else {
                    open.get(open.size() - 1).content.add(block);
                }
                if (open.size() > 16) {
                    throw new DamagedException("nested too deeply");
                }
                open.add(block);
            } else if (line.name.equals("END")) {
                if (open.isEmpty() || !open.get(open.size() - 1).name.equals(line.value.trim().toUpperCase(Locale.US))) {
                    throw new DamagedException("END without its BEGIN");
                }
                open.remove(open.size() - 1).end = line;
                done = open.isEmpty();
            } else if (open.isEmpty()) {
                if (!raw.trim().isEmpty() && !raw.trim().equals("\uFEFF")) {
                    throw new DamagedException("not a " + rootName);
                }
                before.append(raw);
            } else {
                open.get(open.size() - 1).content.add(line);
            }
        }
        if (root == null || !done) {
            throw new DamagedException(root == null ? "not a " + rootName : "cut off");
        }
        return new Document(before.toString(), root, after.toString(), text.contains("\r\n") ? "\r\n" : "\n");
    }

    private static boolean isQuotedPrintable(Line line) {
        return line.paramList("ENCODING").contains("quoted-printable")
                || line.paramList("TYPE").contains("quoted-printable");
    }

    /** Physical lines joined with their continuations, each still with every character it had. */
    private static List<String> logicalLines(String text) {
        List<String> out = new ArrayList<>();
        int start = 0;
        int length = text.length();
        if (length > 0 && text.charAt(0) == '\uFEFF') {
            out.add("\uFEFF");
            start = 1;
        }
        int lineStart = start;
        int i = start;
        while (i < length) {
            int newline = text.indexOf('\n', i);
            int next = newline < 0 ? length : newline + 1;
            boolean continued = next < length && (text.charAt(next) == ' ' || text.charAt(next) == '\t');
            if (!continued) {
                out.add(text.substring(lineStart, next));
                lineStart = next;
            }
            i = next;
        }
        return out;
    }

    private static String unfold(String raw) {
        String text = raw;
        if (text.endsWith("\n")) {
            text = text.substring(0, text.length() - 1);
        }
        if (text.endsWith("\r")) {
            text = text.substring(0, text.length() - 1);
        }
        if (text.indexOf('\n') < 0) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                if (out.length() > 0 && out.charAt(out.length() - 1) == '\r') {
                    out.setLength(out.length() - 1);
                }
                i++;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static Line line(String raw) {
        String text = unfold(raw);
        int length = text.length();
        int i = 0;
        while (i < length && ";:".indexOf(text.charAt(i)) < 0) {
            i++;
        }
        if (i == length) {
            // No colon, so no name. Kept as it is and otherwise left alone.
            return new Line(raw, "", "", text);
        }
        String name = text.substring(0, i);
        String group = "";
        int dot = name.indexOf('.');
        if (dot > 0) {
            group = name.substring(0, dot);
            name = name.substring(dot + 1);
        }
        Line line = new Line(raw, group, name.trim(), "");
        while (i < length && text.charAt(i) == ';') {
            int start = ++i;
            while (i < length && "=;:".indexOf(text.charAt(i)) < 0) {
                i++;
            }
            String paramName = text.substring(start, i).trim();
            if (i >= length || text.charAt(i) != '=') {
                // vCard 2.1 leaves out "TYPE=".
                if (!paramName.isEmpty()) {
                    Param type = new Param("TYPE");
                    type.values.add(paramName);
                    line.params.add(type);
                }
                continue;
            }
            Param param = new Param(paramName);
            do {
                i++;
                StringBuilder value = new StringBuilder();
                if (i < length && text.charAt(i) == '"') {
                    i++;
                    while (i < length && text.charAt(i) != '"') {
                        value.append(text.charAt(i++));
                    }
                    i++;
                }
                while (i < length && ",;:".indexOf(text.charAt(i)) < 0) {
                    value.append(text.charAt(i++));
                }
                param.values.add(decodeParam(value.toString()));
            } while (i < length && text.charAt(i) == ',');
            line.params.add(param);
        }
        line.value = i < length ? text.substring(i + 1) : "";
        return line;
    }

    /** RFC 6868: how parameters carry quotes and line breaks. */
    private static String decodeParam(String value) {
        if (value.indexOf('^') < 0) {
            return value;
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            char next = i + 1 < value.length() ? value.charAt(i + 1) : 0;
            if (c == '^' && (next == 'n' || next == '^' || next == '\'')) {
                out.append(next == 'n' ? '\n' : next == '^' ? '^' : '"');
                i++;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String quoteParam(String value) {
        String text = value.replace("^", "^^").replace("\r\n", "^n").replace("\n", "^n").replace("\"", "^'");
        for (int i = 0; i < text.length(); i++) {
            if (",;:".indexOf(text.charAt(i)) >= 0) {
                return "\"" + text + "\"";
            }
        }
        return text;
    }

    // ------------------------------------------------------------
    //  Writing
    // ------------------------------------------------------------

    /** Breaks a line after 75 bytes as both formats ask, never inside a character. */
    static String fold(String line, String lineEnding) {
        StringBuilder out = new StringBuilder(line.length() + 16);
        int used = 0;
        for (int i = 0; i < line.length(); ) {
            int c = line.codePointAt(i);
            int bytes = c < 0x80 ? 1 : c < 0x800 ? 2 : c < 0x10000 ? 3 : 4;
            if (used + bytes > 75) {
                out.append(lineEnding).append(' ');
                used = 1;
            }
            out.appendCodePoint(c);
            used += bytes;
            i += Character.charCount(c);
        }
        return out.append(lineEnding).toString();
    }

    /**
     * Text as both formats can carry it: one kind of line break and none of the control characters
     * that neither allows and that make a server's whole answer unreadable.
     */
    static String clean(String text) {
        StringBuilder out = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean pair = Character.isHighSurrogate(c) && i + 1 < text.length()
                    && Character.isLowSurrogate(text.charAt(i + 1));
            boolean good = pair || c == '\n' || c == '\t'
                    || c >= ' ' && c != 0x7f && !Character.isSurrogate(c) && c != 0xfffe && c != 0xffff;
            if (!good && out == null) {
                out = new StringBuilder(text.length()).append(text, 0, i);
            }
            if (c == '\r') {
                if (i + 1 >= text.length() || text.charAt(i + 1) != '\n') {
                    out.append('\n');
                }
            } else if (good && out != null) {
                out.append(c);
                if (pair) {
                    out.append(text.charAt(i + 1));
                }
            }
            if (pair) {
                i++;
            }
        }
        return out == null ? text : out.toString();
    }

    static String escape(String text) {
        return text.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,")
                .replace("\r\n", "\\n").replace("\n", "\\n").replace("\r", "\\n");
    }

    static String unescape(String value) {
        if (value.indexOf('\\') < 0) {
            return value;
        }
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length()) {
                char next = value.charAt(++i);
                if (next == 'n' || next == 'N') {
                    out.append('\n');
                } else if (next == '\\' || next == ';' || next == ',' || next == ':') {
                    out.append(next);
                } else {
                    out.append(c).append(next);
                }
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** The parts between separators that aren't escaped. The parts themselves stay escaped. */
    static List<String> split(String value, char separator) {
        List<String> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == separator) {
                out.add(value.substring(start, i));
                start = i + 1;
            }
        }
        out.add(value.substring(start));
        return out;
    }

    static String join(List<String> parts, char separator) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                out.append(separator);
            }
            out.append(parts.get(i));
        }
        return out.toString();
    }

    static String decodeQuotedPrintable(String value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] raw = value.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] == '=' && i + 2 < raw.length) {
                int high = Character.digit(raw[i + 1], 16);
                int low = Character.digit(raw[i + 2], 16);
                if (high >= 0 && low >= 0) {
                    out.write(high << 4 | low);
                    i += 2;
                    continue;
                }
            }
            out.write(raw[i]);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------
    //  Comparing
    // ------------------------------------------------------------

    /**
     * The names of the lines in {@code before} that {@code after} no longer has in the same form,
     * each once. "VALARM/TRIGGER" for a line inside an inner block.
     */
    static List<String> missing(Block before, Block after) {
        List<String> had = new ArrayList<>();
        List<String> has = new ArrayList<>();
        List<String> names = new ArrayList<>();
        collect(before, "", had, names);
        collect(after, "", has, null);
        List<String> out = new ArrayList<>();
        java.util.HashMap<String, Integer> left = new java.util.HashMap<>();
        for (String line : has) {
            Integer count = left.get(line);
            left.put(line, count == null ? 1 : count + 1);
        }
        for (int i = 0; i < had.size(); i++) {
            Integer count = left.get(had.get(i));
            if (count != null && count > 0) {
                left.put(had.get(i), count - 1);
            } else if (!out.contains(names.get(i))) {
                out.add(names.get(i));
            }
        }
        return out;
    }

    private static void collect(Block block, String path, List<String> lines, List<String> names) {
        for (Object item : block.content) {
            if (item instanceof Line) {
                Line line = (Line) item;
                if (line.name.isEmpty() && line.value.trim().isEmpty()) {
                    continue;
                }
                lines.add(path + line.logical());
                if (names != null) {
                    names.add(path + (line.name.isEmpty() ? "?" : line.name));
                }
            } else {
                collect((Block) item, path + ((Block) item).name + "/", lines, names);
            }
        }
    }
}
