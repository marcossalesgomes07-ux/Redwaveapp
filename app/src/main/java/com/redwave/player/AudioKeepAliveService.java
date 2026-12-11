package com.redwave.player;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.IBinder;
import android.support.v4.media.session.MediaSessionCompat;
import androidx.core.app.NotificationCompat;

public class AudioKeepAliveService extends Service {
    private static final String CHANNEL_ID = "redwave_playback_channel";
    private static final int NOTIF_ID = 1;

    /** Preenchidos pela MainActivity. */
    public static MediaSessionCompat.Token sessionToken;
    public static Bitmap art;
    public static MediaSessionCompat session;
    private static boolean running = false;
    private static String lastTitle = "RedWave";
    private static String lastText = "Pronto para tocar";
    private static boolean lastPlaying = false;

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        createChannel(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = build(this, lastTitle, lastText, lastPlaying);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, n);
        }
        return START_NOT_STICKY;
    }

    /** Atualiza a notificacao (titulo da musica e play/pause). */
    public static void update(Context ctx, String title, String text, boolean playing) {
        lastTitle = title;
        lastText = text;
        lastPlaying = playing;
        if (!running) return;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, build(ctx, title, text, playing));
    }

    private static Notification build(Context ctx, String title, String text, boolean playing) {
        Intent openIntent = new Intent(ctx, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, openIntent, PendingIntent.FLAG_IMMUTABLE);

        NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat_redwave)
                .setColor(0xFFE50914)
                .setColorized(true)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC);

        if (art != null) b.setLargeIcon(art);

        if (sessionToken != null) {
            b.setStyle(new androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(sessionToken));
        }
        return b.build();
    }

    private static void createChannel(Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "RedWave Áudio", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // App fechado pelos "recentes": para tudo de verdade (audio, notificacao e processo),
        // para nao sobrar musica tocando sem controle.
        try {
            if (session != null) {
                session.setActive(false);
                session.release();
            }
            stopForeground(true);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Throwable ignored) {
        }
        stopSelf();
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    @Override
    public void onDestroy() {
        running = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
