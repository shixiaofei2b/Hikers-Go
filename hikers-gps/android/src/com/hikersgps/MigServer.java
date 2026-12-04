package com.hikersgps;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 面对面迁移（局域网直传，类 AirDrop / QQ 面对面）：
 *
 * 发送端：把要迁移的内容（轨迹 JSON / 设置 / 照片 / 离线地图包含等高线）
 *        打成一个 ZIP 直接流给 socket（STORED 无压缩，长度可精确计算 → 接收端有真实进度条），
 *        同时每秒 UDP 广播自己的名字与端口。
 * 接收端：监听 UDP 广播列出附近设备，点一下就从对方 HTTP 拉整包到本地缓存，
 *        原生解压：照片进 files/photos，离线包进 files/tiles/<id>，元数据合并进 packs.json，
 *        然后 JS 通过分块读取接口把 tracks/settings/marks 取回去落库。
 * 全程不经过互联网，手机热点 / 同一 Wi-Fi 下可用。
 */
public class MigServer {
    private static final int BEACON_PORT = 45678;
    private static final String MAGIC = "HG_MIG2|";

    private final Context ctx;
    private final TileStore tiles;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private WebView wv;

    /* ===== 发送端 ===== */
    private ServerSocket ss;
    private DatagramSocket udpOut;
    private Thread srv, beacon;
    private volatile boolean sending = false;
    private String devName = "Hikers Go";
    private int port = 0;
    private final List<Entry> entries = new ArrayList<Entry>();
    private long totalSize = 0;

    /* ===== 接收端 ===== */
    private DatagramSocket udpIn;
    private Thread scanner;
    private volatile boolean scanning = false;
    private final Map<String, String> found = new LinkedHashMap<String, String>();

    private static class Entry {
        String name;
        File file;
        byte[] data;
        long size;
        long crc;
        long offset;
    }

    public MigServer(Context ctx, TileStore tiles) {
        this.ctx = ctx;
        this.tiles = tiles;
    }

    public void attachWebView(WebView v) { this.wv = v; }

    /* ============================================================
     *                      发送端
     * ============================================================ */

    /**
     * @param specJson {"tracks":"<b64>","marks":"<b64>","settings":"<b64>",
     *                  "photoKeys":["k1"],"packIds":["p1"],"packsMeta":[{...}],"info":"<b64>"}
     * @return 端口号（0 = 失败）
     */
    public int startSend(final String specJson, final String name) {
        stopSend();
        devName = (name == null || name.trim().isEmpty()) ? "Hikers Go" : name.trim();
        try {
            entries.clear();
            totalSize = 0;
            JSONObject spec = new JSONObject(specJson == null ? "{}" : specJson);

            putJson("data/tracks.json", spec.optString("tracks", ""));
            putJson("data/marks.json", spec.optString("marks", ""));
            putJson("data/settings.json", spec.optString("settings", ""));
            JSONArray meta = spec.optJSONArray("packsMeta");
            if (meta != null && meta.length() > 0) {
                addBytes("data/packs.json", meta.toString().getBytes("UTF-8"));
            }
            putJson("data/info.json", spec.optString("info", ""));

            // 记录点照片（原图 + 缩略图）
            File photoDir = new File(ctx.getFilesDir(), "photos");
            JSONArray keys = spec.optJSONArray("photoKeys");
            if (keys != null) {
                for (int i = 0; i < keys.length(); i++) {
                    String k = keys.optString(i);
                    if (k == null || k.isEmpty() || k.contains("/") || k.contains("..")) continue;
                    File f = new File(photoDir, k);
                    if (f.exists()) addFile("photos/" + k, f);
                    File t = new File(photoDir, k + "_t");
                    if (t.exists()) addFile("photos/" + k + "_t", t);
                }
            }

            // 离线地图包（整目录，dem/ 层就是等高线数据）
            JSONArray packIds = spec.optJSONArray("packIds");
            if (packIds != null && tiles != null) {
                File root = tiles.tileRoot();
                for (int i = 0; i < packIds.length(); i++) {
                    String id = packIds.optString(i);
                    if (id == null || id.isEmpty() || id.contains("/") || id.contains("..")) continue;
                    File dir = new File(root, id);
                    if (!dir.isDirectory()) continue;
                    addTree("packs/" + id, dir, dir);
                }
            }

            // 计算总长度（STORED zip：本地头 + 数据 + 中央目录 + EOCD）
            long off = 0;
            for (Entry e : entries) {
                e.offset = off;
                int nl = e.name.getBytes("UTF-8").length;
                off += 30 + nl + e.size + (e.crc < 0 ? 16 : 0);
            }
            long cdStart = off;
            long cdSize = 0;
            for (Entry e : entries) cdSize += 46 + e.name.getBytes("UTF-8").length;
            totalSize = cdStart + cdSize + 22;

            ss = new ServerSocket(0);
            port = ss.getLocalPort();
            sending = true;
            srv = new Thread(new Runnable() {
                @Override public void run() {
                    while (sending) {
                        try {
                            final Socket s = ss.accept();
                            new Thread(new Runnable() {
                                @Override public void run() { serve(s); }
                            }).start();
                        } catch (Throwable t) { break; }
                    }
                }
            });
            srv.start();

            udpOut = new DatagramSocket();
            udpOut.setBroadcast(true);
            beacon = new Thread(new Runnable() {
                @Override public void run() {
                    while (sending) {
                        try {
                            String msg = MAGIC + devName + "|" + port + "|" + totalSize + "|" + entries.size();
                            byte[] b = msg.getBytes("UTF-8");
                            udpOut.send(new DatagramPacket(b, b.length,
                                    InetAddress.getByName("255.255.255.255"), BEACON_PORT));
                        } catch (Throwable ignored) {}
                        try { Thread.sleep(1000); } catch (Throwable ignored) {}
                    }
                }
            });
            beacon.start();
            return port;
        } catch (Throwable t) {
            try { stopSend(); } catch (Throwable ignored) {}
            return 0;
        }
    }

    private void putJson(String name, String b64) {
        if (b64 == null || b64.isEmpty()) return;
        try {
            addBytes(name, android.util.Base64.decode(b64, android.util.Base64.DEFAULT));
        } catch (Throwable ignored) {}
    }

    private void addBytes(String name, byte[] b) {
        if (b == null) return;
        try {
            Entry e = new Entry();
            e.name = name;
            e.data = b;
            e.size = b.length;
            CRC32 c = new CRC32();
            c.update(b);
            e.crc = c.getValue();
            entries.add(e);
        } catch (Throwable ignored) {}
    }

    private void addFile(String name, File f) {
        try {
            if (!f.isFile() || f.length() <= 0) return;
            Entry e = new Entry();
            e.name = name;
            e.file = f;
            e.size = f.length();
            e.crc = -1;              // -1 = 边传边算（写 data descriptor）
            entries.add(e);
        } catch (Throwable ignored) {}
    }

    private void addTree(String prefix, File dir, File base) {
        try {
            File[] fs = dir.listFiles();
            if (fs == null) return;
            for (File f : fs) {
                if (f.isDirectory()) addTree(prefix, f, base);
                else {
                    String rel = f.getAbsolutePath().substring(base.getAbsolutePath().length() + 1);
                    addFile(prefix + "/" + rel.replace(File.separatorChar, '/'), f);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static long crcOf(File f) throws Exception {
        CRC32 c = new CRC32();
        FileInputStream in = new FileInputStream(f);
        byte[] buf = new byte[32768];
        int n;
        while ((n = in.read(buf)) > 0) c.update(buf, 0, n);
        in.close();
        return c.getValue();
    }

    public void stopSend() {
        sending = false;
        try { if (ss != null) ss.close(); } catch (Throwable ignored) {}
        try { if (udpOut != null) udpOut.close(); } catch (Throwable ignored) {}
        ss = null; udpOut = null;
        entries.clear();
        totalSize = 0;
    }

    public String sendInfo() {
        try {
            JSONObject o = new JSONObject();
            o.put("port", port);
            o.put("size", totalSize);
            o.put("files", entries.size());
            return o.toString();
        } catch (Throwable t) { return "{}"; }
    }

    /* ---- 写一个 STORED（不压缩）ZIP 直接到 socket ---- */
    private void serve(Socket s) {
        try {
            InputStream in = s.getInputStream();
            byte[] req = new byte[2048];
            try { in.read(req); } catch (Throwable ignored) {}

            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 65536);
            String head = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/octet-stream\r\n"
                    + "Content-Length: " + totalSize + "\r\n"
                    + "Access-Control-Allow-Origin: *\r\n"
                    + "Access-Control-Expose-Headers: *\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(head.getBytes("UTF-8"));
            writeZip(out);
            out.flush();
            try { s.close(); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {
            try { s.close(); } catch (Throwable ig2) {}
        }
    }

    private void writeZip(OutputStream out) throws Exception {
        long cdStart = 0;
        for (Entry e : entries) {
            byte[] nm = e.name.getBytes("UTF-8");
            cdStart += 30 + nm.length + e.size + (e.crc < 0 ? 16 : 0);
        }
        // 每个条目最终写入的 CRC（流式条目写完才知道）。不能改写 e.crc，
        // 否则第二次 serve 时 e.crc>=0，输出字节数比 totalSize（含描述符）少，
        // Content-Length 对不上，接收端报 unexpected end of stream。
        long[] outCrc = new long[entries.size()];
        int idx = 0;
        for (Entry e : entries) {
            byte[] nm = e.name.getBytes("UTF-8");
            ByteArrayOutputStream h = new ByteArrayOutputStream(30 + nm.length);
            boolean stream=e.crc<0;
            le32(h, 0x04034b50L);
            le16(h, 20);
            le16(h, stream?0x0808:0x0800);
            le16(h, 0);
            le16(h, 0);
            le16(h, 0x21);
            le32(h, stream?0:Math.max(0,e.crc));
            le32(h, stream?0:e.size);
            le32(h, stream?0:e.size);
            le16(h, nm.length);
            le16(h, 0);
            h.write(nm);
            out.write(h.toByteArray());
            outCrc[idx] = e.crc;
            if (e.data != null) out.write(e.data);
            else if (e.file != null) {
                FileInputStream fi = new FileInputStream(e.file);
                byte[] buf = new byte[65536];
                int n;
                long crc=0;
                if(stream){
                    CRC32 cc=new CRC32();
                    while ((n = fi.read(buf)) > 0) { cc.update(buf,0,n); out.write(buf, 0, n); }
                    crc=cc.getValue();
                }else{
                    while ((n = fi.read(buf)) > 0) out.write(buf, 0, n);
                }
                fi.close();
                if(stream){
                    // 数据描述符：签名 + CRC + 压缩前/后大小
                    ByteArrayOutputStream dd=new ByteArrayOutputStream(16);
                    le32(dd,0x08074b50L);
                    le32(dd,crc);
                    le32(dd,e.size);
                    le32(dd,e.size);
                    out.write(dd.toByteArray());
                    outCrc[idx] = crc;
                }
            }
            idx++;
        }
        long cdSize = 0;
        idx = 0;
        for (Entry e : entries) {
            byte[] nm = e.name.getBytes("UTF-8");
            ByteArrayOutputStream h = new ByteArrayOutputStream(46 + nm.length);
            le32(h, 0x02014b50L);
            le16(h, 20);
            le16(h, 20);
            le16(h, 0x0800);
            le16(h, 0);
            le16(h, 0);
            le16(h, 0x21);
            le32(h, outCrc[idx]);
            le32(h, e.size);
            le32(h, e.size);
            le16(h, nm.length);
            le16(h, 0);
            le16(h, 0);
            le16(h, 0);
            le16(h, 0);
            le32(h, 0);
            le32(h, e.offset);
            h.write(nm);
            byte[] cb = h.toByteArray();
            out.write(cb);
            cdSize += cb.length;
            idx++;
        }
        ByteArrayOutputStream eo = new ByteArrayOutputStream(22);
        le32(eo, 0x06054b50L);
        le16(eo, 0);
        le16(eo, 0);
        le16(eo, entries.size());
        le16(eo, entries.size());
        le32(eo, cdSize);
        le32(eo, cdStart);
        le16(eo, 0);
        out.write(eo.toByteArray());
    }

    private static void le16(OutputStream o, long v) throws Exception {
        o.write((int) (v & 0xff));
        o.write((int) ((v >> 8) & 0xff));
    }

    private static void le32(OutputStream o, long v) throws Exception {
        o.write((int) (v & 0xff));
        o.write((int) ((v >> 8) & 0xff));
        o.write((int) ((v >> 16) & 0xff));
        o.write((int) ((v >> 24) & 0xff));
    }

    /* ============================================================
     *                      接收端
     * ============================================================ */

    public void startScan() {
        if (scanning) return;
        scanning = true;
        found.clear();
        scanner = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    udpIn = new DatagramSocket(null);
                    udpIn.setReuseAddress(true);
                    udpIn.bind(new InetSocketAddress(BEACON_PORT));
                    udpIn.setSoTimeout(800);
                    byte[] buf = new byte[512];
                    while (scanning) {
                        try {
                            DatagramPacket p = new DatagramPacket(buf, buf.length);
                            udpIn.receive(p);
                            String msg = new String(p.getData(), 0, p.getLength(), "UTF-8");
                            if (!msg.startsWith(MAGIC)) continue;
                            String[] a = msg.substring(MAGIC.length()).split("\\|");
                            if (a.length < 4) continue;
                            String ip = p.getAddress().getHostAddress();
                            String key = ip + ":" + a[1];
                            if (!found.containsKey(key)) {
                                found.put(key, a[0] + "|" + ip + "|" + a[1] + "|" + a[2] + "|" + a[3]);
                                pushDevices();
                            }
                        } catch (Throwable ignored) {}
                    }
                } catch (Throwable t) {
                    scanning = false;
                } finally {
                    try { if (udpIn != null) udpIn.close(); } catch (Throwable ignored) {}
                    udpIn = null;
                }
            }
        });
        scanner.start();
    }

    public void stopScan() {
        scanning = false;
        try { if (udpIn != null) udpIn.close(); } catch (Throwable ignored) {}
    }

    public String listDevices() {
        StringBuilder b = new StringBuilder("[");
        for (String v : found.values()) {
            if (b.length() > 1) b.append(',');
            String[] a = v.split("\\|");
            b.append("{\"name\":\"").append(esc(a[0]))
             .append("\",\"ip\":\"").append(a[1])
             .append("\",\"port\":").append(a[2])
             .append(",\"size\":").append(a[3])
             .append(",\"files\":").append(a.length > 4 ? a[4] : "0").append("}");
        }
        return b.append(']').toString();
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }

    private void pushDevices() {
        final String json = listDevices();
        final WebView v = wv;
        if (v == null) return;
        v.post(new Runnable() {
            @Override public void run() {
                try { v.evaluateJavascript("window.__onMigDevices && window.__onMigDevices(" + json + ")", null); } catch (Throwable ignored) {}
            }
        });
    }

    /** 下载并解压对方发来的整包 */
    public void receive(final String ip, final int remotePort, final String token) {
        new Thread(new Runnable() {
            @Override public void run() {
                File tmp = new File(ctx.getCacheDir(), "hg_mig_recv_" + safe(token) + ".zip");
                try {
                    String url = "http://" + ip + ":" + remotePort + "/";
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(6000);
                    c.setReadTimeout(30000);
                    int code = c.getResponseCode();
                    if (code != 200) { done(token, null, "对方无响应（" + code + "）"); return; }
                    long total = c.getContentLength();
                    InputStream in = c.getInputStream();
                    FileOutputStream fos = new FileOutputStream(tmp);
                    byte[] buf = new byte[65536];
                    long loaded = 0;
                    int n, lastPct = -1;
                    while ((n = in.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        loaded += n;
                        int pct = total > 0 ? (int) (loaded * 100 / total) : -1;
                        if (pct != lastPct && (pct < 0 || pct % 2 == 0)) {
                            lastPct = pct;
                            emitProg(token, loaded, total);
                        }
                    }
                    fos.close();
                    in.close();
                    c.disconnect();

                    emitProg(token, total > 0 ? total : loaded, total > 0 ? total : loaded);
                    JSONObject res = extract(tmp);
                    done(token, res, null);
                } catch (Throwable t) {
                    done(token, null, String.valueOf(t.getMessage() == null ? t.toString() : t.getMessage()));
                } finally {
                    try { if (tmp.exists()) tmp.delete(); } catch (Throwable ignored) {}
                }
            }
        }).start();
    }

    private void emitProg(final String token, final long loaded, final long total) {
        final WebView v = wv;
        if (v == null) return;
        v.post(new Runnable() {
            @Override public void run() {
                try {
                    v.evaluateJavascript("window.__migProg && window.__migProg('" + token + "'," + loaded + "," + total + ")", null);
                } catch (Throwable ignored) {}
            }
        });
    }

    private void done(final String token, final JSONObject res, final String err) {
        final WebView v = wv;
        if (v == null) return;
        v.post(new Runnable() {
            @Override public void run() {
                try {
                    if (err != null) {
                        JSONObject o = new JSONObject();
                        o.put("ok", false);
                        o.put("error", err);
                        v.evaluateJavascript("window.__migDone && window.__migDone('" + token + "'," + o + ")", null);
                    } else {
                        v.evaluateJavascript("window.__migDone && window.__migDone('" + token + "'," + res + ")", null);
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    /** 解压：data/* 放到 cacheDir/mig_data（JS 分块读），photos/* 入库，packs/* 落到瓦片根目录并重建索引 */
    private JSONObject extract(File zip) throws Exception {
        File dataDir = new File(ctx.getCacheDir(), "mig_data");
        deleteRec(dataDir);
        dataDir.mkdirs();
        File photoDir = new File(ctx.getFilesDir(), "photos");
        photoDir.mkdirs();
        File tileRoot = tiles == null ? new File(ctx.getFilesDir(), "tiles") : tiles.tileRoot();
        tileRoot.mkdirs();

        int photos = 0, packFiles = 0, dataFiles = 0;
        JSONArray packsMeta = null;

        ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip), 65536));
        ZipEntry e;
        byte[] buf = new byte[65536];
        while ((e = zis.getNextEntry()) != null) {
            String name = e.getName();
            if (name == null || name.contains("..")) continue;
            if (name.startsWith("data/")) {
                String fn = name.substring(5);
                if (fn.isEmpty() || fn.contains("/")) continue;
                File out = new File(dataDir, fn);
                FileOutputStream fo = new FileOutputStream(out);
                int n;
                while ((n = zis.read(buf)) > 0) fo.write(buf, 0, n);
                fo.close();
                dataFiles++;
                if ("packs.json".equals(fn)) {
                    try {
                        ByteArrayOutputStream bo = new ByteArrayOutputStream();
                        FileInputStream fi = new FileInputStream(out);
                        int m;
                        byte[] b2 = new byte[8192];
                        while ((m = fi.read(b2)) > 0) bo.write(b2, 0, m);
                        fi.close();
                        packsMeta = new JSONArray(new String(bo.toByteArray(), "UTF-8"));
                    } catch (Throwable ignored) {}
                }
            } else if (name.startsWith("photos/")) {
                String fn = name.substring(7);
                if (fn.isEmpty() || fn.contains("/")) continue;
                File out = new File(photoDir, fn);
                FileOutputStream fo = new FileOutputStream(out);
                int n;
                while ((n = zis.read(buf)) > 0) fo.write(buf, 0, n);
                fo.close();
                photos++;
            } else if (name.startsWith("packs/")) {
                String rel = name.substring(6);
                if (rel.isEmpty()) continue;
                File out = new File(tileRoot, rel);
                File parent = out.getParentFile();
                if (parent != null) parent.mkdirs();
                FileOutputStream fo = new FileOutputStream(out);
                int n;
                while ((n = zis.read(buf)) > 0) fo.write(buf, 0, n);
                fo.close();
                packFiles++;
            }
        }
        zis.close();

        if (packsMeta != null && tiles != null) tiles.importPacks(packsMeta);

        JSONObject r = new JSONObject();
        r.put("ok", true);
        r.put("photos", photos);
        r.put("packFiles", packFiles);
        r.put("packs", packsMeta == null ? 0 : packsMeta.length());
        r.put("dataFiles", dataFiles);
        return r;
    }

    private static void deleteRec(File f) {
        try {
            if (f == null || !f.exists()) return;
            if (f.isDirectory()) {
                File[] fs = f.listFiles();
                if (fs != null) for (File c : fs) deleteRec(c);
            }
            f.delete();
        } catch (Throwable ignored) {}
    }

    /* ---- JS 分块读取解压出来的 JSON（大数据量不经过 evaluateJavascript） ---- */
    public long dataSize(String name) {
        try {
            File f = new File(new File(ctx.getCacheDir(), "mig_data"), safe(name));
            return f.exists() ? f.length() : 0;
        } catch (Throwable t) { return 0; }
    }

    public String dataChunk(String name, long off, int len) {
        try {
            File f = new File(new File(ctx.getCacheDir(), "mig_data"), safe(name));
            if (!f.exists()) return "";
            if (len <= 0) len = 262144;
            if (off < 0) off = 0;
            long remain = f.length() - off;
            if (remain <= 0) return "";
            int n = (int) Math.min(len, remain);
            byte[] b = new byte[n];
            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r");
            raf.seek(off);
            raf.readFully(b);
            raf.close();
            return android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP);
        } catch (Throwable t) { return ""; }
    }

    private static String safe(String n) {
        if (n == null) return "";
        return n.replace("/", "").replace("..", "").replace("\\", "");
    }

    public void shutdown() { stopSend(); stopScan(); }
}
