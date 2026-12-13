package com.subhub.app.atmosphere;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputContentInfo;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.SurroundingText;
import android.widget.EditText;

import androidx.test.platform.app.InstrumentationRegistry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Shell-only synthetic editor in the instrumentation APK's separate package. */
public final class GagEditorFixtureActivity extends Activity {
    static final String ACTION = "com.subhub.app.test.GAG_EDITOR_FIXTURE";
    static final String EDITOR = "Gag spacing test editor";
    static final String WATCH_SEPARATOR_BATCH = "gag_watch_separator_batch";
    static final String PASSWORD_LAYOUT = "gag_password_layout";
    static final String WEB_TEXT = "gag_web_text";
    static final String HOLD_SUGGESTION_READ = "gag_hold_suggestion_read";
    static final String DROP_COMPOSING = "gag_drop_composing";
    static final String SUGGESTION_READ_CONTROL = ACTION + ".READ.";
    static final String PASSWORD_SAMPLE_MATCHED = EDITOR + " synthetic password input matched";
    static final String BATCHED_SEPARATOR = EDITOR + " batched separator";
    static final String CLIPBOARD_TEXT = "Synthetic clipboard fixture";
    static final String LONG_CLIPBOARD_PREFIX = "Long clipboard fixture ";
    static final String LONG_CLIPBOARD_TEXT = LONG_CLIPBOARD_PREFIX + "abc 123 ".repeat(768) + "tail";
    static final String SEED_LONG_CLIPBOARD = "gag_seed_long_clipboard";
    static final String DELETION_TEXT = "keep über café tail";
    static final String GRAPHEME_DELETE = "gag_grapheme_delete";
    static final String GRAPHEME_PREFIX = "definately\u2764\ufe0f";
    static final String FAMILY_PREFIX = "definately👨‍👩‍👧‍👦";
    static final String SUPPRESS_CLIPBOARD_OVERLAY = "gag_suppress_clipboard_overlay";
    static final String CLEAR_CLIPBOARD = "gag_clear_clipboard";
    static final String RECEIVE_IMAGE = "gag_receive_clipboard_image";
    static final String RECEIVED_SYNTHETIC_IMAGE = EDITOR + " received synthetic clipboard image";
    static final int SYNTHETIC_IMAGE_COLOR = Color.rgb(218, 88, 42);
    private EditText editor;
    private boolean keyboardRequested;
    private boolean seedClipboard;
    private boolean clearClipboard;
    private HeldSuggestionRead heldRead;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (!ACTION.equals(getIntent().getAction())) {
            finish();
            return;
        }

        boolean longClipboard = getIntent().getBooleanExtra(SEED_LONG_CLIPBOARD, false);
        String readToken = getIntent().getStringExtra(HOLD_SUGGESTION_READ);
        editor = getIntent().getBooleanExtra(WATCH_SEPARATOR_BATCH, false)
                ? new EditText(this) {
                    private boolean startsAfterHello;

                    @Override public void onBeginBatchEdit() {
                        super.onBeginBatchEdit();
                        startsAfterHello = TextUtils.equals("hello", getText());
                    }

                    @Override public void onEndBatchEdit() {
                        super.onEndBatchEdit();
                        if (startsAfterHello && TextUtils.equals("hello d", getText())) {
                            setContentDescription(BATCHED_SEPARATOR);
                        }
                    }
                }
                : getIntent().getBooleanExtra(RECEIVE_IMAGE, false)
                        ? createImageEditor() : readToken != null && readToken.matches("[0-9a-f]{1,16}")
                                ? createHeldReadEditor(readToken, getIntent().getBooleanExtra(DROP_COMPOSING, false))
                                : new EditText(this);
        editor.setSingleLine(!longClipboard);
        String passwordLayout = getIntent().getStringExtra(PASSWORD_LAYOUT);
        if (passwordLayout == null) {
            int variation = getIntent().getBooleanExtra(WEB_TEXT, false)
                    ? InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT : InputType.TYPE_TEXT_VARIATION_NORMAL;
            editor.setInputType(InputType.TYPE_CLASS_TEXT | variation
                    | (longClipboard ? InputType.TYPE_TEXT_FLAG_MULTI_LINE : 0));
        } else {
            int inputType = switch (passwordLayout) {
                case "text" -> InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
                case "web" -> InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD;
                case "visible" -> InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
                case "numeric" -> InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD;
                default -> throw new IllegalArgumentException("Unknown synthetic password layout");
            };
            editor.setInputType(inputType);
            observeSyntheticPassword("numeric".equals(passwordLayout) ? "07" : "hel07");
        }
        editor.setContentDescription(EDITOR);
        boolean middle = getIntent().getBooleanExtra("gag_spacing_middle", false);
        boolean selected = getIntent().getBooleanExtra("gag_deletion_selection", false);
        String cluster = getIntent().getStringExtra(GRAPHEME_DELETE);
        String emojiPrefix = "family".equals(cluster) ? FAMILY_PREFIX : "heart".equals(cluster) ? GRAPHEME_PREFIX : null;
        seedClipboard = getIntent().getBooleanExtra("gag_seed_clipboard", false);
        clearClipboard = getIntent().getBooleanExtra(CLEAR_CLIPBOARD, false);
        editor.setText(emojiPrefix != null ? emojiPrefix + " tail" : selected ? DELETION_TEXT : middle ? " next" : "");
        if (longClipboard) {
            editor.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
                @Override public void onTextChanged(CharSequence text, int start, int before, int count) { }
                @Override public void afterTextChanged(Editable text) {
                    editor.setContentDescription(longClipboardResult(text));
                }
            });
        }
        setContentView(editor);
        editor.requestFocus();
        if (selected) editor.setSelection(5, 14);
        else if (emojiPrefix != null) editor.setSelection(emojiPrefix.length());
        else editor.setSelection(0);
    }

    static String longClipboardResult(CharSequence text) {
        return EDITOR + " length=" + text.length() + " exact=" + TextUtils.equals(LONG_CLIPBOARD_TEXT, text);
    }

    private void observeSyntheticPassword(String sample) {
        editor.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable text) {
                editor.setContentDescription(TextUtils.equals(sample, text) ? PASSWORD_SAMPLE_MATCHED : EDITOR);
            }
        });
    }

    private EditText createImageEditor() {
        return new EditText(this) {
            @Override public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
                InputConnection input = super.onCreateInputConnection(outAttrs);
                if (input == null) return null;
                outAttrs.contentMimeTypes = new String[]{"image/png"};
                return new InputConnectionWrapper(input, false) {
                    @Override public boolean commitContent(InputContentInfo content, int flags, Bundle opts) {
                        if (!content.getDescription().hasMimeType("image/png")
                                || (flags & InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION) == 0)
                            return false;
                        boolean granted = false;
                        Bitmap bitmap = null;
                        try {
                            content.requestPermission();
                            granted = true;
                            try (var bytes = getContentResolver().openInputStream(content.getContentUri())) {
                                bitmap = BitmapFactory.decodeStream(bytes);
                            }
                            if (bitmap == null || bitmap.getWidth() != 40 || bitmap.getHeight() != 30
                                    || bitmap.getPixel(0, 0) != SYNTHETIC_IMAGE_COLOR) return false;
                            post(() -> setContentDescription(RECEIVED_SYNTHETIC_IMAGE));
                            return true;
                        } catch (IOException | SecurityException unavailable) {
                            return false;
                        } finally {
                            if (bitmap != null) bitmap.recycle();
                            if (granted) content.releasePermission();
                        }
                    }
                };
            }
        };
    }

    private EditText createHeldReadEditor(String token, boolean dropComposing) {
        HeldSuggestionRead hold = new HeldSuggestionRead(token);
        heldRead = hold;
        return new EditText(this) {
            @Override public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
                InputConnection input = super.onCreateInputConnection(outAttrs);
                if (input == null) return null;
                return new InputConnectionWrapper(input, false) {
                    @Override public boolean setComposingText(CharSequence text, int newCursorPosition) {
                        if (!dropComposing) return super.setComposingText(text, newCursorPosition);
                        // Keep the text but discard its composing span before reporting selection.
                        super.beginBatchEdit();
                        try {
                            boolean accepted = super.setComposingText(text, newCursorPosition);
                            if (accepted && super.finishComposingText()) hold.compositionDrops.incrementAndGet();
                            return accepted;
                        } finally {
                            super.endBatchEdit();
                        }
                    }

                    @Override public SurroundingText getSurroundingText(int before, int after, int flags) {
                        if (before == GagNextWords.CONTEXT_LIMIT && after == 1) {
                            Editable text = getText();
                            boolean boundary = TextUtils.equals("hello ", text);
                            if (!dropComposing && boundary) hold.awaitReleaseOnce();
                            if (dropComposing && hold.armed.get() && hold.compositionDrops.get() != 0) {
                                if (boundary) hold.boundaryReads.incrementAndGet();
                                else if (text.length() >= 2) hold.awaitReleaseOnce();
                            }
                        }
                        return super.getSurroundingText(before, after, flags);
                    }
                };
            }
        };
    }

    private final class HeldSuggestionRead extends BroadcastReceiver {
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicLong enteredAt = new AtomicLong();
        private final AtomicBoolean armed = new AtomicBoolean();
        private final AtomicLong compositionDrops = new AtomicLong();
        private final AtomicLong boundaryReads = new AtomicLong();
        private final HandlerThread control = new HandlerThread("gag-fixture-read-control");

        HeldSuggestionRead(String token) {
            control.start();
            IntentFilter filter = new IntentFilter(SUGGESTION_READ_CONTROL + token);
            Handler handler = new Handler(control.getLooper());
            String permission = "android.permission.DUMP";
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(this, filter, permission, handler, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(this, filter, permission, handler);
            }
        }

        void awaitReleaseOnce() {
            if (!enteredAt.compareAndSet(0, SystemClock.uptimeMillis())) return;
            try {
                release.await(4, TimeUnit.SECONDS);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } finally {
                release.countDown();
            }
        }

        @Override public void onReceive(Context context, Intent intent) {
            if (intent.getBooleanExtra("release", false)) release.countDown();
            if (intent.getBooleanExtra("arm", false)) armed.set(true);
            long entered = enteredAt.get();
            if (intent.getBooleanExtra("report_counters", false)) {
                setResultData("drops=" + compositionDrops.get() + ";boundary=" + boundaryReads.get());
            } else if (entered > 0) setResultData(Long.toString(entered));
            setResultCode(release.getCount() == 0 ? 2 : entered > 0 ? 1 : 0);
        }

        void close() {
            release.countDown();
            unregisterReceiver(this);
            control.quitSafely();
        }
    }

    @Override protected void onDestroy() {
        if (heldRead != null) heldRead.close();
        super.onDestroy();
    }

    static Path reserveFailureCapture(String label) throws IOException {
        var context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        return Files.createTempDirectory(context.getFilesDir().toPath(), label + "-").resolve("failure.png");
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && editor != null && !keyboardRequested) {
            // Wait for window focus dispatch so the IME can serve the focused editor.
            editor.post(() -> {
                if (!keyboardRequested && editor.hasWindowFocus() && editor.hasFocus()) {
                    keyboardRequested = getSystemService(InputMethodManager.class)
                            .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT);
                }
            });
        }
        if (hasFocus && clearClipboard) {
            clearClipboard = false;
            getSystemService(ClipboardManager.class).clearPrimaryClip();
        }
        if (hasFocus && seedClipboard) {
            seedClipboard = false;
            String text = getIntent().getBooleanExtra(SEED_LONG_CLIPBOARD, false)
                    ? LONG_CLIPBOARD_TEXT : CLIPBOARD_TEXT;
            ClipData clip = ClipData.newPlainText("Fixture", text);
            if (getIntent().getBooleanExtra(SUPPRESS_CLIPBOARD_OVERLAY, false)) {
                // Android honors this for emulator clipboard synchronization.
                PersistableBundle extras = new PersistableBundle();
                extras.putBoolean("com.android.systemui.SUPPRESS_CLIPBOARD_OVERLAY", true);
                clip.getDescription().setExtras(extras);
            }
            getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        }
    }
}
