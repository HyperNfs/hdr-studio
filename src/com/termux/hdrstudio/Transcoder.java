package com.termux.hdrstudio;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * SDR -> HDR10 (HEVC Main10, PQ/BT.2020), HDR -> SDR (H.264, BT.709) and plain remux.
 * Video goes through MediaCodec + a GL shader; audio is copied without re-encoding.
 */
public final class Transcoder {
    private static final String TAG = "HDRStudio";

    public static final int MODE_SDR_TO_HDR = 0;
    public static final int MODE_HDR_TO_SDR = 1;
    public static final int MODE_REMUX = 2;
    public static final int MODE_AUTO = -1;

    public interface Listener {
        void onProgress(float fraction, long frames, long totalFrames);
    }

    private final Context ctx;
    private final Uri src;
    private final Uri dst;
    private final int mode;
    private final float strength;
    private final Listener listener;

    private volatile boolean cancelled;
    private volatile String currentStep = "Preparing";
    private volatile String note = "";

    private MediaMuxer muxer;
    private int muxVideoTrack = -1;
    private int muxAudioTrack = -1;
    private boolean muxStarted;
    private MediaFormat pendingAudio;
    private long lastVideoPts = -1;

    /**
     * Picks the direction from the file's own color metadata. PQ/HLG (or BT.2020 without a
     * transfer function) means the file is already HDR, so it gets rolled back to SDR.
     */
    public static int detectMode(Context c, Uri src) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(c, src, null);
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.containsKey(MediaFormat.KEY_MIME) ? f.getString(MediaFormat.KEY_MIME) : null;
                if (mime != null && mime.startsWith("video/")) {
                    return isHdr(f) ? MODE_HDR_TO_SDR : MODE_SDR_TO_HDR;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "could not read color metadata, assuming SDR: " + e);
        } finally {
            ex.release();
        }
        return MODE_SDR_TO_HDR;
    }

    private static boolean isHdr(MediaFormat f) {
        int transfer = f.containsKey(MediaFormat.KEY_COLOR_TRANSFER)
                ? f.getInteger(MediaFormat.KEY_COLOR_TRANSFER) : -1;
        if (transfer == 6 || transfer == 7) return true; // ST2084 (PQ) or HLG
        int standard = f.containsKey(MediaFormat.KEY_COLOR_STANDARD)
                ? f.getInteger(MediaFormat.KEY_COLOR_STANDARD) : -1;
        return standard == 6 && transfer < 0; // BT.2020, transfer unlabelled: treat as HDR
    }

    public Transcoder(Context ctx, Uri src, Uri dst, int mode, float strength, Listener listener) {
        this.ctx = ctx;
        this.src = src;
        this.dst = dst;
        this.mode = mode;
        this.strength = strength;
        this.listener = listener;
    }

    public void cancel() {
        cancelled = true;
    }

    public String step() {
        return currentStep;
    }

    /** What the encoder actually did, e.g. "8-bit fallback; encoders=...". */
    public String note() {
        return note;
    }

    private void checkCancel() throws IOException {
        if (cancelled) throw new IOException("Cancelled");
    }

    public void run() throws Exception {
        ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(dst, "rw");
        if (pfd == null) throw new IOException("Cannot open output file");
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(ctx, src, null);
            int videoTrack = -1, audioTrack = -1;
            MediaFormat videoFormat = null, audioFormat = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.containsKey(MediaFormat.KEY_MIME) ? f.getString(MediaFormat.KEY_MIME) : null;
                if (mime == null) continue;
                if (videoTrack < 0 && mime.startsWith("video/")) {
                    videoTrack = i;
                    videoFormat = f;
                } else if (audioTrack < 0 && mime.startsWith("audio/")) {
                    audioTrack = i;
                    audioFormat = f;
                }
            }
            if (videoTrack < 0 || videoFormat == null) throw new IOException("No video track in this file");

            muxer = new MediaMuxer(pfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            // added once the video format is known, so video stays stream 0 like the source
            pendingAudio = audioFormat;

            if (mode == MODE_REMUX) {
                currentStep = "Copying";
                copyTracks(ex, videoTrack, audioFormat == null ? -1 : audioTrack, videoFormat, audioFormat);
            } else {
                transcodeVideo(ex, videoTrack, videoFormat);
                if (audioFormat != null && muxAudioTrack < 0) Log.w(TAG, "audio dropped");
                if (audioFormat != null && muxAudioTrack >= 0) {
                    currentStep = "Copying audio";
                    copyAudio(ex, audioTrack, audioFormat);
                }
            }
        } finally {
            if (muxer != null) {
                try {
                    if (muxStarted) muxer.stop();
                } catch (Exception e) {
                    Log.w(TAG, "muxer stop: " + e);
                }
                muxer.release();
                muxer = null;
            }
            try {
                ex.release();
            } catch (Exception ignored) {
            }
            pfd.close();
        }
    }

    // ---------------------------------------------------------------- video

    private void transcodeVideo(MediaExtractor ex, int track, MediaFormat format) throws Exception {
        String mime = format.getString(MediaFormat.KEY_MIME);
        int srcW = format.getInteger(MediaFormat.KEY_WIDTH);
        int srcH = format.getInteger(MediaFormat.KEY_HEIGHT);
        int rotation = format.containsKey(MediaFormat.KEY_ROTATION)
                ? format.getInteger(MediaFormat.KEY_ROTATION) : 0;
        int fps = format.containsKey(MediaFormat.KEY_FRAME_RATE)
                ? Math.max(1, Math.round((float) format.getInteger(MediaFormat.KEY_FRAME_RATE))) : 30;
        long durationUs = format.containsKey(MediaFormat.KEY_DURATION)
                ? format.getLong(MediaFormat.KEY_DURATION) : 0;

        boolean sideways = rotation == 90 || rotation == 270;
        int outW = sideways ? srcH : srcW;
        int outH = sideways ? srcW : srcH;
        // keep the long side at 4K (portrait counts the same), then ask the encoder for the rest
        float scale = Math.min(1f, Math.min(3840f / Math.max(outW, outH), 2160f / Math.min(outW, outH)));
        outW = (Math.round(outW * scale) / 2) * 2;
        outH = (Math.round(outH * scale) / 2) * 2;

        // HLG never arrives as PQ, so the HDR->SDR shader needs to know which one to decode
        int transfer = format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)
                ? format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) : -1;
        boolean hlg = transfer == 7;
        boolean hdr = mode == MODE_SDR_TO_HDR;
        int[] fit = fitSize(hdr ? "video/hevc" : "video/avc", outW, outH);
        outW = fit[0];
        outH = fit[1];

        EncoderSpec spec = hdr ? hevc10bitSpec(outW, outH, fps) : avc8bitSpec(outW, outH, fps);

        currentStep = "Starting encoder";
        MediaCodec encoder = createEncoder(spec);
        note = spec.note;
        // the 8-bit fallback writes HLG instead of PQ: it survives an SDR screen
        boolean outHlg = hdr && !spec.hdr;
        App.report(ctx, "source " + srcW + "x" + srcH + " rot=" + rotation
                + " -> output " + outW + "x" + outH
                + (outHlg ? " hlg" : " pq")
                + " mode=" + mode
                + " strength=" + strength
                + " encoder=" + spec.mime + " note=" + spec.note);
        Surface encSurface = encoder.createInputSurface();

        GlRenderer gl = new GlRenderer();
        MediaCodec decoder = null;
        try {
            currentStep = "Preparing shaders";
            gl.init(encSurface, srcW, srcH, rotation, mode, strength, hlg, outHlg);
            encoder.start();

            currentStep = "Decoding";
            decoder = MediaCodec.createDecoderByType(mime);
            // Strip the rotation: some decoders rotate in surface mode on their own, which would
            // double up with the shader's rotation.
            MediaFormat decFormat = new MediaFormat(format);
            decFormat.removeKey(MediaFormat.KEY_ROTATION);
            decoder.configure(decFormat, gl.inputSurface(), null, 0);
            decoder.start();

            long totalFrames = durationUs > 0 ? Math.max(1, durationUs * fps / 1_000_000L) : 0;
            decodeRenderEncode(ex, track, decoder, encoder, gl, outW, outH, totalFrames);
        } finally {
            try {
                encSurface.release();
            } catch (Exception ignored) {
            }
            try {
                if (decoder != null) decoder.stop();
            } catch (Exception ignored) {
            }
            if (decoder != null) decoder.release();
            gl.release();
            try {
                encoder.stop();
            } catch (Exception ignored) {
            }
            encoder.release();
        }
    }

    private void decodeRenderEncode(MediaExtractor ex, int track, MediaCodec decoder, MediaCodec encoder,
                                    GlRenderer gl, int outW, int outH, long totalFrames) throws Exception {
        MediaFormat inFormat = ex.getTrackFormat(track);
        int maxInput = inFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)
                ? inFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) : (1 << 20);
        ex.selectTrack(track);

        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        long frames = 0;
        long deadline = System.currentTimeMillis() + 6L * 60L * 60L * 1000L; // stall guard

        while (true) {
            checkCancel();
            if (System.currentTimeMillis() > deadline) throw new IOException("Timed out while converting");

            if (!inputDone) {
                int inIdx = decoder.dequeueInputBuffer(10_000);
                if (inIdx >= 0) {
                    ByteBuffer buf = decoder.getInputBuffer(inIdx);
                    if (buf == null) buf = decoder.getInputBuffers()[inIdx]; // old API path
                    int size = ex.readSampleData(buf, 0);
                    if (size < 0) {
                        decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        decoder.queueInputBuffer(inIdx, 0, size, ex.getSampleTime(), 0);
                        ex.advance();
                    }
                }
            }

            int outIdx = decoder.dequeueOutputBuffer(info, 10_000);
            if (outIdx >= 0) {
                boolean render = info.size > 0;
                decoder.releaseOutputBuffer(outIdx, render);
                if (render) {
                    if (!gl.awaitFrame(10_000)) throw new IOException("Decoder produced no frame");
                    gl.drawFrame(info.presentationTimeUs, outW, outH);
                    drainEncoder(encoder, false);
                    frames++;
                    if (listener != null) {
                        listener.onProgress(totalFrames > 0 ? Math.min(1f, frames / (float) totalFrames) : -1f,
                                frames, totalFrames);
                    }
                }
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        }

        currentStep = "Finishing video";
        encoder.signalEndOfInputStream();
        drainEncoder(encoder, true);
    }

    private void drainEncoder(MediaCodec encoder, boolean endOfStream) throws Exception {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long deadline = System.currentTimeMillis() + 30_000;
        while (true) {
            int idx = encoder.dequeueOutputBuffer(info, endOfStream ? 10_000 : 0);
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) return;
                if (System.currentTimeMillis() > deadline) throw new IOException("Encoder stalled");
                continue;
            }
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxVideoTrack < 0) {
                    MediaFormat actual = encoder.getOutputFormat();
                    App.append(ctx, "actual: " + describe(actual));
                    muxVideoTrack = muxer.addTrack(actual);
                    addPendingAudio();
                    startMuxer();
                }
                continue;
            }
            if (idx < 0) continue;
            ByteBuffer buf = encoder.getOutputBuffer(idx);
            if (buf != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                buf.position(info.offset);
                buf.limit(info.offset + info.size);
                if (info.presentationTimeUs <= lastVideoPts) info.presentationTimeUs = lastVideoPts + 1;
                lastVideoPts = info.presentationTimeUs;
                muxer.writeSampleData(muxVideoTrack, buf, info);
            }
            encoder.releaseOutputBuffer(idx, false);
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
        }
    }

    // ---------------------------------------------------------------- audio / remux

    private void copyAudio(MediaExtractor ex, int track, MediaFormat format) throws IOException {
        if (muxAudioTrack < 0) return;
        ex.selectTrack(track);
        int max = format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)
                ? format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) : (1 << 16);
        ByteBuffer buf = ByteBuffer.allocateDirect(Math.max(64 * 1024, max));
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            checkCancel();
            buf.clear();
            int size = ex.readSampleData(buf, 0);
            if (size < 0) break;
            info.offset = 0;
            info.size = size;
            info.presentationTimeUs = ex.getSampleTime();
            info.flags = ex.getSampleFlags();
            muxer.writeSampleData(muxAudioTrack, buf, info);
            ex.advance();
        }
    }

    private void copyTracks(MediaExtractor ex, int videoTrack, int audioTrack,
                            MediaFormat videoFormat, MediaFormat audioFormat) throws IOException {
        int vOut = -1, aOut = -1;
        try {
            vOut = muxer.addTrack(videoFormat);
            aOut = audioTrack >= 0 && audioFormat != null ? muxer.addTrack(audioFormat) : -1;
        } catch (Exception e) {
            throw new IOException("This file has a stream MP4 cannot hold: " + e.getMessage());
        }
        startMuxer();
        // video first (in order), then audio: MediaMuxer only needs per-track order
        copyTrack(ex, videoTrack, vOut, videoFormat);
        if (aOut >= 0) copyTrack(ex, audioTrack, aOut, audioFormat);
    }

    private void copyTrack(MediaExtractor ex, int track, int outTrack, MediaFormat format) throws IOException {
        ex.selectTrack(track);
        int max = format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)
                ? format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) : (1 << 22);
        ByteBuffer buf = ByteBuffer.allocateDirect(Math.max(1 << 16, max));
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            checkCancel();
            buf.clear();
            int size = ex.readSampleData(buf, 0);
            if (size < 0) break;
            info.offset = 0;
            info.size = size;
            info.presentationTimeUs = ex.getSampleTime();
            info.flags = ex.getSampleFlags();
            muxer.writeSampleData(outTrack, buf, info);
            ex.advance();
        }
    }

    private void addPendingAudio() {
        if (pendingAudio == null || muxAudioTrack >= 0) return;
        try {
            muxAudioTrack = muxer.addTrack(pendingAudio);
        } catch (Exception e) {
            Log.w(TAG, "audio track not muxable, dropping audio: " + e);
            muxAudioTrack = -1;
        }
        pendingAudio = null;
    }

    private void startMuxer() {
        if (muxStarted) return;
        if (muxVideoTrack < 0 && muxAudioTrack < 0 && mode != MODE_REMUX) return;
        muxer.start();
        muxStarted = true;
    }

    // ---------------------------------------------------------------- encoder setup

    /** One line per HEVC encoder: name and whether it advertises a Main10 profile. */
    private static String hevcEncoders() {
        StringBuilder sb = new StringBuilder();
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!info.isEncoder() || info.isAlias()) continue;
            boolean hevc = false;
            for (String t : info.getSupportedTypes()) if (t.equalsIgnoreCase("video/hevc")) hevc = true;
            if (!hevc) continue;
            boolean main10 = false;
            try {
                for (MediaCodecInfo.CodecProfileLevel pl : info.getCapabilitiesForType("video/hevc").profileLevels) {
                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                            || pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                            || pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus) main10 = true;
                }
            } catch (Exception ignored) {
            }
            if (sb.length() > 0) sb.append(", ");
            sb.append(info.getName()).append(main10 ? "[Main10]" : "[Main]");
        }
        return sb.toString();
    }

    /** Colour/profile tags the encoder really wrote, for the diagnostics file. */
    private static String describe(MediaFormat f) {
        StringBuilder sb = new StringBuilder();
        String[] keys = {MediaFormat.KEY_PROFILE, MediaFormat.KEY_COLOR_STANDARD,
                MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.KEY_COLOR_RANGE};
        String[] names = {"profile", "standard", "transfer", "range"};
        for (int i = 0; i < keys.length; i++) {
            if (f.containsKey(keys[i])) {
                if (sb.length() > 0) sb.append(" ");
                sb.append(names[i]).append("=").append(f.getInteger(keys[i]));
            }
        }
        return sb.length() == 0 ? "no tags" : sb.toString();
    }

    private static final class EncoderSpec {
        String mime;
        int width, height, fps, bitrate;
        boolean hdr;
        String note = "";
    }

    private EncoderSpec hevc10bitSpec(int w, int h, int fps) {
        EncoderSpec s = new EncoderSpec();
        s.mime = "video/hevc";
        s.width = w;
        s.height = h;
        s.fps = fps;
        s.bitrate = bitrateFor(w, h, fps, 0.14); // ~8.7 Mbps at 1080p30
        s.hdr = true;
        return s;
    }

    private EncoderSpec avc8bitSpec(int w, int h, int fps) {
        EncoderSpec s = new EncoderSpec();
        s.mime = "video/avc";
        s.width = w;
        s.height = h;
        s.fps = fps;
        s.bitrate = bitrateFor(w, h, fps, 0.09);
        s.hdr = false;
        return s;
    }

    /** Shrinks the frame to what a surface encoder for this mime actually accepts. */
    private static int[] fitSize(String mime, int w, int h) {
        int maxW = 0, maxH = 0;
        boolean fits = false;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!info.isEncoder() || info.isAlias()) continue;
            boolean has = false;
            for (String t : info.getSupportedTypes()) if (t.equalsIgnoreCase(mime)) has = true;
            if (!has) continue;
            try {
                MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(mime);
                boolean surface = false;
                for (int c : caps.colorFormats) {
                    if (c == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) surface = true;
                }
                if (!surface) continue;
                MediaCodecInfo.VideoCapabilities vc = caps.getVideoCapabilities();
                if (vc.isSizeSupported(w, h)) fits = true;
                maxW = Math.max(maxW, vc.getSupportedWidths().getUpper());
                maxH = Math.max(maxH, vc.getSupportedHeights().getUpper());
            } catch (Exception ignored) {
            }
        }
        if (fits || maxW < 2 || maxH < 2) return new int[]{w, h};
        double k = Math.min(1.0, Math.min((double) maxW / w, (double) maxH / h));
        int nw = Math.max(2, (int) (Math.round(w * k) / 2) * 2);
        int nh = Math.max(2, (int) (Math.round(h * k) / 2) * 2);
        Log.w(TAG, "encoder caps " + maxW + "x" + maxH + ", encoding at " + nw + "x" + nh);
        return new int[]{nw, nh};
    }

    private static int bitrateFor(int w, int h, int fps, double factor) {
        double bits = (double) w * h * fps * factor;
        return (int) Math.max(2_000_000, Math.min(bits, 80_000_000));
    }

    private MediaCodec createEncoder(EncoderSpec spec) throws IOException {
        if (spec.hdr) {
            MediaCodecInfo info = findEncoder(spec.mime, spec.width, spec.height, true);
            boolean advertised = info != null;
            // some MediaTek encoders do Main10 without advertising it, so try the plain
            // HEVC encoder too before settling for 8-bit PQ
            if (info == null) info = findEncoder(spec.mime, spec.width, spec.height, false);
            if (info != null) {
                // 1: full HDR signalling, 2: no bit-depth key, 3: Main10 profile only
                int[][] attempts = {{1}, {2}, {3}};
                for (int[] a : attempts) {
                    MediaCodec c = null;
                    try {
                        c = MediaCodec.createByCodecName(info.getName());
                        c.configure(hdrFormat(spec, a[0]), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                        spec.note = "Main10" + (advertised ? "" : " (not advertised)")
                                + ", signalling variant " + a[0];
                        return c;
                    } catch (Exception e) {
                        Log.w(TAG, "HDR encoder attempt " + a[0] + " failed: " + e);
                        if (c != null) try {
                            c.release();
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
            // device cannot do 10-bit: fall back to 8-bit BT.2020 PQ (still tagged HDR)
            spec.hdr = false;
            spec.note = "8-bit HLG fallback; encoders=" + hevcEncoders();
            MediaCodec c = createSdrHevc(spec);
            Log.w(TAG, "No Main10 encoder, using 8-bit HEVC");
            return c;
        }
        MediaCodecInfo info = findEncoder("video/avc", spec.width, spec.height, false);
        if (info == null) {
            spec.mime = "video/hevc";
            info = findEncoder("video/hevc", spec.width, spec.height, false);
            if (info == null) throw new IOException("No hardware video encoder found");
            return createEncoderFor(info, spec, false);
        }
        return createEncoderFor(info, spec, false);
    }

    private MediaCodec createSdrHevc(EncoderSpec spec) throws IOException {
        MediaCodecInfo info = findEncoder("video/hevc", spec.width, spec.height, false);
        if (info == null) throw new IOException("No HEVC encoder on this device");
        MediaCodec c = MediaCodec.createByCodecName(info.getName());
        MediaFormat f = baseFormat(spec);
        try {
            f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
            // HLG, not PQ: in 8 bits PQ leaves the picture flat on an SDR-only screen
            f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG);
            f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        } catch (Exception ignored) {
        }
        c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        return c;
    }

    private MediaCodec createEncoderFor(MediaCodecInfo info, EncoderSpec spec, boolean hdr) throws IOException {
        MediaCodec c = MediaCodec.createByCodecName(info.getName());
        MediaFormat f = hdr ? hdrFormat(spec, 1) : baseFormat(spec);
        c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        return c;
    }

    private MediaFormat baseFormat(EncoderSpec spec) {
        MediaFormat f = MediaFormat.createVideoFormat(spec.mime, spec.width, spec.height);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, spec.bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, spec.fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        return f;
    }

    private MediaFormat hdrFormat(EncoderSpec spec, int variant) {
        MediaFormat f = baseFormat(spec);
        f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10);
        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084);
        f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        // "bit-depth" is the platform key name; KEY_BIT_DEPTH only exists on API 33+
        if (variant == 1) f.setInteger("bit-depth", 10);
        return f;
    }

    private static MediaCodecInfo findEncoder(String mime, int w, int h, boolean tenBit) {
        MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        MediaCodecInfo fallback = null;
        for (MediaCodecInfo info : list.getCodecInfos()) {
            if (!info.isEncoder() || info.isAlias()) continue;
            boolean typeOk = false;
            for (String t : info.getSupportedTypes()) if (t.equalsIgnoreCase(mime)) typeOk = true;
            if (!typeOk) continue;
            MediaCodecInfo.CodecCapabilities caps;
            try {
                caps = info.getCapabilitiesForType(mime);
            } catch (Exception e) {
                continue;
            }
            boolean surface = false;
            for (int f : caps.colorFormats) {
                if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) surface = true;
            }
            if (!surface) continue;
            if (!caps.getVideoCapabilities().isSizeSupported(w, h)) continue;
            boolean main10 = false;
            for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                if (pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                        || pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                        || pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus) {
                    main10 = true;
                }
            }
            if (tenBit) {
                if (main10) return info;
                if (fallback == null) fallback = info;
            } else {
                return info;
            }
        }
        return tenBit ? null : fallback;
    }
}
