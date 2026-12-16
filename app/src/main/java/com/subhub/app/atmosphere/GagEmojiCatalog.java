package com.subhub.app.atmosphere;

import android.content.Context;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The pinned Unicode Emoji keyboard catalog in CLDR order. */
final class GagEmojiCatalog {
    // Android's asset merger unwraps the source .gz when packaging the APK.
    static final String ASSET = "gag_emoji/catalog.tsv";

    record Entry(String sequence, String name, String searchName) {
        Entry(String sequence, String name) {
            this(sequence, name, name.toLowerCase(Locale.ROOT));
        }
    }
    record Group(String name, List<Entry> entries) {}

    final List<Group> groups;
    private final Map<String, Entry> entries;

    private GagEmojiCatalog(List<Group> groups, Map<String, Entry> entries) {
        this.groups = List.copyOf(groups);
        this.entries = Map.copyOf(entries);
    }

    Entry entry(String sequence) {
        return entries.get(sequence);
    }

    List<Entry> search(String query) {
        String text = query.trim().toLowerCase(Locale.ROOT);
        if (text.isEmpty()) return List.of();
        Entry exact = entry(text);
        if (exact != null) return List.of(exact);
        String[] keywords = text.split("\\s+");
        List<Entry> matches = new ArrayList<>();
        for (Group group : groups) {
            for (Entry entry : group.entries()) {
                if (matchesKeywords(entry, keywords)) matches.add(entry);
            }
        }
        return matches;
    }

    private static boolean matchesKeywords(Entry entry, String[] keywords) {
        for (String keyword : keywords) {
            if (!hasNamePrefix(entry.searchName(), keyword)) return false;
        }
        return true;
    }

    private static boolean hasNamePrefix(String name, String keyword) {
        for (int start = name.indexOf(keyword); start >= 0; start = name.indexOf(keyword, start + 1)) {
            if (start == 0 || !Character.isLetterOrDigit(name.codePointBefore(start))) return true;
        }
        return false;
    }

    static GagEmojiCatalog load(Context context) throws IOException {
        try (InputStream source = context.getAssets().open(ASSET);
             BufferedReader reader = new BufferedReader(new InputStreamReader(
                     source, StandardCharsets.UTF_8))) {
            List<Group> groups = new ArrayList<>();
            Map<String, Entry> entries = new LinkedHashMap<>();
            String group = null;
            List<Entry> rows = new ArrayList<>();
            for (String line; (line = reader.readLine()) != null;) {
                int tab = line.indexOf('\t');
                if (tab == -1 && line.startsWith("#")) {
                    if (group != null) groups.add(new Group(group, List.copyOf(rows)));
                    group = line.substring(1);
                    rows.clear();
                    continue;
                }
                if (group == null || tab < 1 || tab == line.length() - 1)
                    throw new IOException("Invalid emoji catalog row");
                Entry entry = new Entry(line.substring(0, tab), line.substring(tab + 1));
                if (entries.putIfAbsent(entry.sequence(), entry) != null)
                    throw new IOException("Duplicate emoji catalog entry");
                rows.add(entry);
            }
            if (group != null) groups.add(new Group(group, List.copyOf(rows)));
            if (groups.isEmpty() || entries.isEmpty()) throw new IOException("Empty emoji catalog");
            return new GagEmojiCatalog(groups, entries);
        }
    }
}
