package com.termux.hdrstudio;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.OvershootInterpolator;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQ_PICK = 101;
    private static final int REQ_NOTIF = 102;

    private int bg, card, cardHigh, onSurface, onVariant, outline, primary, onPrimary, container;

    // brightness reads as a percentage of the peak: 100% is 1000 nits, the old ceiling
    private static final int PCT_MIN = 40, PCT_MAX = 400, PCT_DEFAULT = 200;

    private int mode = Transcoder.MODE_AUTO;
    private int pct = PCT_DEFAULT;
    private boolean staleResult;
    private Uri source;
    private String sourceLabel = "Tap to choose a video or photo";

    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextView tvSource, tvSourceMeta, tvDirection, tvStrengthValue, tvHint, tvPct, tvStep,
            tvResult, tvResultLabel;
    private LinearLayout strengthCard, progressCard, resultCard;
    private View convertBtn;
    private MeterView meter;
    private boolean polling;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        buildPalette();
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(bg);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        setContentView(buildUi());
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
        }
        syncFromService();
    }

    @Override
    protected void onResume() {
        super.onResume();
        syncFromService();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    // ------------------------------------------------------------------ theme

    private void buildPalette() {
        bg = sysColor("system_neutral1_1000", 0xFF0F0D13);
        card = sysColor("system_neutral1_900", 0xFF1C1A21);
        cardHigh = sysColor("system_neutral1_800", 0xFF26232E);
        onSurface = sysColor("system_neutral1_100", 0xFFE7E1EA);
        onVariant = sysColor("system_neutral1_300", 0xFFC9C3D0);
        outline = sysColor("system_neutral1_600", 0xFF8B8494);
        primary = sysColor("system_accent1_200", 0xFFD2BCFF);
        onPrimary = sysColor("system_accent1_900", 0xFF2A1B4D);
        container = blend(primary, card, 0.20f);
    }

    private int sysColor(String name, int fallback) {
        if (Build.VERSION.SDK_INT < 31) return fallback;
        int id = getResources().getIdentifier(name, "color", "android");
        if (id == 0) return fallback;
        try {
            return getColor(id);
        } catch (Exception e) {
            return fallback;
        }
    }

    private static int blend(int a, int b, float t) {
        return Color.argb(255,
                (int) (Color.red(a) * t + Color.red(b) * (1 - t)),
                (int) (Color.green(a) * t + Color.green(b) * (1 - t)),
                (int) (Color.blue(a) * t + Color.blue(b) * (1 - t)));
    }

    // ------------------------------------------------------------------ ui

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int top = dp(24) + statusBarHeight();
        root.setPadding(dp(20), top, dp(20), dp(40));
        root.setBackgroundColor(bg);

        TextView kicker = text("ON-DEVICE VIDEO + PHOTO LAB", 12, primary, "sans-serif-medium");
        kicker.setLetterSpacing(0.22f);
        add(root, kicker, 10);

        TextView title = text("Video to HDR", 36, onSurface, "sans-serif-black");
        title.setLetterSpacing(-0.01f);
        add(root, title, 6);

        TextView sub = text("SDR \u21c4 HDR10  \u00b7  photos too  \u00b7  direction detected from the file  \u00b7  no upload",
                13, onVariant, "sans-serif");
        add(root, sub, 22);

        // source
        LinearLayout srcCard = card();
        srcCard.addView(label("SOURCE"));
        tvSource = text(sourceLabel, 17, onSurface, "sans-serif-medium");
        tvSource.setPadding(0, dp(8), 0, dp(4));
        srcCard.addView(tvSource);
        tvSourceMeta = text("", 12, onVariant, "sans-serif");
        tvSourceMeta.setPadding(0, 0, 0, dp(10));
        tvSourceMeta.setVisibility(View.GONE);
        srcCard.addView(tvSourceMeta);
        tvDirection = text("", 12, primary, "sans-serif-medium");
        tvDirection.setPadding(0, 0, 0, dp(16));
        tvDirection.setVisibility(View.GONE);
        srcCard.addView(tvDirection);
        TextView pick = pill("Choose file", true);
        pick.setOnClickListener(v -> pickVideo());
        pressSpring(pick);
        srcCard.addView(pick);
        add(root, srcCard, 14);

        // strength
        strengthCard = card();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView l = label("BRIGHTNESS");
        row.addView(l, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tvStrengthValue = text(PCT_DEFAULT + "%", 13, primary, "sans-serif-medium");
        row.addView(tvStrengthValue);
        strengthCard.addView(row);

        SeekBar bar = new SeekBar(this);
        bar.setMax(PCT_MAX);
        bar.setMin(PCT_MIN);
        bar.setProgress(PCT_DEFAULT);
        bar.setSplitTrack(false);
        bar.setProgressTintList(ColorStateList.valueOf(primary));
        bar.setThumbTintList(ColorStateList.valueOf(primary));
        android.graphics.drawable.LayerDrawable track = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{round(blend(outline, card, 0.55f), dp(3))});
        track.setLayerInset(0, 0, dp(19), 0, dp(19));
        bar.setBackground(track);
        bar.setPadding(dp(4), 0, dp(4), 0);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                pct = p;
                tvStrengthValue.setText(p + "%");
                tvHint.setText(hintFor(p));
            }

            public void onStartTrackingTouch(SeekBar sb) {
            }

            public void onStopTrackingTouch(SeekBar sb) {
            }
        });
        strengthCard.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
        tvHint = text(hintFor(PCT_DEFAULT), 12, onVariant, "sans-serif");
        strengthCard.addView(tvHint);
        strengthCard.setVisibility(View.GONE);
        add(root, strengthCard, 14);

        // convert
        convertBtn = pill("Convert", true);
        convertBtn.setBackground(round(primary, dp(32)));
        ((TextView) convertBtn).setTextColor(onPrimary);
        ((TextView) convertBtn).setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        ((TextView) convertBtn).setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        convertBtn.setElevation(dp(2));
        convertBtn.setOnClickListener(v -> startConvert());
        pressSpring(convertBtn);
        add(root, convertBtn, 14);

        // progress
        progressCard = card();
        progressCard.setVisibility(View.GONE);
        progressCard.addView(label("CONVERTING"));
        tvPct = text("0%", 44, onSurface, "sans-serif-black");
        tvPct.setPadding(0, dp(4), 0, dp(12));
        progressCard.addView(tvPct);
        meter = new MeterView();
        {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(10));
            lp.bottomMargin = dp(14);
            progressCard.addView(meter, lp);
        }
        tvStep = text("", 12, onVariant, "sans-serif");
        progressCard.addView(tvStep);
        TextView cancel = pill("Cancel", false);
        cancel.setOnClickListener(v -> {
            startService(new Intent(this, ConvertService.class).setAction(ConvertService.ACTION_CANCEL));
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(14);
        progressCard.addView(cancel, clp);
        add(root, progressCard, 14);

        // result
        resultCard = card();
        resultCard.setVisibility(View.GONE);
        tvResultLabel = label("SAVED TO MOVIES / HDR STUDIO");
        resultCard.addView(tvResultLabel);
        tvResult = text("", 16, onSurface, "sans-serif-medium");
        tvResult.setPadding(0, dp(8), 0, dp(16));
        resultCard.addView(tvResult);
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        TextView open = pill("Open", true);
        open.setOnClickListener(v -> openResult(false));
        pressSpring(open);
        TextView share = pill("Share", false);
        share.setOnClickListener(v -> openResult(true));
        pressSpring(share);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp1.rightMargin = dp(10);
        actions.addView(open, lp1);
        actions.addView(share, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        resultCard.addView(actions);
        add(root, resultCard, 14);

        TextView foot = text("HDR output: HEVC Main10, PQ / BT.2020, up to a 4000-nit peak, audio copied untouched.\n"
                        + "HDR playback needs an HDR-capable screen; players without HDR show it washed out.",
                11, outline, "sans-serif");
        foot.setLineSpacing(dp(4), 1f);
        add(root, foot, 0);

        ScrollView sc = new ScrollView(this);
        sc.setBackgroundColor(bg);
        sc.setFillViewport(true);
        sc.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sc;
    }

    private class MeterView extends View {
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float f;

        MeterView() {
            super(MainActivity.this);
            track.setColor(blend(outline, card, 0.45f));
            fill.setColor(primary);
        }

        void setFraction(float x) {
            f = Math.max(0f, Math.min(1f, x));
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float h = getHeight();
            float r = h / 2f;
            c.drawRoundRect(0, 0, getWidth(), h, r, r, track);
            if (f > 0.001f) {
                float w = Math.max(h, getWidth() * f);
                c.drawRoundRect(0, 0, w, h, r, r, fill);
            }
        }
    }

    // ------------------------------------------------------------------ conversion

    private void pickVideo() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*", "image/*"});
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_PICK);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK || res != RESULT_OK || data == null || data.getData() == null) return;
        source = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(source, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
        }
        sourceLabel = displayName(source);
        tvSource.setText(sourceLabel);
        staleResult = true;
        loadMeta(source);
        detectDirection(source);
        meter.setFraction(0f);
        resultCard.setVisibility(View.GONE);
        progressCard.setVisibility(View.GONE);
        ((TextView) convertBtn).setText("Convert");
    }

    /** Reads the color metadata off the main thread; the mode itself is resolved again by the service. */
    private void detectDirection(Uri uri) {
        tvDirection.setVisibility(View.GONE);
        strengthCard.setVisibility(View.GONE);
        String type = getContentResolver().getType(uri);
        if (type != null && type.startsWith("image/")) {
            // photos are only ever pushed up to HDR, so the strength dial always applies
            mode = Transcoder.MODE_SDR_TO_HDR;
            tvDirection.setText("PHOTO \u2192 HDR10");
            tvDirection.setVisibility(View.VISIBLE);
            strengthCard.setVisibility(View.VISIBLE);
            return;
        }
        new Thread(() -> {
            final int m = Transcoder.detectMode(MainActivity.this, uri);
            ui.post(() -> {
                if (source == null || !uri.equals(source)) return;
                mode = m;
                boolean sdr = m == Transcoder.MODE_SDR_TO_HDR;
                tvDirection.setText(sdr ? "SDR \u2192 HDR10" : "HDR \u2192 SDR (BT.709)");
                tvDirection.setVisibility(View.VISIBLE);
                strengthCard.setVisibility(sdr ? View.VISIBLE : View.GONE);
            });
        }, "detect").start();
    }

    private float strength() {
        return (pct - PCT_MIN) / (float) (PCT_MAX - PCT_MIN);
    }

    private String hintFor(int p) {
        return "SDR white stays at 203 nits, highlights reach " + p * 10
                + ". Colour and contrast are untouched; only the top of the range is stretched.";
    }

    /** Resolution and length of the picked file, filled in off the main thread. */
    private void loadMeta(Uri uri) {
        tvSourceMeta.setVisibility(View.GONE);
        new Thread(() -> {
            String text;
            String type = getContentResolver().getType(uri);
            boolean image = type != null && type.startsWith("image/");
            try {
                if (image) {
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                        BitmapFactory.decodeStream(in, null, o);
                    }
                    text = o.outWidth > 0 ? o.outWidth + " \u00d7 " + o.outHeight + " photo" : "photo";
                } else {
                    MediaMetadataRetriever r = new MediaMetadataRetriever();
                    try {
                        r.setDataSource(this, uri);
                        int w = num(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
                        int h = num(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
                        if (num(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)) % 180 == 90) {
                            int t = w;
                            w = h;
                            h = t;
                        }
                        int ms = num(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
                        text = w + " \u00d7 " + h + (ms > 0
                                ? String.format(Locale.US, " \u00b7 %d:%02d", ms / 60000, ms / 1000 % 60) : "");
                    } finally {
                        r.release();
                    }
                }
            } catch (Exception e) {
                return;
            }
            final String t = text;
            ui.post(() -> {
                if (source == null || !uri.equals(source)) return;
                tvSourceMeta.setText(t);
                tvSourceMeta.setVisibility(View.VISIBLE);
            });
        }, "meta").start();
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return 0;
        }
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (Exception ignored) {
        }
        return uri.getLastPathSegment() == null ? "video" : uri.getLastPathSegment();
    }

    private void startConvert() {
        if (source == null) {
            pickVideo();
            return;
        }
        ConvertService.State s = ConvertService.state;
        if (s.running) {
            Toast.makeText(this, "One conversion at a time", Toast.LENGTH_SHORT).show();
            return;
        }

        Intent i = new Intent(this, ConvertService.class);
        i.putExtra(ConvertService.EXTRA_SRC, source);
        i.putExtra(ConvertService.EXTRA_MODE, Transcoder.MODE_AUTO);
        i.putExtra(ConvertService.EXTRA_STRENGTH, strength());
        startForegroundService(i);

        staleResult = false;
        resultCard.setVisibility(View.GONE);
        progressCard.setVisibility(View.VISIBLE);
        tvPct.setText("0%");
        tvStep.setText("Preparing");
        meter.setFraction(0f);
        ((TextView) convertBtn).setText("Converting\u2026");
        poll();
    }

    private void syncFromService() {
        ConvertService.State s = ConvertService.state;
        if (s.running) {
            progressCard.setVisibility(View.VISIBLE);
            resultCard.setVisibility(View.GONE);
            ((TextView) convertBtn).setText("Converting\u2026");
            poll();
        } else if (s.output != null && !staleResult) {
            progressCard.setVisibility(View.VISIBLE);
            tvPct.setText("100%");
            meter.setFraction(1f);
            tvStep.setText("Done");
            showResult(s.output, s.outputName);
        }
    }

    private void poll() {
        if (polling) return;
        polling = true;
        ui.post(new Runnable() {
            public void run() {
                ConvertService.State s = ConvertService.state;
                if (s.running) {
                    boolean indet = s.progress < 0;
                    tvPct.setText(indet ? "\u2026" : Math.round(s.progress * 100) + "%");
                    tvStep.setText(indet ? "Working" : String.format(Locale.US, "%d / %d frames",
                            s.frames, s.total));
                    meter.setFraction(indet ? 0.04f : s.progress);
                    ui.postDelayed(this, 300);
                    return;
                }
                polling = false;
                ((TextView) convertBtn).setText("Convert");
                if (s.output != null) {
                    tvPct.setText("100%");
                    meter.setFraction(1f);
                    tvStep.setText("Done");
                    showResult(s.output, s.outputName);
                } else if (s.error != null) {
                    progressCard.setVisibility(View.GONE);
                    Toast.makeText(MainActivity.this, "Failed: " + s.error, Toast.LENGTH_LONG).show();
                } else {
                    progressCard.setVisibility(View.GONE);
                }
            }
        });
    }

    private void showResult(Uri uri, String name) {
        String type = getContentResolver().getType(uri);
        boolean image = type != null && type.startsWith("image/");
        tvResultLabel.setText(image ? "SAVED TO PICTURES / HDR STUDIO" : "SAVED TO MOVIES / HDR STUDIO");
        String note = ConvertService.state.note;
        String extra = "";
        if (note != null && note.startsWith("8-bit")) {
            extra = "Encoded as 8-bit HLG: this phone's HEVC encoder has no 10-bit profile, "
                    + "so the peak stays between 400 and 1000 nits. HLG keeps its colour on "
                    + "screens that cannot show HDR.";
        } else if (note != null && note.startsWith("png16")) {
            extra = "Written as a 16-bit PQ PNG. Players that ignore the cICP tags show it washed out.";
        } else if (note != null && note.startsWith("heic")) {
            extra = "10-bit HEIC, PQ / BT.2020.";
        }
        tvResult.setText((name == null ? "Saved" : name) + (extra.isEmpty() ? "" : "\n\n" + extra));
        resultCard.setVisibility(View.VISIBLE);
        resultCard.setTag(uri);
    }

    private void openResult(boolean share) {
        Object tag = resultCard.getTag();
        if (!(tag instanceof Uri)) return;
        Uri uri = (Uri) tag;
        String mime = getContentResolver().getType(uri);
        if (mime == null) mime = "video/mp4";
        if (share) {
            try {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType(mime);
                i.putExtra(Intent.EXTRA_STREAM, uri);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(i, "Share"));
            } catch (Exception e) {
                Toast.makeText(this, "No app can share that file", Toast.LENGTH_SHORT).show();
            }
        } else {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, mime);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                startActivity(i);
            } catch (Exception e) {
                Toast.makeText(this, "No app can open that file", Toast.LENGTH_SHORT).show();
            }
        }
    }

    // ------------------------------------------------------------------ widgets

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(20), dp(18), dp(20), dp(18));
        c.setBackground(round(card, 28));
        return c;
    }

    private TextView label(String s) {
        TextView t = text(s, 11, outline, "sans-serif-medium");
        t.setLetterSpacing(0.16f);
        return t;
    }

    private TextView text(String s, float sp, int color, String font) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.create(font, Typeface.NORMAL));
        return t;
    }

    private TextView pill(String s, boolean filled) {
        TextView t = text(s, 14, filled ? onPrimary : onSurface, "sans-serif-medium");
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(18), dp(12), dp(18), dp(12));
        t.setBackground(round(filled ? primary : cardHigh, 22));
        return t;
    }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    private void add(LinearLayout parent, View v, int bottomDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(bottomDp);
        parent.addView(v, lp);
    }

    private void pressSpring(View v) {
        v.setOnTouchListener((view, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    view.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK);
                    view.animate().scaleX(0.96f).scaleY(0.96f).setDuration(120).start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    view.animate().scaleX(1f).scaleY(1f).setDuration(260)
                            .setInterpolator(new OvershootInterpolator(2.2f)).start();
                    break;
            }
            return false;
        });
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    private int statusBarHeight() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id == 0 ? dp(24) : getResources().getDimensionPixelSize(id);
    }
}
