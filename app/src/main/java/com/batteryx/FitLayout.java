package com.batteryx;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

/**
 * Fits one page to the screen without scrolling. When the page's natural height fits, it gets exactly the
 * screen's height and its weighted springs spread the spare space; on a screen too short for it, it is laid out
 * at the size it needs and scaled down as a whole until it fits.
 */
final class FitLayout extends ViewGroup {
    FitLayout(Context c, View page) {
        super(c);
        addView(page);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        int h = MeasureSpec.getSize(heightSpec);
        View page = getChildAt(0);
        int natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
        page.measure(exactly(w), natural);
        float scale = 1f;
        if (h > 0 && page.getMeasuredHeight() > h) {
            scale = (float) h / page.getMeasuredHeight();
            // Laid out wider, text may wrap differently: measure again there and keep whichever scale fits both.
            page.measure(exactly(Math.round(w / scale)), natural);
            scale = Math.min(scale, (float) h / page.getMeasuredHeight());
        }
        page.measure(exactly(Math.round(w / scale)), exactly(Math.round(h / scale)));
        page.setPivotX(0);
        page.setPivotY(0);
        page.setScaleX(scale);
        page.setScaleY(scale);
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        View page = getChildAt(0);
        page.layout(0, 0, page.getMeasuredWidth(), page.getMeasuredHeight());
    }

    /** Nothing here scrolls, so a press shows at once instead of waiting to see whether it becomes a drag. */
    @Override
    public boolean shouldDelayChildPressedState() {
        return false;
    }

    private static int exactly(int size) {
        return MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY);
    }
}
