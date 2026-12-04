package com.hikersgps;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

/**
 * 组队保持服务（前台服务）：
 * 互联网模式的 MQTT（每 3 秒发一次位置 + WebSocket 长连接）和蓝牙模式的广播/扫描，
 * 锁屏后都会被 Android 的 Doze 挂起（CPU 休眠 + 网络受限 + 后台 BLE 受限）。
 * 省电白名单只挡 App 被杀，挡不住 Doze。前台服务 + CPU 唤醒锁能保持后台 CPU/网络/BLE，
 * 让队友在锁屏期间依然能看到你。
 */
public class NetKeepService extends Service {

    public static final String CH_ID = "hikers_netkeep";
    private static final int NID = 1002;
    private android.os.PowerManager.WakeLock wake;
    public static volatile boolean RUNNING = false;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null && nm.getNotificationChannel(CH_ID) == null) {
                    NotificationChannel ch = new NotificationChannel(CH_ID, "组队在线", NotificationManager.IMPORTANCE_LOW);
                    ch.setShowBadge(false);
                    ch.setSound(null, null);
                    nm.createNotificationChannel(ch);
                }
            }
        } catch (Throwable ignored) {}
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            Notification n = build();
            boolean started = false;
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                // 优先按 location 起：Android 14 对 dataSync 前台服务有每日时长上限，
                // 长途徒步会撞上；location 类型没有这个限制。权限不够就逐级回退。
                try {
                    startForeground(NID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                            | android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                    started = true;
                } catch (Throwable ignored) {}
                if (!started) {
                    try {
                        startForeground(NID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                        started = true;
                    } catch (Throwable ignored) {}
                }
            }
            if (!started) startForeground(NID, n);
            RUNNING = true;
        } catch (Throwable t) {
            try { stopSelf(); } catch (Throwable ignored) {}
        }
        try {
            if (wake == null) {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
                wake = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "HikersGo:netkeep");
                wake.setReferenceCounted(false);
            }
            if (!wake.isHeld()) wake.acquire(12L * 3600 * 1000);
        } catch (Throwable ignored) {}
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        try { if (wake != null && wake.isHeld()) wake.release(); } catch (Throwable ignored) {}
        RUNNING = false;
        super.onDestroy();
    }

    private Notification build() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int pflags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (android.os.Build.VERSION.SDK_INT >= 23) pflags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, pflags);
        Notification.Builder b;
        if (android.os.Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CH_ID);
        else b = new Notification.Builder(this);
        b.setContentTitle("Hikers Go")
                .setContentText("组队在线 · 锁屏后队友仍可见")
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setOngoing(true)
                .setContentIntent(pi);
        return b.build();
    }
}
