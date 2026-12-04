package com.hikersgps;

import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 极简「把文件交给别的 App 打开」的 Provider。
 *
 * 为什么需要它：Android 11+ 已经不允许直接用 file:// 把应用私有文件递给第三方 App
 * （FileUriExposedException），而两步路（com.lolaage.tbulu.tools）的外部导入入口
 * IntentTransferActivity 只接受 action=VIEW、scheme 为 content 或 file、任意 MIME 的 Intent。
 * 所以导出的 KMZ 先落到 cache/share/，再用 content:// 递过去。
 *
 * URI 形如 content://com.hikersgps.share/f?p=<绝对路径>
 * query 故意返回 _display_name / _size / _data 三列——国内 App 普遍用 getPath()
 * 从这两列里反推文件名和后缀，返回了它们才不会在「后缀校验」那一步被拒。
 */
public class ShareProvider extends ContentProvider {
    public static final String AUTHORITY = "com.hikersgps.share";

    public static Uri uriFor(String absPath) {
        String name = "file";
        try {
            String n = new File(absPath == null ? "" : absPath).getName();
            if (n != null && !n.isEmpty()) name = n;
        } catch (Throwable ignored) {}
        return new Uri.Builder()
                .scheme(ContentResolver.SCHEME_CONTENT)
                .authority(AUTHORITY)
                // 最后一段用真实文件名：很多 App 直接拿 getLastPathSegment() 当文件名判后缀
                .appendPath(name)
                .appendQueryParameter("p", absPath == null ? "" : absPath)
                .build();
    }

    static String mimeOf(String name) {
        String n = name == null ? "" : name.toLowerCase();
        if (n.endsWith(".kmz")) return "application/vnd.google-earth.kmz";
        if (n.endsWith(".kml")) return "application/vnd.google-earth.kml+xml";
        if (n.endsWith(".gpx")) return "application/gpx+xml";
        if (n.endsWith(".zip")) return "application/zip";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }

    private File fileOf(Uri u) {
        if (u == null) return null;
        String p = null;
        try { p = u.getQueryParameter("p"); } catch (Throwable ignored) {}
        if (p == null || p.trim().isEmpty()) return null;
        try {
            File f = new File(p);
            if (!f.isFile() || f.length() <= 0) return null;
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File f = fileOf(uri);
        if (f == null) return null;
        MatrixCursor c = new MatrixCursor(
                new String[]{"_display_name", "_size", "_data", "mime_type"}, 1);
        c.addRow(new Object[]{f.getName(), f.length(), f.getAbsolutePath(), mimeOf(f.getName())});
        return c;
    }

    @Override
    public String getType(Uri uri) {
        File f = fileOf(uri);
        return mimeOf(f == null ? "" : f.getName());
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = fileOf(uri);
        if (f == null) throw new FileNotFoundException("share file missing: " + uri);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
