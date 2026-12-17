package com.finevolume;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/** A vertical volume bar: drag it up and down. Small dots mark the phone's own steps. */
final class VSlider extends View {
    interface OnChange {
        void onChange(int value, boolean done);
    }

    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tick = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final float density;
    private int max = 1;
    private int value;
    private int tickEvery;
    private OnChange listener;

    VSlider(Context c, int accent) {
        super(c);
        density = c.getResources().getDisplayMetrics().density;
        track.setColor(0x40FFFFFF);
        fill.setColor(accent);
        tick.setColor(0x80FFFFFF);
        setContentDescription("Media volume");
    }

    void setOnChange(OnChange l) {
        listener = l;
    }

    void set(int value, int max, int tickEvery) {
        this.max = Math.max(1, max);
        this.value = Math.max(0, Math.min(this.max, value));
        this.tickEvery = tickEvery;
        if (android.os.Build.VERSION.SDK_INT >= 30) setStateDescription(this.value + " of " + this.max);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        float r = w / 2f;
        rect.set(0, 0, w, h);
        canvas.drawRoundRect(rect, r, r, track);
        float filled = h * value / max;
        if (filled > 0) {
            float top = h - Math.max(filled, Math.min(h, 2 * r));
            rect.set(0, top, w, h);
            canvas.save();
            canvas.clipRect(0, h - filled, w, h);
            canvas.drawRoundRect(rect, r, r, fill);
            canvas.restore();
        }
        if (tickEvery > 1 && max / tickEvery <= 40) {
            float dot = 1.5f * density;
            for (int i = tickEvery; i < max; i += tickEvery) {
                float y = h - h * i / max;
                canvas.drawCircle(w / 2f, y, dot, tick);
            }
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE
                || action == MotionEvent.ACTION_UP) {
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            float frac = 1f - e.getY() / getHeight();
            int v = Math.round(Math.max(0f, Math.min(1f, frac)) * max);
            boolean done = action == MotionEvent.ACTION_UP;
            if (v != value || done) {
                value = v;
                invalidate();
                if (listener != null) listener.onChange(v, done);
            }
            return true;
        }
        return action == MotionEvent.ACTION_CANCEL || super.onTouchEvent(e);
    }
}
