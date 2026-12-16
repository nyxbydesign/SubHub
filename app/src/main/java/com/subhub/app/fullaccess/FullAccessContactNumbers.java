package com.subhub.app.fullaccess;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Only copy phone-shaped lines from the already-visible legacy contact payload. */
final class FullAccessContactNumbers {
    private static final Pattern PHONE = Pattern.compile("[+]?[0-9() .\u00a0\u202f/#*-]{3,48}");

    private FullAccessContactNumbers() { }

    static List<String> visible(String detail) {
        List<String> result = new ArrayList<>();
        for (String value : detail.split("\n")) {
            String line = value.trim();
            if (PHONE.matcher(line).matches() && line.chars().filter(c -> c >= '0' && c <= '9').count() >= 3
                    && !result.contains(line)) result.add(line);
        }
        return result;
    }
}
