package com.jpitsg.sysman;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Full-screen viewer for the pictures kept by Notification History and the Notification
 * Backup history. Pinch, double tap or a mouse wheel zooms; a zoomed picture pans and
 * flings. Swiping sideways moves through every picture of the history it was opened
 * from; dragging up or down closes it. A tap hides the bars for a clear view. The bars
 * carry the notification's title, app and time, and Rotate, Save (to any folder, through
 * the system file picker) and Share.
 */
public final class ImageViewerActivity extends Activity {
    private static final String EXTRA_PATHS = "com.jpitsg.sysman.extra.VIEWER_PATHS";
    private static final String EXTRA_TITLES = "com.jpitsg.sysman.extra.VIEWER_TITLES";
    private static final String EXTRA_SUBTITLES = "com.jpitsg.sysman.extra.VIEWER_SUBTITLES";
    private static final String EXTRA_SAVE_NAMES = "com.jpitsg.sysman.extra.VIEWER_SAVE_NAMES";
    private static final String EXTRA_SOURCES = "com.jpitsg.sysman.extra.VIEWER_SOURCES";
    private static final String EXTRA_START = "com.jpitsg.sysman.extra.VIEWER_START";
    private static final String STATE_INDEX = "index";
    private static final String STATE_ROTATIONS = "rotations";
    private static final String STATE_PENDING_SAVE = "pending_save";
    private static final String STATE_CHROME = "chrome";
    private static final int REQUEST_SAVE = 1;
    /** Pictures handed to the viewer at once; more would strain the intent. */
    private static final int MAX_ITEMS = 300;
    /** Longest edge a picture is decoded at: sharp when zoomed, affordable three at a time. */
    private static final int MAX_DECODE_EDGE = 2560;
    private static final int COLOR_SCRIM = 0xB3000000;
    private static final int COLOR_TEXT = 0xFFFFFFFF;
    private static final int COLOR_TEXT_DIM = 0xB3FFFFFF;

    /** One picture to show, with what the bars say about it. */
    static final class Item {
        final File file;
        final String title;
        final String subtitle;
        final String saveName;
        final String source;

        Item(File file, String title, String subtitle, String saveName, String source) {
            this.file = file;
            this.title = title == null ? "" : title;
            this.subtitle = subtitle == null ? "" : subtitle;
            this.saveName = saveName == null ? "" : saveName;
            this.source = source == null ? "" : source;
        }
    }

    /** Opens the viewer on {@code items.get(start)}; the others are a swipe away. */
    static void open(Activity from, List<Item> items, int start) {
        if (items == null || items.isEmpty()) {
            return;
        }
        int first = Math.max(0, Math.min(start - MAX_ITEMS / 2, items.size() - MAX_ITEMS));
        int last = Math.min(items.size(), first + MAX_ITEMS);
        int count = last - first;
        String[] paths = new String[count];
        String[] titles = new String[count];
        String[] subtitles = new String[count];
        String[] saveNames = new String[count];
        String[] sources = new String[count];
        for (int i = 0; i < count; i++) {
            Item item = items.get(first + i);
            paths[i] = item.file.getAbsolutePath();
            titles[i] = item.title;
            subtitles[i] = item.subtitle;
            saveNames[i] = item.saveName;
            sources[i] = item.source;
        }
        Intent intent = new Intent(from, ImageViewerActivity.class)
                .putExtra(EXTRA_PATHS, paths)
                .putExtra(EXTRA_TITLES, titles)
                .putExtra(EXTRA_SUBTITLES, subtitles)
                .putExtra(EXTRA_SAVE_NAMES, saveNames)
                .putExtra(EXTRA_SOURCES, sources)
                .putExtra(EXTRA_START, Math.max(0, Math.min(count - 1, start - first)));
        from.startActivity(intent);
        from.overridePendingTransition(android.R.anim.fade_in, 0);
    }

    // ------------------------------------------------------------
    //  State
    // ------------------------------------------------------------

    private String[] paths;
    private String[] titles;
    private String[] subtitles;
    private String[] saveNames;
    private String[] sources;
    private int count;
    private int index;
    private int[] userRotations;
    private int pendingSaveIndex = -1;
    private boolean chromeVisible = true;
    private boolean closingBySwipe;

    private final Page[] pages = new Page[3];
    private final LruCache<Integer, Decoded> decoded = new LruCache<>(5);
    private final Set<Integer> loading = new HashSet<>();
    private final ExecutorService decoder = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "ImageViewerDecode");
            thread.setDaemon(true);
            return thread;
        }
    });

    private View backdrop;
    private Pager pager;
    private LinearLayout topBar;
    private LinearLayout bottomBar;
    private TextView titleView;
    private TextView subtitleView;
    private TextView counterView;
    private TextView zoomLabel;
    private View rotateButton;
    private View saveButton;
    private View shareButton;
    private final Runnable hideZoomLabel = new Runnable() {
        @Override
        public void run() {
            zoomLabel.animate().alpha(0f).setDuration(250).start();
        }
    };

    private static final class Decoded {
        final Bitmap bitmap;
        final int exifRotation;

        Decoded(Bitmap bitmap, int exifRotation) {
            this.bitmap = bitmap;
            this.exifRotation = exifRotation;
        }
    }

    /** One of the three picture slots: the one shown and its neighbours either side. */
    private final class Page {
        final FrameLayout root;
        final ZoomImageView image;
        final ProgressBar spinner;
        final TextView error;
        int index = -1;
        float lastScale = 1f;

        Page() {
            root = new FrameLayout(ImageViewerActivity.this);
            image = new ZoomImageView(ImageViewerActivity.this);
            root.addView(image, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            spinner = new ProgressBar(ImageViewerActivity.this);
            spinner.setIndeterminateTintList(ColorStateList.valueOf(COLOR_TEXT_DIM));
            root.addView(spinner, new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER));
            error = text("This picture is no longer on the phone", 14, COLOR_TEXT_DIM, false);
            error.setGravity(Gravity.CENTER);
            error.setPadding(dp(32), 0, dp(32), 0);
            error.setVisibility(View.GONE);
            root.addView(error, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
            image.setListener(new ZoomImageView.Listener() {
                @Override
                public void onSingleTap() {
                    setChromeVisible(!chromeVisible, true);
                }

                @Override
                public void onZoomChanged(float scale) {
                    if (Math.abs(scale - lastScale) > 0.01f && Page.this == pages[1]) {
                        showZoomLabel(scale);
                    }
                    lastScale = scale;
                }
            });
        }
    }

    // ------------------------------------------------------------
    //  Lifecycle
    // ------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        paths = intent.getStringArrayExtra(EXTRA_PATHS);
        if (paths == null || paths.length == 0) {
            finish();
            return;
        }
        count = paths.length;
        titles = sized(intent.getStringArrayExtra(EXTRA_TITLES));
        subtitles = sized(intent.getStringArrayExtra(EXTRA_SUBTITLES));
        saveNames = sized(intent.getStringArrayExtra(EXTRA_SAVE_NAMES));
        sources = sized(intent.getStringArrayExtra(EXTRA_SOURCES));
        index = intent.getIntExtra(EXTRA_START, 0);
        userRotations = new int[count];
        if (savedInstanceState != null) {
            index = savedInstanceState.getInt(STATE_INDEX, index);
            int[] saved = savedInstanceState.getIntArray(STATE_ROTATIONS);
            if (saved != null && saved.length == count) {
                userRotations = saved;
            }
            pendingSaveIndex = savedInstanceState.getInt(STATE_PENDING_SAVE, -1);
            chromeVisible = savedInstanceState.getBoolean(STATE_CHROME, true);
        }
        index = Math.max(0, Math.min(count - 1, index));

        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(attrs);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
        }

        setContentView(buildViews());
        for (int i = 0; i < pages.length; i++) {
            bind(pages[i], index - 1 + i);
        }
        updateBars();
        setChromeVisible(chromeVisible, false);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(STATE_INDEX, index);
        outState.putIntArray(STATE_ROTATIONS, userRotations);
        outState.putInt(STATE_PENDING_SAVE, pendingSaveIndex);
        outState.putBoolean(STATE_CHROME, chromeVisible);
    }

    @Override
    protected void onDestroy() {
        decoder.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void finish() {
        super.finish();
        // A swipe away has already faded the picture out.
        overridePendingTransition(0, closingBySwipe ? 0 : android.R.anim.fade_out);
    }

    private String[] sized(String[] values) {
        String[] result = new String[count];
        for (int i = 0; i < count; i++) {
            result[i] = values != null && i < values.length && values[i] != null ? values[i] : "";
        }
        return result;
    }

    // ------------------------------------------------------------
    //  Views
    // ------------------------------------------------------------

    private View buildViews() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);

        backdrop = new View(this);
        backdrop.setBackgroundColor(0xFF000000);
        root.addView(backdrop, matchParent());

        pager = new Pager(this);
        for (int i = 0; i < pages.length; i++) {
            pages[i] = new Page();
            pager.addView(pages[i].root, matchParent());
        }
        root.addView(pager, matchParent());

        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{COLOR_SCRIM, 0x00000000}));
        topBar.addView(iconButton(R.drawable.ic_close, "Close", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                finish();
            }
        }), new LinearLayout.LayoutParams(dp(48), dp(48)));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(8), 0, dp(8), 0);
        titleView = text("", 16, COLOR_TEXT, true);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(titleView);
        subtitleView = text("", 12.5f, COLOR_TEXT_DIM, false);
        subtitleView.setSingleLine(true);
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams subtitleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subtitleLp.topMargin = dp(3);
        texts.addView(subtitleView, subtitleLp);
        topBar.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        counterView = text("", 13.5f, COLOR_TEXT_DIM, false);
        counterView.setPadding(dp(8), 0, dp(4), 0);
        topBar.addView(counterView);
        root.addView(topBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER);
        bottomBar.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{COLOR_SCRIM, 0x00000000}));
        rotateButton = actionButton(R.drawable.ic_rotate_right, "Rotate", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                rotateCurrent();
            }
        });
        saveButton = actionButton(R.drawable.ic_download, "Save", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                saveCurrent();
            }
        });
        shareButton = actionButton(R.drawable.ic_send, "Share", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                shareCurrent();
            }
        });
        for (View button : new View[]{rotateButton, saveButton, shareButton}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(96), dp(64));
            lp.leftMargin = dp(6);
            lp.rightMargin = dp(6);
            bottomBar.addView(button, lp);
        }
        root.addView(bottomBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        zoomLabel = text("", 13, COLOR_TEXT, true);
        zoomLabel.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(0x99000000);
        pill.setCornerRadius(dp(16));
        zoomLabel.setBackground(pill);
        zoomLabel.setAlpha(0f);
        root.addView(zoomLabel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL));

        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View view, WindowInsets insets) {
                applyInsets(insets);
                return insets;
            }
        });
        return root;
    }

    /** The bars keep clear of the status bar, navigation bar and cut-outs, shown or hidden. */
    @SuppressWarnings("deprecation")
    private void applyInsets(WindowInsets insets) {
        int left;
        int top;
        int right;
        int bottom;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.graphics.Insets safe = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            left = safe.left;
            top = safe.top;
            right = safe.right;
            bottom = safe.bottom;
        } else {
            left = insets.getStableInsetLeft();
            top = insets.getStableInsetTop();
            right = insets.getStableInsetRight();
            bottom = insets.getStableInsetBottom();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                DisplayCutout cutout = insets.getDisplayCutout();
                if (cutout != null) {
                    left = Math.max(left, cutout.getSafeInsetLeft());
                    top = Math.max(top, cutout.getSafeInsetTop());
                    right = Math.max(right, cutout.getSafeInsetRight());
                    bottom = Math.max(bottom, cutout.getSafeInsetBottom());
                }
            }
        }
        topBar.setPadding(left + dp(4), top + dp(6), right + dp(12), dp(28));
        bottomBar.setPadding(left + dp(8), dp(28), right + dp(8), bottom + dp(10));
        FrameLayout.LayoutParams zoomLp = (FrameLayout.LayoutParams) zoomLabel.getLayoutParams();
        zoomLp.topMargin = top + dp(76);
        zoomLabel.setLayoutParams(zoomLp);
    }

    private View iconButton(int iconRes, String description, View.OnClickListener listener) {
        FrameLayout button = new FrameLayout(this);
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(0xFFFFFFFF);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), null, mask));
        ImageView icon = Ui.icon(this, iconRes, 24, COLOR_TEXT);
        button.addView(icon, new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
        button.setContentDescription(description);
        button.setClickable(true);
        button.setFocusable(true);
        button.setOnClickListener(listener);
        return button;
    }

    private View actionButton(int iconRes, String label, View.OnClickListener listener) {
        LinearLayout button = new LinearLayout(this);
        button.setOrientation(LinearLayout.VERTICAL);
        button.setGravity(Gravity.CENTER);
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(dp(16));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), null, mask));
        button.addView(Ui.icon(this, iconRes, 24, COLOR_TEXT), new LinearLayout.LayoutParams(dp(24), dp(24)));
        TextView text = text(label, 12.5f, COLOR_TEXT, false);
        text.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        textLp.topMargin = dp(4);
        button.addView(text, textLp);
        button.setContentDescription(label);
        button.setClickable(true);
        button.setFocusable(true);
        button.setOnClickListener(listener);
        return button;
    }

    private TextView text(String value, float sp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sp);
        view.setTextColor(color);
        view.setTypeface(bold ? Typeface.create("sans-serif-medium", Typeface.NORMAL) : Typeface.DEFAULT);
        view.setIncludeFontPadding(false);
        view.setShadowLayer(dp(2), 0, 0, 0x80000000);
        return view;
    }

    private FrameLayout.LayoutParams matchParent() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private int dp(int value) {
        return Ui.dp(this, value);
    }

    // ------------------------------------------------------------
    //  Bars
    // ------------------------------------------------------------

    private void updateBars() {
        titleView.setText(titles[index].isEmpty() ? "Notification picture" : titles[index]);
        subtitleView.setText(subtitles[index]);
        subtitleView.setVisibility(subtitles[index].isEmpty() ? View.GONE : View.VISIBLE);
        counterView.setText(String.format(Locale.US, "%d / %d", index + 1, count));
        counterView.setVisibility(count > 1 ? View.VISIBLE : View.GONE);
        boolean onPhone = new File(paths[index]).isFile();
        setUsable(saveButton, onPhone);
        setUsable(shareButton, onPhone);
        setUsable(rotateButton, pages[1] != null && pages[1].image.hasImage());
        pages[1].image.setContentDescription(titleView.getText());
    }

    private void setUsable(View button, boolean usable) {
        button.setEnabled(usable);
        button.setAlpha(usable ? 1f : 0.35f);
    }

    /** Shows or hides the bars and the system bars together; hidden, the picture has the screen. */
    private void setChromeVisible(boolean visible, boolean animate) {
        chromeVisible = visible;
        for (final View bar : new View[]{topBar, bottomBar}) {
            bar.animate().cancel();
            if (visible) {
                bar.setVisibility(View.VISIBLE);
            }
            if (!animate) {
                bar.setAlpha(visible ? 1f : 0f);
                bar.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
                continue;
            }
            bar.animate().alpha(visible ? 1f : 0f).setDuration(180).withEndAction(new Runnable() {
                @Override
                public void run() {
                    if (!chromeVisible) {
                        bar.setVisibility(View.INVISIBLE);
                    }
                }
            }).start();
        }
        applySystemBars(visible);
    }

    @SuppressWarnings("deprecation")
    private void applySystemBars(boolean visible) {
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller == null) {
                return;
            }
            controller.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            if (visible) {
                controller.show(WindowInsets.Type.systemBars());
            } else {
                controller.hide(WindowInsets.Type.systemBars());
            }
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (!visible) {
                flags |= View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            }
            window.getDecorView().setSystemUiVisibility(flags);
        }
    }

    private void showZoomLabel(float scale) {
        String value = String.format(Locale.US, "%.1f", scale);
        if (value.endsWith(".0")) {
            value = value.substring(0, value.length() - 2);
        }
        zoomLabel.setText(value + "×");
        zoomLabel.animate().cancel();
        zoomLabel.setAlpha(1f);
        zoomLabel.removeCallbacks(hideZoomLabel);
        zoomLabel.postDelayed(hideZoomLabel, 900);
    }

    // ------------------------------------------------------------
    //  Pictures
    // ------------------------------------------------------------

    private void bind(Page page, int position) {
        page.index = position;
        page.lastScale = 1f;
        page.root.setTranslationY(0f);
        page.root.setScaleX(1f);
        page.root.setScaleY(1f);
        page.root.setAlpha(1f);
        if (position < 0 || position >= count) {
            page.image.setImage(null, 0);
            page.root.setVisibility(View.INVISIBLE);
            return;
        }
        page.root.setVisibility(View.VISIBLE);
        Decoded picture = decoded.get(position);
        if (picture != null) {
            show(page, picture);
            return;
        }
        page.image.setImage(null, 0);
        page.spinner.setVisibility(View.VISIBLE);
        page.error.setVisibility(View.GONE);
        load(position);
    }

    private void show(Page page, Decoded picture) {
        page.spinner.setVisibility(View.GONE);
        page.error.setVisibility(picture.bitmap == null ? View.VISIBLE : View.GONE);
        page.image.setImage(picture.bitmap, picture.exifRotation + userRotations[page.index]);
        page.lastScale = 1f;
    }

    private void load(final int position) {
        if (!loading.add(position)) {
            return;
        }
        final String path = paths[position];
        final File filesDir = getFilesDir();
        decoder.execute(new Runnable() {
            @Override
            public void run() {
                final Decoded picture = decode(filesDir, path);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        loading.remove(position);
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        decoded.put(position, picture);
                        for (Page page : pages) {
                            if (page.index == position) {
                                show(page, picture);
                            }
                        }
                        if (position == index) {
                            updateBars();
                        }
                    }
                });
            }
        });
    }

    /** Decodes no larger than {@link #MAX_DECODE_EDGE}, upright per the file's EXIF orientation. */
    private static Decoded decode(File filesDir, String path) {
        File file = new File(path);
        try {
            // Only the app's own pictures; the paths come from the app, but cheaply checked.
            String root = filesDir.getCanonicalPath() + File.separator;
            if (!file.getCanonicalPath().startsWith(root) || !file.isFile()) {
                return new Decoded(null, 0);
            }
        } catch (Exception e) {
            return new Decoded(null, 0);
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return new Decoded(null, 0);
        }
        int longest = Math.max(bounds.outWidth, bounds.outHeight);
        int sample = 1;
        while (longest / sample > MAX_DECODE_EDGE) {
            sample *= 2;
        }
        Bitmap bitmap = null;
        for (int attempt = 0; attempt < 3 && bitmap == null; attempt++) {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            try {
                bitmap = BitmapFactory.decodeFile(path, options);
            } catch (OutOfMemoryError e) {
                bitmap = null;
            }
            if (bitmap == null) {
                sample *= 2;
            }
        }
        return new Decoded(bitmap, exifRotation(path));
    }

    private static int exifRotation(String path) {
        try {
            int orientation = new ExifInterface(path).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            switch (orientation) {
                case ExifInterface.ORIENTATION_ROTATE_90:
                case ExifInterface.ORIENTATION_TRANSPOSE:
                    return 90;
                case ExifInterface.ORIENTATION_ROTATE_180:
                    return 180;
                case ExifInterface.ORIENTATION_ROTATE_270:
                case ExifInterface.ORIENTATION_TRANSVERSE:
                    return 270;
                default:
                    return 0;
            }
        } catch (Exception e) {
            return 0;
        }
    }

    // ------------------------------------------------------------
    //  Actions
    // ------------------------------------------------------------

    private void rotateCurrent() {
        Page page = pages[1];
        if (!page.image.hasImage()) {
            return;
        }
        userRotations[index] = (userRotations[index] + 90) % 360;
        Decoded picture = decoded.get(index);
        int exif = picture == null ? 0 : picture.exifRotation;
        page.image.setImageRotation(exif + userRotations[index]);
        page.lastScale = 1f;
    }

    private void saveCurrent() {
        File file = new File(paths[index]);
        if (!file.isFile()) {
            Toast.makeText(this, "This picture is no longer on the phone", Toast.LENGTH_LONG).show();
            return;
        }
        pendingSaveIndex = index;
        try {
            startActivityForResult(NotificationImages.saveRequest(file, saveNames[index]), REQUEST_SAVE);
        } catch (RuntimeException e) {
            pendingSaveIndex = -1;
            LogStore.append(this, "history", "Image viewer save picker failed: " + e.getMessage());
            Toast.makeText(this, "Could not open the file picker", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_SAVE) {
            return;
        }
        final int position = pendingSaveIndex;
        pendingSaveIndex = -1;
        if (resultCode != RESULT_OK || data == null || data.getData() == null
                || position < 0 || position >= count) {
            return;
        }
        final Uri target = data.getData();
        final File file = new File(paths[position]);
        final Context app = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                String message;
                try {
                    NotificationImages.copy(app, file, target);
                    LogStore.append(app, "history", "Notification image saved from viewer source=" + sources[position]);
                    message = "Picture saved";
                } catch (Exception e) {
                    LogStore.append(app, "history", "Notification image save from viewer failed: " + e.getMessage());
                    message = "Could not save the picture";
                }
                final String toast = message;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        Toast.makeText(app, toast, Toast.LENGTH_SHORT).show();
                    }
                });
            }
        }, "ImageViewerSave").start();
    }

    private void shareCurrent() {
        File file = new File(paths[index]);
        if (!file.isFile()) {
            Toast.makeText(this, "This picture is no longer on the phone", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            startActivity(NotificationImages.shareChooser(this, file));
            LogStore.append(this, "history", "Notification image shared from viewer source=" + sources[index]);
        } catch (RuntimeException e) {
            LogStore.append(this, "history", "Notification image share from viewer failed: " + e.getMessage());
            Toast.makeText(this, "Could not share the picture", Toast.LENGTH_LONG).show();
        }
    }

    /** Moves one picture along (keyboard, accessibility). */
    private void step(int direction) {
        int target = index + direction;
        if (target >= 0 && target < count && !pager.settling()) {
            pager.settleTo(direction);
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            ZoomImageView image = pages[1].image;
            switch (event.getKeyCode()) {
                case KeyEvent.KEYCODE_DPAD_LEFT:
                case KeyEvent.KEYCODE_PAGE_UP:
                    step(-1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                case KeyEvent.KEYCODE_PAGE_DOWN:
                    step(1);
                    return true;
                case KeyEvent.KEYCODE_PLUS:
                case KeyEvent.KEYCODE_EQUALS:
                case KeyEvent.KEYCODE_NUMPAD_ADD:
                    image.zoomStep(1.5f);
                    return true;
                case KeyEvent.KEYCODE_MINUS:
                case KeyEvent.KEYCODE_NUMPAD_SUBTRACT:
                    image.zoomStep(1f / 1.5f);
                    return true;
                case KeyEvent.KEYCODE_0:
                case KeyEvent.KEYCODE_NUMPAD_0:
                    image.resetToFit();
                    return true;
                case KeyEvent.KEYCODE_ESCAPE:
                    finish();
                    return true;
                default:
                    break;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    // ------------------------------------------------------------
    //  Paging and swipe-to-close
    // ------------------------------------------------------------

    /**
     * Holds the three pages side by side. While the picture shown is not zoomed, a sideways
     * drag moves to the next or previous picture and a vertical drag closes the viewer;
     * everything else (taps, pinches, panning a zoomed picture) goes to the picture itself.
     */
    private final class Pager extends FrameLayout {
        private static final int MODE_NONE = 0;
        private static final int MODE_PAGE = 1;
        private static final int MODE_CLOSE = 2;
        private final int touchSlop;
        private final int flingVelocity;
        private final int gap;
        private int mode = MODE_NONE;
        private boolean multiTouch;
        private float downX;
        private float downY;
        private float startX;
        private float startY;
        private float offset;
        private VelocityTracker velocity;
        private ValueAnimator settle;

        Pager(Context context) {
            super(context);
            touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
            flingVelocity = dp(700);
            gap = dp(24);
            setAccessibilityDelegate(new AccessibilityDelegate() {
                @Override
                public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    if (index > 0) {
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
                    }
                    if (index < count - 1) {
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
                    }
                }

                @Override
                public boolean performAccessibilityAction(View host, int action, Bundle args) {
                    if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
                        step(1);
                        return true;
                    }
                    if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
                        step(-1);
                        return true;
                    }
                    return super.performAccessibilityAction(host, action, args);
                }
            });
        }

        boolean settling() {
            return settle != null && settle.isRunning();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (settle != null) {
                settle.cancel();
            }
            place(0f);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent event) {
            if (settling()) {
                return true;
            }
            track(event);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = event.getX();
                    downY = event.getY();
                    mode = MODE_NONE;
                    multiTouch = false;
                    return false;
                case MotionEvent.ACTION_POINTER_DOWN:
                    multiTouch = true;
                    return false;
                case MotionEvent.ACTION_MOVE:
                    if (multiTouch || pages[1].image.isZoomed()) {
                        return false;
                    }
                    float dx = event.getX() - downX;
                    float dy = event.getY() - downY;
                    if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy) * 1.2f) {
                        mode = MODE_PAGE;
                        startX = event.getX();
                        return true;
                    }
                    if (Math.abs(dy) > touchSlop && Math.abs(dy) > Math.abs(dx) * 1.2f) {
                        mode = MODE_CLOSE;
                        startY = event.getY();
                        beginClose();
                        return true;
                    }
                    return false;
                default:
                    return false;
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (settling()) {
                return true;
            }
            track(event);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:
                    if (mode == MODE_PAGE) {
                        place(resisted(event.getX() - startX));
                    } else if (mode == MODE_CLOSE) {
                        dragClose(event.getY() - startY);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    boolean cancelled = event.getActionMasked() == MotionEvent.ACTION_CANCEL;
                    velocity.computeCurrentVelocity(1000);
                    float vx = cancelled ? 0f : velocity.getXVelocity();
                    float vy = cancelled ? 0f : velocity.getYVelocity();
                    if (mode == MODE_PAGE) {
                        releasePage(vx);
                    } else if (mode == MODE_CLOSE) {
                        releaseClose(cancelled ? 0f : event.getY() - startY, vy);
                    }
                    mode = MODE_NONE;
                    return true;
                default:
                    return true;
            }
        }

        private void track(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN || velocity == null) {
                if (velocity == null) {
                    velocity = VelocityTracker.obtain();
                } else {
                    velocity.clear();
                }
            }
            velocity.addMovement(event);
        }

        /** Past the first or last picture the drag gives way only grudgingly. */
        private float resisted(float raw) {
            boolean edge = (raw > 0f && index == 0) || (raw < 0f && index == count - 1);
            return edge ? raw * 0.3f : raw;
        }

        private void place(float newOffset) {
            offset = newOffset;
            float stride = getWidth() + gap;
            pages[0].root.setTranslationX(offset - stride);
            pages[1].root.setTranslationX(offset);
            pages[2].root.setTranslationX(offset + stride);
        }

        private void releasePage(float vx) {
            float threshold = getWidth() * 0.22f;
            int direction = 0;
            if (offset < 0f && (offset < -threshold || vx < -flingVelocity) && index < count - 1) {
                direction = 1;
            } else if (offset > 0f && (offset > threshold || vx > flingVelocity) && index > 0) {
                direction = -1;
            }
            settleTo(direction);
        }

        /** Slides to the next picture (1), the previous one (-1) or back into place (0). */
        void settleTo(final int direction) {
            float stride = getWidth() + gap;
            float target = -direction * stride;
            float distance = Math.abs(target - offset);
            settle = ValueAnimator.ofFloat(offset, target);
            settle.setDuration(Math.round(140 + 160 * Math.min(1f, distance / Math.max(1f, stride))));
            settle.setInterpolator(new DecelerateInterpolator(1.5f));
            settle.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator animation) {
                    place((Float) animation.getAnimatedValue());
                }
            });
            settle.addListener(new AnimatorListenerAdapter() {
                private boolean cancelled;

                @Override
                public void onAnimationCancel(Animator animation) {
                    cancelled = true;
                }

                @Override
                public void onAnimationEnd(Animator animation) {
                    if (!cancelled && direction != 0) {
                        shift(direction);
                    }
                    place(0f);
                }
            });
            settle.start();
        }

        private void shift(int direction) {
            index += direction;
            if (direction > 0) {
                Page old = pages[0];
                pages[0] = pages[1];
                pages[1] = pages[2];
                pages[2] = old;
                pages[0].image.resetToFit();
                bind(pages[2], index + 1);
            } else {
                Page old = pages[2];
                pages[2] = pages[1];
                pages[1] = pages[0];
                pages[0] = old;
                pages[2].image.resetToFit();
                bind(pages[0], index - 1);
            }
            pages[1].lastScale = pages[1].image.scale();
            updateBars();
        }

        // ---- swipe up or down to close ----------------------------------

        private boolean barsBeforeClose;

        private void beginClose() {
            barsBeforeClose = chromeVisible;
            topBar.animate().alpha(0f).setDuration(120).start();
            bottomBar.animate().alpha(0f).setDuration(120).start();
        }

        private float closeProgress(float dy) {
            return Math.min(1f, Math.abs(dy) / Math.max(1f, getHeight() * 0.5f));
        }

        private void dragClose(float dy) {
            View page = pages[1].root;
            float progress = closeProgress(dy);
            page.setTranslationY(dy);
            page.setScaleX(1f - 0.12f * progress);
            page.setScaleY(1f - 0.12f * progress);
            backdrop.setAlpha(1f - 0.85f * progress);
        }

        private void releaseClose(float dy, float vy) {
            final View page = pages[1].root;
            boolean flung = Math.abs(vy) > flingVelocity && Math.signum(vy) == Math.signum(dy);
            if (dy != 0f && (Math.abs(dy) > getHeight() * 0.14f || flung)) {
                closingBySwipe = true;
                page.animate().translationY(Math.signum(dy) * getHeight()).alpha(0f)
                        .setDuration(180).withEndAction(new Runnable() {
                            @Override
                            public void run() {
                                finish();
                            }
                        }).start();
                backdrop.animate().alpha(0f).setDuration(180).start();
                return;
            }
            page.animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(180).start();
            backdrop.animate().alpha(1f).setDuration(180).start();
            if (barsBeforeClose) {
                topBar.animate().alpha(1f).setDuration(180).start();
                bottomBar.animate().alpha(1f).setDuration(180).start();
            }
        }
    }
}
