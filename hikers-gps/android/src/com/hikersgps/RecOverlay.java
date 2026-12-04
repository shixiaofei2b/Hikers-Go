package com.hikersgps;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.Intent;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * 桌面记录浮窗（SYSTEM_ALERT_WINDOW）—— 白色新拟态样式 + 浮空投影。
 *
 * 结构：一个白色新拟态主卡片（轨迹记录 · 用时 / 里程），点一下向下展开两个按钮
 * （下方空间不足时向上展开）：「路况记录」快捷入口 + 「Hikers Go」回到应用。
 * 两个按钮同样是白色新拟态、四角圆角、右边缘不贴屏。
 *
 * 相对原版只多了一件事：卡片和按钮背后加了三层柔和投影（浮空感），
 * 按下时投影收紧、松手浮起。配色、圆角、字号、间距、信息层级全部与原版一致。
 */
/** 「待打开路况记录」标记：浮窗点击时写入，Activity/WebView 就绪后消费 */
class QuickNoteArm {
    static final String PREF = "hikers_quicknote";
    static final String KEY = "pending_at";
    /** 待办有效期：太久以前的点击不该在下次打开 App 时突然弹窗 */
    static final long TTL = 30_000L;

    static void arm(Context c) {
        try {
            c.getSharedPreferences(PREF, 0).edit()
                    .putLong(KEY, System.currentTimeMillis()).apply();
        } catch (Throwable ignored) {}
    }

    /**
     * 只读不消费：投递可能因为 WebView 还没就绪而扑空，标记必须留着才能重试。
     * 真正清理由 JS 弹窗成功后回调 clear()，或超过 TTL 自动失效。
     */
    static boolean pending(Context c) {
        try {
            long at = c.getSharedPreferences(PREF, 0).getLong(KEY, 0L);
            return at > 0L && System.currentTimeMillis() - at < TTL;
        } catch (Throwable e) { return false; }
    }

    /** JS 侧路况记录框已弹出：清掉待办，之后打开 App 不会再弹 */
    static void clear(Context c) {
        try { c.getSharedPreferences(PREF, 0).edit().putLong(KEY, 0L).apply(); } catch (Throwable ignored) {}
    }
}

public class RecOverlay {

    private static final String PREF = "hikers_overlay";

    // 白色新拟态配色（和应用图标白色底一致）
    private static final int C_BG = 0xFFEDEFF3;      // 主卡片底：浅灰白
    private static final int C_BTN = 0xFFF7F8FA;     // 展开按钮底：更亮的白
    private static final int C_STROKE = 0x1AFFFFFF;  // 左上高光描边（模拟新拟态亮边）
    private static final int C_RED = 0xFFFF4D4F;
    private static final int C_AMBER = 0xFFF59E0B;
    private static final int C_TEXT = 0xFF1A1D20;
    private static final int C_MUTED = 0xFF6B7280;
    /** 投影外扩：背景四周为阴影留出的空间（dp） */
    private static final float SHADOW_INSET = 22f;
    /** 卡片主体离屏幕边缘的距离（dp），与原版一致 */
    private static final float EDGE = 12f;

    private final Context ctx;
    private final WindowManager wm;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private LinearLayout root;        // 根：垂直 LinearLayout
    private LinearLayout card;         // 主卡片
    private LinearLayout expand;       // 展开区（两个按钮）
    private TextView tvTitle, tvTime, tvSub;
    private View dot;
    private GradientDrawable dotRed, dotAmber;
    private FloatBg cardBg;

    private WindowManager.LayoutParams lp;

    private boolean shown = false;
    private boolean expanded = false;
    private boolean paused = false;
    private long baseElapsed = 0;
    private long baseAt = 0;
    private String sub = "";
    private boolean phase = false;

    /** 点击「路况记录」时的回调（由 AndroidBridge 注入，触发 WebView 里的路况面板） */
    public interface QuickNoteListener {
        void onQuickNote();
        void onQuickNoteSave(String text);
    }
    private QuickNoteListener noteListener;
    public void setQuickNoteListener(QuickNoteListener l) { noteListener = l; }

    public RecOverlay(Context c) {
        ctx = c.getApplicationContext();
        wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
    }

    /* ===================== 权限 ===================== */

    public static boolean canDraw(Context c) {
        if (Build.VERSION.SDK_INT < 23) return true;
        try { return Settings.canDrawOverlays(c); } catch (Throwable t) { return false; }
    }

    public static void requestPermission(Context c) {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + c.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Throwable t) {
            try {
                Intent i2 = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
                i2.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(i2);
            } catch (Throwable ignored) {}
        }
    }

    /* ===================== 对外接口（都要在主线程调用） ===================== */

    public boolean isShown() { return shown; }

    public void setState(long elapsedMs, boolean isPaused, String subText) {
        baseElapsed = Math.max(0, elapsedMs);
        baseAt = SystemClock.elapsedRealtime();
        paused = isPaused;
        sub = subText == null ? "" : subText;
        if (shown) render();
    }

    private static View sAttached;

    public void show() {
        if (!canDraw(ctx)) return;
        if (root != null && root.isAttachedToWindow()) {
            if (shown) { render(); return; }
            detachRoot();
            if (root.isAttachedToWindow()) {
                shown = true; sAttached = root;
                render();
                ui.removeCallbacks(ticker); ui.post(ticker);
                return;
            }
            root = null;
        }
        if (shown && root != null) { render(); return; }
        shown = false;
        if (sAttached != null && sAttached != root) {
            try { wm.removeViewImmediate(sAttached); } catch (Throwable ignored) {}
            sAttached = null;
        }
        if (root == null) root = build();
        if (lp == null) lp = makeLp();
        if (lp.x < 0 || lp.y < 0) {
            int[] s0 = screen();
            if (lp.x < 0) lp.x = Math.max(0, s0[0] - (int) dp(168));
            if (lp.y < 0) lp.y = (int) (s0[1] * 0.24f);
        }
        try {
            wm.addView(root, lp);
        } catch (Throwable t) {
            shown = false;
            return;
        }
        shown = true;
        sAttached = root;
        render();
        ui.removeCallbacks(ticker);
        ui.post(ticker);
        if (root != null) root.post(new Runnable() {
            @Override public void run() {
                if (!shown || root == null || lp == null) return;
                int[] s = screen();
                int w = root.getWidth(), h = root.getHeight();
                if (lp.y < 0) lp.y = (int) (s[1] * 0.24f);
                // 四角都圆角：不贴边，主体离屏 12dp（与原版一致）
                lp.x = (lp.x + w / 2 < s[0] / 2) ? minX() : maxX(s[0], w);
                clamp(s[0], s[1], w, h);
                try { wm.updateViewLayout(root, lp); } catch (Throwable ignored) {}
            }
        });
    }

    public void hide() {
        ui.removeCallbacks(ticker);
        shown = false;
        if (root == null) return;
        detachRoot();
        if (!root.isAttachedToWindow()) root = null;
    }

    private void detachRoot() {
        if (root == null) return;
        try {
            wm.removeView(root);
        } catch (Throwable t) {
            try { wm.removeViewImmediate(root); } catch (Throwable ignored) {}
        }
        if (sAttached == root) sAttached = null;
    }

    /* ===================== 计时 ===================== */

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (!shown) return;
            phase = !phase;
            render();
            ui.postDelayed(this, 500);
        }
    };

    private void render() {
        if (tvTime == null) return;
        long el = baseElapsed + (paused ? 0 : Math.max(0, SystemClock.elapsedRealtime() - baseAt));
        tvTime.setText(sub.isEmpty() ? fmt(el) : sub);
        tvTitle.setText(paused ? "已暂停" : "轨迹记录");
        tvTitle.setTextColor(paused ? C_AMBER : C_RED);
        if (dot != null) {
            dot.setBackground(paused ? dotAmber : dotRed);
            dot.setAlpha(paused ? 1f : (phase ? 1f : 0.3f));
        }
        tvSub.setText(sub.isEmpty() ? (expanded ? "点我收起" : "点我展开") : fmt(el));
    }

    private String fmt(long ms) {
        long s = Math.max(0, ms) / 1000;
        long h = s / 3600, m = (s % 3600) / 60, ss = s % 60;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, ss);
        return String.format(Locale.US, "%02d:%02d", m, ss);
    }

    /* ===================== 视图 ===================== */

    private float dp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics());
    }

    private int[] screen() {
        try {
            DisplayMetrics m = new DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(m);
            return new int[]{m.widthPixels, m.heightPixels};
        } catch (Throwable t) {
            DisplayMetrics m = ctx.getResources().getDisplayMetrics();
            return new int[]{m.widthPixels, m.heightPixels};
        }
    }

    private WindowManager.LayoutParams makeLp() {
        WindowManager.LayoutParams p = new WindowManager.LayoutParams();
        p.type = (Build.VERSION.SDK_INT >= 26)
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        p.format = PixelFormat.TRANSLUCENT;
        p.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
        p.gravity = Gravity.TOP | Gravity.START;
        p.width = WindowManager.LayoutParams.WRAP_CONTENT;
        p.height = WindowManager.LayoutParams.WRAP_CONTENT;
        android.content.SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        p.x = sp.getInt("x", -1);
        p.y = sp.getInt("y", -1);
        return p;
    }

    /**
     * 新拟态底色 + 左上高光描边（原版样式），背后加三层柔和投影让它"浮"起来。
     * 投影要靠 BlurMaskFilter，必须在软件层上画，所以外层 View 设了 LAYER_TYPE_SOFTWARE。
     */
    private static final class FloatBg extends Drawable {
        private final float density;
        private final float radius;
        private final float inset;
        private final int color, stroke;
        private final Paint pShadow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rf = new RectF();
        private float lift = 1f;

        FloatBg(float density, float radius, float inset, int color, int stroke) {
            this.density = density;
            this.radius = radius;
            this.inset = inset;
            this.color = color;
            this.stroke = stroke;
            pStroke.setStyle(Paint.Style.STROKE);
            pStroke.setStrokeWidth(Math.max(1f, 1.2f * density));
        }

        void setLift(float v) {
            float n = v < 0f ? 0f : (v > 1f ? 1f : v);
            if (Math.abs(n - lift) < 0.01f) return;
            lift = n;
            invalidateSelf();
        }

        private float dp(float v) { return v * density; }

        private void shadow(Canvas c, float blur, float dy, int alpha) {
            if (alpha <= 0) return;
            pShadow.setColor((alpha & 0xFF) << 24);
            pShadow.setMaskFilter(new BlurMaskFilter(Math.max(0.5f, blur), BlurMaskFilter.Blur.NORMAL));
            c.save();
            c.translate(0, dy);
            c.drawRoundRect(rf, radius, radius, pShadow);
            c.restore();
        }

        @Override public void draw(Canvas c) {
            Rect b = getBounds();
            rf.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset);
            if (rf.width() <= 0 || rf.height() <= 0) return;
            float k = 0.35f + 0.65f * lift;   // 按下时整体投影收一半
            // 远层：又大又淡，交代"离桌面有多高"
            shadow(c, dp(16f) * k, dp(9f) * k, (int) (0x16 * lift));
            // 主层：浮空感的主体
            shadow(c, dp(9f) * k, dp(5f) * k, (int) (0x26 * lift));
            // 贴地层：卡片和桌面之间一道紧贴的暗边
            shadow(c, dp(2.5f), dp(1.2f), (int) (0x1C * (0.7f + 0.3f * (1f - lift))));
            pFill.setColor(color);
            c.drawRoundRect(rf, radius, radius, pFill);
            pStroke.setColor(stroke);
            c.drawRoundRect(rf, radius, radius, pStroke);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter colorFilter) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** 新拟态背景（原配色/圆角/描边）+ 浮空投影 */
    private FloatBg floatBg(int color, float radiusDp) {
        return new FloatBg(ctx.getResources().getDisplayMetrics().density,
                dp(radiusDp), dp(SHADOW_INSET), color, C_STROKE);
    }

    private LinearLayout build() {
        dotRed = new GradientDrawable();
        dotRed.setShape(GradientDrawable.OVAL);
        dotRed.setColor(C_RED);
        dotAmber = new GradientDrawable();
        dotAmber.setShape(GradientDrawable.OVAL);
        dotAmber.setColor(C_AMBER);

        root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.END);
        // 投影靠 BlurMaskFilter：硬件层上不保证生效，整棵浮窗树走软件层（面积很小）
        try { root.setLayerType(View.LAYER_TYPE_SOFTWARE, null); } catch (Throwable ignored) {}

        int inset = (int) dp(SHADOW_INSET);

        // ---- 主卡片（白色新拟态 + 浮空投影） ----
        card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        cardBg = floatBg(C_BG, 18);
        card.setBackground(cardBg);
        // padding = 原版内边距 + 一圈投影留白（留白在主体之外，主体尺寸和位置不变）
        card.setPadding(inset + (int) dp(12), inset + (int) dp(9),
                inset + (int) dp(13), inset + (int) dp(9));
        card.setMinimumWidth(inset * 2 + (int) dp(100));

        dot = new View(ctx);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams((int) dp(8), (int) dp(8));
        dlp.rightMargin = (int) dp(8);
        dot.setLayoutParams(dlp);
        dot.setBackground(dotRed);
        card.addView(dot);

        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);

        tvTitle = new TextView(ctx);
        tvTitle.setText("轨迹记录");
        tvTitle.setTextColor(C_RED);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setIncludeFontPadding(false);
        try { tvTitle.setLetterSpacing(0.08f); } catch (Throwable ignored) {}

        tvTime = new TextView(ctx);
        tvTime.setText("00:00");
        tvTime.setTextColor(C_TEXT);
        tvTime.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        tvTime.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        tvTime.setIncludeFontPadding(false);

        tvSub = new TextView(ctx);
        tvSub.setText("点我展开");
        tvSub.setTextColor(C_MUTED);
        tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tvSub.setIncludeFontPadding(false);
        try { tvSub.setLetterSpacing(0.03f); } catch (Throwable ignored) {}

        col.addView(tvTitle);
        col.addView(tvTime);
        col.addView(tvSub);
        card.addView(col);
        card.setOnTouchListener(touch);

        root.addView(card);

        // ---- 展开区（两个白色新拟态按钮，默认隐藏） ----
        expand = new LinearLayout(ctx);
        expand.setOrientation(LinearLayout.VERTICAL);
        expand.setGravity(Gravity.END);
        LinearLayout.LayoutParams ep = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        // 卡片和按钮各自带一圈投影留白（上下各 22dp），直接排会把主体间距撑到 54dp。
        // 用负 margin 把留白抵消掉：主体之间的距离回到原版的 10dp。
        ep.topMargin = (int) dp(10 - 2 * SHADOW_INSET);
        expand.setLayoutParams(ep);
        expand.setVisibility(View.GONE);

        expand.addView(neuButton("路况记录", new View.OnClickListener() {
            @Override public void onClick(View v) {
                // 只写一个持久化待办，再拉起应用；由 Activity onResume 原子消费（只弹一次）。
                // 之前这里还额外 postDelayed 400ms/1200ms 回调，加上 onResume/onPageFinished
                // 各自触发一遍 → 一次点击弹好几个路况记录框。现在全部收敛到 consume()。
                try { QuickNoteArm.arm(ctx); } catch (Throwable ignored) {}
                openApp();   // 回到应用
            }
        }));
        LinearLayout b2 = neuButton("Hikers Go", new View.OnClickListener() {
            @Override public void onClick(View v) { openApp(); }
        });
        LinearLayout.LayoutParams b2lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        // 同样抵消两圈投影留白，两个按钮主体之间的间距回到原版的 8dp
        b2lp.topMargin = (int) dp(8 - 2 * SHADOW_INSET);
        expand.addView(b2, b2lp);

        root.addView(expand);
        return root;
    }

    private LinearLayout neuButton(String label, View.OnClickListener l) {
        final LinearLayout b = new LinearLayout(ctx);
        b.setOrientation(LinearLayout.HORIZONTAL);
        b.setGravity(Gravity.CENTER);
        final FloatBg bg = floatBg(C_BTN, 14);
        b.setBackground(bg);
        int inset = (int) dp(SHADOW_INSET);
        b.setPadding(inset + (int) dp(12), inset + (int) dp(11),
                inset + (int) dp(12), inset + (int) dp(11));
        // 不设 minWidth：宽度在 toggleExpand 里锁成主卡片宽度，展开时左右尺寸不变

        TextView t = new TextView(ctx);
        t.setText(label);
        t.setTextColor(C_TEXT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setIncludeFontPadding(false);
        t.setGravity(Gravity.CENTER);
        b.addView(t);
        b.setOnClickListener(l);
        b.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        bg.setLift(0f);
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        bg.setLift(1f);
                        break;
                }
                return false;   // 不拦截：click 照常触发
            }
        });
        return b;
    }

    /** 桌面上直接弹「路况记录」输入框 + 确认框（不用回到应用内） */
    private void showQuickNoteDialog() {
        try {
            final EditText input = new EditText(ctx);
            input.setHint("写下此刻的路况…");
            input.setMinLines(3);
            input.setGravity(Gravity.TOP | Gravity.START);
            input.setPadding((int) dp(16), (int) dp(10), (int) dp(16), (int) dp(10));
            LinearLayout wrap = new LinearLayout(ctx);
            wrap.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            wlp.leftMargin = (int) dp(14);
            wlp.rightMargin = (int) dp(14);
            wrap.addView(input, wlp);

            android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(
                    new android.view.ContextThemeWrapper(ctx, android.R.style.Theme_DeviceDefault_Dialog));
            b.setTitle("路况记录");
            b.setView(wrap);
            b.setCancelable(true);
            b.setPositiveButton("保存记录点", null);   // 稍后接管：先弹确认框
            b.setNegativeButton("取消", null);
            final android.app.AlertDialog dlg = b.create();
            if (dlg.getWindow() != null) {
                dlg.getWindow().setType(Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE);
            }
            dlg.show();
            dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    final String text = input.getText() == null ? "" : input.getText().toString().trim();
                    if (text.isEmpty()) {
                        input.setError("写点内容再保存");
                        return;
                    }
                    dlg.dismiss();
                    showQuickNoteConfirm(text);
                }
            });
        } catch (Throwable ignored) {}
    }

    /** 和应用内一致的「是否已编辑完」确认框 */
    private void showQuickNoteConfirm(final String text) {
        try {
            android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(
                    new android.view.ContextThemeWrapper(ctx, android.R.style.Theme_DeviceDefault_Dialog));
            b.setTitle("保存路况记录");
            b.setMessage("确认文字已经编辑完成？保存后仍可在记录点详情里查看或删除。");
            b.setCancelable(true);
            b.setPositiveButton("已编辑完，保存", new android.content.DialogInterface.OnClickListener() {
                @Override public void onClick(android.content.DialogInterface d, int w) {
                    if (noteListener != null) noteListener.onQuickNoteSave(text);
                }
            });
            b.setNegativeButton("还没，继续编辑", new android.content.DialogInterface.OnClickListener() {
                @Override public void onClick(android.content.DialogInterface d, int w) {
                    showQuickNoteDialog();   // 回到输入框（不带原文，简单回退）
                }
            });
            final android.app.AlertDialog dlg = b.create();
            if (dlg.getWindow() != null) {
                dlg.getWindow().setType(Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE);
            }
            dlg.show();
        } catch (Throwable ignored) {}
    }

    /** 展开/收起：按「主卡片下方剩余空间」决定向下还是向上 */
    private void toggleExpand() {
        if (!shown || root == null || lp == null || expand == null) return;
        expanded = !expanded;
        if (expanded) {
            int[] s = screen();
            int cardH = card.getHeight();
            int expH = expand.getHeight() > 0 ? expand.getHeight() : (int) dp(130);
            boolean upward = (lp.y + cardH + expH + dp(12)) > s[1];
            // 展开只允许向下（或向上）长高：按钮宽度锁成主卡片宽度，高度也对齐主卡片
            int cw = card.getWidth() > 0 ? card.getWidth() : (int) dp(144);
            int ch2 = card.getHeight() > 0 ? card.getHeight() : (int) dp(96);
            for (int i = 0; i < expand.getChildCount(); i++) {
                View ch = expand.getChildAt(i);
                LinearLayout.LayoutParams clp = (LinearLayout.LayoutParams) ch.getLayoutParams();
                if (clp == null) clp = new LinearLayout.LayoutParams(cw, LinearLayout.LayoutParams.WRAP_CONTENT);
                clp.width = cw;
                if (ch instanceof LinearLayout) clp.height = ch2;   // 按钮高度 = 主卡片高度（跳过 spacer）
                ch.setLayoutParams(clp);
            }
            expand.setVisibility(View.VISIBLE);
            root.removeView(expand);
            if (upward) root.addView(expand, 0);
            else root.addView(expand);
        } else {
            expand.setVisibility(View.GONE);
        }
        render();
    }

    /* ===================== 拖动 / 点击 ===================== */

    private final View.OnTouchListener touch = new View.OnTouchListener() {
        float downX, downY;
        int startX, startY;
        boolean dragging;

        @Override public boolean onTouch(View v, MotionEvent e) {
            if (lp == null) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX();
                    downY = e.getRawY();
                    startX = lp.x;
                    startY = lp.y;
                    dragging = false;
                    if (cardBg != null) cardBg.setLift(0f);   // 按下：投影收紧，卡片落向桌面
                    try { v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start(); } catch (Throwable ignored) {}
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                    if (!dragging && Math.hypot(dx, dy) > dp(6)) dragging = true;
                    if (dragging) {
                        int[] s = screen();
                        int w = v.getWidth(), h = v.getHeight();
                        lp.x = startX + (int) dx;
                        lp.y = startY + (int) dy;
                        clamp(s[0], s[1], w, h);
                        try { wm.updateViewLayout(root, lp); } catch (Throwable ignored) {}
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (cardBg != null) cardBg.setLift(1f);   // 松手：重新浮起来
                    try { v.animate().scaleX(1f).scaleY(1f).setDuration(90).start(); } catch (Throwable ignored) {}
                    if (!dragging) toggleExpand();
                    else snap(v.getWidth(), v.getHeight());
                    return true;
            }
            return false;
        }
    };

    /* 窗口坐标 = 主体坐标 - 投影留白，这样主体离屏边的距离和原版完全一样 */
    private int minX() { return (int) dp(EDGE - SHADOW_INSET); }
    private int maxX(int sw, int w) { return Math.max(minX(), sw - w + (int) dp(SHADOW_INSET - EDGE)); }

    private void clamp(int sw, int sh, int w, int h) {
        int left = minX();
        if (lp.x < left) lp.x = left;
        int right = maxX(sw, w);
        if (lp.x > right) lp.x = right;
        int top = (int) dp(6 - SHADOW_INSET);
        int bottom = Math.max(top, sh - h + (int) dp(SHADOW_INSET - EDGE));
        if (lp.y < top) lp.y = top;
        if (lp.y > bottom) lp.y = bottom;
    }

    /** 松手后贴到最近的左右边缘（主体离屏边 12dp，四角都圆角），并记住位置 */
    private void snap(int w, int h) {
        int[] s = screen();
        int left = minX();
        final int targetX = (lp.x + w / 2 < s[0] / 2) ? left : maxX(s[0], w);
        clamp(s[0], s[1], w, h);
        final int fromX = lp.x;
        try {
            ValueAnimator an = ValueAnimator.ofInt(fromX, targetX);
            an.setDuration(180);
            an.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator a) {
                    if (lp == null || root == null) return;
                    lp.x = (Integer) a.getAnimatedValue();
                    try { wm.updateViewLayout(root, lp); } catch (Throwable ignored) {}
                }
            });
            an.start();
        } catch (Throwable t) {
            lp.x = targetX;
            try { wm.updateViewLayout(root, lp); } catch (Throwable ignored) {}
        }
        try {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                    .putInt("x", targetX).putInt("y", lp.y).apply();
        } catch (Throwable ignored) {}
    }

    /** 点「Hikers Go」：把 MainActivity 拉回前台 */
    private void openApp() {
        try {
            Intent i = new Intent(ctx, MainActivity.class);
            i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            ctx.startActivity(i);
        } catch (Throwable ignored) {}
        hide();
    }
}
