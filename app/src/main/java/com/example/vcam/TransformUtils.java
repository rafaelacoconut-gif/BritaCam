package com.example.vcam;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;

import java.util.Arrays;

/**
 * Applies the active TransformConfig to Bitmaps (photo capture) and NV21 byte buffers (Camera1 preview callbacks).
 */
public class TransformUtils {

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

        float quadScaleX = TransformConfig.getQuadScaleX();
        float quadScaleY = TransformConfig.getQuadScaleY();
        float zoom = TransformConfig.getZoom();
        float offsetX = TransformConfig.getOffsetX();
        float offsetY = TransformConfig.getOffsetY();

        float boxMinX = 0.5f - quadScaleX * 0.5f;
        float boxMaxX = 0.5f + quadScaleX * 0.5f;
        float boxMinY = 0.5f - quadScaleY * 0.5f;
        float boxMaxY = 0.5f + quadScaleY * 0.5f;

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

        int[] mapY = new int[height];
        for (int y = 0; y < height; y++) {
            float ny = (y + 0.5f) / height;
            if (ny < boxMinY || ny > boxMaxY) {
                mapY[y] = -1;
            } else {
                float by = (ny - boxMinY) / quadScaleY;
                // NV21 Y is top-down: positive offsetY moves content UP
                float sy = (by - 0.5f) / zoom + 0.5f + offsetY;
                if (sy < 0.0f || sy >= 1.0f) {
                    mapY[y] = -1;
                } else {
                    int iy = (int) (sy * height);
                    mapY[y] = iy >= height ? height - 1 : iy;
                }
            }
        }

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
}
