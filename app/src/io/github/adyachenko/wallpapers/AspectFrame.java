package io.github.adyachenko.wallpapers;

import android.content.Context;
import android.widget.FrameLayout;

/** A frame as high as its width allows for the 1920x720 screen of the head unit. */
final class AspectFrame extends FrameLayout {
    static final int W = 1920;
    static final int H = 720;

    AspectFrame(Context c) {
        super(c);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        int h = w * H / W;
        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
    }
}
