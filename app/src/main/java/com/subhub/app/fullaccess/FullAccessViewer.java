package com.subhub.app.fullaccess;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.text.format.DateUtils;
import android.text.format.Formatter;
import android.util.Base64;
import android.util.LruCache;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import com.subhub.app.R;
import com.subhub.app.people.People;
import com.subhub.app.people.PersonId;
import com.subhub.app.people.PersonSnapshot;
import com.subhub.app.people.PersonUi;
import com.subhub.app.remote.FullAccessChannel;
import com.subhub.app.remote.RemoteFeature;
import com.subhub.app.remote.RemotePersonRepository;
import com.subhub.app.remote.RemoteProtocol;
import com.subhub.app.remote.RemoteStore;
import com.subhub.app.remote.RemoteUi;
import com.subhub.app.util.AsyncUiScope;
import com.subhub.app.util.PageScrollView;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Device-access views and guarded shortcuts to the paired contract editor. */
final class FullAccessViewer implements AutoCloseable {
    private static final List<String> SECTIONS = List.of("sms", "notifications", "contacts", "apps", "files", "screen");
    private static final String STATUS_READ = "full-access-view:dashboard:presence";
    private static final String DEVICE_STATUS_READ = "full-access-view:dashboard:device-status";
    private static final String GRANT_READ = "full-access-view:dashboard:grant";
    private static final String PREVIEW_READ = "full-access-view:dashboard:preview";
    private static final List<String> PREVIEW_SCOPES = List.of("sms", "notifications", "contacts", "apps", "files");
    private static final int PREVIEW_ROWS = 3;
    private static final int MAX_IMAGE_BYTES = 1024 * 1024;
    private static final long REFRESH_MILLIS = 10_000;
    private static final long FRAME_MILLIS = 500;
    private static final long SESSION_CHECK_MILLIS = 1_000;
    private static final long OPEN_MILLIS = 18_000;
    private static final int VISIBLE_DETAILS_PER_REQUEST = 6;
    private static final int VISIBLE_DETAILS_NODE_LENGTH = 512;

    private final AppCompatActivity activity;
    private final Context app;
    private final PersonId target;
    private final DemoFullAccess demo;
    private final DemoFullAccessActivity demoActivity;
    private final BooleanSupplier allowed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AsyncUiScope worker;
    private final AsyncUiScope screenWorker;
    private final LinearLayout overview;
    private final DeviceAccessDashboard dashboard;
    private final LinearLayout conversationPanel;
    private final TextView pageTitle;
    private final View pageBack;
    private final PageScrollView scroll;
    private final OnBackPressedCallback pageBackCallback;
    private final Map<String, Section> sections = new LinkedHashMap<>();
    private final ArrayDeque<PageRequest> queuedPages = new ArrayDeque<>();
    private Section activeLive;
    private Conversation conversation;
    private String selectedScope;
    private long routeGeneration;
    private int landingScroll, detailScroll, conversationScroll;
    private boolean detailScrollPending;
    private boolean pageInFlight;
    private boolean resumed;
    private AutoCloseable dashboardPresence;
    private AutoCloseable dashboardRuntime;
    private AutoCloseable notificationSignals;
    private DashboardRead dashboardRead;
    private Runnable dashboardTimeout;
    private boolean previewsLoaded;
    private final SharedPreferences.OnSharedPreferenceChangeListener demoPreviewChange =
            (preferences, key) -> {
                invalidateDashboardPreviews();
                if (selectedScope == null) loadDashboardPreviews();
            };
    private final Runnable guard = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            if (!allowed.getAsBoolean()) {
                pause();
                activity.finish();
                return;
            }
            Section session = activeLive;
            if (session != null && session.connected && (session.channel != null && !session.channel.isOpen()
                    || session.localFiles != null && !session.localFiles.isStorageGrantCurrent()))
                stopWith(session, R.string.full_access_unavailable);
            if (session != null && current(session) && !session.forwardedPreviews.isEmpty()) {
                long now = android.os.SystemClock.elapsedRealtime();
                List<RemoteFeature.PairedNotificationPreview> current = new ArrayList<>();
                if (activity.hasWindowFocus()
                        && com.subhub.app.security.ControllerPinManager.isDomWorkspaceUnlocked())
                    for (var preview : session.forwardedPreviews)
                        if (preview.expiresElapsed() > now) current.add(preview);
                if (current.size() != session.forwardedPreviews.size()) {
                    session.forwardedPreviews = List.copyOf(current);
                    showList(session);
                }
            }
            main.postDelayed(this, SESSION_CHECK_MILLIS);
        }
    };

    FullAccessViewer(AppCompatActivity activity, LinearLayout parent, PersonId target, BooleanSupplier allowed) {
        this(activity, parent, target, allowed, null, null);
    }

    FullAccessViewer(DemoFullAccessActivity activity, LinearLayout parent, DemoFullAccess demo) {
        this(activity, parent, null, activity::viewerCurrent, demo, activity);
    }

    private FullAccessViewer(AppCompatActivity activity, LinearLayout parent, PersonId target, BooleanSupplier allowed,
            DemoFullAccess demo, DemoFullAccessActivity demoActivity) {
        this.activity = activity;
        this.app = activity.getApplicationContext();
        this.target = target;
        this.demo = demo;
        this.demoActivity = demoActivity;
        this.allowed = allowed;
        worker = AsyncUiScope.forPage(activity);
        screenWorker = new AsyncUiScope(activity, "subhub-ui-screen-share");

        overview = PersonUi.column(activity);
        parent.addView(overview, new LinearLayout.LayoutParams(-1, -2));
        dashboard = new DeviceAccessDashboard(overview, demo != null, () -> {
            if (dashboardRead != null) return;
            previewsLoaded = false;
            loadDashboardPreviews();
        });
        conversationPanel = PersonUi.column(activity);
        conversationPanel.setTag("blackmail_thread");
        conversationPanel.setVisibility(View.GONE);
        parent.addView(conversationPanel, new LinearLayout.LayoutParams(-1, -2));
        pageTitle = activity.findViewById(R.id.primary_header_title);
        pageBack = activity.findViewById(R.id.button_back);
        scroll = activity.findViewById(R.id.role_page_scroll);
        pageBackCallback = new OnBackPressedCallback(false) {
            @Override public void handleOnBackPressed() {
                if (conversation != null) closeConversation(true);
                else selectScope(null, false);
            }
        };
        activity.getOnBackPressedDispatcher().addCallback(activity, pageBackCallback);
        if (pageBack != null) pageBack.setOnClickListener(view -> activity.getOnBackPressedDispatcher().onBackPressed());

        for (String scope : SECTIONS) {
            int label = "screen".equals(scope) ? R.string.blackmail_screen_tile : displayLabel(scope);
            dashboard.addSection(scope, label, icon(scope), () -> selectScope(scope, true));
            LinearLayout panel = PersonUi.card(parent);
            panel.setTag("blackmail_page:" + scope);
            panel.setVisibility(View.GONE);
            sections.put(scope, new Section(scope, panel));
        }
    }

    private static int displayLabel(String scope) {
        return switch (scope) {
            case "sms" -> R.string.blackmail_messages;
            case "screen" -> R.string.blackmail_share_screen;
            default -> label(scope);
        };
    }

    private static int icon(String scope) {
        return switch (scope) {
            case "contacts" -> R.drawable.ic_nav_people;
            case "notifications" -> R.drawable.ic_notification_subhub;
            case "sms" -> android.R.drawable.ic_dialog_email;
            case "apps" -> R.drawable.ic_settings_apps;
            case "files" -> R.drawable.ic_journal_file;
            case "screen" -> android.R.drawable.ic_menu_view;
            default -> throw new IllegalArgumentException("Unknown Full Access view");
        };
    }

    static int label(String scope) {
        return switch (scope) {
            case "contacts" -> R.string.full_access_contacts;
            case "notifications" -> R.string.full_access_notifications;
            case "sms" -> R.string.full_access_sms;
            case "apps" -> R.string.full_access_apps;
            case "files" -> R.string.full_access_files;
            case "screen" -> R.string.full_access_screen;
            default -> throw new IllegalArgumentException("Unknown Full Access view");
        };
    }

    String selectedScope() { return selectedScope; }

    long screenSelection() { return "screen".equals(selectedScope) ? routeGeneration : 0; }

    int navigationScroll() {
        if (!resumed || scroll == null || conversation != null || detailScrollPending)
            return selectedScope == null ? landingScroll : detailScroll;
        Section selected = sections.get(selectedScope);
        if (selected != null && selected.pages.list != null)
            return selected.pages.list.getFirstVisiblePosition();
        return scroll.position();
    }

    void restoreNavigation(String scope, int position) {
        if (resumed) return;
        selectedScope = scope != null && SECTIONS.contains(scope) ? scope : null;
        ++routeGeneration;
        if (selectedScope == null) landingScroll = Math.max(0, position);
        else detailScroll = Math.max(0, position);
        showRoute();
    }

    void resume() {
        if (resumed) return;
        resumed = true;
        dashboard.resumeLocalStatus();
        if (demo != null) DemoFullAccess.choices(app).registerOnSharedPreferenceChangeListener(demoPreviewChange);
        showRoute();
        loadSelected(false);
        main.postDelayed(guard, SESSION_CHECK_MILLIS);
    }

    void pause() {
        rememberScroll();
        resumed = false;
        dashboard.pauseLocalStatus();
        closeConversation(false);
        main.removeCallbacksAndMessages(null);
        invalidateDashboardPreviews();
        if (demo != null) DemoFullAccess.choices(app).unregisterOnSharedPreferenceChangeListener(demoPreviewChange);
        stopDashboardStatus();
        worker.cancelPrefix("full-access-view:dashboard:");
        retireSections();
        showRoute();
    }

    private void retireSections() {
        closeDashboardObserver(notificationSignals);
        notificationSignals = null;
        for (Map.Entry<String, Section> entry : sections.entrySet()) {
            Section section = entry.getValue();
            section.retire();
            cancelSectionWork(section);
            section.panel.removeAllViews();
            entry.setValue(new Section(section.scope, section.panel));
        }
        activeLive = null;
        queuedPages.clear();
        pageInFlight = false;
    }

    private void rememberScroll() {
        if (!resumed || conversation != null || scroll == null) return;
        if (selectedScope == null) landingScroll = scroll.position();
        else if (!detailScrollPending) detailScroll = navigationScroll();
    }

    private void selectScope(String scope, boolean entered) {
        if (!resumed || !allowed.getAsBoolean()) return;
        rememberScroll();
        stopDashboardRead();
        if (deviceStatusRead != null) {
            deviceStatusRead.close();
            deviceStatusRead = null;
            worker.cancel(DEVICE_STATUS_READ);
        }
        retireSections();
        selectedScope = scope;
        ++routeGeneration;
        detailScroll = 0;
        detailScrollPending = false;
        showRoute();
        loadSelected(entered);
    }

    private void showRoute() {
        overview.setVisibility(selectedScope == null ? View.VISIBLE : View.GONE);
        for (Section section : sections.values())
            section.panel.setVisibility(section.scope.equals(selectedScope) ? View.VISIBLE : View.GONE);
        pageBackCallback.setEnabled(selectedScope != null);
        if (pageTitle != null)
            pageTitle.setText(selectedScope == null ? R.string.full_access_title : displayLabel(selectedScope));
        if (scroll != null) scroll.restorePosition(selectedScope == null ? landingScroll : 0);
    }

    private void loadSelected(boolean entered) {
        if (!allowed.getAsBoolean()) return;
        if (selectedScope == null) {
            if (target != null) {
                if (dashboardPresence == null) dashboardPresence = RemoteUi.observePresence(this::readDashboardStatus);
                if (dashboardRuntime == null) dashboardRuntime = RemoteUi.observeRuntime(person -> {
                    if (target.equals(person)) readDashboardGrant();
                });
                readDashboardStatus();
            }
            loadDashboardPreviews();
            return;
        }
        Section section = sections.get(selectedScope);
        if (demo == null && target != null && "notifications".equals(selectedScope)
                && notificationSignals == null)
            notificationSignals = RemoteUi.observeNotificationSignal(person -> {
                if (target.equals(person)) refreshFromNotificationSignal(section);
            });
        detailScrollPending = detailScroll > 0 && !"screen".equals(selectedScope);
        if ("screen".equals(selectedScope) && !entered) screenRequestEnded();
        else if (demo == null || persistent(section)) openLive(section);
        else {
            showStatus(section, R.string.full_access_waiting, false);
            loadPage(section, "");
        }
    }

    private void readDashboardGrant() {
        if (!dashboardAuthorized()) return;
        Context context = app;
        PersonId requested = target;
        worker.load(GRANT_READ, () -> new RemotePersonRepository(context, RemoteFeature.get(context))
                .hasObservedFullAccessRevocation(requested), revoked -> {
            if (revoked && dashboardAuthorized()) invalidateDashboardPreviews();
        }, failure -> {
            if (dashboardAuthorized()) invalidateDashboardPreviews();
        });
    }

    private void readDashboardStatus() {
        long generation = routeGeneration;
        if (!dashboardCurrent(generation)) return;
        Context context = app;
        PersonId requested = target;
        worker.load(STATUS_READ, () -> People.repository(context).loadSummary(requested), person -> {
            if (!dashboardCurrent(generation)) return;
            PersonSnapshot paired = person != null && requested.equals(person.id) && switch (person.connection) {
                case PAIRED, CONNECTED, IDLE, OFFLINE -> true;
                default -> false;
            } ? person : null;
            dashboard.showDevice(paired);
            if (paired == null) invalidateDashboardPreviews();
        }, failure -> {
            if (dashboardCurrent(generation)) {
                dashboard.showDevice(null);
                invalidateDashboardPreviews();
            }
        });
    }

    private DashboardRead deviceStatusRead;
    private Runnable deviceStatusExpiry;

    private void loadPairedDeviceStatus() {
        if (target == null || !dashboardCurrent(routeGeneration) || deviceStatusRead != null || deviceStatusExpiry != null) return;
        DashboardRead read = new DashboardRead(routeGeneration);
        deviceStatusRead = read;
        Context context = app;
        PersonId requested = target;
        worker.load(DEVICE_STATUS_READ, () -> read.page(context, requested, null, "device_status"),
                page -> finishPairedDeviceStatus(read, page),
                failure -> finishPairedDeviceStatus(read, null));
    }

    private void finishPairedDeviceStatus(DashboardRead read, JSONObject page) {
        if (deviceStatusRead != read || !dashboardCurrent(read.generation)) return;
        deviceStatusRead = null;
        read.close();
        paintPairedDeviceStatus(page);
    }

    private void paintPairedDeviceStatus(JSONObject page) {
        if (deviceStatusExpiry != null) main.removeCallbacks(deviceStatusExpiry);
        if (dashboard.showPairedStatus(page)) {
            deviceStatusExpiry = () -> {
                deviceStatusExpiry = null;
                dashboard.showPairedStatus(null);
            };
            main.postDelayed(deviceStatusExpiry, 30_000);
        } else deviceStatusExpiry = null;
    }

    private void clearPairedDeviceStatus() {
        if (deviceStatusRead != null) deviceStatusRead.close();
        deviceStatusRead = null;
        worker.cancel(DEVICE_STATUS_READ);
        if (deviceStatusExpiry != null) main.removeCallbacks(deviceStatusExpiry);
        deviceStatusExpiry = null;
        dashboard.showPairedStatus(null);
    }

    private void loadDashboardPreviews() {
        if (!dashboardCurrent(routeGeneration) || dashboardRead != null) return;
        if (previewsLoaded) {
            loadPairedDeviceStatus();
            return;
        }
        DashboardRead read = new DashboardRead(routeGeneration);
        dashboardRead = read;
        if (!dashboard.hasLoadedPreviews())
            for (String scope : PREVIEW_SCOPES)
                dashboard.showPreview(scope, R.string.blackmail_loading_entries, List.of());
        dashboardTimeout = () -> {
            if (dashboardRead != read) return;
            for (int index = read.next; index < PREVIEW_SCOPES.size(); index++)
                dashboard.showPreview(PREVIEW_SCOPES.get(index), R.string.full_access_unavailable, List.of());
            stopDashboardRead();
        };
        main.postDelayed(dashboardTimeout, OPEN_MILLIS);
        worker.load(PREVIEW_READ, () -> read.initial(app, target, demo),
                pages -> finishInitialPreviews(read, pages), failure -> finishInitialPreviews(read, null));
    }

    private void finishInitialPreviews(DashboardRead read, JSONObject pages) {
        if (dashboardRead != read || !dashboardCurrent(read.generation)) return;
        if (pages == null) {
            loadPairedDeviceStatus();
        } else {
            if (pages.has("device_status")) paintPairedDeviceStatus(pages.optJSONObject("device_status"));
            while (read.next < PREVIEW_SCOPES.size()) {
                String scope = PREVIEW_SCOPES.get(read.next);
                if (!pages.has(scope)) break;
                paintPreview(scope, pages.optJSONObject(scope));
                read.next++;
            }
        }
        loadNextPreview(read);
    }

    private void loadNextPreview(DashboardRead read) {
        if (dashboardRead != read || !dashboardCurrent(read.generation)) return;
        if (read.next == PREVIEW_SCOPES.size()) {
            previewsLoaded = true;
            stopDashboardRead();
            return;
        }
        String scope = PREVIEW_SCOPES.get(read.next);
        Context context = app;
        PersonId requested = target;
        DemoFullAccess local = demo;
        worker.load(PREVIEW_READ, () -> read.page(context, requested, local, scope),
                page -> finishPreview(read, scope, page),
                failure -> finishPreview(read, scope, null));
    }

    private void finishPreview(DashboardRead read, String scope, JSONObject page) {
        if (dashboardRead != read || !dashboardCurrent(read.generation)) return;
        paintPreview(scope, page);
        read.next++;
        loadNextPreview(read);
    }

    private void paintPreview(String scope, JSONObject page) {
        String state = page == null ? "unavailable" : page.optString("status");
        List<DeviceAccessDashboard.PreviewRow> rows = new ArrayList<>();
        int status = "temporarily_unavailable".equals(state) ? R.string.full_access_unavailable
                : statusLabel(sections.get(scope), state);
        if ("ok".equals(state) || "ready".equals(state)) {
            status = R.string.device_access_preview_empty;
            JSONArray items = page.optJSONArray("items");
            for (int index = 0; items != null && index < items.length() && rows.size() < PREVIEW_ROWS; index++) {
                JSONObject item = items.optJSONObject(index);
                if (item == null) continue;
                String title = previewText(item.optString("title"));
                if (title.isEmpty()) continue;
                String detail = switch (scope) {
                    case "sms" -> dated(previewText(item.optString("detail")), item.optLong("time"));
                    case "notifications" -> previewNotificationDetail(item);
                    case "apps" -> appUsageDetail(item);
                    case "files" -> item.optBoolean("directory") ? activity.getString(R.string.device_access_folder)
                            : fileSizeDetail(item.optLong("size", -1));
                    default -> "";
                };
                rows.add(new DeviceAccessDashboard.PreviewRow(title, detail));
            }
        }
        dashboard.showPreview(scope, status, rows);
    }

    private String previewNotificationDetail(JSONObject item) {
        String excerpt = previewText(item.optString("notificationText"));
        if (excerpt.isEmpty()) excerpt = previewText(item.optString("notificationTitle"));
        if (!excerpt.isEmpty()) return excerpt;
        int count = Math.max(0, item.optInt("count"));
        String summary = count == 0 ? "" : activity.getResources()
                .getQuantityString(R.plurals.blackmail_notification_count, count, count);
        return dated(summary, item.optLong("time"));
    }

    private static String previewText(String value) {
        int end = value.offsetByCodePoints(0, Math.min(160, value.codePointCount(0, value.length())));
        return value.substring(0, end).replace('\n', ' ').replace('\r', ' ').trim();
    }

    private void invalidateDashboardPreviews() {
        stopDashboardRead();
        previewsLoaded = false;
        dashboard.clearPreviews();
        if (target != null) clearPairedDeviceStatus();
    }

    private void stopDashboardRead() {
        DashboardRead read = dashboardRead;
        dashboardRead = null;
        if (dashboardTimeout != null) main.removeCallbacks(dashboardTimeout);
        dashboardTimeout = null;
        if (read != null) read.close();
        worker.cancel(PREVIEW_READ);
    }

    private boolean dashboardCurrent(long generation) {
        return dashboardAuthorized() && selectedScope == null && routeGeneration == generation;
    }

    private boolean dashboardAuthorized() { return resumed && allowed.getAsBoolean(); }

    private void stopDashboardStatus() {
        if (target == null) return;
        closeDashboardObserver(dashboardPresence);
        closeDashboardObserver(dashboardRuntime);
        dashboardPresence = null;
        dashboardRuntime = null;
        dashboard.showDevice(null);
    }

    private static void closeDashboardObserver(AutoCloseable observer) {
        if (observer != null) try { observer.close(); }
        catch (Exception ignored) { /* Route and generation checks still fence old updates. */ }
    }

    @Override public void close() {
        pause();
        screenWorker.close();
        pageBackCallback.remove();
        if (pageBack != null) pageBack.setOnClickListener(view -> activity.finish());
    }

    private boolean current(Section session) {
        return session.scope.equals(selectedScope) && sections.get(session.scope) == session
                && session.live.get() && resumed && allowed.getAsBoolean();
    }

    private static boolean persistent(Section session) {
        return "files".equals(session.scope) || "screen".equals(session.scope);
    }

    private static boolean continuous(Section session) {
        return switch (session.scope) {
            case "contacts", "apps", "sms", "notifications" -> true;
            default -> false;
        };
    }

    private String workKey(Section session, String operation) {
        return "full-access-view:" + session.scope + ":" + operation;
    }

    private void cancelSectionWork(Section session) {
        String prefix = "full-access-view:" + session.scope + ":";
        worker.cancelPrefix(prefix);
        if ("screen".equals(session.scope)) screenWorker.cancelPrefix(prefix);
    }

    void screenRequestEnded() {
        Section section = sections.get("screen");
        if (!current(section)) return;
        section.panel.removeAllViews();
        BlackmailViews.action(section.panel, R.string.blackmail_share_screen, () -> {
            if (current(section)) openLive(section);
        }, true);
    }

    private void openLive(Section previous) {
        if (activeLive != null) retireLive(activeLive);
        Section session = sections.get(previous.scope);
        activeLive = session;
        showStatus(session, R.string.full_access_waiting, false);
        if (demo == null) openChannel(session);
        else if ("files".equals(session.scope)) {
            session.localFiles = demo.openFiles(session.live::get);
            loadPage(session, "");
        } else {
            demoActivity.requestScreen();
        }
    }

    private void retireLive(Section session) {
        session.retire();
        cancelSectionWork(session);
        if (continuous(session)) {
            queuedPages.clear();
            pageInFlight = false;
        }
        Section closed = new Section(session.scope, session.panel);
        sections.put(session.scope, closed);
        if (activeLive == session) activeLive = null;
    }

    void showLocalScreen(Intent approval) {
        Section previous = sections.get("screen");
        if (demo == null || !current(previous)) return;
        if (activeLive != null) retireLive(activeLive);
        Section session = sections.get("screen");
        activeLive = session;
        session.localScreen = FullAccessScreen.startLocal(activity, approval,
                () -> session.live.get() && demo.current());
        showStatus(session, R.string.full_access_waiting, false);
        pollScreen(session);
    }

    private void openChannel(Section session) {
        if (continuous(session)) main.postDelayed(() -> {
            if (current(session) && session.channel == null) stopWith(session, R.string.full_access_unavailable);
        }, OPEN_MILLIS);
        Context context = app;
        PersonId requested = target;
        Handler delivery = main;
        worker.load(workKey(session, "connect"), () -> resolve(context, requested), peer -> {
            if (!current(session)) return;
            session.peer = peer;
            CompletableFuture<FullAccessChannel> opening = RemoteFeature.get(context).openFullAccess(peer, session.scope);
            session.opening = opening;
            opening.whenComplete((channel, failure) -> {
                if (!session.attach(channel)) return;
                delivery.post(() -> {
                    if (!current(session)) { session.retire(); return; }
                    if (failure != null || channel == null) {
                        stopWith(session, R.string.full_access_unavailable);
                    } else if ("screen".equals(session.scope)) {
                        pollScreen(session);
                    } else {
                        if (continuous(session)) showStatus(session, R.string.blackmail_loading_entries, false);
                        loadPage(session, "");
                    }
                });
            });
        }, failure -> { if (current(session)) stopWith(session, R.string.full_access_unavailable); });
    }

    // A background signal can only invalidate an already open foreground view. It grants no
    // read authority and cannot open a view. Every page still goes through the original channel.
    private void refreshFromNotificationSignal(Section session) {
        FullAccessChannel channel = session.channel;
        if (!current(session) || channel == null || !channel.isOpen() || !activity.hasWindowFocus()
                || !com.subhub.app.security.ControllerPinManager.isDomWorkspaceUnlocked()) return;
        if (session.working) {
            // The existing ten-second refresh remains the fallback if this read is busy.
            return;
        }
        main.removeCallbacks(session.refresh);
        loadPage(session, "");
        if (session.group != null) loadGroup(session, session.group, "");
    }

    private void loadPage(Section session, String requestedCursor) {
        if (!current(session) || session.working || conversation != null) return;
        session.working = true;
        if (persistent(session)) requestPage(session, requestedCursor, () -> {});
        else {
            queuedPages.addLast(new PageRequest(session, done -> requestPage(session, requestedCursor, done)));
            requestNextPage();
        }
    }

    /** Avoid competing data queries against one peer. File and screen sessions have their own lifetimes. */
    private void requestNextPage() {
        if (pageInFlight || !resumed) return;
        while (!queuedPages.isEmpty()) {
            PageRequest request = queuedPages.removeFirst();
            if (!current(request.section)) continue;
            pageInFlight = true;
            request.start.accept(() -> {
                pageInFlight = false;
                requestNextPage();
            });
            return;
        }
    }

    private void requestPage(Section session, String requestedCursor, Runnable complete) {
        String node = session.folders.isEmpty() ? "" : session.folders.peek().id;
        String operation = headOperation(session.scope, session.channel, session.legacyRows);
        read(session, operation, node, requestedCursor, page -> {
            if (current(session)) {
                session.working = false;
                session.connected = true;
                String state = page.optString("status", "unavailable");
                if (continuous(session)) {
                    receiveList(session, requestedCursor, page, state);
                    return;
                }
                if ("ok".equals(state) || "ready".equals(state)) {
                    session.cursor = requestedCursor;
                    if (session.lastPage == null || !session.lastPage.toString().equals(page.toString())) {
                        session.lastPage = page;
                        renderPage(session, page);
                    }
                    if (detailScrollPending && scroll != null) {
                        detailScrollPending = false;
                        scroll.restorePosition(detailScroll);
                    }
                } else if ("files".equals(session.scope) && "unavailable".equals(state) && !session.folders.isEmpty()) {
                    showFolderFailure(session);
                } else {
                    session.lastPage = null;
                    stopWith(session, statusLabel(session, state));
                }
            }
        }, () -> {
            if (current(session)) {
                session.working = false;
                session.lastPage = null;
                if (continuous(session)) failList(session, requestedCursor, R.string.full_access_unavailable);
                else stopWith(session, R.string.full_access_unavailable);
            }
        }, complete);
    }

    private static String headOperation(String scope, FullAccessChannel channel, boolean legacyRows) {
        return switch (scope) {
            case "files" -> "list";
            case "sms" -> legacyRows ? "page" : "conversations";
            case "notifications" -> legacyRows ? "page" : "groups";
            case "contacts" -> channel != null && channel.supportsLazyContactPhotos()
                    ? "contact_rows" : "page";
            case "apps" -> channel != null && channel.supportsLazyAppUsage()
                    ? "app_rows" : "page";
            default -> "page";
        };
    }

    private void receiveList(Section session, String cursor, JSONObject page, String status) {
        if (cursor.isEmpty() && PREVIEW_SCOPES.contains(session.scope)) paintPreview(session.scope, page);
        if (!"ok".equals(status) && !"ready".equals(status)) {
            if ("notifications".equals(session.scope)) session.forwardedPreviews = List.of();
            failList(session, cursor, statusLabel(session, status));
            return;
        }
        session.legacyRows |= page.optBoolean("legacyRows");
        boolean apps = "apps".equals(session.scope);
        boolean usageMissing = apps && !page.optBoolean("usageAvailable");
        boolean usagePermissionMissing = apps && "permission_required".equals(page.optString("usageStatus"));
        Continuous pages = session.pages;
        int previousPosition = pages.list == null ? 0 : pages.list.getFirstVisiblePosition();
        boolean changed = retireObsoleteNotificationPreviews(session, page);
        if (changed && !cursor.isEmpty()) {
            showList(session);
            loadPage(session, "");
            return;
        }
        changed |= pages.accept(page, cursor, false) || pages.usageMissing != usageMissing
                || session.usagePermissionMissing != usagePermissionMissing;
        pages.usageMissing = usageMissing;
        session.usagePermissionMissing = usagePermissionMissing;
        if (apps && cursor.isEmpty()) {
            // Usage changes even when the package list and authority revision do not.
            session.usageGeneration++;
        }
        long since = page.optLong("since");
        changed |= pages.since != since;
        pages.since = since;
        if (session.group != null && !pages.rows.containsKey(session.group.id)) session.group = null;
        if (cursor.isEmpty() && previousPosition > pages.rows.size() && pages.canAdvance()) {
            detailScroll = previousPosition;
            detailScrollPending = true;
        }
        if (changed || pages.list == null) showList(session);
        if (cursor.isEmpty() && "notifications".equals(session.scope)) readForwardedNotificationPreviews(session);
        if (apps && !usageMissing) main.post(() -> loadVisibleDetails(session));
        main.removeCallbacks(session.refresh);
        main.postDelayed(session.refresh, REFRESH_MILLIS);
    }

    private void readForwardedNotificationPreviews(Section session) {
        FullAccessChannel channel = session.channel;
        if (!"notifications".equals(session.scope) || !current(session) || target == null || channel == null
                || !channel.isOpen() || !activity.hasWindowFocus()
                || !com.subhub.app.security.ControllerPinManager.isDomWorkspaceUnlocked()
                || session.readingForwardedPreviews) return;
        session.readingForwardedPreviews = true;
        worker.load(workKey(session, "forwarded-previews"),
                () -> RemoteFeature.get(app).readNotificationPreviews(target, channel), previews -> {
                    session.readingForwardedPreviews = false;
                    if (!current(session) || session.channel != channel || !channel.isOpen()
                            || !activity.hasWindowFocus()
                            || !com.subhub.app.security.ControllerPinManager.isDomWorkspaceUnlocked()) return;
                    if (!previews.equals(session.forwardedPreviews)) {
                        session.forwardedPreviews = previews;
                        showList(session);
                    }
                }, error -> {
                    session.readingForwardedPreviews = false;
                    if (current(session) && session.channel == channel && !session.forwardedPreviews.isEmpty()) {
                        session.forwardedPreviews = List.of();
                        showList(session);
                    }
                });
    }

    private boolean retireObsoleteNotificationPreviews(Section session, JSONObject page) {
        if (!"notifications".equals(session.scope)) return false;
        String revision = page.optString("notificationRevision");
        if (revision.equals(session.notificationRevision)) return false;
        boolean hadRows = session.pages.hasHead;
        session.notificationRevision = revision;
        session.pages.clearData();
        if (session.group != null) {
            session.group.pages.clear();
            session.group = null;
        }
        return hadRows;
    }

    private void failList(Section session, String cursor, int label) {
        session.pages.fail(cursor, label);
        if (!session.pages.hasHead) session.group = null;
        showList(session);
        if (label == R.string.blackmail_refresh_unavailable && session.pages.hasHead) {
            main.removeCallbacks(session.refresh);
            main.postDelayed(session.refresh, REFRESH_MILLIS);
        }
    }

    private void showList(Section session) {
        Continuous pages = session.pages;
        if (pages.list == null) {
            session.panel.removeAllViews();
            pages.list = new BlackmailList(session.panel, scroll, session.scope, false, () -> {
                if (!current(session) || conversation != null) return;
                NotificationGroup group = session.group;
                if (group != null && group.pages.canAdvance() && pages.list.near(group.edgeKey))
                    loadGroup(session, group, group.pages.next);
                else if (pages.canAdvance() && pages.list.nearEdge()) loadPage(session, pages.next);
                else loadVisibleDetails(session);
            });
        }
        List<BlackmailList.Row> entries = new ArrayList<>();
        if ("notifications".equals(session.scope) && pages.since > 0) entries.add(new BlackmailList.Row("since", (row, position) ->
                PersonUi.text(row, activity.getString(R.string.full_access_notifications_start, date(pages.since)), false)));
        if ("notifications".equals(session.scope) && !session.forwardedPreviews.isEmpty()) {
            entries.add(note("forwarded-heading", R.string.paired_notification_signal_recent));
            for (var preview : session.forwardedPreviews)
                entries.add(new BlackmailList.Row("forwarded:" + preview.id(), (row, position) ->
                        BlackmailViews.row(row, preview.title().isEmpty() ? activity.getString(
                                R.string.paired_notification_signal_title) : preview.title(),
                                preview.detail(), R.drawable.ic_notification_subhub, false, null, null)));
        }
        if (pages.usageMissing) {
            if (session.usagePermissionMissing && demo != null) {
                entries.add(new BlackmailList.Row("usage", (row, position) -> {
                    PersonUi.text(row, activity.getText(R.string.full_access_usage_permission_local), false);
                    PersonUi.action(row, R.string.full_access_usage_settings, () -> {
                        if (!current(session)) return;
                        try { activity.startActivity(new Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS)); }
                        catch (android.content.ActivityNotFoundException unavailable) {
                            android.widget.Toast.makeText(activity, R.string.full_access_unavailable,
                                    android.widget.Toast.LENGTH_SHORT).show();
                        }
                    }, false);
                }));
            } else entries.add(note("usage", session.usagePermissionMissing
                    ? R.string.full_access_usage_permission_remote : R.string.full_access_usage_unavailable));
        }
        if (session.legacyRows) entries.add(note("legacy", R.string.blackmail_detail_update));
        boolean contacts = "contacts".equals(session.scope);
        int visibleItems = 0;
        for (JSONObject item : pages.rows.values()) {
            if (contacts && !hasVisibleContactContent(item)) continue;
            visibleItems++;
            entries.add(new BlackmailList.Row("item:" + item.optString("id"), (row, position) -> {
                if (position > 0) BlackmailViews.separator(row);
                dataRow(row, session, item);
            }));
            if (session.group != null && session.group.id.equals(item.optString("id")))
                addGroupRows(entries, session, session.group);
        }
        addListStatus(entries, pages, () -> loadPage(session, pages.failedCursor), "list:", visibleItems == 0);
        pages.list.show(entries, false, false);
        if (detailScrollPending) {
            pages.list.setSelection(Math.min(detailScroll, entries.size() - 1));
            if (detailScroll < entries.size() || !pages.canAdvance()) detailScrollPending = false;
        }
    }

    private BlackmailList.Row note(String key, int label) {
        return new BlackmailList.Row(key, (row, position) -> PersonUi.text(row, activity.getText(label), false));
    }

    static boolean hasVisibleContactContent(JSONObject item) {
        return !item.optString("title").isBlank() || !item.optString("detail").isBlank()
                || !item.optString("photo").isBlank() || item.optBoolean("hasPhoto");
    }

    private void addListStatus(List<BlackmailList.Row> entries, Continuous pages, Runnable retry, String prefix) {
        addListStatus(entries, pages, retry, prefix, pages.rows.isEmpty());
    }

    private void addListStatus(List<BlackmailList.Row> entries, Continuous pages, Runnable retry, String prefix,
            boolean noVisibleItems) {
        if (pages.error != 0) {
            entries.add(new BlackmailList.Row(prefix + "error", (row, position) -> {
                int message = pages.error == R.string.blackmail_refresh_unavailable && pages.rows.isEmpty()
                        ? R.string.full_access_unavailable : pages.error;
                PersonUi.text(row, activity.getText(message), false);
                if (pages.error == R.string.full_access_unavailable || pages.error == R.string.full_access_busy
                        || pages.error == R.string.blackmail_refresh_unavailable)
                    BlackmailViews.action(row, R.string.role_retry, retry, false);
            }));
        } else if (pages.partial) {
            entries.add(note(prefix + "partial", R.string.blackmail_messages_partial));
        } else if (pages.repeated) {
            entries.add(note(prefix + "incomplete", R.string.blackmail_list_incomplete));
        } else if (noVisibleItems) {
            entries.add(note(prefix + "empty", pages.next.isEmpty() ? R.string.full_access_empty : R.string.full_access_waiting));
        }
    }

    private void loadVisibleDetails(Section session) {
        FullAccessChannel channel = session.channel;
        if (!current(session) || session.working || channel == null || session.pages.list == null
                || session.scopeRevision.isEmpty() || session.pages.error != 0) return;
        boolean photos = "contacts".equals(session.scope) && channel.supportsLazyContactPhotos();
        boolean usage = "apps".equals(session.scope) && channel.supportsLazyAppUsage() && !session.pages.usageMissing;
        if (!photos && !usage) return;
        List<String> ids = new ArrayList<>();
        int nodeLength = 0;
        for (String id : session.pages.list.visibleItemIds()) {
            JSONObject row = session.pages.rows.get(id);
            if (row == null || (usage ? Long.valueOf(session.usageGeneration).equals(session.usageLoaded.get(id))
                    : session.rowDetails.get(id) != null || session.missingDetails.get(id) != null)) continue;
            boolean valid = photos ? row.optBoolean("hasPhoto") && id.matches("[0-9]{1,19}")
                    : id.length() <= 255 && id.matches("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*");
            int nextLength = nodeLength + id.length() + (ids.isEmpty() ? 0 : 1);
            if (!valid || nextLength > VISIBLE_DETAILS_NODE_LENGTH) continue;
            ids.add(id);
            nodeLength = nextLength;
            if (ids.size() == VISIBLE_DETAILS_PER_REQUEST) break;
        }
        if (ids.isEmpty()) return;
        session.working = true;
        queuedPages.addLast(new PageRequest(session, complete ->
                read(session, photos ? "contact_photos" : "app_usage", String.join(",", ids), "", response -> {
                    session.working = false;
                    if (!"ok".equals(response.optString("status"))) return;
                    JSONArray items = response.optJSONArray("items");
                    boolean changed = false;
                    if (items != null) for (int index = 0; index < items.length(); index++) {
                        JSONObject item = items.optJSONObject(index);
                        if (item == null) continue;
                        String id = item.optString("id");
                        if (!ids.contains(id) || !session.pages.rows.containsKey(id)) continue;
                        session.rowDetails.put(id, item);
                        changed = true;
                    }
                    for (String id : ids) {
                        if (usage) session.usageLoaded.put(id, session.usageGeneration);
                        else if (session.rowDetails.get(id) == null) session.missingDetails.put(id, true);
                    }
                    if (usage && !response.optBoolean("usageAvailable", true)) {
                        session.pages.usageMissing = true;
                        session.usagePermissionMissing = "permission_required".equals(response.optString("usageStatus"));
                        session.rowDetails.evictAll();
                        changed = true;
                    }
                    if (changed) showList(session);
                    main.post(() -> loadVisibleDetails(session));
                }, () -> session.working = false, complete)));
        requestNextPage();
    }

    private void read(Section session, String operation, String node, String cursor,
            Consumer<JSONObject> received, Runnable failed, Runnable complete) {
        boolean legacy = session.legacyRows;
        FullAccessChannel channel = session.channel;
        worker.load(workKey(session, "query"), () -> {
            if (demo != null) return session.localFiles == null
                    ? demo.page(session.scope, operation, node, cursor) : session.localFiles.list(node, cursor);
            JSONObject page = channel.query(command(operation, node, cursor));
            if (cursor.isEmpty() && ("conversations".equals(operation) || "groups".equals(operation))
                    && "update_required".equals(page.optString("status"))) {
                return channel.query(command("page", "", cursor)).put("legacyRows", true);
            }
            if (legacy && "page".equals(operation)) page.put("legacyRows", true);
            return page;
        }, page -> {
            try {
                if (current(session) && (demo != null || !continuous(session)
                        || acceptRemoteRead(session, channel, operation, cursor, page))) received.accept(page);
            }
            finally { complete.run(); }
        }, failure -> {
            try {
                if (current(session) && demo == null && continuous(session))
                    stopWith(session, R.string.full_access_unavailable);
                else failed.run();
            }
            finally { complete.run(); }
        });
    }

    private boolean acceptRemoteRead(Section session, FullAccessChannel channel, String operation,
            String cursor, JSONObject response) {
        if (session.channel != channel || !channel.isOpen()) {
            stopWith(session, R.string.full_access_unavailable);
            return false;
        }
        String status = response.optString("status");
        String revision = response.optString("scopeRevision");
        if ("temporarily_unavailable".equals(status) && !revision.isEmpty()) {
            if (session.scopeRevision.isEmpty() && !session.pages.hasHead) session.scopeRevision = revision;
            if (revision.equals(session.scopeRevision)) return true;
        }
        if (!"ok".equals(status) && !"ready".equals(status)) {
            int label = "temporarily_unavailable".equals(status)
                    ? R.string.full_access_unavailable : statusLabel(session, status);
            stopWith(session, label);
            return false;
        }
        boolean changed = session.pages.hasHead && !revision.equals(session.scopeRevision);
        session.scopeRevision = revision;
        if (!changed) return true;

        closeConversation(false);
        session.clearRows();
        if (cursor.isEmpty() && switch (operation) {
            case "page", "contact_rows", "app_rows", "conversations", "groups" -> true;
            default -> false;
        }) return true;

        session.working = false;
        queuedPages.clear();
        session.pages.list = null;
        showStatus(session, R.string.blackmail_loading_entries, false);
        main.post(() -> loadPage(session, ""));
        return false;
    }

    private void renderPage(Section session, JSONObject page) {
        LinearLayout card = session.panel;
        card.removeAllViews();
        session.image = null;
        session.previewPanel = null;
        if (!session.folders.isEmpty()) {
            Folder folder = session.folders.peek();
            PersonUi.text(card, folder.title, true);
            addFolderUp(session);
        }
        JSONArray rows = page.optJSONArray("items");
        int count = rows == null ? 0 : rows.length();
        if (count == 0) PersonUi.text(card, activity.getString(R.string.full_access_empty), false);
        boolean rowAdded = false;
        for (int index = 0; index < Math.min(64, count); index++) {
            JSONObject item = rows.optJSONObject(index);
            if (item == null) continue;
            if (rowAdded) BlackmailViews.separator(card);
            fileRow(card, session, item);
            rowAdded = true;
        }

        String next = page.optString("nextCursor", "");
        if (!session.cursor.isEmpty()) {
            BlackmailViews.action(card, R.string.full_access_first_page, () -> {
                if (current(session) && !session.working) resetDirectory(session);
            }, false);
        }
        if (!next.isEmpty() && !next.equals(session.cursor)) BlackmailViews.action(card, R.string.full_access_more, () -> {
            if (current(session) && !session.working) loadPage(session, next);
        }, false);
        addClose(session);
    }

    private void dataRow(LinearLayout card, Section session, JSONObject item) {
        String title = item.optString("title");
        String id = item.optString("id");
        switch (session.scope) {
            case "contacts" -> {
                JSONObject details = item.optBoolean("hasPhoto") ? session.rowDetails.get(id) : null;
                LinearLayout row = BlackmailViews.contact(card, title, item.optString("detail"),
                        BlackmailViews.photo((details == null ? item : details).optString("photo")));
                row.setTag("blackmail_contact");
                List<String> numbers = FullAccessContactNumbers.visible(item.optString("detail"));
                if (!numbers.isEmpty()) {
                    row.setOnLongClickListener(view -> {
                        if (!current(session) || !sameContact(session, id, item)) return false;
                        if (numbers.size() == 1) copyContactNumber(session, id, item, numbers.get(0));
                        else com.subhub.app.util.ThemedDialogs.builder(activity)
                                .setTitle(R.string.full_access_copy_number)
                                .setItems(numbers.toArray(new String[0]),
                                        (dialog, selected) -> copyContactNumber(session, id, item, numbers.get(selected)))
                                .setNegativeButton(android.R.string.cancel, null).show();
                        return true;
                    });
                    androidx.core.view.ViewCompat.replaceAccessibilityAction(row,
                            androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK,
                            activity.getText(R.string.full_access_copy_number), (view, args) -> view.performLongClick());
                }
            }
            case "notifications" -> {
                if (session.legacyRows) BlackmailViews.notification(card, item, true, null);
                else notificationGroup(card, session, item, id, title);
            }
            case "sms" -> {
                LinearLayout row = BlackmailViews.row(card, title, dated(messageText(item), item.optLong("time")),
                        0, true, null, id.isEmpty() || session.legacyRows ? null
                                : () -> openConversation(session, id, title));
                row.setTag("blackmail_conversation");
            }
            case "apps" -> {
                JSONObject details = session.pages.usageMissing ? null : session.rowDetails.get(id);
                appRow(card, session, details == null ? item : details, title, id);
            }
            default -> throw new IllegalArgumentException("Unknown data section");
        }
    }

    private static boolean sameContact(Section session, String id, JSONObject item) {
        JSONObject latest = session.pages.rows.get(id);
        return latest != null && item.optString("detail").equals(latest.optString("detail"));
    }

    private void copyContactNumber(Section session, String id, JSONObject item, String number) {
        if (!current(session) || !sameContact(session, id, item)) return;
        ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
        if (clipboard == null) return;
        ClipData clip = ClipData.newPlainText(activity.getText(R.string.full_access_phone_number), number);
        PersistableBundle extras = new PersistableBundle();
        if (android.os.Build.VERSION.SDK_INT >= 33)
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
        clip.getDescription().setExtras(extras);
        clipboard.setPrimaryClip(clip);
        if (android.os.Build.VERSION.SDK_INT < 33)
            android.widget.Toast.makeText(activity, R.string.full_access_number_copied, android.widget.Toast.LENGTH_SHORT).show();
    }

    private void appRow(LinearLayout card, Section session, JSONObject item, String title, String id) {
        String detail = appUsageDetail(item);
        boolean controls = !id.isEmpty() && FullAccessAppsSource.validPackages(id) && id.indexOf(',') < 0;
        boolean expanded = controls && id.equals(session.expandedApp);
        LinearLayout row = BlackmailViews.row(card, title, detail, R.drawable.ic_settings_apps, false, null,
                controls ? () -> toggleApp(session, id) : null);
        if (controls && row.getChildAt(0) instanceof FrameLayout icon && icon.getChildAt(0) instanceof ImageView image) {
            if (demo != null) com.subhub.app.util.AppIcons.bind(image, id, R.drawable.ic_settings_apps);
            else if (session.peer != null) RemoteUi.bindAppIcon(image,
                    RemoteUi.appIcon(app, session.peer.identity, session.peer.generation, id), R.drawable.ic_settings_apps);
        }
        if (!controls) return;
        row.setTag("device_access_app:" + id);
        androidx.core.view.ViewCompat.setStateDescription(row, activity.getText(
                expanded ? R.string.full_access_app_expanded : R.string.full_access_app_collapsed));
        if (!expanded) return;
        LinearLayout details = PersonUi.column(activity);
        LinearLayout.LayoutParams aligned = new LinearLayout.LayoutParams(-1, -2);
        aligned.setMarginStart(BlackmailViews.rowTextInset(activity));
        card.addView(details, aligned);
        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setBaselineAligned(false);
        actions.setTag("device_access_app_actions:" + id);
        details.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        renderLaunchBlock(details, actions, session, id);
        FullAccessAppActions.State state = session.appActions;
        if (session.appActionPending) {
            if (!session.blockPending) PersonUi.text(details, activity.getText(R.string.full_access_waiting), false);
            return;
        }
        if (state == null) {
            PersonUi.text(details, activity.getText(R.string.full_access_app_controls_unavailable), false);
            inlineAppAction(actions, R.string.role_retry, () -> readAppActions(session, id));
            return;
        }
        if (state.limits()) {
            inlineAppAction(actions, state.customMinutes() && !state.needsInclusion()
                    ? R.string.full_access_app_edit_limit : R.string.full_access_app_add_limit,
                    () -> askAppLimit(session, id, state));
        } else {
            PersonUi.text(details, activity.getText(R.string.full_access_app_limit_off), false);
        }
    }

    private void inlineAppAction(LinearLayout row, int label, Runnable click) {
        boolean second = row.getChildCount() != 0;
        var button = BlackmailViews.action(row, label, click, false);
        var params = (LinearLayout.LayoutParams) button.getLayoutParams();
        params.width = 0;
        params.weight = 1f;
        if (second) params.setMarginStart(PersonUi.dp(activity, 4));
        button.setLayoutParams(params);
        // Keep two actions inline without clipping text at larger system font sizes.
        button.setSingleLine(false);
    }

    private void renderLaunchBlock(LinearLayout card, LinearLayout actions, Section session, String id) {
        FullAccessChannel channel = session.channel;
        if (demo == null && (channel == null || !channel.supportsLaunchBlocks())) return;
        if (session.blockPending) {
            PersonUi.text(card, activity.getText(R.string.full_access_waiting), false);
            return;
        }
        if ("blocked".equals(session.blockState)) {
            inlineAppAction(actions, R.string.full_access_app_unblock, () -> appLaunchBlock(session, id, false));
        } else if ("unblocked".equals(session.blockState)) {
            inlineAppAction(actions, R.string.full_access_app_block, () -> appLaunchBlock(session, id, true));
        } else if ("renew_required".equals(session.blockState)) {
            PersonUi.text(card, activity.getText(R.string.full_access_app_block_renew), false);
        } else if ("ineligible".equals(session.blockState)) {
            PersonUi.text(card, activity.getText(R.string.full_access_app_block_ineligible), false);
        } else if ("runtime_inactive".equals(session.blockState)) {
            PersonUi.text(card, activity.getText(R.string.full_access_app_block_runtime_inactive), false);
            inlineAppAction(actions, R.string.role_retry, () -> appLaunchBlock(session, id, null));
        } else if (!session.blockState.isEmpty()) {
            PersonUi.text(card, activity.getText(R.string.full_access_app_block_unavailable), false);
            if ("error".equals(session.blockState))
                inlineAppAction(actions, R.string.role_retry, () -> appLaunchBlock(session, id, null));
        }
    }

    private void appLaunchBlock(Section session, String id, Boolean next) {
        FullAccessChannel channel = session.channel;
        if (!appActionCurrent(session, id) || session.blockPending
                || (demo == null && (channel == null || !channel.supportsLaunchBlocks()))) return;
        long grant = demo == null ? -1 : demo.grantRevision();
        session.blockPending = true;
        showList(session);
        worker.load(workKey(session, "app-launch-block"), () -> {
            if (!session.live.get() || session.channel != channel) throw new SecurityException();
            return demo != null ? demo.testLaunchBlock(id, next, grant, session.live::get)
                    : channel.launchBlockState(id, next);
        }, value -> finishLaunchBlock(session, channel, id, value),
                error -> finishLaunchBlock(session, channel, id, "error"));
    }

    private void finishLaunchBlock(Section session, FullAccessChannel channel, String id, String state) {
        if (!current(session) || session.channel != channel || !id.equals(session.expandedApp)) return;
        session.blockPending = false;
        session.blockState = state;
        showList(session);
    }

    private boolean appActionCurrent(Section session, String id) {
        return current(session) && (demo != null ? demo.current()
                : session.channel != null && session.channel.isOpen())
                && id.equals(session.expandedApp) && session.pages.rows.containsKey(id);
    }

    private void toggleApp(Section session, String id) {
        if (!current(session) || session.appActionPending || session.blockPending) return;
        session.blockState = "";
        if (id.equals(session.expandedApp)) {
            session.expandedApp = "";
            session.appActions = null;
            showList(session);
        } else {
            session.expandedApp = id;
            session.appActions = null;
            readAppActions(session, id);
            appLaunchBlock(session, id, null);
        }
    }

    private void readAppActions(Section session, String id) {
        if (!appActionCurrent(session, id) || session.appActionPending) return;
        session.appActionPending = true;
        showList(session);
        long grant = demo == null ? -1 : demo.grantRevision();
        worker.load(workKey(session, "app-actions"), () -> demo == null ? FullAccessAppActions.read(app, target, id)
                : demo.testAppActions(id, null, null, grant, session.live::get), state -> {
            if (!appActionCurrent(session, id)) return;
            session.appActionPending = false;
            session.appActions = state;
            showList(session);
        }, error -> {
            if (!appActionCurrent(session, id)) return;
            session.appActionPending = false;
            session.appActions = null;
            showList(session);
        });
    }

    private void applyAppAction(Section session, String id, FullAccessAppActions.State state, int minutes) {
        if (!appActionCurrent(session, id) || session.appActionPending) return;
        long workspace = com.subhub.app.security.ControllerPinManager.domWorkspaceRevision();
        long grant = demo == null ? -1 : demo.grantRevision();
        session.appActionPending = true;
        showList(session);
        worker.load(workKey(session, "app-actions"), () -> {
            if (demo != null) return demo.testAppActions(id, state, minutes, grant, session.live::get);
            FullAccessChannel channel = session.channel;
            if (!session.live.get() || channel == null || !channel.isOpen())
                throw new SecurityException("Device Access view closed");
            return FullAccessAppActions.save(app, target, id, state, minutes, workspace,
                    () -> session.live.get() && session.channel == channel && channel.isOpen());
        }, saved -> {
            if (!appActionCurrent(session, id)) return;
            session.appActionPending = false;
            session.appActions = saved;
            showList(session);
            android.widget.Toast.makeText(activity, demo == null ? R.string.full_access_app_saved_for_sync : R.string.internal_sub_saved,
                    android.widget.Toast.LENGTH_SHORT).show();
        }, error -> {
            if (!appActionCurrent(session, id)) return;
            session.appActionPending = false;
            session.appActions = null;
            showList(session);
        });
    }

    private void askAppLimit(Section session, String id, FullAccessAppActions.State state) {
        if (!appActionCurrent(session, id) || session.appActionPending) return;
        LinearLayout body = com.subhub.app.util.ThemedDialogs.formPanel(activity);
        android.widget.EditText minutes = new androidx.appcompat.widget.AppCompatEditText(
                new androidx.appcompat.view.ContextThemeWrapper(activity, R.style.Widget_SubHub_Input));
        if (state.needsInclusion()) PersonUi.text(body,
                activity.getText(R.string.full_access_app_limit_inclusion_on_save), false);
        minutes.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        minutes.setSingleLine(true);
        minutes.setHint(R.string.full_access_app_limit_minutes);
        minutes.setText(String.valueOf(state.minutes()));
        minutes.setSelectAllOnFocus(true);
        LinearLayout.LayoutParams field = new LinearLayout.LayoutParams(-1, -2);
        if (state.needsInclusion()) field.topMargin = activity.getResources().getDimensionPixelSize(R.dimen.ui_gap_inline);
        body.addView(minutes, field);
        androidx.appcompat.app.AlertDialog dialog = com.subhub.app.util.ThemedDialogs.builder(activity)
                .setTitle(R.string.full_access_app_limit_minutes).setView(body)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.keyboard_save, null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    int number;
                    try { number = Integer.parseInt(String.valueOf(minutes.getText()).trim()); }
                    catch (NumberFormatException invalid) { number = 0; }
                    if (number < 1 || number > 1440) {
                        minutes.setError(activity.getString(R.string.app_timer_invalid_minutes));
                        return;
                    }
                    if (appActionCurrent(session, id)) applyAppAction(session, id, state, number);
                    dialog.dismiss();
                }));
        dialog.show();
    }

    private String appUsageDetail(JSONObject item) {
        return item.has("todayMillis") && item.has("weekMillis")
                ? activity.getString(R.string.full_access_usage_values,
                    duration(item.optLong("todayMillis")), duration(item.optLong("weekMillis")))
                : "";
    }

    private String messageText(JSONObject item) {
        String body = item.optString("detail");
        return body.isEmpty() ? activity.getString(R.string.full_access_message_unavailable) : body;
    }

    private String dated(String text, long time) {
        return time <= 0 ? text : text.isEmpty() ? date(time)
                : activity.getString(R.string.full_access_detail_time, text, date(time));
    }

    private void notificationGroup(LinearLayout row, Section session, JSONObject item, String id, String title) {
        int count = Math.max(0, item.optInt("count"));
        String summary = activity.getResources().getQuantityString(R.plurals.blackmail_notification_count, count, count);
        Bitmap appIcon = BlackmailViews.decodeNotificationIcon(item.optString("appIcon"));
        LinearLayout heading = BlackmailViews.row(row, title, dated(summary, item.optLong("time")),
                R.drawable.ic_notification_subhub, false, appIcon,
                id.isEmpty() ? null : () -> toggleGroup(session, id));
        if (appIcon == null && !id.isEmpty() && heading.getChildAt(0) instanceof FrameLayout badge
                && badge.getChildAt(0) instanceof ImageView icon)
            com.subhub.app.util.AppIcons.bind(icon, id, R.drawable.ic_notification_subhub);
        heading.setTag("blackmail_notification_group");
        heading.setSelected(session.group != null && session.group.id.equals(id));
    }

    private void toggleGroup(Section session, String id) {
        if (!current(session) || !session.pages.rows.containsKey(id)) return;
        if (session.group != null) {
            boolean collapse = session.group.id.equals(id);
            session.group.pages.clear();
            session.group = null;
            if (collapse) {
                showList(session);
                return;
            }
        }
        NotificationGroup group = new NotificationGroup(id);
        session.group = group;
        loadGroup(session, group, "");
    }

    private void loadGroup(Section session, NotificationGroup group, String cursor) {
        if (group.loading || !current(session) || session.group != group) return;
        group.loading = true;
        if (!group.pages.hasHead) showList(session);
        queueNestedPage(session, group, "group", cursor, () -> session.group == group, response -> {
            String status = response.optString("status");
            if ("ok".equals(status) && retireObsoleteNotificationPreviews(session, response)) {
                showList(session);
                loadPage(session, "");
                return;
            }
            if ("ok".equals(status)) group.pages.accept(response, cursor, false);
            else group.pages.fail(cursor, statusLabel(status));
            showList(session);
        }, () -> {
            group.pages.fail(cursor, R.string.full_access_unavailable);
            showList(session);
        });
    }

    private void addGroupRows(List<BlackmailList.Row> entries, Section session, NotificationGroup group) {
        Continuous pages = group.pages;
        String prefix = "group:" + group.id + ":";
        group.edgeKey = "item:" + group.id;
        JSONObject summary = session.pages.rows.get(group.id);
        String appIcon = summary == null ? "" : summary.optString("appIcon");
        for (JSONObject item : pages.rows.values()) {
            String key = prefix + item.optString("id");
            entries.add(new BlackmailList.Row(key, (row, position) -> {
                row.setTag("blackmail_notification_entry");
                row.setPaddingRelative(Math.round(12 * activity.getResources().getDisplayMetrics().density), 0, 0, 0);
                BlackmailViews.separator(row);
                BlackmailViews.notification(row, item, false, group.id, appIcon);
            }));
            group.edgeKey = key;
        }
        if (group.loading && !pages.hasHead) {
            entries.add(note(prefix + "loading", R.string.full_access_waiting));
        } else {
            addListStatus(entries, pages, () -> loadGroup(session, group, pages.failedCursor), prefix);
        }
    }

    private void openConversation(Section session, String id, String title) {
        if (!current(session) || conversation != null) return;
        detailScroll = navigationScroll();
        conversationScroll = scroll == null ? 0 : scroll.position();
        conversation = new Conversation(id);
        if (pageTitle != null) pageTitle.setText(title);
        session.panel.setVisibility(View.GONE);
        conversationPanel.setVisibility(View.VISIBLE);
        if (scroll != null) scroll.scrollTo(0, 0);
        loadConversation(session, conversation, "");
    }

    private void closeConversation(boolean returnToOverview) {
        if (conversation == null) return;
        if (conversation.refresh != null) main.removeCallbacks(conversation.refresh);
        conversation.pages.clear();
        conversation = null;
        conversationPanel.removeAllViews();
        conversationPanel.setVisibility(View.GONE);
        showRoute();
        if (returnToOverview && resumed) {
            if (scroll != null) scroll.restorePosition(conversationScroll);
            Section section = sections.get(selectedScope);
            if (section.cursor.isEmpty()) loadPage(section, "");
        }
    }

    private void loadConversation(Section session, Conversation thread, String cursor) {
        if (thread.loading || conversation != thread || !current(session)) return;
        thread.loading = true;
        Continuous pages = thread.pages;
        if (pages.list == null && conversationPanel.getChildCount() == 0)
            PersonUi.text(conversationPanel, activity.getText(R.string.blackmail_loading_entries), false);
        queueNestedPage(session, thread, "thread", cursor, () -> conversation == thread, response -> {
            String status = response.optString("status");
            if ("ok".equals(status)) {
                boolean first = !pages.hasHead;
                if (pages.accept(response, cursor, true) || pages.list == null)
                    showConversation(session, thread, first, !cursor.isEmpty());
                if (cursor.isEmpty()) scheduleConversationRefresh(session, thread);
            } else {
                int label = statusLabel(status);
                pages.fail(cursor, label);
                showConversation(session, thread, false, false);
                if (label == R.string.blackmail_refresh_unavailable && pages.hasHead)
                    scheduleConversationRefresh(session, thread);
            }
        }, () -> {
            pages.fail(cursor, R.string.full_access_unavailable);
            showConversation(session, thread, false, false);
        });
    }

    private void queueNestedPage(Section session, NestedPage page, String operation, String cursor,
            BooleanSupplier selected, Consumer<JSONObject> received, Runnable failed) {
        queuedPages.addFirst(new PageRequest(session, complete -> {
            if (!selected.getAsBoolean()) { complete.run(); return; }
            read(session, operation, page.id, cursor, response -> {
                if (!current(session) || !selected.getAsBoolean()) return;
                page.loading = false;
                received.accept(response);
            }, () -> {
                if (!current(session) || !selected.getAsBoolean()) return;
                page.loading = false;
                failed.run();
            }, complete);
        }));
        requestNextPage();
    }

    private void scheduleConversationRefresh(Section session, Conversation thread) {
        if (thread.refresh != null) main.removeCallbacks(thread.refresh);
        thread.refresh = () -> {
            if (conversation != thread || !current(session)) return;
            if (thread.loading) scheduleConversationRefresh(session, thread);
            else loadConversation(session, thread, "");
        };
        main.postDelayed(thread.refresh, REFRESH_MILLIS);
    }

    private void showConversation(Section session, Conversation thread, boolean first, boolean advance) {
        Continuous pages = thread.pages;
        if (pages.list == null) {
            conversationPanel.removeAllViews();
            pages.list = new BlackmailList(conversationPanel, scroll, "thread", true, () -> {
                if (conversation == thread && current(session) && pages.canAdvance() && pages.list.nearEdge())
                    loadConversation(session, thread, pages.next);
            });
        }
        List<BlackmailList.Row> entries = new ArrayList<>();
        addListStatus(entries, pages, () -> loadConversation(session, thread, pages.failedCursor), "thread:");
        List<JSONObject> items = List.copyOf(pages.rows.values());
        for (int index = items.size() - 1; index >= 0; index--) {
            JSONObject item = items.get(index);
            JSONObject previous = index + 1 < items.size() ? items.get(index + 1) : null;
            entries.add(new BlackmailList.Row("item:" + item.optString("id"), (row, position) ->
                    BlackmailViews.timelineRow(row, item, previous, this::messageText)));
        }
        pages.list.show(entries, first, advance);
    }

    private static void addRows(Map<String, JSONObject> destination, JSONArray items) {
        if (items == null) return;
        for (int index = 0; index < items.length(); index++) {
            JSONObject item = items.optJSONObject(index);
            if (item == null) continue;
            String id = item.optString("id");
            if (!id.isEmpty()) destination.putIfAbsent(id, item);
        }
    }

    private String date(long time) {
        return DateUtils.formatDateTime(activity, time, DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_TIME);
    }

    private CharSequence duration(long time) {
        return DateUtils.formatElapsedTime(Math.max(0, time) / 1000);
    }

    private void fileRow(LinearLayout card, Section session, JSONObject item) {
        String id = item.optString("id");
        if (id.isEmpty()) return;
        String title = item.optString("title");
        boolean directory = item.optBoolean("directory");
        String mime = item.optString("mime", "application/octet-stream");
        String detail = fileSizeDetail(item.optLong("size", -1));
        boolean previewable = item.optBoolean("previewable");
        Runnable open = directory ? () -> {
            if (!current(session) || session.working) return;
            session.folders.push(new Folder(id, title));
            resetDirectory(session);
        } : previewable ? () -> preview(session, id, title) : null;
        int icon = directory ? android.R.drawable.ic_menu_agenda
                : previewable ? R.drawable.ic_journal_photo : R.drawable.ic_journal_file;
        LinearLayout entry = new LinearLayout(activity);
        entry.setGravity(android.view.Gravity.CENTER_VERTICAL);
        LinearLayout copy = PersonUi.column(activity);
        entry.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout row = BlackmailViews.row(copy, title, detail, icon, false, null, open);
        if (directory) row.setTag("blackmail_folder");
        int downloadLabel = directory ? R.string.blackmail_download_folder_item : R.string.blackmail_download_item;
        BlackmailViews.fileDownload(entry, activity.getString(downloadLabel, title),
                () -> download(session, id, title, mime, directory));
        card.addView(entry, new LinearLayout.LayoutParams(-1, -2));
    }

    private String fileSizeDetail(long size) {
        return size < 0 ? "" : Formatter.formatShortFileSize(activity, size);
    }

    private void resetDirectory(Section session) {
        session.lastPage = null;
        session.cursor = "";
        session.panel.removeAllViews();
        if (!session.folders.isEmpty()) PersonUi.text(session.panel, session.folders.peek().title, true);
        PersonUi.text(session.panel, activity.getText(R.string.blackmail_loading_entries), false);
        addClose(session);
        loadPage(session, "");
    }

    private void showFolderFailure(Section session) {
        session.lastPage = null;
        session.panel.removeAllViews();
        PersonUi.text(session.panel, session.folders.peek().title, true);
        PersonUi.text(session.panel, activity.getText(R.string.full_access_unavailable), false);
        BlackmailViews.action(session.panel, R.string.role_retry, () -> {
            if (current(session) && !session.working) resetDirectory(session);
        }, false);
        addFolderUp(session);
        addClose(session);
    }

    private void addFolderUp(Section session) {
        BlackmailViews.action(session.panel, R.string.full_access_folder_up, () -> {
            if (!current(session) || session.working) return;
            session.folders.pop();
            resetDirectory(session);
        }, false);
    }

    private void preview(Section session, String id, String title) {
        if (!current(session) || session.working) return;
        session.working = true;
        worker.load(workKey(session, "preview"), () -> {
            LimitedImage output = new LimitedImage();
            session.transfer("preview", id, output);
            return decode(output.bytes());
        }, preview -> {
            if (!current(session)) return;
            session.working = false;
            if (preview == null) {
                showTransient(R.string.full_access_unavailable);
                return;
            }
            if (session.previewPanel != null) session.panel.removeView(session.previewPanel);
            LinearLayout panel = PersonUi.column(activity);
            session.previewPanel = panel;
            PersonUi.text(panel, title, true);
            ImageView image = frameView(R.string.full_access_preview_image);
            image.setImageBitmap(preview);
            panel.addView(image, new LinearLayout.LayoutParams(-1, -2));
            BlackmailViews.action(panel, R.string.blackmail_close_preview, () -> {
                if (!current(session) || session.previewPanel != panel) return;
                session.panel.removeView(panel);
                session.previewPanel = null;
            }, false);
            session.panel.addView(panel, 0, new LinearLayout.LayoutParams(-1, -2));
            if (scroll != null) scroll.post(() -> {
                if (current(session) && session.previewPanel == panel)
                    panel.requestRectangleOnScreen(new Rect(0, 0, panel.getWidth(), panel.getHeight()), false);
            });
        }, failure -> {
            if (!current(session)) return;
            session.working = false;
            showTransient(R.string.full_access_unavailable);
        });
    }

    private void download(Section session, String id, String title, String mime, boolean directory) {
        if (!current(session) || session.working) return;
        session.working = true;
        Context context = app;
        String name = directory ? title + ".zip" : title;
        String mediaType = directory ? "application/zip" : mime;
        TextView progress = PersonUi.text(session.panel, activity.getString(R.string.full_access_download_progress, name), false);
        session.panel.removeView(progress);
        session.panel.addView(progress, 0);
        AtomicLong bytes = new AtomicLong();
        updateProgress(session, progress, name, bytes);
        worker.load(workKey(session, "transfer"), () -> FullAccessDownloads.save(context, name, mediaType,
                () -> session.live.get() && (demo == null ? session.channel.isCurrent()
                        : demo.current() && session.localFiles.isStorageGrantCurrent()),
                destination -> session.transfer(directory ? "archive" : "download", id,
                        new ProgressOutput(destination, bytes))),
                uri -> {
                    if (!current(session)) return;
                    session.working = false;
                    progress.setText(R.string.full_access_download_ready);
                    BlackmailViews.action(session.panel, R.string.full_access_open_download,
                            () -> openDownloaded(uri, mediaType), false);
                }, failure -> {
                    if (!current(session)) return;
                    session.working = false;
                    progress.setText(R.string.full_access_download_failed);
                });
    }

    private void updateProgress(Section session, TextView progress, String name, AtomicLong bytes) {
        if (!current(session) || !session.working || progress.getParent() != session.panel) return;
        progress.setText(activity.getString(R.string.full_access_download_bytes, name,
                Formatter.formatShortFileSize(activity, bytes.get())));
        main.postDelayed(() -> updateProgress(session, progress, name, bytes), 250);
    }

    private void openDownloaded(Uri uri, String mime) {
        if (!resumed || !allowed.getAsBoolean()) return;
        Intent open = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { activity.startActivity(Intent.createChooser(open, activity.getText(R.string.full_access_open_download))); }
        catch (RuntimeException unavailable) { showTransient(R.string.full_access_unavailable); }
    }

    private void pollScreen(Section session) {
        if (!current(session)) return;
        long started = SystemClock.elapsedRealtime();
        screenWorker.load(workKey(session, "frame"), () -> {
            if (session.localScreen != null) {
                String state = session.localScreen.status();
                byte[] frame = session.localScreen.takeLatest();
                return new ScreenFrame(state, frame == null ? null : decode(frame));
            }
            JSONObject response = session.channel.query(command("frame", "", ""));
            String state = response.optString("status");
            String value = response.optString("image");
            Bitmap bitmap = value.isEmpty() || value.length() > MAX_IMAGE_BYTES * 4L / 3 + 16 ? null
                    : decode(Base64.decode(value, Base64.DEFAULT));
            return new ScreenFrame(state, bitmap);
        }, frame -> {
            if (!current(session)) return;
            session.connected = true;
            if ("video_ready".equals(frame.state) && session.channel != null && session.channel.supportsScreenVideo()) {
                startVideo(session);
                return;
            } else if ("streaming".equals(frame.state)) {
                if (session.image == null) {
                    session.panel.removeAllViews();
                    TextView live = PersonUi.text(session.panel, activity.getText(R.string.blackmail_live_screen), false);
                    live.setTextColor(activity.getColor(R.color.accent_text));
                    session.image = frameView(R.string.full_access_screen_image);
                    session.panel.addView(session.image, new LinearLayout.LayoutParams(-1, -2));
                    addClose(session);
                }
                if (frame.bitmap != null) session.image.setImageBitmap(frame.bitmap);
            } else if ("awaiting_consent".equals(frame.state) || "requesting_consent".equals(frame.state)) {
                int message = demo != null ? R.string.full_access_waiting : "awaiting_consent".equals(frame.state)
                        ? R.string.full_access_screen_pending : R.string.full_access_screen_requesting;
                if (session.status == null || !activity.getText(message).equals(session.status.getText()))
                    showStatus(session, message, false);
            } else {
                stopWith(session, statusLabel(frame.state));
                return;
            }
            long interval = "streaming".equals(frame.state) ? FRAME_MILLIS : 1_000;
            main.postDelayed(() -> pollScreen(session), Math.max(0, interval - (SystemClock.elapsedRealtime() - started)));
        }, failure -> { if (current(session)) stopWith(session, R.string.full_access_unavailable); });
    }

    private void startVideo(Section session) {
        session.panel.removeAllViews();
        TextView live = PersonUi.text(session.panel, activity.getText(R.string.blackmail_live_screen), false);
        live.setTextColor(activity.getColor(R.color.accent_text));

        FrameLayout screen = new FrameLayout(activity);
        screen.setMinimumHeight(Math.round(activity.getResources().getDisplayMetrics().density * 180));
        screen.setContentDescription(activity.getString(R.string.full_access_screen_image));
        TextureView video = new TextureView(activity);
        video.setAlpha(0f);
        screen.addView(video, new FrameLayout.LayoutParams(-1, -1));
        FullAccessChannel channel = session.channel;
        video.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            private boolean opened;

            @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
                if (!current(session) || opened) return;
                opened = true;
                // Codec output goes directly to this surface. Coalesce UI changes to actual visibility edges.
                AtomicBoolean visible = new AtomicBoolean();
                screenWorker.load(workKey(session, "video"), () -> {
                    Surface surface = new Surface(texture);
                    try (FullAccessVideoDecoder decoder = new FullAccessVideoDecoder(surface,
                            () -> session.live.get() && channel.isCurrent(),
                            () -> {
                                if (visible.compareAndSet(true, false)) main.post(() -> {
                                    if (current(session)) video.setAlpha(0f);
                                });
                            },
                            () -> {
                                if (visible.compareAndSet(false, true)) main.post(() -> {
                                    if (current(session)) video.setAlpha(1f);
                                });
                            })) {
                        channel.streamScreen(packet -> {
                            if (packet.kind() == FullAccessVideo.CONFIG) main.post(() -> {
                                if (!current(session)) return;
                                FullAccessVideo.Size size = packet.size();
                                int maxHeight = activity.getResources().getDisplayMetrics().heightPixels * 3 / 5;
                                int availableWidth = Math.max(1, screen.getWidth());
                                int fittedHeight = Math.min(maxHeight,
                                        Math.round((float) availableWidth * size.height() / size.width()));
                                screen.getLayoutParams().height = fittedHeight;
                                screen.requestLayout();
                                float fit = Math.min((float) availableWidth / size.width(),
                                        (float) fittedHeight / size.height());
                                FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                                        Math.max(1, Math.round(size.width() * fit)),
                                        Math.max(1, Math.round(size.height() * fit)), android.view.Gravity.CENTER);
                                video.setLayoutParams(params);
                            });
                            decoder.accept(packet);
                        });
                    } finally {
                        surface.release();
                    }
                    return null;
                }, ignored -> {
                    if (current(session)) stopWith(session, R.string.full_access_unavailable);
                }, failure -> {
                    if (current(session)) stopWith(session, R.string.full_access_unavailable);
                });
            }

            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) { }

            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
                if (opened) channel.close();
                return true;
            }

            @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) { }
        });
        session.panel.addView(screen, new LinearLayout.LayoutParams(-1, -2));
        addClose(session);
    }

    private ImageView frameView(int description) {
        ImageView frame = new ImageView(activity);
        frame.setContentDescription(activity.getString(description));
        frame.setAdjustViewBounds(true);
        frame.setScaleType(ImageView.ScaleType.FIT_CENTER);
        return frame;
    }

    private static Bitmap decode(byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_IMAGE_BYTES) return null;
        BitmapFactory.Options dimensions = new BitmapFactory.Options();
        dimensions.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, dimensions);
        if (dimensions.outWidth < 1 || dimensions.outHeight < 1
                || (long) dimensions.outWidth * dimensions.outHeight > 2_400_000L) return null;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
    }

    private void stopWith(Section session, int label) {
        session.lastPage = null;
        if (demo == null || persistent(session)) {
            closeConversation(false);
            retireLive(session);
            Section closed = sections.get(session.scope);
            closed.panel.removeAllViews();
            PersonUi.text(closed.panel, activity.getString(label), false);
            BlackmailViews.action(closed.panel, R.string.role_retry, () -> {
                if (current(closed)) openLive(closed);
            }, false);
        } else showStatus(session, label, true);
    }

    private void showStatus(Section session, int label, boolean retry) {
        LinearLayout panel = session.panel;
        panel.removeAllViews();
        session.image = null;
        session.status = PersonUi.text(panel, activity.getString(label), false);
        if (retry) BlackmailViews.action(panel, R.string.role_retry, session.refresh, false);
        if (activeLive == session && persistent(session)) addClose(session);
    }

    private void addClose(Section session) {
        BlackmailViews.action(session.panel, R.string.full_access_close_view, () -> {
            if (current(session)) selectScope(null, false);
        }, false);
    }

    private void showTransient(int label) {
        android.widget.Toast.makeText(activity, label, android.widget.Toast.LENGTH_SHORT).show();
    }

    private int statusLabel(String status) {
        return switch (status) {
            case "disabled" -> R.string.full_access_disabled;
            case "permission_required" -> demo == null ? R.string.full_access_permission_needed : R.string.demo_full_access_permission_missing;
            case "demo_notification_setup_required" -> R.string.demo_full_access_notifications_setup_required;
            case "update_required" -> R.string.full_access_update_required;
            case "declined" -> R.string.full_access_screen_declined;
            case "capture_in_use" -> R.string.full_access_screen_busy;
            case "screen_alerts_required" -> R.string.full_access_screen_sub_alerts_required;
            case "busy" -> R.string.full_access_busy;
            case "temporarily_unavailable" -> R.string.blackmail_refresh_unavailable;
            default -> R.string.full_access_unavailable;
        };
    }

    private int statusLabel(Section session, String status) {
        if (!"permission_required".equals(status)) return statusLabel(status);
        if ("files".equals(session.scope))
            return demo == null ? R.string.blackmail_files_permission_needed : R.string.blackmail_demo_files_permission_needed;
        if (demo != null) return statusLabel(status);
        return switch (session.scope) {
            case "sms" -> R.string.full_access_sms_permission_recovery;
            case "notifications" -> R.string.full_access_notification_permission_recovery;
            case "contacts", "apps" -> R.string.full_access_finish_permissions_remote;
            default -> statusLabel(status);
        };
    }

    private static JSONObject command(String operation, String node, String cursor) throws IOException {
        try {
            return new JSONObject().put("op", operation).put("node", node).put("cursor", cursor);
        } catch (JSONException impossible) {
            throw new IOException("Full Access request unavailable", impossible);
        }
    }

    private static RemoteStore.Peer resolve(Context context, PersonId id) {
        return resolve(new RemotePersonRepository(context, RemoteFeature.get(context)), id);
    }

    private static RemoteStore.Peer resolve(RemotePersonRepository people, PersonId id) {
        RemoteStore.Peer peer = people.peer(id);
        if (peer.localRole != RemoteProtocol.Role.DOM || peer.state != RemoteStore.State.ACTIVE)
            throw new SecurityException("Paired Sub unavailable");
        return peer;
    }

    /** Owns one head read at a time and closes any socket acquired after cancellation. */
    private static final class DashboardRead implements AutoCloseable {
        final long generation;
        int next;
        private volatile boolean closed;
        private CompletableFuture<FullAccessChannel> opening;

        DashboardRead(long generation) { this.generation = generation; }

        JSONObject initial(Context context, PersonId requested, DemoFullAccess local) throws Exception {
            if (local != null) {
                JSONObject pages = new JSONObject();
                for (String scope : PREVIEW_SCOPES) {
                    if (closed) return null;
                    JSONObject result;
                    try { result = page(context, requested, local, scope); }
                    catch (Exception unavailable) { result = null; }
                    pages.put(scope, result == null ? JSONObject.NULL : result);
                }
                return pages;
            }
            RemotePersonRepository people = new RemotePersonRepository(context, RemoteFeature.get(context));
            CompletableFuture<FullAccessChannel> pending = open(context, resolve(people, requested), "device_status");
            if (pending == null) return null;
            try {
                FullAccessChannel channel = pending.get();
                if (closed) return null;
                JSONObject pages;
                if (channel.supportsDashboard()) {
                    JSONObject page = channel.query(command("dashboard", "", ""));
                    pages = page.optJSONObject("pages");
                } else {
                    pages = new JSONObject().put("device_status", channel.query(command("page", "", "")));
                }
                return !closed && channel.isCurrent() && !people.hasObservedFullAccessRevocation(requested)
                        ? pages : null;
            } finally { release(pending); }
        }

        JSONObject page(Context context, PersonId requested, DemoFullAccess local, String scope) throws Exception {
            if (closed) return null;
            if (local != null) {
                if (!"files".equals(scope)) return local.page(scope, headOperation(scope, null, false), "", "");
                try (FullAccessFiles.Session files = local.openFiles(() -> !closed)) {
                    return files.list("", "");
                }
            }
            RemoteFeature feature = RemoteFeature.get(context);
            RemotePersonRepository people = new RemotePersonRepository(context, feature);
            RemoteStore.Peer peer = resolve(people, requested);
            CompletableFuture<FullAccessChannel> pending = open(context, peer, scope);
            if (pending == null) return null;
            try {
                FullAccessChannel channel = pending.get();
                if (closed) return null;
                String operation = headOperation(scope, channel, false);
                JSONObject page = channel.query(command(operation, "", ""));
                if ("update_required".equals(page.optString("status"))
                        && ("conversations".equals(operation) || "groups".equals(operation)))
                    page = channel.query(command("page", "", ""));
                return !closed && channel.isCurrent() && !people.hasObservedFullAccessRevocation(requested) ? page : null;
            } finally {
                release(pending);
            }
        }

        private synchronized CompletableFuture<FullAccessChannel> open(Context context, RemoteStore.Peer peer,
                String scope) {
            if (closed) return null;
            opening = RemoteFeature.get(context).openFullAccess(peer, scope);
            return opening;
        }

        private synchronized void release(CompletableFuture<FullAccessChannel> pending) {
            if (opening != pending) return;
            opening = null;
            pending.cancel(true);
            pending.whenComplete((channel, failure) -> { if (channel != null) channel.close(); });
        }

        @Override public synchronized void close() {
            closed = true;
            if (opening != null) release(opening);
        }
    }

    private record ScreenFrame(String state, Bitmap bitmap) { }
    private record Folder(String id, String title) { }
    private record PageRequest(Section section, Consumer<Runnable> start) { }

    static final class Continuous {
        final Map<String, JSONObject> rows = new LinkedHashMap<>();
        final Set<String> consumed = new HashSet<>();
        Map<String, JSONObject> head = Map.of();
        String headNext = "", next = "", failedCursor = "";
        boolean hasHead, partial, repeated, usageMissing;
        long since;
        int error, emptyBatches;
        BlackmailList list;

        boolean accept(JSONObject response, String cursor, boolean thread) {
            Map<String, JSONObject> batch = new LinkedHashMap<>();
            addRows(batch, response.optJSONArray("items"));
            String following = response.optString("nextCursor", "");
            boolean limited = response.optBoolean("partial");
            boolean changed = error != 0;
            if (cursor.isEmpty()) {
                if (hasHead && headNext.equals(following)
                        && List.copyOf(head.keySet()).equals(List.copyOf(batch.keySet()))) {
                    if (!failedCursor.isEmpty()) changed = false;
                    else error = 0;
                    for (var entry : batch.entrySet()) {
                        JSONObject old = head.get(entry.getKey());
                        if (!old.toString().equals(entry.getValue().toString())) {
                            rows.put(entry.getKey(), entry.getValue());
                            changed = true;
                        }
                    }
                    head = batch;
                    boolean update = changed || !partial && limited;
                    partial |= limited;
                    return update;
                }
                if (failedCursor.isEmpty() || !thread) error = 0;
                Map<String, JSONObject> older = new LinkedHashMap<>();
                if (thread && !following.isEmpty() && !batch.isEmpty()) {
                    String boundary = null;
                    for (String id : batch.keySet()) boundary = id;
                    boolean afterBoundary = false;
                    for (var entry : rows.entrySet()) {
                        if (afterBoundary) older.put(entry.getKey(), entry.getValue());
                        else afterBoundary = entry.getKey().equals(boundary);
                    }
                }
                rows.clear();
                rows.putAll(batch);
                if (older.isEmpty()) {
                    consumed.clear();
                    repeated = false;
                    error = 0;
                    failedCursor = "";
                    emptyBatches = batch.isEmpty() ? 1 : 0;
                    next = following;
                } else {
                    older.forEach(rows::putIfAbsent);
                }
                head = batch;
                headNext = following;
                hasHead = true;
                partial = limited;
            } else {
                error = 0;
                failedCursor = "";
                consumed.add(cursor);
                int previousCount = rows.size();
                batch.forEach(rows::putIfAbsent);
                emptyBatches = rows.size() == previousCount ? emptyBatches + 1 : 0;
                repeated = !following.isEmpty() && (consumed.contains(following) || emptyBatches >= 3);
                partial |= limited;
                next = repeated ? "" : following;
            }
            return true;
        }

        boolean canAdvance() {
            return error == 0 && !next.isEmpty();
        }

        void fail(String cursor, int label) {
            if (label == R.string.blackmail_refresh_unavailable) {
                if (!failedCursor.isEmpty() && cursor.isEmpty()) return;
            } else if (cursor.isEmpty() || label == R.string.full_access_disabled
                    || label == R.string.full_access_permission_needed
                    || label == R.string.demo_full_access_permission_missing) {
                clearData();
                cursor = "";
            }
            failedCursor = cursor;
            error = label;
        }

        void clear() {
            clearData();
            list = null;
        }

        private void clearData() {
            rows.clear();
            consumed.clear();
            head = Map.of();
            headNext = "";
            next = "";
            failedCursor = "";
            since = 0;
            error = 0;
            hasHead = false;
            partial = false;
            repeated = false;
            usageMissing = false;
            emptyBatches = 0;
        }
    }

    private abstract static class NestedPage {
        final String id;
        final Continuous pages = new Continuous();
        boolean loading;

        NestedPage(String id) { this.id = id; }
    }

    private static final class Conversation extends NestedPage {
        Runnable refresh;

        Conversation(String id) { super(id); }
    }

    private static final class NotificationGroup extends NestedPage {
        String edgeKey;

        NotificationGroup(String id) { super(id); }
    }

    private final class Section {
        RemoteStore.Peer peer;
        final String scope;
        final LinearLayout panel;
        final Runnable refresh = this::refresh;
        final ArrayDeque<Folder> folders = new ArrayDeque<>();
        final Continuous pages = new Continuous();
        final LruCache<String, JSONObject> rowDetails = new LruCache<>(96);
        final LruCache<String, Boolean> missingDetails = new LruCache<>(96);
        String expandedApp = "";
        FullAccessAppActions.State appActions;
        boolean appActionPending;
        String blockState = "";
        boolean blockPending;
        long usageGeneration;
        final LruCache<String, Long> usageLoaded = new LruCache<>(96);
        boolean usagePermissionMissing;
        String cursor = "";
        String scopeRevision = "";
        JSONObject lastPage;
        TextView status;
        ImageView image;
        LinearLayout previewPanel;
        NotificationGroup group;
        String notificationRevision = "";
        List<RemoteFeature.PairedNotificationPreview> forwardedPreviews = List.of();
        boolean readingForwardedPreviews;
        final AtomicBoolean live = new AtomicBoolean(true);
        volatile FullAccessChannel channel;
        FullAccessFiles.Session localFiles;
        FullAccessScreen.Session localScreen;
        CompletableFuture<FullAccessChannel> opening;
        boolean working, connected, legacyRows;

        Section(String scope, LinearLayout panel) {
            this.scope = scope;
            this.panel = panel;
        }

        private void refresh() {
            if (conversation != null || !current(this)) return;
            if (working) main.postDelayed(refresh, REFRESH_MILLIS);
            else loadPage(this, "");
        }

        synchronized boolean attach(FullAccessChannel opened) {
            if (!live.get()) {
                if (opened != null) opened.close();
                return false;
            }
            channel = opened;
            return true;
        }

        void transfer(String operation, String id, OutputStream output) throws IOException {
            if (localFiles == null) channel.transfer(command(operation, id, ""), output);
            else localFiles.transfer(id, operation, output);
        }

        void clearRows() {
            pages.clearData();
            forwardedPreviews = List.of();
            readingForwardedPreviews = false;
            worker.cancel(workKey(this, "forwarded-previews"));
            rowDetails.evictAll();
            missingDetails.evictAll();
            usageLoaded.evictAll();
            usagePermissionMissing = false;
            expandedApp = "";
            blockState = "";
            blockPending = false;
            appActions = null;
            appActionPending = false;
            worker.cancel(workKey(this, "app-actions"));
            worker.cancel(workKey(this, "app-launch-block"));
            if (group != null) group.pages.clear();
            group = null;
        }

        synchronized void retire() {
            live.set(false);
            main.removeCallbacks(refresh);
            lastPage = null;
            clearRows();
            pages.list = null;
            scopeRevision = "";
            image = null;
            status = null;
            previewPanel = null;
            if (opening != null) opening.cancel(true);
            if (channel != null) channel.close();
            if (localFiles != null) localFiles.close();
            if (localScreen != null) localScreen.close();
        }
    }

    private static final class LimitedImage extends OutputStream {
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        @Override public void write(int value) throws IOException {
            requireCapacity(1);
            output.write(value);
        }
        @Override public void write(byte[] value, int offset, int length) throws IOException {
            requireCapacity(length);
            output.write(value, offset, length);
        }
        byte[] bytes() { return output.toByteArray(); }
        private void requireCapacity(int count) throws IOException {
            if (count > MAX_IMAGE_BYTES - output.size()) throw new IOException("Preview exceeds its size limit");
        }
    }

    private static final class ProgressOutput extends OutputStream {
        private final OutputStream output;
        private final AtomicLong bytes;
        ProgressOutput(OutputStream output, AtomicLong bytes) { this.output = output; this.bytes = bytes; }
        @Override public void write(int value) throws IOException {
            output.write(value);
            bytes.incrementAndGet();
        }
        @Override public void write(byte[] value, int offset, int length) throws IOException {
            output.write(value, offset, length);
            bytes.addAndGet(length);
        }
        @Override public void flush() throws IOException { output.flush(); }
    }
}
