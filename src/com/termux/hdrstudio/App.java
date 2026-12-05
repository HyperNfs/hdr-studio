package com.termux.hdrstudio;

import android.app.Application;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;

/** Installs a crash handler that saves the stack trace to Download/HDR Studio. */
public class App extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            dump(e);
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    private static String lastReport = "";

    /** Overwrites Download/HDR Studio/hdrstudio-last.txt with a short text note. */
    public static void report(android.content.Context c, String text) {
        lastReport = text;
        write(c, "hdrstudio-last.txt", text);
    }

    /** Adds one more fact to the report written earlier. */
    public static void append(android.content.Context c, String text) {
        report(c, lastReport + " | " + text);
    }

    static void write(android.content.Context c, String name, String text) {
        try {
            android.content.ContentResolver cr = c.getContentResolver();
            android.net.Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            cr.delete(collection, MediaStore.MediaColumns.DISPLAY_NAME + "=?", new String[]{name});
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/HDR Studio");
            android.net.Uri u = cr.insert(collection, v);
            if (u == null) return;
            try (OutputStream o = cr.openOutputStream(u)) {
                o.write(text.getBytes("UTF-8"));
                o.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    private void dump(Throwable e) {
        try {
            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            pw.println(Build.MANUFACTURER + " " + Build.MODEL + " / sdk " + Build.VERSION.SDK_INT);
            e.printStackTrace(pw);
            pw.flush();

            write(this, "hdrstudio-crash.txt", sw.toString());
        } catch (Throwable ignored) {
        }
    }
}
