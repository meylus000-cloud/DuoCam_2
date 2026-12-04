package com.duocam.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Зберігає готовий JPEG у галерею (Pictures/DuoCam). */
final class PhotoStore {

    private PhotoStore() {}

    /**
     * Обрізає фото до 9:16 (у вертикальному положенні) або 16:9 (у горизонтальному) по центру.
     * Поворот береремо з EXIF і застосовуємо до пікселів. При будь-якій помилці повертає оригінал.
     */
    static byte[] cropNine16(byte[] jpeg) {
        Bitmap src = null, rot = null, out = null;
        try {
            int deg = 0;
            try {
                int o = new ExifInterface(new ByteArrayInputStream(jpeg))
                        .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                deg = o == ExifInterface.ORIENTATION_ROTATE_90 ? 90
                        : o == ExifInterface.ORIENTATION_ROTATE_180 ? 180
                        : o == ExifInterface.ORIENTATION_ROTATE_270 ? 270 : 0;
            } catch (Exception ignored) { }
            src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
            if (src == null) return jpeg;
            rot = src;
            if (deg != 0) {
                Matrix m = new Matrix();
                m.postRotate(deg);
                rot = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
            }
            int w = rot.getWidth(), h = rot.getHeight();
            int cw, ch;
            if (h >= w) {
                ch = h;
                cw = Math.min(w, Math.round(h * 9f / 16f));
            } else {
                cw = w;
                ch = Math.min(h, Math.round(w * 9f / 16f));
            }
            out = Bitmap.createBitmap(rot, (w - cw) / 2, (h - ch) / 2, cw, ch);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 21);
            out.compress(Bitmap.CompressFormat.JPEG, 95, bos);
            return bos.toByteArray();
        } catch (Exception | OutOfMemoryError e) {
            return jpeg;
        } finally {
            if (out != null) out.recycle();
            if (rot != null && rot != src) rot.recycle();
            if (src != null) src.recycle();
        }
    }

    static Uri saveJpeg(Context ctx, byte[] jpeg) throws IOException {
        ContentResolver res = ctx.getContentResolver();
        String name = "DuoCam_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date()) + ".jpg";
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/DuoCam");
        cv.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri uri = res.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
        if (uri == null) throw new IOException("Не вдалося створити файл у галереї");
        try {
            OutputStream os = res.openOutputStream(uri);
            if (os == null) throw new IOException("Не вдалося відкрити файл");
            try {
                os.write(jpeg);
            } finally {
                os.close();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            res.update(uri, done, null, null);
            return uri;
        } catch (IOException | RuntimeException e) {
            try {
                res.delete(uri, null, null);
            } catch (Exception ignored) { }
            throw e instanceof IOException ? (IOException) e : new IOException(e.getMessage(), e);
        }
    }
}
