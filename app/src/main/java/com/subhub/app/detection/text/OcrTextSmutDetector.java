package com.subhub.app.detection.text;

import android.graphics.Bitmap;
import android.graphics.Rect;

import com.google.android.gms.tasks.OnCompleteListener;
import com.google.android.gms.tasks.Task;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import com.subhub.app.detection.Detection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** Ultra-only bundled Latin OCR feeding the same local text-risk classifier as Accessibility. */
public final class OcrTextSmutDetector implements AutoCloseable {
    public interface Callback {
        void onComplete(List<Detection> detections);
        void onFailure(Exception error);
        /** Input pixels are no longer in use; must be lightweight and independent of worker life. */
        default void onRecognitionFinished() { }
    }

    private final Supplier<TextRecognizer> createRecognizer;
    private TextRecognizer recognizer;
    private final TextSmutDetectionFactory factory;
    private final AtomicBoolean warmupRequested = new AtomicBoolean();
    private final OcrRecognizerLease lifetime;
    private final Map<OnCompleteListener<Text>, Bitmap> submittedPixels = new ConcurrentHashMap<>();

    public OcrTextSmutDetector(SmutTextClassifier classifier) {
        this(classifier, () -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS));
    }

    OcrTextSmutDetector(SmutTextClassifier classifier, Supplier<TextRecognizer> createRecognizer) {
        this.createRecognizer = createRecognizer;
        lifetime = new OcrRecognizerLease(() -> {
            if (recognizer != null) recognizer.close();
        });
        factory = new TextSmutDetectionFactory(classifier);
    }

    // Only admitted operations may create the client. The lease keeps it alive through delivery.
    private synchronized TextRecognizer getOrCreateRecognizer() {
        if (recognizer == null) recognizer = Objects.requireNonNull(createRecognizer.get());
        return recognizer;
    }

    /** Starts bundled model initialization without delaying the first real screenshot. */
    public void warmUp(Executor callbackExecutor) {
        if (callbackExecutor == null || !warmupRequested.compareAndSet(false, true)) return;
        OcrRecognizerLease.Operation operation = lifetime.begin();
        if (operation == null) return;
        Bitmap warmup = null;
        InputImage input;
        TextRecognizer client;
        try {
            client = getOrCreateRecognizer();
            warmup = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888);
            warmup.eraseColor(android.graphics.Color.WHITE);
            input = InputImage.fromBitmap(warmup, 0);
        } catch (RuntimeException | Error preparationFailure) {
            if (warmup != null) warmup.recycle();
            operation.close();
            throw preparationFailure;
        }
        Bitmap pixels = warmup;
        // Warm-up has no caller delivery. It releases pixels on the SDK terminal thread.
        recognize(client, pixels, input, ignored -> {
            pixels.recycle();
            operation.close();
        });
    }

    public void detect(
            Bitmap bitmap,
            TextSmutConfig config,
            int sourceWidth,
            int sourceHeight,
            Executor callbackExecutor,
            Callback callback) {
        if (bitmap == null || bitmap.isRecycled() || config == null || !config.isEnabled()) {
            callback.onComplete(Collections.emptyList());
            return;
        }
        int ocrWidth = bitmap.getWidth();
        int ocrHeight = bitmap.getHeight();
        OcrRecognizerLease.Operation operation = lifetime.begin();
        if (operation == null) {
            callback.onFailure(new IllegalStateException("OCR detector is closed"));
            return;
        }
        InputImage input;
        TextRecognizer client;
        try {
            client = getOrCreateRecognizer();
            input = InputImage.fromBitmap(bitmap, 0);
        } catch (RuntimeException preparationFailure) {
            deliver(operation, () -> callback.onFailure(preparationFailure));
            return;
        } catch (Error preparationFailure) {
            // No SDK request owns the pixels. Settle the caller before propagating the error.
            deliver(operation, () -> callback.onFailure(
                    new IllegalStateException("OCR input preparation failed", preparationFailure)));
            throw preparationFailure;
        }
        recognize(client, bitmap, input, task -> {
            callback.onRecognitionFinished();
            OcrCallbackDispatcher.dispatch(callbackExecutor,
                    () -> deliver(operation, () -> {
                        if (!task.isSuccessful()) {
                            Exception error = task.isCanceled()
                                    ? new CancellationException("OCR task cancelled") : task.getException();
                            callback.onFailure(error != null ? error
                                    : new IllegalStateException("OCR task completed without a result"));
                            return;
                        }
                        List<Detection> mapped;
                        try {
                            mapped = mapDetections(task.getResult(), config,
                                    ocrWidth, ocrHeight, sourceWidth, sourceHeight);
                        } catch (RuntimeException error) {
                            callback.onFailure(error);
                            return;
                        }
                        callback.onComplete(mapped);
                    }),
                    rejected -> deliver(operation, () -> callback.onFailure(rejected)));
        });
    }

    private void recognize(TextRecognizer client, Bitmap pixels, InputImage input,
            OnCompleteListener<Text> complete) {
        submittedPixels.put(complete, pixels);
        // A synchronous SDK throw is not a terminal result. Until there is an exact receipt,
        // the recognizer and its pixels remain owned.
        Task<Text> task = Objects.requireNonNull(client.process(input));
        AtomicBoolean terminal = new AtomicBoolean();
        OnCompleteListener<Text> once = result -> {
            if (!terminal.compareAndSet(false, true)) return;
            submittedPixels.remove(complete);
            complete.onComplete(result);
        };
        try {
            task.addOnCompleteListener(Runnable::run, once);
        } catch (RuntimeException | Error registrationFailure) {
            // Registration may have succeeded. Observe the exact task without adding a listener.
            if (!terminal.get() && task.isComplete()) once.onComplete(task);
            throw registrationFailure;
        }
    }

    private static void deliver(OcrRecognizerLease.Operation operation, Runnable callback) {
        try { callback.run(); }
        finally { operation.close(); }
    }

    private List<Detection> mapDetections(
            Text result,
            TextSmutConfig config,
            int ocrWidth,
            int ocrHeight,
            int sourceWidth,
            int sourceHeight) {
        List<Detection> ocrDetections = new ArrayList<>();
        for (Text.TextBlock block : result.getTextBlocks()) {
            List<OcrTextLayout.Line> lines = new ArrayList<>();
            for (Text.Line line : block.getLines()) {
                if (line.getBoundingBox() != null) {
                    lines.add(new OcrTextLayout.Line(line.getText(), line.getBoundingBox()));
                }
            }
            if (!lines.isEmpty()) {
                ocrDetections.addAll(OcrTextLayout.classify(
                        lines, config, factory, ocrWidth, ocrHeight));
            } else {
                Detection blockDetection = create(block.getText(), block.getBoundingBox(),
                        config, ocrWidth, ocrHeight);
                if (blockDetection != null) ocrDetections.add(blockDetection);
            }
        }
        List<Detection> fused = DetectionFusion.merge(
                Collections.emptyList(), ocrDetections);
        return TextDetectionCoordinateMapper.screenToCapture(
                fused, ocrWidth, ocrHeight, sourceWidth, sourceHeight);
    }

    private Detection create(
            String text,
            Rect bounds,
            TextSmutConfig config,
            int width,
            int height) {
        if (bounds == null) return null;
        SmutTextClassifier.Match match = factory.classify(text, config, true);
        return factory.create(text, bounds, match, width, height, "TEXT_SMUT_OCR_");
    }

    /** Includes SDK completion, result delivery after input release, and recognizer.close return. */
    public boolean managedResourcesDrained() { return lifetime.managedResourcesDrained(); }

    @Override public void close() {
        lifetime.close();
    }
}
