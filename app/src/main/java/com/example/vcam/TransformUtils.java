package com.example.vcam;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.Image;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Applies the active TransformConfig to Bitmaps (photo capture), NV21 byte buffers (Camera1 preview callbacks),
 * and Camera2 ImageReader YUV_420_888 / JPEG Images (used by Chrome WebRTC and Camera2 apps).
 */
public class TransformUtils {

    private static final int RING_SLOTS = 3;
    private static final ByteBuffer[][] yuvRingBuffers = new ByteBuffer[RING_SLOTS][3];
    private static int ringIndex = 0;
    private static final Object ringLock = new Object();

    private static final Map<Object, ByteBuffer> transformedPlaneBuffers =
            Collections.synchronizedMap(new WeakHashMap<Object, ByteBuffer>());
    private static volatile Class<?> hookedPlaneClass = null;

    public static Bitmap transformBitmap(Bitmap src) {
        if (src == null || TransformConfig.isIdentity()) {
            return src;
        }
        int width = src.getWidth();
        int height = src.getHeight();
        if (width <= 0 || height <= 0) {
            return src;
        }

        Bitmap output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(output);
        canvas.drawColor(Color.BLACK);

        float quadScaleX = TransformConfig.getQuadScaleX();
        float quadScaleY = TransformConfig.getQuadScaleY();
        float zoom = TransformConfig.getZoom();
        float offsetX = TransformConfig.getOffsetX();
        float offsetY = TransformConfig.getOffsetY();

        float boxW = width * quadScaleX;
        float boxH = height * quadScaleY;
        float boxLeft = (width - boxW) * 0.5f;
        float boxTop = (height - boxH) * 0.5f;

        canvas.save();
        canvas.clipRect(boxLeft, boxTop, boxLeft + boxW, boxTop + boxH);

        float drawW = boxW * zoom;
        float drawH = boxH * zoom;
        float drawLeft = boxLeft + (boxW - drawW) * 0.5f + offsetX * drawW;
        float drawTop = boxTop + (boxH - drawH) * 0.5f - offsetY * drawH;

        RectF dstRect = new RectF(drawLeft, drawTop, drawLeft + drawW, drawTop + drawH);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        canvas.drawBitmap(src, null, dstRect, paint);
        canvas.restore();
        return output;
    }

    public static byte[] transformNV21(byte[] src, int width, int height) {
        if (src == null || width <= 0 || height <= 0 || TransformConfig.isIdentity()) {
            return src;
        }
        int frameSize = width * height;
        int expectedLen = frameSize + (frameSize / 2);
        if (src.length < expectedLen) {
            return src;
        }

        byte[] dst = new byte[src.length];
        // Black in NV21: Y = 16, U = 128, V = 128
        Arrays.fill(dst, 0, frameSize, (byte) 16);
        Arrays.fill(dst, frameSize, expectedLen, (byte) 128);

        int[] mapX = buildMapX(width);
        int[] mapY = buildMapY(height);

        // Transform Y plane
        for (int y = 0; y < height; y++) {
            int sy = mapY[y];
            if (sy < 0) {
                continue;
            }
            int dstRow = y * width;
            int srcRow = sy * width;
            for (int x = 0; x < width; x++) {
                int sx = mapX[x];
                if (sx >= 0) {
                    dst[dstRow + x] = src[srcRow + sx];
                }
            }
        }

        // Transform interleaved VU plane
        int uvHeight = height >> 1;
        int uvWidth = width >> 1;
        for (int y = 0; y < uvHeight; y++) {
            int sy = mapY[y << 1];
            if (sy < 0) {
                continue;
            }
            int dstUvRow = frameSize + y * width;
            int srcUvRow = frameSize + (sy >> 1) * width;
            for (int x = 0; x < uvWidth; x++) {
                int sx = mapX[x << 1];
                if (sx >= 0) {
                    int dstIdx = dstUvRow + (x << 1);
                    int srcIdx = srcUvRow + (sx & ~1);
                    dst[dstIdx] = src[srcIdx];
                    dst[dstIdx + 1] = src[srcIdx + 1];
                }
            }
        }

        return dst;
    }

    /**
     * Transforms an acquired Camera2 ImageReader Image via Plane.getBuffer() interception.
     * No-op when TransformConfig.isIdentity() is true.
     */
    public static void transformAcquiredImage(Image image) {
        if (image == null || TransformConfig.isIdentity()) {
            return;
        }
        try {
            int format = image.getFormat();
            Image.Plane[] planes = image.getPlanes();
            if (planes == null || planes.length == 0) {
                return;
            }
            ensurePlaneBufferHooked(planes[0].getClass());

            if (format == ImageFormat.YUV_420_888 && planes.length >= 3) {
                int width = image.getWidth();
                int height = image.getHeight();
                if (width <= 0 || height <= 0) {
                    return;
                }
                int[] mapX = buildMapX(width);
                int[] mapY = buildMapY(height);
                int[] uvMapX = buildSubsampledMap(mapX, width >> 1);
                int[] uvMapY = buildSubsampledMap(mapY, height >> 1);

                synchronized (ringLock) {
                    int slot = ringIndex;
                    ringIndex = (ringIndex + 1) % RING_SLOTS;

                    ByteBuffer yOut = transformPlane(planes[0], width, height, mapX, mapY, (byte) 16, slot, 0);
                    ByteBuffer uOut = transformPlane(planes[1], width >> 1, height >> 1, uvMapX, uvMapY, (byte) 128, slot, 1);
                    ByteBuffer vOut = transformPlane(planes[2], width >> 1, height >> 1, uvMapX, uvMapY, (byte) 128, slot, 2);

                    if (yOut != null && uOut != null && vOut != null) {
                        transformedPlaneBuffers.put(planes[0], yOut);
                        transformedPlaneBuffers.put(planes[1], uOut);
                        transformedPlaneBuffers.put(planes[2], vOut);
                    }
                }
            } else if (format == ImageFormat.JPEG) {
                transformedPlaneBuffers.remove(planes[0]);
                ByteBuffer srcBuf = planes[0].getBuffer();
                if (srcBuf == null) {
                    return;
                }
                ByteBuffer dup = srcBuf.duplicate();
                dup.rewind();
                byte[] jpegBytes = new byte[dup.remaining()];
                dup.get(jpegBytes);
                Bitmap bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.length);
                if (bmp != null) {
                    Bitmap transformed = transformBitmap(bmp);
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    transformed.compress(Bitmap.CompressFormat.JPEG, 95, baos);
                    byte[] outBytes = baos.toByteArray();
                    ByteBuffer outBuf = ByteBuffer.allocateDirect(outBytes.length);
                    outBuf.put(outBytes);
                    outBuf.flip();
                    transformedPlaneBuffers.put(planes[0], outBuf);
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("【VCAM】[image-transform] " + t);
        }
    }

    private static void ensurePlaneBufferHooked(Class<?> planeClass) {
        if (planeClass == null || hookedPlaneClass == planeClass) {
            return;
        }
        synchronized (TransformUtils.class) {
            if (hookedPlaneClass == planeClass) {
                return;
            }
            hookedPlaneClass = planeClass;
            try {
                XposedHelpers.findAndHookMethod(planeClass, "getBuffer", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (TransformConfig.isIdentity()) {
                            return;
                        }
                        ByteBuffer replaced = transformedPlaneBuffers.get(param.thisObject);
                        if (replaced != null) {
                            param.setResult(replaced.duplicate());
                        }
                    }
                });
            } catch (Throwable t) {
                XposedBridge.log("【VCAM】[plane-hook] " + t);
            }
        }
    }

    private static ByteBuffer transformPlane(
            Image.Plane plane,
            int planeW,
            int planeH,
            int[] mapX,
            int[] mapY,
            byte fillValue,
            int slot,
            int planeIndex) {
        transformedPlaneBuffers.remove(plane);
        ByteBuffer origBuf = plane.getBuffer();
        if (origBuf == null) {
            return null;
        }
        ByteBuffer dup = origBuf.duplicate();
        dup.rewind();
        int len = dup.remaining();
        if (len <= 0) {
            return null;
        }
        byte[] src = new byte[len];
        dup.get(src);

        byte[] dst = new byte[len];
        Arrays.fill(dst, fillValue);

        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();

        for (int y = 0; y < planeH; y++) {
            int sy = mapY[y];
            if (sy < 0) {
                continue;
            }
            int dstRow = y * rowStride;
            int srcRow = sy * rowStride;
            if (pixelStride == 1) {
                for (int x = 0; x < planeW; x++) {
                    int sx = mapX[x];
                    if (sx >= 0) {
                        int dIdx = dstRow + x;
                        int sIdx = srcRow + sx;
                        if (dIdx < len && sIdx < len) {
                            dst[dIdx] = src[sIdx];
                        }
                    }
                }
            } else {
                for (int x = 0; x < planeW; x++) {
                    int sx = mapX[x];
                    if (sx >= 0) {
                        int dIdx = dstRow + x * pixelStride;
                        int sIdx = srcRow + sx * pixelStride;
                        if (dIdx < len && sIdx < len) {
                            dst[dIdx] = src[sIdx];
                        }
                    }
                }
            }
        }

        ByteBuffer out = yuvRingBuffers[slot][planeIndex];
        if (out == null || out.capacity() < len) {
            out = ByteBuffer.allocateDirect(len);
            yuvRingBuffers[slot][planeIndex] = out;
        }
        out.clear();
        out.put(dst, 0, len);
        out.flip();
        return out;
    }

    private static int[] buildSubsampledMap(int[] fullMap, int halfSize) {
        int[] half = new int[halfSize];
        for (int i = 0; i < halfSize; i++) {
            int fullIdx = i << 1;
            int mapped = (fullIdx < fullMap.length) ? fullMap[fullIdx] : -1;
            if (mapped < 0) {
                half[i] = -1;
            } else {
                int h = mapped >> 1;
                half[i] = h >= halfSize ? halfSize - 1 : h;
            }
        }
        return half;
    }

    private static int[] buildMapX(int width) {
        float quadScaleX = TransformConfig.getQuadScaleX();
        float zoom = TransformConfig.getZoom();
        float offsetX = TransformConfig.getOffsetX();
        float boxMinX = 0.5f - quadScaleX * 0.5f;
        float boxMaxX = 0.5f + quadScaleX * 0.5f;

        int[] mapX = new int[width];
        for (int x = 0; x < width; x++) {
            float nx = (x + 0.5f) / width;
            if (nx < boxMinX || nx > boxMaxX) {
                mapX[x] = -1;
            } else {
                float bx = (nx - boxMinX) / quadScaleX;
                float sx = (bx - 0.5f) / zoom + 0.5f - offsetX;
                if (sx < 0.0f || sx >= 1.0f) {
                    mapX[x] = -1;
                } else {
                    int ix = (int) (sx * width);
                    mapX[x] = ix >= width ? width - 1 : ix;
                }
            }
        }
        return mapX;
    }

    private static int[] buildMapY(int height) {
        float quadScaleY = TransformConfig.getQuadScaleY();
        float zoom = TransformConfig.getZoom();
        float offsetY = TransformConfig.getOffsetY();
        float boxMinY = 0.5f - quadScaleY * 0.5f;
        float boxMaxY = 0.5f + quadScaleY * 0.5f;

        int[] mapY = new int[height];
        for (int y = 0; y < height; y++) {
            float ny = (y + 0.5f) / height;
            if (ny < boxMinY || ny > boxMaxY) {
                mapY[y] = -1;
            } else {
                float by = (ny - boxMinY) / quadScaleY;
                // Image Y is top-down: positive offsetY moves content UP
                float sy = (by - 0.5f) / zoom + 0.5f + offsetY;
                if (sy < 0.0f || sy >= 1.0f) {
                    mapY[y] = -1;
                } else {
                    int iy = (int) (sy * height);
                    mapY[y] = iy >= height ? height - 1 : iy;
                }
            }
        }
        return mapY;
    }
}
