package com.duocam.app;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Керує однією відкритою камерою. Перемикання: розмиваємо картинку -> закриваємо стару камеру ->
 * відкриваємо нову -> рендерер сам прибирає розмиття після першого кадру нової камери.
 * Запис при цьому не зупиняється (кодер живиться від рендерера).
 * Ліхтарик, PRO-параметри і зум застосовуються через оновлення повторюваного запиту.
 * У режимі фото до сесії додається JPEG-потік (ImageReader) для знімків повної якості.
 */
final class CamController {

    interface Callback {
        void onSwitched();
        void onFailed(String message);
        void onPhotoSaved(Uri uri);
        void onPhotoFailed(String message);
    }

    private static final String TAG = "DuoCam.Cam";
    private static final long BLUR_WAIT_MS = 520;

    private final Context ctx;
    private final CameraManager cm;
    private final GlRenderer renderer;
    private final ProState pro;
    private final Callback cb;
    private final HandlerThread thread;
    private final Handler handler;
    private final Executor executor;
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private CameraDevice device;
    private CameraCaptureSession session;
    private CamInfo pending;
    private CamInfo current;
    private Surface activeSurface;
    private float baseZoom = 1f;
    private boolean updateScheduled;
    private boolean sessionPhoto;
    private ImageReader jpegReader;
    private volatile Surface jpegSurface;
    private final Set<String> noJpeg = new HashSet<>();
    private volatile boolean photoMode;
    private volatile boolean busy;
    private volatile boolean released;

    CamController(Context ctx, CameraManager cm, GlRenderer renderer, ProState pro, Callback cb) {
        this.ctx = ctx.getApplicationContext();
        this.cm = cm;
        this.renderer = renderer;
        this.pro = pro;
        this.cb = cb;
        thread = new HandlerThread("DuoCam-Camera");
        thread.start();
        handler = new Handler(thread.getLooper());
        executor = r -> handler.post(r);
    }

    boolean isBusy() { return busy; }

    /** Режим береться в момент наступного відкриття камери (перемикання режиму = перевідкриття). */
    void setPhotoMode(boolean photo) { photoMode = photo; }

    /** Є окремий JPEG-потік (фото повної якості)? Якщо ні, фото беремо знімком із прев'ю. */
    boolean hasJpeg() { return jpegSurface != null; }

    /** Перемкнутися на камеру. withBlur=true: спершу плавно розмити картинку. */
    void switchTo(final CamInfo info, final boolean withBlur) {
        if (busy) return;
        busy = true;
        handler.post(() -> {
            if (released) return;
            long delay = (withBlur && device != null) ? BLUR_WAIT_MS : 0;
            renderer.setBlurTarget(1f);
            handler.postDelayed(() -> beginReopen(info), delay);
        });
    }

    /** Застосувати поточні PRO-налаштування / ліхтарик / зум (з об'єднанням частих викликів). */
    void updateRequest() {
        handler.post(() -> {
            if (released || updateScheduled) return;
            updateScheduled = true;
            handler.postDelayed(() -> {
                updateScheduled = false;
                applyRequestNow();
            }, 25);
        });
    }

    /** Фото через JPEG-потік. jpegOrientation - поворот у градусах за годинниковою стрілкою. */
    private volatile boolean nine16;

    void takePhoto(final int jpegOrientation, boolean nine16) {
        this.nine16 = nine16;
        handler.post(() -> {
            CameraDevice c = device;
            CameraCaptureSession s = session;
            Surface js = jpegSurface;
            CamInfo info = current;
            if (released || c == null || s == null || js == null || info == null) {
                cb.onPhotoFailed("Камера ще не готова");
                return;
            }
            try {
                CaptureRequest.Builder b = c.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                b.addTarget(js);
                fillSettings(b, info, true);
                b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation);
                b.set(CaptureRequest.JPEG_QUALITY, (byte) 95);
                s.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
                    @Override
                    public void onCaptureFailed(CameraCaptureSession ss, CaptureRequest r, CaptureFailure f) {
                        cb.onPhotoFailed("Не вдалося зробити фото");
                    }
                }, handler);
            } catch (Exception e) {
                Log.w(TAG, "takePhoto", e);
                cb.onPhotoFailed("Не вдалося зробити фото: " + e.getMessage());
            }
        });
    }

    /** Викликається рендерером, коли перший кадр нової камери вже на екрані. */
    void onSwitchDone() {
        busy = false;
        cb.onSwitched();
    }

    void onSwitchTimeout() {
        fail("Камера не віддає кадри");
    }

    void close() {
        released = true;
        handler.post(() -> {
            pending = null;
            closeSession();
            if (device != null) {
                device.close();
                device = null;
            }
            thread.quitSafely();
        });
        io.shutdown();
    }

    // ----------------------------------------------------------------

    private void beginReopen(CamInfo info) {
        if (released) return;
        pending = info;
        pro.resetForNewCamera();
        renderer.setZoom(1f);
        if (device != null) {
            closeSession();
            CameraDevice d = device;
            device = null;
            d.close(); // onClosed -> openPending()
        } else {
            openPending();
        }
    }

    private void closeSession() {
        try {
            if (session != null) session.close();
        } catch (Exception ignored) { }
        session = null;
        closeJpeg();
    }

    private void closeJpeg() {
        jpegSurface = null;
        ImageReader r = jpegReader;
        jpegReader = null;
        if (r != null) {
            try {
                r.close();
            } catch (Exception ignored) { }
        }
    }

    private static Size previewSizeFor(CamInfo info, boolean photo) {
        return (photo && info.photoPreviewSize != null) ? info.photoPreviewSize : info.videoSize;
    }

    private void openPending() {
        final CamInfo info = pending;
        pending = null;
        if (info == null || released) return;
        current = info;
        try {
            boolean photo = photoMode;
            Size ps = previewSizeFor(info, photo);
            renderer.armNextCamera(info, photo && info.photoPreviewSize != null,
                    ps.getWidth() / (float) ps.getHeight());
            cm.openCamera(info.logicalId, stateCb, handler);
        } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
            fail("Не вдалося відкрити камеру: " + e.getMessage());
        }
    }

    private final CameraDevice.StateCallback stateCb = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice c) {
            if (released) {
                c.close();
                return;
            }
            device = c;
            createSession(c, current, false);
        }

        @Override
        public void onDisconnected(CameraDevice c) {
            c.close();
            if (device == c) device = null;
            if (!released) fail("Камеру відключено");
        }

        @Override
        public void onError(CameraDevice c, int error) {
            c.close();
            if (device == c) device = null;
            if (!released) fail("Помилка камери (код " + error + ")");
        }

        @Override
        public void onClosed(CameraDevice c) {
            if (!released && pending != null) openPending();
        }
    };

    private final CameraCaptureSession.CaptureCallback captureCb = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult res) {
            Integer iso = res.get(CaptureResult.SENSOR_SENSITIVITY);
            Long exp = res.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            Float fd = res.get(CaptureResult.LENS_FOCUS_DISTANCE);
            if (iso != null) pro.lastIso = iso;
            if (exp != null) {
                pro.lastShutterNs = exp;
                renderer.setExposureNs(exp);
            }
            if (fd != null) pro.lastFocus = fd;
        }
    };

    /** Готовий JPEG від камери: забираємо байти й зберігаємо в галерею в окремому потоці. */
    private void onImage(ImageReader reader) {
        Image img = null;
        byte[] bytes;
        try {
            img = reader.acquireNextImage();
            if (img == null) return;
            ByteBuffer buf = img.getPlanes()[0].getBuffer();
            bytes = new byte[buf.remaining()];
            buf.get(bytes);
        } catch (Exception e) {
            Log.w(TAG, "image", e);
            cb.onPhotoFailed("Не вдалося забрати фото з камери");
            return;
        } finally {
            if (img != null) img.close();
        }
        final byte[] data0 = bytes;
        final boolean crop = nine16;
        try {
            io.execute(() -> {
                try {
                    byte[] data = crop ? PhotoStore.cropNine16(data0) : data0;
                    cb.onPhotoSaved(PhotoStore.saveJpeg(ctx, data));
                } catch (IOException e) {
                    cb.onPhotoFailed("Не вдалося зберегти фото: " + e.getMessage());
                }
            });
        } catch (RuntimeException e) {
            // контролер уже закрито
        }
    }

    private void createSession(final CameraDevice c, final CamInfo info, final boolean fallback) {
        try {
            final Surface s = renderer.getCameraSurface();
            if (s == null) {
                fail("Немає поверхні для камери");
                return;
            }
            final boolean photo = photoMode;
            Size ps = previewSizeFor(info, photo);
            renderer.setBufferSize(ps.getWidth(), ps.getHeight());

            final boolean usePhysical = info.physicalId != null && !fallback;
            OutputConfiguration oc = new OutputConfiguration(s);
            if (usePhysical) oc.setPhysicalCameraId(info.physicalId);
            List<OutputConfiguration> outs = new ArrayList<>();
            outs.add(oc);

            // у режимі фото додаємо JPEG-потік; якщо камера з ним не стартує - працюємо без нього
            ImageReader reader = null;
            if (photo && info.jpegSize != null && !noJpeg.contains(info.key())) {
                reader = ImageReader.newInstance(info.jpegSize.getWidth(), info.jpegSize.getHeight(),
                        ImageFormat.JPEG, 2);
                OutputConfiguration joc = new OutputConfiguration(reader.getSurface());
                if (usePhysical) joc.setPhysicalCameraId(info.physicalId);
                outs.add(joc);
            }
            final ImageReader rdr = reader;

            final float zoom;
            if (usePhysical) zoom = 1f;
            else if (info.physicalId != null) zoom = info.fallbackZoom > 0f ? info.fallbackZoom : 1f;
            else zoom = info.zoomRatio;

            SessionConfiguration sc = new SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outs,
                    executor,
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession sess) {
                            if (released || device != c) {
                                sess.close();
                                if (rdr != null) rdr.close();
                                return;
                            }
                            session = sess;
                            activeSurface = s;
                            sessionPhoto = photo;
                            baseZoom = zoom;
                            if (rdr != null) {
                                jpegReader = rdr;
                                jpegSurface = rdr.getSurface();
                                rdr.setOnImageAvailableListener(CamController.this::onImage, handler);
                            }
                            float maxUser = info.zoomMax / Math.max(0.1f, baseZoom);
                            pro.zoomMax = Math.max(1f, Math.min(8f, maxUser));
                            applyRequestNow();
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession sess) {
                            sess.close();
                            if (rdr != null) rdr.close();
                            if (released) return;
                            if (rdr != null) {
                                // JPEG-потік разом із цією камерою не підтримується - пробуємо без нього
                                noJpeg.add(info.key());
                                createSession(c, info, fallback);
                            } else if (!fallback && info.physicalId != null && info.fallbackZoom > 0f) {
                                // фізичний потік не підтримується - їдемо через зум логічної камери
                                createSession(c, info, true);
                            } else {
                                fail("Камера не підтримує потрібний режим");
                            }
                        }
                    });
            c.createCaptureSession(sc);
        } catch (Exception e) {
            Log.w(TAG, "createSession", e);
            fail("Помилка сесії камери: " + e.getMessage());
        }
    }

    /** Збирає запит з усіма налаштуваннями (ліхтарик, PRO, зум) і запускає його повторюваним. */
    private void applyRequestNow() {
        final CameraDevice c = device;
        final CameraCaptureSession s = session;
        final CamInfo info = current;
        final Surface surf = activeSurface;
        if (released || c == null || s == null || info == null || surf == null) return;
        try {
            CaptureRequest.Builder b = c.createCaptureRequest(
                    sessionPhoto ? CameraDevice.TEMPLATE_PREVIEW : CameraDevice.TEMPLATE_RECORD);
            b.addTarget(surf);
            fillSettings(b, info, sessionPhoto);
            s.setRepeatingRequest(b.build(), captureCb, handler);
        } catch (IllegalStateException | CameraAccessException e) {
            Log.w(TAG, "applyRequest", e);
        } catch (Exception e) {
            Log.w(TAG, "applyRequest", e);
            fail("Не вдалося запустити камеру: " + e.getMessage());
        }
    }

    /** Спільні налаштування для прев'ю/запису і для фото: ліхтарик, експозиція, фокус, баланс білого, зум. */
    private void fillSettings(CaptureRequest.Builder b, CamInfo info, boolean photoStyle) {
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        if (!photoStyle) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, info.fps);

        boolean proOn = pro.proMode;

        // ліхтарик
        if (pro.torch && info.hasFlash) {
            b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH);
        }

        // експозиція
        if (proOn && pro.manualExp && info.manualExposure) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
            b.set(CaptureRequest.SENSOR_SENSITIVITY, clampInt(pro.iso, info.isoMin, info.isoMax));
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampLong(pro.shutterNs, info.expMinNs, info.expMaxNs));
        } else if (proOn && info.evMax > info.evMin) {
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clampInt(pro.evSteps, info.evMin, info.evMax));
        }

        // фокус
        if (proOn && pro.manualFocus && info.minFocus > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, Math.max(0f, Math.min(pro.focusDiopter, info.minFocus)));
        } else if (photoStyle && info.afPicture) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        } else if (info.afContinuous) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        } else if (info.afPicture) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        }

        // баланс білого
        if (proOn && pro.awbMode != CameraMetadata.CONTROL_AWB_MODE_AUTO && contains(info.awbModes, pro.awbMode)) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, pro.awbMode);
        }

        // зум (апаратний: ZOOM_RATIO або CROP_REGION - якість краща, ніж цифровий зум по готовому кадру)
        float z = baseZoom * pro.zoom;
        z = Math.max(info.zoomMin > 0 ? info.zoomMin : 0.1f, Math.min(z, Math.max(info.zoomMax, baseZoom)));
        if (info.hasZoomRatio) {
            if (z != 1f) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, z);
        } else if (z > 1.001f && info.activeArray != null) {
            Rect a = info.activeArray;
            int w = Math.round(a.width() / z);
            int h = Math.round(a.height() / z);
            int l = a.left + (a.width() - w) / 2;
            int t = a.top + (a.height() - h) / 2;
            b.set(CaptureRequest.SCALER_CROP_REGION, new Rect(l, t, l + w, t + h));
        }
    }

    private static boolean contains(int[] a, int v) {
        for (int x : a) if (x == v) return true;
        return false;
    }

    private static int clampInt(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    private static long clampLong(long v, long lo, long hi) { return Math.max(lo, Math.min(hi, v)); }

    private void fail(String msg) {
        busy = false;
        pending = null;
        renderer.setBlurTarget(0f);
        cb.onFailed(msg);
    }
}
