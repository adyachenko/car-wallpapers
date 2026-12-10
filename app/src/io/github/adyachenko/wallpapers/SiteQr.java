package io.github.adyachenko.wallpapers;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The QR code of the catalog site over the whole screen, from the toolbar: point the phone camera at it to browse the
 * catalog and upload a wallpaper there. A tap outside the panel, "close" or "back" hides it.
 */
final class SiteQr {
    private final Context c;
    final FrameLayout root;
    private final FrameLayout codeBox;
    private final TextView address;
    private String madeFor;

    SiteQr(Context c) {
        this.c = c;
        root = new FrameLayout(c);
        root.setClickable(true);
        root.setVisibility(View.GONE);
        root.setOnClickListener(v -> hide());

        LinearLayout panel = new LinearLayout(c);
        panel.setOrientation(LinearLayout.HORIZONTAL);
        panel.setGravity(Gravity.CENTER_VERTICAL);
        panel.setBackground(Ui.drawer(c));
        panel.setPadding(dp(28), dp(28), dp(28), dp(28));
        panel.setClickable(true);
        root.addView(panel, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        codeBox = new FrameLayout(c);
        panel.addView(codeBox, new LinearLayout.LayoutParams(dp(400), dp(400)));

        LinearLayout text = new LinearLayout(c);
        text.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(dp(420), ViewGroup.LayoutParams.MATCH_PARENT);
        tl.leftMargin = dp(32);
        panel.addView(text, tl);
        LinearLayout top = new LinearLayout(c);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(Ui.heading(c, "Сайт каталога"), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ImageView close = Ui.iconButton(c, R.drawable.ic_close, "Закрыть");
        close.setOnClickListener(v -> hide());
        top.addView(close, new LinearLayout.LayoutParams(dp(Ui.HEIGHT), dp(Ui.HEIGHT)));
        text.addView(top);
        TextView about = Ui.text(c, "Наведите камеру телефона на код. На сайте тот же каталог, а ещё оттуда можно "
                + "загрузить свою заставку с телефона: после проверки она появится здесь.", 18, Ui.colors.dim);
        about.setLineSpacing(0, 1.25f);
        about.setPadding(0, dp(20), 0, 0);
        text.addView(about);
        address = Ui.medium(c, "", 18, Ui.colors.text);
        address.setPadding(0, dp(20), 0, 0);
        text.addView(address);
    }

    boolean shown() {
        return root.getVisibility() == View.VISIBLE;
    }

    void show() {
        String site = Qr.site(c);
        if (!site.equals(madeFor)) {
            codeBox.removeAllViews();
            codeBox.addView(Qr.view(c, site), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            address.setText(Qr.shown(site));
            madeFor = site;
        }
        root.setVisibility(View.VISIBLE);
    }

    void hide() {
        root.setVisibility(View.GONE);
    }

    private int dp(float v) {
        return Ui.dp(c, v);
    }
}
