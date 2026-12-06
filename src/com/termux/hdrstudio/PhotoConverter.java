package com.termux.hdrstudio;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.MediaStore;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Turns one still image into an HDR10 still: the same shader the video path uses renders
 * into the device HEIF encoder (10-bit PQ). If this phone has no image encoder that takes a
 * surface, the pixels are converted on the CPU and written as a 16-bit PQ PNG instead.
 */
final class PhotoConverter {
    private static final int MAX_SIDE = 4096;

    static final class Result {
        Uri uri;
        String name;
        String note;
    }

    /** Decodes, renders and encodes one photo. Photos only go SDR -> HDR. */
    static Result convert(Context ctx, Uri src, String base, float strength,
                          java.util.function.BooleanSupplier cancel) throws Exception {
        Bitmap bmp = decode(ctx, src);
        Result r = new Result();
        try {
            r.uri = writeHeic(ctx, bmp, base, strength, cancel);
            r.note = "heic " + bmp.getWidth() + "x" + bmp.getHeight();
        } catch (Throwable e) {
            if (isCancel(e)) throw new Exception("Cancelled");
            // no usable image encoder: a 16-bit PNG tagged cICP still carries the PQ signal
            App.append(ctx, "photo: heic failed (" + e + "), writing 16-bit PNG");
            r.uri = writePng(ctx, bmp, base, strength, cancel);
            r.note = "png16 " + bmp.getWidth() + "x" + bmp.getHeight();
        }
        r.name = nameOf(ctx, r.uri);
        App.append(ctx, "photo: " + r.note);
        return r;
    }

    private static Bitmap decode(Context ctx, Uri src) throws Exception {
        ImageDecoder.Source s = ImageDecoder.createSource(ctx.getContentResolver(), src);
        // ImageDecoder applies the EXIF orientation itself, so the bitmap already stands up
        Bitmap b = ImageDecoder.decodeBitmap(s, (dec, info, exif) -> {
            dec.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            dec.setMemorySizePolicy(ImageDecoder.MEMORY_POLICY_LOW_RAM);
            int w = info.getSize().getWidth(), h = info.getSize().getHeight();
            int side = Math.max(w, h);
            if (side > MAX_SIDE) {
                double k = (double) MAX_SIDE / side;
                dec.setTargetSize((int) Math.round(w * k), (int) Math.round(h * k));
            }
        });
        Bitmap argb = b.getConfig() == Bitmap.Config.ARGB_8888 ? b
                : b.copy(Bitmap.Config.ARGB_8888, false);
        if (argb == null) throw new Exception("Could not read that image");
        return argb;
    }

    // ------------------------------------------------------------------ HEIF encoder

    private static boolean isCancel(Throwable e) {
        return "Cancelled".equals(e.getMessage());
    }

    private static Uri writeHeic(Context ctx, Bitmap bmp, String base, float strength,
                                 java.util.function.BooleanSupplier cancel) throws Exception {
        int w = align16(bmp.getWidth()), h = align16(bmp.getHeight());

        MediaFormat f = MediaFormat.createVideoFormat("image/vnd.android.heic", w, h);
        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084);
        f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL);
        try {
            f.setInteger(MediaFormat.KEY_QUALITY, 95);
        } catch (Exception ignored) {
        }
        try {
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10);
        } catch (Exception ignored) {
        }

        MediaCodec enc = MediaCodec.createEncoderByType("image/vnd.android.heic");
        ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 20);
        try {
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            android.view.Surface in = enc.createInputSurface(); // must happen before start()
            enc.start();

            GlRenderer gl = new GlRenderer();
            try {
                gl.initPhoto(in, bmp, strength);
                gl.drawFrame(0, w, h);
            } finally {
                gl.release();
                in.release();
            }
            enc.signalEndOfInputStream();

            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            long deadline = SystemClock.uptimeMillis() + 30000;
            boolean eos = false;
            while (!eos) {
                if (cancel != null && cancel.getAsBoolean()) throw new Exception("Cancelled");
                int idx = enc.dequeueOutputBuffer(bi, 2000);
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    App.append(ctx, "heic format " + enc.getOutputFormat());
                } else if (idx >= 0) {
                    ByteBuffer bb = enc.getOutputBuffer(idx);
                    if (bb != null && bi.size > 0) {
                        byte[] d = new byte[bi.size];
                        bb.position(bi.offset);
                        bb.get(d);
                        out.write(d);
                    }
                    enc.releaseOutputBuffer(idx, false);
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eos = true;
                } else if (SystemClock.uptimeMillis() > deadline) {
                    throw new Exception("HEIF encoder timed out");
                }
            }
        } finally {
            try {
                enc.stop();
            } catch (Exception ignored) {
            }
            enc.release();
        }

        byte[] bytes = out.toByteArray();
        if (bytes.length < 1024) throw new Exception("HEIF encoder produced nothing");
        return save(ctx, base + "_HDR.heic", "image/heic", bytes);
    }

    // ------------------------------------------------------------------ 16-bit PNG fallback

    private static Uri writePng(Context ctx, Bitmap bmp, String base, float strength,
                                java.util.function.BooleanSupplier cancel) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 20);
        writePngBytes(bmp, strength, bos, cancel);
        return save(ctx, base + "_HDR.png", "image/png", bos.toByteArray());
    }

    /** RGB48 PNG with a cICP chunk marking BT.2020 primaries and the PQ transfer. */
    static void writePngBytes(Bitmap bmp, float strength, OutputStream raw,
                              java.util.function.BooleanSupplier cancel) throws Exception {
        int w = bmp.getWidth(), h = bmp.getHeight();
        DataOutputStream out = new DataOutputStream(raw);
        out.write(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});

        ByteBuffer ihdr = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN);
        ihdr.putInt(w).putInt(h).put((byte) 16).put((byte) 2).put((byte) 0).put((byte) 0).put((byte) 0);
        chunk(out, "IHDR", ihdr.array());
        chunk(out, "cICP", new byte[]{9, 16, 0, 1}); // bt2020, PQ, identity matrix, full range

        Deflater d = new Deflater(Deflater.BEST_SPEED);
        d.setStrategy(Deflater.FILTERED);
        ByteArrayOutputStream idat = new ByteArrayOutputStream(1 << 16);
        byte[] row = new byte[1 + w * 6];
        int[] px = new int[w];
        int[] code = new int[3];
        Value v = new Value(strength);

        for (int y = 0; y < h; y++) {
            if (cancel != null && cancel.getAsBoolean()) throw new Exception("Cancelled");
            bmp.getPixels(px, 0, w, 0, y, w, 1);
            row[0] = 0;
            for (int x = 0; x < w; x++) {
                v.encode(px[x], code);
                int o = 1 + x * 6;
                row[o] = (byte) (code[0] >> 8);
                row[o + 1] = (byte) code[0];
                row[o + 2] = (byte) (code[1] >> 8);
                row[o + 3] = (byte) code[1];
                row[o + 4] = (byte) (code[2] >> 8);
                row[o + 5] = (byte) code[2];
            }
            d.setInput(row);
            while (!d.needsInput()) deflate(d, idat);
            if (idat.size() > 0) {
                chunk(out, "IDAT", idat.toByteArray());
                idat.reset();
            }
        }
        d.finish();
        while (!d.finished()) deflate(d, idat);
        if (idat.size() > 0) chunk(out, "IDAT", idat.toByteArray());
        d.end();

        chunk(out, "IEND", new byte[0]);
        out.flush();
    }

    private static final byte[] DEFLATE_BUF = new byte[1 << 16];

    private static void deflate(Deflater d, ByteArrayOutputStream sink) {
        int n = d.deflate(DEFLATE_BUF);
        if (n > 0) sink.write(DEFLATE_BUF, 0, n);
    }

    private static void chunk(DataOutputStream out, String type, byte[] data) throws Exception {
        byte[] t = type.getBytes("US-ASCII");
        out.writeInt(data.length);
        out.write(t);
        out.write(data);
        CRC32 crc = new CRC32();
        crc.update(t);
        crc.update(data);
        out.writeInt((int) crc.getValue());
    }

    // ------------------------------------------------------------------ pixel math

    /** Port of the fragment shader: one sRGB pixel in, three 16-bit PQ codes out. */
    static final class Value {
        private static final float[][] M = {
                {0.6274f, 0.3293f, 0.0433f},
                {0.0691f, 0.9195f, 0.0114f},
                {0.0164f, 0.0880f, 0.8956f}};
        private final float[] lin = new float[256];
        private final float[] pq = new float[4098];
        private final float white, peak;
        private final float[] tmp = new float[3];

        Value(float strength) {
            for (int i = 0; i < 256; i++) {
                float c = i / 255f;
                lin[i] = c < 0.081f ? c / 4.5f : (float) Math.pow((c + 0.099f) / 1.099f, 1 / 0.45);
            }
            for (int i = 0; i <= 4096; i++) pq[i] = pqOetf(i);
            pq[4097] = 1f;
            float st = Math.max(0f, Math.min(1f, strength));
            white = 450f;                 // SDR white, matched to what this class of screen shows
            peak = Math.max(400f + 3600f * st, 472.5f);
        }

        private static float pqOetf(float nits) {
            double y = Math.max(0, Math.min(1, nits / 10000.0));
            double p = Math.pow(y, 0.1593017578125);
            return (float) Math.pow((0.8359375 + 18.8515625 * p) / (1 + 18.6875 * p), 78.84375);
        }

        void encode(int argb, int[] out) {
            float lr = lin[(argb >> 16) & 0xFF], lg = lin[(argb >> 8) & 0xFF], lb = lin[argb & 0xFF];
            for (int i = 0; i < 3; i++) tmp[i] = M[i][0] * lr + M[i][1] * lg + M[i][2] * lb;
            float yv = 0.2627f * tmp[0] + 0.6780f * tmp[1] + 0.0593f * tmp[2];
            yv = Math.max(0f, Math.min(1f, yv));
            // same curve as the shader: midtones ride at y * white, the top tenth stretches
            float t = Math.max(0f, Math.min(1f, (yv - 0.9f) / 0.1f));
            t = t * t * (3f - 2f * t);
            float gain = 1f + (peak / white - 1f) * t;
            for (int i = 0; i < 3; i++) {
                float nits = Math.max(0f, tmp[i]) * white * gain;
                float code;
                if (nits >= 4096f) {
                    code = pqOetf(nits);
                } else {
                    int idx = (int) nits;
                    code = pq[idx] + (pq[idx + 1] - pq[idx]) * (nits - idx);
                }
                out[i] = Math.round(code * 65535f);
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private static int align16(int v) {
        return (v + 15) & ~15;
    }

    private static Uri save(Context ctx, String name, String mime, byte[] bytes) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        v.put(MediaStore.Images.Media.MIME_TYPE, mime);
        v.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/HDR Studio");
        v.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri u = cr.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
        if (u == null) throw new Exception("Could not create the output image");
        try (OutputStream o = cr.openOutputStream(u)) {
            o.write(bytes);
            o.flush();
        }
        ContentValues done = new ContentValues();
        done.put(MediaStore.Images.Media.IS_PENDING, 0);
        cr.update(u, done, null, null);
        return u;
    }

    private static String nameOf(Context ctx, Uri uri) {
        try (android.database.Cursor c = ctx.getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {
        }
        return "HDR photo";
    }
}
