package com.example.vcam;

import android.os.Environment;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;

import de.robv.android.xposed.XposedBridge;

/**
 * Shared real-time transform configuration (size, aspect ratio, zoom, pan)
 * used by video preview surfaces, NV21 preview frames, and photo capture.
 */
public class TransformConfig {
    public static final float DEFAULT_SIZE = 1.0f;
    public static final float DEFAULT_ASPECT = 1.0f;
    public static final float DEFAULT_ZOOM = 1.0f;
    public static final float DEFAULT_OFFSET_X = 0.0f;
    public static final float DEFAULT_OFFSET_Y = 0.0f;

    public static final float MIN_SIZE = 0.20f;
    public static final float MAX_SIZE = 1.50f;
    public static final float MIN_ASPECT = 0.40f;
    public static final float MAX_ASPECT = 2.50f;
    public static final float MIN_ZOOM = 0.50f;
    public static final float MAX_ZOOM = 4.00f;
    public static final float MIN_OFFSET = -0.50f;
    public static final float MAX_OFFSET = 0.50f;

    private static final String CONFIG_FILE_NAME = "vcam_transform.cfg";

    public interface Listener {
        void onTransformChanged();
    }

    private static volatile float size = DEFAULT_SIZE;
    private static volatile float aspectRatio = DEFAULT_ASPECT;
    private static volatile float zoom = DEFAULT_ZOOM;
    private static volatile float offsetX = DEFAULT_OFFSET_X;
    private static volatile float offsetY = DEFAULT_OFFSET_Y;
    private static volatile boolean loadedFromDisk = false;

    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    public static float getSize() {
        return size;
    }

    public static float getAspectRatio() {
        return aspectRatio;
    }

    public static float getZoom() {
        return zoom;
    }

    public static float getOffsetX() {
        return offsetX;
    }

    public static float getOffsetY() {
        return offsetY;
    }

    public static float getQuadScaleX() {
        float ar = aspectRatio;
        return size * (ar < 1.0f ? ar : 1.0f);
    }

    public static float getQuadScaleY() {
        float ar = aspectRatio;
        return size * (ar > 1.0f ? (1.0f / ar) : 1.0f);
    }

    public static boolean isIdentity() {
        return Math.abs(size - DEFAULT_SIZE) < 1e-4f
                && Math.abs(aspectRatio - DEFAULT_ASPECT) < 1e-4f
                && Math.abs(zoom - DEFAULT_ZOOM) < 1e-4f
                && Math.abs(offsetX - DEFAULT_OFFSET_X) < 1e-4f
                && Math.abs(offsetY - DEFAULT_OFFSET_Y) < 1e-4f;
    }

    public static void setSize(float value) {
        size = clamp(value, MIN_SIZE, MAX_SIZE);
        notifyListeners();
    }

    public static void setAspectRatio(float value) {
        aspectRatio = clamp(value, MIN_ASPECT, MAX_ASPECT);
        notifyListeners();
    }

    public static void setZoom(float value) {
        zoom = clamp(value, MIN_ZOOM, MAX_ZOOM);
        notifyListeners();
    }

    public static void setOffsetX(float value) {
        offsetX = clamp(value, MIN_OFFSET, MAX_OFFSET);
        notifyListeners();
    }

    public static void setOffsetY(float value) {
        offsetY = clamp(value, MIN_OFFSET, MAX_OFFSET);
        notifyListeners();
    }

    public static void reset() {
        size = DEFAULT_SIZE;
        aspectRatio = DEFAULT_ASPECT;
        zoom = DEFAULT_ZOOM;
        offsetX = DEFAULT_OFFSET_X;
        offsetY = DEFAULT_OFFSET_Y;
        notifyListeners();
    }

    public static void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    public static void removeListener(Listener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    private static void notifyListeners() {
        for (Listener listener : listeners) {
            try {
                listener.onTransformChanged();
            } catch (Throwable t) {
                XposedBridge.log("【VCAM】[transform-listener] " + t);
            }
        }
    }

    public static void loadIfNeeded(String videoPath) {
        if (loadedFromDisk) {
            return;
        }
        loadedFromDisk = true;
        File cfg = resolveReadableFile(videoPath);
        if (cfg == null) {
            return;
        }
        FileInputStream fis = null;
        try {
            Properties props = new Properties();
            fis = new FileInputStream(cfg);
            props.load(fis);
            size = clamp(parseFloat(props.getProperty("size"), DEFAULT_SIZE), MIN_SIZE, MAX_SIZE);
            aspectRatio = clamp(parseFloat(props.getProperty("aspectRatio"), DEFAULT_ASPECT), MIN_ASPECT, MAX_ASPECT);
            zoom = clamp(parseFloat(props.getProperty("zoom"), DEFAULT_ZOOM), MIN_ZOOM, MAX_ZOOM);
            offsetX = clamp(parseFloat(props.getProperty("offsetX"), DEFAULT_OFFSET_X), MIN_OFFSET, MAX_OFFSET);
            offsetY = clamp(parseFloat(props.getProperty("offsetY"), DEFAULT_OFFSET_Y), MIN_OFFSET, MAX_OFFSET);
            notifyListeners();
        } catch (Throwable t) {
            XposedBridge.log("【VCAM】[transform-load] " + t);
        } finally {
            if (fis != null) {
                try {
                    fis.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static void save(String videoPath) {
        Properties props = new Properties();
        props.setProperty("size", String.valueOf(size));
        props.setProperty("aspectRatio", String.valueOf(aspectRatio));
        props.setProperty("zoom", String.valueOf(zoom));
        props.setProperty("offsetX", String.valueOf(offsetX));
        props.setProperty("offsetY", String.valueOf(offsetY));

        if (!writeProps(videoPath, props)) {
            try {
                String fallback = Environment.getExternalStorageDirectory().getPath() + "/DCIM/Camera1/";
                if (!fallback.equals(videoPath)) {
                    writeProps(fallback, props);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static File resolveReadableFile(String videoPath) {
        try {
            if (videoPath != null) {
                File f = new File(videoPath, CONFIG_FILE_NAME);
                if (f.exists() && f.canRead()) {
                    return f;
                }
            }
            File fallback = new File(Environment.getExternalStorageDirectory().getPath() + "/DCIM/Camera1/", CONFIG_FILE_NAME);
            if (fallback.exists() && fallback.canRead()) {
                return fallback;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean writeProps(String dirPath, Properties props) {
        if (dirPath == null) {
            return false;
        }
        FileOutputStream fos = null;
        try {
            File dir = new File(dirPath);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            File cfg = new File(dir, CONFIG_FILE_NAME);
            fos = new FileOutputStream(cfg);
            props.store(fos, "VCAM Real-Time Transform");
            fos.flush();
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static float parseFloat(String raw, float fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Float.parseFloat(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}
