package com.subhub.app.penance;

/** Supported two-decimal wallet denominations. No exchange-rate conversion. */
public final class WalletCurrency {
    private WalletCurrency() { }

    public static boolean isSupported(String code) {
        return "EUR".equals(code) || "USD".equals(code);
    }

    public static String requireSupported(String code) {
        if (!isSupported(code)) throw new IllegalArgumentException("Unsupported wallet currency");
        return code;
    }

    public static String format(String code, long cents) {
        requireSupported(code);
        return ("EUR".equals(code) ? "€" : "$") + amount(cents, false);
    }

    public static String formatCompactQuote(String code, long cents) {
        requireSupported(code);
        String price = amount(cents, true);
        return "EUR".equals(code) ? price + "€" : "$" + price;
    }

    private static String amount(long cents, boolean compact) {
        long amount = Math.max(0L, cents);
        long fraction = amount % 100L;
        if (compact && fraction == 0L) return Long.toString(amount / 100L);
        return amount / 100L + "." + (fraction < 10L ? "0" : "") + fraction;
    }
}
