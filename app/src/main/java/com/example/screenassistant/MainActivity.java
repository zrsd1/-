package com.example.screenassistant;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.mlkit.genai.common.DownloadCallback;
import com.google.mlkit.genai.common.FeatureStatus;
import com.google.mlkit.genai.common.GenAiException;
import com.google.mlkit.genai.prompt.Content;
import com.google.mlkit.genai.prompt.GenerateContentRequest;
import com.google.mlkit.genai.prompt.GenerateContentResponse;
import com.google.mlkit.genai.prompt.Generation;
import com.google.mlkit.genai.prompt.ImagePart;
import com.google.mlkit.genai.prompt.TextPart;
import com.google.mlkit.genai.prompt.java.GenerativeModelFutures;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQUEST_PROJECTION = 1001;
    private static final int REQUEST_AUDIO = 1002;
    private static final int REQUEST_OVERLAY = 1003;
    private static final long LIVE_INTERVAL_MS = 5000L;
    private static final int LIVE_SIGNATURE_WIDTH = 32;
    private static final int LIVE_SIGNATURE_HEIGHT = 18;
    private static final String DEFAULT_LIVE_QUESTION =
            "Кратко опиши, что происходит на экране. Если ничего важного не происходит, ответь «Без изменений».";
    private static final String UTTERANCE_ID = "screen_assistant_answer";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private EditText questionInput;
    private TextView answerView;
    private MediaProjectionManager projectionManager;
    private MediaProjection mediaProjection;
    private ScreenCaptureService captureService;
    private boolean captureServiceBound;
    private boolean captureStartInProgress;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private OnFrameReady frameCallback;
    private boolean liveRequested;
    private boolean liveEnabled;
    private Bitmap liveReferenceFrame;
    private boolean inferenceInProgress;
    private boolean modelAvailable;
    private boolean modelDownloading;
    private boolean voiceAnswer;
    private GenerativeModelFutures model;
    private SpeechRecognizer speechRecognizer;
    private TextToSpeech textToSpeech;
    private boolean ttsReady;
    private String pendingSpeech;
    private WindowManager windowManager;
    private TextView overlayView;
    private WindowManager.LayoutParams overlayParams;
    private boolean overlayAdded;
    private String pendingQuestion;
    private boolean pendingLive;
    private boolean projectionDialogOpen;
    private boolean overlayDialogOpen;
    private boolean overlayPromptShown;

    private final ServiceConnection captureConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            captureService = ((ScreenCaptureService.LocalBinder) binder).getService();
            captureService.setProjectionCallback(new ScreenCaptureService.ProjectionCallback() {
                @Override
                public void onProjectionReady(MediaProjection projection) {
                    if (isFinishing() || isDestroyed()
                            || (pendingQuestion == null && !pendingLive)) {
                        stopCaptureService();
                        return;
                    }
                    mediaProjection = projection;
                    captureStartInProgress = false;
                    onCaptureReady();
                }

                @Override
                public void onProjectionError(String error) {
                    captureStartInProgress = false;
                    clearPendingAction();
                    stopCaptureService();
                    showStatus(error);
                }
            });
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            boolean wasActive = captureStartInProgress || liveEnabled || liveRequested
                    || pendingLive || pendingQuestion != null;
            captureService = null;
            mediaProjection = null;
            captureStartInProgress = false;
            releaseFrameCapture();
            if (wasActive) {
                clearPendingAction();
                stopCaptureService();
                showStatus("Захват экрана отключился");
            }
        }
    };

    private final Runnable liveRefresh = new Runnable() {
        @Override
        public void run() {
            if (!liveEnabled || isFinishing() || isDestroyed()) {
                return;
            }
            if (!inferenceInProgress && modelAvailable && mediaProjection != null) {
                String question = questionInput.getText().toString().trim();
                if (question.isEmpty()) {
                    question = DEFAULT_LIVE_QUESTION;
                }
                final String liveQuestion = question;
                captureFrame(bitmap -> {
                    if (!liveEnabled) {
                        recycleFrame(bitmap);
                        return;
                    }
                    if (bitmap != null && !isLiveFrameChanged(bitmap)) {
                        recycleFrame(bitmap);
                        return;
                    }
                    askQuestion(bitmap, liveQuestion);
                });
            }
            handler.postDelayed(this, LIVE_INTERVAL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        projectionManager = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        createInterface();
        textToSpeech = new TextToSpeech(this, status -> {
            ttsReady = status == TextToSpeech.SUCCESS;
            if (ttsReady && pendingSpeech != null) {
                String text = pendingSpeech;
                pendingSpeech = null;
                speak(text);
            }
        });
        showStatus("Проверяю on-device AI...");
        try {
            model = GenerativeModelFutures.from(Generation.INSTANCE.getClient());
            checkModelStatus();
        } catch (Exception e) {
            showStatus("On-device AI недоступен: " + errorMessage(e));
        }
    }

    private void createInterface() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int padding = dp(16);
        layout.setPadding(padding, padding, padding, padding);

        questionInput = new EditText(this);
        questionInput.setHint("Вопрос текстом");
        layout.addView(questionInput, matchWrap());

        Button analyze = new Button(this);
        analyze.setText("Анализ");
        analyze.setOnClickListener(v -> {
            voiceAnswer = false;
            requestQuestion();
        });
        layout.addView(analyze, matchWrap());

        Button live = new Button(this);
        live.setText("Live");
        live.setOnClickListener(v -> toggleLive());
        layout.addView(live, matchWrap());

        Button voice = new Button(this);
        voice.setText("Спросить голосом");
        voice.setOnClickListener(v -> startVoiceQuestion());
        layout.addView(voice, matchWrap());

        answerView = new TextView(this);
        answerView.setText("Ответ появится здесь");
        answerView.setTextSize(18);
        layout.addView(answerView, matchWrap());

        setContentView(layout);
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }

    private void checkModelStatus() {
        if (model == null) {
            return;
        }
        try {
            ListenableFuture<Integer> status = model.checkStatus();
            status.addListener(() -> {
                try {
                    int value = status.get();
                    if (value == FeatureStatus.AVAILABLE) {
                        modelAvailable = true;
                        modelDownloading = false;
                        showStatus("On-device AI готов");
                    } else if (value == FeatureStatus.DOWNLOADABLE) {
                        downloadModel();
                    } else if (value == FeatureStatus.DOWNLOADING) {
                        modelDownloading = true;
                        showStatus("Загружается on-device AI...");
                    } else {
                        modelAvailable = false;
                        modelDownloading = false;
                        showStatus("On-device AI недоступен на этом устройстве");
                    }
                } catch (Exception e) {
                    showStatus("Не удалось проверить AI: " + errorMessage(e));
                }
            }, handler::post);
        } catch (Exception e) {
            showStatus("Не удалось проверить AI: " + errorMessage(e));
        }
    }

    private void downloadModel() {
        if (model == null || modelDownloading) {
            return;
        }
        modelDownloading = true;
        showStatus("Загружается on-device AI...");
        try {
            model.download(new DownloadCallback() {
                @Override
                public void onDownloadStarted(long totalBytes) {
                    showStatus("Загружается on-device AI...");
                }

                @Override
                public void onDownloadCompleted() {
                    modelAvailable = true;
                    modelDownloading = false;
                    showStatus("On-device AI готов");
                }

                @Override
                public void onDownloadFailed(GenAiException e) {
                    modelAvailable = false;
                    modelDownloading = false;
                    showStatus("Ошибка загрузки модели: " + errorMessage(e));
                }
            });
        } catch (Exception e) {
            modelDownloading = false;
            showStatus("Ошибка загрузки модели: " + errorMessage(e));
        }
    }

    private boolean ensureModelReady() {
        if (modelAvailable) {
            return true;
        }
        if (modelDownloading) {
            showStatus("Дождитесь загрузки on-device AI");
        } else {
            showStatus("On-device AI ещё не готов");
            checkModelStatus();
        }
        return false;
    }

    private void requestQuestion() {
        String question = questionInput.getText().toString().trim();
        if (question.isEmpty()) {
            showStatus("Введите вопрос");
            return;
        }
        if (!ensureModelReady()) {
            return;
        }
        if (liveEnabled || liveRequested || pendingLive) {
            stopLive(false);
        }
        pendingQuestion = question;
        pendingLive = false;
        prepareCapture();
    }

    private void toggleLive() {
        if (liveEnabled || liveRequested || pendingLive) {
            stopLive(true);
            return;
        }
        if (!ensureModelReady()) {
            return;
        }
        pendingQuestion = null;
        pendingLive = true;
        liveRequested = true;
        prepareCapture();
    }

    private void prepareCapture() {
        if (mediaProjection != null) {
            onCaptureReady();
            return;
        }
        if (captureStartInProgress || projectionDialogOpen || overlayDialogOpen) {
            return;
        }
        if (!Settings.canDrawOverlays(this) && !overlayPromptShown) {
            overlayPromptShown = true;
            overlayDialogOpen = true;
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivityForResult(intent, REQUEST_OVERLAY);
            } catch (Exception e) {
                overlayDialogOpen = false;
                requestProjectionPermission();
            }
            return;
        }
        requestProjectionPermission();
    }

    private void requestProjectionPermission() {
        if (mediaProjection != null) {
            onCaptureReady();
            return;
        }
        if (captureStartInProgress || projectionDialogOpen) {
            return;
        }
        projectionDialogOpen = true;
        try {
            startActivityForResult(projectionManager.createScreenCaptureIntent(), REQUEST_PROJECTION);
        } catch (Exception e) {
            projectionDialogOpen = false;
            clearPendingAction();
            showStatus("Не удалось открыть запрос захвата экрана: " + errorMessage(e));
        }
    }

    private void startCaptureService(int resultCode, Intent data) {
        if (captureStartInProgress) {
            return;
        }
        captureStartInProgress = true;
        Intent startIntent = new Intent(this, ScreenCaptureService.class)
                .putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data);
        try {
            startForegroundService(startIntent);
            Intent bindIntent = new Intent(this, ScreenCaptureService.class);
            captureServiceBound = bindService(bindIntent, captureConnection, Context.BIND_AUTO_CREATE);
            if (!captureServiceBound) {
                throw new IllegalStateException("Capture service не запустился");
            }
        } catch (Exception e) {
            captureStartInProgress = false;
            clearPendingAction();
            stopCaptureService();
            showStatus("Не удалось запустить захват экрана: " + errorMessage(e));
        }
    }

    private void onCaptureReady() {
        captureStartInProgress = false;
        if (pendingLive) {
            pendingLive = false;
            startLive();
        } else if (pendingQuestion != null) {
            String question = pendingQuestion;
            pendingQuestion = null;
            requestFrameQuestion(question);
        } else {
            stopCaptureService();
        }
    }

    private void startLive() {
        if (!ensureModelReady()) {
            stopLive(false);
            return;
        }
        if (mediaProjection == null) {
            pendingLive = true;
            liveRequested = true;
            prepareCapture();
            return;
        }
        clearLiveReference();
        liveRequested = true;
        liveEnabled = true;
        showStatus("Live включён: проверка каждые 5 секунд");
        handler.removeCallbacks(liveRefresh);
        handler.post(liveRefresh);
    }

    private void stopLive(boolean notify) {
        liveRequested = false;
        liveEnabled = false;
        pendingLive = false;
        handler.removeCallbacks(liveRefresh);
        stopCaptureService();
        if (notify) {
            showStatus("Live выключен");
        }
    }

    private void requestFrameQuestion(String question) {
        if (!ensureModelReady()) {
            stopCaptureService();
            return;
        }
        if (inferenceInProgress) {
            showStatus("Дождитесь текущего ответа AI");
            stopCaptureService();
            return;
        }
        captureFrame(bitmap -> {
            if (bitmap == null) {
                showStatus("Не удалось получить кадр экрана");
            } else {
                askQuestion(bitmap, question);
            }
            if (!liveEnabled) {
                handler.post(this::stopCaptureService);
            }
        });
    }

    private void captureFrame(OnFrameReady callback) {
        if (mediaProjection == null) {
            callback.onFrame(null);
            return;
        }
        frameCallback = callback;
        if (virtualDisplay != null && imageReader != null) {
            return;
        }
        releaseFrameCapture();
        frameCallback = callback;
        try {
            int width = getResources().getDisplayMetrics().widthPixels;
            int height = getResources().getDisplayMetrics().heightPixels;
            int density = getResources().getDisplayMetrics().densityDpi;
            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
            imageReader.setOnImageAvailableListener(this::onImageAvailable, handler);
            virtualDisplay = mediaProjection.createVirtualDisplay(
                    "ScreenAssistant",
                    width,
                    height,
                    density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.getSurface(),
                    null,
                    null);
            if (virtualDisplay == null) {
                frameCallback = null;
                releaseFrameCapture();
                callback.onFrame(null);
            }
        } catch (Exception e) {
            frameCallback = null;
            releaseFrameCapture();
            callback.onFrame(null);
        }
    }

    private void onImageAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) {
                return;
            }
            OnFrameReady callback = frameCallback;
            if (callback == null) {
                return;
            }
            frameCallback = null;
            Bitmap bitmap;
            try {
                bitmap = imageToBitmap(image);
            } catch (Exception e) {
                callback.onFrame(null);
                return;
            }
            callback.onFrame(bitmap);
        } catch (Exception e) {
            OnFrameReady callback = frameCallback;
            frameCallback = null;
            if (callback != null) {
                callback.onFrame(null);
            }
        } finally {
            if (image != null) {
                image.close();
            }
        }
    }

    private Bitmap imageToBitmap(Image image) {
        Image.Plane[] planes = image.getPlanes();
        if (planes.length == 0) {
            return null;
        }
        Image.Plane plane = planes[0];
        ByteBuffer buffer = plane.getBuffer();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        if (pixelStride != 4 || rowStride < image.getWidth() * pixelStride) {
            return null;
        }
        int paddedWidth = rowStride / pixelStride;
        Bitmap padded = Bitmap.createBitmap(
                paddedWidth, image.getHeight(), Bitmap.Config.ARGB_8888);
        padded.copyPixelsFromBuffer(buffer);
        Bitmap bitmap = Bitmap.createBitmap(
                padded, 0, 0, image.getWidth(), image.getHeight());
        if (padded != bitmap) {
            padded.recycle();
        }
        return scaleForAI(bitmap);
    }

    private Bitmap scaleForAI(Bitmap source) {
        if (source == null) {
            return null;
        }
        int maxDimension = 1280;
        int width = source.getWidth();
        int height = source.getHeight();
        int largest = Math.max(width, height);
        if (largest <= maxDimension) {
            return source;
        }
        float scale = (float) maxDimension / largest;
        int scaledWidth = Math.max(1, Math.round(width * scale));
        int scaledHeight = Math.max(1, Math.round(height * scale));
        Bitmap scaled = Bitmap.createScaledBitmap(source, scaledWidth, scaledHeight, true);
        if (scaled != source) {
            source.recycle();
        }
        return scaled;
    }

    private boolean isLiveFrameChanged(Bitmap bitmap) {
        Bitmap signature = Bitmap.createBitmap(
                LIVE_SIGNATURE_WIDTH, LIVE_SIGNATURE_HEIGHT, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(signature);
        canvas.drawBitmap(
                bitmap,
                new Rect(0, 0, bitmap.getWidth(), bitmap.getHeight()),
                new Rect(0, 0, LIVE_SIGNATURE_WIDTH, LIVE_SIGNATURE_HEIGHT),
                new Paint(Paint.FILTER_BITMAP_FLAG));
        boolean changed = liveReferenceFrame == null || !liveReferenceFrame.sameAs(signature);
        if (liveReferenceFrame != null && !liveReferenceFrame.isRecycled()) {
            liveReferenceFrame.recycle();
        }
        liveReferenceFrame = signature;
        return changed;
    }

    private void recycleFrame(Bitmap bitmap) {
        if (bitmap != null && !bitmap.isRecycled()) {
            bitmap.recycle();
        }
    }

    private void clearLiveReference() {
        recycleFrame(liveReferenceFrame);
        liveReferenceFrame = null;
    }

    private void askQuestion(Bitmap bitmap, String question) {
        if (bitmap == null) {
            showStatus("Не удалось получить кадр экрана");
            return;
        }
        if (!ensureModelReady() || inferenceInProgress || model == null) {
            if (inferenceInProgress) {
                showStatus("Дождитесь текущего ответа AI");
            }
            return;
        }
        inferenceInProgress = true;
        showStatus("Анализирую...");
        try {
            Content content = new Content.Builder()
                    .addPart(new ImagePart(bitmap))
                    .addPart(new TextPart("Ответь кратко по-русски на основе скриншота. Вопрос: "
                            + question))
                    .build();
            GenerateContentRequest request = new GenerateContentRequest.Builder(content).build();
            ListenableFuture<GenerateContentResponse> future = model.generateContent(request);
            future.addListener(() -> {
                inferenceInProgress = false;
                try {
                    GenerateContentResponse response = future.get();
                    String text = response.getCandidates().isEmpty()
                            ? "Нет ответа"
                            : response.getCandidates().get(0).getText();
                    if (text == null || text.trim().isEmpty()) {
                        text = "Нет ответа";
                    }
                    showAnswer(text, true);
                } catch (Exception e) {
                    if (liveEnabled) {
                        clearLiveReference();
                    }
                    showStatus("Ошибка AI: " + errorMessage(e));
                }
            }, handler::post);
        } catch (Exception e) {
            inferenceInProgress = false;
            if (liveEnabled) {
                clearLiveReference();
            }
            showStatus("Ошибка AI: " + errorMessage(e));
        }
    }

    private void startVoiceQuestion() {
        voiceAnswer = true;
        if (liveEnabled || liveRequested || pendingLive) {
            stopLive(false);
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_AUDIO);
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showStatus("Распознавание речи недоступно на этом устройстве");
            return;
        }
        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
            speechRecognizer.setRecognitionListener(new RecognitionListener() {
                @Override
                public void onReadyForSpeech(Bundle params) {
                    showStatus("Говорите...");
                }

                @Override
                public void onBeginningOfSpeech() {
                }

                @Override
                public void onRmsChanged(float rmse) {
                }

                @Override
                public void onBufferReceived(byte[] buffer) {
                }

                @Override
                public void onEndOfSpeech() {
                }

                @Override
                public void onError(int error) {
                    showStatus("Не удалось распознать речь (код " + error + ")");
                }

                @Override
                public void onResults(Bundle results) {
                    ArrayList<String> matches = results.getStringArrayList(
                            SpeechRecognizer.RESULTS_RECOGNITION);
                    if (matches != null && !matches.isEmpty()) {
                        questionInput.setText(matches.get(0));
                        requestQuestion();
                    }
                }

                @Override
                public void onPartialResults(Bundle partialResults) {
                    ArrayList<String> matches = partialResults.getStringArrayList(
                            SpeechRecognizer.RESULTS_RECOGNITION);
                    if (matches != null && !matches.isEmpty()) {
                        questionInput.setText(matches.get(0));
                    }
                }

                @Override
                public void onEvent(int eventType, Bundle params) {
                }
            });
        }
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault());
        try {
            speechRecognizer.cancel();
            speechRecognizer.startListening(intent);
        } catch (Exception e) {
            showStatus("Не удалось запустить распознавание речи: " + errorMessage(e));
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_AUDIO) {
            return;
        }
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startVoiceQuestion();
        } else {
            showStatus("Разрешение на микрофон не получено");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_OVERLAY) {
            overlayDialogOpen = false;
            if (!Settings.canDrawOverlays(this)) {
                showStatus("Overlay запрещён: ответ будет показан в приложении");
            }
            requestProjectionPermission();
            return;
        }
        if (requestCode != REQUEST_PROJECTION) {
            return;
        }
        projectionDialogOpen = false;
        if (resultCode != RESULT_OK || data == null) {
            clearPendingAction();
            stopCaptureService();
            showStatus("Доступ к экрану не разрешён");
            return;
        }
        startCaptureService(resultCode, data);
    }

    private void showStatus(String text) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post(() -> showStatus(text));
            return;
        }
        if (answerView != null) {
            answerView.setText(text);
        }
    }

    private void showAnswer(String text, boolean speakResponse) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post(() -> showAnswer(text, speakResponse));
            return;
        }
        if (answerView != null) {
            answerView.setText(text);
        }
        showOverlay(text);
        if (speakResponse && voiceAnswer) {
            speak(text);
        }
    }

    private void speak(String text) {
        if (textToSpeech == null) {
            return;
        }
        if (!ttsReady) {
            pendingSpeech = text;
            return;
        }
        pendingSpeech = null;
        textToSpeech.speak(text, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE_ID);
    }

    private void showOverlay(String text) {
        if (!Settings.canDrawOverlays(this)) {
            return;
        }
        if (windowManager == null) {
            windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
            overlayView = new TextView(this);
            overlayView.setTextColor(0xFFFFFFFF);
            overlayView.setBackgroundColor(0xCC202020);
            overlayView.setPadding(dp(12), dp(12), dp(12), dp(12));
            overlayParams = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT);
            overlayParams.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            overlayParams.y = dp(24);
        }
        overlayView.setText(text);
        if (overlayAdded) {
            return;
        }
        try {
            windowManager.addView(overlayView, overlayParams);
            overlayAdded = true;
        } catch (Exception e) {
            overlayAdded = false;
        }
    }

    private void removeOverlay() {
        if (windowManager != null && overlayView != null && overlayAdded) {
            try {
                windowManager.removeView(overlayView);
            } catch (Exception ignored) {
            }
        }
        overlayAdded = false;
    }

    private void clearPendingAction() {
        pendingQuestion = null;
        pendingLive = false;
        liveRequested = false;
        liveEnabled = false;
        handler.removeCallbacks(liveRefresh);
    }

    private void stopCaptureService() {
        frameCallback = null;
        clearLiveReference();
        releaseFrameCapture();
        mediaProjection = null;
        if (captureServiceBound) {
            captureServiceBound = false;
            try {
                unbindService(captureConnection);
            } catch (Exception ignored) {
            }
        }
        captureService = null;
        stopService(new Intent(this, ScreenCaptureService.class));
    }

    private void releaseFrameCapture() {
        if (virtualDisplay != null) {
            try {
                virtualDisplay.release();
            } catch (Exception ignored) {
            }
            virtualDisplay = null;
        }
        if (imageReader != null) {
            try {
                imageReader.close();
            } catch (Exception ignored) {
            }
            imageReader = null;
        }
    }

    private String errorMessage(Exception e) {
        String message = e.getMessage();
        return message == null || message.trim().isEmpty()
                ? e.getClass().getSimpleName()
                : message;
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(liveRefresh);
        liveEnabled = false;
        if (speechRecognizer != null) {
            speechRecognizer.cancel();
        }
        pendingSpeech = null;
        if (textToSpeech != null) {
            textToSpeech.stop();
        }
        if (!projectionDialogOpen && !overlayDialogOpen) {
            clearPendingAction();
            stopCaptureService();
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(liveRefresh);
        if (speechRecognizer != null) {
            speechRecognizer.cancel();
            speechRecognizer.destroy();
            speechRecognizer = null;
        }
        if (textToSpeech != null) {
            textToSpeech.shutdown();
            textToSpeech = null;
        }
        if (model != null) {
            model.getGenerativeModel().close();
            model = null;
        }
        removeOverlay();
        stopCaptureService();
        super.onDestroy();
    }

    private interface OnFrameReady {
        void onFrame(Bitmap bitmap);
    }
}
