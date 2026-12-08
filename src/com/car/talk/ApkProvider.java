package com.car.talk;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 最小的只读文件 provider，只暴露「App 私有目录下 update/ 里的 APK」，
 * 供系统安装器读取（安装器不能直接读 /data/data/com.car.talk）。
 *
 * 为什么不直接用 androidx 的 FileProvider：
 *   本工程是纯 android.jar 构建（无 support/androidx 依赖），引入一个 jar 只为
 *   一个 provider 不划算；这里 80 行足够，行为等价：
 *     - exported=false，靠 FLAG_GRANT_READ_URI_PERMISSION 临时授权
 *     - 只允许 update/ 下一层的纯文件名，杜绝 ../ 穿越
 */
public class ApkProvider extends ContentProvider {
    /** 与 AndroidManifest 里 provider 的 authorities 保持一致 */
    public static final String AUTHORITY = "com.car.talk.apk";
    static final String DIR = "update";

    public static File dir(android.content.Context ctx) {
        File d = new File(ctx.getFilesDir(), DIR);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    @Override public boolean onCreate() { return true; }

    private File resolve(Uri uri) {
        String name = uri == null ? null : uri.getLastPathSegment();
        if (name == null) return null;
        /* 只接受纯文件名：不许带路径分隔符或上跳 */
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.contains("..")) return null;
        if (!name.toLowerCase().endsWith(".apk")) return null;
        return new File(dir(getContext()), name);
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        File f = resolve(uri);
        if (f == null || !f.isFile()) throw new FileNotFoundException(String.valueOf(uri));
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    /* 只读 provider，其余接口不需要 */
    @Override public Cursor query(Uri uri, String[] projection, String selection,
            String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override public int update(Uri uri, ContentValues values, String selection,
            String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only");
    }
}
