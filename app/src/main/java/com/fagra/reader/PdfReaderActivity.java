package com.fagra.reader;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class PdfReaderActivity extends AppCompatActivity {

    public static final String EXTRA_URI = "extra_uri";
    public static final String EXTRA_TITLE = "extra_title";
    public static final String EXTRA_START_PAGE = "extra_start_page";
    public static final String RESULT_LAST_PAGE = "result_last_page";

    private static final int COLOR_BG = Color.parseColor("#07111f");
    private static final int COLOR_GOLD = Color.parseColor("#ffd97d");
    private static final int COLOR_GOLD_SOFT = Color.parseColor("#fff1bd");
    private static final int COLOR_BLUE_TEXT = Color.parseColor("#7dd3fc");
    private static final int COLOR_BTN_BG = Color.parseColor("#cc0d2038");
    private static final int COLOR_BTN_BORDER = Color.parseColor("#6638bdf8");
    private static final int COLOR_BTN_ACTIVE_BG = Color.parseColor("#33ffd97d");
    private static final int COLOR_BAR_BG = Color.parseColor("#e6071324");

    private final Object pdfLock = new Object();
    private ParcelFileDescriptor pfd;
    private PdfRenderer pdfRenderer;
    private int pageCount = 0;
    private float defaultAspectRatio = 0.72f;
    private int renderWidthPx = 1080;

    private LruCache<Integer, Bitmap> bitmapCache;
    private ExecutorService renderExecutor;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private RecyclerView recyclerView;
    private LinearLayoutManager layoutManager;
    private PdfAdapter adapter;
    private TextView pageIndicator;
    private TextView btnAutoScroll;
    private TextView btnSpeed;

    private int currentPage = 1;
    private String pdfUriStr;

    // Pinch-to-zoom & double-tap zoom state
    private float zoomScale = 1.0f;
    private float transX = 0f;
    private float lastTouchX = 0f;
    private boolean isDraggingPan = false;
    private ScaleGestureDetector scaleDetector;
    private GestureDetector gestureDetector;

    // Auto scroll state (dp/detik)
    private boolean autoScrollActive = false;
    private int speedMode = 1; // 0 = Lambat, 1 = Sedang, 2 = Cepat
    private final int[] speedPxPerTick = new int[]{2, 5, 11};
    private final String[] speedLabels = new String[]{"Lambat", "Sedang", "Cepat"};
    private final String[] speedIcons = new String[]{"\uD83D\uDC0C", "\uD83D\uDEB6", "\u26A1"};

    private final Runnable autoScrollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!autoScrollActive || recyclerView == null) return;
            if (!recyclerView.canScrollVertically(1)) {
                stopAutoScroll();
                return;
            }
            recyclerView.scrollBy(0, speedPxPerTick[speedMode]);
            mainHandler.postDelayed(this, 16);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().setStatusBarColor(COLOR_BG);
        getWindow().setNavigationBarColor(COLOR_BG);

        pdfUriStr = getIntent().getStringExtra(EXTRA_URI);
        int startPage = Math.max(1, getIntent().getIntExtra(EXTRA_START_PAGE, 1));

        DisplayMetrics dm = getResources().getDisplayMetrics();
        renderWidthPx = Math.min(1440, Math.max(720, dm.widthPixels));

        // Alokasikan LRU Cache hingga 25% heap RAM agar puluhan halaman tetap hangat & zero loading
        final int maxMemoryKb = (int) (Runtime.getRuntime().maxMemory() / 1024);
        final int cacheSizeKb = Math.max(16384, maxMemoryKb / 4);
        bitmapCache = new LruCache<Integer, Bitmap>(cacheSizeKb) {
            @Override
            protected int sizeOf(@NonNull Integer key, @NonNull Bitmap bitmap) {
                return bitmap.getByteCount() / 1024;
            }
        };
        renderExecutor = Executors.newSingleThreadExecutor();

        if (!openPdf(pdfUriStr)) {
            Toast.makeText(this, "Gagal membuka PDF secara native.", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        currentPage = Math.min(startPage, Math.max(1, pageCount));

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(COLOR_BG);

        recyclerView = new RecyclerView(this);
        recyclerView.setBackgroundColor(COLOR_BG);
        recyclerView.setClipToPadding(false);
        recyclerView.setPadding(0, 0, 0, dp(88));
        recyclerView.setItemViewCacheSize(8);
        layoutManager = new LinearLayoutManager(this, LinearLayoutManager.VERTICAL, false);
        recyclerView.setLayoutManager(layoutManager);

        adapter = new PdfAdapter();
        recyclerView.setAdapter(adapter);

        recyclerView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                updateCurrentPage();
                prefetchAhead(dy >= 0);
            }
        });

        scaleDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(@NonNull ScaleGestureDetector detector) {
                float next = zoomScale * detector.getScaleFactor();
                zoomScale = Math.max(1.0f, Math.min(3.5f, next));
                applyZoomAndPan();
                return true;
            }
        });

        gestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(@NonNull MotionEvent e) {
                if (zoomScale > 1.05f) {
                    zoomScale = 1.0f;
                    transX = 0f;
                } else {
                    zoomScale = 2.0f;
                }
                applyZoomAndPan();
                return true;
            }
        });

        recyclerView.setOnTouchListener((v, event) -> {
            scaleDetector.onTouchEvent(event);
            gestureDetector.onTouchEvent(event);

            int action = event.getActionMasked();
            if (zoomScale > 1.02f && event.getPointerCount() == 1 && !scaleDetector.isInProgress()) {
                if (action == MotionEvent.ACTION_DOWN) {
                    lastTouchX = event.getRawX();
                    isDraggingPan = true;
                } else if (action == MotionEvent.ACTION_MOVE && isDraggingPan) {
                    float dx = event.getRawX() - lastTouchX;
                    lastTouchX = event.getRawX();
                    transX += dx;
                    applyZoomAndPan();
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    isDraggingPan = false;
                }
            } else {
                isDraggingPan = false;
            }

            // Saat mencubit 2 jari, hentikan sementara scroll agar zoom terasa halus
            return scaleDetector.isInProgress();
        });

        root.addView(recyclerView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        // Floating Cathedral Blue-Gold Bottom Control Bar
        LinearLayout bar = buildControlBar();
        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL
        );
        barLp.bottomMargin = dp(20);
        root.addView(bar, barLp);

        setContentView(root);

        if (currentPage > 1) {
            recyclerView.scrollToPosition(currentPage - 1);
        }
        updateIndicatorText();
        prefetchAhead(true);

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                finishWithResult();
            }
        });
    }

    private LinearLayout buildControlBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(10), dp(7), dp(10), dp(7));
        bar.setBackground(roundedBg(COLOR_BAR_BG, Color.parseColor("#66ffd97d"), dp(16), dp(1)));
        bar.setElevation(dp(8));

        // Play / Pause Auto Scroll
        btnAutoScroll = makeIconBtn("\u25B6");
        btnAutoScroll.setContentDescription("Auto Scroll");
        btnAutoScroll.setOnClickListener(v -> {
            if (autoScrollActive) stopAutoScroll();
            else startAutoScroll();
        });
        bar.addView(btnAutoScroll, btnLp(0));

        // Single Speed button -> PopupMenu with 3 speeds
        btnSpeed = makeIconBtn(speedIcons[speedMode]);
        btnSpeed.setContentDescription("Kecepatan Scroll");
        btnSpeed.setOnClickListener(v -> showSpeedMenu(v));
        bar.addView(btnSpeed, btnLp(dp(8)));

        // Divider
        bar.addView(makeDivider());

        // Page Indicator (tap to jump to page)
        pageIndicator = new TextView(this);
        pageIndicator.setTextColor(COLOR_GOLD_SOFT);
        pageIndicator.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        pageIndicator.setPadding(dp(10), dp(6), dp(10), dp(6));
        pageIndicator.setBackground(roundedBg(Color.parseColor("#e6081526"), Color.parseColor("#80ffd97d"), dp(10), dp(1)));
        pageIndicator.setOnClickListener(v -> showJumpDialog());
        bar.addView(pageIndicator, btnLp(dp(8)));

        // Divider
        bar.addView(makeDivider());

        // Close / Back to Library
        TextView btnClose = makeIconBtn("\u2715");
        btnClose.setContentDescription("Tutup PDF");
        btnClose.setOnClickListener(v -> finishWithResult());
        bar.addView(btnClose, btnLp(dp(8)));

        return bar;
    }

    private TextView makeIconBtn(String symbol) {
        TextView tv = new TextView(this);
        tv.setText(symbol);
        tv.setTextColor(COLOR_BLUE_TEXT);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setGravity(Gravity.CENTER);
        tv.setMinWidth(dp(36));
        tv.setMinHeight(dp(36));
        tv.setPadding(dp(8), dp(4), dp(8), dp(4));
        tv.setBackground(roundedBg(COLOR_BTN_BG, COLOR_BTN_BORDER, dp(10), dp(1)));
        return tv;
    }

    private View makeDivider() {
        View d = new View(this);
        d.setBackgroundColor(Color.parseColor("#33bae6fd"));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(1), dp(22));
        lp.leftMargin = dp(8);
        d.setLayoutParams(lp);
        return d;
    }

    private LinearLayout.LayoutParams btnLp(int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.leftMargin = leftMargin;
        return lp;
    }

    private GradientDrawable roundedBg(int fill, int stroke, int radius, int strokeW) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(radius);
        gd.setStroke(strokeW, stroke);
        return gd;
    }

    private void startAutoScroll() {
        autoScrollActive = true;
        btnAutoScroll.setText("\u23F8");
        btnAutoScroll.setTextColor(COLOR_GOLD_SOFT);
        btnAutoScroll.setBackground(roundedBg(COLOR_BTN_ACTIVE_BG, COLOR_GOLD, dp(10), dp(1)));
        mainHandler.removeCallbacks(autoScrollRunnable);
        mainHandler.post(autoScrollRunnable);
    }

    private void stopAutoScroll() {
        autoScrollActive = false;
        btnAutoScroll.setText("\u25B6");
        btnAutoScroll.setTextColor(COLOR_BLUE_TEXT);
        btnAutoScroll.setBackground(roundedBg(COLOR_BTN_BG, COLOR_BTN_BORDER, dp(10), dp(1)));
        mainHandler.removeCallbacks(autoScrollRunnable);
    }

    private void showSpeedMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        for (int i = 0; i < speedLabels.length; i++) {
            String label = speedIcons[i] + "  " + speedLabels[i] + (i == speedMode ? "  \u2713" : "");
            menu.getMenu().add(0, i, i, label);
        }
        menu.setOnMenuItemClickListener(item -> {
            speedMode = item.getItemId();
            btnSpeed.setText(speedIcons[speedMode]);
            Toast.makeText(this, "Kecepatan: " + speedLabels[speedMode], Toast.LENGTH_SHORT).show();
            return true;
        });
        menu.show();
    }

    private void showJumpDialog() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setText(String.valueOf(currentPage));
        input.setSelection(input.getText().length());
        new AlertDialog.Builder(this)
                .setTitle("Lompat ke Halaman (1–" + pageCount + ")")
                .setView(input)
                .setPositiveButton("Pergi", (d, w) -> {
                    try {
                        int p = Integer.parseInt(input.getText().toString().trim());
                        p = Math.max(1, Math.min(pageCount, p));
                        currentPage = p;
                        recyclerView.scrollToPosition(p - 1);
                        updateIndicatorText();
                        prefetchAhead(true);
                    } catch (Exception ignored) {}
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    private boolean openPdf(String uriStr) {
        if (uriStr == null || uriStr.isEmpty()) return false;
        synchronized (pdfLock) {
            try {
                Uri uri = Uri.parse(uriStr);
                pfd = getContentResolver().openFileDescriptor(uri, "r");
                if (pfd == null) return false;
                pdfRenderer = new PdfRenderer(pfd);
                pageCount = pdfRenderer.getPageCount();
                if (pageCount > 0) {
                    PdfRenderer.Page p0 = pdfRenderer.openPage(0);
                    defaultAspectRatio = (float) Math.max(1, p0.getWidth()) / (float) Math.max(1, p0.getHeight());
                    p0.close();
                }
                return pageCount > 0;
            } catch (Exception e) {
                return false;
            }
        }
    }

    private void updateCurrentPage() {
        int first = layoutManager.findFirstVisibleItemPosition();
        int last = layoutManager.findLastVisibleItemPosition();
        if (first < 0) return;
        int mid = (first + Math.max(first, last)) / 2;
        int pageNum = Math.max(1, Math.min(pageCount, mid + 1));
        if (pageNum != currentPage) {
            currentPage = pageNum;
            updateIndicatorText();
        }
    }

    private void updateIndicatorText() {
        if (pageIndicator != null) {
            pageIndicator.setText(currentPage + "/" + pageCount);
        }
    }

    private void prefetchAhead(boolean forward) {
        int center = currentPage - 1;
        int start = forward ? Math.max(0, center - 2) : Math.max(0, center - 6);
        int end = forward ? Math.min(pageCount - 1, center + 6) : Math.min(pageCount - 1, center + 2);
        for (int i = start; i <= end; i++) {
            final int idx = i;
            if (bitmapCache.get(idx) == null) {
                renderExecutor.execute(() -> renderPageToCache(idx, null));
            }
        }
    }

    private void renderPageToCache(int idx, ImageView target) {
        if (idx < 0 || idx >= pageCount) return;
        Bitmap cached = bitmapCache.get(idx);
        if (cached != null) {
            if (target != null) {
                mainHandler.post(() -> {
                    if (Integer.valueOf(idx).equals(target.getTag())) {
                        target.setImageBitmap(cached);
                    }
                });
            }
            return;
        }

        Bitmap bmp = null;
        synchronized (pdfLock) {
            if (pdfRenderer == null) return;
            PdfRenderer.Page page = null;
            try {
                page = pdfRenderer.openPage(idx);
                int pw = Math.max(1, page.getWidth());
                int ph = Math.max(1, page.getHeight());
                float scale = (float) renderWidthPx / (float) pw;
                int bw = Math.max(1, Math.round(pw * scale));
                int bh = Math.max(1, Math.round(ph * scale));
                if (bh > 4096) {
                    float clamp = 4096f / (float) bh;
                    bh = 4096;
                    bw = Math.max(1, Math.round(bw * clamp));
                }
                bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(bmp);
                c.drawColor(Color.WHITE);
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            } catch (Throwable ignored) {
                if (bmp != null && !bmp.isRecycled()) bmp.recycle();
                bmp = null;
            } finally {
                if (page != null) {
                    try { page.close(); } catch (Exception ignored) {}
                }
            }
        }

        if (bmp != null) {
            bitmapCache.put(idx, bmp);
            final Bitmap finalBmp = bmp;
            if (target != null) {
                mainHandler.post(() -> {
                    if (Integer.valueOf(idx).equals(target.getTag())) {
                        target.setImageBitmap(finalBmp);
                    }
                });
            }
        }
    }

    private void applyZoomAndPan() {
        if (recyclerView == null) return;
        float w = recyclerView.getWidth();
        float maxPanX = Math.max(0f, (w * (zoomScale - 1.0f)) / 2.0f);
        if (zoomScale <= 1.01f) {
            zoomScale = 1.0f;
            transX = 0f;
        } else {
            transX = Math.max(-maxPanX, Math.min(maxPanX, transX));
        }
        recyclerView.setScaleX(zoomScale);
        recyclerView.setScaleY(zoomScale);
        recyclerView.setTranslationX(transX);
    }

    private void finishWithResult() {
        stopAutoScroll();
        Intent res = new Intent();
        res.putExtra(EXTRA_URI, pdfUriStr);
        res.putExtra(RESULT_LAST_PAGE, currentPage);
        setResult(RESULT_OK, res);
        finish();
    }

    private int dp(int val) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, val, getResources().getDisplayMetrics()
        ));
    }

    @Override
    protected void onPause() {
        stopAutoScroll();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        stopAutoScroll();
        if (renderExecutor != null) renderExecutor.shutdownNow();
        synchronized (pdfLock) {
            try { if (pdfRenderer != null) pdfRenderer.close(); } catch (Exception ignored) {}
            try { if (pfd != null) pfd.close(); } catch (Exception ignored) {}
            pdfRenderer = null;
            pfd = null;
        }
        if (bitmapCache != null) bitmapCache.evictAll();
        super.onDestroy();
    }

    private class PdfAdapter extends RecyclerView.Adapter<PdfAdapter.PageVH> {
        @NonNull
        @Override
        public PageVH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            ImageView iv = new ImageView(parent.getContext());
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setAdjustViewBounds(true);
            iv.setBackgroundColor(Color.parseColor("#0b1a2e"));
            int estHeight = Math.round(renderWidthPx / Math.max(0.25f, defaultAspectRatio));
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, estHeight
            );
            lp.bottomMargin = dp(2);
            iv.setLayoutParams(lp);
            return new PageVH(iv);
        }

        @Override
        public void onBindViewHolder(@NonNull PageVH holder, int position) {
            holder.imageView.setTag(position);
            Bitmap cached = bitmapCache.get(position);
            if (cached != null) {
                holder.imageView.setImageBitmap(cached);
                ViewGroup.LayoutParams lp = holder.imageView.getLayoutParams();
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                holder.imageView.setLayoutParams(lp);
            } else {
                holder.imageView.setImageDrawable(null);
                int estHeight = Math.round(renderWidthPx / Math.max(0.25f, defaultAspectRatio));
                ViewGroup.LayoutParams lp = holder.imageView.getLayoutParams();
                lp.height = estHeight;
                holder.imageView.setLayoutParams(lp);
                renderExecutor.execute(() -> renderPageToCache(position, holder.imageView));
            }
        }

        @Override
        public int getItemCount() {
            return pageCount;
        }

        class PageVH extends RecyclerView.ViewHolder {
            final ImageView imageView;
            PageVH(@NonNull ImageView iv) {
                super(iv);
                this.imageView = iv;
            }
        }
    }
}
