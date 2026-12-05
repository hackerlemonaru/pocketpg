package in.pocketpg;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/**
 * A small fixed-cost chart: throughput as bars, p95 latency as a line, both
 * scaled to their own maximum. It redraws from two primitive arrays and holds
 * no history of its own.
 */
final class Chart extends View {
    private final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint grid = new Paint();
    private final Path path = new Path();
    private float[] tps = new float[0];
    private int[] p95 = new int[0];

    Chart(Context c) {
        super(c);
        bar.setColor(Ui.ACCENT);
        line.setColor(Ui.WARN);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(Ui.dp(c, 2));
        line.setStrokeCap(Paint.Cap.ROUND);
        grid.setColor(0xFF22314A);
        grid.setStrokeWidth(1);
    }

    void setData(float[] tps, int[] p95) {
        this.tps = tps == null ? new float[0] : tps;
        this.p95 = p95 == null ? new int[0] : p95;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        c.drawColor(Color.TRANSPARENT);
        for (int i = 1; i <= 3; i++) {
            float y = h * i / 4f;
            c.drawLine(0, y, w, y, grid);
        }
        int n = Math.min(tps.length, p95.length);
        if (n == 0) return;

        float maxTps = 1;
        int maxP95 = 1;
        for (int i = 0; i < n; i++) {
            if (tps[i] > maxTps) maxTps = tps[i];
            if (p95[i] > maxP95) maxP95 = p95[i];
        }

        float slot = (float) w / n;
        float barW = Math.max(1f, slot * 0.62f);
        for (int i = 0; i < n; i++) {
            float bh = (tps[i] / maxTps) * (h - 4);
            c.drawRect(i * slot, h - bh, i * slot + barW, h, bar);
        }

        path.reset();
        for (int i = 0; i < n; i++) {
            float x = i * slot + slot / 2f;
            float y = h - (p95[i] / (float) maxP95) * (h - 4);
            if (i == 0) path.moveTo(x, y);
            else path.lineTo(x, y);
        }
        c.drawPath(path, line);
    }
}
