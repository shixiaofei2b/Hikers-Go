package com.hikersgps;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.database.Cursor;
import android.provider.DocumentsContract;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.GeolocationPermissions;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import android.util.LruCache;

public class MainActivity extends Activity {
    private static final int PERM_REQ = 100;
    private static final int REQ_CREATE_DOC = 201;
    private static final int REQ_PICK_FILE = 202;
    private static final int REQ_TAKE_PHOTO = 203;
    private static final int REQ_TREE = 205;
    private static final int REQ_BG_LOC = 206;
    private WebView wv;
    private TileStore tileStore;
    MigServer migServer;
    private AndroidBridge bridge;
    private ValueCallback<Uri[]> filePathCallback;
    private String pendingExportContent, pendingExportName, pendingExportMime;
    private byte[] pendingExportBytes;
    private Uri pendingPhotoUri;
    // 从文件管理器「分享 / 用其他应用打开」进来的轨迹，等页面加载完再交给 JS
    private String pendingShareUri, pendingShareName;
    private boolean pageReady = false;
    // 在线瓦片内存缓存（约 8MB）：大幅减少重复请求，来回拖动/缩放时不再“一部分加载不出来”
    private final LruCache<String, CachedTile> tileCache = new LruCache<String, CachedTile>(8 * 1024 * 1024) {
        @Override protected int sizeOf(String key, CachedTile value) { return value.data.length; }
    };

    private static class CachedTile {
        final byte[] data;
        final String mime;
        CachedTile(byte[] d, String m) { data = d; mime = m; }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // 允许 Chrome DevTools 连进来调试 WebView（file:// 页面用 adb forward + CDP 就能直接跑 JS）
        try { WebView.setWebContentsDebuggingEnabled(true); } catch (Throwable ignored) {}
        // 允许 Chrome DevTools 连进来调试 WebView（file:// 页面用 adb forward + CDP 就能直接跑 JS）
        try { WebView.setWebContentsDebuggingEnabled(true); } catch (Throwable ignored) {}
        wv = new WebView(this);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);

        // 原生离线瓦片存储（下载到 App 私有目录，卸载前永久保留）
        tileStore = new TileStore(this);
        tileStore.attachWebView(wv); // 必须挂上 WebView，否则下载进度/完成回调发不到页面
        migServer = new MigServer(this, tileStore);
        migServer.attachWebView(wv);

        // 原生桥：真实 BLE 组网 + 原生 GPS + 指南针 + 离线瓦片
        bridge = new AndroidBridge(this, wv, tileStore);
        wv.addJavascriptInterface(bridge, "AndroidBridge");

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                try {
                    if (QuickNoteArm.pending(MainActivity.this)) {
                        view.evaluateJavascript("try{window.__quickNoteArm&&window.__quickNoteArm()}catch(e){}", null);
                    }
                } catch (Throwable ignored) {}
                deliverShare();
            }

            // 天地图瓦片代理：手机 WebView 里页面来源是 file://，天地图浏览器端密钥
            // 会校验 Referer 并拒绝 file:// 来源。这里拦截瓦片请求，由原生代发并伪装
            // Referer=localhost，同时补 CORS 头，使 <img> 上图与 fetch 离线缓存都正常。
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();

                // 本地离线瓦片：http://localtiles/<packId>/<layer>/<z>/<x>/<y>
                if (url.startsWith("http://localtiles/")) {
                    try {
                        String rest = url.substring("http://localtiles/".length());
                        int q = rest.indexOf('?');
                        if (q >= 0) rest = rest.substring(0, q);
                        String[] p = rest.split("/");
                        if (p.length >= 5) {
                            File f = tileStore.readTileFile(p[0], p[1], Integer.parseInt(p[2]),
                                    Integer.parseInt(p[3]), Integer.parseInt(p[4]));
                            if (f != null) {
                                String mime = sniffMime(f);
                                Map<String, String> headers = new HashMap<>();
                                headers.put("Access-Control-Allow-Origin", "*");
                                headers.put("Cache-Control", "max-age=31536000");
                                return new WebResourceResponse(mime, null, 200, "OK", headers,
                                        new java.io.FileInputStream(f));
                            }
                        }
                    } catch (Throwable ignored) {}
                    return new WebResourceResponse("image/png", null, 404, "Not Found",
                            new HashMap<String, String>(), new java.io.ByteArrayInputStream(new byte[0]));
                }

                boolean isTile = url.contains("tianditu.gov.cn") ||
                        url.contains("arcgisonline.com") ||
                        url.contains("virtualearth.net");
                if (isTile) {
                    CachedTile hit = tileCache.get(url);
                    if (hit != null) {
                        Map<String, String> h = new HashMap<>();
                        h.put("Access-Control-Allow-Origin", "*");
                        h.put("Cache-Control", "max-age=86400");
                        return new WebResourceResponse(hit.mime, null, 200, "OK", h, new java.io.ByteArrayInputStream(hit.data));
                    }
                    HttpURLConnection conn = null;
                    try {
                        conn = (HttpURLConnection) new URL(url).openConnection();
                        conn.setConnectTimeout(8000);
                        conn.setReadTimeout(8000);
                        conn.setRequestMethod("GET");
                        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36");
                        conn.setRequestProperty("Accept", "image/webp,image/*,*/*;q=0.8");
                        if (url.contains("tianditu.gov.cn")) {
                            conn.setRequestProperty("Referer", "http://localhost");
                        }
                        conn.connect();
                        int code = conn.getResponseCode();
                        InputStream body = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
                        String ct = conn.getContentType();
                        String mime;
                        if (ct != null && ct.contains("image/")) mime = ct.split(";")[0].trim();
                        else if (ct != null && (ct.contains("json") || ct.contains("xml") || ct.contains("text"))) mime = ct.split(";")[0].trim();
                        else mime = (code >= 200 && code < 300) ? "image/png" : "text/plain";
                        String enc = conn.getContentEncoding();
                        final HttpURLConnection fconn = conn;
                        final InputStream fin = (body != null) ? body : new java.io.ByteArrayInputStream(new byte[0]);
                        final boolean ok = (code >= 200 && code < 300);
                        final String fmime = mime;
                        final String urlKey = url;
                        final ByteArrayOutputStream tee = ok ? new ByteArrayOutputStream(16384) : null;
                        InputStream is = new FilterInputStream(fin) {
                            @Override public int read() throws IOException {
                                int b = super.read();
                                if (b >= 0 && tee != null) tee.write(b);
                                return b;
                            }
                            @Override public int read(byte[] buf, int off, int len) throws IOException {
                                int n = super.read(buf, off, len);
                                if (n > 0 && tee != null) tee.write(buf, off, n);
                                return n;
                            }
                            @Override
                            public void close() throws IOException {
                                super.close();
                                fconn.disconnect();
                                // 读完才入缓存：不增加首屏延迟；只缓存正常图片，错误页不入缓存
                                try {
                                    if (ok && tee != null) {
                                        int sz = tee.size();
                                        if (sz > 200 && sz < 4 * 1024 * 1024) tileCache.put(urlKey, new CachedTile(tee.toByteArray(), fmime));
                                    }
                                } catch (Throwable ignored) {}
                            }
                        };
                        Map<String, String> headers = new HashMap<>();
                        headers.put("Access-Control-Allow-Origin", "*");
                        return new WebResourceResponse(mime, enc, code, "OK", headers, is);
                    } catch (Exception e) {
                        if (conn != null) conn.disconnect();
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }
        });
        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                callback.invoke(origin, true, false);
            }
            // 把 JS 的 console.log 打到 logcat（tag=HGJS），方便用 adb 排查
            @Override
            public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
                try {
                    android.util.Log.i("HGJS", m.message() + " @" + m.lineNumber());
                } catch (Throwable ignored) {}
                return true;
            }
            // 轨迹文件导入：<input type="file"> 在 WebView 里必须由原生接管
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (filePathCallback != null) { try { filePathCallback.onReceiveValue(null); } catch (Throwable ignored) {} }
                filePathCallback = callback;
                try {
                    // 不用 params.createIntent()：国产 ROM 对 EXTRA_MIME_TYPES 支持差，
                    // 会出现"能进文件夹、点文件没反应"。统一用 GET_CONTENT + */* 放开。
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    startActivityForResult(Intent.createChooser(i, "选择轨迹或迁移文件"), REQ_PICK_FILE);
                    return true;
                } catch (Throwable t) {
                    filePathCallback = null;
                    return false;
                }
            }
        });
        wv.setBackgroundColor(0xFF0B110E);
        wv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        setContentView(wv);
        attachKeyboardWatcher();
        applyImmersive();
        wv.loadUrl("file:///android_asset/index.html");

        handleShareIntent(getIntent());
        requestNeededPermissions();
    }

    private int kbBaseBottom = 0;
    private int kbLastDp = -1;

    /** 跨机型软键盘高度监听：adjustNothing 下部分 WebView 的 visualViewport 不更新，由原生直接注入真实键盘高度（CSS px） */
    private void attachKeyboardWatcher() {
        try {
            final View decor = getWindow().getDecorView();
            decor.getViewTreeObserver().addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                @Override
                public void onGlobalLayout() {
                    try {
                        android.graphics.Rect r = new android.graphics.Rect();
                        decor.getWindowVisibleDisplayFrame(r);
                        int rootH = decor.getHeight();
                        if (rootH <= 0) return;
                        if (r.bottom > kbBaseBottom) kbBaseBottom = r.bottom;
                        int kbPx = kbBaseBottom - r.bottom;
                        int dp = (kbPx > rootH * 0.12f)
                                ? Math.round(kbPx / Math.max(1f, getResources().getDisplayMetrics().density))
                                : 0;
                        if (dp != kbLastDp) {
                            kbLastDp = dp;
                            if (pageReady && wv != null) {
                                wv.evaluateJavascript("window.__setNativeKb&&window.__setNativeKb(" + dp + ")", null);
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShareIntent(intent);
    }

    /** 解析 VIEW / SEND 里的文件 URI，记下来等页面就绪 */
    private void handleShareIntent(Intent it) {
        if (it == null) return;
        String action = it.getAction();
        Uri uri = null;
        if (Intent.ACTION_VIEW.equals(action)) {
            uri = it.getData();
        } else if (Intent.ACTION_SEND.equals(action)) {
            Object o = it.getParcelableExtra(Intent.EXTRA_STREAM);
            if (o instanceof Uri) uri = (Uri) o;
        }
        if (uri == null) return;
        String name = "";
        try {
            Cursor c = getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && c.moveToFirst()) name = c.getString(idx);
                c.close();
            }
        } catch (Throwable ignored) {}
        if (name == null || name.length() == 0) {
            String seg = uri.getLastPathSegment();
            name = (seg == null || seg.length() == 0) ? "shared_track.gpx" : seg;
        }
        pendingShareUri = uri.toString();
        pendingShareName = name;
        deliverShare();
    }

    /** 页面加载完后把 URI 交给 JS；JS 用 backupOpenRead/backupReadChunk 分块读（避免几 MB 的 base64 一次性塞进 WebView） */
    private void deliverShare() {
        if (pendingShareUri == null || !pageReady || wv == null) return;
        final String uri = pendingShareUri, name = pendingShareName;
        pendingShareUri = null;
        pendingShareName = null;
        final String js = "window.onSharedTrack&&window.onSharedTrack(" + jsStr(name) + "," + jsStr(uri) + ")";
        wv.postDelayed(new Runnable() {
            public void run() {
                try { wv.evaluateJavascript(js, null); } catch (Throwable ignored) {}
            }
        }, 420);
    }

    private static String jsStr(String s) {
        if (s == null) return "''";
        String r = s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ").replace("\r", " ");
        return "'" + r + "'";
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERM_REQ && bridge != null) {
            // 权限授予后立刻启动原生 GPS / 蓝牙扫描（否则首次启动可能一直“定位中”）
            bridge.refreshStates();
        }
    }

    /** 导出文本文件（GPX 等）：让用户选择保存位置，保存后直接弹分享面板 */
    public void exportTextFile(String filename, String mime, String content) {
        try {
            byte[] bytes = (content == null ? "" : content).getBytes("UTF-8");
            String m = (mime == null || mime.isEmpty()) ? "text/plain" : mime;
            if (saveExport(filename, m, bytes)) return;
        } catch (Throwable ignored) {}
        try {
            pendingExportName = filename;
            pendingExportMime = (mime == null || mime.isEmpty()) ? "text/plain" : mime;
            pendingExportContent = content == null ? "" : content;
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(pendingExportMime);
            i.putExtra(Intent.EXTRA_TITLE, filename);
            startActivityForResult(i, REQ_CREATE_DOC);
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开文件保存面板", Toast.LENGTH_SHORT).show();
        }
    }

    /* ================= 导出位置 ================= */
    private static final String EXPORT_PREF = "hikers_export";
    private static final String KEY_TREE = "tree_uri";

    private Uri exportTreeUri() {
        try {
            String s = getSharedPreferences(EXPORT_PREF, MODE_PRIVATE).getString(KEY_TREE, "");
            return (s == null || s.isEmpty()) ? null : Uri.parse(s);
        } catch (Throwable t) { return null; }
    }

    /** 当前导出目录名；空字符串表示用默认的「Download / HikersGo」 */
    public String getExportDirName() {
        Uri tree = exportTreeUri();
        if (tree == null) return "";
        try {
            Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
            Cursor c = getContentResolver().query(doc,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
            if (c != null) {
                try { if (c.moveToFirst()) return c.getString(0); } finally { c.close(); }
            }
        } catch (Throwable ignored) {}
        return "已选择";
    }

    public void pickExportDir() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, REQ_TREE);
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开目录选择", Toast.LENGTH_SHORT).show();
        }
    }

    public void clearExportDir() {
        try {
            Uri old = exportTreeUri();
            if (old != null) {
                try {
                    getContentResolver().releasePersistableUriPermission(old,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Throwable ignored) {}
            }
            getSharedPreferences(EXPORT_PREF, MODE_PRIVATE).edit().remove(KEY_TREE).apply();
        } catch (Throwable ignored) {}
    }

    /** 直接写文件：优先用户选的目录，其次系统「Download/HikersGo」。返回 false 时回退到系统保存对话框 */
    private boolean saveExport(String name, String mime, byte[] data) {
        if (name == null || name.trim().isEmpty()) return false;
        Uri tree = exportTreeUri();
        if (tree != null) {
            try {
                Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
                Uri doc = DocumentsContract.createDocument(getContentResolver(), parent, mime, name);
                if (doc != null) {
                    OutputStream os = getContentResolver().openOutputStream(doc);
                    os.write(data); os.flush(); os.close();
                    Toast.makeText(this, "已保存到「" + getExportDirName() + "」\n" + name, Toast.LENGTH_LONG).show();
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/HikersGo");
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    OutputStream os = getContentResolver().openOutputStream(uri);
                    os.write(data); os.flush(); os.close();
                    Toast.makeText(this, "已保存到 Download/HikersGo/" + name, Toast.LENGTH_LONG).show();
                    return true;
                }
            } catch (Throwable ignored) {}
        } else {
            try {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "HikersGo");
                if (!dir.exists()) dir.mkdirs();
                File out = new File(dir, name);
                java.io.FileOutputStream fos = new java.io.FileOutputStream(out);
                fos.write(data); fos.flush(); fos.close();
                Toast.makeText(this, "已保存到 " + out.getAbsolutePath(), Toast.LENGTH_LONG).show();
                return true;
            } catch (Throwable ignored) {}
        }
        return false;
    }

    /* ================= 忽略电池优化（后台定位更稳） ================= */
    public void requestIgnoreBatteryOpt() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
                return;
            }
        } catch (Throwable ignored) {}
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Throwable t) {
            Toast.makeText(this, "请在系统设置 → 电池 中允许后台运行", Toast.LENGTH_LONG).show();
        }
    }

    /* ================= 打开外部网页 ================= */    /* ================= 打开外部网页 ================= */
    public void openExternal(String url) {
        if (url == null || url.isEmpty()) return;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            try {
                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                        getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("url", url));
                Toast.makeText(this, "没有可用浏览器，网址已复制", Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {
                Toast.makeText(this, "无法打开浏览器", Toast.LENGTH_SHORT).show();
            }
        }
    }

    /* ================= 本机自动备份（卸载 / 重置后仍可恢复） ================= */
    /** 备份文件名固定，覆盖写；同时按天留一份（最多 3 份） */
    private static final String BK_PREFIX = "HikersGo_自动备份";

    /** 是否已授予「所有文件访问」（Android 11+）；10 及以下看读外部存储 */
    public boolean allFilesGranted() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                return Environment.isExternalStorageManager();
            }
            return checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) { return true; }
    }

    /** 引导用户打开「所有文件访问」授权页（识别 .bin 备份用） */
    public void requestAllFilesAccess() {
        try {
            if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
                Intent it = new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                it.setData(android.net.Uri.parse("package:" + getPackageName()));
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(it);
            }
        } catch (Throwable ignored) {}
    }

    /** 备份/迁移包识别：不能只看 .hgmig —— SAF/系统保存框会按 MIME 把未知后缀改写成 .bin。
     *  放宽规则：HikersGo 前缀、备份/backup/迁移字样、.hgmig(.bin) 后缀，或 Download/HikersGo 目录下的大 .bin 都收。 */
    private static boolean isBackupName(String nm) {
        return isBackupName(nm, 0, null);
    }
    private static boolean isBackupName(String nm, long size, String relPath) {
        if (nm == null || nm.isEmpty()) return false;
        String l = nm.toLowerCase();
        if (nm.startsWith(BK_PREFIX) || nm.startsWith("HikersGo_迁移") || nm.startsWith("HikersGo")) {
            if (l.endsWith(".bin") || l.endsWith(".hgmig") || l.endsWith(".zip") || !l.contains(".")) return true;
        }
        if (l.endsWith(".hgmig") || l.endsWith(".hgmig.bin")) return true;
        // 带「备份 / backup / 迁移」字样
        if (nm.contains("备份") || l.contains("backup") || nm.contains("迁移")) {
            if (l.endsWith(".bin") || l.endsWith(".hgmig") || l.endsWith(".zip") || !l.contains(".")) return true;
        }
        // 放在 HikersGo 目录下的大 .bin（系统改名后可能丢了前缀）
        String p = relPath == null ? "" : relPath.replace('\\', '/');
        if (p.contains("HikersGo") && l.endsWith(".bin") && size > 512 * 1024) return true;
        return false;
    }

    /** 把备份相关文件塞进结果表（按显示名去重） */
    private void putBackup(java.util.LinkedHashMap<String, org.json.JSONObject> map,
                           String nm, long size, long dateMs, String uri) {
        try {
            if (nm == null || map.containsKey(nm)) return;
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("name", nm);
            o.put("size", size);
            o.put("date", dateMs);
            o.put("uri", uri);
            map.put(nm, o);
        } catch (Throwable ignored) {}
    }

    /** 直接扫文件系统（Download/、Download/HikersGo/ 等）——MediaStore 对非媒体 .bin 经常不索引 */
    private void scanBackupFiles(java.util.LinkedHashMap<String, org.json.JSONObject> map) {
        String[] roots = {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).getAbsolutePath(),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).getAbsolutePath() + "/HikersGo",
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS).getAbsolutePath(),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS).getAbsolutePath() + "/HikersGo",
            "/storage/emulated/0/Download",
            "/storage/emulated/0/Download/HikersGo",
            "/sdcard/Download",
            "/sdcard/Download/HikersGo",
        };
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (String root : roots) {
            if (root == null || !seen.add(root)) continue;
            try {
                File dir = new File(root);
                if (!dir.isDirectory()) continue;
                File[] fs = dir.listFiles();
                if (fs == null) continue;
                for (File f : fs) {
                    if (!f.isFile()) continue;
                    String nm = f.getName();
                    if (!isBackupName(nm, f.length(), root)) continue;
                    putBackup(map, nm, f.length(), f.lastModified(), f.getAbsolutePath());
                }
            } catch (Throwable ignored) {}
        }
    }

    /** SAF 创建文件后，系统可能按 MIME（application/octet-stream → .bin）改写后缀，
     *  把 HikersGo_自动备份_A.hgmig 变成 HikersGo_自动备份_A.bin —— 建完强制改回原名 */
    private Uri forceDocName(Uri doc, String name) {
        try {
            if (doc == null || name == null || name.isEmpty()) return doc;
            String actual = null;
            Cursor c = getContentResolver().query(doc,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
            if (c != null) {
                try { if (c.moveToFirst()) actual = c.getString(0); } finally { c.close(); }
            }
            if (name.equals(actual)) return doc;
            Uri renamed = DocumentsContract.renameDocument(getContentResolver(), doc, name);
            return renamed != null ? renamed : doc;
        } catch (Throwable ignored) {
            return doc;
        }
    }

    private Uri bkTreeChild(Uri tree, String name) {
        try {
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree,
                    DocumentsContract.getTreeDocumentId(tree));
            Cursor c = getContentResolver().query(children,
                    new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
            if (c != null) {
                while (c.moveToNext()) {
                    if (name.equals(c.getString(1)))
                        return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0));
                }
                c.close();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private Uri bkDownloadsFind(String name) {
        if (Build.VERSION.SDK_INT < 29) return null;
        try {
            Uri col = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            String sel = MediaStore.MediaColumns.DISPLAY_NAME + "=? AND "
                    + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?";
            Cursor c = getContentResolver().query(col, new String[]{MediaStore.MediaColumns._ID},
                    sel, new String[]{name, Environment.DIRECTORY_DOWNLOADS + "/HikersGo%"}, null);
            if (c != null) {
                if (c.moveToNext()) {
                    long id = c.getLong(0);
                    c.close();
                    return android.content.ContentUris.withAppendedId(col, id);
                }
                c.close();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /* ---- 分块写：几十 MB 的备份不能一次性 base64 过桥（会 OOM / 卡死） ---- */
    private java.io.OutputStream bkOut = null;
    private java.io.InputStream bkIn = null;

    /** 提取自动备份槽位前缀（如 HikersGo_自动备份_A），用于清理包括 (1) 在内的同槽位旧文件 */
    private String backupSlotPrefix(String name) {
        if (name == null) return null;
        if (name.startsWith("HikersGo_自动备份_") && name.length() >= "HikersGo_自动备份_A".length()) {
            return name.substring(0, "HikersGo_自动备份_A".length());
        }
        if (name.startsWith("HikersGo_auto-backup_") && name.length() >= "HikersGo_auto-backup_A".length()) {
            return name.substring(0, "HikersGo_auto-backup_A".length());
        }
        return null;
    }

    private boolean matchesBackupSlot(String candidate, java.util.ArrayList<String> exactNames, String slotPrefix) {
        if (candidate == null) return false;
        if (exactNames.contains(candidate)) return true;
        return slotPrefix != null && candidate.startsWith(slotPrefix);
    }

    /** 同一槽位可能被系统改名成 .bin 或 A(1) —— 删旧时把同槽位变体一起删掉 */
    private void deleteBackupVariants(String name) {
        try {
            java.util.ArrayList<String> names = new java.util.ArrayList<>();
            names.add(name);
            if (name.endsWith(".hgmig")) {
                names.add(name.substring(0, name.length() - 6) + ".bin");
                names.add(name + ".bin");
            } else if (name.endsWith(".bin")) {
                names.add(name.substring(0, name.length() - 4) + ".hgmig");
            }
            String slotPrefix = backupSlotPrefix(name);
            Uri tree = exportTreeUri();
            if (tree != null) {
                try {
                    Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree,
                            DocumentsContract.getTreeDocumentId(tree));
                    Cursor c = getContentResolver().query(children,
                            new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                                    DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
                    if (c != null) {
                        while (c.moveToNext()) {
                            String dn = c.getString(1);
                            if (matchesBackupSlot(dn, names, slotPrefix)) {
                                try {
                                    DocumentsContract.deleteDocument(getContentResolver(),
                                            DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)));
                                } catch (Throwable ignored) {}
                            }
                        }
                        c.close();
                    }
                } catch (Throwable ignored) {}
            }
            if (Build.VERSION.SDK_INT >= 29) {
                Uri[] tables = { MediaStore.Downloads.EXTERNAL_CONTENT_URI, MediaStore.Files.getContentUri("external") };
                for (Uri col : tables) {
                    try {
                        String[] proj = { MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME };
                        String sel = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? AND "
                                + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?";
                        String likePat = slotPrefix != null ? (slotPrefix + "%") : (name.replaceFirst("\\.[^.]+$", "") + "%");
                        Cursor c = getContentResolver().query(col, proj, sel,
                                new String[]{Environment.DIRECTORY_DOWNLOADS + "/HikersGo%", likePat}, null);
                        if (c != null) {
                            while (c.moveToNext()) {
                                String dn = c.getString(1);
                                if (matchesBackupSlot(dn, names, slotPrefix)) {
                                    try {
                                        Uri u = android.content.ContentUris.withAppendedId(col, c.getLong(0));
                                        getContentResolver().delete(u, null, null);
                                    } catch (Throwable ignored) {}
                                }
                            }
                            c.close();
                        }
                    } catch (Throwable ignored) {}
                }
            }
            // 文件系统兜底（和 scanBackupFiles 同一批目录）
            String[] roots = {
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).getAbsolutePath() + "/HikersGo",
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).getAbsolutePath(),
            };
            for (String root : roots) {
                try {
                    File dir = new File(root);
                    File[] files = dir.listFiles();
                    if (files != null) {
                        for (File f : files) {
                            if (f.isFile() && matchesBackupSlot(f.getName(), names, slotPrefix)) {
                                try { f.delete(); } catch (Throwable ignored) {}
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private java.io.OutputStream openBackupOut(String name) {
        try {
            deleteBackupVariants(name);
            Uri tree = exportTreeUri();
            if (tree != null) {
                try {
                    Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree,
                            DocumentsContract.getTreeDocumentId(tree));
                    Uri doc = DocumentsContract.createDocument(getContentResolver(), parent,
                            "application/octet-stream", name);
                    if (doc != null) return getContentResolver().openOutputStream(forceDocName(doc, name));
                } catch (Throwable ignored) {}
            }
            if (Build.VERSION.SDK_INT >= 29) {
                try {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
                    cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/HikersGo");
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri != null) return getContentResolver().openOutputStream(uri);
                } catch (Throwable ignored) {}
            } else {
                try {
                    File dir = new File(Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS), "HikersGo");
                    if (!dir.exists()) dir.mkdirs();
                    return new java.io.FileOutputStream(new File(dir, name));
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public boolean backupOpen(String name) {
        try {
            if (bkOut != null) { try { bkOut.close(); } catch (Throwable ignored) {} }
            bkOut = openBackupOut(name);
            return bkOut != null;
        } catch (Throwable t) { bkOut = null; return false; }
    }

    public boolean backupWriteChunk(String base64) {
        if (bkOut == null) return false;
        try {
            byte[] b = Base64.decode(base64 == null ? "" : base64, Base64.DEFAULT);
            bkOut.write(b);
            return true;
        } catch (Throwable t) { return false; }
    }

    public boolean backupClose() {
        boolean ok = false;
        try {
            if (bkOut != null) { bkOut.flush(); bkOut.close(); ok = true; }
        } catch (Throwable ignored) {}
        bkOut = null;
        return ok;
    }

    public String backupOpenRead(String uri) {
        try {
            if (bkIn != null) { try { bkIn.close(); } catch (Throwable ignored) {} }
            if (uri != null && uri.startsWith("content://"))
                bkIn = getContentResolver().openInputStream(Uri.parse(uri));
            else
                bkIn = new FileInputStream(new File(uri));
            return bkIn == null ? "" : "ok";
        } catch (Throwable t) { bkIn = null; return ""; }
    }

    /** 每次读 512KB，读完返回 null */
    public String backupReadChunk() {
        if (bkIn == null) return null;
        try {
            byte[] buf = new byte[512 * 1024];
            int n = bkIn.read(buf);
            if (n <= 0) { try { bkIn.close(); } catch (Throwable ignored) {} bkIn = null; return null; }
            byte[] out = new byte[n];
            System.arraycopy(buf, 0, out, 0, n);
            return Base64.encodeToString(out, Base64.NO_WRAP);
        } catch (Throwable t) {
            try { bkIn.close(); } catch (Throwable ignored) {}
            bkIn = null;
            return null;
        }
    }

    /** 写入备份文件，返回保存位置描述（失败返回空串） */
    public String backupSave(String name, String base64) {
        try {
            byte[] data = Base64.decode(base64 == null ? "" : base64, Base64.DEFAULT);
            if (data.length == 0) return "";
            Uri tree = exportTreeUri();
            if (tree != null) {
                try {
                    Uri old = bkTreeChild(tree, name);
                    if (old != null) DocumentsContract.deleteDocument(getContentResolver(), old);
                    Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree,
                            DocumentsContract.getTreeDocumentId(tree));
                    Uri doc = DocumentsContract.createDocument(getContentResolver(), parent,
                            "application/octet-stream", name);
                    if (doc != null) {
                        doc = forceDocName(doc, name);
                        java.io.OutputStream os = getContentResolver().openOutputStream(doc);
                        os.write(data); os.flush(); os.close();
                        return "「" + getExportDirName() + "」/" + name;
                    }
                } catch (Throwable ignored) {}
            }
            if (Build.VERSION.SDK_INT >= 29) {
                try {
                    Uri old = bkDownloadsFind(name);
                    if (old != null) getContentResolver().delete(old, null, null);
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
                    cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/HikersGo");
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri != null) {
                        java.io.OutputStream os = getContentResolver().openOutputStream(uri);
                        os.write(data); os.flush(); os.close();
                        return "Download/HikersGo/" + name;
                    }
                } catch (Throwable ignored) {}
            } else {
                try {
                    File dir = new File(Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS), "HikersGo");
                    if (!dir.exists()) dir.mkdirs();
                    File out = new File(dir, name);
                    java.io.FileOutputStream fos = new java.io.FileOutputStream(out);
                    fos.write(data); fos.flush(); fos.close();
                    return out.getAbsolutePath();
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return "";
    }

    /** 列出可恢复的备份：JSON [{name,date,size,uri}]，按时间从新到旧 */
    public String backupList() {
        String out = "[]";
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            java.util.LinkedHashMap<String, org.json.JSONObject> map = new java.util.LinkedHashMap<>();
            Uri tree = exportTreeUri();
            if (tree != null) {
                try {
                    Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree,
                            DocumentsContract.getTreeDocumentId(tree));
                    Cursor c = getContentResolver().query(children, new String[]{
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_SIZE,
                            DocumentsContract.Document.COLUMN_LAST_MODIFIED}, null, null, null);
                    if (c != null) {
                        while (c.moveToNext()) {
                            String nm = c.getString(1);
                            if (!isBackupName(nm, c.getLong(2), null)) continue;
                            putBackup(map, nm, c.getLong(2), c.getLong(3),
                                    DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)).toString());
                        }
                        c.close();
                    }
                } catch (Throwable ignored) {}
            }
            // MediaStore：.bin 经常不被索引，放宽到「名字像备份 + 后缀 .bin/.hgmig/.zip」全盘查
            if (Build.VERSION.SDK_INT >= 29) {
                try {
                    String[] cols = {
                            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED,
                            MediaStore.MediaColumns.RELATIVE_PATH};
                    String sel = "(" + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? OR "
                            + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? OR "
                            + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? OR "
                            + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? OR "
                            + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? OR "
                            + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? OR "
                            + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?)";
                    String[] args = {"HikersGo%", "%备份%", "%backup%", "%迁移%", "%.hgmig", "%.hgmig.bin", "%.bin"};
                    // Files 全量
                    try {
                        Uri col = MediaStore.Files.getContentUri("external");
                        Cursor c = getContentResolver().query(col, cols, sel, args,
                                MediaStore.MediaColumns.DATE_MODIFIED + " DESC");
                        if (c != null) {
                            while (c.moveToNext()) {
                                String nm = c.getString(1);
                                if (nm == null || map.containsKey(nm)) continue;
                                String rp = c.getString(4);
                                if (!isBackupName(nm, c.getLong(2), rp)) continue;
                                putBackup(map, nm, c.getLong(2), c.getLong(3) * 1000L,
                                        android.content.ContentUris.withAppendedId(col, c.getLong(0)).toString());
                            }
                            c.close();
                        }
                    } catch (Throwable ignored) {}
                    // Downloads 专表（有些机型 Files 查不到 Download 下的非媒体文件）
                    try {
                        Uri col = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                        Cursor c = getContentResolver().query(col, cols, sel, args,
                                MediaStore.MediaColumns.DATE_MODIFIED + " DESC");
                        if (c != null) {
                            while (c.moveToNext()) {
                                String nm = c.getString(1);
                                if (nm == null || map.containsKey(nm)) continue;
                                String rp = c.getString(4);
                                if (!isBackupName(nm, c.getLong(2), rp)) continue;
                                putBackup(map, nm, c.getLong(2), c.getLong(3) * 1000L,
                                        android.content.ContentUris.withAppendedId(col, c.getLong(0)).toString());
                            }
                            c.close();
                        }
                    } catch (Throwable ignored) {}
                } catch (Throwable ignored) {}
            }
            // 文件系统兜底：MediaStore 对 application/octet-stream 的 .bin 常不索引
            scanBackupFiles(map);
            java.util.List<org.json.JSONObject> list = new java.util.ArrayList<>(map.values());
            java.util.Collections.sort(list, new java.util.Comparator<org.json.JSONObject>() {
                @Override public int compare(org.json.JSONObject a, org.json.JSONObject b) {
                    return Long.compare(b.optLong("date"), a.optLong("date"));
                }
            });
            for (org.json.JSONObject o : list) arr.put(o);
            out = arr.toString();
        } catch (Throwable ignored) {}
        return out;
    }

    /** 读回备份文件（base64） */
    public String backupRead(String uri) {
        try {
            java.io.InputStream is;
            if (uri != null && uri.startsWith("content://")) {
                is = getContentResolver().openInputStream(Uri.parse(uri));
            } else {
                is = new FileInputStream(new File(uri));
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            is.close();
            return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable t) {
            return "";
        }
    }

    /* ================= 直接交给「两步路」导入 ================= */
    static final String TWO_BULU = "com.lolaage.tbulu.tools";

    /* ================= 后台定位权限（Android 10+ 的「始终允许」） ================= */

    /** 是否已授予后台定位。没有它，App 退到后台/锁屏后系统会直接掐断 GPS 回调。 */
    public boolean bgLocationGranted() {
        try {
            if (Build.VERSION.SDK_INT < 29) return true;
            return checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return true;
        }
    }

    /** 引导用户把位置权限改成「始终允许」 */
    public void requestBgLocation() {
        try {
            if (Build.VERSION.SDK_INT < 29) {
                Toast.makeText(this, "这个系统版本不需要单独授权后台定位", Toast.LENGTH_SHORT).show();
                return;
            }
            if (bgLocationGranted()) {
                Toast.makeText(this, "后台定位已允许，锁屏也能继续记录", Toast.LENGTH_SHORT).show();
                return;
            }
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION}, PERM_REQ);
                return;
            }
            if (Build.VERSION.SDK_INT >= 30) {
                // Android 11+ 不允许把「始终允许」和前台定位一起弹，直接进应用设置页最稳
                Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
                Toast.makeText(this, "请把「位置信息」改成「始终允许」，锁屏后才会继续记录", Toast.LENGTH_LONG).show();
            } else {
                requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, REQ_BG_LOC);
            }
        } catch (Throwable t) {
            Toast.makeText(this, "打开设置失败：" + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    public boolean hasApp(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 用 action=VIEW 把导出的轨迹文件直接丢给两步路。
     * 两步路的外部导入入口 IntentTransferActivity 声明了 scheme=content/file、任意 mime，
     * 走这条路可以绕开它「导入轨迹」里那个只认后缀的文件选择框。
     *
     * 文件放在 getExternalMediaDirs()（/sdcard/Android/media/包名/share/）：
     * 这个目录在 Android 11+ 仍然对其它 App 的 File API 开放，而 cache 目录不行。
     * 国内 App 拿到 content URI 后普遍先 getPath() 转真实路径再用 File 读，
     * 路径不可读就会弹「文件加载失败」——所以必须放在公共可读的位置。
     */
    public void openWithApp(String filename, String mime, byte[] data) {
        if (filename == null || filename.trim().isEmpty() || data == null || data.length == 0) return;
        String m = (mime == null || mime.trim().isEmpty()) ? ShareProvider.mimeOf(filename) : mime;
        try {
            File base = null;
            try {
                File[] ms = getExternalMediaDirs();
                if (ms != null) {
                    for (File one : ms) {
                        if (one != null) { base = one; break; }
                    }
                }
            } catch (Throwable ignored) {}
            if (base == null) base = getCacheDir();
            File dir = new File(base, "share");
            if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建临时目录");
            File[] olds = dir.listFiles();
            if (olds != null) {
                for (File o : olds) {
                    if (!o.getName().equals(filename)) {
                        try { o.delete(); } catch (Throwable ignored) {}
                    }
                }
            }
            File f = new File(dir, filename);
            OutputStream os = new java.io.FileOutputStream(f);
            os.write(data); os.flush(); os.close();

            Uri uri = ShareProvider.uriFor(f.getAbsolutePath());
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(uri, m);
            // 有些接收方不读 getData() 而是读 EXTRA_STREAM，两个都给
            view.putExtra(Intent.EXTRA_STREAM, uri);
            view.putExtra(Intent.EXTRA_TITLE, filename);
            view.putExtra(Intent.EXTRA_SUBJECT, filename);
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);

            Intent direct = new Intent(view);
            direct.setPackage(TWO_BULU);
            try {
                grantUriPermission(TWO_BULU, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(direct);
                Toast.makeText(this, "已交给两步路导入", Toast.LENGTH_SHORT).show();
                return;
            } catch (Throwable ignored) {
                // 没装两步路，或对方不收这种类型 —— 退回系统「用其他应用打开」
            }
            startActivity(Intent.createChooser(view, "用其他应用打开"));
        } catch (Throwable t) {
            Toast.makeText(this, "调起失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** 导出二进制文件（海报 PNG / KMZ 等） */
    public void exportBinaryFile(String filename, String mime, String base64) {
        try {
            byte[] bytes = Base64.decode(base64 == null ? "" : base64, Base64.DEFAULT);
            String m = (mime == null || mime.isEmpty()) ? "application/octet-stream" : mime;
            if (saveExport(filename, m, bytes)) return;
        } catch (Throwable ignored) {}
        try {
            pendingExportName = filename;
            pendingExportMime = (mime == null || mime.isEmpty()) ? "application/octet-stream" : mime;
            pendingExportContent = null;
            pendingExportBytes = Base64.decode(base64 == null ? "" : base64, Base64.DEFAULT);
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(pendingExportMime);
            i.putExtra(Intent.EXTRA_TITLE, filename);
            startActivityForResult(i, REQ_CREATE_DOC);
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开文件保存面板", Toast.LENGTH_SHORT).show();
        }
    }

    /** 调用系统相机拍照，结果压缩后回传给页面 window.__onPhoto(base64) */
    public void takePhoto() {
        try {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, "HG_" + System.currentTimeMillis() + ".jpg");
            cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            Uri target;
            if (Build.VERSION.SDK_INT >= 29) {
                cv.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/HikersGo");
                target = getContentResolver().insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv);
            } else {
                target = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            }
            if (target == null) { Toast.makeText(this, "无法创建照片文件", Toast.LENGTH_SHORT).show(); return; }
            pendingPhotoUri = target;
            Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            i.putExtra(MediaStore.EXTRA_OUTPUT, target);
            i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(i, REQ_TAKE_PHOTO);
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开相机，可改用相册选择", Toast.LENGTH_SHORT).show();
        }
    }

    private void handleCameraResult(final int resultCode) {
        final Uri uri = pendingPhotoUri;
        pendingPhotoUri = null;
        if (resultCode != RESULT_OK || uri == null) return;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    InputStream in = getContentResolver().openInputStream(uri);
                    ByteArrayOutputStream raw = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) raw.write(buf, 0, n);
                    in.close();
                    final byte[] bytes = raw.toByteArray();
                    // 原图不做任何压缩，直接入库；缩略图由 bridge 生成
                    final String key = (bridge != null) ? bridge.savePhotoBytes(bytes) : "";
                    if (key == null || key.isEmpty()) return;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            try { wv.evaluateJavascript("window.__onPhoto&&window.__onPhoto('" + key + "')", null); } catch (Throwable ignored) {}
                        }
                    });
                } catch (Throwable ignored) {}
            }
        }).start();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CREATE_DOC) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri uri = data.getData();
                try {
                    boolean bin = pendingExportBytes != null;
                    OutputStream os = getContentResolver().openOutputStream(uri, bin ? "w" : "wt");
                    os.write(bin ? pendingExportBytes : (pendingExportContent == null ? new byte[0] : pendingExportContent.getBytes("UTF-8")));
                    os.flush();
                    os.close();
                    Toast.makeText(this, "轨迹文件已保存", Toast.LENGTH_SHORT).show();
                    shareFileUri(uri, pendingExportMime, pendingExportName);
                } catch (Throwable t) {
                    Toast.makeText(this, "保存失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
                }
            }
            pendingExportContent = null;
            pendingExportBytes = null;
            return;
        }
        if (requestCode == REQ_TREE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri tree = data.getData();
                try {
                    getContentResolver().takePersistableUriPermission(tree,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Throwable ignored) {}
                getSharedPreferences(EXPORT_PREF, MODE_PRIVATE).edit().putString(KEY_TREE, tree.toString()).apply();
                String nm = getExportDirName();
                Toast.makeText(this, "导出位置已改为「" + nm + "」", Toast.LENGTH_SHORT).show();
                if (wv != null) {
                    try {
                        wv.evaluateJavascript("window.__onExportDir && window.__onExportDir('"
                                + nm.replace("\\", "\\\\").replace("'", "\\'") + "')", null);
                    } catch (Throwable ignored) {}
                }
            }
            return;
        }
        if (requestCode == REQ_TAKE_PHOTO) {
            handleCameraResult(resultCode);
            return;
        }
        if (requestCode == REQ_PICK_FILE) {
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    results = new Uri[n];
                    for (int i = 0; i < n; i++) results[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    results = new Uri[]{ data.getData() };
                }
            }
            if (filePathCallback != null) {
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            }
        }
    }

    private void shareFileUri(Uri uri, String mime, String name) {
        try {
            Intent s = new Intent(Intent.ACTION_SEND);
            s.setType(mime == null ? "text/plain" : mime);
            s.putExtra(Intent.EXTRA_STREAM, uri);
            s.putExtra(Intent.EXTRA_SUBJECT, name == null ? "Hikers Go 轨迹" : name);
            s.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(s, "分享轨迹文件"));
        } catch (Throwable ignored) {}
    }

    /** 按文件头判断瓦片 MIME（JPEG / PNG / WebP / GIF）。 */
    private String sniffMime(File f) {
        try {
            InputStream in = new FileInputStream(f);
            byte[] h = new byte[12];
            int n = in.read(h);
            in.close();
            if (n >= 3 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xFF) == 0xD8) return "image/jpeg";
            if (n >= 8 && (h[0] & 0xFF) == 0x89 && h[1] == 'P' && h[2] == 'N' && h[3] == 'G') return "image/png";
            if (n >= 12 && h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F') return "image/webp";
            if (n >= 3 && h[0] == 'G' && h[1] == 'I' && h[2] == 'F') return "image/gif";
        } catch (Throwable ignored) {}
        return "image/jpeg";
    }

    private void requestNeededPermissions() {        if (Build.VERSION.SDK_INT < 23) return;
        List<String> perms = new ArrayList<>();
        if (Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.BLUETOOTH_SCAN);
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.BLUETOOTH_ADVERTISE);
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                perms.add("android.permission.POST_NOTIFICATIONS");
            }
        }
        if (!perms.isEmpty()) {
            requestPermissions(perms.toArray(new String[0]), PERM_REQ);
        }
    }

    private long backHandledAt = 0;

    /**
     * 返回键 / 全面屏边缘返回手势：
     * 先问网页「还有没有可以关掉的界面」（设置、轨迹、离线地图、弹层、测距、分析……），
     * 关掉一层就吃掉这次返回；一层都不剩才真的退出 App。
     */
    @Override
    public void onBackPressed() {
        if (wv == null) {
            super.onBackPressed();
            return;
        }
        long now = System.currentTimeMillis();
        if (now - backHandledAt < 300) return;   // 连划两下只处理一次，避免一次手势关两层
        backHandledAt = now;
        try {
            wv.evaluateJavascript(
                "(function(){try{return (window.__back&&window.__back())?1:0}catch(e){return 0}})()",
                new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String v) {
                        boolean handled = v != null && v.indexOf("1") >= 0;
                        if (!handled) exitOrBack();
                    }
                });
        } catch (Throwable t) {
            exitOrBack();
        }
    }

    private void exitOrBack() {
        if (wv != null && wv.canGoBack()) {
            wv.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onPause() {
        // 退到后台：先把进行中的轨迹同步落盘（SharedPreferences.commit），
        // 再让原生接管定位采集，保证"退出应用不中断记录"
        if (bridge != null) bridge.setAppForeground(false);
        if (wv != null) {
            try { wv.evaluateJavascript("try{window.__flushRec&&window.__flushRec()}catch(e){}", null); } catch (Throwable ignored) {}
        }
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (bridge != null) bridge.setAppForeground(true);
        if (wv != null) {
            try { wv.evaluateJavascript("try{window.__onAppResume&&window.__onAppResume()}catch(e){}", null); } catch (Throwable ignored) {}
        }
        // 浮窗「路况记录」待办：锁屏唤醒后 WebView 可能还没就绪，
        // 标记只读不消费（pending），多投几枪，JS 侧有 2 秒去重不会重复弹；
        // 弹成功后 JS 回调 quickNoteDone() 才清标记。
        try {
            if (QuickNoteArm.pending(this) && wv != null) {
                final String js = "try{window.__quickNoteArm&&window.__quickNoteArm()}catch(e){}";
                final long[] delays = {0L, 400L, 1000L, 2000L, 3500L};
                for (final long d : delays) {
                    wv.postDelayed(new Runnable() {
                        @Override public void run() {
                            try {
                                if (wv != null && QuickNoteArm.pending(MainActivity.this)) {
                                    wv.evaluateJavascript(js, null);
                                }
                            } catch (Throwable ignored) {}
                        }
                    }, d);
                }
            }
        } catch (Throwable ignored) {}
    }

    /** 全屏方式：地图铺到通知栏下面，但状态栏保持透明可见（不再隐藏系统栏） */
    private void applyImmersive() {
        try {
            Window w = getWindow();
            if (Build.VERSION.SDK_INT >= 28) {
                WindowManager.LayoutParams lp = w.getAttributes();
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                w.setAttributes(lp);
            }
            if (Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(false);
                w.setNavigationBarContrastEnforced(false);
            } else {
                w.getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            }
            // 让状态栏 / 导航栏真的透明（只有 setXxxColor 不带这个 flag 时，系统仍会画默认底色）
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
            w.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            // 让状态栏 / 导航栏真的透明（只有 setXxxColor 不带这个 flag 时，系统仍会画默认底色）
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
            w.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            w.setStatusBarColor(0x00000000);
            w.setNavigationBarColor(0x00000000);
        } catch (Throwable ignored) {}
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersive();   // 切回来 / 从系统栏恢复后重新铺满
    }

    @Override
    protected void onDestroy() {
        // 注意：这里不要再设 appForeground=false。
        // 重建场景下新实例的 onResume 已经把它设回 true，旧实例的 onDestroy 晚于它执行，
        // 再设 false 会让旧那个 bridge 以为还在后台，把浮窗又弹回来（两个浮窗的来源之一）。
        // 真正的后台切换由 onPause 负责。
        if (wv != null) {
            try { wv.evaluateJavascript("try{window.__flushRec&&window.__flushRec()}catch(e){}", null); } catch (Throwable ignored) {}
        }
        if (migServer != null) { try { migServer.shutdown(); } catch (Throwable ignored) {} }
        // 记录中销毁 Activity 时不要掐掉采集：只落盘，服务继续跑
        // （否则用户从最近任务划掉 App 再打开，中间那段就永久空白了）
        if (bridge != null) {
            if (bridge.isRecActive()) bridge.persistOnly();
            else bridge.shutdownTracking();
        }
        if (wv != null) {
            wv.destroy();
            wv = null;
        }
        super.onDestroy();
    }
}
