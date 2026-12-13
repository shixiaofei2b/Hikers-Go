package com.hikersgps;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.IBinder;

/**
 * 轨迹记录前台服务：
 * Android 8+ 对后台应用的位置更新做了限流，退到后台后 GPS 会被"降频"到几分钟一次。
 * 记录轨迹时启动本服务（带常驻通知），进程保持前台优先级，LocationManager 才会持续回调，
 * 由 AndroidBridge 缓存后台点，回到 App 时一次性补录进轨迹。
 *
 * 常驻通知用「媒体播放器」样式（MediaSession + MediaStyle）：这台机器的锁屏只显示媒体通知，
 * 普通样式的常驻通知在锁屏上会被整条隐藏 —— 上一版改回普通样式后锁屏通知直接消失了。
 * 左边一张自绘封面，标题行是已记录时间/距离，正文是海拔/经纬度。
 *
 * 卡片上只有一个无害的「打开 Hikers Go」按钮（用来填掉媒体卡底部的控制区空白），
 * 不放暂停/结束记录 —— 那两个操作只能回 App 做，锁屏上误触代价太大。
 *
 * 通知内容完全由原生自己算、每秒刷新一次：WebView 的 JS 定时器在后台/锁屏会被系统节流，
 * 靠 JS 推内容的话锁屏上就是"卡在一个时间不动"。
 */
public class RecService extends Service {

    public static final String CH_ID = "hikers_rec";
    private static final int NID = 1001;

    private android.os.PowerManager.WakeLock wake;
    /** 服务是否在跑（给「后台自检」用） */
    public static volatile boolean RUNNING = false;
    /** 自绘封面（画一次就缓存） */
    private static volatile Bitmap art;
    /** 媒体会话：锁屏媒体面板只认带 token 的 MediaStyle 通知 */
    private static volatile MediaSession session;
    private final android.os.Handler svcWatchHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        ensureChannel(this);
        initSession();
    }

    /* ===================== 媒体会话 ===================== */

    private void initSession() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 21) return;
            MediaSession ms = new MediaSession(this, "HikersGoTrack");
            // 只做「锁屏有一张卡」，不接管传输控制：不设 Callback、不声明 TRANSPORT_CONTROLS，
            // 系统媒体面板就不会生成播放/暂停/停止按钮，锁屏上不会误触。
            ms.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS);
            ms.setActive(true);
            session = ms;
            pushSessionState(AndroidBridge.notifTitle(), AndroidBridge.notifText(),
                    AndroidBridge.isRecPaused());
        } catch (Throwable ignored) {}
    }

    /** 把标题/正文写进元数据（不暴露任何控制动作） */
    private static void pushSessionState(String title, String text, boolean paused) {
        MediaSession ms = session;
        if (ms == null) return;
        try {
            MediaMetadata.Builder mb = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, text)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, "Hikers Go · 轨迹记录");
            Bitmap a = artwork();
            if (a != null) mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, a);
            ms.setMetadata(mb.build());
            ms.setPlaybackState(new PlaybackState.Builder()
                    .setState(paused ? PlaybackState.STATE_PAUSED : PlaybackState.STATE_PLAYING, 0L, 0f)
                    .setActions(0L)   // 不提供播放/暂停/停止
                    .build());
        } catch (Throwable ignored) {}
    }

    /**
     * 通知渠道属性创建后不可改。旧版本可能留下了 LOCKSCREEN_PRIVATE / IMPORTANCE_LOW 的渠道，
     * 锁屏会被整条隐藏或只显示「内容已隐藏」。这里只在属性不合规时删掉重建（强制 PUBLIC + DEFAULT），
     * 已经合规就绝不再动 —— 反复删渠道会把正在显示的通知一起清掉，锁屏卡片会闪断。
     */
    private static void ensureChannel(Context ctx) {
        try {
            if (android.os.Build.VERSION.SDK_INT < 26) return;
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel cur = null;
            try { cur = nm.getNotificationChannel(CH_ID); } catch (Throwable ignored) {}
            if (cur != null
                    && cur.getImportance() >= NotificationManager.IMPORTANCE_DEFAULT
                    && cur.getLockscreenVisibility() == Notification.VISIBILITY_PUBLIC) {
                return;
            }
            try { nm.deleteNotificationChannel(CH_ID); } catch (Throwable ignored) {}
            NotificationChannel ch = new NotificationChannel(CH_ID, "轨迹记录", NotificationManager.IMPORTANCE_DEFAULT);
            ch.setShowBadge(false);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);  // 锁屏完整显示
            ch.setDescription("轨迹记录常驻通知，锁屏显示时间/距离/海拔/经纬度");
            nm.createNotificationChannel(ch);
        } catch (Throwable ignored) {}
    }

    /** 自绘封面：夜色地形底 + 等高线 + 一条琥珀色轨迹 */
    private static Bitmap artwork() {
        if (art != null) return art;
        try {
            int s = 256;
            Bitmap b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setShader(new LinearGradient(0, 0, s, s, 0xFF1C2733, 0xFF090D12, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, s, s, p);

            // 等高线
            p.setShader(null);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.5f);
            p.setColor(0x1FFFFFFF);
            for (int i = 0; i < 6; i++) {
                c.drawCircle(s * 0.28f, s * 0.74f, s * (0.16f + i * 0.11f), p);
            }

            // 轨迹折线
            float[] xs = {0.12f, 0.25f, 0.37f, 0.50f, 0.62f, 0.74f, 0.86f};
            float[] ys = {0.80f, 0.63f, 0.67f, 0.49f, 0.53f, 0.35f, 0.27f};
            Path path = new Path();
            for (int i = 0; i < xs.length; i++) {
                float x = xs[i] * s, y = ys[i] * s;
                if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
            }
            Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
            tp.setStyle(Paint.Style.STROKE);
            tp.setStrokeWidth(s * 0.024f);
            tp.setStrokeCap(Paint.Cap.ROUND);
            tp.setStrokeJoin(Paint.Join.ROUND);
            tp.setColor(0xFFFFB454);
            c.drawPath(path, tp);

            // 起点（空心）与终点（实心）
            Paint dp = new Paint(Paint.ANTI_ALIAS_FLAG);
            dp.setStyle(Paint.Style.STROKE);
            dp.setStrokeWidth(s * 0.014f);
            dp.setColor(0xFFEEF0F5);
            c.drawCircle(xs[0] * s, ys[0] * s, s * 0.028f, dp);
            dp.setStyle(Paint.Style.FILL);
            dp.setColor(0xFFFFB454);
            c.drawCircle(xs[xs.length - 1] * s, ys[ys.length - 1] * s, s * 0.038f, dp);
            dp.setColor(0xFF090D12);
            c.drawCircle(xs[xs.length - 1] * s, ys[ys.length - 1] * s, s * 0.015f, dp);

            art = b;
            return b;
        } catch (Throwable t) {
            return null;
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        // 必须在 5 秒内 startForeground，否则系统会直接抛异常杀掉进程
        try {
            startForeground(NID, build());
            RUNNING = true;
        } catch (Throwable t) {
            try { stopSelf(); } catch (Throwable ignored) {}
        }
        // 持一把 CPU 唤醒锁：锁屏后 CPU 会进 suspend，GPS 回调投递不上来，
        // 表现就是"后台那几个小时一个点都没记到，回前台直接拉出一条直线"。
        try {
            if (wake == null) {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
                wake = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "HikersGo:tracking");
                wake.setReferenceCounted(false);
            }
            if (!wake.isHeld()) wake.acquire(12L * 3600 * 1000);
        } catch (Throwable ignored) {}
        startServiceLocation();
        try { svcWatchHandler.postDelayed(svcLocWatch, 5000); } catch (Throwable ignored) {}
        try { svcWatchHandler.postDelayed(notifTick, 1000); } catch (Throwable ignored) {}
        return START_STICKY;
    }

    @Override public void onDestroy() {
        try { svcWatchHandler.removeCallbacks(svcLocWatch); } catch (Throwable ignored) {}
        try { svcWatchHandler.removeCallbacks(notifTick); } catch (Throwable ignored) {}
        try {
            MediaSession ms = session;
            session = null;
            if (ms != null) { ms.setActive(false); ms.release(); }
        } catch (Throwable ignored) {}
        stopServiceLocation();
        try { if (wake != null && wake.isHeld()) wake.release(); } catch (Throwable ignored) {}
        RUNNING = false;
        super.onDestroy();
    }

    /** 每秒刷新一次常驻通知：内容由原生自己算（时间自己走、距离原生累加、海拔/经纬度取最近定位） */
    private final Runnable notifTick = new Runnable() {
        @Override public void run() {
            try {
                if (RUNNING) {
                    String title = AndroidBridge.notifTitle();
                    String text = AndroidBridge.notifText();
                    boolean paused = AndroidBridge.isRecPaused();
                    pushSessionState(title, text, paused);
                    NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null) {
                        Notification n = buildStatic(RecService.this, title, text, paused);
                        if (n != null) nm.notify(NID, n);
                    }
                }
            } catch (Throwable ignored) {}
            try { svcWatchHandler.postDelayed(this, 1000); } catch (Throwable ignored) {}
        }
    };

    /**
     * 前台服务里再挂一套独立定位监听。
     * 只靠 Activity 的 LocationListener 的话，锁屏久了部分 ROM 会把主进程的回调掐掉——
     * 表现就是回来看轨迹中间缺一大段。服务以 location 类型保活，这里采到的点
     * 通过 AndroidBridge.onServiceFix() 走完整推送（更新位置 + 推 JS + 后台缓存）。
     */
    private android.location.LocationManager svcLm;
    private android.location.LocationListener svcLoc;
    private boolean svcGpsReg = false, svcNetReg = false, svcFusedReg = false;
    private long lastSvcFixElapsed = 0L;

    /** GPS 中途被打开时补注册（原来 GPS 关着启动服务就再也注册不上了） */
    private void ensureServiceLocation() {
        try {
            if (svcLm == null) svcLm = (android.location.LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (svcLm == null || svcLoc == null) return;
            boolean gpsOn = false, netOn = false;
            try { gpsOn = svcLm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER); } catch (Throwable ignored) {}
            try { netOn = svcLm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER); } catch (Throwable ignored) {}
            long nowEl = android.os.SystemClock.elapsedRealtime();
            boolean stalled = gpsOn && svcGpsReg && lastSvcFixElapsed > 0L && (nowEl - lastSvcFixElapsed) > 35000L;
            if ((gpsOn && !svcGpsReg) || (netOn && !svcNetReg) || stalled) {
                lastSvcFixElapsed = nowEl;
                stopServiceLocation();
                startServiceLocation();
            }
        } catch (Throwable ignored) {}
    }

    private void startServiceLocation() {
        try {
            if (svcLoc != null) return;
            svcLm = (android.location.LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (svcLm == null) return;
            svcGpsReg = false; svcNetReg = false; svcFusedReg = false;
            if (lastSvcFixElapsed == 0L) lastSvcFixElapsed = android.os.SystemClock.elapsedRealtime();
            svcLoc = new android.location.LocationListener() {
                @Override public void onLocationChanged(android.location.Location loc) {
                    if (loc == null) return;
                    try {
                        // 用单调时钟判断定位新鲜度，避免无网山区系统时钟偏差导致误丢点
                        long ageMs = (android.os.Build.VERSION.SDK_INT >= 17 && loc.getElapsedRealtimeNanos() > 0)
                                ? (android.os.SystemClock.elapsedRealtimeNanos() - loc.getElapsedRealtimeNanos()) / 1000000L
                                : (System.currentTimeMillis() - loc.getTime());
                        if (ageMs > 20000L || ageMs < -5000L) return;
                    } catch (Throwable ignored) {}
                    lastSvcFixElapsed = android.os.SystemClock.elapsedRealtime();
                    AndroidBridge.onServiceFix(loc);
                }
                @Override public void onStatusChanged(String p, int s, android.os.Bundle b) {}
                @Override public void onProviderEnabled(String p) {}
                @Override public void onProviderDisabled(String p) {}
            };
            try {
                // minDistance=0f 避免低速/静止或部分国产 ROM 距离门限导致锁屏后长期无回调
                svcLm.requestLocationUpdates(android.location.LocationManager.GPS_PROVIDER,
                        1000L, 0.0f, svcLoc, android.os.Looper.getMainLooper());
                svcGpsReg = true;
            } catch (Throwable ignored) {}
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                try {
                    svcLm.requestLocationUpdates(android.location.LocationManager.FUSED_PROVIDER,
                            2000L, 0.0f, svcLoc, android.os.Looper.getMainLooper());
                    svcFusedReg = true;
                } catch (Throwable ignored) {}
            }
            try {
                svcLm.requestLocationUpdates(android.location.LocationManager.NETWORK_PROVIDER,
                        3000L, 2.0f, svcLoc, android.os.Looper.getMainLooper());
                svcNetReg = true;
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /** 每 5 秒自检一次：持稳 WakeLock、GPS 卡死重注册、给 JS 补一记后台脉冲 */
    private final Runnable svcLocWatch = new Runnable() {
        @Override public void run() {
            try {
                if (RUNNING) {
                    if (wake != null && !wake.isHeld()) wake.acquire(12L * 3600 * 1000);
                    ensureServiceLocation();
                    AndroidBridge.bgPulse();
                }
            } catch (Throwable ignored) {}
            try { svcWatchHandler.postDelayed(this, 5000); } catch (Throwable ignored) {}
        }
    };

    private void stopServiceLocation() {
        try {
            if (svcLm != null && svcLoc != null) svcLm.removeUpdates(svcLoc);
        } catch (Throwable ignored) {}
        svcLoc = null;
        svcGpsReg = false; svcNetReg = false; svcFusedReg = false;
    }

    /* ===================== 通知 ===================== */

    /** 旧接口保留给旧版 JS 调用；通知内容已改为原生自算，这里不再改动通知 */
    public static void updateLine(Context ctx, String line) { /* no-op：内容由 notifTick 每秒重算 */ }

    public static void updateEx(Context ctx, String title, String text, boolean paused) { /* no-op */ }

    private Notification build() {
        return buildStatic(this, AndroidBridge.notifTitle(), AndroidBridge.notifText(),
                AndroidBridge.isRecPaused());
    }

    private static Notification buildStatic(Context ctx, String title, String text, boolean paused) {
        try {
            Intent open = new Intent(ctx, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int pflags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (android.os.Build.VERSION.SDK_INT >= 23) pflags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(ctx, 0, open, pflags);
            Notification.Builder b;
            if (android.os.Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(ctx, CH_ID);
            else b = new Notification.Builder(ctx);
            String t1 = title == null ? "" : title;
            if (t1.length() > 60) t1 = t1.substring(0, 58) + "…";
            String t2 = text == null ? "" : text.replace("\n", " · ").trim();
            if (t2.length() > 90) t2 = t2.substring(0, 88) + "…";
            b.setContentTitle(t1)
                    .setContentText(t2)
                    .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                    .setContentIntent(pi);
            Bitmap a = artwork();
            if (a != null) b.setLargeIcon(a);
            if (android.os.Build.VERSION.SDK_INT >= 21) {
                b.setVisibility(Notification.VISIBILITY_PUBLIC);   // 锁屏显示完整内容
                b.setPriority(Notification.PRIORITY_DEFAULT);       // LOW 在部分机型锁屏会被整条吞掉
                b.setCategory(Notification.CATEGORY_TRANSPORT);
            }
            // 媒体样式大卡：必须带 MediaSession token，锁屏才会常驻（普通样式在这台机器上锁屏不显示）。
            // 唯一的一个按钮是「打开 Hikers Go」—— 用来填掉媒体卡底部的控制区空白，
            // 点了只是回到 App，不会暂停或结束记录。
            try {
                b.addAction(android.R.drawable.ic_menu_view,
                        "打开 Hikers Go", PendingIntent.getActivity(ctx, 1, open, pflags));
            } catch (Throwable ignored) {}
            boolean styled = false;
            MediaSession ms = session;
            if (ms != null) {
                try {
                    Notification.MediaStyle st = new Notification.MediaStyle();
                    st.setMediaSession(ms.getSessionToken());
                    try { st.setShowActionsInCompactView(0); } catch (Throwable ignored) {}
                    b.setStyle(st);
                    styled = true;
                } catch (Throwable ignored) {}
            }
            if (!styled) {
                try { b.setStyle(new Notification.MediaStyle()); } catch (Throwable ignored) {}
            }
            Notification n = b.build();
            n.flags |= Notification.FLAG_ONGOING_EVENT | Notification.FLAG_NO_CLEAR;
            return n;
        } catch (Throwable t) {
            return null;
        }
    }
}
