package com.hikersgps;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * 离线瓦片存储（原生文件下载）：
 * 直接把瓦片下载到 App 私有目录 files/tiles/<packId>/<layer>/<z>/<x>/<y>.bin，
 * 元数据写在 files/tiles/packs.json。
 * 相比 WebView 里的 IndexedDB + fetch，原生下载不受 CORS 限制、不受 WebView
 * 存储配额限制，卸载前永久保留，是「两步路」这类 App 的常规做法。
 */
public class TileStore {

    private final Context ctx;
    private final File root;
    private final File manifest;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private WebView wv;

    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private volatile boolean running = false;
    private final java.util.concurrent.atomic.AtomicLong dlBytes = new java.util.concurrent.atomic.AtomicLong();
    /** 实际从网络收到的字节数：速度显示用它（dlBytes 是压缩后落盘的字节，偏小） */
    private final java.util.concurrent.atomic.AtomicLong dlNetBytes = new java.util.concurrent.atomic.AtomicLong();
    /** 记住最近成功的 DEM 源：避免每块都先去试被劫持/不通的主域名 */
    private static volatile String demGoodHost = null;
    /* 源熔断：某个 host 连续失败就拉黑一小段时间，别让后面每一块都先去撞它一次。
       （s3.amazonaws.com 在部分网络下被 DNS 劫持到 127.0.0.1 —— 连不上时每块都白试一遍） */
    private static final java.util.Map<String, long[]> hostFail =
            new java.util.concurrent.ConcurrentHashMap<String, long[]>();
    private static final int BAN_AFTER = 2;          // 连续失败几次就拉黑
    private static final long BAN_MS = 90000L;       // 拉黑多久

    private static String hostOf(String url) {
        try { return url.substring(0, url.indexOf('/', 8)); } catch (Throwable t) { return url; }
    }

    private static boolean hostBanned(String host) {
        long[] st = hostFail.get(host);
        if (st == null) return false;
        if (System.currentTimeMillis() < st[1]) return true;
        hostFail.remove(host);   // 拉黑期过了，放出来再试
        return false;
    }

    private static void hostFailed(String host) {
        long[] st = hostFail.get(host);
        int n = st == null ? 1 : (int) st[0] + 1;
        hostFail.put(host, new long[]{n, n >= BAN_AFTER ? System.currentTimeMillis() + BAN_MS : 0L});
    }

    private static void hostOk(String host) {
        hostFail.remove(host);
    }
    private volatile long dlStartMs = 0L;
    private android.os.PowerManager.WakeLock dlWake = null;

    // 内存索引：<packId, Set<"layer/z/x/y">>
    private final Map<String, Set<String>> index = new HashMap<>();
    private final Map<String, JSONObject> meta = new HashMap<>();

    private static final String UA =
            "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36";

    public TileStore(Context ctx) {
        this.ctx = ctx;
        this.root = new File(ctx.getFilesDir(), "tiles");
        this.manifest = new File(root, "packs.json");
        if (!root.exists()) root.mkdirs();
        // OkHttp 连接池默认只留 5 条空闲连接；我们用 32 并发拉同一台服务器，
        // 不放大池子的话连接会被反复关闭重建，每块都重新 TLS 握手。
        try { System.setProperty("http.maxConnections", "48"); } catch (Throwable ignored) {}
        loadManifest();
    }

    public void attachWebView(WebView v) { this.wv = v; }

    /* ================= 元数据 ================= */

    private synchronized void loadManifest() {
        meta.clear();
        index.clear();
        try {
            if (!manifest.exists()) return;
            StringBuilder sb = new StringBuilder();
            BufferedReader br = new BufferedReader(new FileReader(manifest));
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            JSONArray arr = new JSONArray(sb.toString());
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String id = o.optString("id");
                if (id.isEmpty()) continue;
                meta.put(id, o);
                index.put(id, scanPackKeys(id));
            }
        } catch (Throwable ignored) {}
    }

    private synchronized void saveManifest() {
        try {
            JSONArray arr = new JSONArray();
            for (JSONObject o : meta.values()) arr.put(o);
            FileOutputStream fos = new FileOutputStream(manifest);
            fos.write(arr.toString().getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) {}
    }

    /** 扫描磁盘上已存在的瓦片，重建索引（用于 App 重启后恢复）。 */
    private Set<String> scanPackKeys(String packId) {
        Set<String> set = Collections.synchronizedSet(new HashSet<String>());
        File dir = new File(root, packId);
        if (!dir.exists()) return set;
        File[] layers = dir.listFiles();
        if (layers == null) return set;
        for (File lf : layers) {
            if (!lf.isDirectory()) continue;
            String layer = lf.getName();
            File[] zs = lf.listFiles();
            if (zs == null) continue;
            for (File zf : zs) {
                if (!zf.isDirectory()) continue;
                String z = zf.getName();
                File[] xs = zf.listFiles();
                if (xs == null) continue;
                for (File xf : xs) {
                    if (!xf.isDirectory()) continue;
                    String x = xf.getName();
                    File[] ys = xf.listFiles();
                    if (ys == null) continue;
                    for (File yf : ys) {
                        String nm = yf.getName();
                        int dot = nm.lastIndexOf('.');
                        String y = dot > 0 ? nm.substring(0, dot) : nm;
                        set.add(layer + "/" + z + "/" + x + "/" + y);
                    }
                }
            }
        }
        return set;
    }

    public synchronized String listPacks() {
        JSONArray arr = new JSONArray();
        try {
            for (JSONObject o : meta.values()) {
                JSONObject c = new JSONObject();
                c.put("id", o.optString("id"));
                c.put("name", o.optString("name"));
                c.put("lng", o.optDouble("lng"));
                c.put("lat", o.optDouble("lat"));
                c.put("radius", o.optInt("radius"));
                c.put("zmax", o.optInt("zmax"));
                c.put("count", o.optInt("count"));
                c.put("size", o.optLong("size"));
                c.put("createdAt", o.optLong("createdAt"));
                c.put("src", o.optString("src"));
                Set<String> keys = index.get(o.optString("id"));
                int demN = 0;
                if (keys != null) { synchronized (this) { for (String kk : keys) if (kk.startsWith("dem/")) demN++; } }
                c.put("demCount", demN);
                arr.put(c);
            }
        } catch (Throwable ignored) {}
        return arr.toString();
    }

    public synchronized boolean deletePack(String id) {
        try {
            File dir = new File(root, id);
            deleteRecursive(dir);
            meta.remove(id);
            index.remove(id);
            saveManifest();
            return true;
        } catch (Throwable t) { return false; }
    }

    private void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursive(k);
        f.delete();
    }

    /* ================= 查询（供 JS 判断本地是否已有瓦片） ================= */

    /** 返回本地瓦片 URL（不存在返回 null）。JS 每帧对可见瓦片调用一次。 */
    public String localTileUrl(String layer, int z, int x, int y) {
        String key = layer + "/" + z + "/" + x + "/" + y;
        synchronized (this) {
            for (Map.Entry<String, Set<String>> e : index.entrySet()) {
                if (e.getValue().contains(key)) {
                    return "http://localtiles/" + e.getKey() + "/" + layer + "/" + z + "/" + x + "/" + y;
                }
            }
        }
        return null;
    }

    /** 重命名离线包（补写行政区域名时用） */
    public synchronized boolean renamePack(String packId, String name, String region) {
        try {
            JSONObject o = meta.get(packId);
            if (o == null) return false;
            if (name != null && !name.isEmpty()) o.put("name", name);
            if (region != null && !region.isEmpty()) o.put("region", region);
            meta.put(packId, o);
            saveManifest();
            return true;
        } catch (Throwable t) { return false; }
    }

    /** 瓦片根目录（面对面迁移时直接往里拷包） */
    public File tileRoot() { return root; }

    /** 迁移进来的离线包：合并元数据 + 重新扫盘建立索引，然后通知 JS 刷新列表 */
    public synchronized void importPacks(JSONArray arr) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            try {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id");
                if (id == null || id.isEmpty()) continue;
                Set<String> keys = scanPackKeys(id);
                int demN = 0;
                for (String k : keys) if (k.startsWith("dem/")) demN++;
                o.put("demCount", demN);
                o.put("count", keys.size() - demN);
                meta.put(id, o);
                index.put(id, keys);
            } catch (Throwable ignored) {}
        }
        saveManifest();
        final WebView v = wv;
        if (v != null) {
            v.post(new Runnable() {
                @Override public void run() {
                    try { v.evaluateJavascript("window.__packsChanged && window.__packsChanged()", null); } catch (Throwable ignored) {}
                }
            });
        }
    }

    /** 按 layer/z/x/y 找到本地瓦片文件（跨包搜索） */
    public File findTile(String layer, int z, int x, int y) {
        String key = layer + "/" + z + "/" + x + "/" + y;
        synchronized (this) {
            for (Map.Entry<String, Set<String>> e : index.entrySet()) {
                if (e.getValue().contains(key)) return readTileFile(e.getKey(), layer, z, x, y);
            }
        }
        return null;
    }

    /** 供 WebView 拦截使用：读取本地瓦片文件。 */
    public File readTileFile(String packId, String layer, int z, int x, int y) {
        File dir = new File(new File(new File(new File(root, packId), layer), String.valueOf(z)), String.valueOf(x));
        File abs = new File(dir, y + ".bin");
        return abs.exists() ? abs : null;
    }

    /* ================= 下载 ================= */

    private static int[] tileXY(double lng, double lat, int z) {
        int n = 1 << z;
        double fx = (lng + 180.0) / 360.0 * n;
        double s = Math.sin(Math.toRadians(lat));
        if (s > 0.9999) s = 0.9999;
        if (s < -0.9999) s = -0.9999;
        double fy = (0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI)) * n;
        int x = (int) Math.floor(fx);
        int y = (int) Math.floor(fy);
        if (x < 0) x = 0; if (x > n - 1) x = n - 1;
        if (y < 0) y = 0; if (y > n - 1) y = n - 1;
        return new int[]{x, y};
    }

    private static String buildUrl(String src, String tdtKey, int z, int x, int y) {
        if ("dem".equals(src)) {
            // Terrarium 高程瓦片（RGB 编码高程），全球公开、无需密钥
            return "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/" + z + "/" + x + "/" + y + ".png";
        }
        if ("tdt".equals(src)) {
            int sub = (x + y) % 8;
            return "https://t" + sub + ".tianditu.gov.cn/img_w/wmts?SERVICE=WMTS&REQUEST=GetTile"
                    + "&VERSION=1.0.0&LAYER=img&STYLE=default&TILEMATRIXSET=w&FORMAT=tiles"
                    + "&TILEMATRIX=" + z + "&TILEROW=" + y + "&TILECOL=" + x + "&tk=" + tdtKey;
        }
        return "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/"
                + z + "/" + y + "/" + x;
    }

    /**
     * 候选地址列表。DEM 有 3 个等价地址（同一个 S3 桶的不同域名形式）：
     * 主域名 s3.amazonaws.com 在部分手机/路由器上会被 DNS 劫持或被代理指向本地，
     * 表现为"离线下载等高线全部失败"、在线等高线也刷不出来 —— 失败自动换下一个。
     */
    private static String[] buildUrls(String src, String tdtKey, int z, int x, int y) {
        if ("dem".equals(src)) {
            String p = z + "/" + x + "/" + y + ".png";
            String[] all = new String[]{
                    "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/" + p,
                    "https://elevation-tiles-prod.s3.amazonaws.com/terrarium/" + p,
                    "https://elevation-tiles-prod.s3.us-east-1.amazonaws.com/terrarium/" + p
            };
            String good = demGoodHost;
            // ① 拉黑中的源直接跳过（被劫持的那个每块都白试一次，白白拖慢整批下载）
            // ② 上次成功的源排最前
            java.util.List<String> ok = new java.util.ArrayList<String>();
            java.util.List<String> rest = new java.util.ArrayList<String>();
            for (String u : all) {
                String h = hostOf(u);
                if (hostBanned(h)) continue;
                if (good != null && good.length() > 0 && u.startsWith(good)) ok.add(0, u);
                else rest.add(u);
            }
            ok.addAll(rest);
            if (ok.isEmpty()) {           // 全部被拉黑：宁可慢也别全灭，放开重新试
                hostFail.clear();
                for (String u : all) ok.add(u);
            }
            return ok.toArray(new String[0]);
        }
        return new String[]{buildUrl(src, tdtKey, z, x, y)};
    }

    public boolean isRunning() { return running; }

    public void cancel() { cancelled.set(true); }

    /** 在后台线程启动下载。progress 通过 window.__packProgress 回传。 */
    public void download(final String packId, final String name, final double lng, final double lat,
                         final int radius, final int maxZ, final String src, final String tdtKey) {
        download(packId, name, lng, lat, radius, maxZ, src, tdtKey, false);
    }

    public void download(final String packId, final String name, final double lng, final double lat,
                         final int radius, final int maxZ, final String src, final String tdtKey,
                         final boolean withDem) {
        if (running) {
            emit("window.__packState && window.__packState('busy')");
            return;
        }
        running = true;
        cancelled.set(false);
        new Thread(new Runnable() {
            @Override public void run() { doDownload(packId, name, lng, lat, radius, maxZ, src, tdtKey, withDem); }
        }).start();
    }

    private void doDownload(String packId, String name, double lng, double lat,
                            int radius, int maxZ, String src, String tdtKey, boolean withDem) {
        try {
            String layer = "tdt".equals(src) ? "img" : "esri";
            List<int[]> jobs = new ArrayList<int[]>();
            double dLat = radius / 110540.0;
            double cosLat = Math.cos(Math.toRadians(lat));
            if (cosLat < 0.01) cosLat = 0.01;
            double dLng = radius / (111320.0 * cosLat);
            for (int z = 10; z <= maxZ; z++) {
                int[] a = tileXY(lng - dLng, lat + dLat, z);
                int[] b = tileXY(lng + dLng, lat - dLat, z);
                int x0 = Math.min(a[0], b[0]), x1 = Math.max(a[0], b[0]);
                int y0 = Math.min(a[1], b[1]), y1 = Math.max(a[1], b[1]);
                for (int tx = x0; tx <= x1; tx++)
                    for (int ty = y0; ty <= y1; ty++)
                        jobs.add(new int[]{z, tx, ty});
            }
            // 需要等高线时，同一片区域再下一层 DEM 瓦片（layer=dem）
            final List<String> taskLayer = new ArrayList<String>();
            final List<String> taskSrc = new ArrayList<String>();
            final List<int[]> all = new ArrayList<int[]>();
            for (int[] j : jobs) { all.add(j); taskLayer.add(layer); taskSrc.add(src); }
            if (withDem) {
                for (int[] j : jobs) { all.add(j); taskLayer.add("dem"); taskSrc.add("dem"); }
            }
            final List<int[]> tasks = all;
            final int total = tasks.size();
            if (total == 0) {
                emit("window.__packState && window.__packState('empty')");
                running = false;
                return;
            }
            emitProgress(0, total, 0, 0);

            File packDir = new File(root, packId);
            packDir.mkdirs();
            final AtomicInteger done = new AtomicInteger(0);
            final AtomicInteger ok = new AtomicInteger(0);
            final AtomicInteger failed = new AtomicInteger(0);
            final AtomicInteger cursor = new AtomicInteger(0);
            final long startMs = System.currentTimeMillis();
            final Object lock = new Object();
            dlBytes.set(0);
            dlNetBytes.set(0);
            dlStartMs = startMs;
            dlWakeAcquire();

            // 并发：这条线路到 AWS 单连接只有 6~9KB/s，实测聚合基本线性 —— 并发就是唯一的提速杠杆。
            // 32 个连接约 4 倍于原来的 8 个；每块 80KB 内存，32 块峰值才 2.5MB，安全。
            int conc = withDem ? 32 : ("tdt".equals(src) ? 8 : 16);
            List<Thread> threads = new ArrayList<Thread>();
            for (int i = 0; i < conc; i++) {
                Thread t = new Thread(new Runnable() {
                    @Override public void run() {
                        while (true) {
                            if (cancelled.get()) return;
                            int i = cursor.getAndIncrement();
                            if (i >= total) return;
                            int[] j = tasks.get(i);
                            int got = fetchOne(packDir, taskLayer.get(i), j[0], j[1], j[2], taskSrc.get(i), tdtKey);
                            if (got == -2) return;   // 已取消：立刻收手
                            if (got >= 0) { ok.incrementAndGet(); if (got > 0) dlBytes.addAndGet(got); }
                            else failed.incrementAndGet();
                            int d = done.incrementAndGet();
                            if (d % 5 == 0 || d == total) {
                                emitProgress(d, total, ok.get(), failed.get());
                            }
                        }
                    }
                });
                threads.add(t);
                t.start();
            }
            for (Thread t : threads) {
                try { t.join(); } catch (Throwable ignored) {}
            }

            long cost = System.currentTimeMillis() - startMs;
            if (cancelled.get()) {
                // 取消：先立刻回 UI，清理半成品丢给后台线程（大包删起来要好几秒，别让用户干等）
                running = false;
                emit("window.__packState && window.__packState('cancelled')");
                final File pd = packDir;
                new Thread(new Runnable() {
                    @Override public void run() {
                        try { deleteRecursive(pd); } catch (Throwable ignored) {}
                    }
                }).start();
                return;
            }
            int okN = ok.get(), failN = failed.get();
            // 重建索引并写入元数据
            Set<String> keys = scanPackKeys(packId);
            synchronized (this) { index.put(packId, keys); }
            long bytes = dirSize(packDir);
            try {
                JSONObject o = new JSONObject();
                o.put("id", packId);
                o.put("name", name);
                o.put("lng", lng);
                o.put("lat", lat);
                o.put("radius", radius);
                o.put("zmax", maxZ);
                o.put("count", keys.size());
                o.put("size", bytes);
                o.put("createdAt", System.currentTimeMillis());
                o.put("src", src);
                int demN = 0;
                for (String kk : keys) if (kk.startsWith("dem/")) demN++;
                o.put("demCount", demN);
                o.put("count", keys.size() - demN);
                synchronized (this) { meta.put(packId, o); saveManifest(); }
            } catch (Throwable ignored) {}

            final int fOk = okN, fFail = failN, fKeys = keys.size();
            final long fBytes = bytes;
            ui.post(new Runnable() {
                @Override public void run() {
                    emit("window.__packProgress && window.__packProgress(" + total + "," + total + "," + fOk + "," + fFail + ")");
                    emit("window.__packDone && window.__packDone('" + packId + "'," + fOk + "," + fFail + "," + fKeys + "," + fBytes + ")");
                }
            });
        } catch (Throwable t) {
            emit("window.__packState && window.__packState('error')");
        } finally {
            dlWakeRelease();
            running = false;
        }
    }

    /** 给已有离线包补下等高线高程瓦片（layer=dem） */
    public void downloadDem(final String packId) {
        if (running) {
            emit("window.__packState && window.__packState('busy')");
            return;
        }
        running = true;
        cancelled.set(false);
        new Thread(new Runnable() {
            @Override public void run() { doDownloadDem(packId); }
        }).start();
    }

    private void doDownloadDem(String packId) {
        try {
            JSONObject o;
            synchronized (this) { o = meta.get(packId); }
            if (o == null) {
                emit("window.__packState && window.__packState('error')");
                running = false;
                return;
            }
            double lng = o.optDouble("lng"), lat = o.optDouble("lat");
            int radius = o.optInt("radius", 20000), maxZ = o.optInt("zmax", 15);
            List<int[]> jobs = new ArrayList<int[]>();
            double dLat = radius / 110540.0;
            double cosLat = Math.cos(Math.toRadians(lat));
            if (cosLat < 0.01) cosLat = 0.01;
            double dLng = radius / (111320.0 * cosLat);
            for (int z = 10; z <= maxZ; z++) {
                int[] a = tileXY(lng - dLng, lat + dLat, z);
                int[] b = tileXY(lng + dLng, lat - dLat, z);
                int x0 = Math.min(a[0], b[0]), x1 = Math.max(a[0], b[0]);
                int y0 = Math.min(a[1], b[1]), y1 = Math.max(a[1], b[1]);
                for (int tx = x0; tx <= x1; tx++)
                    for (int ty = y0; ty <= y1; ty++)
                        jobs.add(new int[]{z, tx, ty});
            }
            final int total = jobs.size();
            if (total == 0) {
                emit("window.__packState && window.__packState('empty')");
                running = false;
                return;
            }
            emitProgress(0, total, 0, 0);
            File packDir = new File(root, packId);
            packDir.mkdirs();
            final AtomicInteger done = new AtomicInteger(0);
            final AtomicInteger ok = new AtomicInteger(0);
            final AtomicInteger failed = new AtomicInteger(0);
            final AtomicInteger cursor = new AtomicInteger(0);
            dlBytes.set(0);
            dlNetBytes.set(0);
            dlStartMs = System.currentTimeMillis();
            dlWakeAcquire();
            List<Thread> threads = new ArrayList<Thread>();
            // 补下等高线：单连接只有 6~9KB/s，靠并发把带宽吃满（32 连接 ≈ 原来的 4 倍）
            for (int i = 0; i < 32; i++) {
                Thread t = new Thread(new Runnable() {
                    @Override public void run() {
                        while (true) {
                            if (cancelled.get()) return;
                            int i = cursor.getAndIncrement();
                            if (i >= total) return;
                            int[] j = jobs.get(i);
                            // 已经有了就跳过：只补缺的那些，不重下（补下时最常见的就是"只差几个层级"）
                            File have = readTileFile(packId, "dem", j[0], j[1], j[2]);
                            int got;
                            if (have != null && have.exists() && have.length() > 100) {
                                got = 0;
                            } else {
                                got = fetchOne(packDir, "dem", j[0], j[1], j[2], "dem", "");
                            }
                            if (got == -2) return;   // 已取消：立刻收手
                            if (got >= 0) { ok.incrementAndGet(); if (got > 0) dlBytes.addAndGet(got); }
                            else failed.incrementAndGet();
                            int d = done.incrementAndGet();
                            if (d % 5 == 0 || d == total) emitProgress(d, total, ok.get(), failed.get());
                        }
                    }
                });
                threads.add(t);
                t.start();
            }
            for (Thread t : threads) { try { t.join(); } catch (Throwable ignored) {} }
            if (cancelled.get()) {
                emit("window.__packState && window.__packState('cancelled')");
                running = false;
                return;
            }
            Set<String> keys = scanPackKeys(packId);
            int demN = 0;
            for (String kk : keys) if (kk.startsWith("dem/")) demN++;
            synchronized (this) {
                index.put(packId, keys);
                o.put("demCount", demN);
                o.put("count", keys.size() - demN);
                o.put("size", dirSize(packDir));
                meta.put(packId, o);
                saveManifest();
            }
            emit("window.__packDemDone && window.__packDemDone('" + packId + "'," + ok.get() + "," + failed.get() + "," + demN + ")");
        } catch (Throwable t) {
            emit("window.__packState && window.__packState('error')");
        } finally {
            dlWakeRelease();
            running = false;
        }
    }

    /** 删除某个离线包的等高线数据（不动底图瓦片） */
    public synchronized boolean deleteDem(String packId) {
        try {
            File d = new File(new File(root, packId), "dem");
            deleteRecursive(d);
            Set<String> keys = scanPackKeys(packId);
            index.put(packId, keys);
            JSONObject o = meta.get(packId);
            if (o != null) {
                o.put("demCount", 0);
                o.put("count", keys.size());
                o.put("size", dirSize(new File(root, packId)));
                meta.put(packId, o);
                saveManifest();
            }
            emit("window.__packDemDeleted && window.__packDemDeleted('" + packId + "')");
            return true;
        } catch (Throwable t) { return false; }
    }

    /** 下载一张瓦片：返回字节数；0 = 已存在跳过；-1 = 失败 */
    private int fetchOne(File packDir, String layer, int z, int x, int y, String src, String tdtKey) {
        try {
            File dir = new File(new File(new File(packDir, layer), String.valueOf(z)), String.valueOf(x));
            File out = new File(dir, y + ".bin");
            if (out.exists() && out.length() > 0) return 0; // 已下载过
            if (!dir.exists()) dir.mkdirs();
            // 依次尝试候选地址：主域名被劫持/被代理拦掉时自动换下一个
            for (String urlStr : buildUrls(src, tdtKey, z, x, y)) {
                int r = fetchOneUrl(urlStr, out, layer, src);
                if (r >= 0) {
                    if ("dem".equals(src)) {
                        demGoodHost = hostOf(urlStr);
                        hostOk(demGoodHost);
                    }
                    return r;
                }
                if (r == -2) return -2;   // 用户取消：立刻收手，不再试下一个源
                if ("dem".equals(src)) hostFailed(hostOf(urlStr));   // 记失败：连续失败就拉黑，别让每块都白撞一次
            }
            return -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    private int fetchOneUrl(String urlStr, File out, String layer, String src) {
        HttpURLConnection conn = null;
        long t0 = System.currentTimeMillis();
        long tHead = 0L;
        int code = 0, got2 = 0;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(12000);
            conn.setRequestProperty("User-Agent", UA);
            // 注意：这里绝对不要手动设 "Connection: keep-alive"。
            // Android 的 HttpURLConnection 底层是 OkHttp，显式设置 Connection 头会让 OkHttp
            // 放弃自己的连接池管理，导致每块瓦片都重新做 DNS+TCP+TLS 握手（国内到 AWS
            // 握手要 1~2 秒，比传输本身还贵）。不设这个头，OkHttp 默认就会自动复用连接。
            conn.setRequestProperty("Accept", "image/webp,image/*,*/*;q=0.8");
            if ("tdt".equals(src)) conn.setRequestProperty("Referer", "http://localhost");
            code = conn.getResponseCode();
            tHead = System.currentTimeMillis() - t0;
            if (code != 200) return -1;
            InputStream is = conn.getInputStream();
            // DEM 高程瓦片：下载后转「差分 int16 + zlib」压缩存储，省 ~80% 空间（Terrarium PNG 无损，单块比卫星 JPEG 大 10 倍）
            if ("dem".equals(layer)) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = is.read(buf)) > 0) {
                    if (cancelled.get()) {   // 取消：立刻收手，别等整块下完
                        try { is.close(); } catch (Throwable ignored) {}
                        out.delete();
                        return -2;
                    }
                    baos.write(buf, 0, n);
                    dlNetBytes.addAndGet(n);
                    got2 += n;
                }
                is.close();
                byte[] png = baos.toByteArray();
                if (png.length < 200) { out.delete(); return -1; } // 太小，多半是错误页
                byte[] compressed = compressDemPng(png);
                FileOutputStream fos = new FileOutputStream(out);
                fos.write(compressed);
                fos.close();
                return compressed.length;
            }
            FileOutputStream fos = new FileOutputStream(out);
            byte[] buf = new byte[16384];
            int n, total = 0;
            while ((n = is.read(buf)) > 0) {
                if (cancelled.get()) {   // 取消：立刻收手
                    try { is.close(); } catch (Throwable ignored) {}
                    try { fos.close(); } catch (Throwable ignored) {}
                    out.delete();
                    return -2;
                }
                fos.write(buf, 0, n);
                total += n;
                dlNetBytes.addAndGet(n);
            }
            fos.close();
            is.close();
            got2 = total;
            if (total < 200) { out.delete(); return -1; } // 太小，多半是错误页
            return total;
        } catch (Throwable t) {
            return -1;
        } finally {
            // 埋点：真要看瓶颈在哪（握手慢 / 传输慢 / 被拒），日志里一目了然
            try {
                long all = System.currentTimeMillis() - t0;
                if (all > 1500 || code != 200) {
                    android.util.Log.i("HGDL", layer + " " + hostOf(urlStr).replace("https://", "")
                            + " code=" + code + " head=" + tHead + "ms all=" + all + "ms net=" + got2 + "B");
                }
            } catch (Throwable ignored) {}
        }
        // 注意：不调 disconnect()，让连接回池子给下一张瓦片复用
    }

    /** 把一张 Terrarium 高程 PNG 解成 int16（1m 精度）→ 差分编码 → zlib 压缩。
     *  高程数据平滑连续，差分后几乎全接近 0，zlib 压缩率极高（实测 111KB → ~20KB）。
     *  输出格式：首字节 'D'（魔数标记新格式） + zlib(差分 int16 小端)。 */
    private byte[] compressDemPng(byte[] png) {
        try {
            Bitmap bmp = BitmapFactory.decodeByteArray(png, 0, png.length);
            if (bmp == null) return png; // 解码失败，回退存原样
            int w = bmp.getWidth(), h = bmp.getHeight();
            int n = w * h;
            if (n != 65536) { bmp.recycle(); return png; } // 非 256x256，回退
            int[] argb = new int[n];
            bmp.getPixels(argb, 0, w, 0, 0, w, h);
            bmp.recycle();
            byte[] raw = new byte[n * 2];
            short prev = 0;
            for (int i = 0; i < n; i++) {
                int c = argb[i];
                int r = (c >> 16) & 0xff, g = (c >> 8) & 0xff, b = c & 0xff;
                // 整数运算（原来用 double + Math.round，65536 次浮点拖慢整条流水线）：
                // r*256 + g + round(b/256) - 32768，round(b/256) = (b+128)>>8
                int v = ((r << 8) + g + ((b + 128) >> 8)) - 32768;
                short d = (short) (v - prev);
                prev = (short) v;
                raw[i * 2] = (byte) (d & 0xff);
                raw[i * 2 + 1] = (byte) ((d >> 8) & 0xff);
            }
            // 压缩级别 9 → 3：level 9 在手机上非常吃 CPU（6~8 个下载线程同时压），
            // 压缩率只多省一点点，体积从 ~20KB 变 ~25KB，换来成倍的下载速度
            Deflater def = new Deflater(3);
            def.setInput(raw);
            def.finish();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            while (!def.finished()) {
                int c = def.deflate(buf);
                bos.write(buf, 0, c);
            }
            def.end();
            byte[] comp = bos.toByteArray();
            byte[] out = new byte[comp.length + 1];
            out[0] = 'D';
            System.arraycopy(comp, 0, out, 1, comp.length);
            return out;
        } catch (Throwable t) {
            return png;
        }
    }

    /** 解压新格式 DEM（'D' + zlib(差分 int16)），还原成 int16 高程数组（小端）。
     *  返回 null 表示不是新格式（旧 PNG 包），调用方回退原样读取。 */
    public byte[] decompressDem(File f) {
        try {
            byte[] all = readAll(f);
            if (all == null || all.length < 2 || all[0] != 'D') return null;
            Inflater inf = new Inflater();
            inf.setInput(all, 1, all.length - 1);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            while (!inf.finished()) {
                int c = inf.inflate(buf);
                if (c <= 0) break;
                bos.write(buf, 0, c);
            }
            inf.end();
            byte[] raw = bos.toByteArray();
            int n = raw.length / 2;
            byte[] elev = new byte[n * 2];
            short prev = 0;
            for (int i = 0; i < n; i++) {
                short d = (short) ((raw[i * 2] & 0xff) | (raw[i * 2 + 1] << 8));
                prev = (short) (prev + d);
                elev[i * 2] = (byte) (prev & 0xff);
                elev[i * 2 + 1] = (byte) ((prev >> 8) & 0xff);
            }
            return elev;
        } catch (Throwable t) {
            return null;
        }
    }

    private byte[] readAll(File f) {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            byte[] b = new byte[(int) f.length()];
            int off = 0, n;
            while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
            in.close();
            return b;
        } catch (Throwable t) { return null; }
    }

    private long dirSize(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        long s = 0;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) s += dirSize(k);
        return s;
    }

    private void emitProgress(int done, int total, int ok, int failed) {
        long ms = dlStartMs > 0 ? (System.currentTimeMillis() - dlStartMs) : 0;
        emit("window.__packProgress && window.__packProgress(" + done + "," + total + "," + ok + ","
                + failed + "," + dlNetBytes.get() + "," + ms + ")");
    }

    /** 下载期间持一把 CPU 唤醒锁：回到桌面/锁屏时 CPU 会进 suspend，下载线程被挂起，
     *  表现就是"切出去再回来，网速掉到几十 K" */
    private void dlWakeAcquire() {
        try {
            if (dlWake == null) {
                android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                dlWake = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "HikersGo:offline");
                dlWake.setReferenceCounted(false);
            }
            if (!dlWake.isHeld()) dlWake.acquire(6L * 3600 * 1000);
        } catch (Throwable ignored) {}
    }

    private void dlWakeRelease() {
        try { if (dlWake != null && dlWake.isHeld()) dlWake.release(); } catch (Throwable ignored) {}
    }

    private void emit(final String js) {
        final WebView v = wv;
        if (v == null) return;
        v.post(new Runnable() {
            @Override public void run() {
                try { v.evaluateJavascript(js, null); } catch (Throwable ignored) {}
            }
        });
    }
}
