package com.example.screenassistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

public class ScreenCaptureService extends Service {
    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";

    private static final String CHANNEL_ID = "screen_capture";
    private static final int NOTIFICATION_ID = 4101;

    private final IBinder binder = new LocalBinder();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private ProjectionCallback projectionCallback;
    private String projectionError;

    public interface ProjectionCallback {
        void onProjectionReady(MediaProjection projection);

        void onProjectionError(String error);
    }

    public class LocalBinder extends Binder {
        public ScreenCaptureService getService() {
            return ScreenCaptureService.this;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !intent.hasExtra(EXTRA_RESULT_DATA)) {
            return START_NOT_STICKY;
        }
        try {
            startCaptureForeground();
            if (projection != null) {
                notifyReady();
                return START_NOT_STICKY;
            }
            MediaProjectionManager manager =
                    (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
            Intent resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            if (manager == null || resultData == null) {
                throw new IllegalStateException("Нет данных разрешения захвата экрана");
            }
            MediaProjection newProjection = manager.getMediaProjection(resultCode, resultData);
            if (newProjection == null) {
                throw new IllegalStateException("Система не выдала MediaProjection");
            }
            projection = newProjection;
            projectionError = null;
            newProjection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    if (projection != newProjection) {
                        return;
                    }
                    projection = null;
                    projectionError = "Захват экрана остановлен";
                    if (projectionCallback != null) {
                        projectionCallback.onProjectionError(projectionError);
                    }
                }
            }, handler);
            notifyReady();
        } catch (Exception e) {
            if (projection != null) {
                try {
                    projection.stop();
                } catch (Exception ignored) {
                }
                projection = null;
            }
            projectionError = "Не удалось получить захват экрана: " + errorMessage(e);
            if (projectionCallback != null) {
                projectionCallback.onProjectionError(projectionError);
            }
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    public void setProjectionCallback(ProjectionCallback callback) {
        projectionCallback = callback;
        if (projection != null) {
            callback.onProjectionReady(projection);
        } else if (projectionError != null) {
            callback.onProjectionError(projectionError);
        }
    }

    private void notifyReady() {
        if (projectionCallback != null && projection != null) {
            projectionCallback.onProjectionReady(projection);
        }
    }

    private void startCaptureForeground() {
        createNotificationChannel();
        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Screen Assistant")
                .setContentText("Захват экрана активен")
                .setSmallIcon(R.drawable.ic_notification)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void createNotificationChannel() {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Захват экрана",
                NotificationManager.IMPORTANCE_LOW);
        manager.createNotificationChannel(channel);
    }

    private String errorMessage(Exception e) {
        String message = e.getMessage();
        return message == null || message.trim().isEmpty()
                ? e.getClass().getSimpleName()
                : message;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        projectionCallback = null;
        return false;
    }

    @Override
    public void onDestroy() {
        projectionCallback = null;
        if (projection != null) {
            try {
                projection.stop();
            } catch (Exception ignored) {
            }
            projection = null;
        }
        stopForeground(true);
        super.onDestroy();
    }
}
