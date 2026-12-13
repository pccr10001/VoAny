package li.power.app.voany;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.format.DateFormat;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.content.ContextCompat;
import com.google.android.material.card.MaterialCardView;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/** Shared Material 3 styling helpers for VoAnyApp. */
final class UiKit {
    private static final int[] AVATAR_COLORS = {
            0xFF0F766E, 0xFF0369A1, 0xFF4338CA, 0xFF047857,
            0xFF6D28D9, 0xFFB45309, 0xFF0E7490, 0xFF1D4ED8
    };

    static int dp(Context ctx, int value) {
        return Math.round(ctx.getResources().getDisplayMetrics().density * value);
    }

    static int color(Context ctx, int resId) {
        return ContextCompat.getColor(ctx, resId);
    }

    static GradientDrawable pill(int fillColor, int strokeColor, int strokePx, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(radiusPx);
        if (strokePx > 0) d.setStroke(strokePx, strokeColor);
        return d;
    }

    static GradientDrawable circle(int fillColor) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(fillColor);
        return d;
    }

    static RippleDrawable ripplePill(int fillColor, int rippleColor, float radiusPx) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor),
                pill(fillColor, 0, 0, radiusPx),
                pill(Color.WHITE, 0, 0, radiusPx));
    }

    static RippleDrawable rippleCircle(int fillColor, int rippleColor) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor),
                circle(fillColor),
                circle(Color.WHITE));
    }

    static MaterialCardView card(Context ctx) {
        MaterialCardView card = new MaterialCardView(ctx);
        card.setRadius(dp(ctx, 20));
        card.setCardElevation(0);
        card.setStrokeWidth(dp(ctx, 1));
        card.setStrokeColor(color(ctx, R.color.voany_outline));
        card.setCardBackgroundColor(color(ctx, R.color.voany_surface));
        return card;
    }

    static LinearLayout cardContent(Context ctx, MaterialCardView card, int padH, int padV) {
        LinearLayout inner = new LinearLayout(ctx);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setPadding(dp(ctx, padH), dp(ctx, padV), dp(ctx, padH), dp(ctx, padV));
        card.addView(inner, new MaterialCardView.LayoutParams(-1, -2));
        return inner;
    }

    static TextView text(Context ctx, String s, float sp, int colorRes, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color(ctx, colorRes));
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    static TextView sectionTitle(Context ctx, String title) {
        TextView tv = text(ctx, title, 12, R.color.voany_muted, true);
        tv.setLetterSpacing(0.08f);
        tv.setAllCaps(true);
        return tv;
    }

    static TextView avatar(Context ctx, String label, int sizeDp) {
        String initial = "#";
        if (label != null && !label.trim().isEmpty()) {
            String t = label.trim();
            char ch = t.charAt(0);
            if (Character.isLetterOrDigit(ch)) {
                initial = String.valueOf(Character.toUpperCase(ch));
            } else if (t.length() > 1) {
                initial = String.valueOf(Character.toUpperCase(t.charAt(1)));
            }
        }
        int bg = AVATAR_COLORS[Math.abs((label == null ? "" : label).hashCode()) % AVATAR_COLORS.length];
        TextView v = new TextView(ctx);
        v.setText(initial);
        v.setTextColor(Color.WHITE);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeDp >= 56 ? 24 : 16);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setGravity(Gravity.CENTER);
        v.setBackground(circle(bg));
        return v;
    }

    static void styleBadge(Context ctx, TextView badge, String label, int textColorRes, int bgColorRes, boolean withDot) {
        int fg = color(ctx, textColorRes);
        int bg = color(ctx, bgColorRes);
        badge.setText(label);
        badge.setTextColor(fg);
        badge.setBackground(pill(bg, 0, 0, dp(ctx, 999)));
        badge.setPadding(dp(ctx, 10), dp(ctx, 5), dp(ctx, 12), dp(ctx, 5));
        if (withDot) {
            GradientDrawable dot = circle(fg);
            dot.setSize(dp(ctx, 8), dp(ctx, 8));
            badge.setCompoundDrawablesWithIntrinsicBounds(dot, null, null, null);
            badge.setCompoundDrawablePadding(dp(ctx, 6));
        } else {
            badge.setCompoundDrawablesWithIntrinsicBounds(null, null, null, null);
        }
    }

    static String formatShortTime(Context ctx, long millis) {
        if (millis <= 0) return "";
        Calendar now = Calendar.getInstance();
        Calendar then = Calendar.getInstance();
        then.setTimeInMillis(millis);
        if (now.get(Calendar.YEAR) == then.get(Calendar.YEAR)
                && now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)) {
            return DateFormat.getTimeFormat(ctx).format(new Date(millis));
        }
        return DateFormat.getDateFormat(ctx).format(new Date(millis));
    }

    static String formatDuration(int seconds) {
        if (seconds < 0) seconds = 0;
        int h = seconds / 3600;
        int m = (seconds % 3600) / 60;
        int s = seconds % 60;
        return h > 0
                ? String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
                : String.format(Locale.ROOT, "%02d:%02d", m, s);
    }

    static View divider(Context ctx) {
        View v = new View(ctx);
        v.setBackgroundColor(color(ctx, R.color.voany_outline));
        return v;
    }

    private UiKit() {}
}
