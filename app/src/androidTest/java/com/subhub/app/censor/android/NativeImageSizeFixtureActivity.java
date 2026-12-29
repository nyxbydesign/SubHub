package com.subhub.app.censor.android;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewTreeObserver;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Locale;

/** Separate authored test-client window. Resource IDs describe synthetic media, never real client coverage. */
@androidx.test.filters.SdkSuppress(minSdkVersion = 34)
public final class NativeImageSizeFixtureActivity extends Activity {
    public static final String FRAME = "nativeImageSizeFrame";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable expiry = this::finish;
    private FrameLayout root;
    private TextView caption;
    private ImageView avatar;
    private String sourcePattern;
    private android.graphics.drawable.Drawable textDecoration;
    private String textDecorationKind;
    private ImageView image;
    private Bitmap pixels, positive;
    private WebView web;
    private long serial;
    private android.net.Uri positiveUri;
    private int currentCommand = -1, rootRevision;
    private String currentMode;
    private final String fixtureInstance = java.util.UUID.randomUUID().toString();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setWindowAnimations(0); overridePendingTransition(0, 0);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        handler.postDelayed(expiry, 180000);
        apply(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) { super.onNewIntent(intent); apply(intent); }

    private void apply(Intent intent) {
        if (intent.getBooleanExtra("finish", false)) { finish(); return; }
        if (intent.getBooleanExtra("confirmFrameOnly", false) || intent.getBooleanExtra("updateSourcePattern", false)) {
            ResultReceiver receiver = intent.getParcelableExtra("receiver");
            String nonce = intent.getStringExtra("confirmationNonce");
            if (root == null || receiver == null || currentCommand < 0
                    || intent.getIntExtra("command", -1) != currentCommand
                    || !java.util.Objects.equals(currentMode, intent.getStringExtra("mode"))
                    || intent.getIntExtra("rootRevision", -1) != rootRevision
                    || !fixtureInstance.equals(intent.getStringExtra("fixtureInstance"))
                    || nonce == null || !nonce.matches("[a-f0-9]{32}"))
                throw new IllegalArgumentException("Existing unchanged fixture frame required");
            if (intent.getBooleanExtra("updateSourcePattern", false)) {
                if (!"pixelate-text".equals(currentMode) || !"A".equals(sourcePattern)
                        || !"B".equals(intent.getStringExtra("sourcePattern")))
                    throw new IllegalArgumentException("One actual A to B source update required");
                applySourcePattern("B");
            }
            confirmFrame(receiver, nonce);
            return;
        }
        String mode = intent.getStringExtra("mode");
        if (mode == null) throw new IllegalArgumentException("Explicit fixture mode required");
        int command = intent.getIntExtra("command", -1);
        ResultReceiver receiver = intent.getParcelableExtra("receiver");
        if (command < 0 || receiver == null) throw new IllegalArgumentException("Bounded observer required");
        currentCommand = command; currentMode = mode; rootRevision++;
        textDecoration = null; textDecorationKind = null;
        if (web != null) { web.destroy(); web = null; }
        root = identified(new FrameLayout(this), "chat_root"); root.setBackgroundColor(Color.WHITE);
        // In edge-to-edge windows Android can mark the entire first row invisible to
        // Accessibility even when the status bar is transparent and the pixels are readable.
        root.setFitsSystemWindows(true);
        FrameLayout textRow = identified(new FrameLayout(this), "text_row");
        root.addView(textRow, position(-1, dp(180), 0, 0));
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        caption = identified(new TextView(this), "text_body");
        caption.setText(intent.getBooleanExtra("textPositive", false)
                ? "send nudes\nSynthetic chat  \u25cb  \u2605" : "Synthetic chat  \u25cb  \u2605\nordinary text and glyphs");
        caption.setTextColor(Color.BLACK); caption.setTextSize(16);
        textRow.addView(caption, position(dp(270), dp(60), dp(64), dp(8)));
        image = null;
        if (pixels == null) {
            pixels = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(pixels); canvas.drawColor(Color.WHITE);
            Paint paint = new Paint(); paint.setColor(0xff3067a1);
            canvas.drawRect(26, 26, 38, 38, paint);
        }
        avatar = identified(new ImageView(this), "avatar");
        avatar.setImageBitmap(pixels); avatar.setScaleType(ImageView.ScaleType.CENTER); avatar.setContentDescription("Synthetic avatar");
        textRow.addView(avatar, position(dp(40), dp(40), dp(12), dp(8)));
        TextView emoji = identified(new TextView(this), "emoji");
        emoji.setText("\u25cb"); emoji.setTextSize(36); emoji.setTextColor(Color.BLACK);
        textRow.addView(emoji, position(dp(100), dp(100), dp(64), dp(76)));
        TextView reply = identified(new TextView(this), "reply");
        reply.setText("Reply preview: synthetic text"); reply.setTextColor(Color.DKGRAY);
        textRow.addView(reply, position(dp(240), dp(36), dp(174), dp(116)));
        FrameLayout mediaRow = null;
        if (java.util.Arrays.asList("small", "button", "large", "padded", "clipped", "positive").contains(mode)) {
            mediaRow = identified(new FrameLayout(this), "media_row");
            root.addView(mediaRow, position(dp(300), dp(300), dp(16), dp(190)));
        }
        switch (mode) {
            case "text": break;
            case "pixelate-text":
                caption.setText("send nudes"); caption.setTextSize(24); applySourcePattern("A");
                break;
            case "ocr-text":
                caption.setText("send nudes"); caption.setTextSize(24);
                suppressNativeText(root);
                break;
            case "unknown":
                FrameLayout unknown = identified(new FrameLayout(this), "unknown_row");
                root.addView(unknown, position(dp(300), dp(300), dp(16), dp(190)));
                break;
            case "unknown-subtree":
                View extra = new View(this); extra.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
                extra.setContentDescription("Unqualified synthetic subtree");
                textRow.addView(extra, position(dp(20), dp(20), dp(4), dp(140)));
                break;
            case "large-unknown-subtree":
                View largeUnknown = new View(this); largeUnknown.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
                largeUnknown.setContentDescription("Synthetic large unknown surface");
                root.addView(largeUnknown, position(dp(200), dp(220), dp(8), dp(200)));
                break;
            case "missing-body": caption.setId(View.NO_ID); break;
            case "opaque-text": caption.setText("Synthetic \uFFFC embedded content"); break;
            case "textured-text-background": case "compound-image-text":
                textRow.removeView(caption);
                caption.setText("Ordinary synthetic text");
                root.addView(caption, position(dp(240), dp(180), dp(16), dp(190)));
                textDecoration = new ConcealedArtwork(); textDecorationKind = mode;
                if ("textured-text-background".equals(mode)) caption.setBackground(textDecoration);
                else {
                    textDecoration.setBounds(0, 0, dp(96), dp(96));
                    caption.setCompoundDrawables(textDecoration, null, null, null);
                }
                break;
            case "background":
                // A normal native container can paint an entire photo without an image node.
                // Preserve the original background-photo composition as a separate unsupported surface.
                root.removeAllViews(); textRow.removeView(caption);
                root.addView(caption, position(-1, dp(60), dp(12), dp(8)));
                root.setId(resourceId("unknown_row"));
                root.setBackground(new android.graphics.drawable.BitmapDrawable(getResources(), loadPositive(intent)));
                image = new ImageView(this);
                image.setBackgroundColor(Color.WHITE);
                image.setContentDescription("Synthetic small image");
                image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
                image.setImageBitmap(pixels);
                image.setScaleType(ImageView.ScaleType.CENTER);
                root.addView(image, position(dp(40), dp(40), dp(16), dp(80)));
                break;
            case "small": case "button": case "large": case "padded": case "clipped": case "positive":
                image = identified("button".equals(mode) ? new ImageButton(this) : new ImageView(this), "whole_image");
                image.setBackgroundColor(Color.WHITE);
                image.setContentDescription("Synthetic image");
                image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
                Bitmap source = "positive".equals(mode) ? loadPositive(intent) : pixels;
                image.setImageBitmap(source);
                image.setScaleType("positive".equals(mode) ? ImageView.ScaleType.FIT_CENTER : ImageView.ScaleType.CENTER);
                int side = dp("small".equals(mode) || "button".equals(mode) ? 40 : 300);
                if ("padded".equals(mode)) image.setPadding(dp(110), dp(110), dp(110), dp(110));
                if ("clipped".equals(mode)) {
                    FrameLayout clip = identified(new FrameLayout(this), "clip"); clip.setClipChildren(true); clip.setClipToPadding(true);
                    clip.addView(image, new FrameLayout.LayoutParams(side, side));
                    mediaRow.addView(clip, position(side, dp(24), 0, 0));
                } else mediaRow.addView(image, position(side, side, 0, 0));
                break;
            case "canvas":
                View opaque = new View(this) {
                    final Paint paint = new Paint();
                    @Override protected void onDraw(Canvas canvas) {
                        super.onDraw(canvas); canvas.drawColor(0xffeeeeee);
                        paint.setColor(0xff3067a1); canvas.drawRect(2, 2, 18, 18, paint);
                    }
                };
                opaque.setId(resourceId("unknown_row"));
                opaque.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
                opaque.setContentDescription("Synthetic opaque canvas");
                root.addView(opaque, position(dp(300), dp(300), dp(16), dp(80)));
                break;
            case "web":
                web = identified(new WebView(this), "unknown_row");
                web.getSettings().setJavaScriptEnabled(false);
                web.loadDataWithBaseURL(null, "<html><body style='background:white'>Synthetic local canvas<canvas width='260' height='180'></canvas></body></html>",
                        "text/html", "UTF-8", null);
                root.addView(web, position(dp(300), dp(300), dp(16), dp(80)));
                break;
            default: throw new IllegalArgumentException("Unknown native fixture mode");
        }
        setContentView(root);
        View decor = getWindow().getDecorView();
        final boolean[] registered = {false};
        ViewTreeObserver.OnDrawListener listener = new ViewTreeObserver.OnDrawListener() {
            @Override public void onDraw() {
                if (registered[0] || !root.isLaidOut() || root.getWidth() <= 0) return;
                registered[0] = true;
                decor.getViewTreeObserver().registerFrameCommitCallback(() -> {
                    Bundle result = geometry(); result.putInt("command", command); result.putString("mode", mode);
                    result.putString("fixtureInstance", fixtureInstance); result.putInt("rootRevision", rootRevision);
                    result.putBoolean("confirmationOnly", false);
                    result.putLong("frameSerial", ++serial); result.putLong("committedAt", SystemClock.uptimeMillis());
                    receiver.send(0, result);
                });
                decor.post(() -> { if (decor.getViewTreeObserver().isAlive()) decor.getViewTreeObserver().removeOnDrawListener(this); });
                decor.postInvalidateOnAnimation();
            }
        };
        decor.getViewTreeObserver().addOnDrawListener(listener); decor.invalidate();
    }

    private void confirmFrame(ResultReceiver receiver, String nonce) {
        final FrameLayout sameRoot = root;
        final int sameCommand = currentCommand, sameRevision = rootRevision;
        final String sameMode = currentMode;
        final long requestedAt = SystemClock.uptimeMillis();
        View decor = getWindow().getDecorView();
        final boolean[] registered = {false};
        ViewTreeObserver.OnDrawListener listener = new ViewTreeObserver.OnDrawListener() {
            @Override public void onDraw() {
                if (registered[0] || !sameRoot.isLaidOut() || sameRoot.getWidth() <= 0) return;
                registered[0] = true;
                decor.getViewTreeObserver().registerFrameCommitCallback(() -> {
                    if (root != sameRoot || currentCommand != sameCommand || rootRevision != sameRevision
                            || !java.util.Objects.equals(currentMode, sameMode))
                        throw new IllegalStateException("Fixture changed during frame confirmation");
                    Bundle result = geometry(); result.putInt("command", sameCommand); result.putString("mode", sameMode);
                    result.putString("fixtureInstance", fixtureInstance); result.putInt("rootRevision", sameRevision);
                    result.putBoolean("confirmationOnly", true); result.putString("confirmationNonce", nonce);
                    result.putLong("confirmationRequestedMs", requestedAt);
                    result.putLong("frameSerial", ++serial); result.putLong("committedAt", SystemClock.uptimeMillis());
                    receiver.send(0, result);
                });
                decor.post(() -> { if (decor.getViewTreeObserver().isAlive()) decor.getViewTreeObserver().removeOnDrawListener(this); });
                decor.postInvalidateOnAnimation();
            }
        };
        decor.getViewTreeObserver().addOnDrawListener(listener); decor.invalidate();
    }

    private Bitmap loadPositive(Intent intent) {
        android.net.Uri uri = intent.getData();
        String expected = intent.getStringExtra("positiveSha256");
        if (uri == null || !"content".equals(uri.getScheme()) || !"com.subhub.app.updates".equals(uri.getAuthority())
                || uri.getPath() == null || !uri.getPath().matches("/censor_lab_exports/native-minimum-[a-f0-9]{32}\\.png")
                || expected == null || !expected.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Verified public fixture grant required");
        if (positive != null) {
            if (!uri.equals(positiveUri)) throw new IllegalArgumentException("Do not replace live positive fixture");
            return positive;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256"); int bytes = 0;
            try (InputStream stream = getContentResolver().openInputStream(uri)) {
                if (stream == null) throw new IllegalStateException("Missing public fixture");
                byte[] buffer = new byte[8192]; int count;
                while ((count = stream.read(buffer)) != -1) { bytes += count; if (bytes > 2097152) throw new IllegalStateException("Fixture byte limit"); digest.update(buffer, 0, count); }
            }
            StringBuilder actual = new StringBuilder();
            for (byte value : digest.digest()) actual.append(String.format(Locale.ROOT, "%02x", value & 255));
            if (!expected.contentEquals(actual)) throw new IllegalStateException("Positive fixture hash changed");
            BitmapFactory.Options dimensions = new BitmapFactory.Options(); dimensions.inJustDecodeBounds = true;
            try (InputStream stream = getContentResolver().openInputStream(uri)) { BitmapFactory.decodeStream(stream, null, dimensions); }
            if (dimensions.outWidth <= 0 || dimensions.outHeight <= 0 || dimensions.outWidth > 1024 || dimensions.outHeight > 1024)
                throw new IllegalStateException("Fixture dimensions");
            try (InputStream stream = getContentResolver().openInputStream(uri)) { positive = BitmapFactory.decodeStream(stream); }
            if (positive == null) throw new IllegalStateException("Fixture decode");
            positiveUri = uri; return positive;
        } catch (Exception failure) { throw new IllegalStateException("Public fixture load failed", failure); }
    }

    private Bundle geometry() {
        Bundle result = new Bundle(); result.putInt("densityDpi", getResources().getDisplayMetrics().densityDpi);
        if (sourcePattern != null) result.putString("sourcePattern", sourcePattern);
        if (avatar != null) {
            int[] origin = new int[2]; avatar.getLocationOnScreen(origin);
            result.putIntArray("avatarScreen", new int[]{origin[0], origin[1], origin[0] + avatar.getWidth(), origin[1] + avatar.getHeight()});
        }
        if (textDecoration != null) {
            int[] origin = new int[2]; caption.getLocationOnScreen(origin); Rect box = textDecoration.getBounds();
            result.putString("textDecorationKind", textDecorationKind);
            result.putIntArray("textDecorationViewScreen", new int[]{origin[0], origin[1], origin[0] + caption.getWidth(), origin[1] + caption.getHeight()});
            result.putIntArray("textDecorationLocal", new int[]{box.left, box.top, box.right, box.bottom});
            result.putString("textDecorationViewClass", caption.getAccessibilityClassName().toString());
        }
        View emoji = root.findViewById(resourceId("emoji"));
        if (emoji != null) { result.putInt("emojiWidth", emoji.getWidth()); result.putInt("emojiHeight", emoji.getHeight()); }
        if (image != null) {
            int[] location = new int[2]; image.getLocationOnScreen(location); Rect visible = new Rect();
            boolean shown = image.getGlobalVisibleRect(visible);
            result.putIntArray("imageFullScreen", new int[]{location[0], location[1], location[0] + image.getWidth(), location[1] + image.getHeight()});
            result.putIntArray("imageVisibleScreen", new int[]{visible.left, visible.top, visible.right, visible.bottom});
            result.putBoolean("imageShown", shown); result.putInt("imageWidth", image.getWidth()); result.putInt("imageHeight", image.getHeight());
        }
        return result;
    }

    private void applySourcePattern(String value) {
        sourcePattern = value;
        int fill = "B".equals(value) ? 0xff2040ef : 0xffef3030;
        root.setBackgroundColor(fill); caption.setBackgroundColor(Color.TRANSPARENT);
        avatar.setImageDrawable(new android.graphics.drawable.ColorDrawable(fill));
    }

    private static final class ConcealedArtwork extends android.graphics.drawable.Drawable {
        private final Paint paint = new Paint();
        @Override public void draw(Canvas canvas) {
            Rect box = getBounds();
            int[] colors = {0xffd83070, 0xff2040d0, 0xff20b080, 0xffe0b020};
            for (int y = box.top; y < box.bottom; y += 5) for (int x = box.left; x < box.right; x += 5) {
                paint.setColor(colors[(((x - box.left) / 5) + 3 * ((y - box.top) / 5)) & 3]);
                canvas.drawRect(x, y, Math.min(x + 5, box.right), Math.min(y + 5, box.bottom), paint);
            }
        }
        @Override public void setAlpha(int alpha) { }
        @Override public void setColorFilter(android.graphics.ColorFilter filter) { }
        @Override public int getOpacity() { return android.graphics.PixelFormat.OPAQUE; }
    }
    /** Leave native ID/class/geometry intact while this synthetic fixture requires screenshot OCR. */
    private void suppressNativeText(View view) {
        view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setText(null); info.setContentDescription(null); info.setHintText(null);
                info.setError(null); info.setStateDescription(null); info.setTooltipText(null);
            }
            @Override public void onPopulateAccessibilityEvent(View host,
                    android.view.accessibility.AccessibilityEvent event) {
                super.onPopulateAccessibilityEvent(host, event);
                event.getText().clear(); event.setContentDescription(null);
            }
        });
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int index = 0; index < group.getChildCount(); index++) suppressNativeText(group.getChildAt(index));
        }
    }

    private int resourceId(String name) {
        int id = getResources().getIdentifier("synthetic_" + name, "id", getPackageName());
        if (id == 0) throw new IllegalStateException("Missing actual synthetic ID " + name);
        return id;
    }
    private <T extends View> T identified(T view, String name) {
        view.setId(resourceId(name)); view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES); return view;
    }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private FrameLayout.LayoutParams position(int width, int height, int left, int top) {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(width, height); params.leftMargin = left; params.topMargin = top; return params;
    }
    @Override protected void onDestroy() {
        handler.removeCallbacks(expiry);
        if (web != null) { web.destroy(); web = null; }
        if (image != null) image.setImageDrawable(null);
        if (pixels != null) pixels.recycle(); if (positive != null) positive.recycle();
        super.onDestroy();
    }
}
