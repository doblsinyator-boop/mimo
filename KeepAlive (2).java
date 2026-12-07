package com.apkstudio.shell;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/** Foreground service: keeps the app process alive while it runs in the background. */
public class KeepAlive extends Service {
    static final String CHANNEL = "apk_keep";
    static final int ID = 7;

    static boolean running = false;
    static String pTitle, pText;
    static long pEnd;

    static void reset() {
        pTitle = null;
        pText = null;
        pEnd = 0;
    }

    /** Change the notification text; endMs > 0 shows a live countdown to that moment. */
    static void update(Context c, String title, String text, long endMs) {
        pTitle = title;
        pText = text;
        pEnd = endMs;
        if (!running) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(ID, build(c));
    }

    static Notification build(Context c) {
        CharSequence label = c.getApplicationInfo().loadLabel(c.getPackageManager());
        Intent open = new Intent(c, Main.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int pf = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(c, 1, open, pf);

        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(c, CHANNEL)
                : new Notification.Builder(c);
        nb.setSmallIcon(c.getApplicationInfo().icon)
          .setContentTitle(pTitle != null ? pTitle : label)
          .setContentText(pText != null ? pText : "التطبيق يعمل في الخلفية")
          .setContentIntent(pi)
          .setOnlyAlertOnce(true)
          .setOngoing(true);
        if (pEnd > 0 && Build.VERSION.SDK_INT >= 24) {
            nb.setWhen(pEnd).setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true);
        }
        if (Build.VERSION.SDK_INT >= 31) {
            nb.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return nb.build();
    }

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent in, int flags, int startId) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        CharSequence label = getApplicationInfo().loadLabel(getPackageManager());
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, label, NotificationManager.IMPORTANCE_LOW));
        }
        running = true;
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(ID, build(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(ID, build(this));
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        reset();
        super.onDestroy();
    }
}
