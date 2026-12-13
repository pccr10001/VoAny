package li.power.app.voany;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;
import com.google.android.material.card.MaterialCardView;
import org.voany.lib.VoAnyState;
import java.util.*;

/** Ergonomic Material 3 DialPad with Recent Calls strip, contact matching, and circular T9 keypad. */
final class DialPadTab {
    interface Host {
        void onPlaceCall(String number);
        void onOpenChat(String number);
        void onOpenSettings();
    }

    private final Context ctx;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinearLayout root;
    private final LinearLayout recentsRow;
    private final HorizontalScrollView recentsScroll;
    private final TextView matchedContact, statusHint;
    private final EditText input;
    private final ImageView callBtn, msgBtn, delBtn;
    private String digits = "";
    private boolean ready;
    private boolean updatingText;

    DialPadTab(Context context, Host host) {
        this.ctx = context;
        this.host = host;

        root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(8), dp(16), dp(12));

        // Recent calls horizontal quick-redial strip
        recentsScroll = new HorizontalScrollView(ctx);
        recentsScroll.setHorizontalScrollBarEnabled(false);
        recentsScroll.setVisibility(View.GONE);
        recentsRow = new LinearLayout(ctx);
        recentsRow.setOrientation(LinearLayout.HORIZONTAL);
        recentsRow.setGravity(Gravity.CENTER_VERTICAL);
        recentsScroll.addView(recentsRow, new HorizontalScrollView.LayoutParams(-2, -2));
        LinearLayout.LayoutParams recLp = new LinearLayout.LayoutParams(-1, -2);
        recLp.bottomMargin = dp(8);
        root.addView(recentsScroll, recLp);

        // Display area (matched contact name + large tabular phone number)
        LinearLayout displayBox = new LinearLayout(ctx);
        displayBox.setOrientation(LinearLayout.VERTICAL);
        displayBox.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams dispLp = new LinearLayout.LayoutParams(-1, -2);
        dispLp.topMargin = dp(4);
        dispLp.bottomMargin = dp(10);
        root.addView(displayBox, dispLp);

        matchedContact = UiKit.text(ctx, "", 13, R.color.voany_primary, true);
        matchedContact.setGravity(Gravity.CENTER);
        matchedContact.setVisibility(View.INVISIBLE);
        displayBox.addView(matchedContact, new LinearLayout.LayoutParams(-1, dp(22)));

        input = new EditText(ctx);
        input.setInputType(InputType.TYPE_CLASS_PHONE);
        input.setSingleLine(true);
        input.setShowSoftInputOnFocus(false);
        input.setBackground(null);
        input.setHint("Enter number");
        input.setHintTextColor(UiKit.color(ctx, R.color.voany_muted));
        input.setTextColor(UiKit.color(ctx, R.color.voany_ink));
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 32);
        input.setFontFeatureSettings("tnum");
        input.setGravity(Gravity.CENTER);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(22)});
        input.setPadding(dp(8), dp(6), dp(8), dp(6));
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (updatingText) return;
                digits = s.toString();
                updateNumberActions();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        displayBox.addView(input, new LinearLayout.LayoutParams(-1, dp(64)));

        statusHint = UiKit.text(ctx, "", 12, R.color.voany_muted, false);
        statusHint.setGravity(Gravity.CENTER);
        statusHint.setOnClickListener(v -> host.onOpenSettings());
        displayBox.addView(statusHint, new LinearLayout.LayoutParams(-1, -2));

        // 4x3 circular/pill Material 3 T9 keypad
        LinearLayout keypad = new LinearLayout(ctx);
        keypad.setOrientation(LinearLayout.VERTICAL);
        keypad.setGravity(Gravity.CENTER);
        root.addView(keypad, new LinearLayout.LayoutParams(-1, 0, 1f));

        String[] keys = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#"};
        String[] letters = {"", "ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ", "", "+", ""};
        for (int row = 0; row < 4; row++) {
            LinearLayout line = new LinearLayout(ctx);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(Gravity.CENTER);
            keypad.addView(line, new LinearLayout.LayoutParams(-1, 0, 1f));
            for (int col = 0; col < 3; col++) {
                int idx = row * 3 + col;
                final String key = keys[idx];
                LinearLayout tile = new LinearLayout(ctx);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setGravity(Gravity.CENTER);
                tile.setClickable(true);
                tile.setFocusable(true);
                tile.setContentDescription(key);
                tile.setBackground(UiKit.ripplePill(
                        UiKit.color(ctx, R.color.voany_surface),
                        0x220F766E, dp(24)));
                LinearLayout.LayoutParams kp = new LinearLayout.LayoutParams(0, -1, 1f);
                kp.setMargins(dp(6), dp(5), dp(6), dp(5));
                line.addView(tile, kp);

                TextView d = UiKit.text(ctx, key, 26, R.color.voany_ink, false);
                d.setGravity(Gravity.CENTER);
                d.setIncludeFontPadding(false);
                tile.addView(d, new LinearLayout.LayoutParams(-2, -2));

                if (!letters[idx].isEmpty()) {
                    TextView l = UiKit.text(ctx, letters[idx], 10, R.color.voany_muted, true);
                    l.setLetterSpacing(0.18f);
                    l.setGravity(Gravity.CENTER);
                    tile.addView(l, new LinearLayout.LayoutParams(-2, -2));
                }

                tile.setOnClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    insertDigit(key);
                });
                if ("0".equals(key)) {
                    tile.setOnLongClickListener(v -> {
                        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                        insertDigit("+");
                        return true;
                    });
                }
            }
        }

        // Bottom action bar: Message | Call FAB | Backspace
        LinearLayout actions = new LinearLayout(ctx);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER);
        actions.setPadding(0, dp(12), 0, dp(4));
        root.addView(actions, new LinearLayout.LayoutParams(-1, -2));

        msgBtn = new ImageView(ctx);
        msgBtn.setImageResource(R.drawable.ic_messages);
        msgBtn.setImageTintList(ColorStateList.valueOf(UiKit.color(ctx, R.color.voany_primary)));
        msgBtn.setPadding(dp(14), dp(14), dp(14), dp(14));
        msgBtn.setBackground(UiKit.rippleCircle(UiKit.color(ctx, R.color.voany_surface_subtle), 0x330F766E));
        msgBtn.setContentDescription("Send IMS message");
        msgBtn.setOnClickListener(v -> {
            if (!digits.trim().isEmpty()) host.onOpenChat(digits.trim());
        });
        actions.addView(msgBtn, new LinearLayout.LayoutParams(dp(52), dp(52)));

        actions.addView(new Space(ctx), new LinearLayout.LayoutParams(dp(28), 1));

        callBtn = new ImageView(ctx);
        callBtn.setImageResource(R.drawable.ic_call);
        callBtn.setImageTintList(ColorStateList.valueOf(Color.WHITE));
        callBtn.setPadding(dp(20), dp(20), dp(20), dp(20));
        callBtn.setBackground(UiKit.rippleCircle(UiKit.color(ctx, R.color.voany_call_accept), 0x55FFFFFF));
        callBtn.setElevation(dp(4));
        callBtn.setContentDescription("Call");
        callBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            host.onPlaceCall(digits.trim());
        });
        actions.addView(callBtn, new LinearLayout.LayoutParams(dp(68), dp(68)));

        actions.addView(new Space(ctx), new LinearLayout.LayoutParams(dp(28), 1));

        delBtn = new ImageView(ctx);
        delBtn.setImageResource(R.drawable.ic_backspace);
        delBtn.setImageTintList(ColorStateList.valueOf(UiKit.color(ctx, R.color.voany_ink)));
        delBtn.setPadding(dp(14), dp(14), dp(14), dp(14));
        delBtn.setBackground(UiKit.rippleCircle(UiKit.color(ctx, R.color.voany_surface_subtle), 0x33000000));
        delBtn.setContentDescription("Delete last digit");
        delBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            deleteBeforeCursor();
        });
        delBtn.setOnLongClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            setNumber("");
            return true;
        });
        actions.addView(delBtn, new LinearLayout.LayoutParams(dp(52), dp(52)));

        updateNumberActions();
        refreshRecents();
    }

    View view() { return root; }

    String currentNumber() { return digits; }

    void setNumber(String value) {
        digits = value == null ? "" : value;
        updatingText = true;
        input.setText(digits);
        input.setSelection(digits.length());
        updatingText = false;
        updateNumberActions();
    }

    private void insertDigit(String ch) {
        if (digits.length() >= 22) return;
        int start = Math.max(0, input.getSelectionStart());
        int end = Math.max(0, input.getSelectionEnd());
        if (start > end) { int t = start; start = end; end = t; }
        if (start > digits.length()) start = digits.length();
        if (end > digits.length()) end = digits.length();
        String next = digits.substring(0, start) + ch + digits.substring(end);
        if (next.length() > 22) return;
        digits = next;
        updatingText = true;
        input.setText(digits);
        input.setSelection(Math.min(digits.length(), start + ch.length()));
        updatingText = false;
        updateNumberActions();
    }

    private void deleteBeforeCursor() {
        if (digits.isEmpty()) return;
        int start = Math.max(0, input.getSelectionStart());
        int end = Math.max(0, input.getSelectionEnd());
        if (start > end) { int t = start; start = end; end = t; }
        String next;
        int cursor;
        if (start != end && end <= digits.length()) {
            next = digits.substring(0, start) + digits.substring(end);
            cursor = start;
        } else if (start > 0 && start <= digits.length()) {
            next = digits.substring(0, start - 1) + digits.substring(start);
            cursor = start - 1;
        } else {
            next = digits.substring(0, digits.length() - 1);
            cursor = next.length();
        }
        digits = next;
        updatingText = true;
        input.setText(digits);
        input.setSelection(Math.min(digits.length(), cursor));
        updatingText = false;
        updateNumberActions();
    }

    private void updateNumberActions() {
        boolean hasDigits = !digits.trim().isEmpty();
        delBtn.setAlpha(hasDigits ? 1f : 0.35f);
        delBtn.setEnabled(hasDigits);
        msgBtn.setAlpha(hasDigits ? 1f : 0.35f);
        msgBtn.setEnabled(hasDigits);

        if (digits.trim().length() >= 3) {
            final String q = digits.trim();
            new Thread(() -> {
                String name = ContactLookup.resolve(ctx, q);
                main.post(() -> {
                    if (!q.equals(digits.trim())) return;
                    if (name != null && !name.isEmpty()) {
                        matchedContact.setText(name);
                        matchedContact.setVisibility(View.VISIBLE);
                    } else {
                        matchedContact.setVisibility(View.INVISIBLE);
                    }
                });
            }, "voany-lookup").start();
        } else {
            matchedContact.setVisibility(View.INVISIBLE);
        }
    }

    void bindState(VoAnyState state) {
        ready = state != null && state.readyForCalls() && TelecomBridge.enabled();
        callBtn.setAlpha(ready ? 1f : 0.55f);
        if (state == null) return;
        if (ready) {
            String mode = TelecomBridge.usingSystemCalling() ? "System Phone UI" : "In-App Call UI";
            statusHint.setText(mode + (state.activePathLabel.isEmpty() ? "" : " · " + state.activePathLabel));
            statusHint.setTextColor(UiKit.color(ctx, R.color.voany_muted));
        } else if (state.pathChanging) {
            statusHint.setText("Migrating network (MOBIKE) — calls resume shortly");
            statusHint.setTextColor(UiKit.color(ctx, R.color.voany_warn));
        } else {
            statusHint.setText(state.message + " · Tap to open Settings");
            statusHint.setTextColor(UiKit.color(ctx,
                    state.isConnectingOrTransitioning() ? R.color.voany_warn : R.color.voany_muted));
        }
    }

    void refreshRecents() {
        new Thread(() -> {
            List<CallLogStore.Entry> entries = CallLogStore.get(ctx).recent(8);
            main.post(() -> {
                recentsRow.removeAllViews();
                if (entries.isEmpty()) {
                    recentsScroll.setVisibility(View.GONE);
                    return;
                }
                recentsScroll.setVisibility(View.VISIBLE);
                for (CallLogStore.Entry e : entries) {
                    MaterialCardView chip = UiKit.card(ctx);
                    chip.setRadius(dp(14));
                    LinearLayout inner = UiKit.cardContent(ctx, chip, 12, 7);
                    String title = !e.name.isEmpty() ? e.name : e.number;
                    String prefix = e.direction == CallLogStore.DIR_OUTGOING ? "↗ "
                            : e.direction == CallLogStore.DIR_MISSED ? "↙ Missed · " : "↙ ";
                    TextView t1 = UiKit.text(ctx, prefix + title, 12,
                            e.direction == CallLogStore.DIR_MISSED ? R.color.voany_err : R.color.voany_ink, true);
                    t1.setMaxLines(1);
                    inner.addView(t1);
                    String sub = UiKit.formatShortTime(ctx, e.startedAt)
                            + (e.durationSec > 0 ? " · " + UiKit.formatDuration(e.durationSec) : "");
                    TextView t2 = UiKit.text(ctx, sub, 11, R.color.voany_muted, false);
                    inner.addView(t2);
                    chip.setOnClickListener(v -> setNumber(e.number));
                    chip.setOnLongClickListener(v -> {
                        setNumber(e.number);
                        host.onPlaceCall(e.number);
                        return true;
                    });
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                    lp.rightMargin = dp(8);
                    recentsRow.addView(chip, lp);
                }
            });
        }, "voany-recents").start();
    }

    private int dp(int n) { return UiKit.dp(ctx, n); }
}
