package com.subhub.app.people;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.StyleSpan;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.view.ViewCompat;
import androidx.lifecycle.Lifecycle;
import com.subhub.app.R;
import com.subhub.app.remote.RemoteUi;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.settings.FeatureModuleManager;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.util.SubHubNavigation;
import java.util.LinkedHashMap;
import java.util.Map;

/** Sub's contract exposes configuration details without editing or session mutation actions. */
public final class ContractActivity extends RolePage {
    private String expandedSection = "";
    private boolean expandedAbout;
    private ContractSections sections;
    private java.util.List<Object> renderedContract;
    private Portrait renderedPortrait;
    private AutoCloseable presenceObserver, configurationObserver;
    private boolean refreshQueued;
    private final Runnable refreshObservedContract = () -> {
        refreshQueued = false;
        if (canRefreshObservedContract()) refresh();
    };
    @Override public void showSectionHome() {
        expandedSection = "";
        expandedAbout = false;
        ProfilePreview preview = body.findViewById(R.id.profile_preview);
        if (preview != null) preview.collapse();
        if (sections != null) sections.updateDetails();
        super.showSectionHome();
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) {
            expandedSection = state.getString("contract_expanded_section", "");
            if ("apps".equals(expandedSection)) expandedSection = "censor";
            expandedAbout = state.getBoolean("contract_about_expanded");
        }
        page(R.string.role_contract, SubHubNavigation.Screen.CONTRACT, false);
    }

    @Override protected void onResume() {
        super.onResume();
        if (isFinishing()) return;
        presenceObserver = RemoteUi.observePresence(this::queueObservedRefresh);
        configurationObserver = RemoteUi.observeConfiguration(this::queueObservedRefresh);
    }

    @Override protected void onPause() {
        for (AutoCloseable observer : new AutoCloseable[]{presenceObserver, configurationObserver})
            if (observer != null) try { observer.close(); } catch (Exception ignored) { /* Memory-only observer. */ }
        presenceObserver = null;
        configurationObserver = null;
        body.removeCallbacks(refreshObservedContract);
        refreshQueued = false;
        super.onPause();
    }

    private void queueObservedRefresh() {
        if (canRefreshObservedContract() && !refreshQueued)
            refreshQueued = body.post(refreshObservedContract);
    }

    private boolean canRefreshObservedContract() {
        return body != null && !isFinishing() && !isDestroyed()
                && getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("contract_expanded_section", expandedSection);
        state.putBoolean("contract_about_expanded", expandedAbout);
        super.onSaveInstanceState(state);
    }

    @Override protected void refresh() {
        data.cancel("contract-cover");
        android.content.Context application = getApplicationContext();
        Portrait previousPortrait = renderedPortrait;
        data.load("contract", () -> {
            PersonSnapshot person = People.localContract(application);
            String encoded = person.contractDom == null ? "" : person.contractDom.avatar;
            Portrait portrait = previousPortrait != null && previousPortrait.encoded().equals(encoded)
                    ? previousPortrait : new Portrait(encoded, ProfileImages.decode(encoded));
            return new ContractData(person, subFeatureSections(application, person), portrait);
        }, value -> {
            java.util.List<Object> signature = PersonPresentation.contract(value.person);
            java.util.Collections.addAll(signature, value.person.contractDom, value.person.contractDomId,
                    value.person.contractDomContact,
                    People.keyholder(), com.subhub.app.relationships.RelationshipUi.provider(),
                    ControllerPinManager.domWorkspaceRevision());
            for (PersonSnapshot.Section section : value.featureSections.values())
                java.util.Collections.addAll(signature, section.key, section.summary, section.details);
            if (signature.equals(renderedContract)) return;
            renderedContract = signature;
            renderedPortrait = value.portrait;
            renderPage(() -> render(value));
        }, failure -> { renderedContract = null; renderedPortrait = null; unavailable(); });
    }

    private static Map<String, PersonSnapshot.Section> subFeatureSections(Context context, PersonSnapshot person) {
        if (person.sync.contract != PersonSnapshot.Freshness.CURRENT) return java.util.Collections.emptyMap();
        SharedPreferences settings = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE);
        Map<String, PersonSnapshot.Section> result = new LinkedHashMap<>();
        for (PersonSnapshot.Section section : person.sections) {
            if ("censor".equals(section.key) && (!SubFeaturePolicy.allowed(context, "censor")
                    || !settings.getBoolean(FeatureModuleManager.KEY_CENSOR_ENABLED, true)))
                result.put(section.key, new PersonSnapshot.Section(section.key, section.title,
                        context.getString(R.string.role_disabled), ""));
        }
        return result;
    }

    private void render(ContractData contract) {
        PersonSnapshot person = contract.person;
        body.removeAllViews();
        LinearLayout identity = OverviewUi.card(body);
        OverviewUi.heading(identity, R.string.overview_your_dom, 0, null);
        identity.setTag("person_contract_identity");
        ContractHeader.add(identity, person, expandedAbout, value -> expandedAbout = value, contract.portrait.bitmap());
        sections = new ContractSections(body, person, contract.featureSections,
                () -> expandedSection, value -> expandedSection = value);
    }

    private static final class ContractSections {
        private final android.content.Context context;
        private final boolean contractUnknown;
        private final String appScope;
        private final java.util.function.Supplier<String> expanded;
        private final java.util.function.Consumer<String> expand;
        private final Map<String, View> details = new LinkedHashMap<>();
        private final Map<String, ImageView> indicators = new LinkedHashMap<>();
        private final Map<String, View> headers = new LinkedHashMap<>();

        ContractSections(LinearLayout body, PersonSnapshot person, Map<String, PersonSnapshot.Section> featureSections,
                java.util.function.Supplier<String> expanded, java.util.function.Consumer<String> expand) {
            this.context = body.getContext();
            this.contractUnknown = person.sync.contract == PersonSnapshot.Freshness.UNKNOWN;
            this.expanded = expanded;
            this.expand = expand;
            appScope = appScopeValue(find(person, "apps"));
            LinearLayout features = OverviewUi.card(body);
            features.setTag("person_contract_features");
            OverviewUi.heading(features, R.string.overview_features, 0, null);
            if (person.sync.hasPendingConfiguration()) PersonUi.text(features, getString(R.string.role_changes_pending), false);
            if (person.sync.contract != PersonSnapshot.Freshness.CURRENT) PersonUi.text(features,
                    getString(person.sync.contract == PersonSnapshot.Freshness.STALE
                            ? R.string.role_stale_data : R.string.role_unknown_data), false);
            boolean separator = false;
            for (PersonSnapshot.Section value : person.sections) {
                if (!"censor".equals(value.key) && !"limits".equals(value.key)
                        && !"wallet".equals(value.key) && !"atmosphere".equals(value.key)) continue;
                section(features, featureSections.getOrDefault(value.key, value),
                        PersonUi.icon(value.key), separator);
                separator = true;
            }
            updateDetails();
        }

        private String getString(int id) { return context.getString(id); }

        private PersonSnapshot.Section find(PersonSnapshot person, String key) {
            for (PersonSnapshot.Section value : person.sections) if (key.equals(value.key)) return value;
            return null;
        }

        private String appScopeValue(PersonSnapshot.Section apps) {
            if (contractUnknown) return getString(R.string.overview_unknown);
            if (apps == null) return getString(R.string.role_unknown_data);
            if (getString(R.string.app_mode_always).equals(apps.summary)) return apps.summary;
            String labels = ContractAppList.commaSeparatedLabels(apps);
            if (!labels.isEmpty()) return labels;
            if (apps.summary.equals(context.getResources().getQuantityString(R.plurals.apps_included_count, 0, 0)))
                return context.getResources().getQuantityString(R.plurals.overview_apps_selected, 0, 0);
            return apps.summary;
        }

        private void section(LinearLayout parent, PersonSnapshot.Section source, int icon, boolean separator) {
            PersonSnapshot.Section value = contractUnknown ? new PersonSnapshot.Section(source.key, source.title,
                    getString(R.string.overview_unknown), "") : source;
            if (separator) OverviewUi.divider(parent);
            boolean censor = "censor".equals(value.key);
            boolean hasDetails = censor || !value.details.isEmpty() || !value.detailGroups.isEmpty();
            Runnable toggle = !hasDetails ? null : () -> {
                expand.accept(value.key.equals(expanded.get()) ? "" : value.key);
                updateDetails();
            };
            String title = switch (value.key) {
                case "limits" -> getString(R.string.app_mode_title);
                case "wallet" -> getString(R.string.overview_wallet);
                default -> value.title;
            };
            int actualIcon = "censor".equals(value.key) ? R.drawable.ic_overview_filter
                    : "limits".equals(value.key) ? R.drawable.ic_overview_clock : icon;
            LinearLayout header = OverviewUi.row(parent, actualIcon, title, value.summary, toggle, "atmosphere".equals(value.key));
            header.setTag("contract_section:" + value.key);
            if (toggle == null) return;
            ImageView indicator = (ImageView) header.getChildAt(header.getChildCount() - 1);
            LinearLayout detail = PersonUi.column(context);
            detail.setTag("contract_details:" + value.key);
            detail.setPadding(PersonUi.dp(context, 36), PersonUi.dp(context, 4), 0, PersonUi.dp(context, 8));
            if (censor) addCensorDetails(detail, value.detailGroups);
            if (value.detailGroups.isEmpty() && !value.details.isEmpty()) for (String block : value.details.split("\\n\\s*\\n")) {
                if ("atmosphere".equals(value.key) && block.startsWith(getString(R.string.atmosphere_whispers_title) + "\n"))
                    block = getString(R.string.overview_whispers) + block.substring(block.indexOf('\n'));
                addDetailBlock(detail, block);
            }
            parent.addView(detail, new LinearLayout.LayoutParams(-1, -2));
            details.put(value.key, detail); indicators.put(value.key, indicator); headers.put(value.key, header);
        }

        private void addCensorDetails(LinearLayout detail, java.util.List<PersonSnapshot.Section.DetailGroup> groups) {
            boolean hasModeDetails = false;
            for (PersonSnapshot.Section.DetailGroup group : groups) {
                if (group.heading() == 0) continue;
                if (hasModeDetails) OverviewUi.divider(detail);
                LinearLayout block = PersonUi.column(context);
                detail.addView(block, new LinearLayout.LayoutParams(-1, -2));
                TextView heading = PersonUi.text(block, getString(group.heading()), false);
                heading.setTypeface(null, Typeface.BOLD);
                ViewCompat.setAccessibilityHeading(heading, true);
                for (String row : group.rows()) addDetailBlock(block, row);
                hasModeDetails = true;
            }
            if (hasModeDetails) OverviewUi.divider(detail);
            addDetailBlock(detail, context.getString(R.string.arrangement_detail_line,
                    getString(R.string.censor_apps_scope_title), appScope)).setTag("contract_censor_app_scope");
            for (PersonSnapshot.Section.DetailGroup group : groups) {
                if (group.heading() == 0) for (String row : group.rows()) addDetailBlock(detail, row);
            }
        }

        private TextView addDetailBlock(LinearLayout detail, String block) {
            SpannableString copy = new SpannableString(block);
            int firstLine = block.indexOf('\n');
            if (firstLine > 0) copy.setSpan(new StyleSpan(Typeface.BOLD), 0, firstLine, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            return PersonUi.text(detail, copy, false);
        }

        void updateDetails() {
            if (!details.containsKey(expanded.get())) expand.accept("");
            for (String key : details.keySet()) {
                boolean open = key.equals(expanded.get());
                details.get(key).setVisibility(open ? View.VISIBLE : View.GONE);
                indicators.get(key).setRotation(open ? -90 : 90);
                ViewCompat.setStateDescription(headers.get(key), getString(open
                        ? R.string.section_expanded : R.string.section_collapsed));
            }
        }
    }

    private record Portrait(String encoded, Bitmap bitmap) {}

    private static final class ContractData {
        final PersonSnapshot person;
        final Map<String, PersonSnapshot.Section> featureSections;
        final Portrait portrait;
        ContractData(PersonSnapshot person, Map<String, PersonSnapshot.Section> featureSections, Portrait portrait) {
            this.person = person;
            this.featureSections = featureSections;
            this.portrait = portrait;
        }
    }
}
