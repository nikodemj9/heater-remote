package local.heater;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Builds the few kinds of views both screens use. Colours are read once so they stay consistent. */
final class Ui {
    private final Activity activity;
    final int bg, card, ink, dim, line, hot, onHot;

    Ui(Activity activity) {
        this.activity = activity;
        bg = activity.getColor(R.color.bg);
        card = activity.getColor(R.color.card);
        ink = activity.getColor(R.color.ink);
        dim = activity.getColor(R.color.dim);
        line = activity.getColor(R.color.line);
        hot = activity.getColor(R.color.hot);
        onHot = activity.getColor(R.color.on_hot);
    }

    boolean open(Intent intent) {
        try {
            activity.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    /** Android lets only the system switch the hotspot on, so the app opens its page. */
    void openHotspot() {
        // There is no official shortcut to this page, but almost every phone has this one.
        Intent direct = new Intent("android.settings.TETHER_SETTINGS");
        Intent classic = new Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings");
        if (!open(direct) && !open(classic)) open(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
    }

    int dp(float value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, activity.getResources().getDisplayMetrics()));
    }

    /** A scrolling page that stays clear of the status bar, navigation bar and keyboard. */
    LinearLayout page() {
        LinearLayout page = column();
        int side = dp(20);
        page.setPadding(side, dp(12), side, dp(16));
        ScrollView scroll = new ScrollView(activity);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(bg);
        scroll.addView(page, new ViewGroup.LayoutParams(-1, -2));
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(i.left, i.top, i.right, i.bottom);
            } else {
                v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        activity.setContentView(scroll);
        return page;
    }

    LinearLayout column() {
        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    LinearLayout card(LinearLayout parent) {
        LinearLayout view = column();
        view.setPadding(dp(20), dp(16), dp(20), dp(18));
        view.setBackground(shape(card, line));
        add(parent, view, 12);
        return view;
    }

    TextView text(String text, float sp, int color) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextSize(sp);
        view.setTextColor(color);
        view.setLineSpacing(0, 1.1f);
        return view;
    }

    /** Large figures are sized in dp: they are already big and must fit next to the buttons. */
    TextView figure(float dp) {
        TextView view = new TextView(activity);
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, dp);
        view.setTextColor(ink);
        view.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        view.setFontFeatureSettings("tnum");
        view.setIncludeFontPadding(false);
        view.setMaxLines(1);
        return view;
    }

    Button button(String text, float sp, boolean filled) {
        Button view = new Button(activity);
        view.setText(text);
        view.setTextSize(sp);
        view.setAllCaps(false);
        view.setGravity(Gravity.CENTER);
        view.setStateListAnimator(null);
        view.setMinHeight(dp(64));
        view.setPadding(dp(12), dp(10), dp(12), dp(10));
        fill(view, filled);
        return view;
    }

    void fill(Button view, boolean filled) {
        view.setTextColor(filled ? onHot : ink);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33808080),
                shape(filled ? hot : card, filled ? hot : dim), null));
    }

    private GradientDrawable shape(int color, int border) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(18));
        shape.setStroke(dp(1.5f), border);
        return shape;
    }

    void add(LinearLayout parent, View child, int topDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(topDp);
        parent.addView(child, params);
    }
}
