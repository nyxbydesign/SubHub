package com.subhub.app.remote;

import java.text.Normalizer;
import java.util.Set;
import java.util.regex.Pattern;

/** Additional minimization for prospective public ciphertext, independent of the on-demand viewer. */
public final class NotificationPreviewPolicy {
    private static final Set<String> TITLES = Set.of("recommendation", "promo", "event", "reminder",
            "transport", "status", "progress");
    private static final Set<String> PROMOTIONAL = Set.of("recommendation", "promo");
    private static final Set<String> COMMUNICATION = Set.of("msg", "email", "social");
    // Never reveal addresses, account identifiers, auth and personal categories through this path.
    private static final Pattern RISK = Pattern.compile(
            "(?iu)\\p{Nd}|[@:/]|\\b(?:otp|pin|code|credential|security|verify|verification|passkey"
            + "|password|passwords|passcode|sign[- ]?in|log[- ]?in|authentication|authenticate"
            + "|reset|recovery|account|bank|banking|billing|balance|payment|credit|debit|card"
            + "|wallet|finance|money|health|hospital|clinic|doctor|medical|medicine|patient|test result"
            + "|diagnosis|prescription|address|location|home address|private|classified|confidential"
            + "|passwort|bestätigung|anmeldung|sicherheit|zahlung|konto|kontostand|adresse|standort"
            + "|arzt|krankenhaus|rezept|privat)\\b");
    // Communications can contribute only a known generic public title, never a sender or subject.
    private static final Pattern GENERIC_COMMUNICATION = Pattern.compile(
            "(?iu)(?:new (?:notification|message|email|mention)|neue (?:nachricht|e-mail|erwähnung))");

    public record SafePreview(String title, String detail) {}
    private static final SafePreview EMPTY = new SafePreview("", "");

    private NotificationPreviewPolicy() {}

    public static SafePreview select(boolean explicitlyPublic, String category, String title, String detail) {
        if (!explicitlyPublic || category == null) return EMPTY;
        String checkedTitle = safe(title, 120);
        if (checkedTitle.isEmpty()) return EMPTY;
        if (COMMUNICATION.contains(category))
            return GENERIC_COMMUNICATION.matcher(checkedTitle).matches() ? new SafePreview(checkedTitle, "") : EMPTY;
        if (!TITLES.contains(category)) return EMPTY;
        return new SafePreview(checkedTitle, PROMOTIONAL.contains(category) ? safe(detail, 360) : "");
    }

    private static String safe(String value, int limit) {
        if (value == null || value.length() > limit) return "";
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC).trim();
        if (normalized.isEmpty() || normalized.length() > limit || RISK.matcher(normalized).find()
                || normalized.codePoints().anyMatch(c -> Character.getType(c) == Character.CONTROL
                        || Character.getType(c) == Character.FORMAT)) return "";
        return normalized;
    }
}
