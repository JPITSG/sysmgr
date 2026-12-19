package com.jpitsg.sysman;

import java.io.IOException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Brings one calendar or address book on the phone up to date with the server.
 *
 * <p>It knows the server and the phone only through {@link Server} and {@link Store}, so the rules
 * that matter can be tested against a pretend one of each:
 * <ul>
 *   <li>Only a complete list from the server can make something disappear from the phone.</li>
 *   <li>When much of it is suddenly gone, the phone keeps it until the user has agreed.</li>
 *   <li>It can be interrupted anywhere. Every item carries its own version tag, and the
 *       collection's token is stored last, so the next run carries on where this one stopped.</li>
 * </ul>
 */
final class DavSyncEngine {
    /** Even when nothing seems to have changed, everything is compared this often. */
    static final long COMPARE_AGAIN_MILLIS = 7L * 24 * 60 * 60_000;
    /** More items gone than this, and over a quarter of all, needs the user's word. */
    static final int GONE_LIMIT = 10;

    /** An event or contact as the server sent it. */
    static final class Item {
        final String tag;
        final String text;
        /** Why it can't be used, or "". */
        final String damage;

        Item(String tag, String text) {
            this(tag, text, "");
        }

        private Item(String tag, String text, String damage) {
            this.tag = tag;
            this.text = text;
            this.damage = damage;
        }

        static Item damaged(String reason) {
            return new Item("", "", reason);
        }
    }

    interface Server {
        /** The version tags of everything in the collection, by file name. Complete, or an exception. */
        Map<String, String> tags(String uri, String kind) throws IOException;

        int batchSize(String kind);

        /** Some items. One that is missing from the answer is gone; one that can't be used says so. */
        Map<String, Item> fetch(String uri, String kind, List<String> files) throws IOException;
    }

    /** What became of an item handed to the phone. */
    static final class Written {
        static final int NEW = 0;
        static final int CHANGED = 1;
        /** Already like that on the phone. */
        static final int SAME = 2;
        /** Edited on the phone just now; the next run deals with it. */
        static final int BUSY = 3;
        /** Not an event or contact this app can show. */
        static final int UNUSABLE = 4;
        /** Deliberately left out, like a group stored as a contact. */
        static final int IGNORED = 5;

        final int outcome;
        /** What the self-check found, empty when nothing would be lost. */
        final List<String> problems;

        Written(int outcome, List<String> problems) {
            this.outcome = outcome;
            this.problems = problems == null ? Collections.<String>emptyList() : problems;
        }
    }

    interface Store {
        State state() throws IOException;

        void saveState(State state) throws IOException;

        /** Puts back what was changed on the phone, as nothing is sent in this version. Returns how many items. */
        int undoLocalChanges() throws IOException;

        /** The version tag of every item on the phone, by file name; "" where it has to be fetched again. */
        Map<String, String> tags() throws IOException;

        /** @param announce whether the change is listed in History, which a first download isn't. */
        Written write(String file, String tag, String text, boolean announce) throws IOException;

        /** Saves a copy to History and removes the item. False when it has to stay for now. */
        boolean remove(String file) throws IOException;
    }

    interface Progress {
        void onProgress(int done, int total);

        boolean stopped();
    }

    /** What is remembered about a collection. It is kept beside the data, so the two can't disagree. */
    static final class State {
        String token = "";
        long comparedAt;
        int version;
        /** Items that can't be used, with the tag they had: there is no point in fetching those again. */
        final Map<String, String> unusable = new LinkedHashMap<>();
        /** Like {@link #unusable}, but left out on purpose and not worth mentioning. */
        final Map<String, String> ignored = new LinkedHashMap<>();
        /** Items in which the self-check found something, and what. */
        final Map<String, String> problems = new LinkedHashMap<>();

        static State read(String text) {
            State state = new State();
            for (String line : (text == null ? "" : text).split("\n")) {
                String[] parts = line.split("\t", -1);
                try {
                    for (int i = 1; i < parts.length; i++) {
                        parts[i] = URLDecoder.decode(parts[i], "UTF-8");
                    }
                    if (parts[0].equals("token")) {
                        state.token = parts[1];
                    } else if (parts[0].equals("compared")) {
                        state.comparedAt = Long.parseLong(parts[1]);
                    } else if (parts[0].equals("version")) {
                        state.version = Integer.parseInt(parts[1]);
                    } else if (parts[0].equals("unusable")) {
                        state.unusable.put(parts[1], parts[2]);
                    } else if (parts[0].equals("ignored")) {
                        state.ignored.put(parts[1], parts[2]);
                    } else if (parts[0].equals("problem")) {
                        state.problems.put(parts[1], parts[2]);
                    }
                } catch (Exception ignored) {
                    // A line that can't be read only costs a fresh comparison.
                }
            }
            return state;
        }

        String write() {
            StringBuilder out = new StringBuilder();
            line(out, "token", token);
            line(out, "compared", Long.toString(comparedAt));
            line(out, "version", Integer.toString(version));
            for (Map.Entry<String, String> entry : unusable.entrySet()) {
                line(out, "unusable", entry.getKey(), entry.getValue());
            }
            for (Map.Entry<String, String> entry : ignored.entrySet()) {
                line(out, "ignored", entry.getKey(), entry.getValue());
            }
            for (Map.Entry<String, String> entry : problems.entrySet()) {
                line(out, "problem", entry.getKey(), entry.getValue());
            }
            return out.toString();
        }

        private static void line(StringBuilder out, String name, String... values) {
            out.append(name);
            for (String value : values) {
                try {
                    out.append('\t').append(URLEncoder.encode(value, "UTF-8"));
                } catch (java.io.UnsupportedEncodingException e) {
                    throw new IllegalStateException(e);
                }
            }
            out.append('\n');
        }
    }

    static final class Result {
        /** True when the server had nothing new and nothing was compared. */
        boolean unchanged;
        int added;
        int changed;
        int removed;
        /** Changes made on the phone that were put back. */
        int undone;
        int unusable;
        /** Items that were being edited and wait for the next run. */
        int left;
        /** Items the server no longer lists, kept until the user has answered. */
        final List<String> held = new ArrayList<>();
    }

    private final Server server;
    private final Store store;
    private final Progress progress;

    DavSyncEngine(Server server, Store store, Progress progress) {
        this.server = server;
        this.store = store;
        this.progress = progress;
    }

    /**
     * @param token the collection's token, read before this is called
     * @param version the version of the translation; a new one fetches everything again
     * @param approved items the user has agreed to lose
     */
    Result run(String uri, String kind, String token, int version, Set<String> approved, long now)
            throws IOException {
        Result result = new Result();
        State state = store.state();
        boolean firstTime = state.comparedAt == 0;
        result.undone = store.undoLocalChanges();
        Map<String, String> local = store.tags();
        boolean retranslate = state.version != version && !local.isEmpty();
        if (!retranslate) {
            // Said right away, so that an interrupted first download carries on instead of starting over.
            state.version = version;
        }
        boolean waiting = retranslate || local.containsValue("") || !Collections.disjoint(approved, local.keySet());
        long age = now - state.comparedAt;
        if (!waiting && !token.isEmpty() && token.equals(state.token) && age >= 0 && age < COMPARE_AGAIN_MILLIS) {
            result.unchanged = true;
            result.unusable = state.unusable.size();
            return result;
        }
        checkStopped();

        Map<String, String> remote = server.tags(uri, kind);
        state.unusable.keySet().retainAll(remote.keySet());
        state.ignored.keySet().retainAll(remote.keySet());
        removeGone(local, remote, approved, state, result);

        List<String> wanted = new ArrayList<>();
        for (Map.Entry<String, String> entry : remote.entrySet()) {
            String file = entry.getKey();
            String tag = entry.getValue();
            boolean known = !tag.isEmpty() && !retranslate && (tag.equals(local.get(file))
                    || tag.equals(state.unusable.get(file)) || tag.equals(state.ignored.get(file)));
            if (!known) {
                wanted.add(file);
            }
        }
        int batch = server.batchSize(kind);
        for (int from = 0; from < wanted.size(); from += batch) {
            checkStopped();
            progress.onProgress(from, wanted.size());
            List<String> files = wanted.subList(from, Math.min(from + batch, wanted.size()));
            Map<String, Item> items = server.fetch(uri, kind, files);
            for (String file : files) {
                checkStopped();
                Item item = items.get(file);
                if (item != null) {
                    take(file, item, remote.get(file), !firstTime && !retranslate, state, result);
                }
            }
            // The items carry their own tags; this keeps what else was found out about them.
            store.saveState(state);
        }
        progress.onProgress(wanted.size(), wanted.size());

        result.unusable = state.unusable.size();
        if (result.left == 0) {
            state.token = token;
            state.version = version;
            state.comparedAt = now;
        }
        store.saveState(state);
        return result;
    }

    private void removeGone(Map<String, String> local, Map<String, String> remote, Set<String> approved,
                            State state, Result result) throws IOException {
        List<String> gone = new ArrayList<>();
        List<String> doubtful = new ArrayList<>();
        for (String file : local.keySet()) {
            if (!remote.containsKey(file)) {
                (approved.contains(file) ? gone : doubtful).add(file);
            }
        }
        if (doubtful.size() > GONE_LIMIT && doubtful.size() * 4 > local.size()) {
            result.held.addAll(doubtful);
        } else {
            gone.addAll(doubtful);
        }
        for (String file : gone) {
            checkStopped();
            if (store.remove(file)) {
                result.removed++;
                state.problems.remove(file);
            } else {
                result.left++;
            }
        }
    }

    private void take(String file, Item item, String listedTag, boolean announce, State state, Result result)
            throws IOException {
        String tag = item.tag.isEmpty() ? listedTag : item.tag;
        Written written = item.damage.isEmpty() ? store.write(file, tag, item.text, announce)
                : new Written(Written.UNUSABLE, null);
        state.unusable.remove(file);
        state.ignored.remove(file);
        state.problems.remove(file);
        switch (written.outcome) {
            case Written.NEW:
                result.added++;
                break;
            case Written.CHANGED:
                result.changed++;
                break;
            case Written.BUSY:
                result.left++;
                break;
            case Written.UNUSABLE:
                state.unusable.put(file, tag);
                break;
            case Written.IGNORED:
                state.ignored.put(file, tag);
                break;
            default:
                break;
        }
        if (!written.problems.isEmpty()) {
            StringBuilder names = new StringBuilder();
            for (String problem : written.problems) {
                names.append(names.length() == 0 ? "" : ", ").append(problem);
            }
            state.problems.put(file, names.toString());
        }
    }

    private void checkStopped() throws DavException {
        if (progress.stopped()) {
            throw new DavException(DavException.TEMPORARY, "Stopped");
        }
    }
}
