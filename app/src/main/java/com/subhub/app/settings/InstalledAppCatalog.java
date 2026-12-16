package com.subhub.app.settings;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;

import java.text.Collator;
import java.util.*;

/** Application-only app discovery; never builds rows or retains a settings page. */
public final class InstalledAppCatalog {
    private static final java.util.concurrent.atomic.AtomicLong changes = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.CopyOnWriteArrayList<Runnable> observers =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private static Context catalogContext;
    private static Locale catalogLocale;
    private static long catalogRevision;
    private static List<Entry> catalog;

    /** One installed launchable catalog for the local editors, pairing sync, and Device Access. */
    public static synchronized List<Entry> localLaunchers(Context context) {
        Context app = context.getApplicationContext();
        Locale locale = app.getResources().getConfiguration().getLocales().get(0);
        long revision = changes.get();
        if (catalog != null && catalogRevision == revision && catalogContext == app
                && locale.equals(catalogLocale)) return catalog;
        var launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        PackageManager packages = app.getPackageManager();
        Map<String, Entry> unique = new LinkedHashMap<>();
        for (ResolveInfo info : packages.queryIntentActivities(launcher, PackageManager.MATCH_ALL)) {
            if (info.activityInfo == null || unique.containsKey(info.activityInfo.packageName)) continue;
            String name = info.activityInfo.packageName;
            CharSequence label = info.loadLabel(packages);
            unique.put(name, new Entry(label == null ? name : label.toString(), name, null));
        }
        catalog = List.copyOf(unique.values());
        catalogContext = app;
        catalogLocale = locale;
        catalogRevision = revision;
        return catalog;
    }

    static void invalidate() {
        changes.incrementAndGet();
        for (Runnable observer : observers) {
            try { observer.run(); }
            catch (RuntimeException ignored) { /* Another screen still needs the installed catalog update. */ }
        }
    }

    static Runnable observeChanges(Runnable observer) {
        observers.add(observer);
        return () -> observers.remove(observer);
    }

    public static long revision() { return changes.get(); }

    /** A local install may exist even when it has no launcher entry. */
    public static String installedLabel(Context context, String packageName) {
        PackageManager packages = context.getPackageManager();
        try {
            CharSequence label = packages.getApplicationLabel(packages.getApplicationInfo(packageName, 0));
            return displayLabel(packageName, label == null ? null : label.toString());
        } catch (PackageManager.NameNotFoundException absent) {
            return null;
        }
    }

    public static String displayLabel(String packageName, String label) {
        return label == null || label.isBlank() || label.equals(packageName) ? null : label;
    }

    public static Set<String> packageNames(Context app) {
        com.subhub.app.configuration.FeatureEditorSession remote = com.subhub.app.configuration.FeatureEditorSession.scope(app);
        if (remote != null) return new LinkedHashSet<>(remote.catalog().keySet());
        Set<String> names = new LinkedHashSet<>();
        for (Entry entry : localLaunchers(app))
            if (!app.getPackageName().equals(entry.packageName)) names.add(entry.packageName);
        return names;
    }
    public static List<Entry> load(Context app) throws InterruptedException {
        com.subhub.app.configuration.FeatureEditorSession remote = com.subhub.app.configuration.FeatureEditorSession.scope(app);
        if (remote != null) {
            List<Entry> result = new ArrayList<>();
            for (Map.Entry<String,String> entry : remote.catalog().entrySet())
                result.add(new Entry(entry.getValue(), entry.getKey(), null));
            Collator collator = Collator.getInstance();
            result.sort((left, right) -> collator.compare(left.label, right.label));
            return Collections.unmodifiableList(result);
        }
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        List<Entry> entries = new ArrayList<>();
        for (Entry entry : localLaunchers(app))
            if (!app.getPackageName().equals(entry.packageName)) entries.add(entry);
        Collator collator = Collator.getInstance(Locale.getDefault());
        entries.sort((left, right) -> collator.compare(left.label, right.label));
        return Collections.unmodifiableList(entries);
    }

    public static final class Entry {
        public final String label, packageName;
        final Drawable icon;

        Entry(String label, String packageName, Drawable icon) {
            this.label = label;
            this.packageName = packageName;
            this.icon = icon;
        }
    }
}
