package com.subhub.app.atmosphere;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.inputmethodservice.InputMethodService;
import android.net.Uri;
import android.os.Build;
import android.text.InputType;
import android.text.TextUtils;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.InputMethodSubtype;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Space;
import android.widget.TextView;
import androidx.core.view.ViewCompat;
import com.subhub.app.R;
import com.subhub.app.points.PointsFeaturePauses;
import com.subhub.app.remote.RemoteFeature;
import com.subhub.app.remote.RemoteUi;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.settings.SettingsRepository;
import static com.subhub.app.atmosphere.KeyboardOptions.Number.*;
import static com.subhub.app.atmosphere.KeyboardOptions.Shade.*;
import static com.subhub.app.atmosphere.KeyboardOptions.Toggle.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;

/** The user selects this keyboard through Android. Only its own taps can enter a Gag word. */
public final class GagKeyboardService extends InputMethodService {
    private static final int MAX_WORD_LENGTH = 128;
    private static final int DELETE_CONFIRMATION_MS = 80;
    private static final int DELETION_BURST_IDLE_MS = 320;
    private static final int DELETION_HISTORY_LIFETIME_MS = 60_000;
    private static final int[] RULE_READ_RETRY_MS = {250, 750, 2_000};
    private static final String[] ALTERNATE_ROWS = {"1234567890", "@#$–&-+()", "*\"':;!?"};
    private static final String[] SYMBOL_ROWS = {"1234567890", "@#$_&-+()/", "*\"':;!?"};
    private static final String[] MORE_SYMBOL_ROWS = {"~`|•√π÷×§Δ", "£¢€¥^°={}\\", "%©®™✓[]"};
    private KeyboardPreferences settings;
    private KeyboardAppearance appearance;
    private int layoutLanguage;


    private final StringBuilder word = new StringBuilder();
    private final GagRulePause rulePause = new GagRulePause();
    private final StringBuilder sentenceOpening = new StringBuilder();
    private boolean collectOpening;
    private boolean initialOpeningPending;
    private int openingWords;
    private String previousLearnedWord;
    private GagPersonalDictionary personalDictionary;
    private final List<LetterKey> letters = new ArrayList<>();
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    // Starter and next-word predictions do not depend on loading a frequency table.
    private final java.util.concurrent.ThreadPoolExecutor lexiconWorker = newLexicalWorker("gag-lexicon");
    private final java.util.concurrent.ThreadPoolExecutor suggestionWorker = newLexicalWorker("gag-suggestions");
    private final java.util.concurrent.ThreadPoolExecutor ruleWorker = newLexicalWorker("gag-rules");
    private final Runnable applyKeyboardSettings = this::applyKeyboardSettings;
    private final SharedPreferences.OnSharedPreferenceChangeListener keyboardSettingsChanged = (prefs, key) -> {
        main.removeCallbacks(applyKeyboardSettings);
        main.post(applyKeyboardSettings);
    };
    private final Runnable requestSuggestions = this::requestSuggestions;
    private java.util.concurrent.FutureTask<Void> suggestionTask, lexiconTask;
    private GagLexicon lexicon;
    private int loadingLanguage = -1;
    private int lexiconLanguage = -1;
    private long lexiconLoadGeneration;
    private volatile long suggestionGeneration;
    private GagDeleteSuggestion pendingDelete;
    private final Runnable checkDeleteSuggestions = this::checkDeleteSuggestions;
    private final GagDeletionHistory deletionHistory = new GagDeletionHistory();
    private final Runnable finishDeletionBurst = this::finishDeletionBurst;
    private final Runnable expireDeletionHistory = this::expireDeletionHistory;
    private GagDeletionHistory.Snapshot deletionStart;
    private InputConnection deletionConnection;
    private long deletionRulesRevision;
    private boolean deletionIncludesComposition;
    private int observedComposingStart = -1;
    private int observedSelectionStart = -1;
    private int observedSelectionEnd = -1;
    private int committedCursor = -1;
    private GagSuggestionSpace suggestionSpace;
    private GagSuggestionContext clipboardPasteContext;
    private PendingBracket pendingBracket;
    private char pendingPunctuation;
    private int punctuationCursor = -1;
    private List<TextView> suggestionSlots;
    private LinearLayout toolbar;
    private LinearLayout extraNumbers;
    private LinearLayout keyRows;
    private ImageButton clipboardButton;
    private FrameLayout clipboardBubble;
    private ImageView clipboardBubbleImage;
    private TextView clipboardBubbleText;
    private RemoteFeature backend;
    private AutoCloseable configurationObserver;
    private AutoCloseable workspaceObserver;
    private SharedPreferences participation;
    private boolean keyboardAlreadyEnabled;
    private final SharedPreferences.OnSharedPreferenceChangeListener participationChanged =
            (preferences, key) -> refreshWorkspace();
    private SharedPreferences runtimeSettings;
    private final SharedPreferences.OnSharedPreferenceChangeListener rulePauseChanged = this::onGagPauseChanged;
    private long requestedRevision = -1;
    private long ruleRequest;
    private int ruleReadFailures;
    private java.util.concurrent.FutureTask<Void> ruleTask;
    private final Runnable retryRules = () -> {
        requestedRevision = -1;
        refreshWorkspace();
    };
    private long editorEpoch;
    private RuleObservation ruleObservation;
    private boolean shifted, capsLock, literalWord;
    private Page page = Page.LETTERS;
    private Page pageBeforeEmoji = Page.LETTERS;
    private GagEmojiCatalog emojiCatalog;
    private int editorInputType;
    private long lastShiftTap;
    private LinearLayout keyboard;
    private GagKeyAlternativesPopup keyAlternatives;
    private GagKeyPreview keyPreview;
    private AlertDialog keyboardPicker;
    private LinearLayout keyboardHost;
    private LinearLayout clipboardPanel;
    private GagKeyAlternativesPopup clipboardMenu;
    private ClipboardManager clipboardManager;
    private GagClipboard clipboard;
    private final android.os.Handler clipboardPasteDelivery = new android.os.Handler(android.os.Looper.getMainLooper());
    private final java.util.concurrent.ThreadPoolExecutor clipboardImages =
            new java.util.concurrent.ThreadPoolExecutor(1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(1),
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    private java.util.concurrent.Future<?> clipboardImageTask;
    private GagClipboard.Entry clipboardSuggestion;
    private boolean clipboardEditing;
    private boolean clipboardPastingImage;
    private long clipboardImageTimestamp;
    private long clipboardCaptureGeneration;
    private final Runnable expireClipboard = this::refreshClipboard;
    private final ClipboardManager.OnPrimaryClipChangedListener clipboardChanged = this::captureClipboard;
    private final Runnable scanScreenshots = this::scanScreenshots;
    private final java.util.Set<Long> changedScreenshots = new java.util.HashSet<>();
    private android.database.ContentObserver screenshotObserver;
    private android.os.CancellationSignal screenshotCancellation;
    private java.util.concurrent.Future<?> screenshotTask;
    private boolean screenshotRescan;
    private boolean clipboardVisible;
    private InputConnection clipboardConnection;
    private Bitmap backdrop;
    private Page renderedPage;
    private int renderedInputType;
    private boolean renderedPasswordNumbers;
    private boolean renderedShifted, renderedCapsLock;
    private int renderedEditorAction = -1;
    private ImageButton shiftKey;
    private GagKeyPress repeatingDelete;
    private GagEmojiPicker emojiPicker;
    private int emojiReturnTargetRight;
    private boolean editorAllowed;
    private boolean keyPreviewAllowed;

    private record LetterKey(Button button, String letter, String alternate) {}
    private record KeyboardChoice(InputMethodInfo method, InputMethodSubtype subtype, CharSequence label) {}
    private record RuleObservation(long revision, ControllerPinManager.SubWorkspaceObservation workspace, GagRules rules) {
        boolean isCurrent(RemoteFeature feature) {
            return feature != null && workspace.isCurrent() && revision == feature.gagRevision();
        }
    }
    private enum Page { LETTERS, SYMBOLS, MORE_SYMBOLS, NUMBERS, EMOJI }

    @Override public void onCreate() {
        super.onCreate();
        settings = new KeyboardPreferences(this);
        layoutLanguage = settings.get(LANGUAGE);
        settings.listen(keyboardSettingsChanged);
        clipboard = new GagClipboard(new GagClipboardPins(getNoBackupFilesDir()));
        clipboard.clearThrough(GagScreenshotClipboard.preferences(this)
                .getLong(GagScreenshotClipboard.CLEARED_THROUGH, 0));
        backend = RemoteFeature.get(this);
        configurationObserver = RemoteUi.observeConfiguration(this::refreshWorkspace);
        workspaceObserver = ControllerPinManager.observeSession(this::onWorkspaceChanged);
        participation = GagParticipation.preferences(this);
        participation.registerOnSharedPreferenceChangeListener(participationChanged);
        runtimeSettings = getSharedPreferences(SettingsRepository.PREFERENCES_NAME, MODE_PRIVATE);
        runtimeSettings.registerOnSharedPreferenceChangeListener(rulePauseChanged);
    }

    @Override public void onDestroy() {
        clearDeletionHistory();
        dismissKeyboardPicker();
        dismissKeyPopups();
        stopClipboard();
        clipboard.clear();
        GagClipboardFileProvider.retireAll(getApplicationContext());
        clipboardImages.shutdownNow();
        if (configurationObserver != null) try { configurationObserver.close(); } catch (Exception ignored) { }
        if (workspaceObserver != null) try { workspaceObserver.close(); } catch (Exception ignored) { }
        participation.unregisterOnSharedPreferenceChangeListener(participationChanged);
        runtimeSettings.unregisterOnSharedPreferenceChangeListener(rulePauseChanged);
        settings.unlisten(keyboardSettingsChanged);
        clearSuggestions();
        cancelLexicalTask(lexiconWorker, lexiconTask);
        lexiconWorker.shutdownNow();
        suggestionWorker.shutdownNow();
        resetRuleRead();
        ruleWorker.shutdownNow();
        main.removeCallbacksAndMessages(null);
        backend = null;
        clearComposingWord();
        super.onDestroy();
    }

    @Override public void onStartInput(EditorInfo editor, boolean restarting) {
        clearDeletionHistory();
        observedComposingStart = -1;
        dismissKeyboardPicker();
        dismissKeyPopups();
        stopClipboard();
        super.onStartInput(editor, restarting);
        observedSelectionStart = editor == null ? -1 : editor.initialSelStart;
        observedSelectionEnd = editor == null ? -1 : editor.initialSelEnd;
        if (repeatingDelete != null) repeatingDelete.cancelRepeat();
        keyboardAlreadyEnabled = GagParticipation.keyboardEnabled(this);
        clearComposingWord();
        clearSuggestions();
        literalWord = false;
        clearPendingSpace();
        shifted = false;
        capsLock = false;
        lastShiftTap = 0;
        editorInputType = editor == null ? InputType.TYPE_NULL : editor.inputType;
        page = numberEditor() ? Page.NUMBERS : Page.LETTERS;
        boolean allowed = GagEditorPolicy.allowsReplacement(editor, getPackageName());
        boolean previewAllowed = GagEditorPolicy.allowsKeyPreview(editor);
        if (editorAllowed != allowed || keyPreviewAllowed != previewAllowed) renderedPage = null;
        editorAllowed = allowed;
        keyPreviewAllowed = previewAllowed;
        if (editorAllowed && settings.get(SUGGESTIONS)) loadLexicon();
        resetOpening(false);
        initialOpeningPending = !restarting;
        editorEpoch++;
        resetRuleRead();
        ruleObservation = null;
        refreshWorkspace();
    }

    @Override public void onStartInputView(EditorInfo editor, boolean restarting) {
        super.onStartInputView(editor, restarting);
        // Showing a hidden keyboard again can reuse the same EditorInfo without starting input.
        boolean freshInitialText = initialOpeningPending;
        initialOpeningPending = false;
        clipboardVisible = true;
        if (editorAllowed && settings.get(CLIPBOARD)) startClipboard();
        refreshWorkspace();
        if (keyboard != null) renderKeysIfNeeded(editor);
        if (editorAllowed) {
            if (!restarting) resetOpening(initiallyEmptyEditor(editor, freshInitialText));
            scheduleSuggestions();
        }
    }

    @Override public boolean onEvaluateFullscreenMode() { return false; }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (page == Page.EMOJI && emojiPicker != null && emojiPicker.handleSearchKey(event)) return true;
        return super.onKeyDown(keyCode, event);
    }

    @Override public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (page == Page.EMOJI && emojiPicker != null && emojiPicker.handleSearchKey(event)) return true;
        return super.onKeyUp(keyCode, event);
    }

    @Override public void onFinishInputView(boolean finishingInput) {
        clearDeletionHistory();
        dismissKeyboardPicker();
        dismissKeyPopups();
        stopClipboard();
        if (page == Page.EMOJI) page = pageBeforeEmoji;
        clearPendingSpace();
        resetOpening(false);
        if (repeatingDelete != null) repeatingDelete.cancelRepeat();
        leaveWordLiteral();
        super.onFinishInputView(finishingInput);
    }

    @Override public void onFinishInput() {
        clearDeletionHistory();
        observedComposingStart = -1;
        observedSelectionStart = -1;
        observedSelectionEnd = -1;
        dismissKeyboardPicker();
        dismissKeyPopups();
        stopClipboard();
        if (repeatingDelete != null) repeatingDelete.cancelRepeat();
        clearComposingWord();
        clearPendingSpace();
        resetOpening(false);
        clearSuggestions();
        editorAllowed = false;
        initialOpeningPending = false;
        editorEpoch++;
        resetRuleRead();
        ruleObservation = null;
        super.onFinishInput();
    }

    @Override public void onUpdateSelection(int oldStart, int oldEnd, int newStart, int newEnd,
            int composingStart, int composingEnd) {
        super.onUpdateSelection(oldStart, oldEnd, newStart, newEnd, composingStart, composingEnd);
        observedComposingStart = composingStart;
        observedSelectionStart = newStart;
        observedSelectionEnd = newEnd;
        if (deletionStart != null && (newStart != newEnd || newEnd > deletionStart.end()
                || newEnd < deletionStart.start() - GagDeletionHistory.MAX_DELETED)) clearDeletionHistory();
        if (suggestionSpace != null
                && suggestionSpace.cursorMoved(getCurrentInputConnection(), oldStart, oldEnd, newStart, newEnd))
            suggestionSpace = null;
        if (pendingBracket != null
                && pendingBracket.cursorMoved(getCurrentInputConnection(), oldStart, oldEnd, newStart, newEnd))
            pendingBracket = null;
        if (clipboardManager != null && !clipboard.allows(getCurrentInputConnection()))
            stopClipboard();
        if (word.length() > 0 && (composingStart < 0 || newStart != newEnd || newEnd != composingEnd)) {
            leaveWordLiteral();
            literalWord = true;
            resetOpening(false);
        }
        if (newStart == oldStart && newEnd == oldEnd) return;
        if (pendingPunctuation != 0) {
            if (newStart != newEnd || (punctuationCursor != -1 && newEnd != punctuationCursor))
                clearPendingSpace();
            else punctuationCursor = newEnd;
        }
        if (newStart != newEnd || newEnd < oldEnd) resetOpening(false);
        if (pendingDelete != null) {
            InputConnection input = getCurrentInputConnection();
            showDeleteSuggestions(input, pendingDelete.selectionCursor(input, newStart, newEnd, composingStart));
        } else if (deletionStart == null && deletionHistory.hasEntries()) {
            scheduleSuggestions();
        } else if (committedCursor != -1 && (newStart != committedCursor || newEnd != committedCursor)) {
            clearSuggestions();
        } else if (word.length() == 0 && committedCursor < 0) {
            if (newStart == newEnd && composingStart < 0 && isInputViewShown()) {
                // Editors can drop the composing span and admit the rest of the token literally.
                // The selection notification for each literal key is not a word boundary.
                if (!literalWord) scheduleSuggestions();
            } else clearSuggestions();
        }
    }

    private void refreshWorkspace() {
        RemoteFeature feature = backend;
        if (feature == null) return;
        boolean allowed = mayReadRules();
        if (!allowed && requestedRevision != -1) editorEpoch++;
        if (ruleObservation != null && (!allowed || !ruleObservation.isCurrent(feature))) {
            if (ruleObservation.rules() != null) finishWordBeforeRuleChange();
            ruleObservation = null;
            resetRuleRead();
        }
        if (!allowed) {
            if (requestedRevision != -1) resetRuleRead();
            return;
        }
        long revision = feature.gagRevision();
        if (ruleObservation != null || requestedRevision == revision) return;
        if (requestedRevision != -1) resetRuleRead();
        requestedRevision = revision;
        long request = ++ruleRequest;
        long epoch = editorEpoch;
        try {
            ruleTask = runLexicalTask(ruleWorker, () -> readRules(feature, revision, request, epoch));
        } catch (java.util.concurrent.RejectedExecutionException unavailable) {
            retryRuleRead();
        }
    }

    private boolean mayReadRules() {
        return editorAllowed && GagParticipation.allowed(participation, keyboardAlreadyEnabled);
    }

    private void onWorkspaceChanged() {
        if (ruleObservation == null && ruleTask == null && requestedRevision != -1) resetRuleRead();
        refreshWorkspace();
    }

    private void finishWordBeforeRuleChange() {
        if (word.length() == 0 || rulePause.bypasses(observeGagPause())) return;
        leaveWordLiteral();
        literalWord = true;
        resetOpening(false);
    }

    private void resetRuleRead() {
        ruleRequest++;
        cancelLexicalTask(ruleWorker, ruleTask);
        ruleTask = null;
        main.removeCallbacks(retryRules);
        requestedRevision = -1;
        ruleReadFailures = 0;
    }

    private void readRules(RemoteFeature feature, long revision, long request, long epoch) {
        RuleObservation observed = null;
        try {
            var workspace = ControllerPinManager.captureSubWorkspace(this);
            var value = workspace.allowed && revision == feature.gagRevision() ? feature.readAppliedGag() : null;
            GagSettings loaded = value == null ? null : GagSettings.from(value);
            observed = new RuleObservation(revision, workspace, loaded != null && loaded.enabled() ? loaded.rules() : null);
        } catch (org.json.JSONException | RuntimeException unavailable) {
            // Typed text stays literal until a current authoritative read succeeds.
        }
        RuleObservation result = observed;
        main.post(() -> publishRules(feature, revision, request, epoch, result));
    }

    private void publishRules(RemoteFeature feature, long revision, long request, long epoch, RuleObservation result) {
        if (backend != feature || ruleRequest != request || editorEpoch != epoch) return;
        ruleTask = null;
        if (!mayReadRules() || revision != feature.gagRevision() || (result != null && !result.isCurrent(feature))) {
            resetRuleRead();
            refreshWorkspace();
            return;
        }
        if (result == null) {
            retryRuleRead();
            return;
        }
        ruleReadFailures = 0;
        if (result.rules() != null) finishWordBeforeRuleChange();
        ruleObservation = result;
        if (result.rules() == null && word.length() != 0) scheduleSuggestions();
    }

    private void retryRuleRead() {
        if (ruleReadFailures < RULE_READ_RETRY_MS.length)
            main.postDelayed(retryRules, RULE_READ_RETRY_MS[ruleReadFailures++]);
    }

    private void onGagPauseChanged(SharedPreferences preferences, String key) {
        if (!PointsFeaturePauses.REFRESH_KEY.equals(key)) return;
        observeGagPause();
        if (editorAllowed && isInputViewShown()) scheduleSuggestions(committedCursor);
    }

    private boolean observeGagPause() {
        boolean paused = PointsFeaturePauses.paused(this, PointsFeaturePauses.GAG);
        rulePause.observe(paused, word.length() != 0);
        return paused;
    }

    private void clearComposingWord() {
        word.setLength(0);
        rulePause.clear();
    }

    private void leaveWordLiteral() {
        clearSuggestions();
        if (word.length() == 0) return;
        clearComposingWord();
        InputConnection input = getCurrentInputConnection();
        if (input != null) input.finishComposingText();
    }

    private void type(String text) {
        clearDeletionHistory();
        refreshReplacementAuthority();
        InputConnection input = getCurrentInputConnection();
        if (input == null) return;
        int character = text.codePointAt(0);
        boolean insertSpace = takePendingSpace(input, character);
        // Report selection for the separator and the newly composing character together.
        boolean batching = insertSpace && input.beginBatchEdit();
        try {
            if (insertSpace) input.commitText(" ", 1);
            typeCharacter(input, text, character);
        } finally {
            if (batching) input.endBatchEdit();
        }
    }

    private void typeCharacter(InputConnection input, String text, int character) {
        boolean inWord = (page == Page.LETTERS && GagRules.wordCharacter(character))
                || ((word.length() > 0 || literalWord) && GagRules.apostrophe(character));
        if (editorAllowed && inWord && !literalWord) {
            if (word.length() + text.length() <= MAX_WORD_LENGTH) {
                word.append(text);
                observeGagPause();
                if (!input.setComposingText(word.toString(), 1)) {
                    leaveWordLiteral();
                    literalWord = true;
                    resetOpening(false);
                    input.commitText(text, 1);
                } else scheduleSuggestions();
            } else {
                leaveWordLiteral();
                literalWord = true;
                resetOpening(false);
                input.commitText(text, 1);
            }
        } else {
            boolean committed = completeWordWithBracket(input, text);
            if (committed && editorAllowed && (character == '.' || character == ','))
                pendingPunctuation = (char) character;
            if (committed && editorAllowed) {
                if (character == '.' || character == '!' || character == '?' || character == '\n')
                    resetOpening(true);
                else if (character != ' ') resetOpening(false);
            }
            literalWord = inWord;
            if (committed && Character.isWhitespace(character)) scheduleSuggestions();
        }
        if (page == Page.LETTERS && Character.isLetter(character)) lastShiftTap = 0;
        if (shifted && !capsLock && page == Page.LETTERS && Character.isLetter(character)) {
            shifted = false;
            renderCase();
        }
        if ((page == Page.SYMBOLS || page == Page.MORE_SYMBOLS)
                && (character == ' ' || GagRules.apostrophe(character))) {
            page = Page.LETTERS;
            renderKeysIfNeeded(getCurrentInputEditorInfo());
        }
    }

    private void clearPendingSpace() {
        suggestionSpace = null;
        clipboardPasteContext = null;
        pendingBracket = null;
        pendingPunctuation = 0;
        punctuationCursor = -1;
    }

    private boolean takePendingSpace(InputConnection input, int next) {
        GagSuggestionSpace space = suggestionSpace;
        char punctuation = pendingPunctuation;
        clearPendingSpace();
        if (!editorAllowed || !Character.isLetter(next)) return false;
        if (space != null && space.matches(input)) return true;
        if (punctuation == 0) return false;
        CharSequence selected = input.getSelectedText(0);
        return (selected == null || selected.length() == 0)
                && GagPunctuation.needsSpace(punctuation, next, input.getTextBeforeCursor(2, 0),
                        input.getTextAfterCursor(2, 0));
    }

    private boolean completeWord(InputConnection input, String suffix, String suggestion) {
        clearSuggestions();
        if (word.length() == 0) {
            boolean committed = !suffix.isEmpty() && input.commitText(suffix, 1);
            if (!committed || literalWord) resetOpening(false);
            return committed;
        }
        String original = word.toString();
        String proposed = suggestion == null ? original : suggestion;
        GagRules active = rulePause.bypasses(observeGagPause()) ? null : currentRules();
        clearComposingWord();
        String completed = applyGag(active, original, proposed);
        boolean committed = suggestion == null ? input.commitText(completed + suffix, 1)
                : commitSuggestion(input, original.length(), completed);
        if (!committed) {
            resetOpening(false);
            return false;
        }
        if (completed.equals(proposed)) rememberCompletion(input, completed, suffix);
        else resetOpening(false);
        return true;
    }

    private boolean completeWordWithBracket(InputConnection input, String typed) {
        if (!editorAllowed) return completeWord(input, typed, null);
        String closing = switch (typed) {
            case "(" -> ")";
            case "[" -> "]";
            case "{" -> "}";
            default -> null;
        };
        if (closing == null) return completeWord(input, typed, null);
        boolean batching = input.beginBatchEdit();
        try {
            if (!completeWord(input, typed, null)) return false;
            try {
                // Zero places the cursor before the added closer.
                if (input.commitText(closing, 0)) {
                    GagDeleteSuggestion.Snapshot position = GagDeleteSuggestion.editorSnapshot(input);
                    if (position != null && position.left().endsWith(typed) && position.right().startsWith(closing))
                        pendingBracket = new PendingBracket(input, position);
                }
            } catch (RuntimeException unavailable) {
                // The typed opener was already committed.
            }
            return true;
        } finally {
            if (batching) input.endBatchEdit();
        }
    }

    private record PendingBracket(InputConnection connection, GagDeleteSuggestion.Snapshot position) {
        boolean cursorMoved(InputConnection current, int oldStart, int oldEnd, int newStart, int newEnd) {
            int cursor = position.cursor();
            // The opener and its auto-closer share the same post-edit caret. Ignore queued
            // selection updates from before that caret was reached.
            return current != connection || (oldStart == cursor && oldEnd == cursor
                    && (newStart != cursor || newEnd != cursor));
        }

        boolean matches(InputConnection current) {
            return current == connection && position.equals(GagDeleteSuggestion.editorSnapshot(current));
        }
    }

    private boolean commitSuggestion(InputConnection input, int originalLength, String completed) {
        GagDeleteSuggestion.Snapshot before = GagDeleteSuggestion.editorSnapshot(input);
        if (!input.commitText(completed, 1)) return false;
        suggestionSpace = GagSuggestionSpace.capture(input, before, originalLength, completed);
        return true;
    }

    private String applyGag(String original, String proposed) {
        return applyGag(activeGagRules(), original, proposed);
    }

    private GagRules activeGagRules() {
        return observeGagPause() ? null : currentRules();
    }

    private GagRules currentRules() {
        RuleObservation observation = ruleObservation;
        return observation != null && observation.isCurrent(backend) && mayReadRules() ? observation.rules() : null;
    }

    private static String applyGag(GagRules active, String original, String proposed) {
        return active == null ? proposed
                : active.complete(original, proposed, bound -> ThreadLocalRandom.current().nextInt(bound));
    }

    private void resetOpening(boolean collect) {
        resetSentenceOpening(collect);
        previousLearnedWord = null;
    }

    private void resetSentenceOpening(boolean collect) {
        sentenceOpening.setLength(0);
        openingWords = 0;
        collectOpening = collect;
    }

    private boolean rememberWord(GagPersonalDictionary personal, String learned, String predecessor) {
        String opener = null;
        if (collectOpening) {
            if (openingWords > 0) sentenceOpening.append(' ');
            sentenceOpening.append(learned);
            if (++openingWords >= 2) opener = sentenceOpening.toString();
            if (openingWords == 3) resetSentenceOpening(false);
        }
        return personal.recordToken(learned, opener, predecessor);
    }

    private void rememberCompletion(InputConnection input, String completed, String suffix) {
        EditorInfo editor = getCurrentInputEditorInfo();
        if (!editorAllowed || !GagEditorPolicy.allowsReplacement(editor, getPackageName())) {
            resetOpening(false);
            return;
        }
        GagPersonalDictionary personal = personalDictionary();
        if (!personal.isLearningEnabled()) {
            resetOpening(false);
            return;
        }
        String[] tokens = completed.split(" ");
        String predecessor = tokens.length == 1 && previousLearnedWord != null
                && followsLearnedWord(input, completed, suffix) ? previousLearnedWord : null;
        // A multi-word spelling repair still learns its words but does not train context.
        previousLearnedWord = null;
        for (String token : tokens) {
            if (rememberWord(personal, token, predecessor) && tokens.length == 1)
                previousLearnedWord = token;
        }
    }

    private boolean followsLearnedWord(InputConnection input, String completed, String suffix) {
        // Check only the two current words. Never retain preceding editor contents.
        String ending = previousLearnedWord + " " + completed + suffix;
        try {
            CharSequence before = input.getTextBeforeCursor(ending.length() + 1, 0);
            if (before == null || !before.toString().endsWith(ending)) return false;
            int start = before.length() - ending.length();
            if (start == 0) return true;
            int boundary = Character.codePointBefore(before, start);
            return !GagRules.wordCharacter(boundary) && !GagRules.apostrophe(boundary)
                    && !Character.isDigit(boundary) && boundary != '_' && boundary != '-';
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private synchronized GagPersonalDictionary personalDictionary() {
        if (personalDictionary == null) personalDictionary = new GagPersonalDictionary(this);
        return personalDictionary;
    }

    private void backspace() {
        PendingBracket bracket = pendingBracket;
        clearPendingSpace();
        resetOpening(false);
        refreshReplacementAuthority();
        InputConnection input = getCurrentInputConnection();
        if (input == null) return;
        if (editorAllowed && word.length() == 0 && bracket != null && bracket.matches(input)
                && input.deleteSurroundingText(1, 1)) {
            showDeleteSuggestions(input, bracket.position().cursor() - 1);
            return;
        }
        trackDeletion(input);
        if (word.length() > 0) {
            int length = word.length();
            word.delete(word.offsetByCodePoints(length, -1), length);
            if (word.length() == 0) rulePause.clear();
            boolean accepted = word.length() == 0 ? input.commitText("", 1) : input.setComposingText(word.toString(), 1);
            if (accepted) {
                scheduleSuggestions();
                return;
            }
            clearComposingWord();
            input.finishComposingText();
            literalWord = true;
        }
        clearSuggestions();
        if (canSuggest()) pendingDelete = GagDeleteSuggestion.capture(input);
        sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL);
        if (pendingDelete != null) main.postDelayed(checkDeleteSuggestions, DELETE_CONFIRMATION_MS);
    }

    private void checkDeleteSuggestions() {
        if (pendingDelete == null) return;
        InputConnection input = getCurrentInputConnection();
        if (!pendingDelete.isFor(input)) return;
        int cursor = pendingDelete.deletedCursor(input);
        if (cursor >= 0) showDeleteSuggestions(input, cursor);
        else scheduleSuggestions();
    }

    private void showDeleteSuggestions(InputConnection input, int cursor) {
        if (cursor < 0) return;
        if (cursor == 0 && isEmptyEditor(input)) resetOpening(true);
        scheduleSuggestions(cursor);
    }

    private long currentDeletionRulesRevision() {
        return backend == null ? -1 : backend.gagRevision();
    }

    private boolean mayUseDeletionHistory(InputConnection input) {
        return editorAllowed && input != null && input == deletionConnection
                && deletionRulesRevision == currentDeletionRulesRevision()
                && (!deletionIncludesComposition || phraseRepairAllowed());
    }

    private void trackDeletion(InputConnection input) {
        boolean composing = word.length() != 0 || observedComposingStart >= 0;
        if (!editorAllowed || (composing && !phraseRepairAllowed())) {
            clearDeletionHistory();
            return;
        }
        if (!mayUseDeletionHistory(input)) clearDeletionHistory();
        if (deletionStart == null) {
            deletionStart = GagDeleteSuggestion.historySnapshot(input);
            if (deletionStart == null) {
                clearDeletionHistory();
                return;
            }
            deletionConnection = input;
            deletionRulesRevision = currentDeletionRulesRevision();
        }
        deletionIncludesComposition |= composing;
        main.removeCallbacks(finishDeletionBurst);
        main.postDelayed(finishDeletionBurst, DELETION_BURST_IDLE_MS);
    }

    private void finishDeletionBurst() {
        GagDeletionHistory.Snapshot start = deletionStart;
        deletionStart = null;
        InputConnection input = getCurrentInputConnection();
        if (start == null || !mayUseDeletionHistory(input)) {
            clearDeletionHistory();
            return;
        }
        boolean hadHistory = deletionHistory.hasEntries();
        GagDeletionHistory.Snapshot current = GagDeleteSuggestion.historySnapshot(input);
        deletionHistory.record(start, current);
        if (!deletionHistory.hasEntries()) clearDeletionHistory();
        else if (!start.equals(current)) renewDeletionHistory();
        if (hadHistory || deletionHistory.hasEntries()) scheduleSuggestions();
    }

    private void renewDeletionHistory() {
        main.removeCallbacks(expireDeletionHistory);
        main.postDelayed(expireDeletionHistory, DELETION_HISTORY_LIFETIME_MS);
    }

    private void expireDeletionHistory() {
        if (deletionStart != null) {
            // Let the active burst finish without carrying forward expired steps.
            deletionHistory.clear();
            return;
        }
        clearDeletionHistory();
        scheduleSuggestions();
    }

    private void clearDeletionHistory() {
        main.removeCallbacks(finishDeletionBurst);
        main.removeCallbacks(expireDeletionHistory);
        deletionStart = null;
        deletionConnection = null;
        deletionIncludesComposition = false;
        deletionHistory.clear();
    }

    private boolean canShowDeletionActions() {
        return settings.get(SUGGESTIONS) && editorAllowed && isInputViewShown() && suggestionSlots != null && clipboardPanel == null
                && page != Page.EMOJI && deletionStart == null && deletionHistory.hasEntries();
    }

    private boolean showDeletionActions(InputConnection input) {
        if (!canShowDeletionActions()) return false;
        if (!mayUseDeletionHistory(input)) {
            clearDeletionHistory();
            return false;
        }
        GagDeletionHistory.Snapshot current = GagDeleteSuggestion.historySnapshot(input);
        boolean undo = deletionHistory.edit(GagDeletionHistory.Action.UNDO, current) != null;
        boolean redo = deletionHistory.edit(GagDeletionHistory.Action.REDO, current) != null;
        if (!undo && !redo) {
            clearDeletionHistory();
            return false;
        }
        long generation = suggestionGeneration;
        bindSuggestionSlots(suggestionSlots, List.of(), null);
        bindDeletionAction(input, 0, GagDeletionHistory.Action.UNDO, R.string.gag_keyboard_undo, undo, generation);
        bindDeletionAction(input, 1, GagDeletionHistory.Action.REDO, R.string.gag_keyboard_redo, redo, generation);
        return true;
    }

    private void bindDeletionAction(InputConnection input, int slot, GagDeletionHistory.Action action,
            int label, boolean enabled, long generation) {
        TextView view = suggestionSlots.get(slot);
        view.setText(label);
        view.setVisibility(View.VISIBLE);
        view.setEnabled(enabled);
        view.setAlpha(enabled ? 1f : .45f);
        view.setOnClickListener(enabled ? ignored -> applyDeletionAction(input, action, generation) : null);
    }

    private void applyDeletionAction(InputConnection input, GagDeletionHistory.Action action, long generation) {
        refreshReplacementAuthority();
        if (suggestionGeneration != generation || input != getCurrentInputConnection()
                || !canShowDeletionActions()) return;
        GagDeletionHistory.Edit edit = mayUseDeletionHistory(input)
                ? deletionHistory.edit(action, GagDeleteSuggestion.historySnapshot(input)) : null;
        if (edit == null || ((word.length() != 0 || observedComposingStart >= 0) && !phraseRepairAllowed())) {
            clearDeletionHistory();
            scheduleSuggestions();
            return;
        }
        clearPendingSpace();
        resetOpening(false);
        clearComposingWord();
        GagDeletionHistory.Snapshot expected = edit.destination(action);
        boolean applied = false;
        try {
            input.beginBatchEdit();
            try {
                if (input.finishComposingText()) {
                    if (action == GagDeletionHistory.Action.UNDO) {
                        applied = input.commitText(edit.deleted(), 1)
                                && (expected.start() == expected.end() || input.setSelection(expected.start(), expected.end()));
                    } else if (edit.before().selected().isEmpty()) {
                        applied = input.deleteSurroundingText(edit.deleted().length(), 0);
                    } else {
                        applied = (edit.before().start() == edit.after().start()
                                || input.setSelection(edit.after().start(), edit.before().end()))
                                && input.commitText("", 1);
                    }
                }
            } finally {
                input.endBatchEdit();
            }
        } catch (RuntimeException unavailable) {
            // The receiving editor can disappear while a tap is being dispatched.
        }
        GagDeletionHistory.Snapshot current = applied ? GagDeleteSuggestion.historySnapshot(input) : null;
        if (!deletionHistory.confirm(action, edit, current)) clearDeletionHistory();
        else renewDeletionHistory();
        literalWord = current != null && current.selected().isEmpty() && !current.left().isEmpty()
                && GagRules.wordCharacter(current.left().codePointBefore(current.left().length()));
        scheduleSuggestions();
    }

    private void enter() {
        clearDeletionHistory();
        clearPendingSpace();
        refreshReplacementAuthority();
        InputConnection input = getCurrentInputConnection();
        if (input == null) return;
        completeWord(input, "", null);
        literalWord = false;
        boolean insertedNewline = !sendDefaultEditorAction(true) && input.commitText("\n", 1);
        resetOpening(insertedNewline);
        if (insertedNewline) scheduleSuggestions();
    }

    private void refreshReplacementAuthority() {
        observeGagPause();
        refreshWorkspace();
    }

    @Override public View onCreateInputView() {
        clearClipboardSuggestion();
        dismissKeyPopups();
        closeClipboard();
        Context theme = new ContextThemeWrapper(this, R.style.Theme_SubHub_Keyboard);
        LinearLayout surface = new LinearLayout(theme);
        surface.setOrientation(LinearLayout.VERTICAL);
        surface.setBackgroundColor(Color.BLACK);
        keyboard = new LinearLayout(theme) {
            @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY) {
                    int width = Math.round(MeasureSpec.getSize(widthMeasureSpec) * settings.get(WIDTH) / 100f);
                    widthMeasureSpec = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY);
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }
        };
        surface.setGravity(Gravity.CENTER_HORIZONTAL);
        keyAlternatives = new GagKeyAlternativesPopup(keyboard, () -> settings.get(ACTION));
        keyPreview = new GagKeyPreview();
        keyboard.setOrientation(LinearLayout.VERTICAL);
        keyboard.setMotionEventSplittingEnabled(true);
        keyboard.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        refreshAppearance();
        keyboardHost = surface;
        clipboardPanel = null;
        surface.addView(keyboard, new LinearLayout.LayoutParams(-1, -2));
        extraNumbers = null;
        renderToolbar();
        keyRows = new LinearLayout(keyboard.getContext());
        keyRows.setOrientation(LinearLayout.VERTICAL);
        keyboard.addView(keyRows, new LinearLayout.LayoutParams(-1, -2));
        surface.setOnApplyWindowInsetsListener((view, insets) -> {
            view.post(() -> reserveNavigationBar(view, insets));
            return insets;
        });
        surface.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> {
            WindowInsets insets = view.getRootWindowInsets();
            if (insets != null) reserveNavigationBar(view, insets);
        });
        refreshWorkspace();
        renderedEditorAction = -1;
        renderKeysIfNeeded(getCurrentInputEditorInfo());
        return surface;
    }

    private void refreshAppearance() {
        appearance = new KeyboardAppearance(this, settings, compact());
        if (backdrop == null && settings.get(BACKGROUND) == KeyboardOptions.ARTWORK)
            backdrop = BitmapFactory.decodeResource(getResources(), R.drawable.bg_gag_keyboard);
        keyboard.setBackground(appearance.backdrop(backdrop));
        keyboard.setPadding(dp(2), 0, dp(2), appearance.verticalPadding());
    }

    private void applyKeyboardSettings() {
        int language = settings.get(LANGUAGE);
        if (language != layoutLanguage) {
            layoutLanguage = language;
            invalidateSuggestionRequest();
        }
        if (editorAllowed && settings.get(SUGGESTIONS)) loadLexicon();
        if (keyboard == null) return;
        if (!settings.get(CLIPBOARD) && clipboardVisible) {
            stopClipboard();
            clipboardVisible = isInputViewShown();
        } else if (settings.get(CLIPBOARD) && isInputViewShown() && editorAllowed) {
            clipboardVisible = true;
            startClipboard();
        }
        if (!settings.get(CLIPBOARD_SHORTCUT)) clearClipboardSuggestion();
        if (clipboardPanel != null) closeClipboard();
        refreshAppearance();
        keyboard.removeView(toolbar);
        keyboard.removeView(keyRows);
        if (extraNumbers != null) keyboard.removeView(extraNumbers);
        extraNumbers = null;
        renderToolbar();
        keyboard.addView(keyRows, new LinearLayout.LayoutParams(-1, -2));
        renderedPage = null;
        renderKeysIfNeeded(getCurrentInputEditorInfo());
    }

    private void reserveNavigationBar(View surface, WindowInsets insets) {
        if (android.os.Build.VERSION.SDK_INT < 30 || !surface.isLaidOut()) return;
        WindowManager manager = getSystemService(WindowManager.class);
        if (manager == null) return;
        android.graphics.Insets bars = insets.getInsetsIgnoringVisibility(
                WindowInsets.Type.navigationBars() | WindowInsets.Type.captionBar());
        android.graphics.Rect display = manager.getMaximumWindowMetrics().getBounds();
        int[] location = new int[2];
        surface.getLocationOnScreen(location);
        int left = Math.max(0, display.left + bars.left - location[0]);
        int right = Math.max(0, location[0] + surface.getWidth() - (display.right - bars.right));
        // Android can place the IME's navigation controls above a separate system navigation area.
        View decor = getWindow().getWindow().getDecorView();
        int[] decorLocation = new int[2];
        decor.getLocationOnScreen(decorLocation);
        int decorBottom = Math.min(display.bottom, decorLocation[1] + decor.getHeight());
        int bottom = Math.max(0, location[1] + surface.getHeight() - (decorBottom - bars.bottom));
        if (left != surface.getPaddingLeft() || right != surface.getPaddingRight()
                || bottom != surface.getPaddingBottom()) surface.setPadding(left, 0, right, bottom);
    }

    private void renderKeysIfNeeded(EditorInfo editor) {
        int action = editor == null || (editor.imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
                ? EditorInfo.IME_ACTION_NONE : editor.imeOptions & EditorInfo.IME_MASK_ACTION;
        int keyInputType = page == Page.NUMBERS ? editorInputType : InputType.TYPE_NULL;
        boolean showPasswordNumbers = page == Page.LETTERS && GagEditorPolicy.isTextPassword(editorInputType);
        if (renderedPage != page || renderedInputType != keyInputType || renderedEditorAction != action
                || renderedPasswordNumbers != showPasswordNumbers) {
            renderedPage = page;
            renderedInputType = keyInputType;
            renderedEditorAction = action;
            renderedPasswordNumbers = showPasswordNumbers;
            renderKeys(action, showPasswordNumbers);
        } else if (renderedShifted != shifted || renderedCapsLock != capsLock) {
            renderCase();
        }
    }

    private void renderKeys(int editorAction, boolean showPasswordNumbers) {
        dismissKeyPopups();
        if (repeatingDelete != null) repeatingDelete.cancelRepeat();
        emojiPicker = null;
        keyRows.removeAllViews();
        letters.clear();
        shiftKey = null;
        toolbar.setVisibility(page == Page.EMOJI || showPasswordNumbers
                || (!settings.get(SUGGESTIONS) && !settings.get(CLIPBOARD))
                ? View.GONE : View.VISIBLE);
        if (!settings.get(SUGGESTIONS)) clearDeletionHistory();
        updateNumberRow(showPasswordNumbers || (page == Page.LETTERS && settings.get(NUMBER_ROW)));
        clipboardButton.setVisibility(!settings.get(CLIPBOARD) ? View.GONE
                : editorAllowed ? View.VISIBLE : View.INVISIBLE);
        renderClipboardBubble();
        if (page == Page.EMOJI) {
            clearClipboardSuggestion();
            int height = toolbarHeight() + 4 * appearance.keyHeight();
            emojiPicker = new GagEmojiPicker(keyboard.getContext(),
                    getSharedPreferences(GagEmojiUsage.PREFS, MODE_PRIVATE), emojiCatalog, compact(),
                    emojiReturnTargetRight, settings.get(ACTION), () -> editorAllowed && personalDictionary().isLearningEnabled(),
                    this::insertEmoji, this::showLettersFromEmoji, this::backspace);
            keyRows.addView(emojiPicker, new LinearLayout.LayoutParams(-1, height));
            return;
        }
        refreshClipboardSuggestion();
        scheduleSuggestions();
        if (page == Page.NUMBERS) {
            renderNumberKeys(editorAction);
            return;
        }
        String[] rows = switch (page) {
            case SYMBOLS -> SYMBOL_ROWS;
            case MORE_SYMBOLS -> MORE_SYMBOL_ROWS;
            default -> KeyboardOptions.letterRows(layoutLanguage);
        };
        boolean lettersPage = page == Page.LETTERS;
        for (int rowIndex = 0; rowIndex < rows.length; rowIndex++) {
            LinearLayout row = row();
            if (lettersPage && rowIndex == 1 && rows[rowIndex].length() < 10) spacer(row, .5f);
            if (rowIndex == 2) {
                if (lettersPage) {
                    shiftKey = iconKey(row, 1.5f, MODIFIER, R.drawable.ic_gag_shift,
                            R.string.gag_keyboard_shift, this::shift, false);
                } else if (page == Page.MORE_SYMBOLS) {
                    pageKey(row, "?123", 1.5f, R.string.gag_keyboard_symbols, Page.SYMBOLS);
                } else {
                    pageKey(row, "=\\<", 1.5f, R.string.gag_keyboard_more_symbols, Page.MORE_SYMBOLS);
                }
            }
            for (int index = 0; index < rows[rowIndex].length(); index++) {
                String label = rows[rowIndex].substring(index, index + 1);
                if (lettersPage) {
                    String alternates = ALTERNATE_ROWS[rowIndex];
                    String alternate = index < alternates.length() ? alternates.substring(index, index + 1) : "";
                    letter(row, label, alternate);
                }
                else symbolKey(row, label, LETTER, 26);
            }
            if (rowIndex == 2) renderDelete(row, 1.5f);
            if (lettersPage && rowIndex == 1 && rows[rowIndex].length() < 10) spacer(row, .5f);
        }
        LinearLayout bottom = row();
        if (lettersPage) pageKey(bottom, "?123", 1.5f, R.string.gag_keyboard_symbols, Page.SYMBOLS);
        else pageKey(bottom, "ABC", 1.5f, R.string.gag_keyboard_letters, Page.LETTERS);
        String left = page == Page.MORE_SYMBOLS ? "<" : ",";
        String right = page == Page.MORE_SYMBOLS ? ">" : ".";
        if (editorAllowed && ",".equals(left)) emojiCommaKey(bottom);
        else symbolKey(bottom, left, MODIFIER, 24);
        if (!lettersPage) pageKey(bottom, "1 2\n3 4", 1f, R.string.gag_keyboard_numbers, Page.NUMBERS);
        renderSpace(bottom, lettersPage ? 5f : 4f);
        symbolKey(bottom, right, MODIFIER, 24);
        renderEnter(bottom, editorAction, 1.5f);
        renderCase();
    }

    private void openEmojiPicker(View opener) {
        if (!editorAllowed || getCurrentInputConnection() == null
                || (page != Page.LETTERS && page != Page.SYMBOLS)) return;
        if (emojiCatalog == null) {
            try {
                emojiCatalog = GagEmojiCatalog.load(this);
            } catch (java.io.IOException unreadable) {
                android.widget.Toast.makeText(this, R.string.gag_emoji_unavailable,
                        android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
        }
        int[] openerLocation = new int[2];
        int[] rowsLocation = new int[2];
        opener.getLocationOnScreen(openerLocation);
        keyRows.getLocationOnScreen(rowsLocation);
        emojiReturnTargetRight = openerLocation[0] + opener.getWidth() - rowsLocation[0];
        pageBeforeEmoji = page;
        clearSuggestions();
        page = Page.EMOJI;
        renderKeysIfNeeded(getCurrentInputEditorInfo());
    }

    private void showLettersFromEmoji() {
        if (page != Page.EMOJI) return;
        page = Page.LETTERS;
        renderKeysIfNeeded(getCurrentInputEditorInfo());
        scheduleSuggestions();
    }

    private boolean insertEmoji(String emoji) {
        if (page != Page.EMOJI || !editorAllowed) return false;
        refreshReplacementAuthority();
        InputConnection input = getCurrentInputConnection();
        if (input == null) return false;
        clearDeletionHistory();
        clearPendingSpace();
        boolean committed = completeWord(input, emoji, null);
        literalWord = false;
        if (committed) resetOpening(false);
        return committed;
    }

    private boolean numberEditor() {
        int inputClass = editorInputType & InputType.TYPE_MASK_CLASS;
        return inputClass == InputType.TYPE_CLASS_NUMBER || inputClass == InputType.TYPE_CLASS_PHONE
                || inputClass == InputType.TYPE_CLASS_DATETIME;
    }

    private void renderNumberKeys(int editorAction) {
        int inputClass = editorInputType & InputType.TYPE_MASK_CLASS;
        boolean phone = inputClass == InputType.TYPE_CLASS_PHONE;
        boolean dateTime = inputClass == InputType.TYPE_CLASS_DATETIME;
        boolean number = inputClass == InputType.TYPE_CLASS_NUMBER;
        LinearLayout first = row();
        renderDigits(first, "123");
        renderNumericSymbol(first, phone ? "+" : dateTime ? "/" :
                !number || (editorInputType & InputType.TYPE_NUMBER_FLAG_SIGNED) != 0 ? "-" : "");
        LinearLayout second = row();
        renderDigits(second, "456");
        renderNumericSymbol(second, phone ? "*" : dateTime ? ":" :
                !number || (editorInputType & InputType.TYPE_NUMBER_FLAG_DECIMAL) != 0 ? "." : "");
        LinearLayout third = row();
        renderDigits(third, "789");
        renderDelete(third, 1f);
        LinearLayout bottom = row();
        if (numberEditor()) renderNumericSymbol(bottom, phone ? "#" : "");
        else pageKey(bottom, "ABC", 1f, R.string.gag_keyboard_letters, Page.LETTERS);
        renderDigits(bottom, "0");
        if (numberEditor()) renderNumericSymbol(bottom, dateTime ? "-" : "");
        else renderSpace(bottom, 1f);
        renderEnter(bottom, editorAction, 1f);
    }

    private void renderDigits(LinearLayout row, String digits) {
        for (int i = 0; i < digits.length(); i++) {
            String digit = digits.substring(i, i + 1);
            bindCharacterPress(key(row, digit, 1, LETTER, 26, () -> type(digit)), null);
        }
    }

    private void renderNumericSymbol(LinearLayout row, String symbol) {
        if (symbol.isEmpty()) spacer(row, 1f);
        else bindCharacterPress(key(row, symbol, 1f, MODIFIER, 24, () -> type(symbol)), null);
    }

    private void pageKey(LinearLayout row, String title, float weight, int description, Page target) {
        Button button = key(row, title, weight, target == Page.NUMBERS ? LETTER : MODIFIER,
                target == Page.NUMBERS && compact() ? 11 : 17, () -> {
                    clearSuggestions();
                    page = target;
                    renderKeysIfNeeded(getCurrentInputEditorInfo());
                });
        if (target == Page.NUMBERS) button.setSingleLine(false);
        button.setContentDescription(getString(description));
    }

    private void renderDelete(LinearLayout row, float weight) {
        iconKey(row, weight, MODIFIER, R.drawable.ic_gag_backspace,
                R.string.gag_keyboard_delete, this::backspace, true);
    }

    private void renderSpace(LinearLayout row, float weight) {
        String label = page == Page.NUMBERS ? "" : switch (layoutLanguage) {
            case KeyboardOptions.ENGLISH -> getString(R.string.keyboard_language_en_badge);
            case KeyboardOptions.GERMAN -> getString(R.string.keyboard_language_de_badge);
            default -> getString(R.string.gag_keyboard_language);
        };
        Button space = key(row, label, weight, LETTER, 13, () -> type(" "));
        space.setContentDescription(getString(R.string.gag_keyboard_space));
        space.setOnLongClickListener(view -> { chooseKeyboard(view); return true; });
    }

    private void shift() {
        long now = android.os.SystemClock.uptimeMillis();
        if (capsLock) {
            capsLock = false;
            shifted = false;
            lastShiftTap = 0;
        } else if (shifted && lastShiftTap != 0
                && now - lastShiftTap <= ViewConfiguration.getDoubleTapTimeout()) {
            capsLock = true;
            lastShiftTap = 0;
        } else {
            shifted = !shifted;
            lastShiftTap = shifted ? now : 0;
        }
        renderCase();
        if (shifted && changeSelectedCase(capsLock)) return;
        if (word.length() == 0 && committedCursor < 0) scheduleSuggestions();
    }

    private boolean changeSelectedCase(boolean allCaps) {
        // The operation is literal, local and never reads protected/password editor selections.
        if (page != Page.LETTERS || (editorInputType & InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT
                || !GagEditorPolicy.allowsKeyPreview(getCurrentInputEditorInfo())) return false;
        InputConnection input = getCurrentInputConnection();
        if (input == null) return false;
        long epoch = editorEpoch;
        try {
            var selected = GagSelectionCase.selection(input);
            if (selected == null) return false;
            String language = KeyboardOptions.languageTag(layoutLanguage,
                    getResources().getConfiguration().getLocales().get(0).getLanguage());
            String replacement = GagSelectionCase.change(selected.text(), Locale.forLanguageTag(language), allCaps);
            if (replacement.equals(selected.text())) return true;
            if (selected.start() > Integer.MAX_VALUE - replacement.length()) return false;
            input.beginBatchEdit();
            try {
                if (!input.finishComposingText() || input != getCurrentInputConnection() || epoch != editorEpoch
                        || !selected.equals(GagSelectionCase.selection(input))) return false;
                CharSequence live = input.getSelectedText(0);
                if (live == null || !selected.text().contentEquals(live)) return false;
                clearDeletionHistory();
                clearPendingSpace();
                clearSuggestions();
                clearComposingWord();
                resetOpening(false);
                literalWord = false;
                if (!input.commitText(replacement, 1)) return false;
                // Keep the new range highlighted, including when uppercase expands a character.
                input.setSelection(selected.start(), selected.start() + replacement.length());
                return true;
            } finally { input.endBatchEdit(); }
        } catch (RuntimeException unavailable) {
            // Editor changed or does not support verified editing. Do not retry on a new field.
            return false;
        }
    }

    private void renderEnter(LinearLayout row, int action, float weight) {
        switch (action) {
            case EditorInfo.IME_ACTION_SEARCH -> iconKey(row, weight, ACTION,
                    R.drawable.ic_gag_search, R.string.gag_keyboard_search, this::enter, false);
            case EditorInfo.IME_ACTION_DONE -> iconKey(row, weight, ACTION,
                    R.drawable.ic_gag_done, R.string.gag_keyboard_done, this::enter, false);
            case EditorInfo.IME_ACTION_GO, EditorInfo.IME_ACTION_SEND,
                    EditorInfo.IME_ACTION_NEXT, EditorInfo.IME_ACTION_PREVIOUS -> {
                int label = switch (action) {
                    case EditorInfo.IME_ACTION_GO -> R.string.gag_keyboard_go;
                    case EditorInfo.IME_ACTION_SEND -> R.string.gag_keyboard_send;
                    case EditorInfo.IME_ACTION_NEXT -> R.string.gag_keyboard_next;
                    default -> R.string.gag_keyboard_previous;
                };
                key(row, getString(label), weight, ACTION, 11, this::enter);
            }
            default -> iconKey(row, weight, ACTION,
                    R.drawable.ic_gag_return, R.string.gag_keyboard_enter, this::enter, false);
        }
    }

    private void renderToolbar() {
        LinearLayout tools = new LinearLayout(keyboard.getContext());
        toolbar = tools;
        keyboard.addView(toolbar, new LinearLayout.LayoutParams(-1, -2));
        tools.setGravity(Gravity.CENTER_VERTICAL);
        tools.setBaselineAligned(false);
        tools.setMotionEventSplittingEnabled(true);
        int height = toolbarHeight();
        int gutter = dp(44);
        clipboardButton = new ImageButton(tools.getContext());
        clipboardButton.setImageResource(R.drawable.ic_gag_clipboard);
        clipboardButton.setImageTintList(ColorStateList.valueOf(settings.get(LABEL)));
        clipboardButton.setContentDescription(getString(R.string.gag_keyboard_clipboard));
        clipboardButton.setScaleType(android.widget.ImageView.ScaleType.CENTER);
        clipboardButton.setBackground(keyFace(MODIFIER, false));
        clipboardButton.setPadding(0, 0, 0, 0);
        clipboardButton.setOnClickListener(view -> showClipboard());
        tools.addView(clipboardButton, new LinearLayout.LayoutParams(gutter, height));

        LinearLayout strip = new LinearLayout(tools.getContext());
        strip.setBaselineAligned(false);
        tools.addView(strip, new LinearLayout.LayoutParams(0, height, 1));
        strip.setVisibility(settings.get(SUGGESTIONS) ? View.VISIBLE : View.INVISIBLE);
        suggestionSlots = new ArrayList<>(3);
        for (int index = 0; index < 3; index++) {
            TextView choice = suggestionLabel(tools.getContext());
            choice.setOnTouchListener(new View.OnTouchListener() {
                private long pressedGeneration;

                @Override public boolean onTouch(View view, MotionEvent event) {
                    if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                        pressedGeneration = suggestionGeneration;
                        if (settings.get(HAPTICS)) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    }
                    if (event.getActionMasked() == MotionEvent.ACTION_UP && pressedGeneration != suggestionGeneration) {
                        view.setPressed(false);
                        return true;
                    }
                    return false;
                }
            });
            suggestionSlots.add(choice);
            strip.addView(choice, new LinearLayout.LayoutParams(0, -1, 1));
        }

        clipboardBubble = new FrameLayout(tools.getContext());
        clipboardBubble.setTag("gag_clipboard_suggestion");
        clipboardBubble.setBackground(keyFace(MODIFIER, false));
        clipboardBubble.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        clipboardBubble.setSaveFromParentEnabled(false);
        clipboardBubble.setOnTouchListener(new GagKeyPress(main, null));
        clipboardBubble.setHapticFeedbackEnabled(settings.get(HAPTICS));
        clipboardBubble.setOnClickListener(view -> acceptClipboardBubble());
        tools.addView(clipboardBubble, new LinearLayout.LayoutParams(gutter, height));
        clipboardBubbleText = suggestionLabel(tools.getContext());
        clipboardBubbleText.setBackground(null);
        clipboardBubbleText.setTextSize(appearance.labelSize(13));
        clipboardBubbleText.setPadding(dp(4), 0, dp(4), 0);
        clipboardBubbleText.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        clipboardBubble.addView(clipboardBubbleText, new FrameLayout.LayoutParams(-1, -1));
        clipboardBubbleImage = new ImageView(tools.getContext());
        clipboardBubbleImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        clipboardBubbleImage.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        clipboardBubble.addView(clipboardBubbleImage,
                new FrameLayout.LayoutParams(dp(24), dp(20), Gravity.CENTER));
        renderClipboardBubble();
    }

    private void updateNumberRow(boolean visible) {
        if (visible && extraNumbers == null) {
            extraNumbers = new LinearLayout(keyboard.getContext());
            extraNumbers.setBaselineAligned(false);
            extraNumbers.setMotionEventSplittingEnabled(true);
            for (int position = 1; position <= 10; position++) {
                String digit = Integer.toString(position % 10);
                Button key = makeKey(extraNumbers.getContext(), digit, LETTER,
                        compact() ? 14 : 18, () -> type(digit));
                extraNumbers.addView(key, new LinearLayout.LayoutParams(0, -1, 1));
            }
            keyboard.addView(extraNumbers, keyboard.indexOfChild(toolbar) + 1,
                    new LinearLayout.LayoutParams(-1, toolbarHeight()));
        }
        if (extraNumbers != null) extraNumbers.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    private TextView suggestionLabel(Context context) {
        TextView label = new TextView(context);
        label.setTextColor(settings.get(LABEL));
        label.setTextSize(appearance.labelSize(16));
        label.setGravity(Gravity.CENTER);
        label.setSingleLine();
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        label.setPadding(dp(6), 0, dp(6), 0);
        label.setBackground(keyFace(MODIFIER, false));
        return label;
    }

    /** Rank zero owns the middle physical slot, including when either side is blank. */
    static void bindSuggestionSlots(List<TextView> slots, List<String> ranked,
            java.util.function.Consumer<String> accept) {
        for (int slot = 0; slot < 3; slot++) {
            TextView view = slots.get(slot);
            int rank = slot == 0 ? 1 : slot == 1 ? 0 : 2;
            String candidate = rank < ranked.size() ? ranked.get(rank) : "";
            view.setVisibility(candidate.isEmpty() ? View.INVISIBLE : View.VISIBLE);
            view.setEnabled(true);
            view.setAlpha(1f);
            view.setText(candidate);
            view.setOnClickListener(candidate.isEmpty() ? null : ignored -> accept.accept(candidate));
        }
    }

    private void startClipboard() {
        if (!settings.get(CLIPBOARD) || clipboardManager != null || !clipboardVisible || !editorAllowed) return;
        InputConnection input = getCurrentInputConnection();
        if (!clipboard.attach(input, getCurrentInputEditorInfo(), getPackageName())) return;
        startScreenshotClipboard();
        refreshClipboard();
        clipboardManager = getSystemService(ClipboardManager.class);
        if (clipboardManager != null) {
            clipboardManager.addPrimaryClipChangedListener(clipboardChanged);
            captureClipboard();
        }
    }

    private void stopClipboard() {
        clipboardVisible = false;
        stopScreenshotClipboard();
        if (clipboardManager != null) {
            clipboardManager.removePrimaryClipChangedListener(clipboardChanged);
            clipboardManager = null;
        }
        closeClipboard();
        clearClipboardSuggestion();
        cancelClipboardImage();
        clipboard.detach();
    }

    private boolean clipboardAllowed() {
        return settings.get(CLIPBOARD) && clipboardVisible && editorAllowed && clipboard.allows(getCurrentInputConnection())
                && GagEditorPolicy.allowsReplacement(getCurrentInputEditorInfo(), getPackageName());
    }

    private void startScreenshotClipboard() {
        if (!clipboardAllowed() || !GagScreenshotClipboard.updateAccess(this)) return;
        if (screenshotObserver == null) {
            var observer = new android.database.ContentObserver(main) {
                @Override public void onChange(boolean selfChange, Uri uri) {
                    if (this != screenshotObserver) return;
                    if (uri != null && changedScreenshots.size() < 24) {
                        try { changedScreenshots.add(android.content.ContentUris.parseId(uri)); }
                        catch (NumberFormatException ignored) { }
                    }
                    scheduleScreenshotScan();
                }
            };
            try {
                getContentResolver().registerContentObserver(
                        android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer);
                screenshotObserver = observer;
            } catch (SecurityException unavailable) { return; }
        }
        scheduleScreenshotScan();
    }

    private void scheduleScreenshotScan() {
        main.removeCallbacks(scanScreenshots);
        main.postDelayed(scanScreenshots, 220);
    }

    private void scanScreenshots() {
        if (!clipboardAllowed() || !GagScreenshotClipboard.updateAccess(this)) {
            stopScreenshotClipboard();
            refreshClipboard();
            return;
        }
        if (screenshotTask != null) {
            screenshotRescan = true;
            return;
        }
        android.os.CancellationSignal cancellation = new android.os.CancellationSignal();
        screenshotCancellation = cancellation;
        var prefs = GagScreenshotClipboard.preferences(this);
        long enabledSince = prefs.getLong(GagScreenshotClipboard.ENABLED_SINCE, 0);
        long clearedThrough = prefs.getLong(GagScreenshotClipboard.CLEARED_THROUGH, 0);
        long wallNow = System.currentTimeMillis();
        var previous = clipboard.screenshotRevisions(android.os.SystemClock.elapsedRealtime());
        var dismissed = GagScreenshotClipboard.dismissed(this, wallNow);
        var changed = java.util.Set.copyOf(changedScreenshots);
        changedScreenshots.clear();
        try {
            screenshotTask = clipboardImages.submit(() -> {
                GagScreenshotClipboard.Scan result = GagScreenshotClipboard.enabled(this)
                        ? GagScreenshotClipboard.scan(getContentResolver(), enabledSince,
                                clearedThrough, wallNow, previous, dismissed, changed, cancellation) : null;
                main.post(() -> applyScreenshotScan(cancellation, enabledSince, clearedThrough, result));
            });
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            screenshotCancellation = null;
            changedScreenshots.addAll(changed);
        }
    }

    private void applyScreenshotScan(android.os.CancellationSignal cancellation, long enabledSince,
            long clearedThrough, GagScreenshotClipboard.Scan result) {
        if (screenshotCancellation != cancellation) return;
        screenshotCancellation = null;
        screenshotTask = null;
        if (screenshotRescan) {
            screenshotRescan = false;
            scheduleScreenshotScan();
        }
        var prefs = GagScreenshotClipboard.preferences(this);
        if (!clipboardAllowed()) return;
        if (!GagScreenshotClipboard.updateAccess(this)) {
            stopScreenshotClipboard();
            refreshClipboard();
            return;
        }
        if (enabledSince != prefs.getLong(GagScreenshotClipboard.ENABLED_SINCE, 0)
                || clearedThrough != prefs.getLong(GagScreenshotClipboard.CLEARED_THROUGH, 0)) return;
        if (result == null) return;
        boolean removed = clipboard.retainScreenshots(result.eligible());
        long now = System.currentTimeMillis();
        long elapsed = android.os.SystemClock.elapsedRealtime();
        for (var item : result.imported()) {
            clipboard.rememberScreenshot(item, now, elapsed);
        }
        if (removed || !result.imported().isEmpty()) refreshClipboard();
    }

    private void stopScreenshotClipboard() {
        main.removeCallbacks(scanScreenshots);
        if (screenshotObserver != null) {
            getContentResolver().unregisterContentObserver(screenshotObserver);
            screenshotObserver = null;
        }
        if (screenshotCancellation != null) screenshotCancellation.cancel();
        screenshotCancellation = null;
        if (screenshotTask != null) {
            screenshotTask.cancel(true);
            screenshotTask = null;
            clipboardImages.purge();
        }
        screenshotRescan = false;
        changedScreenshots.clear();
    }

    private void cancelClipboardImage() {
        clipboardCaptureGeneration++;
        clipboardImageTimestamp = 0L;
        if (clipboardImageTask == null) return;
        clipboardImageTask.cancel(true);
        clipboardImages.purge();
        clipboardImageTask = null;
    }

    private void captureClipboard() {
        if (!clipboardAllowed()) { stopClipboard(); return; }
        if (clipboardManager != null) {
            ClipData clip = null;
            try {
                if (GagClipboard.accepts(clipboardManager.getPrimaryClipDescription())) clip = clipboardManager.getPrimaryClip();
            } catch (SecurityException ignored) {
                // The current profile or window can deny access to the system clipboard.
            }
            long copied = clip == null ? 0 : clip.getDescription().getTimestamp();
            String text = GagClipboard.plainText(clip);
            Uri image = GagClipboard.imageUri(clip);
            if (!clipboard.eligibleTimestamp(copied) || (text == null && image == null)) {
                cancelClipboardImage();
            } else if (text != null) {
                cancelClipboardImage();
                clipboard.remember(text, copied, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime());
            } else {
                captureClipboardImage(clip, image, copied);
            }
        }
        refreshClipboard();
    }

    private void captureClipboardImage(ClipData clip, Uri source, long copied) {
        long age = System.currentTimeMillis() - copied;
        if (copied == clipboardImageTimestamp || age < 0 || age >= GagClipboard.LIFETIME_MS) return;
        cancelClipboardImage();
        InputConnection input = getCurrentInputConnection();
        long generation = clipboardCaptureGeneration;
        var description = clip.getDescription();
        try {
            clipboardImageTask = clipboardImages.submit(() -> {
                GagClipboardImage image = GagClipboardImage.read(getContentResolver(), source, description);
                main.post(() -> {
                    if (generation != clipboardCaptureGeneration || !clipboardAllowed()
                            || !clipboard.allows(input) || !clipboard.eligibleTimestamp(copied)) return;
                    clipboardImageTask = null;
                    if (image == null) { clipboardImageTimestamp = 0L; return; }
                    clipboard.remember(image, copied, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime());
                    refreshClipboard();
                });
            });
            clipboardImageTimestamp = copied;
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            // The bounded image worker is still reading another clipboard item.
        }
    }

    private void showClipboard() {
        if (!clipboardAllowed() || keyboardHost == null || clipboardPanel != null || keyboard.getHeight() == 0) return;
        dismissKeyPopups();
        android.app.Dialog ime = getWindow();
        android.view.Window window = ime == null ? null : ime.getWindow();
        if (window == null) return;
        clipboardConnection = getCurrentInputConnection();
        clipboardPanel = new LinearLayout(keyboard.getContext());
        clipboardMenu = new GagKeyAlternativesPopup(clipboardPanel, () -> settings.get(ACTION));
        clipboardPanel.setOrientation(LinearLayout.VERTICAL);
        clipboardPanel.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        clipboardPanel.setBackgroundColor(0xff171717);
        clipboardPanel.setPadding(dp(8), 0, dp(8), 0);
        int height = keyboard.getHeight();
        keyboard.setVisibility(View.GONE);
        keyboardHost.addView(clipboardPanel, new LinearLayout.LayoutParams(-1, height));
        boolean requestPhotoAccess = GagScreenshotClipboard.onClipboardOpened(this);
        startScreenshotClipboard();
        captureClipboard();
        if (requestPhotoAccess) GagClipboardPermissionActivity.open(this);
    }

    private void closeClipboard() {
        if (clipboardPanel == null) return;
        clipboardMenu.dismiss();
        clipboardMenu = null;
        clipboardPanel.removeAllViews();
        keyboardHost.removeView(clipboardPanel);
        clipboardPanel = null;
        clipboardConnection = null;
        clipboardEditing = false;
        keyboard.setVisibility(View.VISIBLE);
        if (clipboardVisible) {
            refreshClipboardSuggestion();
            scheduleSuggestions();
        }
    }

    private void refreshClipboard() {
        main.removeCallbacks(expireClipboard);
        long now = android.os.SystemClock.elapsedRealtime();
        if (!GagScreenshotClipboard.enabled(this)) clipboard.retainScreenshots(java.util.Set.of());
        List<GagClipboard.Entry> entries = clipboard.entries(now);
        long nextExpiry = Long.MAX_VALUE;
        for (GagClipboard.Entry entry : entries) {
            nextExpiry = Math.min(nextExpiry, entry.expiresAt());
        }
        if (nextExpiry != Long.MAX_VALUE) main.postDelayed(expireClipboard, Math.max(1L, nextExpiry - now));
        if (!clipboardAllowed()) {
            if (clipboardManager != null || clipboardPanel != null || clipboardSuggestion != null) stopClipboard();
            return;
        }
        if (clipboardPanel == null) {
            refreshClipboardSuggestion(now);
            return;
        }
        clipboardMenu.dismiss();
        clipboardPanel.removeAllViews();
        LinearLayout header = new LinearLayout(clipboardPanel.getContext());
        header.setGravity(Gravity.CENTER_VERTICAL);
        clipboardPanel.addView(header, new LinearLayout.LayoutParams(-1, -2));
        Button back = clipboardControl(header, "‹", this::closeClipboard);
        back.setContentDescription(getString(R.string.gag_keyboard_back_to_keys));
        TextView heading = clipboardLabel(header, getString(R.string.gag_clipboard_title), 17);
        ViewCompat.setAccessibilityHeading(heading, true);
        header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        clipboardControl(header, getString(clipboardEditing ? R.string.gag_clipboard_done
                : R.string.gag_clipboard_edit), () -> {
            clipboardEditing = !clipboardEditing;
            refreshClipboard();
        });

        android.widget.ScrollView scroll = new android.widget.ScrollView(clipboardPanel.getContext());
        clipboardPanel.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout content = new LinearLayout(scroll.getContext());
        content.setOrientation(LinearLayout.VERTICAL);
        // Clipboard previews stay out of app-level autofill and saved hierarchy state.
        content.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        content.setSaveFromParentEnabled(false);
        scroll.addView(content);
        if (clipboardEditing) clipboardControl(content, getString(R.string.gag_clipboard_add_text), () -> {
            if (clipboardPanel != null && clipboardAllowed() && clipboard.allows(clipboardConnection)
                    && !GagClipboardEditActivity.open(this, clipboard, null)) clipboardChangeFailed();
        });
        if (entries.isEmpty()) {
            TextView empty = clipboardLabel(content, getString(R.string.gag_keyboard_clipboard_empty), 14);
            empty.setPadding(dp(8), dp(12), dp(8), 0);
            content.addView(empty);
            return;
        }
        var sections = entries.stream().collect(java.util.stream.Collectors.partitioningBy(GagClipboard.Entry::pinned));
        addClipboardSection(content, sections.get(true), R.string.gag_clipboard_pinned);
        addClipboardSection(content, sections.get(false), R.string.gag_clipboard_recent);
    }

    private void addClipboardSection(LinearLayout content, List<GagClipboard.Entry> entries, int title) {
        if (entries.isEmpty()) return;
        TextView heading = clipboardLabel(content, getString(title), 14);
        ViewCompat.setAccessibilityHeading(heading, true);
        content.addView(heading, new LinearLayout.LayoutParams(-1, -2));
        if (clipboardEditing && title == R.string.gag_clipboard_recent)
            clipboardControl(content, getString(R.string.gag_keyboard_clipboard_clear), this::clearClipboardHistory);
        InputConnection input = clipboardConnection;
        LinearLayout panel = clipboardPanel;
        for (int start = 0; start < entries.size(); start += 2) {
            LinearLayout row = new LinearLayout(content.getContext());
            LinearLayout.LayoutParams rowSize = new LinearLayout.LayoutParams(-1, -2);
            rowSize.topMargin = dp(6);
            content.addView(row, rowSize);
            for (int column = 0; column < 2; column++) {
                LinearLayout.LayoutParams cardSize = new LinearLayout.LayoutParams(0, dp(84), 1);
                if (column == 1) cardSize.setMarginStart(dp(6));
                if (start + column == entries.size()) {
                    row.addView(new Space(row.getContext()), cardSize);
                    continue;
                }
                GagClipboard.Entry entry = entries.get(start + column);
                View card = clipboardPreview(row.getContext(), entry, clipboardTitle(entry));
                card.setTag("gag_clipboard_card");
                bindClipboardCard(card, panel, input, entry);
                row.addView(card, cardSize);
            }
        }
    }

    private void bindClipboardCard(View card, View panel, InputConnection input, GagClipboard.Entry entry) {
        if (!clipboardEditing || entry.text() != null) card.setOnClickListener(view -> {
            if (!clipboardEditing) {
                pasteClipboard(panel, input, entry);
            } else if (clipboardCardIsCurrent(panel, input, entry)
                    && !GagClipboardEditActivity.open(this, clipboard, entry)) {
                clipboardChangeFailed();
            }
        });
        String pin = getString(entry.pinned() ? R.string.gag_clipboard_unpin : R.string.gag_clipboard_pin);
        String delete = getString(R.string.delete);
        var choices = List.of(pin, delete);
        GagKeyPress press = new GagKeyPress(main, null);
        press.setAlternatives(clipboardMenu);
        card.setOnTouchListener(press);
        card.setOnLongClickListener(view -> {
            if (clipboardCardIsCurrent(panel, input, entry) && clipboardMenu.showActions(view, choices, action -> {
                if (clipboardCardIsCurrent(panel, input, entry)) {
                    changeClipboardEntry(entry, action.equals(delete));
                }
            })) view.getParent().requestDisallowInterceptTouchEvent(true);
            return true;
        });
    }

    private boolean clipboardCardIsCurrent(View panel, InputConnection input, GagClipboard.Entry entry) {
        return panel == clipboardPanel && clipboardAllowed() && clipboard.allows(input)
                && (entry.screenshot() == null || GagScreenshotClipboard.enabled(this))
                && clipboard.contains(entry, android.os.SystemClock.elapsedRealtime());
    }

    private void changeClipboardEntry(GagClipboard.Entry entry, boolean delete) {
        long elapsed = android.os.SystemClock.elapsedRealtime();
        long wall = System.currentTimeMillis();
        boolean changed = delete ? clipboard.remove(entry, wall)
                : entry.pinned() ? clipboard.unpin(entry, wall, elapsed) : clipboard.pin(entry, elapsed);
        if (!changed) {
            clipboardChangeFailed();
            return;
        }
        if (entry.screenshot() != null) {
            stopScreenshotClipboard();
            GagScreenshotClipboard.dismiss(this, entry.screenshot());
            startScreenshotClipboard();
        }
        refreshClipboard();
    }

    private void clipboardChangeFailed() {
        android.widget.Toast.makeText(this, R.string.gag_clipboard_change_failed, android.widget.Toast.LENGTH_SHORT).show();
        refreshClipboard();
    }

    private void clearClipboardHistory() {
        cancelClipboardImage();
        stopScreenshotClipboard();
        long now = System.currentTimeMillis();
        clipboard.clearThrough(now);
        GagScreenshotClipboard.clearThrough(this, now);
        startScreenshotClipboard();
        GagClipboardFileProvider.retireAll(getApplicationContext());
        clipboardEditing = false;
        refreshClipboard();
    }

    private Button clipboardControl(LinearLayout parent, String label, Runnable action) {
        Button button = makeKey(parent.getContext(), label, MODIFIER, 14, action);
        button.setPadding(dp(10), 0, dp(10), 0);
        parent.addView(button, new LinearLayout.LayoutParams(-2, dp(44)));
        return button;
    }

    private TextView clipboardLabel(View parent, CharSequence label, int size) {
        return clipboardLabel(parent.getContext(), label, size);
    }

    private static TextView clipboardLabel(Context context, CharSequence label, int size) {
        TextView view = new TextView(context);
        view.setText(label);
        view.setTextSize(size);
        view.setTextColor(LABEL.initial);
        return view;
    }

    private String clipboardTitle(GagClipboard.Entry entry) {
        if (entry.screenshot() != null) return getString(R.string.gag_clipboard_screenshot);
        return entry.image() == null ? GagClipboard.previewText(entry.text()) : getString(R.string.gag_clipboard_image);
    }

    static LinearLayout clipboardPreview(Context context, GagClipboard.Entry entry, String title) {
        float density = context.getResources().getDisplayMetrics().density;
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.TOP);
        int horizontal = Math.round(8 * density);
        int vertical = Math.round(6 * density);
        card.setPadding(horizontal, vertical, horizontal, vertical);
        GradientDrawable surface = new GradientDrawable();
        surface.setColor(0xff292929);
        surface.setCornerRadius(9 * density);
        card.setBackground(surface);
        card.setFocusable(true);
        card.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        card.setSaveFromParentEnabled(false);
        if (entry.image() != null) {
            ImageView image = new ImageView(context);
            image.setTag("gag_clipboard_thumbnail");
            image.setImageBitmap(entry.image().thumbnail());
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            card.addView(image, new LinearLayout.LayoutParams(-1, 0, 1));
        }
        TextView label = clipboardLabel(context, title, 14);
        label.setMaxLines(entry.image() != null ? 1 : 3);
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        card.addView(label, new LinearLayout.LayoutParams(-1, -2));
        return card;
    }

    private void pasteClipboard(View panel, InputConnection input, GagClipboard.Entry entry) {
        if ((panel != null && panel != clipboardPanel) || !clipboardAllowed()
                || (entry.screenshot() != null && !GagScreenshotClipboard.enabled(this))
                || !clipboard.allows(input)
                || !clipboard.contains(entry, android.os.SystemClock.elapsedRealtime())) return;
        if (entry.image() != null) {
            pasteClipboardImage(input, entry);
            return;
        }
        refreshReplacementAuthority();
        String insertion = word + entry.text();
        GagRules active = activeGagRules();
        int literalPrefix = rulePause.protectedWord() ? word.length() : 0;
        String completed = active == null ? insertion
                : GagClipboard.applyWords(insertion, literalPrefix, token -> applyGag(active, token, token));
        if (completed == null) {
            android.widget.Toast.makeText(this, R.string.gag_clipboard_paste_too_long, android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        clearDeletionHistory();
        clearPendingSpace();
        clearSuggestions();
        resetOpening(false);
        clearComposingWord();
        boolean pasted = input.commitText(completed, 1);
        if (!pasted) input.finishComposingText();
        literalWord = false;
        if (!completed.isEmpty()) {
            int last = completed.codePointBefore(completed.length());
            literalWord = GagRules.wordCharacter(last) || GagRules.apostrophe(last);
        }
        if (pasted) {
            GagSuggestionContext context = GagSuggestionContext.read(input);
            String insertedTail = completed.substring(Math.max(0, completed.length() - GagNextWords.CONTEXT_LIMIT));
            if (!insertedTail.isEmpty() && context != null && context.before().endsWith(insertedTail)) {
                clipboardPasteContext = context;
            }
            if (panel == null) scheduleSuggestions();
        }
        closeClipboard();
    }

    private void pasteClipboardImage(InputConnection input, GagClipboard.Entry entry) {
        GagClipboardImage image = entry.image();
        if (clipboardPastingImage) return;
        if (!image.supports(getCurrentInputEditorInfo())) {
            android.widget.Toast.makeText(this, R.string.gag_clipboard_image_unsupported,
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        long epoch = editorEpoch;
        Context context = getApplicationContext();
        clipboardPastingImage = true;
        try {
            clipboardImages.execute(() -> {
                java.io.File prepared = null;
                try { prepared = GagClipboardFileProvider.prepare(context, image); }
                catch (java.io.IOException | RuntimeException unavailable) { }
                java.io.File file = prepared;
                clipboardPasteDelivery.post(() -> {
                    clipboardPastingImage = false;
                    if (file == null) return;
                    long now = android.os.SystemClock.elapsedRealtime();
                    EditorInfo editor = getCurrentInputEditorInfo();
                    Uri shared = null;
                    boolean accepted = false;
                    try {
                        if (epoch != editorEpoch || !clipboardAllowed() || !clipboard.allows(input)
                                || (entry.screenshot() != null && !GagScreenshotClipboard.enabled(this))
                                || !image.supports(editor) || !clipboard.entries(now).contains(entry)) return;
                        leaveWordLiteral();
                        clearDeletionHistory();
                        clearPendingSpace();
                        clearSuggestions();
                        resetOpening(false);
                        shared = GagClipboardFileProvider.publish(context, file, entry.expiresAt() - now);
                        accepted = image.commit(input, editor, shared);
                        if (accepted) closeClipboard();
                    } catch (RuntimeException unavailable) {
                        // The receiving editor or its connection can disappear after the tap.
                    } finally {
                        if (!accepted) GagClipboardFileProvider.retire(context, file, shared);
                    }
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            clipboardPastingImage = false;
        }
    }

    private void clearClipboardSuggestion() {
        if (clipboardSuggestion == null) return;
        clipboardSuggestion = null;
        renderClipboardBubble();
    }

    private void refreshClipboardSuggestion() {
        refreshClipboardSuggestion(android.os.SystemClock.elapsedRealtime());
    }

    private void refreshClipboardSuggestion(long now) {
        if (!settings.get(CLIPBOARD_SHORTCUT) || !clipboardAllowed()
                || clipboardPanel != null || clipboardBubble == null || page == Page.EMOJI) return;
        GagClipboard.Entry latest = clipboard.latest(now);
        if (latest == clipboardSuggestion) return;
        clipboardSuggestion = latest;
        renderClipboardBubble();
    }

    private void renderClipboardBubble() {
        GagClipboard.Entry entry = clipboardSuggestion;
        boolean showText = entry != null && entry.image() == null;
        boolean showImage = entry != null && entry.image() != null;
        boolean canPaste = entry != null && (entry.image() == null || entry.image().supports(getCurrentInputEditorInfo()));
        String title = entry == null ? null : clipboardTitle(entry);
        clipboardBubble.cancelPendingInputEvents();
        clipboardBubble.setPressed(false);
        clipboardBubble.setContentDescription(title);
        boolean shortcut = settings.get(CLIPBOARD) && settings.get(CLIPBOARD_SHORTCUT);
        clipboardBubble.setVisibility(!shortcut ? View.GONE
                : editorAllowed && entry != null ? View.VISIBLE : View.INVISIBLE);
        clipboardBubble.setEnabled(canPaste);
        clipboardBubble.setClickable(canPaste);
        clipboardBubble.setFocusable(canPaste);
        clipboardBubble.setImportantForAccessibility(entry == null
                ? View.IMPORTANT_FOR_ACCESSIBILITY_NO : View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        clipboardBubbleText.setText(showText ? title : null);
        clipboardBubbleText.setVisibility(showText ? View.VISIBLE : View.GONE);
        clipboardBubbleImage.setImageBitmap(showImage ? entry.image().thumbnail() : null);
        clipboardBubbleImage.setVisibility(showImage ? View.VISIBLE : View.GONE);
    }

    private void acceptClipboardBubble() {
        if (!settings.get(CLIPBOARD_SHORTCUT) || !clipboardAllowed()) return;
        GagClipboard.Entry entry = clipboardSuggestion;
        if (entry == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (entry != clipboard.latest(now)) {
            refreshClipboardSuggestion(now);
            return;
        }
        pasteClipboard(null, getCurrentInputConnection(), entry);
    }

    private void loadLexicon() {
        int language = layoutLanguage;
        if (loadingLanguage == language) return;
        cancelLexicalTask(lexiconWorker, lexiconTask);
        lexiconTask = null;
        loadingLanguage = -1;
        long generation = ++lexiconLoadGeneration;
        if (lexiconLanguage == language) return;
        loadingLanguage = language;
        lexiconTask = runLexicalTask(lexiconWorker, () -> {
            // Android's asset merger unwraps .gz and stores the resulting TSV in the APK.
            GagLexicon loaded;
            try (java.io.InputStream source = getAssets().open(KeyboardOptions.dictionaryAsset(language))) {
                loaded = GagLexicon.read(source);
            } catch (java.io.IOException | NumberFormatException invalid) {
                // Invalid optional dictionary data must not interfere with literal typing.
                loaded = null;
            }
            GagLexicon result = loaded;
            main.post(() -> {
                if (backend == null || generation != lexiconLoadGeneration) return;
                loadingLanguage = -1;
                lexiconTask = null;
                if (result == null || language != layoutLanguage) return;
                lexicon = result;
                lexiconLanguage = language;
                if (editorAllowed && isInputViewShown()) scheduleSuggestions();
            });
        });
    }

    private static java.util.concurrent.ThreadPoolExecutor newLexicalWorker(String name) {
        return new java.util.concurrent.ThreadPoolExecutor(1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(1), task -> new Thread(task, name));
    }

    private static java.util.concurrent.FutureTask<Void> runLexicalTask(
            java.util.concurrent.ThreadPoolExecutor worker, Runnable work) {
        var task = new java.util.concurrent.FutureTask<Void>(work, null);
        worker.execute(task);
        return task;
    }

    private static void cancelLexicalTask(java.util.concurrent.ThreadPoolExecutor worker,
            java.util.concurrent.FutureTask<Void> task) {
        if (task == null) return;
        task.cancel(false);
        worker.remove(task);
    }

    private boolean canSuggest() {
        return settings.get(SUGGESTIONS) && editorAllowed && suggestionSlots != null && page == Page.LETTERS && clipboardPanel == null;
    }

    private void scheduleSuggestions() { scheduleSuggestions(-1); }

    private void scheduleSuggestions(int cursor) {
        invalidateSuggestionRequest();
        if (!canSuggest() && !canShowDeletionActions()) {
            if (suggestionSlots != null) bindSuggestionSlots(suggestionSlots, List.of(), null);
            return;
        }
        committedCursor = cursor;
        main.postDelayed(requestSuggestions, 45);
    }

    private void clearSuggestions() {
        invalidateSuggestionRequest();
        if (suggestionSlots != null) bindSuggestionSlots(suggestionSlots, List.of(), null);
    }

    private void invalidateSuggestionRequest() {
        pendingDelete = null;
        main.removeCallbacks(checkDeleteSuggestions);
        committedCursor = -1;
        suggestionGeneration++;
        main.removeCallbacks(requestSuggestions);
        cancelLexicalTask(suggestionWorker, suggestionTask);
        suggestionTask = null;
    }

    private record SuggestionRequest(InputConnection input, long generation, long epoch, int cursor,
            int selectionStart, int selectionEnd, String composing, String language, GagLexicon lexicon,
            boolean repairPhrases, GagSuggestionContext clipboardContext, GagSuggestionSpace pendingSpace) { }

    private void requestSuggestions() {
        InputConnection input = getCurrentInputConnection();
        if (input == null) { clearSuggestions(); return; }
        if (showDeletionActions(input)) return;
        if (!canSuggest()) { clearSuggestions(); return; }
        String language = KeyboardOptions.languageTag(layoutLanguage,
                getResources().getConfiguration().getLocales().get(0).getLanguage());
        GagLexicon source = lexiconLanguage == layoutLanguage ? lexicon : null;
        String composing = word.toString();
        boolean repairPhrases = (committedCursor >= 0 || !composing.isEmpty()) && phraseRepairAllowed();
        SuggestionRequest request = new SuggestionRequest(input, suggestionGeneration, editorEpoch, committedCursor,
                observedSelectionStart, observedSelectionEnd, composing, language, source, repairPhrases,
                clipboardPasteContext, suggestionSpace);
        suggestionTask = runLexicalTask(suggestionWorker, () -> findSuggestions(request));
    }

    private void findSuggestions(SuggestionRequest request) {
        // Optional editor reads may wait on the client process. A superseded request cannot
        // interrupt an in-flight Binder read, but must stop before starting another one.
        BooleanSupplier current = () -> request.generation() == suggestionGeneration;
        if (!current.getAsBoolean()) return;
        InputConnection input = request.input();
        int cursor = request.cursor();
        String token = cursor < 0 ? request.composing() : predictionPrefix(input, cursor, current);
        if (!current.getAsBoolean()) return;
        if (token == null) {
            clearPrediction(request);
            return;
        }
        if (token.isEmpty()) {
            findNextWordSuggestions(request, current);
            return;
        }

        GagLexicon source = request.lexicon();
        List<String> generic = source == null ? List.of() : source.suggestions(token);
        boolean known = source != null && source.isKnownWord(token);
        if (known) {
            List<String> withLiteral = new ArrayList<>(generic.size() + 1);
            withLiteral.add(token);
            withLiteral.addAll(generic);
            generic = withLiteral;
        }
        List<String> singleWords = personalDictionary().suggestions(token, generic, 3);
        String phrase = request.repairPhrases() && source != null ? source.phraseRepair(token, request.language()) : null;
        if (!current.getAsBoolean()) return;
        boolean verified = cursor < 0 || token.equals(predictionPrefix(input, cursor, current));
        if (!current.getAsBoolean()) return;
        main.post(() -> {
            if (!isCurrentSuggestion(request.generation(), request.epoch(), input)) return;
            if (cursor < 0 && !token.contentEquals(word)) return;
            if (!verified || !matchesPredictionSelection(request, cursor)) { clearSuggestions(); return; }
            List<String> candidates = phraseRepairAllowed() && phrase != null
                    ? GagLexicon.prioritizePhrase(token, known, singleWords, phrase) : singleWords;
            bindSuggestionSlots(suggestionSlots, candidates,
                    candidate -> acceptSuggestion(request.generation(), request.epoch(), input, cursor, token, candidate));
        });
    }

    private void findNextWordSuggestions(SuggestionRequest request, BooleanSupplier current) {
        InputConnection input = request.input();
        GagSuggestionContext context = GagSuggestionContext.read(input, current);
        if (!current.getAsBoolean()) return;
        if (context == null || (request.cursor() >= 0 && context.cursor() >= 0 && context.cursor() != request.cursor())) {
            clearPrediction(request);
            return;
        }
        String before = context.before();
        // A paste completes the text for prediction without altering the editor or literal typing.
        boolean clipboardSeparator = context.equals(request.clipboardContext()) && !before.isEmpty()
                && !Character.isWhitespace(before.codePointBefore(before.length()));
        GagSuggestionSpace space = request.pendingSpace();
        boolean virtualSeparator = clipboardSeparator
                || (space != null && space.matchesVirtualSeparator(input, current));
        if (!current.getAsBoolean()) return;
        List<String> predicted = nextWords(virtualSeparator ? before + " " : before, request.language());
        boolean verified = context.equals(GagSuggestionContext.read(input, current));
        if (!current.getAsBoolean()) return;
        main.post(() -> {
            if (!isCurrentSuggestion(request.generation(), request.epoch(), input) || word.length() != 0) return;
            if (!verified || !matchesPredictionSelection(request, context.cursor())) { clearSuggestions(); return; }
            List<String> candidates = predicted;
            if (shifted) {
                candidates = new ArrayList<>(predicted.size());
                for (String candidate : predicted) {
                    candidates.add(capsLock ? candidate.toUpperCase(Locale.ROOT)
                            : Character.toUpperCase(candidate.charAt(0)) + candidate.substring(1));
                }
            }
            bindSuggestionSlots(suggestionSlots, candidates, candidate -> acceptNextWord(request.generation(),
                    request.epoch(), input, context, candidate, clipboardSeparator));
        });
    }

    private boolean matchesPredictionSelection(SuggestionRequest request, int exactCursor) {
        if (observedSelectionStart < 0 || observedSelectionEnd < 0) return true;
        if (observedSelectionStart != observedSelectionEnd) return false;
        // Editors can report our composing or committed cursor after the surrounding-text read.
        if (observedSelectionStart == request.selectionStart() && observedSelectionEnd == request.selectionEnd()) return true;
        if (exactCursor >= 0) return observedSelectionEnd == exactCursor;
        return !request.composing().isEmpty() || request.selectionStart() < 0 || request.selectionEnd() < 0;
    }

    private void clearPrediction(SuggestionRequest request) {
        main.post(() -> {
            if (isCurrentSuggestion(request.generation(), request.epoch(), request.input())) clearSuggestions();
        });
    }

    private static String predictionPrefix(InputConnection input, int cursor, BooleanSupplier current) {
        try {
            return readCommittedPrefix(input, cursor, current);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private boolean phraseRepairAllowed() {
        // A phrase would change how a contract matches or counts the active token.
        return rulePause.bypasses(observeGagPause())
                || !mayReadRules()
                || (ruleObservation != null && ruleObservation.isCurrent(backend) && ruleObservation.rules() == null);
    }

    private List<String> nextWords(String before, String language) {
        if (!before.isEmpty()) return personalizeNextWords(before, GagNextWords.predict(before, language));
        List<String> candidates = new ArrayList<>(3);
        GagPersonalDictionary personal = personalDictionary();
        if (personal.isLearningEnabled()) candidates.addAll(personal.suggestions("", List.of(), 3));
        for (String starter : GagNextWords.starters(language)) {
            if (candidates.size() == 3) break;
            if (candidates.stream().noneMatch(starter::equalsIgnoreCase)) candidates.add(starter);
        }
        return candidates;
    }

    private List<String> personalizeNextWords(String before, List<String> base) {
        String previous = GagNextWords.completedWord(before);
        return previous == null ? base : personalDictionary().nextWords(previous, base);
    }

    private void acceptNextWord(long generation, long epoch, InputConnection input,
            GagSuggestionContext context, String candidate, boolean clipboardSeparator) {
        refreshReplacementAuthority();
        if (!isCurrentSuggestion(generation, epoch, input) || word.length() != 0) return;
        clearDeletionHistory();
        clearSuggestions();
        GagSuggestionSpace space = suggestionSpace;
        clearPendingSpace();
        if (!context.commit(input, candidate, token -> applyGag(token, token), completed -> {
            String insertion = clipboardSeparator || (space != null && space.matchesVirtualSeparator(input))
                    ? " " + completed : completed;
            if (!commitSuggestion(input, 0, insertion)) return false;
            if (completed.equals(candidate)) {
                resetSentenceOpening(false);
                rememberCompletion(input, completed, "");
            } else resetOpening(false);
            return true;
        })) return;
        literalWord = false;
        lastShiftTap = 0;
        if (shifted && !capsLock) {
            shifted = false;
            renderCase();
        }
        scheduleSuggestions();
    }

    private boolean initiallyEmptyEditor(EditorInfo editor, boolean freshInitialText) {
        // The editor already supplied its initial surrounding text on modern Android. Avoid three
        // synchronous requests to its main thread while showing the keyboard.
        if (Build.VERSION.SDK_INT < 30) return isEmptyEditor(getCurrentInputConnection());
        if (!freshInitialText || editor == null || editor.initialSelStart != 0 || editor.initialSelEnd != 0) return false;
        CharSequence after = editor.getInitialTextAfterCursor(1, 0);
        return after != null && after.length() == 0;
    }

    private static boolean isEmptyEditor(InputConnection input) {
        if (input == null) return false;
        CharSequence selection = input.getSelectedText(0);
        if (selection != null && selection.length() != 0) return false;
        CharSequence before = input.getTextBeforeCursor(1, 0);
        CharSequence after = input.getTextAfterCursor(1, 0);
        return before != null && before.length() == 0 && after != null && after.length() == 0;
    }

    private static String readCommittedPrefix(InputConnection input, int cursor) {
        return readCommittedPrefix(input, cursor, () -> true);
    }

    private static String readCommittedPrefix(InputConnection input, int cursor, BooleanSupplier current) {
        if (!current.getAsBoolean()) return "";
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            android.view.inputmethod.SurroundingText text =
                    input.getSurroundingText(GagLexicon.cursorPrefixLimit(), 2, 0);
            if (!current.getAsBoolean()) return "";
            if (text != null && text.getOffset() >= 0) {
                int selection = text.getSelectionStart();
                CharSequence buffer = text.getText();
                if (selection < 0 || selection > buffer.length() || selection != text.getSelectionEnd()
                        || (cursor >= 0 && (long) text.getOffset() + selection != cursor))
                    return "";
                return GagLexicon.cursorPrefix(buffer.subSequence(0, selection),
                        buffer.subSequence(selection, buffer.length()));
            }
        }
        CharSequence selection = input.getSelectedText(0);
        if (!current.getAsBoolean() || (selection != null && selection.length() != 0)) return "";
        CharSequence before = input.getTextBeforeCursor(GagLexicon.cursorPrefixLimit(), 0);
        if (!current.getAsBoolean()) return "";
        CharSequence after = input.getTextAfterCursor(2, 0);
        return current.getAsBoolean() ? GagLexicon.cursorPrefix(before, after) : "";
    }

    private boolean isCurrentSuggestion(long generation, long epoch, InputConnection input) {
        return generation == suggestionGeneration && epoch == editorEpoch && canSuggest()
                && input == getCurrentInputConnection();
    }

    private void acceptSuggestion(long generation, long epoch, InputConnection input, int cursor,
            String token, String candidate) {
        refreshReplacementAuthority();
        if (!isCurrentSuggestion(generation, epoch, input)) return;
        boolean phrase = candidate.indexOf(' ') >= 0;
        if (phrase && !phraseRepairAllowed()) return;
        clearDeletionHistory();
        clearPendingSpace();
        if (cursor < 0) {
            if (!token.contentEquals(word) || (phrase && !token.equals(readCommittedPrefix(input, cursor)))) return;
            if (!completeWord(input, "", candidate)) return;
        } else {
            clearSuggestions();
            if (cursor < token.length() || !token.equals(readCommittedPrefix(input, cursor))) return;
            input.beginBatchEdit();
            try {
                if (!input.setComposingRegion(cursor - token.length(), cursor)) return;
                String completed = applyGag(token, candidate);
                if (!commitSuggestion(input, token.length(), completed)) {
                    input.finishComposingText();
                    return;
                }
                if (completed.equals(candidate)) rememberCompletion(input, candidate, "");
            } finally {
                input.endBatchEdit();
            }
        }
        literalWord = false;
        scheduleSuggestions();
    }

    private ImageButton iconKey(LinearLayout row, float weight, KeyboardOptions.Shade surface, int icon, int label,
            Runnable action, boolean repeat) {
        ImageButton button = new ImageButton(row.getContext());
        button.setImageResource(icon);
        button.setImageTintList(ColorStateList.valueOf(settings.get(LABEL)));
        button.setContentDescription(getString(label));
        button.setBackground(keyFace(surface, surface == ACTION));
        button.setPadding(0, 0, 0, 0);
        button.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
        button.setStateListAnimator(null);
        button.setHapticFeedbackEnabled(settings.get(HAPTICS));
        button.setOnClickListener(view -> action.run());
        GagKeyPress press = new GagKeyPress(main, repeat ? action : null);
        if (repeat) repeatingDelete = press;
        button.setOnTouchListener(press);
        addKeySlot(row, button, weight);
        return button;
    }

    private void letter(LinearLayout row, String label, String alternate) {
        FrameLayout cap = new FrameLayout(row.getContext());
        addKeySlot(row, cap, 1);
        Button button = makeKey(row.getContext(), label, LETTER, 26, () ->
                type(shifted ? label.toUpperCase(Locale.ROOT) : label));
        bindCharacterPress(button, GagKeyAlternatives.forLetter(label, alternate, false).isEmpty()
                ? null : () -> GagKeyAlternatives.forLetter(label, alternate, shifted));
        cap.addView(button, new FrameLayout.LayoutParams(-1, -1));
        TextView hint = new TextView(row.getContext());
        hint.setText(alternate);
        hint.setTextColor(settings.get(HINT));
        hint.setTextSize(appearance.labelSize(10));
        hint.setIncludeFontPadding(false);
        hint.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout.LayoutParams hintSize = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        hintSize.setMargins(0, dp(compact() ? 4 : 7), dp(5), 0);
        if (settings.get(SYMBOL_HINTS) && !alternate.isEmpty()) cap.addView(hint, hintSize);
        letters.add(new LetterKey(button, label, alternate));
    }

    private void emojiCommaKey(LinearLayout row) {
        FrameLayout cap = new FrameLayout(row.getContext());
        addKeySlot(row, cap, 1f);

        Button comma = makeSymbolKey(row.getContext(), ",", MODIFIER, 24);
        if (settings.get(SYMBOL_HINTS)) comma.setPadding(0, dp(compact() ? 7 : 12), 0, 0);
        GagEmojiPicker.bindComma(comma, () -> openEmojiPicker(comma));
        cap.addView(comma, new FrameLayout.LayoutParams(-1, -1));

        ImageView hint = new ImageView(row.getContext());
        hint.setImageResource(R.drawable.ic_gag_emoji_hint);
        hint.setImageTintList(ColorStateList.valueOf(settings.get(HINT)));
        hint.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        int size = dp(compact() ? 12 : 15);
        FrameLayout.LayoutParams position = new FrameLayout.LayoutParams(
                size, size, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        position.topMargin = dp(compact() ? 4 : 10);
        if (settings.get(SYMBOL_HINTS)) cap.addView(hint, position);
    }

    private void symbolKey(LinearLayout row, String label, KeyboardOptions.Shade surface, int textSize) {
        addKeySlot(row, makeSymbolKey(row.getContext(), label, surface, textSize), 1f);
    }

    private Button makeSymbolKey(Context context, String label, KeyboardOptions.Shade surface, int textSize) {
        Button button = makeKey(context, label, surface, textSize, () -> type(label));
        List<String> choices = GagKeyAlternatives.forSymbol(label);
        bindCharacterPress(button, choices.isEmpty() ? null : () -> choices);
        return button;
    }

    private void bindCharacterPress(Button button, java.util.function.Supplier<List<String>> choices) {
        GagKeyPress press = new GagKeyPress(main, null, keyPreviewAllowed && settings.get(KEY_PREVIEW) ? keyPreview : null);
        press.setAlternatives(keyAlternatives);
        button.setOnTouchListener(press);
        if (choices == null) return;
        button.setOnLongClickListener(view -> {
            keyPreview.dismiss();
            keyAlternatives.show(view, choices.get(), this::type);
            return true;
        });
    }

    private void dismissKeyPopups() {
        if (keyPreview != null) keyPreview.dismiss();
        if (keyAlternatives != null) keyAlternatives.dismiss();
    }

    private void renderCase() {
        renderedShifted = shifted;
        renderedCapsLock = capsLock;
        for (LetterKey letter : letters) {
            String label = shifted ? letter.letter().toUpperCase(Locale.ROOT) : letter.letter();
            letter.button().setText(label);
            letter.button().setContentDescription(!letter.alternate().isEmpty()
                    ? getString(R.string.gag_keyboard_symbol_hint, label, letter.alternate()) : label);
        }
        if (shiftKey != null) {
            shiftKey.setImageResource(capsLock ? R.drawable.ic_gag_caps_lock
                    : shifted ? R.drawable.ic_gag_shift_active : R.drawable.ic_gag_shift);
            shiftKey.setContentDescription(getString(capsLock ? R.string.gag_keyboard_caps_lock
                    : R.string.gag_keyboard_shift));
        }
    }

    private void chooseKeyboard(View anchor) {
        if (keyboardPicker != null || anchor.getWindowToken() == null) return;
        dismissKeyPopups();
        InputMethodManager manager = getSystemService(InputMethodManager.class);
        if (manager == null) return;

        ComponentName ownService = new ComponentName(this, GagKeyboardService.class);
        InputMethodSubtype currentSubtype = manager.getCurrentInputMethodSubtype();
        List<KeyboardChoice> choices = new ArrayList<>();
        int checked = -1;
        for (InputMethodInfo method : manager.getEnabledInputMethodList()) {
            boolean ownKeyboard = ownService.equals(method.getComponent());
            CharSequence name = method.loadLabel(getPackageManager());
            if (TextUtils.isEmpty(name)) name = method.getPackageName();
            List<InputMethodSubtype> subtypes = manager.getEnabledInputMethodSubtypeList(method, true);
            if (subtypes.isEmpty()) {
                if (ownKeyboard) checked = choices.size();
                choices.add(new KeyboardChoice(method, null, name));
                continue;
            }
            if (Build.VERSION.SDK_INT < 28 && subtypes.size() > 1) {
                showSystemKeyboardPicker(manager);
                return;
            }
            for (InputMethodSubtype subtype : subtypes) {
                if (ownKeyboard && (subtype.equals(currentSubtype) || subtypes.size() == 1)) {
                    checked = choices.size();
                }
                CharSequence language = subtype.getDisplayName(this, method.getPackageName(),
                        method.getServiceInfo().applicationInfo);
                CharSequence label = ownKeyboard || TextUtils.isEmpty(language) || TextUtils.equals(language, name)
                        ? name : TextUtils.concat(language, "\n", name);
                choices.add(new KeyboardChoice(method, subtype, label));
            }
        }
        if (checked == -1) {
            showSystemKeyboardPicker(manager);
            return;
        }

        int currentChoice = checked;
        CharSequence[] labels = choices.stream().map(KeyboardChoice::label).toArray(CharSequence[]::new);
        AlertDialog picker = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.gag_keyboard_change)
                .setSingleChoiceItems(labels, currentChoice, (dialog, position) -> {
                    dialog.dismiss();
                    if (position != currentChoice) switchKeyboard(manager, choices.get(position));
                })
                .create();
        picker.setCanceledOnTouchOutside(true);
        picker.setOnDismissListener(dialog -> {
            if (keyboardPicker == picker) keyboardPicker = null;
        });
        Window window = picker.getWindow();
        if (window == null) {
            showSystemKeyboardPicker(manager);
            return;
        }
        WindowManager.LayoutParams attributes = window.getAttributes();
        attributes.token = anchor.getWindowToken();
        attributes.type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG;
        attributes.gravity = Gravity.CENTER;
        window.setAttributes(attributes);
        window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        keyboardPicker = picker;
        try {
            picker.show();
        } catch (WindowManager.BadTokenException detached) {
            keyboardPicker = null;
            if (isInputViewShown()) showSystemKeyboardPicker(manager);
        }
    }

    private void dismissKeyboardPicker() {
        if (keyboardPicker == null) return;
        keyboardPicker.dismiss();
        keyboardPicker = null;
    }

    private void switchKeyboard(InputMethodManager manager, KeyboardChoice choice) {
        prepareKeyboardSwitch();
        try {
            if (Build.VERSION.SDK_INT >= 28 && choice.subtype() != null) {
                switchInputMethod(choice.method().getId(), choice.subtype());
            } else {
                switchInputMethod(choice.method().getId());
            }
        } catch (IllegalArgumentException | SecurityException unavailable) {
            manager.showInputMethodPicker();
        }
    }

    private void showSystemKeyboardPicker(InputMethodManager manager) {
        prepareKeyboardSwitch();
        manager.showInputMethodPicker();
    }

    private void prepareKeyboardSwitch() {
        clearPendingSpace();
        if (word.length() != 0) literalWord = true;
        leaveWordLiteral();
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(keyboard.getContext());
        row.setBaselineAligned(false);
        row.setMotionEventSplittingEnabled(true);
        keyRows.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    private void spacer(LinearLayout row, float weight) {
        row.addView(new Space(row.getContext()), new LinearLayout.LayoutParams(0, 0, weight));
    }

    private Button key(LinearLayout row, String label, float weight, KeyboardOptions.Shade surface, int textSize, Runnable action) {
        Button button = makeKey(row.getContext(), label, surface, textSize, action);
        addKeySlot(row, button, weight);
        return button;
    }

    private Button makeKey(Context context, String label, KeyboardOptions.Shade surface, int textSize, Runnable action) {
        Button button = new androidx.appcompat.widget.AppCompatButton(context) {
            @Override public boolean performHapticFeedback(int feedbackConstant) {
                return feedbackConstant != HapticFeedbackConstants.LONG_PRESS
                        && super.performHapticFeedback(feedbackConstant);
            }
        };
        button.setText(label);
        button.setAllCaps(false);
        button.setGravity(Gravity.CENTER);
        button.setSingleLine(true);
        button.setTextColor(settings.get(LABEL));
        button.setTextSize(appearance.labelSize(textSize));
        button.setTypeface(android.graphics.Typeface.DEFAULT);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setIncludeFontPadding(false);
        button.setStateListAnimator(null);
        button.setBackgroundTintList(null);
        button.setBackground(keyFace(surface, surface == ACTION));
        button.setPadding(0, 0, 0, 0);
        button.setOnClickListener(view -> action.run());
        button.setHapticFeedbackEnabled(settings.get(HAPTICS));
        button.setOnTouchListener(new GagKeyPress(main, null));
        return button;
    }

    private InsetDrawable keyFace(KeyboardOptions.Shade surface, boolean action) {
        return appearance.key(settings.get(surface), action);
    }

    private void addKeySlot(LinearLayout row, View key, float weight) {
        row.addView(key, new LinearLayout.LayoutParams(0, appearance.keyHeight(), weight));
    }

    private int toolbarHeight() { return Math.round(appearance.keyHeight() * (compact() ? .64f : .67f)); }

    private boolean compact() {
        return getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

}
