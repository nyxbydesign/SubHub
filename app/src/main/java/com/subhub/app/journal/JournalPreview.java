package com.subhub.app.journal;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.view.ViewCompat;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import com.subhub.app.R;
import com.subhub.app.people.OverviewUi;
import com.subhub.app.people.PersonId;
import com.subhub.app.people.PersonUi;
import com.subhub.app.util.AsyncUiScope;
import java.text.DateFormat;
import java.util.Date;

/** A small live preview reads through exactly the same workspace and audience checks as Journal. */
public final class JournalPreview extends LinearLayout implements DefaultLifecycleObserver {
    private final JournalRuntime runtime;
    private final AsyncUiScope data;
    private final LifecycleOwner owner;
    private final PersonId target;
    private final boolean dom;
    private final boolean overview, link;
    private final View entryAction;
    private final TextView summary, metadata;
    private boolean initialLoaded;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final String key = "journal-preview:" + java.util.UUID.randomUUID();
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!isAttachedToWindow()
                    || !owner.getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED)) return;
            refresh();
            handler.postDelayed(this, 2000);
        }
    };

    public static final class Initial {
        private final JournalEntry entry;
        private final boolean available;
        private final JournalRuntime.OwnPreview own;

        private Initial(JournalEntry entry, boolean available, JournalRuntime.OwnPreview own) {
            this.entry = entry;
            this.available = available;
            this.own = own;
        }
    }

    public static Initial loadInitial(android.content.Context context, boolean dom, PersonId target) {
        return loadInitial(JournalRuntime.get(context), dom, target, target.isLocal());
    }

    private static Initial loadInitial(JournalRuntime runtime, boolean dom, PersonId target, boolean own) {
        try {
            return own ? new Initial(null, true, runtime.ownPreview(dom))
                    : new Initial(runtime.latest(dom, target), true, null);
        } catch (Exception unavailable) { return new Initial(null, false, null); }
    }

    public static void add(LinearLayout parent, boolean dom, PersonId target, Runnable open, Initial initial) {
        addPreview(parent, dom, target, open, false, initial);
    }

    private static void addPreview(LinearLayout parent, boolean dom, PersonId target, Runnable open,
            boolean overview, Initial initial) {
        if (!(parent.getContext() instanceof Activity activity) || !(activity instanceof LifecycleOwner)) return;
        JournalPreview view = new JournalPreview(activity, dom, target, open, overview, false);
        if (initial != null) {
            view.initialLoaded = view.showInitial(initial);
        }
        parent.addView(view, new LayoutParams(-1, -2));
    }

    public static void addOverview(LinearLayout parent, boolean dom, Runnable open) {
        addOverview(parent, dom, open, null);
    }

    public static void addOverview(LinearLayout parent, boolean dom, Runnable open, Initial initial) {
        addPreview(parent, dom, PersonId.LOCAL, open, true, initial);
    }

    public static void addSharedLink(LinearLayout parent, boolean dom, PersonId target, Runnable open) {
        if (!(parent.getContext() instanceof Activity) || !(parent.getContext() instanceof LifecycleOwner)) return;
        parent.addView(new JournalPreview((Activity) parent.getContext(), dom, target, open, false, true), new LayoutParams(-1, -2));
    }

    private JournalPreview(Activity activity, boolean dom, PersonId target, Runnable open, boolean overview, boolean link) {
        super(activity); this.dom = dom; this.target = target;
        this.overview = overview; this.link = link;
        owner = (LifecycleOwner) activity; data = AsyncUiScope.forPage(owner); runtime = JournalRuntime.get(activity);
        if (overview) {
            setOrientation(VERTICAL); setTag("home_journal:" + (dom ? "dom" : "sub"));
            OverviewUi.HomeHeader header = OverviewUi.homeHeader(this, R.string.overview_your_journal);
            TextView action = (TextView) header.action(R.string.overview_open_journal, open);
            action.setTextColor(activity.getColor(R.color.accent_text));
            action.setTag("overview_open_journal");
            metadata = OverviewUi.text(activity, "", 12, false);
            metadata.setTag("overview_journal_sharing");
            metadata.setGravity(Gravity.START);
            metadata.setPadding(0, PersonUi.dp(activity, 4), 0, 0);
            metadata.setVisibility(GONE);
            addView(metadata, new LayoutParams(-1, -2));
            LinearLayout row = new LinearLayout(activity); row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(PersonUi.dp(activity, 52));
            android.widget.ImageView icon = new android.widget.ImageView(activity); icon.setImageResource(R.drawable.ic_journal);
            icon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            icon.setImageTintList(android.content.res.ColorStateList.valueOf(activity.getColor(R.color.text_primary)));
            row.addView(icon, new LayoutParams(PersonUi.dp(activity, 28), PersonUi.dp(activity, 28)));
            LinearLayout copy = PersonUi.column(activity);
            LayoutParams copySize = new LayoutParams(0, -2, 1); copySize.setMarginStart(PersonUi.dp(activity, 12));
            row.addView(copy, copySize);
            summary = OverviewUi.text(activity, activity.getString(R.string.profile_journal_loading), 14, false);
            summary.setMaxLines(2); summary.setEllipsize(android.text.TextUtils.TruncateAt.END);
            summary.setTag("overview_journal_preview"); copy.addView(summary, new LayoutParams(-1, -2));
            addView(row, new LayoutParams(-1, -2)); entryAction = this;
            OverviewUi.click(this, open);
            // Keep the existing touch shortcut without announcing a second Journal action.
            setFocusable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            ViewCompat.setScreenReaderFocusable(this, false);
            return;
        }
        setOrientation(VERTICAL); setPadding(0, PersonUi.dp(activity, 10), 0, 0);
        View divider = new View(activity); divider.setBackgroundColor(activity.getColor(R.color.outline_subtle));
        addView(divider, new LayoutParams(-1, PersonUi.dp(activity, 1)));
        LinearLayout action = PersonUi.row(this, R.drawable.ic_journal, activity.getString(link ? R.string.overview_shared_journal : R.string.journal_title), "", () -> {
            if (link) try { runtime.checkTarget(dom, target); }
            catch (Exception unavailable) { unavailable(); return; }
            open.run();
        });
        entryAction = action;
        if (link) action.setEnabled(false);
        action.setTag("profile_journal"); action.setMinimumHeight(PersonUi.dp(activity, 52));
        metadata = PersonUi.text(this, "", false); metadata.setTextSize(12); metadata.setVisibility(GONE);
        metadata.setPadding(0, 0, 0, PersonUi.dp(activity, 4));
        summary = PersonUi.text(this, activity.getString(R.string.profile_journal_loading), false);
        summary.setMaxLines(2); summary.setEllipsize(android.text.TextUtils.TruncateAt.END);
        summary.setPadding(0, 0, 0, PersonUi.dp(activity, 6)); summary.setTag("profile_journal_preview");
        if (link) { summary.setVisibility(GONE); setPadding(0, PersonUi.dp(activity, 4), 0, 0); }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        owner.getLifecycle().addObserver(this);
        startPolling();
    }
    @Override protected void onDetachedFromWindow() {
        owner.getLifecycle().removeObserver(this);
        stopPolling();
        super.onDetachedFromWindow();
    }
    @Override public void onStart(LifecycleOwner owner) { startPolling(); }
    @Override public void onStop(LifecycleOwner owner) { stopPolling(); }
    @Override public void onDestroy(LifecycleOwner owner) {
        stopPolling();
        owner.getLifecycle().removeObserver(this);
    }
    private void startPolling() {
        handler.removeCallbacks(poll);
        if (isAttachedToWindow() && owner.getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED)) {
            if (initialLoaded) handler.postDelayed(poll, 2000);
            else handler.post(poll);
        }
    }
    private void stopPolling() {
        handler.removeCallbacks(poll);
        data.cancel(key);
        initialLoaded = false;
    }

    private void refresh() {
        if (data.isPending(key)) return;
        JournalRuntime selected = runtime; boolean workspace = dom; PersonId source = target;
        if (!link && target.isLocal()) {
            data.load(key, () -> loadInitial(selected, workspace, source, true), result -> {
                if (isAttachedToWindow()) showInitial(result);
            }, failure -> unavailable());
            return;
        }
        data.load(key, () -> {
            if (link) {
                selected.checkTarget(workspace, source);
                return null;
            }
            return selected.latest(workspace, source);
        }, entry -> {
            if (!isAttachedToWindow()) return;
            showEntry(entry);
        }, failure -> unavailable());
    }

    private boolean showInitial(Initial preview) {
        if (!preview.available) showUnavailable();
        else if (preview.own == null) showEntry(preview.entry);
        else try {
            if (!runtime.current(preview.own, dom)) {
                showUnavailable();
                return false;
            }
            showSummary(preview.own.entry(), preview.own.shared());
        } catch (SecurityException unavailable) { showUnavailable(); }
        return true;
    }

    private void showEntry(JournalEntry entry) {
            try {
                runtime.checkTarget(dom, target);
                if (link) { entryAction.setEnabled(true); summary.setVisibility(GONE); return; }
                // Recheck withdrawal before publishing a result collected on the background worker.
                JournalEntry current = entry == null ? null : runtime.entry(dom, target, entry.id);
                showSummary(current, current != null && (!target.isLocal() || runtime.shared(dom, current.id)));
            } catch (Exception unavailable) { showUnavailable(); }
    }

    private void showSummary(JournalEntry entry, boolean shared) {
        if (entry == null) {
            metadata.setVisibility(GONE);
            summary.setText(target.isLocal() ? R.string.journal_empty : R.string.journal_shared_empty);
            return;
        }
        String sharing = getContext().getString(shared ? R.string.journal_shared : R.string.journal_private);
        if (overview) {
            String marker = metadata.getPaint().hasGlyph("\u2937") ? "\u2937" : "\u21b3";
            metadata.setText(marker + " " + sharing);
            metadata.setContentDescription(sharing);
        } else {
            metadata.setText(DateFormat.getDateInstance(DateFormat.MEDIUM).format(new Date(entry.created))
                    + " · " + sharing);
        }
        metadata.setVisibility(VISIBLE);
        summary.setText(entry.displayTitle());
    }

    private void unavailable() {
        if (!isAttachedToWindow()) return;
        showUnavailable();
    }

    private void showUnavailable() {
        metadata.setVisibility(GONE);
        if (link) { entryAction.setEnabled(false); summary.setVisibility(VISIBLE); }
        summary.setText(dom && !com.subhub.app.security.ControllerPinManager.isDomWorkspaceUnlocked()
                ? R.string.profile_journal_locked : R.string.journal_unavailable);
    }
}
