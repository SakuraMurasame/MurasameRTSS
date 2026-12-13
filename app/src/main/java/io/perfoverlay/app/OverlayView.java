package io.perfoverlay.app;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.hardware.input.InputManager;
import android.os.Build;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import java.util.ArrayList;
import java.util.List;

public final class OverlayView extends View {
    private final Prefs prefs;
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint.FontMetrics fontMetrics = new Paint.FontMetrics();
    private final Paint background = new Paint(), line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final List<Metric> metrics = new ArrayList<>();
    private final List<String> labels = new ArrayList<>(), values = new ArrayList<>();
    private Snapshot snapshot = new Snapshot();
    private FlowLayout layout;
    private float[] rowOffsets;
    private float padding, rowHeight, lineHeight, baseline, maxWidth = 1000;
    private float maxHeight = Float.POSITIVE_INFINITY;
    private int fontSize;
    private boolean stacked, stackedMetrics;
    public OverlayView(Context c, Prefs prefs) {
        super(c); this.prefs = prefs;
        fontSize = prefs.font(getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE);
        text.setTypeface(Typeface.create("monospace", Typeface.NORMAL));
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setClickable(false); setFocusable(false);
    }
    public static float safeWindowAlpha(Context c) {
        float max = 0.8f;
        if (Build.VERSION.SDK_INT >= 31) {
            try { max = c.getSystemService(InputManager.class).getMaximumObscuringOpacityForTouch(); }
            catch (Exception ignored) { }
        }
        return MetricMath.touchAlpha(Build.VERSION.SDK_INT, max);
    }
    public void update(Snapshot snapshot) { this.snapshot = snapshot; requestLayout(); invalidate(); }
    public void configure(float maxWidth, float maxHeight, int fontSize, boolean stacked) {
        this.maxWidth = Math.max(1, maxWidth);
        this.maxHeight = Math.max(1, maxHeight);
        this.fontSize = fontSize;
        this.stacked = stacked;
        requestLayout();
        invalidate();
    }
    public boolean isStacked() { return stacked; }
    public float renderedTextSize() { return text.getTextSize(); }
    public int rowCount() { return layout == null ? 0 : layout.rows; }
    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        metrics.clear(); labels.clear(); values.clear();
        for (Metric m : prefs.order()) if (prefs.enabled(m)) {
            metrics.add(m);
            labels.add(I18n.t(m.label) + (stacked ? "" : " "));
            values.add(I18n.raw(snapshot.values.get(m)));
        }
        stackedMetrics = stacked && !metrics.isEmpty();
        if (metrics.isEmpty()) { metrics.add(Metric.RAM); labels.add(""); values.add(I18n.t("请在应用中选择显示项目")); }
        float availableWidth = availableSize(maxWidth, widthSpec);
        float availableHeight = availableSize(maxHeight, heightSpec);
        float requested = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSize, getResources().getDisplayMetrics());
        setTextGeometry(requested);
        if (stacked && !fitsSide(availableWidth, availableHeight)) {
            // Measure alternate sizes with the same paint to keep all labels and units readable.
            float low = 0, high = requested;
            for (int i = 0; i < 12; i++) {
                float size = (low + high) / 2;
                setTextGeometry(size);
                if (fitsSide(availableWidth, availableHeight)) low = size; else high = size;
            }
            setTextGeometry(low);
        }
        float[] widths = new float[metrics.size()];
        for (int i = 0; i < widths.length; i++) {
            widths[i] = stacked ? Math.max(1, sideTextWidth(i)) : text.measureText(labels.get(i) + values.get(i));
        }
        boolean vertical = stacked || prefs.vertical();
        layout = FlowLayout.compute(widths, availableWidth, text.getTextSize() * 1.25f, padding, vertical);
        boolean centerRows = !vertical && layout.rows > 1
                && getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        rowOffsets = centerRows ? layout.centeredRowOffsets(padding) : null;
        int width = Math.max(1, (int) Math.ceil(Math.min(availableWidth, layout.width)));
        int height = Math.max(1, (int) Math.ceil(Math.min(availableHeight, layout.rows * rowHeight)));
        setMeasuredDimension(resolveSize(width, widthSpec), resolveSize(height, heightSpec));
    }
    private static float availableSize(float maximum, int spec) {
        return MeasureSpec.getMode(spec) == MeasureSpec.UNSPECIFIED ? maximum : Math.min(maximum, MeasureSpec.getSize(spec));
    }
    private void setTextGeometry(float size) {
        text.setTextSize(size);
        text.getFontMetrics(fontMetrics);
        padding = size * 0.5f;
        float glyphHeight = fontMetrics.bottom - fontMetrics.top;
        lineHeight = glyphHeight + size * 0.12f;
        rowHeight = stackedMetrics ? 2 * lineHeight + size * 0.35f : glyphHeight + size * 0.45f;
        baseline = -fontMetrics.top + (stackedMetrics ? size * 0.06f : size * 0.225f);
    }
    private boolean fitsSide(float width, float height) {
        if (rowHeight * metrics.size() > height) return false;
        for (int i = 0; i < metrics.size(); i++) {
            if (sideTextWidth(i) + 2 * padding > width) return false;
        }
        return true;
    }
    private float sideTextWidth(int i) {
        return Math.max(text.measureText(labels.get(i)), text.measureText(values.get(i)));
    }
    private int valueColor(Metric metric, String value) {
        if ("--".equals(value)) return 0xFFA6B0BA;
        switch (metric) {
            case CPU_TEMP: case GPU_TEMP: case SOC_TEMP: case BAT_TEMP:
                return 0xFFFFC75F;
            default:
                return 0xFF67E9E3;
        }
    }
    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float windowAlpha = safeWindowAlpha(getContext());
        float desired = Math.min(windowAlpha, prefs.opacity() / 100f);
        background.setColor(Color.argb(MetricMath.backgroundPaintAlpha(desired, windowAlpha), 0, 0, 0));
        canvas.drawRect(0, 0, getWidth(), getHeight(), background);
        if (layout == null) return;
        text.setShadowLayer(1.5f, 0, 1, Color.BLACK);
        for (FlowLayout.Item item : layout.items) {
            int i = item.index;
            float top = item.row * rowHeight;
            float y = top + baseline;
            String label = labels.get(i), value = values.get(i);
            float offset = rowOffsets == null ? 0 : rowOffsets[item.row];
            int clip = canvas.save();
            if (offset != 0) canvas.translate(offset, 0);
            canvas.clipRect(item.x, top, item.x + item.width, top + rowHeight);
            if (stackedMetrics) {
                text.setColor(0xFFF1F5F8);
                canvas.drawText(label, item.x, y, text);
                text.setColor(valueColor(metrics.get(i), value));
                canvas.drawText(value, item.x, y + lineHeight, text);
            } else {
                drawInline(canvas, item, label, value, y);
            }
            canvas.restoreToCount(clip);
            if (prefs.separators()) {
                line.setColor(0xFF889399);
                line.setStrokeWidth(Math.max(1, text.getTextSize() / 20));
                if (stackedMetrics && item.row > 0) {
                    float boundary = top - (rowHeight - 2 * lineHeight) / 2;
                    canvas.drawLine(padding, boundary, getWidth() - padding, boundary, line);
                } else if (item.x > padding + 1) {
                    float x = item.x + offset - text.getTextSize() * 0.625f;
                    canvas.drawLine(x, top + rowHeight * .28f, x, top + rowHeight * .72f, line);
                }
            }
        }
    }
    private void drawInline(Canvas canvas, FlowLayout.Item item, String label, String value, float y) {
        String full = label + value;
        if (text.measureText(full) > item.width) {
            text.setColor(Color.WHITE);
            canvas.drawText(TextUtils.ellipsize(full, text, item.width, TextUtils.TruncateAt.END).toString(), item.x, y, text);
        } else {
            text.setColor(0xFFF1F5F8);
            canvas.drawText(label, item.x, y, text);
            text.setColor(valueColor(metrics.get(item.index), value));
            canvas.drawText(value, item.x + text.measureText(label), y, text);
        }
    }
}
