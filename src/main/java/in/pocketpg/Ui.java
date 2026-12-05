package in.pocketpg;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Programmatic view helpers; the whole UI is built in code, no XML layouts. */
final class Ui {
    static final int BG = 0xFF0B1220;
    static final int CARD = 0xFF131C2B;
    static final int TEXT = 0xFFE8EEF7;
    static final int MUTED = 0xFF8FA3BF;
    static final int ACCENT = 0xFF3BC9F5;
    static final int OK = 0xFF3DDC97;
    static final int WARN = 0xFFFFB020;
    static final int BAD = 0xFFFF6B6B;

    private Ui() {}

    static int dp(Context c, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics());
    }

    static TextView text(Context c, String s, float size, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setLineSpacing(dp(c, 3), 1f);
        return t;
    }

    static TextView heading(Context c, String s) {
        TextView t = text(c, s, 15, TEXT);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(c, 14), 0, dp(c, 6));
        return t;
    }

    static TextView body(Context c, String s) {
        TextView t = text(c, s, 13, MUTED);
        t.setPadding(0, dp(c, 2), 0, dp(c, 8));
        return t;
    }

    static LinearLayout card(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(c, 14));
        bg.setStroke(1, 0xFF22314A);
        l.setBackground(bg);
        int p = dp(c, 14);
        l.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(c, 12);
        l.setLayoutParams(lp);
        return l;
    }

    static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    static Button button(Context c, String label, View.OnClickListener onClick) {
        Button b = new Button(c);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(Color.WHITE);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1E3752);
        bg.setCornerRadius(dp(c, 10));
        b.setBackground(bg);
        b.setPadding(dp(c, 14), dp(c, 8), dp(c, 14), dp(c, 8));
        b.setOnClickListener(onClick);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        // Weighted, but never zero-width: these buttons are used both inside a
        // horizontal row and directly in a vertical card, and a width of 0 with
        // a weight is invisible in the latter.
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = dp(c, 8);
        lp.bottomMargin = dp(c, 4);
        b.setLayoutParams(lp);
        return b;
    }

    static TextView kv(Context c, String key, String value, int valueColor) {
        TextView t = text(c, key + "  " + value, 13, valueColor);
        t.setPadding(0, dp(c, 3), 0, dp(c, 3));
        return t;
    }

    static int stateColor(boolean ok) { return ok ? OK : BAD; }

    static int stateColor(boolean ok, boolean unknown) {
        return unknown ? WARN : ok ? OK : BAD;
    }
}
