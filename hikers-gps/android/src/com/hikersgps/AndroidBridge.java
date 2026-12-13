package com.hikersgps;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.BatteryManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.SystemClock;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 无网 Mesh 定位共享桥：
 * 1) BLE 广播（稳定设备 ID + 位置/朝向/昵称/SOS 标志）—— 连接无关的定位广播；
 * 2) BLE 扫描发现队友；
 * 3) GATT 消息通道 —— 短文本消息（队内频道聊天），连接后写入消息特征值；
 * 4) 磁力计指南针。
 * 关键设计：用应用层持久化 deviceId 作为队友唯一标识，替代不稳定的 MAC 地址
 * （Android 12+ 扫描地址被匿名化为 02:00:00:00:00:00，低版本随机地址轮换），根治"队友人数抖动"。
 */
public class AndroidBridge implements SensorEventListener {

    private static final int MANUFACTURER_ID = 0x0D0D;
    // payload：deviceId(4B int) + lat(4B float) + lng(4B float) + heading(2B short 度*10) + flags(1B) + room(2B short)
    private static final int PAYLOAD_HEADER = 17;
    private static final int FLAG_SOS = 0x01;

    // GATT 消息通道（队内频道聊天）
    private static final UUID SERVICE_UUID = UUID.fromString("0000a1b2-0000-1000-8000-00805f9b34fb");
    private static final UUID MSG_CHAR_UUID = UUID.fromString("0000a1b3-0000-1000-8000-00805f9b34fb");
    private static final UUID PROFILE_CHAR_UUID = UUID.fromString("0000a1b4-0000-1000-8000-00805f9b34fb");
    // 全名走「扫描响应」的 Service Data（31 字节独立空间），中文 4 字也能完整带上
    private static final UUID NAME_SVC_UUID = UUID.fromString("0000a1b5-0000-1000-8000-00805f9b34fb");
    private static final int MAX_TEXT_BYTES = 460; // BLE GATT write 上限（MTU 512 - 头部 ≈ 509，留余量）；实际以协商 MTU 为准，见 maxTextBytes()

    private final Context ctx;
    private final WebView wv;
    private final Handler ui = new Handler(Looper.getMainLooper());
    /** 等高线/图片抓取用共享线程池：单连接只有 6~9KB/s，靠并发吃满带宽；
     *  复用线程还能省掉每张瓦片 new Thread 的开销，也利于 OkHttp 连接池命中。 */
    private static final java.util.concurrent.ExecutorService fetchPool =
            java.util.concurrent.Executors.newFixedThreadPool(24, new java.util.concurrent.ThreadFactory() {
                @Override public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "hg-fetch");
                    t.setDaemon(true);
                    return t;
                }
            });
    private final BluetoothManager bm;
    private final TileStore tiles;
    private final SharedPreferences prefs;

    /* ===== 轨迹记录持久化 + 后台补录 =====
       WebView 的 localStorage 写入是异步落盘，App 被系统杀掉/返回键销毁时可能丢；
       这里用 SharedPreferences.commit()（同步写盘）做一份权威副本。
       另外记录中退到后台时，原生继续采集定位点，回前台由 JS takeBgFixes() 取走补录。 */
    private static final String PREF_REC_STATE = "rec_state";
    private static final String PREF_REC_FIXES = "rec_fixes";
    private static final int BG_FIX_MAX = 20000;
    // static：Activity 重建（关掉 App 再打开）时后台缓冲不丢
    private static final ArrayList<String> bgFixes = new ArrayList<>();
    /* 这些状态必须跨 Activity 实例共享：重建后新 bridge 关窗/改前台时，旧 bridge 也要看到同一份，
       否则旧实例会以为还在后台，把已经收起的浮窗又弹出来（就是「两个浮窗」的来源） */
    private static boolean recActive = false;
    private static volatile boolean appForeground = true;
    private int bgFixDirty = 0;

    /* ===== 桌面记录浮窗（SYSTEM_ALERT_WINDOW） =====
       记录中退到后台时在桌面上留一张小卡片（用时 / 里程 / 点数），点一下回 App。 */
    private static RecOverlay overlay;          // 进程内唯一，Activity 重建也复用同一个窗口
    private static boolean overlayEnabled = true;
    private static boolean recSession = false;  // 这次记录会话还在（暂停也算，只是不计时）
    private static long recElapsedMs = 0;
    private static boolean recPausedNow = false;
    private static String recSubText = "";
    private static AndroidBridge sLive;         // 当前活着的实例，用来把旧实例的监听摘干净

    private BluetoothAdapter adapter;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothLeScanner scanner;
    private BluetoothGattServer gattServer;

    private final int deviceId; // 应用层稳定设备 ID（持久化）
    private String myName = "Me";
    private String myRoom = "";

    /* ===== 原生 GPS：不依赖网络与 WebView 定位服务，无网也能拿到经纬度 ===== */
    private LocationManager lm;
    private LocationListener locListener;
    private boolean locating = false;
    private String lastGeoState = "";
    private volatile long lastGpsFixElapsedMs = 0L;
    private volatile long lastLocListenerAt = 0L;
    private volatile long lastPushedLocTime = 0L;
    private volatile long lastBgFixTime = 0L;
    private BroadcastReceiver btReceiver;
    private BroadcastReceiver locReceiver;
    /** 本轮真正注册成功的 provider —— GPS 关闭时启动会一个都注册不上，必须记住才能在打开后补注册 */
    private final java.util.HashSet<String> regProviders = new java.util.HashSet<>();

    private double myLat = Double.NaN, myLng = Double.NaN, myHeading = 0;
    private boolean mySos = false;
    private double lastAdvLat = Double.NaN, lastAdvLng = Double.NaN;
    private boolean advertising = false;
    private boolean scanning = false;
    private int advFailCount = 0;
    // 组网总开关：false 时禁止一切广播（否则定位每秒回调会把广播重新拉起，
    // 用户选了「关闭组网」队友仍能看到自己）
    private volatile boolean networkingEnabled = true;

    private final Map<String, Peer> peers = new HashMap<>();

    /* GATT 外发：每设备一条待发队列，同一条连接连续写完整个队列（流水线）。
       旧实现每条消息都 connect→write→disconnect（一次连接 1~2 秒才发几百字节），
       大轨迹传输必然超时；现在一条连接把队列写完才断开，速度提升约 50 倍。
       队列按 dev_XXX 应用层 ID 键控（MAC 在 Android12+ 会被匿名化，不能当键）。 */
    private final Map<String, ArrayDeque<byte[]>> outQ = new HashMap<>(); // dev_XXX -> 待发消息
    private final Object sendLock = new Object();
    private BluetoothGatt activeClient = null;
    private String activeKey = null;               // activeClient 对应的 dev_XXX
    private volatile int negMtu = 512;             // 协商后的 MTU（连接前按 512 估）
    private final Runnable connectTimeout = new Runnable() {
        @Override public void run() { synchronized (sendLock) { abortActiveLocked(); } }
    };
    private final Runnable writeTimeout = new Runnable() {
        @Override public void run() { synchronized (sendLock) { abortActiveLocked(); } }
    };

    public AndroidBridge(Context ctx, WebView wv, TileStore tiles) {
        this.ctx = ctx;
        this.wv = wv;
        this.tiles = tiles;
        bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm != null) adapter = bm.getAdapter();
        SharedPreferences sp = ctx.getSharedPreferences("hikersgps", Context.MODE_PRIVATE);
        prefs = sp;
        try {
            String prev = sp.getString(PREF_REC_FIXES, "");
            if (prev != null && prev.length() > 0) {
                for (String part : prev.split(";")) if (!part.isEmpty()) bgFixes.add(part);
            }
        } catch (Throwable ignored) {}
        int id = sp.getInt("deviceId", 0);
        if (id == 0) {
            id = (int) (Math.random() * 2147483646.0) + 1; // 1 ~ 2^31-1
            sp.edit().putInt("deviceId", id).apply();
        }
        deviceId = id;
        ensureChannels();
        // 指南针与 GPS 都独立于组网启动：关掉蓝牙/组网也能定位
        startCompass();
        // 进程被杀 / Activity 重建后，把上次落盘的后台点捞回来
        try {
            if (bgFixes.isEmpty()) {
                String saved = prefs.getString(PREF_REC_FIXES, "");
                if (saved != null && !saved.isEmpty()) {
                    for (String one : saved.split(";")) {
                        if (!one.isEmpty() && bgFixes.size() < BG_FIX_MAX) bgFixes.add(one);
                    }
                }
            }
        } catch (Throwable ignored) {}
        // Activity 重建：先把上一个实例的传感器 / 定位 / 广播全部摘掉，
        // 否则两套监听同时跑，后台点会重复，旧实例还会把浮窗重新推出来
        try { if (sLive != null && sLive != this) sLive.releaseForReplace(); } catch (Throwable ignored) {}
        sLive = this;
        startLocation();
        startStateWatch();
    }

    /** 被新实例接管时调用：只摘监听，不动记录状态与后台缓冲 */
    private void releaseForReplace() {
        try { stopCompass(); } catch (Throwable ignored) {}
        try { if (btReceiver != null) ctx.unregisterReceiver(btReceiver); } catch (Throwable ignored) {}
        btReceiver = null;
        try { if (locReceiver != null) ctx.unregisterReceiver(locReceiver); } catch (Throwable ignored) {}
        locReceiver = null;
        try { ui.removeCallbacksAndMessages(null); } catch (Throwable ignored) {}
        try { if (lm != null && locListener != null) lm.removeUpdates(locListener); } catch (Throwable ignored) {}
        locListener = null;
        locating = false;
    }

    /* ================= 原生 GPS（LocationManager） =================
       高德「秒定位」三板斧，这里照做：
       1) AGPS 星历/时间注入（force_xtra_injection + force_time_injection）→ 冷启动 TTFF 从 30s+ 降到 3~5s
       2) 位置缓存秒回：getLastKnownLocation + 自持久化 SharedPreferences，进地图立即有蓝点
       3) 全 provider 并行抢首个定位：GPS + network + fused/passive，谁先来用谁（室内靠 network） */

    private static final String PREF_LAST_LOC = "last_loc";   // lat,lng,alt,acc,t,provider
    private static final String PREF_LAST_ALT = "last_alt";   // 最后一次真实 GPS 海拔（网络定位不带海拔时秒回用）

    /** AGPS 注入：有网时把星历/时间灌给 GPS 芯片，省掉搜星解调 12.5KB 星历的 30 秒 */
    private void injectAgps() {
        try {
            if (lm == null) return;
            Bundle extras = new Bundle();
            try { lm.sendExtraCommand("gps", "force_xtra_injection", extras); } catch (Throwable ignored) {}
            try { lm.sendExtraCommand("gps", "force_time_injection", extras); } catch (Throwable ignored) {}
            // 国产机（小米/华为/OPPO）的 fused/network 扩展命令，失败无所谓
            try { lm.sendExtraCommand("network", "force_location_injection", extras); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /** 自持久化的上次定位（跨重启仍可秒回） */
    private Location loadPersistedLocation() {
        try {
            String s = prefs.getString(PREF_LAST_LOC, "");
            if (s == null || s.isEmpty()) return null;
            String[] p = s.split(",");
            if (p.length < 5) return null;
            Location loc = new Location(p.length >= 6 ? p[5] : "cache");
            loc.setLatitude(Double.parseDouble(p[0]));
            loc.setLongitude(Double.parseDouble(p[1]));
            if (p.length >= 3 && !p[2].isEmpty()) loc.setAltitude(Double.parseDouble(p[2]));
            if (p.length >= 4 && !p[3].isEmpty()) loc.setAccuracy(Float.parseFloat(p[3]));
            loc.setTime(Long.parseLong(p[4]));
            return loc;
        } catch (Throwable t) { return null; }
    }

    private void savePersistedLocation(Location loc) {
        try {
            if (loc == null) return;
            String s = loc.getLatitude() + "," + loc.getLongitude() + ","
                    + (loc.hasAltitude() ? String.valueOf(loc.getAltitude()) : "") + ","
                    + (loc.hasAccuracy() ? String.valueOf(loc.getAccuracy()) : "") + ","
                    + loc.getTime() + "," + (loc.getProvider() == null ? "" : loc.getProvider());
            prefs.edit().putString(PREF_LAST_LOC, s).apply();
            // 真实 GPS 海拔单独存一份：网络定位（基站/WiFi）不带海拔，下次秒回用它垫上
            if (loc.hasAltitude() && LocationManager.GPS_PROVIDER.equals(loc.getProvider())) {
                prefs.edit().putString(PREF_LAST_ALT, String.valueOf(loc.getAltitude())).apply();
            }
        } catch (Throwable ignored) {}
    }

    /** 取最新一个 last-known：系统缓存 + 自持久化，挑时间最新的 */
    private Location bestLastKnown() {
        Location best = null;
        try {
            if (lm != null && hasLocationPermission()) {
                String[] provs = {LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER};
                for (String p : provs) {
                    try {
                        Location l = lm.getLastKnownLocation(p);
                        if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
                    } catch (Throwable ignored) {}
                }
                // 有的 ROM 把网络定位注册成 "fused" / 厂商名，全扫一遍
                try {
                    for (String p : lm.getAllProviders()) {
                        Location l = lm.getLastKnownLocation(p);
                        if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        Location cached = loadPersistedLocation();
        if (cached != null && (best == null || cached.getTime() > best.getTime())) best = cached;
        return best;
    }

    private void startLocation() { startLocation(false); }

    /** 摘掉旧监听后重新注册（GPS 开关变化 / provider 掉线时用） */
    private void rebindLocation() {
        try {
            if (lm != null && locListener != null) lm.removeUpdates(locListener);
        } catch (Throwable ignored) {}
        locListener = null;
        locating = false;
        regProviders.clear();
        startLocation(true);
    }

    private void startLocation(boolean force) {
        try {
            if (lm == null) lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) { geoState("unsupported"); return; }
            if (!hasLocationPermission()) { geoState("denied"); return; }
            if (locating && !force) return;
            if (force) {
                try { if (locListener != null) lm.removeUpdates(locListener); } catch (Throwable ignored) {}
                locListener = null;
                regProviders.clear();
            }
            locListener = new LocationListener() {
                @Override public void onLocationChanged(Location loc) {
                    if (!isFreshFix(loc)) return;
                    lastLocListenerAt = SystemClock.elapsedRealtime();
                    pushLocation(loc, false);
                }
                @Override public void onProviderEnabled(String provider) {
                    // GPS 在 App 运行期间被打开：立刻补注册，否则永远等不到点
                    try { ui.post(new Runnable() { @Override public void run() { ensureProviders(); } }); } catch (Throwable ignored) {}
                }
                @Override public void onProviderDisabled(String provider) {
                    try { regProviders.remove(provider); } catch (Throwable ignored) {}
                }
                @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
            };
            // ① AGPS 星历/时间注入 —— 秒定位的第一关键
            injectAgps();
            // ② 位置缓存秒回（高德打开地图立刻有蓝点就是这招）
            //    只更新 UI 蓝点（cached=true），不进滤波器和轨迹记录
            try {
                Location last = bestLastKnown();
                if (last != null) {
                    long age = System.currentTimeMillis() - last.getTime();
                    if (age < 7L * 24 * 3600 * 1000) pushLocation(last, true);
                }
            } catch (Throwable ignored) {}
            // ③ 全 provider 并行：谁先出位置用谁（室内主要靠 network/fused）
            //    跳过 passive —— 它转发的是别的 App 的缓存点，时间戳常是几分钟前的旧值，
            //    会把 JS 平滑滤波器时钟带偏，导致后续真点被误判成跳点
            try {
                for (String p : lm.getAllProviders()) {
                    try {
                        if (LocationManager.PASSIVE_PROVIDER.equals(p)) continue;
                        if (!lm.isProviderEnabled(p)) continue;
                        boolean isGps = LocationManager.GPS_PROVIDER.equals(p);
                        long minT = isGps ? 1000L : 2000L;
                        float minD = isGps ? 1.0f : 2.0f;
                        lm.requestLocationUpdates(p, minT, minD, locListener, Looper.getMainLooper());
                        regProviders.add(p);
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {}
            // 兜底：至少保证 GPS + network 在听
            try {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 1.0f, locListener, Looper.getMainLooper());
                regProviders.add(LocationManager.GPS_PROVIDER);
            } catch (Throwable ignored) {}
            try {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000L, 2.0f, locListener, Looper.getMainLooper());
                regProviders.add(LocationManager.NETWORK_PROVIDER);
            } catch (Throwable ignored) {}
            // ④ 抢首个定位：一次性单点更新用独立 listener（与连续监听混用同一 listener
            //    在部分 ROM 上会把连续注册顶掉，导致后续定位停更）
            try {
                final LocationListener oneShot = new LocationListener() {
                    @Override public void onLocationChanged(Location loc) {
                        try { lm.removeUpdates(this); } catch (Throwable ignored) {}
                        if (!isFreshFix(loc)) return;
                        pushLocation(loc, false);
                    }
                };
                for (String p : lm.getAllProviders()) {
                    try {
                        if (LocationManager.PASSIVE_PROVIDER.equals(p)) continue;
                        if (lm.isProviderEnabled(p)) lm.requestSingleUpdate(p, oneShot, Looper.getMainLooper());
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {}
            // 关键：一个 provider 都没注册上（典型场景：GPS 关闭时启动 App）不能算 locating，
            // 否则 refreshGeoState 的 "on" && !locating 永远不成立，GPS 打开后也不会补注册，
            // 表现就是「一直显示定位中，十几分钟都定不出来」。
            locating = !regProviders.isEmpty();
            // 5 秒后再补一次 AGPS（有的芯片第一次注入时网络栈还没起来）
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    try { if (locating) injectAgps(); } catch (Throwable ignored) {}
                }
            }, 5000);
            refreshGeoState();
        } catch (Throwable t) { geoState("error"); }
    }

    /**
     * 检查「已启用的 provider 是否都注册上了监听」，缺哪个就整组重绑。
     * 解决：GPS 关闭时启动 App → 当时一个监听都没注册上 → 之后打开 GPS 也没人补注册。
     */
    private void ensureProviders() {
        try {
            if (lm == null || !hasLocationPermission()) return;
            boolean need = false;
            if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                    && !lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) return;   // 全关着，没事可做
            if (!locating || regProviders.isEmpty()) { need = true; }
            else {
                try {
                    for (String p : lm.getAllProviders()) {
                        if (LocationManager.PASSIVE_PROVIDER.equals(p)) continue;
                        if (lm.isProviderEnabled(p) && !regProviders.contains(p)) { need = true; break; }
                    }
                } catch (Throwable ignored) {}
                if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                        && !regProviders.contains(LocationManager.GPS_PROVIDER)) need = true;
                if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
                        && !regProviders.contains(LocationManager.NETWORK_PROVIDER)) need = true;
            }
            if (need) {
                rebindLocation();
                injectAgps();
                // 有的芯片补注册后仍需再灌一次星历
                ui.postDelayed(new Runnable() {
                    @Override public void run() { try { if (locating) injectAgps(); } catch (Throwable ignored) {} }
                }, 3000);
            }
        } catch (Throwable ignored) {}
    }

    /** 用单调时钟判断定位是否新鲜（<=15s），避免无网山区墙钟偏差导致误丢点 */
    private static boolean isFreshFix(Location loc) {
        if (loc == null) return false;
        try {
            long ageMs = (Build.VERSION.SDK_INT >= 17 && loc.getElapsedRealtimeNanos() > 0)
                    ? (SystemClock.elapsedRealtimeNanos() - loc.getElapsedRealtimeNanos()) / 1000000L
                    : (System.currentTimeMillis() - loc.getTime());
            return ageMs <= 15000L && ageMs >= -5000L;
        } catch (Throwable t) {
            return true;
        }
    }

    /** Provider 优先级与精度门限：GPS 正常出点时屏蔽网络/基站定位（防 GCJ-02/基站跳变抽风），并按时间戳去重 */
    private synchronized boolean shouldAcceptLiveFix(Location loc) {
        if (loc == null) return false;
        long t = loc.getTime();
        boolean isGps = LocationManager.GPS_PROVIDER.equals(loc.getProvider());
        float acc = loc.hasAccuracy() ? loc.getAccuracy() : 0f;
        long nowMono = SystemClock.elapsedRealtime();

        if (isGps) {
            // 丢弃极差精度（>65m）的冷启动漂移点（若还从未定出过位则放行首帧）
            if (acc > 65f && !Double.isNaN(lastFixLat)) return false;
            lastGpsFixElapsedMs = nowMono;
        } else {
            // GPS 近 15 秒内有有效点：忽略网络/fused 定位，避免双流来回拉扯
            if (lastGpsFixElapsedMs > 0 && nowMono - lastGpsFixElapsedMs < 15000L) return false;
            // 粗劣基站点（>80m）若已有位置则忽略
            if (acc > 80f && !Double.isNaN(lastFixLat)) return false;
        }

        // 双监听（Activity + RecService）同一物理点或乱序旧点去重
        if (t > 0 && lastPushedLocTime > 0 && t <= lastPushedLocTime) return false;
        if (t > 0) lastPushedLocTime = t;
        return true;
    }

    private void pushLocation(Location loc) { pushLocation(loc, false); }

    private void pushLocation(Location loc, boolean cached) {
        if (loc == null) return;
        try {
            if (!cached && !shouldAcceptLiveFix(loc)) return;
            if (!cached) {
                // 持久化：下次冷启动/重启手机也能秒回
                savePersistedLocation(loc);
            }
            // 锁屏常驻通知要用：记下最近一次定位（时间/距离/海拔/经纬度全部由原生自己算）
            lastFixLat = loc.getLatitude();
            lastFixLng = loc.getLongitude();
            lastFixAlt = loc.hasAltitude() ? loc.getAltitude() : Double.NaN;
            // 蓝牙组队：位置变了就重播广播 —— 原生直接做，不依赖 JS（后台 JS 定时器会被节流）
            try {
                broadcastLocation(loc.getLongitude(), loc.getLatitude(),
                        loc.hasBearing() ? loc.getBearing() : myHeading);
            } catch (Throwable ignored) {}
            // 记录中且在后台：原生再缓存一份作兜底（JS 万一被系统冻结，回前台靠它补录）。
            if (!cached && recActive && (!appForeground) && !recPausedNow) {
                collectBgFix(loc);
            }
            // 后台脉冲：让 JS 立刻发一次位置/实时轨迹（evaluateJavascript 不受后台定时器节流影响）
            if (!cached && !appForeground) { try { bgPulse(); } catch (Throwable ignored) {} }
            JSONObject o = new JSONObject();
            o.put("lat", loc.getLatitude());
            o.put("lng", loc.getLongitude());
            o.put("acc", loc.hasAccuracy() ? loc.getAccuracy() : 0);
            double sp = loc.hasSpeed() ? loc.getSpeed() : 0;
            o.put("speed", sp);
            o.put("sp", sp);
            o.put("bearing", loc.hasBearing() ? loc.getBearing() : -1);
            // 网络定位不带海拔 → 用上次 GPS 海拔垫上（JS 会再用 DEM 精修）
            double alt = 0;
            boolean altFromGps = false;
            if (loc.hasAltitude()) { alt = loc.getAltitude(); altFromGps = true; }
            else {
                try {
                    String a = prefs.getString(PREF_LAST_ALT, "");
                    if (a != null && !a.isEmpty()) alt = Double.parseDouble(a);
                } catch (Throwable ignored) {}
            }
            o.put("alt", alt);
            o.put("altGps", altFromGps);
            o.put("t", loc.getTime());
            o.put("gpsFix", LocationManager.GPS_PROVIDER.equals(loc.getProvider()));
            o.put("provider", loc.getProvider() == null ? "" : loc.getProvider());
            if (cached) o.put("cached", true);
            callJs("window.__onLocation && window.__onLocation(" + o.toString() + ")");
            if (!Double.isNaN(myLat)) return; // 仅第一次刷新时回写（避免覆盖更精确的值）
            myLat = loc.getLatitude(); myLng = loc.getLongitude();
        } catch (Throwable ignored) {}
    }

    /* ================= 轨迹记录：后台补录 + 权威快照 ================= */

    /** RecService 前台服务里的独立定位回调（锁屏后 Activity 监听被杀也能继续采点） */
    public static void onServiceFix(Location loc) {
        try {
            AndroidBridge live = sLive;
            if (live == null) return;
            if (!appForeground) {
                // 锁屏/后台：服务监听作为主力，走完整推送（含 provider 仲裁、去重与后台缓存）
                live.pushLocation(loc, false);
            } else if (SystemClock.elapsedRealtime() - live.lastLocListenerAt > 6000L) {
                // 前台仅当 Activity 监听超过 6 秒无回调时才由服务兜底，不再污染 bgFixes
                live.pushLocation(loc, false);
            }
        } catch (Throwable ignored) {}
    }

    /** 后台采集一个定位点（紧凑字符串，省内存） */
    private void collectBgFix(Location loc) { collectBgFix(loc, false); }

    private synchronized void collectBgFix(Location loc, boolean fromService) {
        try {
            if (loc == null) return;
            boolean isGps = LocationManager.GPS_PROVIDER.equals(loc.getProvider());
            float acc = loc.hasAccuracy() ? loc.getAccuracy() : 0f;
            if (!isGps && acc > 50f) return;
            if (isGps && acc > 65f) return;
            long t = loc.getTime();
            // 严格单调时间戳去重：避免双监听或乱序点造成重复/时间倒退
            if (t > 0 && lastBgFixTime > 0 && t <= lastBgFixTime) return;
            if (!bgFixes.isEmpty()) {
                String last = bgFixes.get(bgFixes.size() - 1);
                int i = last.lastIndexOf(',');
                if (i > 0) {
                    try {
                        long prevT = Long.parseLong(last.substring(i + 1));
                        if (t <= prevT) return;
                    } catch (Throwable ignored) {}
                }
            }
            if (t > 0) lastBgFixTime = t;
            // 后台时 JS 收不到定位，里程只能在这里自己累加，否则浮窗数字一直是切出去之前那个值
            double la = loc.getLatitude(), ln = loc.getLongitude();
            if (!Double.isNaN(bgLastLat)) {
                float[] res = new float[1];
                Location.distanceBetween(bgLastLat, bgLastLng, la, ln, res);
                float d = res[0];
                if (d >= 1.5f && d < 200f) {       // 抖动和 GPS 跳点不算里程
                    recDistM += d;
                    recSubText = fmtDist(recDistM);
                    syncOverlayText();
                }
            }
            bgLastLat = la; bgLastLng = ln;
            if (bgFixes.size() >= BG_FIX_MAX) {
                // 一次丢掉最老的 1000 条，避免每条都做一次 O(n) 的 remove(0)
                try { bgFixes.subList(0, 1000).clear(); } catch (Throwable ignored) {}
            }
            bgFixes.add(loc.getLatitude() + "," + loc.getLongitude() + ","
                    + (loc.hasAltitude() ? loc.getAltitude() : 0) + ","
                    + (loc.hasSpeed() ? loc.getSpeed() : 0) + ","
                    + (loc.hasAccuracy() ? loc.getAccuracy() : 0) + ","
                    + t);
            if (++bgFixDirty >= 5) {   /* 5 点就落盘，锁屏被杀丢更少 */
                bgFixDirty = 0;
                persistBgFixes(false);
            }
        } catch (Throwable ignored) {}
    }

    private void persistBgFixes(boolean sync) {
        try {
            StringBuilder b = new StringBuilder();
            for (String s : bgFixes) {
                if (b.length() > 0) b.append(';');
                b.append(s);
            }
            SharedPreferences.Editor e = prefs.edit().putString(PREF_REC_FIXES, b.toString());
            if (sync) e.commit(); else e.apply();
        } catch (Throwable ignored) {}
    }

    /** 记录开关：开始/继续记录时 true（同时拉起前台服务），暂停或结束 false（清空后台缓存） */
    @JavascriptInterface
    public void setRecActive(boolean on) {
        recActive = on;
        if (on) {
            startRecService();
        } else {
            stopRecService();
            bgFixes.clear();
            bgFixDirty = 0;
            lastBgFixTime = 0L;
            persistBgFixes(true);
        }
        syncOverlay();
    }

    /** JS 每几秒推一次已记录时间/距离，刷新常驻通知副标题（锁屏可见） */
    @JavascriptInterface
    public void updateRecNotif(String line) {
        try {
            if (!recActive) return;
            RecService.updateLine(ctx, line == null ? "" : line);
        } catch (Throwable ignored) {}
    }

    /**
     * JS 每几秒推一次锁屏媒体通知的内容：
     * 标题（已记录时间/距离）+ 正文（海拔/经纬度）+ 是否暂停（按钮和播放状态跟着变）。
     */
    @JavascriptInterface
    public void updateRecNotifEx(String title, String text, boolean paused) {
        try {
            if (!recActive) return;
            RecService.updateEx(ctx, title, text, paused);
        } catch (Throwable ignored) {}
    }

    /** 锁屏 / 通知栏上的按钮（暂停、继续、结束记录）回调到 JS 侧的 window.__recCtl */
    public static void onNotifControl(String cmd) {
        try {
            final AndroidBridge live = sLive;
            if (live == null || live.wv == null || cmd == null) return;
            final String js = "try{window.__recCtl&&window.__recCtl('" + cmd + "')}catch(e){}";
            live.wv.post(new Runnable() {
                @Override public void run() {
                    try { live.wv.evaluateJavascript(js, null); } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}
    }

    /** 真实屏幕尺寸（含状态栏/导航栏），给海报「全屏」比例用；WebView 的 innerHeight 是不准的 */
    @JavascriptInterface
    public String screenSize() {
        try {
            android.view.WindowManager wm = (android.view.WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return "";
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Rect r = wm.getCurrentWindowMetrics().getBounds();
                return r.width() + "x" + r.height();
            }
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(dm);
            return dm.widthPixels + "x" + dm.heightPixels;
        } catch (Throwable t) {
            return "";
        }
    }

    /** JS 侧用：当前是否处于「记录中」 */
    public boolean isRecActive() { return recActive; }

    /** Activity 销毁但还在记录：只把后台点落盘，不停服务、不移除定位监听 */
    public void persistOnly() { persistBgFixes(true); }

    private void startRecService() {
        try {
            Intent i = new Intent(ctx, RecService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Throwable ignored) {}
    }

    private void stopRecService() {
        try { ctx.stopService(new Intent(ctx, RecService.class)); } catch (Throwable ignored) {}
    }

    /** 互联网组队保持服务：锁屏后保持 WebView 后台运行，MQTT 不断连 */
    @JavascriptInterface
    public void setNetKeep(boolean on) {
        try {
            if (on) {
                Intent i = new Intent(ctx, NetKeepService.class);
                if (android.os.Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
                else ctx.startService(i);
            } else {
                ctx.stopService(new Intent(ctx, NetKeepService.class));
            }
        } catch (Throwable ignored) {}
    }

    /** Activity 销毁（返回键退出）时调用：停定位、停服务、把后台点落盘，但保留记录状态供下次恢复 */
    public void shutdownTracking() {
        try {
            if (lm != null && locListener != null) lm.removeUpdates(locListener);
        } catch (Throwable ignored) {}
        locating = false;
        stopRecService();
        persistBgFixes(true);
        recSession = false;
        syncOverlay();
    }

    /** 前后台切换（MainActivity 回调） */
    @JavascriptInterface
    public void setAppForeground(boolean f) {
        // 已经被新实例接管的旧 bridge 不再改全局前台状态：
        // 否则「边缘返回退出 → 重新进入」时，旧实例迟到的 onPause 会把刚设好的 true 冲成 false，
        // 浮窗就又弹回来了
        if (sLive != null && sLive != this) return;
        if (f && !appForeground) persistBgFixes(false);
        appForeground = f;
        // 告诉 JS 前后台状态：后台期间加点不再每点写盘（原生有缓存兜底），省得拖慢后台上报
        try { callJs("try{window.__appFg=" + (f ? "true" : "false") + "}catch(e){}"); } catch (Throwable ignored) {}
        syncOverlay();
    }

    /* ================= 桌面记录浮窗 ================= */

    /** 设置里「桌面记录浮窗」开关：关掉立刻收起（正在显示的话） */
    @JavascriptInterface
    public void setOverlayEnabled(boolean on) {
        if (overlayEnabled == on) return;
        overlayEnabled = on;
        syncOverlay();
    }

    /** 是否已获得「显示在其他应用上层」权限 */
    @JavascriptInterface
    public boolean overlayAllowed() {
        return RecOverlay.canDraw(ctx);
    }

    /** 跳系统设置页申请悬浮窗权限 */
    @JavascriptInterface
    public void overlayRequestPermission() {
        RecOverlay.requestPermission(ctx);
    }

    /**
     * JS 每秒推一次记录状态。计时由原生自己 tick，所以 WebView 被后台限流时时间照样走；
     * session=false 表示这次记录已经结束（暂停不算结束），桌面浮窗立即收起。
     */
    @JavascriptInterface
    public void recOverlay(long elapsedMs, boolean paused, boolean session, String sub, double distM) {
        recElapsedMs = Math.max(0, elapsedMs);
        recPausedNow = paused;
        recDistM = Math.max(0, distM);
        // 计时基准：JS 推一次值 + 收到时刻，之后由原生自己走（后台 JS 定时器被节流也不影响通知和浮窗）
        recBaseElapsed = recElapsedMs;
        recBaseAt = SystemClock.elapsedRealtime();
        if (!session) { bgLastLat = Double.NaN; bgLastLng = Double.NaN; }
        recSession = session;
        recSubText = session ? fmtDist(recDistM) : (sub == null ? "" : sub);
        syncOverlay();
    }

    /* ===== 锁屏常驻通知的内容：完全由原生算，不依赖 JS 定时器 =====
       WebView 的 JS 定时器在后台/锁屏会被系统节流，靠 JS 推内容的话锁屏上就是"卡在一个时间不动"。 */
    private static long recBaseElapsed = 0, recBaseAt = 0;
    private static double lastFixLat = Double.NaN, lastFixLng = Double.NaN, lastFixAlt = Double.NaN;
    /** JS 推上来的 DEM（地形）海拔：锁屏通知优先用它，和 App 内显示保持一致 */
    private static double jsAlt = Double.NaN;
    private static long jsAltAt = 0;

    /** JS 侧算好的海拔（DEM 优先）同步给原生，锁屏通知用同一个值 */
    @JavascriptInterface
    public void setNotifAlt(double alt) {
        try {
            if (alt > 0 && !Double.isNaN(alt) && !Double.isInfinite(alt)) {
                jsAlt = alt;
                jsAltAt = System.currentTimeMillis();
            }
        } catch (Throwable ignored) {}
    }

    public static boolean isRecPaused() { return recPausedNow; }

    /** 已记录用时（毫秒）：基准值 + 基准之后走过的时间，暂停时不走 */
    public static long currentRecElapsed() {
        long el = recBaseElapsed;
        if (!recPausedNow) el += Math.max(0, SystemClock.elapsedRealtime() - recBaseAt);
        return Math.max(0, el);
    }

    /** 通知标题：已记录时间 · 距离 */
    public static String notifTitle() {
        long s = currentRecElapsed() / 1000;
        long h = s / 3600, m = (s % 3600) / 60, ss = s % 60;
        String hms = String.format(java.util.Locale.US, "%02d:%02d:%02d", h, m, ss);
        return (recPausedNow ? "已暂停 · " : "轨迹记录 · ") + hms + " · " + fmtDist(recDistM);
    }

    /** 通知正文：海拔 · 经纬度（海拔优先用 JS 算好的 DEM 值，其次最近一次 GPS 定位） */
    public static String notifText() {
        double a = lastFixAlt;
        if (!Double.isNaN(jsAlt) && System.currentTimeMillis() - jsAltAt < 10 * 60 * 1000L) a = jsAlt;
        String alt = Double.isNaN(a) ? "—" : Math.round(a) + " m";
        String ll = "—";
        if (!Double.isNaN(lastFixLat) && !Double.isNaN(lastFixLng)) {
            ll = String.format(java.util.Locale.US, "%.4f°%s %.4f°%s",
                    Math.abs(lastFixLat), lastFixLat >= 0 ? "N" : "S",
                    Math.abs(lastFixLng), lastFixLng >= 0 ? "E" : "W");
        }
        return "海拔 " + alt + " · " + ll;
    }

    /**
     * 后台脉冲：主动让 JS 立刻发一次位置和实时轨迹。
     * 后台 JS 的 setInterval 会被系统节流（几十秒甚至一分钟才跑一次），
     * 但 evaluateJavascript 是立刻执行的，所以由原生定时来"踢"一脚。
     */
    public static void bgPulse() {
        try {
            AndroidBridge live = sLive;
            if (live == null) return;
            live.callJs("try{window.__bgPulse&&window.__bgPulse()}catch(e){}");
        } catch (Throwable ignored) {}
    }

    /** 和 JS 的 fmtLen 保持一致 */
    private static String fmtDist(double m) {
        if (m < 1000) return Math.round(m) + " m";
        return String.format(java.util.Locale.US, "%.2f km", m / 1000.0);
    }

    private static double recDistM = 0;
    private static double bgLastLat = Double.NaN, bgLastLng = Double.NaN;

    private void syncOverlay() {
        try {
            ui.post(new Runnable() {
                @Override public void run() {
                    try { syncOverlayUi(); } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}
    }

    private final Runnable overlayShowTask = new Runnable() {
        @Override public void run() {
            try {
                if (!overlayEnabled || !recSession || appForeground || !RecOverlay.canDraw(ctx)) return;
                if (overlay == null) {
                    overlay = new RecOverlay(ctx);   // 静态：重建后仍是同一个窗口
                    overlay.setQuickNoteListener(new RecOverlay.QuickNoteListener() {
                        private void runJs(final String js) {
                            // 用 sLive 的当前 WebView：Activity 重建后旧 wv 已 destroy，不能再用捕获的引用
                            final WebView cur = (sLive != null) ? sLive.wv : wv;
                            if (cur == null) return;
                            try {
                                cur.post(new Runnable() {
                                    @Override public void run() {
                                        try { cur.evaluateJavascript(js, null); } catch (Throwable ignored) {}
                                    }
                                });
                            } catch (Throwable ignored) {}
                        }
                        @Override public void onQuickNote() {
                            // 只走 arm（内部去重 + 就绪轮询）；再直调 __quickNote 会弹第二个框
                            runJs("try{window.__quickNoteArm&&window.__quickNoteArm()}catch(e){}");
                        }
                        @Override public void onQuickNoteSave(final String text) {
                            String q = org.json.JSONObject.quote(text == null ? "" : text);
                            runJs("try{window.__quickNoteSave&&window.__quickNoteSave(" + q + ")}catch(e){}");
                        }
                    });
                }
                overlay.setState(recElapsedMs, recPausedNow, recSubText);
                overlay.show();
            } catch (Throwable ignored) {}
        }
    };

    private void syncOverlayText() {
        try {
            ui.post(new Runnable() {
                @Override public void run() {
                    try {
                        if (overlay != null && !appForeground && recSession) {
                            overlay.setState(recElapsedMs, recPausedNow, recSubText);
                            overlay.show();
                        }
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}
    }

    private void syncOverlayUi() {
        boolean want = overlayEnabled && recSession && !appForeground && RecOverlay.canDraw(ctx);
        if (!want) {
            ui.removeCallbacks(overlayShowTask);
            staticHideOverlay();     // 静态方法：不管哪个实例在跑，都关掉同一个窗口
            return;
        }
        // 稍等 380ms 再弹：可能只是打开了相册 / 系统设置这种临时跳转，回到 App 就不弹了
        ui.removeCallbacks(overlayShowTask);
        ui.postDelayed(overlayShowTask, 380);
    }

    /** 任何实例都能安全收起浮窗（Activity 重建后旧实例也要能关掉它） */
    private static void staticHideOverlay() {
        try {
            if (overlay != null) overlay.hide();
        } catch (Throwable ignored) {}
    }

    /** 定位看门狗：强制重启 LocationManager 监听（系统偶发静默移除监听器时用） */
    @JavascriptInterface
    public void restartLocation() {
        try {
            if (lm != null && locListener != null) lm.removeUpdates(locListener);
        } catch (Throwable ignored) {}
        locListener = null;
        locating = false;
        startLocation();
    }

    /** JS 侧路况记录框已弹出：清掉浮窗待办，避免之后打开 App 又弹一次 */
    @JavascriptInterface
    public void quickNoteDone() {
        try { QuickNoteArm.clear(ctx); } catch (Throwable ignored) {}
    }

    /** 取走后台期间采集的点，格式：lat,lng,alt,sp,acc,t;lat,lng,... */
    @JavascriptInterface
    public String takeBgFixes() {
        try {
            if (bgFixes.isEmpty()) return "";
            StringBuilder b = new StringBuilder();
            for (String s : bgFixes) {
                if (b.length() > 0) b.append(';');
                b.append(s);
            }
            bgFixes.clear();
            bgFixDirty = 0;
            persistBgFixes(true);
            return b.toString();
        } catch (Throwable t) { return ""; }
    }

    /** 保存进行中的轨迹快照（JSON），同步落盘，进程被杀也不丢 */
    @JavascriptInterface
    public void saveRecState(String json) {
        try {
            prefs.edit().putString(PREF_REC_STATE, json == null ? "" : json).commit();
        } catch (Throwable ignored) {}
    }

    @JavascriptInterface
    public String loadRecState() {
        try {
            return prefs.getString(PREF_REC_STATE, "");
        } catch (Throwable t) { return ""; }
    }

    /** 状态栏 / 导航栏高度（dp），给网页留出安全边距：地图铺到通知栏下面，但内容不钻进去 */
    @JavascriptInterface
    public String insets() {
        try {
            float d = ctx.getResources().getDisplayMetrics().density;
            int top = 0, bottom = 0;
            if (ctx instanceof Activity) {
                View dv = ((Activity) ctx).getWindow().getDecorView();
                WindowInsets wi = dv.getRootWindowInsets();
                if (wi != null) {
                    if (Build.VERSION.SDK_INT >= 30) {
                        // 分别取状态栏和导航栏的 inset（不混在一起），导航栏用手势条真实高度
                        android.graphics.Insets st = wi.getInsets(WindowInsets.Type.statusBars());
                        android.graphics.Insets nb = wi.getInsets(WindowInsets.Type.navigationBars());
                        top = st.top;
                        bottom = nb.bottom;
                    } else {
                        top = wi.getSystemWindowInsetTop();
                        bottom = wi.getSystemWindowInsetBottom();
                    }
                }
            }
            // 兜底：inset 拿不到（setDecorFitsSystemWindows(false) 下某些 ROM 会报 0）时才读系统资源。
            // 但手势导航手机的 navigation_bar_height 是三键高度，会偏大——所以这里钳到合理上限，
            // 且优先信任真实 inset；只有真实 inset 确实为 0 才用资源值。
            if (top <= 0) {
                int id = ctx.getResources().getIdentifier("status_bar_height", "dimen", "android");
                if (id > 0) top = ctx.getResources().getDimensionPixelSize(id);
            }
            if (bottom <= 0) {
                // 手势导航条实际约 24dp；三键约 48dp。资源里拿的是三键值，这里不盲目用，
                // 只在"完全拿不到 inset"时才兜底，并且取一个偏保守的值避免底部内容被压。
                int id = ctx.getResources().getIdentifier("navigation_bar_height", "dimen", "android");
                if (id > 0) bottom = ctx.getResources().getDimensionPixelSize(id);
            }
            return (top / d) + "," + (bottom / d);
        } catch (Throwable t) { return "0,0"; }
    }

    /** 浅色主题下把状态栏图标改成深色（深色文字），否则卫星图上白图标看不清 */
    @JavascriptInterface
    public void setLightBars(final boolean light) {
        try {
            if (!(ctx instanceof Activity)) return;
            if (Build.VERSION.SDK_INT >= 30) {
                android.view.WindowInsetsController c = ((Activity) ctx).getWindow().getInsetsController();
                if (c != null) {
                    int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS;
                    c.setSystemBarsAppearance(light ? mask : 0, mask);
                }
            } else {
                View dv = ((Activity) ctx).getWindow().getDecorView();
                int f = dv.getSystemUiVisibility();
                dv.setSystemUiVisibility(light ? (f | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR) : (f & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR));
            }
        } catch (Throwable ignored) {}
    }

    @JavascriptInterface
    public String getAppVersion() {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Throwable t) { return "1.0"; }
    }

    /** 设置项原生备份（localStorage 被清也能恢复） */
    @JavascriptInterface
    public void saveSettings(String json) {
        try {
            prefs.edit().putString("settings_json", json == null ? "" : json).apply();
        } catch (Throwable ignored) {}
    }

    @JavascriptInterface
    public String loadSettings() {
        try {
            return prefs.getString("settings_json", "");
        } catch (Throwable t) { return ""; }
    }

    @JavascriptInterface
    public String getGeoState() {
        try {
            if (lm == null) return "unsupported";
            if (!hasLocationPermission()) return "denied";
            boolean gps = lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
            boolean net = lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
            if (!gps && !net) return "off";
            return "on";
        } catch (Throwable t) { return "error"; }
    }

    @JavascriptInterface
    public boolean isBtOn() {
        try { return adapter != null && adapter.isEnabled(); } catch (Throwable t) { return false; }
    }

    /** 手动刷新：蓝牙/GPS 在系统开关里被改过也能立即同步 */
    @JavascriptInterface
    public void refreshStates() {
        try {
            boolean on = adapter != null && adapter.isEnabled();
            callJs("window.__onBtState && window.__onBtState(" + on + ")");
            if (on && networkingEnabled) {
                if (gattServer == null) { try { startGattServer(); } catch (Throwable ignored) {} }
                if (!scanning) { try { startScanning(); } catch (Throwable ignored) {} }
                if (!advertising) restartAdvertising();
            }
        } catch (Throwable ignored) {}
        refreshGeoState();
        startLocation();
    }

    private void geoState(String s) {
        if (s == null || s.equals(lastGeoState)) return;
        lastGeoState = s;
        callJs("window.__onGeoState && window.__onGeoState('" + s + "')");
    }

    private void refreshGeoState() {
        try {
            String s = getGeoState();
            geoState(s);
            if ("on".equals(s)) {
                if (!locating) startLocation();
                ensureProviders();   // GPS 中途打开 / provider 掉线 → 立刻补注册
            }
        } catch (Throwable ignored) {}
    }

    /* 监听系统蓝牙开关 + 每 3 秒检查 GPS 开关，状态即时同步到界面 */
    private void startStateWatch() {
        try {
            btReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    int st = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
                    boolean on = st == BluetoothAdapter.STATE_ON;
                    if (!on) { // 蓝牙被关：丢弃旧的 advertiser/scanner 实例，下次重新获取
                        advertising = false; scanning = false; advertiser = null; scanner = null;
                    }
                    callJs("window.__onBtState && window.__onBtState(" + on + ")");
                    if (on && networkingEnabled) {
                        ui.postDelayed(new Runnable() { @Override public void run() { setNetworking(true); } }, 800);
                    }
                }
            };
            ctx.registerReceiver(btReceiver, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
        } catch (Throwable ignored) {}
        try {
            locReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    // 系统位置开关 / GPS 开关变化：延迟一拍等 provider 状态稳定后补注册
                    ui.postDelayed(new Runnable() {
                        @Override public void run() {
                            try { refreshGeoState(); } catch (Throwable ignored) {}
                            try { ensureProviders(); } catch (Throwable ignored) {}
                        }
                    }, 400);
                }
            };
            ctx.registerReceiver(locReceiver, new IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION));
        } catch (Throwable ignored) {}
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                refreshGeoState();
                try { ensureProviders(); } catch (Throwable ignored) {}
                try { callJs("window.__onBtState && window.__onBtState(" + (adapter != null && adapter.isEnabled()) + ")"); } catch (Throwable ignored) {}
                ui.postDelayed(this, 3000);
            }
        }, 3000);
    }

    /** 触感反馈：pattern 形如 "60" 或 "0,400,200,400,200,600"（毫秒，逗号分隔） */
    @JavascriptInterface
    public boolean vibrate(String pattern) {
        try {
            long[] pat = parseVibPattern(pattern);
            if (pat == null || pat.length == 0) return false;
            android.os.Vibrator v;
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                android.os.VibratorManager vm = (android.os.VibratorManager) ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                v = vm != null ? vm.getDefaultVibrator() : null;
            } else {
                v = (android.os.Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (v == null || !v.hasVibrator()) return false;
            if (pat.length == 1) {
                long ms = Math.max(30L, pat[0]);
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    // 固定用最大振幅：部分机型 DEFAULT_AMPLITUDE 会被系统"触感强度"压到几乎感觉不到
                    v.vibrate(android.os.VibrationEffect.createOneShot(ms, 255));
                } else {
                    v.vibrate(ms);
                }
            } else {
                long[] p = pat;
                if (pat[0] != 0) {   // 非 "0,..." 开头的波形必须补一个前导 0（表示立即开始）
                    p = new long[pat.length + 1];
                    System.arraycopy(pat, 0, p, 1, pat.length);
                }
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    v.vibrate(android.os.VibrationEffect.createWaveform(p, -1));
                } else {
                    v.vibrate(p, -1);
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private long[] parseVibPattern(String s) {
        try {
            if (s == null) return null;
            s = s.trim();
            if (s.isEmpty()) return null;
            String[] parts = s.split(",");
            long[] out = new long[parts.length];
            for (int i = 0; i < parts.length; i++) {
                String t = parts[i].trim();
                out[i] = t.isEmpty() ? 0L : Math.max(0L, Long.parseLong(t));
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 异步下载一张网络图片（等高线 DEM 瓦片 / 导入两步路 KMZ 时把远程照片转存本地），
     *  结果回调 window.__onImg(token, base64) */
    @JavascriptInterface
    public void fetchImage(final String url, final String token) {
        if (url == null || token == null) return;
        fetchPool.execute(new Runnable() {
            @Override public void run() {
                String b64 = "";
                long t0 = System.currentTimeMillis(), tHead = 0L;
                int code = 0, got = 0;
                try {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                    c.setConnectTimeout(10000);
                    c.setReadTimeout(25000);   // 慢网一块瓦片可能要十几秒，别提前掐断重下
                    c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36");
                    // 不要手动设 "Connection: keep-alive"！Android 的 HttpURLConnection 底层是 OkHttp，
                    // 显式设置 Connection 头会让它放弃自己的连接池，结果每张瓦片都重新 DNS+TCP+TLS 握手
                    // （国内到 AWS 握手 1~2 秒，比传输还贵）—— 这是"在线等高线比老版本慢"的直接原因。
                    c.setInstanceFollowRedirects(true);
                    code = c.getResponseCode();
                    tHead = System.currentTimeMillis() - t0;
                    if (code >= 200 && code < 300) {
                        java.io.InputStream is = c.getInputStream();
                        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                        byte[] buf = new byte[16384];
                        int n, total = 0;
                        while ((n = is.read(buf)) > 0) {
                            total += n;
                            if (total > 8 * 1024 * 1024) break;
                            bo.write(buf, 0, n);
                        }
                        is.close();
                        got = total;
                        byte[] data = bo.toByteArray();
                        if (data.length > 300) b64 = android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP);
                    }
                    // 不调 disconnect()：连接回 OkHttp 池子，下一张同域名的瓦片直接复用，不用重新握手
                } catch (Throwable ignored) {}
                try {
                    long all = System.currentTimeMillis() - t0;
                    if (all > 1500 || code != 200) {
                        android.util.Log.i("HGDL", "fetchImage " + url.replace("https://", "").split("/")[0]
                                + " code=" + code + " head=" + tHead + "ms all=" + all + "ms net=" + got + "B");
                    }
                } catch (Throwable ignored) {}
                final String out = b64;
                ui.post(new Runnable() {
                    @Override public void run() {
                        try {
                            org.json.JSONObject o = new org.json.JSONObject();
                            o.put("t", token);
                            o.put("b", out);
                            callJs("window.__onImg && window.__onImg(" + o.toString() + ")");
                        } catch (Throwable ignored) {}
                    }
                });
            }
        });
    }

    /** 分享文本（轨迹分享码等） */
    @JavascriptInterface
    public void shareText(String title, String text) {
        try {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_SUBJECT, title == null ? "Hikers Go" : title);
            i.putExtra(Intent.EXTRA_TEXT, text == null ? "" : text);
            Intent chooser = Intent.createChooser(i, "分享");
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(chooser);
        } catch (Throwable ignored) {}
    }

    /** 导出轨迹文件（GPX）：交给 Activity 走系统「保存到文件」并分享 */
    @JavascriptInterface
    public void exportTrackFile(String filename, String mime, String content) {
        try {
            if (ctx instanceof MainActivity) {
                ((MainActivity) ctx).exportTextFile(filename, mime, content);
            }
        } catch (Throwable ignored) {}
    }

    /* ===== 导出位置（设置里选文件夹） ===== */
    @JavascriptInterface
    public String getExportDirName() {
        try { if (ctx instanceof MainActivity) return ((MainActivity) ctx).getExportDirName(); } catch (Throwable ignored) {}
        return "";
    }

    @JavascriptInterface
    public void pickExportDir() {
        try { if (ctx instanceof MainActivity) ((MainActivity) ctx).pickExportDir(); } catch (Throwable ignored) {}
    }

    @JavascriptInterface
    public void clearExportDir() {
        try { if (ctx instanceof MainActivity) ((MainActivity) ctx).clearExportDir(); } catch (Throwable ignored) {}
    }

    /** 导出二进制文件（轨迹海报 PNG / KMZ 等） */
    @JavascriptInterface
    public void exportBinaryFile(String filename, String mime, String base64) {
        try {
            if (ctx instanceof MainActivity) {
                ((MainActivity) ctx).exportBinaryFile(filename, mime, base64);
            }
        } catch (Throwable ignored) {}
    }

    @JavascriptInterface
    public void openExternal(String url) {
        try { if (ctx instanceof MainActivity) ((MainActivity) ctx).openExternal(url); } catch (Throwable ignored) {}
    }

    /* ===== 后台采集自检 ===== */
    @JavascriptInterface
    public String bgDiag() {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            boolean fine = ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
            boolean bg;
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                bg = ctx.checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED;
            } else bg = fine;
            boolean notif = true;
            if (android.os.Build.VERSION.SDK_INT >= 24) {
                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                notif = nm != null && nm.areNotificationsEnabled();
            }
            boolean batt = true;
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                batt = pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
            }
            int n = bgFixes.size();
            String last = "";
            if (n > 0) {
                String s = bgFixes.get(n - 1);
                int k = s.lastIndexOf(',');
                if (k > 0) last = s.substring(k + 1);
            }
            o.put("fine", fine);
            o.put("bg", bg);
            o.put("notif", notif);
            o.put("batt", batt);
            o.put("svc", RecService.RUNNING);
            o.put("rec", recActive);
            o.put("fg", appForeground);
            o.put("n", n);
            o.put("last", last);
        } catch (Throwable ignored) {}
        return o.toString();
    }

    @JavascriptInterface
    public void requestIgnoreBatteryOpt() {
        try { if (ctx instanceof MainActivity) ((MainActivity) ctx).requestIgnoreBatteryOpt(); } catch (Throwable ignored) {}
    }

    /* ===== 本机自动备份（卸载重装后可恢复） ===== */    /* ===== 本机自动备份（卸载重装后可恢复） ===== */
    @JavascriptInterface
    public String backupSave(String name, String base64) {
        try {
            if (ctx instanceof MainActivity) return ((MainActivity) ctx).backupSave(name, base64);
        } catch (Throwable ignored) {}
        return "";
    }

    @JavascriptInterface
    public boolean backupOpen(String name) {
        try { return ctx instanceof MainActivity && ((MainActivity) ctx).backupOpen(name); } catch (Throwable t) { return false; }
    }

    @JavascriptInterface
    public boolean backupWriteChunk(String base64) {
        try { return ctx instanceof MainActivity && ((MainActivity) ctx).backupWriteChunk(base64); } catch (Throwable t) { return false; }
    }

    @JavascriptInterface
    public boolean backupClose() {
        try { return ctx instanceof MainActivity && ((MainActivity) ctx).backupClose(); } catch (Throwable t) { return false; }
    }

    @JavascriptInterface
    public String backupOpenRead(String uri) {
        try { return ctx instanceof MainActivity ? ((MainActivity) ctx).backupOpenRead(uri) : ""; } catch (Throwable t) { return ""; }
    }

    @JavascriptInterface
    public String backupReadChunk() {
        try { return ctx instanceof MainActivity ? ((MainActivity) ctx).backupReadChunk() : null; } catch (Throwable t) { return null; }
    }

    @JavascriptInterface
    public String backupList() {
        try {
            if (ctx instanceof MainActivity) return ((MainActivity) ctx).backupList();
        } catch (Throwable ignored) {}
        return "[]";
    }

    /** 是否已授予「所有文件访问」（识别被改名的 .bin 备份需要） */
    @JavascriptInterface
    public boolean allFilesGranted() {
        try { return !(ctx instanceof MainActivity) || ((MainActivity) ctx).allFilesGranted(); } catch (Throwable t) { return true; }
    }

    /** 引导用户去系统设置开「所有文件访问」 */
    @JavascriptInterface
    public void requestAllFilesAccess() {
        try { if (ctx instanceof MainActivity) ((MainActivity) ctx).requestAllFilesAccess(); } catch (Throwable ignored) {}
    }

    @JavascriptInterface
    public String backupRead(String uri) {
        try {
            if (ctx instanceof MainActivity) return ((MainActivity) ctx).backupRead(uri);
        } catch (Throwable ignored) {}
        return "";
    }

    /** 把导出的轨迹文件（KMZ / GPX）直接交给两步路导入，不经过它的文件选择框 */
    @JavascriptInterface
    public void openWithApp(String filename, String mime, String base64) {
        try {
            if (ctx instanceof MainActivity) {
                byte[] b = android.util.Base64.decode(base64 == null ? "" : base64, android.util.Base64.DEFAULT);
                ((MainActivity) ctx).openWithApp(filename, mime, b);
            }
        } catch (Throwable ignored) {}
    }

    /** 是否已授予「始终允许」的后台定位 */
    @JavascriptInterface
    public boolean bgLocationGranted() {
        try {
            if (ctx instanceof MainActivity) return ((MainActivity) ctx).bgLocationGranted();
        } catch (Throwable ignored) {}
        return true;
    }

    /** 引导去设置里把位置权限改成「始终允许」 */
    @JavascriptInterface
    public void requestBgLocation() {
        try {
            if (ctx instanceof MainActivity) ((MainActivity) ctx).requestBgLocation();
        } catch (Throwable ignored) {}
    }

    /** 回前台时立刻用系统缓存的最后位置刷一次，别干等 GPS 冷启动 */
    @JavascriptInterface
    public void refreshLastKnown() {
        try {
            if (lm == null) return;
            Location last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last == null) last = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            if (last != null && System.currentTimeMillis() - last.getTime() < 6L * 3600 * 1000) {
                pushLocation(last, true);
            }
        } catch (Throwable ignored) {}
    }

    /** 手机上装了没有两步路 */
    @JavascriptInterface
    public boolean hasTwoBulu() {
        try {
            if (ctx instanceof MainActivity) return ((MainActivity) ctx).hasApp(MainActivity.TWO_BULU);
        } catch (Throwable ignored) {}
        return false;
    }

    /** 调系统相机拍照（结果走 window.__onPhoto） */
    @JavascriptInterface
    public void takePhoto() {
        try {
            if (ctx instanceof MainActivity) ((MainActivity) ctx).takePhoto();
        } catch (Throwable ignored) {}
    }

    /* ===== 轨迹记录点照片：存在 App 私有目录 files/photos ===== */
    private java.io.File photoDir() {
        java.io.File d = new java.io.File(ctx.getFilesDir(), "photos");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** 原图入库：不做任何压缩，另生成一张 480px 缩略图（<key>_t）供列表/气泡用 */
    @JavascriptInterface
    public String savePhoto(String b64) {
        try {
            if (b64 == null || b64.length() < 100) return "";
            byte[] b = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
            return savePhotoBytes(b);
        } catch (Throwable t) { return ""; }
    }

    public String savePhotoBytes(byte[] b) {
        try {
            if (b == null || b.length < 200 || b.length > 40 * 1024 * 1024) return "";
            String name = "p" + System.currentTimeMillis() + "_" + ((int) (Math.random() * 1000)) + ".jpg";
            java.io.File f = new java.io.File(photoDir(), name);
            java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
            fo.write(b);
            fo.close();
            // 缩略图（只用于界面预览，导出仍用原图）
            try {
                android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeByteArray(b, 0, b.length, o);
                int sample = 1;
                int mx = Math.max(o.outWidth, o.outHeight);
                while (mx / sample > 480) sample *= 2;
                android.graphics.BitmapFactory.Options o2 = new android.graphics.BitmapFactory.Options();
                o2.inSampleSize = sample;
                android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeByteArray(b, 0, b.length, o2);
                if (bm != null) {
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                    bm.compress(android.graphics.Bitmap.CompressFormat.JPEG, 75, bo);
                    java.io.FileOutputStream tf = new java.io.FileOutputStream(new java.io.File(photoDir(), name + "_t"));
                    tf.write(bo.toByteArray());
                    tf.close();
                }
            } catch (Throwable ignored) {}
            return name;
        } catch (Throwable t) { return ""; }
    }

    @JavascriptInterface
    public String readPhoto(String name) {
        try {
            if (name == null || name.isEmpty() || name.contains("/") || name.contains("..")) return "";
            java.io.File f = new java.io.File(photoDir(), name);
            if (!f.exists() || f.length() > 12 * 1024 * 1024) return "";
            byte[] b = new byte[(int) f.length()];
            java.io.FileInputStream fi = new java.io.FileInputStream(f);
            int off = 0;
            while (off < b.length) {
                int n = fi.read(b, off, b.length - off);
                if (n < 0) break;
                off += n;
            }
            fi.close();
            return android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP);
        } catch (Throwable t) { return ""; }
    }

    /** 照片文件大小（字节），用于轨迹列表显示存储占用 */
    /* ================= 网络类型（顶部状态块用） ================= */
    /** 返回 wifi / cell / other / none —— 只用于显示，无网组队(BLE)不依赖网络 */
    @JavascriptInterface
    public String netKind() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "none";
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                android.net.Network n = cm.getActiveNetwork();
                if (n == null) return "none";
                android.net.NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c == null) return "none";
                if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) return "wifi";
                if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) return "cell";
                if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) return "wifi";
                return "other";
            } else {
                android.net.NetworkInfo ni = cm.getActiveNetworkInfo();
                if (ni == null || !ni.isConnected()) return "none";
                int t = ni.getType();
                if (t == android.net.ConnectivityManager.TYPE_WIFI) return "wifi";
                if (t == android.net.ConnectivityManager.TYPE_MOBILE) return "cell";
                return "other";
            }
        } catch (Throwable t) { return "none"; }
    }

    /* ================= 存储占用 / 缓存清理 ================= */
    private long dirBytes(java.io.File d) {
        if (d == null || !d.exists()) return 0;
        if (d.isFile()) return d.length();
        long n = 0;
        java.io.File[] fs = d.listFiles();
        if (fs != null) for (java.io.File f : fs) n += dirBytes(f);
        return n;
    }
    private void clearDir(java.io.File d) {
        if (d == null || !d.exists()) return;
        java.io.File[] fs = d.listFiles();
        if (fs == null) return;
        for (java.io.File f : fs) {
            try {
                if (f.isDirectory()) { clearDir(f); f.delete(); }
                else f.delete();
            } catch (Throwable ignored) {}
        }
    }
    /** WebView 的 HTTP 缓存目录（只清缓存，不碰 LocalStorage / IndexedDB） */
    private java.util.List<java.io.File> webviewCacheDirs() {
        java.util.List<java.io.File> out = new java.util.ArrayList<>();
        try {
            java.io.File base = new java.io.File(ctx.getFilesDir().getParentFile(), "app_webview");
            String[] rel = {"Default/HTTP Cache", "Default/Code Cache", "Default/GPUCache", "GPUCache"};
            for (String r : rel) {
                java.io.File f = new java.io.File(base, r);
                if (f.exists()) out.add(f);
            }
        } catch (Throwable ignored) {}
        return out;
    }
    /** 记录点照片（含缩略图）占用 */
    @JavascriptInterface
    public long photoBytes() { return dirBytes(photoDir()); }

    /** 缓存与垃圾：cacheDir + WebView 缓存 */
    @JavascriptInterface
    public long cacheBytes() {
        long n = 0;
        try { n += dirBytes(ctx.getCacheDir()); } catch (Throwable ignored) {}
        try { n += dirBytes(ctx.getExternalCacheDir()); } catch (Throwable ignored) {}
        for (java.io.File f : webviewCacheDirs()) n += dirBytes(f);
        return n;
    }

    /** 一键清理缓存：只删缓存目录与 WebView 缓存，离线瓦片 / 照片 / 配置都不动 */
    @JavascriptInterface
    public void clearCache() {
        clearDir(ctx.getCacheDir());
        try { clearDir(ctx.getExternalCacheDir()); } catch (Throwable ignored) {}
        for (java.io.File f : webviewCacheDirs()) clearDir(f);
        ui.post(new Runnable() { @Override public void run() {
            try { wv.clearCache(true); } catch (Throwable ignored) {}
        }});
    }

    @JavascriptInterface
    public long photoSize(String name) {
        try {
            if (name == null || name.isEmpty() || name.contains("/") || name.contains("..")) return 0;
            java.io.File f = new java.io.File(photoDir(), name);
            if (f.exists()) return f.length();
            java.io.File t = new java.io.File(photoDir(), name + "_t");
            return t.exists() ? t.length() : 0;
        } catch (Throwable t) { return 0; }
    }

    @JavascriptInterface
    public void deletePhoto(String name) {
        try {
            if (name == null || name.isEmpty() || name.contains("/") || name.contains("..")) return;
            java.io.File f = new java.io.File(photoDir(), name);
            if (f.exists()) f.delete();
            java.io.File t = new java.io.File(photoDir(), name + "_t");
            if (t.exists()) t.delete();
        } catch (Throwable ignored) {}
    }

    /* ================= 系统通知（SOS / 队内消息） ================= */
    private static final String CH_SOS = "hikers_sos";
    private static final String CH_MSG = "hikers_msg";

    private void ensureChannels() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 26) return;
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel sos = new NotificationChannel(CH_SOS, "SOS 求救警报", NotificationManager.IMPORTANCE_HIGH);
            sos.enableVibration(true);
            sos.setVibrationPattern(new long[]{0, 400, 200, 400, 200, 600});
            sos.enableLights(true);
            nm.createNotificationChannel(sos);
            NotificationChannel msg = new NotificationChannel(CH_MSG, "队内频道消息", NotificationManager.IMPORTANCE_HIGH);
            msg.enableVibration(true);
            msg.setVibrationPattern(new long[]{0, 180, 120, 180});
            nm.createNotificationChannel(msg);
        } catch (Throwable ignored) {}
    }

    private void notifyEvent(boolean sos, String title, String text) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Intent i = new Intent(ctx, MainActivity.class);
            i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (android.os.Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(ctx, sos ? 1 : (int) (System.currentTimeMillis() & 0x7fffffff), i, flags);
            Notification.Builder b;
            if (android.os.Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(ctx, sos ? CH_SOS : CH_MSG);
            else b = new Notification.Builder(ctx);
            b.setSmallIcon(android.R.drawable.ic_dialog_info)
             .setContentTitle(title)
             .setContentText(text)
             .setAutoCancel(true)
             .setContentIntent(pi);
            if (android.os.Build.VERSION.SDK_INT < 26) {
                b.setDefaults(Notification.DEFAULT_SOUND | Notification.DEFAULT_VIBRATE | Notification.DEFAULT_LIGHTS);
                if (sos) b.setPriority(Notification.PRIORITY_MAX);
            }
            nm.notify(sos ? 1001 : (2000 + (int) (System.currentTimeMillis() % 1000)), b.build());
        } catch (Throwable ignored) {}
    }

    /** 设备唯一标识（用于判断「我是不是这条轨迹的作者」，与昵称无关） */
    @JavascriptInterface
    public String getDeviceId() {
        try {
            String id = android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(), android.provider.Settings.Secure.ANDROID_ID);
            if (id == null || id.length() < 8) return "";
            return "d" + id.substring(0, 16);
        } catch (Throwable t) { return ""; }
    }

    /** 互联网模式收到队友 SOS：走独立「SOS 求救警报」渠道（长震动三下 + 最高优先级） */
    @JavascriptInterface
    public void notifySos(String name) {
        try {
            String n = (name == null || name.trim().isEmpty()) ? "队友" : name.trim();
            notifyEvent(true, "SOS 求救", n + " 发出紧急求助，请就近支援");
        } catch (Throwable ignored) {}
    }

    /** 互联网模式收到队内消息：走和 BLE 一样的系统通知（通知栏 + 震动） */
    @JavascriptInterface
    public void notifyMessage(String name, String text) {
        try {
            String n = (name == null || name.trim().isEmpty()) ? "队友" : name.trim();
            String t = text == null ? "" : text.trim();
            if (t.length() > 80) t = t.substring(0, 80) + "…";
            notifyEvent(false, "队内消息 · " + n, t);
        } catch (Throwable ignored) {}
    }

    /** 敲一敲：发系统通知（强震动），不只应用内 toast —— 锁屏/后台也能感知 */
    @JavascriptInterface
    public void notifyKnock(String name) {
        try {
            String n = (name == null || name.trim().isEmpty()) ? "队友" : name.trim();
            notifyEvent(false, "👋 " + n + " 敲了敲你", "点开 Hikers Go 查看");
            // 再补一记强震（notifyEvent 的默认震动不够醒目）
            try {
                android.os.Vibrator vb = (android.os.Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
                if (vb != null) {
                    if (android.os.Build.VERSION.SDK_INT >= 26)
                        vb.vibrate(android.os.VibrationEffect.createOneShot(320, android.os.VibrationEffect.DEFAULT_AMPLITUDE));
                    else vb.vibrate(320);
                }
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /* ================= JS 可调用接口 ================= */

    @JavascriptInterface
    public void startMesh(String nickname) {
        if (nickname != null && nickname.trim().length() > 0) myName = nickname.trim();
        networkingEnabled = true;
        if (adapter == null) { state("unsupported"); return; }
        if (!adapter.isEnabled()) { state("bt_off"); return; }
        // WebView 重载/热重启时可能残留上一轮广播与扫描，先清干净再起
        stopAdvertising();
        stopScanning();
        try { startGattServer(); } catch (Throwable ignored) {}
        try { startAdvertising(); } catch (Throwable t) { state("adv_fail"); }
        try { startScanning(); } catch (Throwable t) { state("scan_fail"); }
        startCompass();
        startMaintenance();
        state("running");
    }

    @JavascriptInterface
    public void broadcastLocation(double lng, double lat, double heading) {
        myLng = lng; myLat = lat; myHeading = heading;
        if (!networkingEnabled) { // 已关闭组网：兜底把可能残留的广播停掉，绝不继续"假装在线"
            if (advertising && !byeActive()) stopAdvertising(); // 离线包正在播时别打断
            return;
        }
        long now = System.currentTimeMillis();
        if (!advertising) { restartAdvertising(); return; }          // 广播没在跑，立即拉起（解决“对方看不到我直到重启 App”）
        if (now - lastAdvAt < 2000) return;                        // 限频：最多每 2s 刷一次，避免频繁 stop/start 把广播搞挂
        if (haversine(lastAdvLat, lastAdvLng, lat, lng) < 2.0) return; // 位移 <2m 不刷新
        restartAdvertising();
    }

    @JavascriptInterface
    public void setNickname(String nickname) {
        if (nickname == null || nickname.trim().isEmpty()) return;
        String n = nickname.trim();
        boolean changed = !n.equals(myName);
        myName = n;
        // 名字没变且广播还在跑就不重启（JS 每 20s 自愈推送，避免无谓 stop/start）；
        // 名字变了或广播挂了 → 立刻刷新，否则对方一直看到旧名/Hiker N
        if (changed || !advertising) restartAdvertising();
    }

    @JavascriptInterface
    public void setRoom(String room) {
        myRoom = (room == null) ? "" : room.trim();
        restartAdvertising();
    }

    private short roomHash() {
        if (myRoom.isEmpty()) return 0;
        int h = 0;
        for (int i = 0; i < myRoom.length(); i++) h = (h * 31 + myRoom.charAt(i)) & 0xFFFF;
        return (short) h;
    }

    @JavascriptInterface
    public void setSos(boolean sos) {
        mySos = sos;
        restartAdvertising();
    }

    @JavascriptInterface
    public int getBatteryLevel() {
        return readBatteryLevel();
    }

    @JavascriptInterface
    public void setNetworking(boolean on) {
        networkingEnabled = on;
        if (on) {
            if (adapter == null) { state("unsupported"); return; }
            if (!adapter.isEnabled()) { state("bt_off"); return; }
            try { startGattServer(); } catch (Throwable ignored) {}
            try { startAdvertising(); } catch (Throwable t) { state("adv_fail"); }
            try { startScanning(); } catch (Throwable t) { state("scan_fail"); }
            startMaintenance();
            state("running");
            ui.postDelayed(new Runnable() { @Override public void run() {
                if (!networkingEnabled) return;
                if (!advertising) { try { restartAdvertising(); } catch (Throwable ignored) {} }
                if (!scanning) { try { startScanning(); } catch (Throwable ignored) {} }
            } }, 700);
        } else {
            stopMaintenance();
            stopAdvertising();
            stopScanning();
            try { if (gattServer != null) { gattServer.clearServices(); gattServer.close(); gattServer = null; } } catch (Throwable ignored) {}
            synchronized (sendLock) { dropAllOutQ(); }
            peers.clear();
            state("mesh_off");
        }
    }

    /**
     * 关闭组网（切互联网 / 仅 GPS）：先播 1.5 秒「离线包」再彻底停掉。
     * 队友收到离线包会立刻把我标成失联，而不是等 15 秒无广播超时；
     * 同时保证 stopAdvertising 不被失败重试/维护任务重新拉起（避免"僵尸队友"）。
     */
    @JavascriptInterface
    public void meshOff() {
        boolean canBye = adapter != null && adapter.isEnabled() && networkingEnabled;
        networkingEnabled = false;
        stopMaintenance();
        if (canBye) {
            byeUntil = System.currentTimeMillis() + 1700;
            advFailCount = 0;
            stopAdvertising();                       // 先停掉正常广播，留 160ms 给底层释放广告位
            for (int i = 0; i < 3; i++) {            // 失败就再试（有些 ROM 首次 start 会被限频）
                final int k = i;
                ui.postDelayed(new Runnable() { @Override public void run() {
                    if (!byeActive() || advertising) return;
                    try { restartAdvertising(); } catch (Throwable ignored) {}
                } }, 160L + k * 380L);
            }
            ui.postDelayed(new Runnable() { @Override public void run() {
                byeUntil = 0;
                stopAdvertising();
                state("mesh_off");
            } }, 1900);
        } else {
            byeUntil = 0;
            stopAdvertising();
            state("mesh_off");
        }
        stopScanning();
        try { if (gattServer != null) { gattServer.clearServices(); gattServer.close(); gattServer = null; } } catch (Throwable ignored) {}
        synchronized (sendLock) { dropAllOutQ(); }
        peers.clear();
    }

    /** 入队一条消息，广播给所有 30 秒内活跃的队友（按设备地址各排一队，一条连接写完整队再断开） */
    @JavascriptInterface
    public void sendMessage(String text) {
        if (text == null || text.trim().isEmpty()) return;
        // 注意：不 trim 原文（XFT 数据块两端可能是 JSON 里的有效空格，trim 会损坏数据）
        byte[] msg = encodeMessage(text);
        if (msg == null || msg.length == 0) return;
        long now = System.currentTimeMillis();
        synchronized (sendLock) {
            for (Peer p : peers.values()) {
                if (p.device == null) continue;
                if (now - p.lastSeen > 30000) continue;
                ArrayDeque<byte[]> q = outQ.get(p.id);
                if (q == null) { q = new ArrayDeque<byte[]>(); outQ.put(p.id, q); }
                q.add(msg);
            }
            pumpSendQueueLocked();
        }
    }

    /** 清空所有待发队列并断开在途连接 */
    private void dropAllOutQ() {
        outQ.clear();
        ui.removeCallbacks(connectTimeout);
        ui.removeCallbacks(writeTimeout);
        try { if (activeClient != null) { activeClient.disconnect(); activeClient.close(); } } catch (Throwable ignored) {}
        activeClient = null;
        activeKey = null;
    }

    /** 连接/写入超时：丢掉当前设备的剩余队列（避免卡死整条流水线），继续下一个设备 */
    private void abortActiveLocked() {
        ui.removeCallbacks(connectTimeout);
        ui.removeCallbacks(writeTimeout);
        if (activeKey != null) outQ.remove(activeKey);
        try { if (activeClient != null) { activeClient.disconnect(); activeClient.close(); } } catch (Throwable ignored) {}
        activeClient = null;
        activeKey = null;
        pumpSendQueueLocked();
    }

    @JavascriptInterface
    public void stopMesh() {
        networkingEnabled = false;
        stopMaintenance();
        stopAdvertising();
        stopScanning();
        stopCompass();
        try { if (gattServer != null) { gattServer.clearServices(); gattServer.close(); gattServer = null; } } catch (Throwable ignored) {}
        synchronized (sendLock) { dropAllOutQ(); }
    }

    /* ================= 离线瓦片存储 ================= */

    @JavascriptInterface
    public void tileDownload(String packId, String name, double lng, double lat, int radius, int maxZ, String src, String tdtKey) {
        if (tiles != null) tiles.download(packId, name, lng, lat, radius, maxZ, src, tdtKey, false);
    }

    /** 下载时顺带把等高线（DEM）瓦片也下下来 */
    @JavascriptInterface
    public void tileDownload2(String packId, String name, double lng, double lat, int radius, int maxZ, String src, String tdtKey, boolean withDem) {
        if (tiles != null) tiles.download(packId, name, lng, lat, radius, maxZ, src, tdtKey, withDem);
    }

    /** 给已有离线包补下等高线 */
    @JavascriptInterface
    public void tileDownloadDem(String packId) {
        if (tiles != null) tiles.downloadDem(packId);
    }

    /** 删除某个离线包的等高线数据 */
    @JavascriptInterface
    public boolean tileDeleteDem(String packId) {
        return tiles != null && tiles.deleteDem(packId);
    }

    @JavascriptInterface
    public void tileCancel() {
        if (tiles != null) tiles.cancel();
    }

    /* ================= 面对面迁移（局域网直传） ================= */
    @JavascriptInterface
    public int migStartSend(String specJson, String name) {
        try {
            if (ctx instanceof MainActivity) {
                MainActivity ma = (MainActivity) ctx;
                return ma.migServer == null ? 0 : ma.migServer.startSend(specJson, name);
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    @JavascriptInterface
    public String migSendInfo() {
        try {
            if (ctx instanceof MainActivity && ((MainActivity) ctx).migServer != null)
                return ((MainActivity) ctx).migServer.sendInfo();
        } catch (Throwable ignored) {}
        return "{}";
    }

    @JavascriptInterface
    public void migStopSend() {
        try { if (ctx instanceof MainActivity && ((MainActivity) ctx).migServer != null) ((MainActivity) ctx).migServer.stopSend(); } catch (Throwable ignored) {}
    }

    @JavascriptInterface
    public void migStartScan() {
        try { if (ctx instanceof MainActivity && ((MainActivity) ctx).migServer != null) ((MainActivity) ctx).migServer.startScan(); } catch (Throwable ignored) {}
    }

    @JavascriptInterface
    public void migStopScan() {
        try { if (ctx instanceof MainActivity && ((MainActivity) ctx).migServer != null) ((MainActivity) ctx).migServer.stopScan(); } catch (Throwable ignored) {}
    }

    @JavascriptInterface
    public String migDevices() {
        try { if (ctx instanceof MainActivity && ((MainActivity) ctx).migServer != null) return ((MainActivity) ctx).migServer.listDevices(); } catch (Throwable ignored) {}
        return "[]";
    }

    @JavascriptInterface
    public void migReceive(String ip, int port, String token) {
        try { if (ctx instanceof MainActivity && ((MainActivity) ctx).migServer != null) ((MainActivity) ctx).migServer.receive(ip, port, token); } catch (Throwable ignored) {}
    }

    @JavascriptInterface
    public long migDataSize(String name) {
        try { if (ctx instanceof MainActivity && ((MainActivity) ctx).migServer != null) return ((MainActivity) ctx).migServer.dataSize(name); } catch (Throwable ignored) {}
        return 0;
    }

    @JavascriptInterface
    public String migDataChunk(String name, long off, int len) {
        try { if (ctx instanceof MainActivity && ((MainActivity) ctx).migServer != null) return ((MainActivity) ctx).migServer.dataChunk(name, off, len); } catch (Throwable ignored) {}
        return "";
    }

    /** 重命名离线包（补写行政区域名） */
    @JavascriptInterface
    public boolean tileRenamePack(String packId, String name, String region) {
        return tiles != null && tiles.renamePack(packId, name, region);
    }

    /** 通用 HTTP 文本请求（天地图逆地理编码在 WebView 里会被 CORS 拦掉，走原生） */
    @JavascriptInterface
    public void httpGetText(final String url, final String token) {
        if (url == null || token == null) return;
        new Thread(new Runnable() {
            @Override public void run() {
                String out = "";
                try {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                    c.setConnectTimeout(6000);
                    c.setReadTimeout(8000);
                    c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10) Chrome/120.0 Mobile Safari/537.36");
                    c.setRequestProperty("Accept", "application/json,text/plain,*/*");
                    if (c.getResponseCode() >= 200 && c.getResponseCode() < 300) {
                        java.io.InputStream is = c.getInputStream();
                        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int n, total = 0;
                        while ((n = is.read(buf)) > 0) {
                            total += n;
                            if (total > 512 * 1024) break;
                            bo.write(buf, 0, n);
                        }
                        is.close();
                        out = new String(bo.toByteArray(), "UTF-8");
                    }
                    c.disconnect();
                } catch (Throwable ignored) {}
                final String res = out;
                ui.post(new Runnable() {
                    @Override public void run() {
                        try {
                            JSONObject o = new JSONObject();
                            o.put("t", token);
                            o.put("s", res);
                            callJs("window.__onText && window.__onText(" + o.toString() + ")");
                        } catch (Throwable ignored) {}
                    }
                });
            }
        }).start();
    }

    /** 复制到系统剪贴板（WebView 里 navigator.clipboard 经常不可用） */
    @JavascriptInterface
    public boolean copyText(String txt) {
        try {
            if (txt == null) return false;
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return false;
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Hikers Go", txt));
            return true;
        } catch (Throwable t) { return false; }
    }

    @JavascriptInterface
    public String tileListPacks() {
        return tiles == null ? "[]" : tiles.listPacks();
    }

    @JavascriptInterface
    public boolean tileDeletePack(String id) {
        return tiles != null && tiles.deletePack(id);
    }

    @JavascriptInterface
    public String tileLocalUrl(String layer, int z, int x, int y) {
        return tiles == null ? null : tiles.localTileUrl(layer, z, x, y);
    }

    /** 本地离线包里有没有这张瓦片（只查索引，不读文件，用来挑层级） */
    @JavascriptInterface
    public boolean tileHasLocal(String layer, int z, int x, int y) {
        try {
            if (tiles == null) return false;
            return tiles.findTile(layer, z, x, y) != null;
        } catch (Throwable t) { return false; }
    }

    /** 本地瓦片转 base64（等高线要从像素里读高程，file/http 瓦片会污染 canvas，用 dataURL 最稳）
     *  DEM 新格式：解压还原成 int16 高程数组（小端，65536*2 字节）再 base64；旧 PNG 包回退原样。 */
    @JavascriptInterface
    public String tileLocalBase64(String layer, int z, int x, int y) {
        try {
            if (tiles == null) return "";
            java.io.File f = tiles.findTile(layer, z, x, y);
            if (f == null || !f.exists() || f.length() < 100 || f.length() > 400 * 1024) return "";
            if ("dem".equals(layer)) {
                byte[] int16 = tiles.decompressDem(f);
                if (int16 != null) return android.util.Base64.encodeToString(int16, android.util.Base64.NO_WRAP);
            }
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            byte[] buf = new byte[(int) f.length()];
            int off = 0, n;
            while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
            in.close();
            return android.util.Base64.encodeToString(buf, android.util.Base64.NO_WRAP);
        } catch (Throwable t) { return ""; }
    }

    /* ================= BLE 广播（定位） ================= */

    private void startAdvertising() {
        if (!networkingEnabled && !byeActive()) return;
        if (adapter == null || !adapter.isEnabled()) return;
        if (advertiser == null) advertiser = adapter.getBluetoothLeAdvertiser();
        if (advertiser == null) return;
        restartAdvertising();
    }

    private void restartAdvertising() {
        // 关闭组网后任何"失败重试/维护任务"都不许再把广播拉起来（否则队友会一直看到一具"僵尸"）
        if (!networkingEnabled && !byeActive()) { stopAdvertising(); return; }
        stopAdvertising();
        if (advertiser == null) return;
        if (!byeActive() && (Double.isNaN(myLat) || Double.isNaN(myLng))) return;
        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true) // 可连接，供 GATT 消息通道使用
                .build();
        AdvertiseData data = new AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .addManufacturerData(MANUFACTURER_ID, encodePayload())
                .build();
        // 扫描响应：单独 31 字节，把完整昵称（最多 26 字节，约 8 个汉字）放进去，
        // 这样对方不依赖 GATT 连接也能拿到全名（广播包里的名字长度不够，会被截断）
        byte[] nmFull;
        try { nmFull = myName.getBytes(StandardCharsets.UTF_8); } catch (Throwable t) { nmFull = new byte[0]; }
        if (nmFull.length > 26) {
            int len = 26;
            while (len > 0 && (nmFull[len] & 0xC0) == 0x80) len--;
            nmFull = Arrays.copyOf(nmFull, len);
        }
        AdvertiseData scanResp = null;
        try {
            if (nmFull.length > 0) {
                scanResp = new AdvertiseData.Builder()
                        .setIncludeDeviceName(false)
                        .setIncludeTxPowerLevel(false)
                        .addServiceData(new android.os.ParcelUuid(NAME_SVC_UUID), nmFull)
                        .build();
            }
        } catch (Throwable ignored) {}
        try {
            if (scanResp != null) advertiser.startAdvertising(settings, data, scanResp, advCallback);
            else advertiser.startAdvertising(settings, data, advCallback);
        }
        catch (Throwable t) { advertising = false; return; }
        advertising = true;
        lastAdvAt = System.currentTimeMillis();
        lastAdvLat = myLat; lastAdvLng = myLng;
    }

    private void stopAdvertising() {
        // 不依赖 advertising 标记：异步启动失败/被系统抢占时标记可能是 false，但底层仍在播
        if (advertiser != null) {
            try { advertiser.stopAdvertising(advCallback); } catch (Throwable ignored) {}
        }
        advertising = false;
    }

    /* 「离线包」：lat/lng 写成 NaN，队友收到后立刻把我标成失联，不用等 15 秒超时 */
    private long byeUntil = 0;
    private boolean byeActive() { return byeUntil > 0 && System.currentTimeMillis() <= byeUntil; }

    private long lastAdvAt = 0;
    private final AdvertiseCallback advCallback = new AdvertiseCallback() {
        @Override public void onStartSuccess(android.bluetooth.le.AdvertiseSettings settingsInEffect) { advFailCount = 0; advertising = true; }
        @Override public void onStartFailure(int errorCode) {
            advertising = false; // 关键：失败后标记未广播，下次定位更新会重新拉起
            advFailCount++;
            if (advFailCount >= 5) {
                state("adv_fail:" + errorCode);
            } else {
                ui.postDelayed(new Runnable() { @Override public void run() { restartAdvertising(); } }, 2000);
            }
        }
    };

    private byte[] encodePayload() {
        // 离线包：只带设备号 + 房间号，坐标写哨兵 999/999。
        // 新版本 decodePeer 认出后立刻把我标失联；老版本在范围校验处直接丢弃，不会被污染。
        if (byeActive()) {
            ByteBuffer bb = ByteBuffer.allocate(PAYLOAD_HEADER).order(ByteOrder.LITTLE_ENDIAN);
            bb.putInt(deviceId);
            bb.putFloat(999f);
            bb.putFloat(999f);
            bb.putShort((short) 0);
            bb.put((byte) 0);
            bb.putShort(roomHash());
            return bb.array();
        }
        byte[] nameBytes;
        try {
            nameBytes = myName.getBytes(StandardCharsets.UTF_8);
        } catch (Throwable t) {
            nameBytes = new byte[0];
        }
        int maxName = 27 - PAYLOAD_HEADER - 4; // 广播 31 字节：manufacturer头(4) + payload；再预留 flags AD(3B)+余量，避免 DATA_TOO_LARGE
        if (maxName < 0) maxName = 0;
        if (nameBytes.length > maxName) {
            // 按 UTF-8 字符边界截断，避免半个汉字变乱码（完整昵称由 GATT 读取）
            int len = maxName;
            while (len > 0 && (nameBytes[len] & 0xC0) == 0x80) len--;
            nameBytes = Arrays.copyOf(nameBytes, len);
        }
        ByteBuffer bb = ByteBuffer.allocate(PAYLOAD_HEADER + nameBytes.length).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(deviceId);
        bb.putFloat((float) myLat);
        bb.putFloat((float) myLng);
        bb.putShort((short) Math.round(myHeading * 10)); // 度*10，0.1° 精度
        int batt = readBatteryLevel();
        bb.put((byte) ((mySos ? FLAG_SOS : 0) | ((batt & 0x7F) << 1))); // bit0=SOS, bits1-7=电量(0-100)
        bb.putShort(roomHash()); // 房间号哈希，用于组队隔离
        bb.put(nameBytes);
        return bb.array();
    }

    /* ================= BLE 扫描（发现队友） ================= */

    private int scanRetry = 0;

    private void startScanning() {
        if (adapter == null || !adapter.isEnabled()) return;
        // Android 12+ 声明了 neverForLocation，扫描不再依赖定位权限；
        // 老系统（<12）仍必须要有定位权限，否则扫不到任何设备。
        if (android.os.Build.VERSION.SDK_INT < 31 && !hasLocationPermission()) { state("loc_denied"); return; }
        if (scanner == null) scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) return;
        // 幂等：先停掉可能残留的扫描。否则重复 startScan 会静默失败，
        // 表现就是"切回 BLE 后谁也刷不出来"。
        try { scanner.stopScan(scanCallback); } catch (Throwable ignored) {}
        scanning = false;
        ScanSettings ss = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();
        // 用 manufacturer id 过滤：过滤后的扫描不受 Android「30 秒内最多 5 次全量扫描」限制，
        // 这是之前“对方时隐时现”的主因。
        java.util.List<ScanFilter> filters = new java.util.ArrayList<ScanFilter>();
        filters.add(new ScanFilter.Builder().setManufacturerData(MANUFACTURER_ID, new byte[0], new byte[0]).build());
        try {
            scanner.startScan(filters, ss, scanCallback);
            scanning = true; scanRetry = 0;
        } catch (Throwable t) {
            scanning = false;
            if (scanRetry < 3) {
                scanRetry++;
                ui.postDelayed(new Runnable() { @Override public void run() {
                    if (networkingEnabled && !scanning) startScanning();
                } }, 1200);
            } else {
                state("scan_fail");
            }
        }
        ui.removeCallbacks(peerPusher);
        ui.postDelayed(peerPusher, 1000);
    }

    private void stopScanning() {
        if (scanner != null) {
            try { scanner.stopScan(scanCallback); } catch (Throwable ignored) {}
        }
        scanning = false;
        ui.removeCallbacks(peerPusher);
    }

    private boolean hasLocationPermission() {
        if (android.os.Build.VERSION.SDK_INT < 23) return true;
        try {
            return ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) { return true; }
    }

    private final Runnable scanRestarter = new Runnable() {
        @Override public void run() {
            if (scanning && scanner != null && adapter != null && adapter.isEnabled()) {
                try { scanner.stopScan(scanCallback); } catch (Throwable ignored) {}
                ScanSettings ss = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
                java.util.List<ScanFilter> filters = new java.util.ArrayList<ScanFilter>();
                filters.add(new ScanFilter.Builder().setManufacturerData(MANUFACTURER_ID, new byte[0], new byte[0]).build());
                try { scanner.startScan(filters, ss, scanCallback); } catch (Throwable ignored) {}
            }
            ui.postDelayed(this, 8000);
        }
    };
    private final Runnable advRestarter = new Runnable() {
        @Override public void run() {
            if (!networkingEnabled) return; // 关闭组网后不再自动拉起广播
            if (gattServer == null) { try { startGattServer(); } catch (Throwable ignored) {} } // 权限后补建 GATT（否则读不到对方昵称）
            if (!advertising) restartAdvertising();
            ui.postDelayed(this, 12000);
        }
    };
    private void startMaintenance() {
        ui.removeCallbacks(scanRestarter); ui.removeCallbacks(advRestarter);
        ui.postDelayed(scanRestarter, 8000);
        ui.postDelayed(advRestarter, 12000);
    }
    private void stopMaintenance() {
        ui.removeCallbacks(scanRestarter); ui.removeCallbacks(advRestarter);
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override public void onScanResult(int callbackType, ScanResult result) {
            if (result.getScanRecord() == null) return;
            byte[] d = result.getScanRecord().getManufacturerSpecificData(MANUFACTURER_ID);
            if (d == null) return;
            byte[] full = null;
            try { full = result.getScanRecord().getServiceData(new android.os.ParcelUuid(NAME_SVC_UUID)); }
            catch (Throwable ignored) {}
            decodePeer(d, result.getRssi(), result.getDevice(), full);
        }
        @Override public void onScanFailed(int errorCode) { state("scan_fail:" + errorCode); }
    };

    private void decodePeer(byte[] d, int rssi, BluetoothDevice device, byte[] fullNameBytes) {
        try {
            if (d.length < PAYLOAD_HEADER) return;
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int devId = bb.getInt();
            double lat = bb.getFloat();
            double lng = bb.getFloat();
            double heading = (bb.getShort() & 0xFFFF) / 10.0;
            int flags = bb.get() & 0xFF;
            short room = bb.getShort();
            if (room != roomHash()) return;   // 不同房间（密码）忽略
            if (devId == deviceId) return;    // 忽略自己的广播回环
            // 离线包（哨兵坐标 999/999）：对方切互联网 / 关组网 —— 立刻标失联（保留最后位置，45 秒后自动消失）
            if ((lat == 999.0 && lng == 999.0) || Float.isNaN((float) lat) || Float.isNaN((float) lng)) {
                Peer bp = peers.get("dev_" + devId);
                if (bp != null) { bp.bye = true; bp.lastSeen = System.currentTimeMillis() - 16000; }
                callJs("window.__onPeerBye && window.__onPeerBye('dev_" + devId + "')");
                return;
            }
            if (lat < -90 || lat > 90 || lng < -180 || lng > 180) return;
            String name = new String(Arrays.copyOfRange(d, PAYLOAD_HEADER, d.length), StandardCharsets.UTF_8).trim();
            String fullName = "";
            try {
                if (fullNameBytes != null && fullNameBytes.length > 0)
                    fullName = new String(fullNameBytes, StandardCharsets.UTF_8).trim();
            } catch (Throwable ignored) {}
            if (fullName.isEmpty()) fullName = name;
            // 空名不造兜底名：交给 JS 的 peerDisplayName 自动编号（Hiker 1/2/3…）
            String key = "dev_" + devId;
            Peer p = peers.get(key);
            boolean isNew = (p == null);
            if (isNew) { p = new Peer(); p.id = key; peers.put(key, p); }
            p.lat = lat; p.lng = lng; p.heading = heading; p.bye = false;
            // 名称更新（修「队友改名后一直显示 Hiker 2」）：
            // 扫描响应/GATT 全名优先；广播短名只在「非截断覆盖」时采纳。
            // 默认占位名（我/Me/队友）不算全名，继续等真正的昵称。
            boolean isPlaceholder = fullName.isEmpty() || "我".equals(fullName) || "Me".equals(fullName)
                    || "队友".equals(fullName) || "Hiker".equals(fullName);
            if (fullNameBytes != null && fullNameBytes.length > 0 && !isPlaceholder) {
                p.name = fullName; p.nameFull = true;
            } else if (!p.nameFull || isPlaceholder) {
                // 还没拿到真名，或当前只是占位名 → 接受新到的名字
                if (fullName.length() > 0 && !"我".equals(fullName) && !"Me".equals(fullName)
                        && !"队友".equals(fullName)) {
                    p.name = fullName; p.nameFull = false;
                }
            } else if (p.name != null && !p.name.startsWith(name) && !name.isEmpty()) {
                // 完全不同的新名 → 接受（真名改名）；只是更短的截断名则拒绝
                if (!(p.name.length() > name.length() && p.name.startsWith(name))) {
                    p.name = fullName; p.nameFull = false;
                }
            }
            if (p.name == null) p.name = "";
            // 还没拿到真名（空/占位）→ 通过 GATT 再要一次全名
            boolean nameIsPlaceholder = p.name.isEmpty() || "我".equals(p.name) || "Me".equals(p.name)
                    || "队友".equals(p.name);
            if (nameIsPlaceholder) requestProfile(device, devId); // 占位名/空名：靠 GATT 读真名
            boolean wasSos = p.sos;
            p.sos = (flags & FLAG_SOS) != 0;
            if (p.sos && !wasSos) notifyEvent(true, "SOS 求救", p.name + " 发出紧急求助，请就近支援");
            p.batt = (flags >> 1) & 0x7F;
            p.rssi = rssi; p.lastSeen = System.currentTimeMillis();
            p.device = device;
            p.addr = device == null ? null : device.getAddress();
        } catch (Throwable ignored) {}
    }

    private final Runnable peerPusher = new Runnable() {
        @Override public void run() {
            try {
                JSONArray arr = new JSONArray();
                long now = System.currentTimeMillis();
                for (Peer p : peers.values()) {
                    long age = now - p.lastSeen;
                    if (age < 60000) { // 保留 60s，交给页面分「在线 / 失联」两段显示
                        JSONObject o = new JSONObject();
                        o.put("id", p.id);
                        o.put("age", age);
                        o.put("name", p.name);
                        if (p.addr != null) o.put("addr", p.addr);
                        o.put("full", p.nameFull);
                        o.put("lng", p.lng);
                        o.put("lat", p.lat);
                        o.put("heading", p.heading);
                        o.put("sos", p.sos);
                        o.put("batt", p.batt);
                        o.put("rssi", p.rssi);
                        arr.put(o);
                    }
                }
                callJs("window.__onPeers && window.__onPeers(" + arr.toString() + ")");
            } catch (Throwable ignored) {}
            ui.postDelayed(this, 1000);
        }
    };

    /* ================= GATT 消息通道 ================= */

    private void startGattServer() {
        if (gattServer != null || bm == null) return;
        try {
            gattServer = bm.openGattServer(ctx, gattServerCallback);
        } catch (Throwable t) { gattServer = null; return; }
        if (gattServer == null) return;
        BluetoothGattService svc = new BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        BluetoothGattCharacteristic ch = new BluetoothGattCharacteristic(
                MSG_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE);
        svc.addCharacteristic(ch);
        // 资料特征值：只读，返回完整昵称（广播包容量太小，中文昵称会被截断）
        BluetoothGattCharacteristic prof = new BluetoothGattCharacteristic(
                PROFILE_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ);
        svc.addCharacteristic(prof);
        gattServer.addService(svc);
    }

    private byte[] encodeMessage(String text) {
        try {
            byte[] nameBytes = myName.getBytes(StandardCharsets.UTF_8);
            if (nameBytes.length > 32) nameBytes = Arrays.copyOf(nameBytes, 32);
            byte[] textBytes = text.getBytes(StandardCharsets.UTF_8);
            int cap = maxTextBytes();
            if (textBytes.length > cap) textBytes = Arrays.copyOf(textBytes, cap);
            ByteBuffer bb = ByteBuffer.allocate(7 + nameBytes.length + textBytes.length).order(ByteOrder.LITTLE_ENDIAN);
            bb.putInt(deviceId);
            bb.putShort(roomHash());
            bb.put((byte) nameBytes.length);
            bb.put(nameBytes);
            bb.put(textBytes);
            return bb.array();
        } catch (Throwable t) {
            return null;
        }
    }

    private void handleIncomingMessage(byte[] d) {
        try {
            if (d.length < 8) return;
            ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int devId = bb.getInt();
            short room = bb.getShort();
            if (room != roomHash()) return; // 不同房间忽略
            int nameLen = bb.get() & 0xFF;
            if (nameLen > d.length - 7) nameLen = d.length - 7;
            String name = new String(Arrays.copyOfRange(d, 7, 7 + nameLen), StandardCharsets.UTF_8);
            String text = new String(Arrays.copyOfRange(d, 7 + nameLen, d.length), StandardCharsets.UTF_8);
            if (text.isEmpty()) return;
            JSONObject o = new JSONObject();
            o.put("id", "dev_" + devId);
            o.put("name", name);
            o.put("text", text);
            callJs("window.__onMessage && window.__onMessage(" + o.toString() + ")");
            // 控制包（~C~ 前缀：敲一敲 / 实时轨迹等）不进通知栏，交给 JS 在应用内提示
            if (!text.startsWith("~C~")) {
                notifyEvent(false, name + "（队内频道）", text);
            }
        } catch (Throwable ignored) {}
    }

    private final BluetoothGattServerCallback gattServerCallback = new BluetoothGattServerCallback() {
        @Override public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId,
                BluetoothGattCharacteristic characteristic, boolean preparedWrite,
                boolean responseNeeded, int offset, byte[] value) {
            if (characteristic.getUuid().equals(MSG_CHAR_UUID) && value != null) {
                handleIncomingMessage(value);
            }
            if (responseNeeded && gattServer != null) {
                try { gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null); }
                catch (Throwable ignored) {}
            }
        }
        @Override public void onCharacteristicReadRequest(BluetoothDevice device, int requestId,
                int offset, BluetoothGattCharacteristic characteristic) {
            byte[] val = new byte[0];
            if (characteristic.getUuid().equals(PROFILE_CHAR_UUID)) {
                try { val = myName.getBytes(StandardCharsets.UTF_8); } catch (Throwable ignored) {}
            }
            if (gattServer != null) {
                try { gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, val); }
                catch (Throwable ignored) {}
            }
        }
    };

    /* ---- 读取对方完整昵称（一次性，成功/失败都继续下一个） ---- */
    private final java.util.HashMap<String, Long> profileTriedAt = new java.util.HashMap<String, Long>();
    private final ArrayDeque<BluetoothDevice> profileQueue = new ArrayDeque<BluetoothDevice>();
    private BluetoothGatt profileClient = null;
    private final Runnable profileTimeout = new Runnable() {
        @Override public void run() { closeProfileClient(); pumpProfileQueue(); }
    };
    private void closeProfileClient() {
        ui.removeCallbacks(profileTimeout);
        BluetoothGatt g = profileClient;
        profileClient = null;
        if (g != null) { try { g.disconnect(); g.close(); } catch (Throwable ignored) {} }
    }
    private void requestProfile(BluetoothDevice dev, int devId) {
        if (dev == null) return;
        String k = "dev_" + devId;
        Long t = profileTriedAt.get(k);
        long now = System.currentTimeMillis();
        // 只成功读一次就够；失败/超时 12 秒后重试（之前一次性标记，连不上就永远是截断名）
        if (t != null && now - t < 12000) return;
        profileTriedAt.put(k, now);
        profileQueue.add(dev);
        pumpProfileQueue();
    }
    private void pumpProfileQueue() {
        if (profileClient != null) return;
        BluetoothDevice dev = profileQueue.poll();
        if (dev == null) return;
        try {
            profileClient = dev.connectGatt(ctx, false, profileClientCallback);
            ui.postDelayed(profileTimeout, 6000);
        } catch (Throwable t) {
            profileClient = null;
        }
    }
    private void handleProfileRead(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] v, int status) {
        try {
            if (ch != null && ch.getUuid().equals(PROFILE_CHAR_UUID) && status == BluetoothGatt.GATT_SUCCESS
                    && v != null && v.length > 0) {
                String nm = new String(v, StandardCharsets.UTF_8).trim();
                if (!nm.isEmpty()) {
                    String addr = g.getDevice().getAddress();
                    String pid = "";
                    for (Peer p : peers.values()) {
                        boolean hit = (p.device != null && addr.equals(p.device.getAddress()))
                                   || (p.addr != null && addr.equals(p.addr));
                        if (hit) { p.name = nm; p.nameFull = true; p.addr = addr; pid = p.id; break; }
                    }
                    JSONObject o = new JSONObject();
                    o.put("id", pid);
                    o.put("addr", addr);
                    o.put("name", nm);
                    callJs("window.__onPeerName && window.__onPeerName(" + o.toString() + ")");
                }
            }
        } catch (Throwable ignored) {}
        closeProfileClient(); pumpProfileQueue();
    }
    private final BluetoothGattCallback profileClientCallback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                try { g.discoverServices(); } catch (Throwable ignored) {}
            } else {
                closeProfileClient(); pumpProfileQueue();
            }
        }
        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            try {
                BluetoothGattService svc = g.getService(SERVICE_UUID);
                if (svc != null) {
                    BluetoothGattCharacteristic ch = svc.getCharacteristic(PROFILE_CHAR_UUID);
                    if (ch != null) { g.readCharacteristic(ch); return; }
                }
            } catch (Throwable ignored) {}
            closeProfileClient(); pumpProfileQueue();
        }
        @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value, int status) {
            handleProfileRead(g, ch, value, status);
        }
        @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
            handleProfileRead(g, ch, ch != null ? ch.getValue() : null, status);
        }
    };

    /* ---- 流水线发送：一条连接把该设备队列里的消息连续写完才断开 ---- */

    /** 挑一个有待发消息的设备开始连接（须持有 sendLock） */
    private void pumpSendQueueLocked() {
        if (activeClient != null) return; // 已有一个连接在进行中
        // 找第一个非空队列的设备
        String key = null;
        for (Map.Entry<String, ArrayDeque<byte[]>> e : outQ.entrySet()) {
            if (!e.getValue().isEmpty()) { key = e.getKey(); break; }
        }
        if (key == null) return;
        Peer peer = peers.get(key);
        BluetoothDevice dev = (peer == null) ? null : peer.device;
        if (dev == null) { outQ.remove(key); pumpSendQueueLocked(); return; }
        activeKey = key;
        try {
            activeClient = dev.connectGatt(ctx, false, messageClientCallback);
            ui.postDelayed(connectTimeout, 8000);
        } catch (Throwable t) {
            activeClient = null;
            activeKey = null;
            outQ.remove(key);
            pumpSendQueueLocked();
        }
    }

    /** 取出当前设备队列的下一条并写入（须持有 sendLock）；队列空则断开 */
    private void writeNextLocked(BluetoothGatt gatt) {
        ArrayDeque<byte[]> q = activeKey == null ? null : outQ.get(activeKey);
        if (q == null || q.isEmpty()) {
            try { gatt.disconnect(); } catch (Throwable ignored) {}
            return;
        }
        byte[] msg = q.poll();
        if (q.isEmpty()) outQ.remove(activeKey);
        try {
            BluetoothGattService svc = gatt.getService(SERVICE_UUID);
            if (svc == null) { gatt.disconnect(); return; }
            BluetoothGattCharacteristic ch = svc.getCharacteristic(MSG_CHAR_UUID);
            if (ch == null) { gatt.disconnect(); return; }
            ch.setValue(msg);
            // 写无需响应（吞吐约 5-10 倍）；对端特征值不支持时退回写需响应
            boolean noResp = (ch.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
            ch.setWriteType(noResp ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                                   : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            gatt.writeCharacteristic(ch);
            // 写超时保护：8 秒还没回调就断开换下一个（防止卡死整条流水线）
            ui.removeCallbacks(writeTimeout);
            ui.postDelayed(writeTimeout, 8000);
        } catch (Throwable t) {
            try { gatt.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private final BluetoothGattCallback messageClientCallback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            synchronized (sendLock) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    ui.removeCallbacks(connectTimeout);
                    if (activeClient == null) activeClient = gatt;
                    try {
                        if (!gatt.requestMtu(512)) gatt.discoverServices();
                    } catch (Throwable t) {
                        try { gatt.discoverServices(); } catch (Throwable ignored) {}
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    ui.removeCallbacks(connectTimeout);
                    ui.removeCallbacks(writeTimeout);
                    try { gatt.close(); } catch (Throwable ignored) {}
                    if (activeClient == gatt) { activeClient = null; activeKey = null; }
                    pumpSendQueueLocked();
                }
            }
        }
        @Override public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
            if (status == BluetoothGatt.GATT_SUCCESS && mtu > 0) negMtu = mtu;
            try { gatt.discoverServices(); } catch (Throwable ignored) {}
        }
        @Override public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                synchronized (sendLock) {
                    try { gatt.disconnect(); } catch (Throwable ignored) {}
                }
                return;
            }
            synchronized (sendLock) { writeNextLocked(gatt); }
        }
        @Override public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
            synchronized (sendLock) {
                ui.removeCallbacks(writeTimeout);
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    // 写失败：断开重连重试（消息已出队，丢一条聊天可接受；传输协议自带分块容错）
                    try { gatt.disconnect(); } catch (Throwable ignored) {}
                    return;
                }
                writeNextLocked(gatt);   // 同一条连接继续写下一条
            }
        }
    };

    /** 单条消息文本上限（受协商 MTU 约束，编码时用） */
    private int maxTextBytes() {
        int m = negMtu;
        if (m < 64) m = 512;
        return Math.min(460, m - 52);   // 头 7B + 昵称 ≤32B + ATT 头 ≈52B
    }

    /** 给 JS：当前单条消息文本上限（分块时用，留 80B 给 XFT 头部） */
    @JavascriptInterface
    public int bleTextCap() {
        return Math.max(120, maxTextBytes() - 80);
    }


    /* ================= 磁力计指南针 ================= */

    private SensorManager sensorManager;
    private Sensor rotationSensor;
    private boolean compassOn = false;

    private void startCompass() {
        if (compassOn) return;
        try {
            if (sensorManager == null) sensorManager = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
            if (sensorManager == null) return;
            rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
            if (rotationSensor != null) {
                compassOn = sensorManager.registerListener(this, rotationSensor, SensorManager.SENSOR_DELAY_GAME);
            }
        } catch (Throwable ignored) {}
    }

    private void stopCompass() {
        if (sensorManager != null) {
            try { sensorManager.unregisterListener(this); } catch (Throwable ignored) {}
        }
        compassOn = false;
    }

    private double smoothHeading = -1;

    @Override public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() != Sensor.TYPE_ROTATION_VECTOR) return;
        try {
            float[] R = new float[9];
            SensorManager.getRotationMatrixFromVector(R, event.values);
            float[] oFlat = new float[3];
            SensorManager.getOrientation(R, oFlat);
            // 竖握时需把设备 Y 轴重映射到屏幕朝向；平放时直接用原始方位角
            float[] outR = new float[9];
            SensorManager.remapCoordinateSystem(R, SensorManager.AXIS_X, SensorManager.AXIS_Z, outR);
            float[] oUp = new float[3];
            SensorManager.getOrientation(outR, oUp);
            double pitch = Math.toDegrees(oFlat[1]);
            double h = Math.abs(pitch) < 45 ? Math.toDegrees(oFlat[0]) : Math.toDegrees(oUp[0]);
            h = (h + 360) % 360;
            // 低通滤波（圆均值）：抑制磁力计抖动，跟随更稳
            if (smoothHeading < 0) smoothHeading = h;
            else {
                double d = ((h - smoothHeading + 540) % 360) - 180;
                smoothHeading = (smoothHeading + d * 0.35 + 360) % 360;
            }
            callJs("window.__setHeading && window.__setHeading(" + smoothHeading + ")");
        } catch (Throwable ignored) {}
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    /* ================= 工具 ================= */

    private void state(String s) {
        callJs("window.__meshState && window.__meshState('" + s + "')");
    }

    private void callJs(final String js) {
        if (wv == null) return;
        wv.post(new Runnable() {
            @Override public void run() {
                try { wv.evaluateJavascript(js, null); } catch (Throwable ignored) {}
            }
        });
    }

    private int readBatteryLevel() {
        try {
            IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent status = ctx.registerReceiver(null, f);
            if (status == null) return 100;
            int level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            if (level < 0 || scale <= 0) return 100;
            return (int) Math.round(level * 100.0 / scale);
        } catch (Throwable t) {
            return 100;
        }
    }

    private static double haversine(double lat1, double lng1, double lat2, double lng2) {
        double R = 6371000;
        double dLat = Math.toRadians(lat2 - lat1), dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * R * Math.asin(Math.sqrt(a));
    }

    private static class Peer {
        String id, name;
        boolean nameFull;
        double lat, lng;
        double heading;
        boolean sos;
        int batt;
        int rssi;
        long lastSeen;
        String addr;
        BluetoothDevice device;
        boolean bye;   // 收到过对方的「离线包」
    }
}
