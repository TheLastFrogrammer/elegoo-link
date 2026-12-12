package io.github.thelastfrogrammer.elink;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/** The center label is a normal, scalable TextView. This view only paints the dial behind it. */
final class ProgressDial extends View {
    private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private final int track;
    private int value, accent;
    ProgressDial(Context context,int track) {
        super(context);
        this.track=track;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        arc.setStrokeCap(Paint.Cap.ROUND);
    }
    void show(int percent,int color) {
        int next=Math.max(0,Math.min(100,percent));
        if (value==next && accent==color) return;
        value=next; accent=color;
        invalidate();
    }
    @Override protected void onDraw(Canvas canvas) {
        float x=getWidth()/2f, y=getHeight()/2f, r=Math.min(x,y);
        arc.setStyle(Paint.Style.STROKE);
        arc.setStrokeWidth(r*.128f);
        oval.set(x-r*.839f,y-r*.839f,x+r*.839f,y+r*.839f);
        arc.setColor(track);
        canvas.drawOval(oval,arc);
        arc.setColor(accent);
        if(value>0) canvas.drawArc(oval,-90,value*3.6f,false,arc);
        arc.setStrokeWidth(r*.026f);
        int saved=canvas.save();
        for (int i=0;i<40;i++) {
            arc.setColor(i*100<value*40 ? accent : track);
            canvas.drawLine(x,y-r*.963f,x,y-r*(i%5==0?.998f:.975f),arc);
            canvas.rotate(9,x,y);
        }
        canvas.restoreToCount(saved);
    }
}
