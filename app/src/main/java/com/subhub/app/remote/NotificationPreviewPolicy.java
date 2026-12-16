package com.subhub.app.remote;

/** Sizes already-sanitized notification text for the encrypted live transport. */
public final class NotificationPreviewPolicy {
    public record SafePreview(String title, String detail) {}

    private NotificationPreviewPolicy() {}

    public static SafePreview select(String title, String detail) {
        return new SafePreview(bounded(title, 120), bounded(detail, 360));
    }

    private static String bounded(String value, int limit) {
        if (value == null) return "";
        if (value.length() <= limit) return value;
        int end = Character.isHighSurrogate(value.charAt(limit - 1)) ? limit - 1 : limit;
        return value.substring(0, end);
    }
}
