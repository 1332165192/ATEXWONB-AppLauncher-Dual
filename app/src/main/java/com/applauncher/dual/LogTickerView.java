package com.applauncher.dual;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.TextPaint;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.View;

import java.util.ArrayList;
import java.util.Locale;

/**
 * 启动日志层（整屏，没有任何转圈/状态文字）。
 *
 * 做法：不把整段文本交给 TextView，而是自己按「可见宽度」把每一行折成若干视觉行，
 * 然后只用一个 float 滚动量，每帧按「日志产生速度」把它推到最新一行：
 *   - 正常源源不断吐日志时，滚动速度 = 生产速度，画面匀速往上走；
 *   - 突然来一批，最多 0.16 秒内追平，不会顿一下再跳；
 *   - 每一行都自动换行，永远不会在屏幕右边被截断。
 */
public class LogTickerView extends View implements Choreographer.FrameCallback {

    private static final int MAX_ROWS = 4000;
    private static final float CATCHUP_SEC = 0.16f;   // 追上最新一行所需时间
    private static final float MIN_SPEED = 0.8f;      // 每秒最少滚 0.8 行，保证一直有流动感

    private final ArrayList<String> lines = new ArrayList<>();     // 原始逻辑行
    private final ArrayList<Integer> lineColors = new ArrayList<>();
    private final ArrayList<String> rows = new ArrayList<>();      // 折行后的视觉行
    private final ArrayList<Integer> rowColors = new ArrayList<>();

    private final TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final float lineH;
    private final float padTop;
    private final float padBottom;
    private final float padSide;

    private float scroll;
    private long lastFrameNs;
    private boolean scheduled;
    private float availW;      // 当前可用绘制宽度（折行依据）
    private boolean rebuildPending;

    public LogTickerView(Context c) { this(c, null); }

    public LogTickerView(Context c, AttributeSet a) {
        super(c, a);
        float sp = 11f;
        lineH = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp * 1.3f, getResources().getDisplayMetrics());
        padTop = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 14f, getResources().getDisplayMetrics());
        padBottom = 0f;
        padSide = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 12f, getResources().getDisplayMetrics());
        paint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, getResources().getDisplayMetrics()));
        paint.setTypeface(android.graphics.Typeface.MONOSPACE);
        paint.setColor(0xFFE8EBEF);
        setLayerType(LAYER_TYPE_HARDWARE, null);
    }

    /** 追加一行（自动按级别染色：错误红、警告黄、正常白），并立刻折行、开始滚动 */
    public void addLine(String text) {
        if (text == null) return;
        String t = text.trim();
        if (t.isEmpty()) return;
        int color = colorOf(t);
        lines.add(t);
        lineColors.add(color);
        if (lines.size() > MAX_ROWS) {
            int drop = lines.size() - MAX_ROWS / 2;
            for (int i = 0; i < drop; i++) { lines.remove(0); lineColors.remove(0); }
            rebuildPending = true;
            scroll = Math.max(0, scroll - drop);
        }
        if (availW > 0 && !rebuildPending) wrapInto(t, color);
        else rebuildPending = true;
        trimRows();
        startAnim();
    }

    public void clear() {
        lines.clear();
        lineColors.clear();
        rows.clear();
        rowColors.clear();
        scroll = 0;
        rebuildPending = availW > 0;
        invalidate();
    }

    private static int colorOf(String line) {
        String low = line.toLowerCase(Locale.ROOT);
        if (low.contains("failed") || low.contains("error") || low.contains("exception")
                || low.contains("fatal") || low.contains("crash") || low.contains("abort")
                || low.contains("失败") || low.contains("崩溃") || low.contains("异常")
                || low.contains("ret=-") || low.contains("ret = -")) {
            return 0xFFFF6B6B;
        }
        if (low.contains("warn") || low.contains("skip") || low.contains("忽略")
                || low.contains("退回") || low.contains("fallback") || low.contains("跳过")) {
            return 0xFFFFD479;
        }
        return 0xFFE8EBEF;
    }

    /** 按当前宽度把一个逻辑行折成若干视觉行 */
    private void wrapInto(String s, int color) {
        int len = s.length();
        int start = 0;
        while (start < len) {
            int n = paint.breakText(s, start, len, true, availW, null);
            if (n <= 0) n = 1;                       // 极端窄屏兜底
            rows.add(s.substring(start, Math.min(len, start + n)));
            rowColors.add(color);
            start += n;
        }
    }

    private void rebuildRows() {
        rows.clear();
        rowColors.clear();
        for (int i = 0; i < lines.size(); i++) wrapInto(lines.get(i), lineColors.get(i));
        rebuildPending = false;
    }

    private void trimRows() {
        if (rows.size() <= MAX_ROWS) return;
        int drop = rows.size() - MAX_ROWS / 2;
        for (int i = 0; i < drop; i++) { rows.remove(0); rowColors.remove(0); }
        scroll = Math.max(0, scroll - drop);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        float avail = w - padSide * 2;
        if (avail > 0 && Math.abs(avail - availW) > 1f) {
            availW = avail;
            rebuildPending = true;
        }
    }

    private void startAnim() {
        if (scheduled) return;
        scheduled = true;
        lastFrameNs = 0;
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    public void doFrame(long frameNs) {
        scheduled = false;
        if (rebuildPending && availW > 0) rebuildRows();
        int n = rows.size();
        if (n == 0) { invalidate(); return; }
        float target = n - 1;                     // 最新一行贴在屏幕底部
        if (lastFrameNs == 0) lastFrameNs = frameNs;
        float dt = Math.min(0.05f, (frameNs - lastFrameNs) / 1e9f);
        lastFrameNs = frameNs;
        if (dt <= 0) dt = 1f / 60f;

        float gap = target - scroll;
        if (gap > 0.01f) {
            float speed = Math.max(gap / CATCHUP_SEC, MIN_SPEED);   // 行/秒：与生产速度同步
            float step = Math.min(gap, speed * dt);
            scroll += step;
        } else if (gap < 0) {
            scroll = target;
        }
        invalidate();
        if (target - scroll > 0.01f) startAnim();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (rebuildPending && availW > 0) rebuildRows();
        int n = rows.size();
        if (n == 0) return;
        int visible = (int) ((getHeight() - padTop - padBottom) / lineH) + 1;
        int first = Math.max(0, (int) Math.floor(scroll) - visible);
        int last = Math.min(n - 1, (int) Math.ceil(scroll));
        Paint.FontMetrics fm = paint.getFontMetrics();
        float centerOff = (lineH - (fm.descent - fm.ascent)) / 2f;

        for (int i = first; i <= last; i++) {
            float rowBottom = getHeight() - padBottom - (scroll - i) * lineH;
            float baseline = rowBottom + fm.ascent + centerOff;
            if (baseline < padTop) continue;
            paint.setColor(rowColors.get(i));
            canvas.drawText(rows.get(i), padSide, baseline, paint);
        }
    }
}
