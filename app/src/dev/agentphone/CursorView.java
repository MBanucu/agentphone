package dev.agentphone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

public class CursorView extends View {
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trailPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path trailPath = new Path();
    private List<float[]> trail = new ArrayList<>();
    private final float d;
    private float x = 200;
    private float y = 200;
    private String label = "";

    public CursorView(Context context) {
        super(context);
        d = context.getResources().getDisplayMetrics().density;
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(2f * d);
        ring.setColor(Color.WHITE);
        dot.setColor(Color.parseColor("#FF2D55"));
        text.setColor(Color.WHITE);
        text.setTextSize(12f * d);
        text.setTypeface(Typeface.MONOSPACE);
        text.setShadowLayer(3f * d, 0f, 0f, Color.BLACK);
        trailPaint.setStyle(Paint.Style.STROKE);
        trailPaint.setStrokeWidth(5f * d);
        trailPaint.setStrokeCap(Paint.Cap.ROUND);
        trailPaint.setStrokeJoin(Paint.Join.ROUND);
        trailPaint.setColor(0x99FF2D55);
    }

    /** Replaces the swipe trail; pass an empty list to clear it. */
    public void setTrail(List<float[]> points) {
        trail = points;
        invalidate();
    }

    public void clearTrail() {
        if (!trail.isEmpty()) {
            trail = new ArrayList<>();
            invalidate();
        }
    }

    public void setPosition(float x, float y, String label) {
        this.x = x;
        this.y = y;
        this.label = label == null ? "" : label;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        // Positions are screen coordinates; shift the canvas so they match the view.
        int[] loc = new int[2];
        getLocationOnScreen(loc);
        canvas.save();
        canvas.translate(-loc[0], -loc[1]);
        if (trail.size() > 1) {
            trailPath.rewind();
            trailPath.moveTo(trail.get(0)[0], trail.get(0)[1]);
            for (int i = 1; i < trail.size(); i++) {
                trailPath.lineTo(trail.get(i)[0], trail.get(i)[1]);
            }
            canvas.drawPath(trailPath, trailPaint);
        }
        float r = 14f * d;
        canvas.drawCircle(x, y, r, dot);
        canvas.drawCircle(x, y, r + 2f * d, ring);
        canvas.drawLine(x - r - 10f * d, y, x - r - 3f * d, y, ring);
        canvas.drawLine(x + r + 3f * d, y, x + r + 10f * d, y, ring);
        canvas.drawLine(x, y - r - 10f * d, x, y - r - 3f * d, ring);
        canvas.drawLine(x, y + r + 3f * d, x, y + r + 10f * d, ring);
        if (!label.isEmpty()) {
            String t = label + "  (" + (int) x + "," + (int) y + ")";
            canvas.drawText(t, x + r + 14f * d, y + 4f * d, text);
        }
        canvas.restore();
    }
}
