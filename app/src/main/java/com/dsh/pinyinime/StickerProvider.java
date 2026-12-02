package com.dsh.pinyinime;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 把项目私有的表情包图片临时"借"给别的应用读。
 *
 * <p>为什么必须有它：往输入框里插图片走的是 {@code InputConnection.commitContent}，
 * 接收方拿到的是一个 content URI，得能自己打开它。filesDir 里的文件没有 URI 可给，
 * 于是自建一个只读的内容提供者，按 {@code content://com.dsh.pinyinime.stickers/<文件名>}
 * 暴露出去。
 *
 * <p>**对外不可见（exported=false）+ 按次授权**：别的应用不能遍历，只有输入法在
 * commitContent 时带上的那一个 URI 被临时放行。这一点和 androidx 的 FileProvider
 * 是同一套做法，只是这里不想为它多引一个依赖。
 */
public final class StickerProvider extends ContentProvider {

    static final String AUTHORITY = "com.dsh.pinyinime.stickers";

    static Uri uriFor(File file) {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath(file.getName())
                .build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = resolve(uri);
        // 只读：图片是输入法自己的，没有谁能通过这个口子改它
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "image/*";
    }

    /**
     * 只接受 stickerDir 下一层的普通文件。
     *
     * 路径穿越（{@code ../}）在这里挡住了：{@link File#getName()} 只取最后一段，
     * 拿它拼出来的路径永远落在 stickerDir 里。
     */
    private File resolve(Uri uri) throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        if (name == null || name.isEmpty() || name.contains("/") || name.contains("\\")) {
            throw new FileNotFoundException("bad sticker uri: " + uri);
        }
        File file = new File(EmojiStore.stickerDir(getContext()), name);
        if (!file.isFile()) {
            throw new FileNotFoundException(uri.toString());
        }
        return file;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        return null;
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
