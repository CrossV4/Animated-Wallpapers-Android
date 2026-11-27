package com.onelayf.animatedwallpaper;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;

import java.io.IOException;
import java.io.InputStream;

/**
 * Android Bitmap compositing decoder built on top of ApngParser.
 * Handles APNG frame offsets, blend ops (SOURCE / OVER), and dispose ops
 * (NONE / BACKGROUND / PREVIOUS) onto a single reusable ARGB_8888 canvas Bitmap.
 */
public final class ApngDecoder {

    public interface BitmapFrameListener {
        /**
         * Invoked with the shared composited canvas Bitmap after each frame.
         * Return false to stop decoding early.
         */
        boolean onFrame(Bitmap canvasBitmap, int delayMs) throws IOException;
    }

    private ApngDecoder() {
    }

    public static int decode(InputStream in, BitmapFrameListener listener) throws IOException {
        if (in == null || listener == null) {
            throw new IOException("Invalid APNG input");
        }

        ApngParser.ParsedApng apng = ApngParser.parse(in);
        Bitmap canvasBitmap = Bitmap.createBitmap(
                apng.canvasWidth, apng.canvasHeight, Bitmap.Config.ARGB_8888);
        Bitmap backupBitmap = null;

        Canvas canvas = new Canvas(canvasBitmap);
        Paint srcPaint = new Paint();
        srcPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));

        Paint overPaint = new Paint();
        overPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_OVER));

        Paint clearPaint = new Paint();
        clearPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));

        BitmapFactory.Options decodeOpts = new BitmapFactory.Options();
        decodeOpts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        decodeOpts.inPremultiplied = true;

        int prevDispose = ApngParser.DISPOSE_OP_NONE;
        int prevX = 0;
        int prevY = 0;
        int prevW = 0;
        int prevH = 0;
        int frameCount = 0;

        try {
            for (ApngParser.FrameSpec frame : apng.frames) {
                if (frame.idatPayloads.isEmpty()) {
                    continue;
                }

                // Apply previous frame disposal.
                if (prevDispose == ApngParser.DISPOSE_OP_BACKGROUND) {
                    canvas.drawRect(prevX, prevY, prevX + prevW, prevY + prevH, clearPaint);
                } else if (prevDispose == ApngParser.DISPOSE_OP_PREVIOUS && backupBitmap != null) {
                    canvas.drawBitmap(backupBitmap, 0f, 0f, srcPaint);
                }

                // Save snapshot if current frame requires DISPOSE_OP_PREVIOUS.
                if (frame.disposeOp == ApngParser.DISPOSE_OP_PREVIOUS) {
                    if (backupBitmap == null) {
                        backupBitmap = Bitmap.createBitmap(
                                apng.canvasWidth, apng.canvasHeight, Bitmap.Config.ARGB_8888);
                    }
                    Canvas backupCanvas = new Canvas(backupBitmap);
                    backupCanvas.drawBitmap(canvasBitmap, 0f, 0f, srcPaint);
                }

                byte[] framePng = ApngParser.synthesizeFramePng(apng, frame);
                Bitmap subFrame = BitmapFactory.decodeByteArray(framePng, 0, framePng.length, decodeOpts);
                if (subFrame == null) {
                    throw new IOException("Failed to decode APNG sub-frame");
                }

                try {
                    Paint paint = (frame.blendOp == ApngParser.BLEND_OP_SOURCE) ? srcPaint : overPaint;
                    canvas.drawBitmap(subFrame, frame.xOffset, frame.yOffset, paint);
                } finally {
                    subFrame.recycle();
                }

                frameCount++;
                if (!listener.onFrame(canvasBitmap, frame.getDelayMs())) {
                    break;
                }

                prevDispose = frame.disposeOp;
                prevX = frame.xOffset;
                prevY = frame.yOffset;
                prevW = frame.width;
                prevH = frame.height;
            }
        } finally {
            canvasBitmap.recycle();
            if (backupBitmap != null) {
                backupBitmap.recycle();
            }
        }

        if (frameCount == 0) {
            throw new IOException("APNG produced zero decoded frames");
        }
        return frameCount;
    }
}
