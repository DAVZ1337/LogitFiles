package com.davz1337.logitfiles;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.PowerManager;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Mantiene vivo el proceso mientras hay una operación en curso: sin él,
 * Android congela las copias largas en cuanto la app pasa a segundo plano.
 * No hace el trabajo, solo lo ampara; begin/end van siempre emparejados.
 */
public class OpService extends Service {
    private static final String CHANNEL = "operaciones";
    private static final AtomicInteger ACTIVE = new AtomicInteger();
    private PowerManager.WakeLock wakeLock;

    static void begin(Context context) {
        ACTIVE.incrementAndGet();
        try {
            // startService y no startForegroundService: la app está delante, y
            // así una operación muy corta puede pararlo antes de que arranque.
            context.startService(new Intent(context, OpService.class));
        } catch (RuntimeException ignored) {
            // Sin servicio la operación sigue, solo que sin amparo.
        }
    }

    static void end(Context context) {
        if (ACTIVE.decrementAndGet() <= 0) {
            context.stopService(new Intent(context, OpService.class));
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (ACTIVE.get() <= 0) {
            stopSelf();
            return START_NOT_STICKY;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,
                "Operaciones en curso", NotificationManager.IMPORTANCE_LOW));
        Intent open = getPackageManager().getLaunchIntentForPackage(getPackageName());
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_folder)
                .setContentTitle("LogitFiles")
                .setContentText("Operación con archivos en curso")
                .setContentIntent(open == null ? null : PendingIntent.getActivity(
                        this, 0, open, PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true)
                .build();
        try {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } catch (RuntimeException e) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager.class)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LogitFiles:operacion");
            wakeLock.acquire(6 * 60 * 60 * 1000L);
        }
        return START_NOT_STICKY;
    }

    /** Android 15 limita este tipo de servicio a 6 horas al día. */
    @Override
    public void onTimeout(int startId, int fgsType) {
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }
}
