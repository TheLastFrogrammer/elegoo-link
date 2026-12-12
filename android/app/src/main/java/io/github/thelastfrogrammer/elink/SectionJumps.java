package io.github.thelastfrogrammer.elink;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.*;
import java.util.ArrayList;
import java.util.List;

/** Anchors for a single long form. The destinations are direct children of its scrolling content. */
final class SectionJumps extends HorizontalScrollView {
    private final ScrollView page;
    private final LinearLayout strip;
    private final List<View> targets = new ArrayList<>();
    private final int accent, normal, selectedText;
    private int selected = -1;
    SectionJumps(Context context, ScrollView page, boolean dark) {
        super(context);
        this.page = page;
        accent = dark ? 0xff5fd4c4 : 0xff00796b;
        normal = dark ? 0xffe6eef1 : 0xff17252c;
        selectedText = dark ? 0xff00201c : Color.WHITE;
        setBackgroundColor(dark ? WorkshopUi.PANEL : Color.WHITE);
        setHorizontalScrollBarEnabled(false);
        setHorizontalFadingEdgeEnabled(true);
        setFadingEdgeLength(dp(12));
        strip = new LinearLayout(context);
        strip.setPadding(dp(10),dp(4),dp(10),dp(4));
        addView(strip);
        page.setOnScrollChangeListener((v,x,y,oldX,oldY) -> track());
        page.getChildAt(0).addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> track());
    }
    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    void add(String title, View target, Runnable reveal) {
        int index = targets.size();
        targets.add(target);
        Button b = new Button(getContext());
        b.setText(title); b.setTextSize(14); b.setAllCaps(false); b.setMaxLines(1);
        b.setGravity(android.view.Gravity.CENTER);
        b.setMinWidth(dp(48)); b.setMinimumWidth(dp(48)); b.setMinHeight(dp(48)); b.setMinimumHeight(dp(48));
        b.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        b.setStateListAnimator(null); b.setPadding(dp(12),0,dp(12),0);
        b.setOnClickListener(v -> {
            if (reveal != null) reveal.run();
            page.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                public boolean onPreDraw() {
                    page.getViewTreeObserver().removeOnPreDrawListener(this);
                    if (target.isShown()) {
                        page.scrollTo(0,index == 0 ? 0 : Math.max(0,target.getTop()-dp(8)));
                        select(index);
                    }
                    return true;
                }
            });
            page.invalidate();
        });
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(15));
        b.setBackground(shape);
        strip.addView(b,new LinearLayout.LayoutParams(-2,-2));
        style(index,index == 0);
        if (index == 0) selected = index;
        b.setVisibility(target.getVisibility());
    }
    private void style(int i, boolean on) {
        Button b = (Button)strip.getChildAt(i);
        b.setTextColor(on ? selectedText : normal);
        // Changing the typeface or replacing the background during scrolling invalidates the text layout.
        ((GradientDrawable)b.getBackground()).setColor(on ? accent : Color.TRANSPARENT);
        A11y.tab(b,on);
    }
    private void select(int i) {
        if (selected == i) return;
        if (selected >= 0) style(selected,false);
        selected = i;
        style(i,true);
        revealSelection();
    }
    @Override protected void onLayout(boolean changed,int l,int t,int r,int b) {
        super.onLayout(changed,l,t,r,b);
        revealSelection();
    }
    private void revealSelection() {
        if (selected < 0 || getWidth()==0) return;
        View b = strip.getChildAt(selected);
        if (b.getVisibility()!=VISIBLE || b.getWidth()==0) return;
        if (b.getLeft()<getScrollX()+dp(8) || b.getRight()>getScrollX()+getWidth()-dp(8))
            scrollTo(b.getLeft() - (getWidth()-b.getWidth())/2,0);
    }
    void track() {
        int current = -1;
        for (int i=0;i<targets.size();i++) {
            View target = targets.get(i);
            strip.getChildAt(i).setVisibility(target.getVisibility());
            if (target.getVisibility() != VISIBLE) continue;
            if (current < 0 || target.getTop() <= page.getScrollY()+dp(16)) current = i;
            if (page.getHeight()>0 && page.getScrollY()>0 && !page.canScrollVertically(1)) current = i;
        }
        if (current >= 0) select(current);
    }
}
