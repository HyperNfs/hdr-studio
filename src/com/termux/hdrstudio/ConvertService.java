package com.termux.hdrstudio;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.IBinder;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Log;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs one conversion in a foreground service so leaving the app does not kill it.
 * Progress is published in {@link #state} and polled by MainActivity.
 */
public class ConvertService extends Service {
    private static final String TAG = "HDRStudio";
    private static final String CHANNEL = "convert";
    private static final int NOTIF_ID = 42;
    public static final String ACTION_CANCEL = "com.termux.hdrstudio.CANCEL";
    public static final String EXTRA_SRC = "src";
    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_STRENGTH = "strength";

    public static class State {
        public volatile boolean running;
        public volatile int mode;
        public volatile float progress = -1f; // <0 = indeterminate
        public volatile long frames, total;
        public volatile String step = "";
        public volatile String error;
        public volatile Uri output;
        public volatile String outputName;
        public volatile Transcoder transcoder;
        public volatile boolean cancelled;
        public volatile boolean photo;
        public volatile String note;
        public volatile long finishedAt;

        public boolean finished() {
            return !running && (output != null || error != null);
        }
    }

    public static volatile State state = new State();
    private static final AtomicInteger seq = new AtomicInteger();

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;

        if (ACTION_CANCEL.equals(intent.getAction())) {
            State s = state;
            s.cancelled = true;
            if (s.transcoder != null) s.transcoder.cancel();
            return START_NOT_STICKY;
        }

        if (state.running) return START_NOT_STICKY; // one conversion at a time

        Uri src = intent.getParcelableExtra(EXTRA_SRC);
        int mode = intent.getIntExtra(EXTRA_MODE, Transcoder.MODE_AUTO);
        float strength = intent.getFloatExtra(EXTRA_STRENGTH, 0.4444f);
        if (src == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        State st = new State();
        st.running = true;
        st.mode = mode;
        st.step = "Preparing";
        state = st;

        startForeground(NOTIF_ID, notification(st, true));

        int id = seq.incrementAndGet();
        Thread worker = new Thread(() -> work(id, st, src, mode, strength), "convert-" + id);
        worker.start();
        return START_NOT_STICKY;
    }

    private void work(int id, State st, Uri src, int mode, float strength) {
        Uri out = null;
        String name = null;
        try {
            ContentResolver cr = getContentResolver();
            String type = cr.getType(src);
            if (type != null && type.startsWith("image/")) {
                st.photo = true;
                st.mode = Transcoder.MODE_SDR_TO_HDR;
                st.step = "Converting photo";
                String photoBase = stripExt(displayName(cr, src));
                PhotoConverter.Result pr = PhotoConverter.convert(this, src, photoBase, strength,
                        () -> st.cancelled);
                st.output = pr.uri;
                st.outputName = pr.name;
                st.note = pr.note;
                st.progress = 1f;
                st.step = "Done";
                return;
            }
            if (mode == Transcoder.MODE_AUTO) {
                mode = Transcoder.detectMode(this, src);
                st.mode = mode;
            }
            String base = displayName(cr, src);
            String suffix = mode == Transcoder.MODE_SDR_TO_HDR ? "_HDR"
                    : mode == Transcoder.MODE_HDR_TO_SDR ? "_SDR" : "_remux";
            name = stripExt(base) + suffix + ".mp4";

            ContentValues v = new ContentValues();
            v.put(MediaStore.Video.Media.DISPLAY_NAME, name);
            v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            v.put(MediaStore.Video.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MOVIES + "/HDR Studio");
            v.put(MediaStore.Video.Media.IS_PENDING, 1);
            out = cr.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
            if (out == null) throw new Exception("Could not create an output file");

            Transcoder t = new Transcoder(this, src, out, mode, strength, (fraction, frames, total) -> {
                st.progress = fraction;
                st.frames = frames;
                st.total = total;
                st.step = t_step(st);
                if (frames % 30 == 0) {
                    try {
                        getSystemService(NotificationManager.class).notify(NOTIF_ID, notification(st, false));
                    } catch (Exception ignored) {
                    }
                }
            });
            st.transcoder = t;
            t.run();
            st.note = t.note();

            ContentValues done = new ContentValues();
            done.put(MediaStore.Video.Media.IS_PENDING, 0);
            cr.update(out, done, null, null);

            st.output = out;
            st.outputName = name;
            st.progress = 1f;
            st.step = "Done";
        } catch (Exception e) {
            Log.e(TAG, "conversion failed", e);
            if (out != null) {
                try {
                    getContentResolver().delete(out, null, null);
                } catch (Exception ignored) {
                }
            }
            st.error = e.getMessage() == null ? e.toString() : e.getMessage();
            if ("Cancelled".equals(e.getMessage())) {
                st.error = null;
                st.step = "Cancelled";
            }
        } finally {
            st.running = false;
            st.transcoder = null;
            st.finishedAt = System.currentTimeMillis();
            try {
                stopForeground(true);
            } catch (Exception ignored) {
            }
            stopSelf();
        }
    }

    private static String t_step(State st) {
        return st.total > 0 ? st.frames + " / " + st.total + " frames" : "Working";
    }

    private String displayName(ContentResolver cr, Uri uri) {
        String name = null;
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) name = c.getString(0);
        } catch (Exception ignored) {
        }
        if (name == null) {
            String last = uri.getLastPathSegment();
            name = last == null ? "video" : last;
        }
        return name;
    }

    private static String stripExt(String n) {
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }

    private Notification notification(State st, boolean starting) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Conversions",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent cancel = PendingIntent.getService(this, 1,
                new Intent(this, ConvertService.class).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        boolean indet = st.progress < 0;
        int pct = indet ? 0 : Math.round(st.progress * 100);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(st.photo ? "Photo \u2192 HDR10"
                        : st.mode == Transcoder.MODE_SDR_TO_HDR ? "SDR \u2192 HDR10"
                        : st.mode == Transcoder.MODE_HDR_TO_SDR ? "HDR \u2192 SDR" : "Remuxing")
                .setContentText(starting ? "Preparing" : pct + "%")
                .setProgress(100, pct, indet)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancel).build());
        return b.build();
    }
}
