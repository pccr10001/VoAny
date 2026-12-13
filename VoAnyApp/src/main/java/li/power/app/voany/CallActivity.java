package li.power.app.voany;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.*;
import android.telecom.Connection;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import org.voany.lib.VoAny;
import org.voany.lib.VoAnyState;
import java.util.List;

/**
 * Modern dark-mode in-call UI for self-managed VoAny calls.
 * Supports Mute, collapsible RFC 4733 DTMF Keypad (with local tone feedback),
 * Audio Route picker (Earpiece/Speaker/Bluetooth/Headset), Hold/Resume, and live MOBIKE status.
 */
public final class CallActivity extends AppCompatActivity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final StringBuilder dtmfHistory = new StringBuilder();
    private TextView avatarView, nameView, numberView, statusView, timerView, networkChip, dtmfBar;
    private LinearLayout identityBox, controlsRow, dtmfPanel, incomingRow, ongoingRow;
    private LinearLayout muteBtn, keypadBtn, routeBtn, holdBtn;
    private ImageView muteIcon, keypadIcon, routeIcon, holdIcon;
    private TextView muteLabel, keypadLabel, routeLabel, holdLabel;
    private ToneGenerator toneGenerator;
    private VoAnyConnection displayedCall;
    private String requestedAnswer;
    private boolean keypadOpen;
    private boolean closeScheduled;

    private final Runnable callObserver = this::render;
    private final VoAny.StateListener voAnyObserver = state -> renderNetwork(state);
    private final Runnable timerTick = new Runnable() {
        @Override public void run() {
            VoAnyConnection call = displayedCall;
            if (call != null && (call.getState() == Connection.STATE_ACTIVE || call.getState() == Connection.STATE_HOLDING)
                    && call.connectedElapsedMs > 0) {
                int sec = (int) Math.max(0, (SystemClock.elapsedRealtime() - call.connectedElapsedMs) / 1000L);
                timerView.setText(UiKit.formatDuration(sec));
                timerView.setVisibility(View.VISIBLE);
                handler.postDelayed(this, 1000);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setDecorFitsSystemWindows(false);

        try {
            toneGenerator = new ToneGenerator(AudioManager.STREAM_DTMF, 70);
        } catch (RuntimeException ignored) {
            toneGenerator = null;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setBackground(new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF0A1D1A, 0xFF071110, 0xFF050A0A}));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(bars.left + dp(20), bars.top + dp(20), bars.right + dp(20), bars.bottom + dp(24));
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        root.requestApplyInsets();

        // Top network / MOBIKE status chip
        networkChip = new TextView(this);
        networkChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        networkChip.setTextColor(0xFF99F6E4);
        networkChip.setBackground(UiKit.pill(0x262DD4BF, 0x442DD4BF, dp(1), dp(999)));
        networkChip.setPadding(dp(14), dp(6), dp(14), dp(6));
        root.addView(networkChip, new LinearLayout.LayoutParams(-2, -2));

        // Caller identity section
        identityBox = new LinearLayout(this);
        identityBox.setOrientation(LinearLayout.VERTICAL);
        identityBox.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams idParams = new LinearLayout.LayoutParams(-1, 0, 1f);
        idParams.topMargin = dp(20);
        root.addView(identityBox, idParams);

        avatarView = new TextView(this);
        avatarView.setTextColor(Color.WHITE);
        avatarView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34);
        avatarView.setTypeface(Typeface.DEFAULT_BOLD);
        avatarView.setGravity(Gravity.CENTER);
        avatarView.setBackground(UiKit.circle(0xFF0F766E));
        identityBox.addView(avatarView, new LinearLayout.LayoutParams(dp(88), dp(88)));

        nameView = new TextView(this);
        nameView.setTextColor(Color.WHITE);
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        nameView.setTypeface(Typeface.DEFAULT_BOLD);
        nameView.setGravity(Gravity.CENTER);
        nameView.setMaxLines(2);
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(-1, -2);
        nameLp.topMargin = dp(16);
        identityBox.addView(nameView, nameLp);

        numberView = new TextView(this);
        numberView.setTextColor(0xFFA7BDB8);
        numberView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        numberView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams numLp = new LinearLayout.LayoutParams(-1, -2);
        numLp.topMargin = dp(4);
        identityBox.addView(numberView, numLp);

        statusView = new TextView(this);
        statusView.setTextColor(0xFF5EEAD4);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        statusView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(-1, -2);
        stLp.topMargin = dp(10);
        identityBox.addView(statusView, stLp);

        timerView = new TextView(this);
        timerView.setTextColor(Color.WHITE);
        timerView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        timerView.setFontFeatureSettings("tnum");
        timerView.setGravity(Gravity.CENTER);
        timerView.setVisibility(View.GONE);
        LinearLayout.LayoutParams tmLp = new LinearLayout.LayoutParams(-1, -2);
        tmLp.topMargin = dp(4);
        identityBox.addView(timerView, tmLp);

        // Collapsible RFC 4733 DTMF keypad panel
        dtmfPanel = buildDtmfPanel();
        dtmfPanel.setVisibility(View.GONE);
        LinearLayout.LayoutParams dtmfLp = new LinearLayout.LayoutParams(-1, 0, 1.4f);
        dtmfLp.topMargin = dp(8);
        dtmfLp.bottomMargin = dp(12);
        root.addView(dtmfPanel, dtmfLp);

        // In-call action controls (Mute, Keypad, Speaker/Route, Hold)
        controlsRow = new LinearLayout(this);
        controlsRow.setOrientation(LinearLayout.HORIZONTAL);
        controlsRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams ctrlLp = new LinearLayout.LayoutParams(-1, -2);
        ctrlLp.bottomMargin = dp(24);
        root.addView(controlsRow, ctrlLp);

        muteBtn = buildControlTile(R.drawable.ic_mic, "Mute", () -> {
            VoAnyConnection c = activeCall();
            if (c != null) c.toggleMute();
        });
        muteIcon = (ImageView) muteBtn.getChildAt(0);
        muteLabel = (TextView) muteBtn.getChildAt(1);
        controlsRow.addView(muteBtn, new LinearLayout.LayoutParams(0, -2, 1f));

        keypadBtn = buildControlTile(R.drawable.ic_dialpad, "Keypad", () -> {
            if (activeCall() == null) return;
            keypadOpen = !keypadOpen;
            render();
        });
        keypadIcon = (ImageView) keypadBtn.getChildAt(0);
        keypadLabel = (TextView) keypadBtn.getChildAt(1);
        controlsRow.addView(keypadBtn, new LinearLayout.LayoutParams(0, -2, 1f));

        routeBtn = buildControlTile(R.drawable.ic_speaker, "Speaker", this::onRouteClicked);
        routeIcon = (ImageView) routeBtn.getChildAt(0);
        routeLabel = (TextView) routeBtn.getChildAt(1);
        controlsRow.addView(routeBtn, new LinearLayout.LayoutParams(0, -2, 1f));

        holdBtn = buildControlTile(R.drawable.ic_pause, "Hold", () -> {
            VoAnyConnection c = activeCall();
            if (c == null) return;
            if (c.getState() == Connection.STATE_HOLDING) c.onUnhold();
            else if (c.getState() == Connection.STATE_ACTIVE) c.onHold();
        });
        holdIcon = (ImageView) holdBtn.getChildAt(0);
        holdLabel = (TextView) holdBtn.getChildAt(1);
        controlsRow.addView(holdBtn, new LinearLayout.LayoutParams(0, -2, 1f));

        // Incoming call action row (Decline + Answer)
        incomingRow = new LinearLayout(this);
        incomingRow.setOrientation(LinearLayout.HORIZONTAL);
        incomingRow.setGravity(Gravity.CENTER);
        incomingRow.setVisibility(View.GONE);
        root.addView(incomingRow, new LinearLayout.LayoutParams(-1, -2));

        incomingRow.addView(buildCircleAction(R.drawable.ic_call_end, "Decline", 0xFFDC2626, () -> {
            VoAnyConnection c = activeCall();
            if (c != null) c.onReject(); else finish();
        }));
        incomingRow.addView(new Space(this), new LinearLayout.LayoutParams(dp(64), 1));
        incomingRow.addView(buildCircleAction(R.drawable.ic_call, "Answer", 0xFF16A34A, () -> answer(activeCall())));

        // Ongoing call action row (Hang up)
        ongoingRow = new LinearLayout(this);
        ongoingRow.setOrientation(LinearLayout.HORIZONTAL);
        ongoingRow.setGravity(Gravity.CENTER);
        root.addView(ongoingRow, new LinearLayout.LayoutParams(-1, -2));

        ongoingRow.addView(buildCircleAction(R.drawable.ic_call_end, "End call", 0xFFDC2626, () -> {
            VoAnyConnection c = activeCall();
            if (c != null) c.onDisconnect(); else finish();
        }));

        VoAny.addListener(voAnyObserver);
        renderNetwork(VoAny.state());
        handleIntent(getIntent());
    }

    private LinearLayout buildDtmfPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER);

        // Entered DTMF digits readout bar
        dtmfBar = new TextView(this);
        dtmfBar.setTextColor(Color.WHITE);
        dtmfBar.setHint("Tap digits to send DTMF");
        dtmfBar.setHintTextColor(0x66A7BDB8);
        dtmfBar.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        dtmfBar.setFontFeatureSettings("tnum");
        dtmfBar.setSingleLine(true);
        dtmfBar.setEllipsize(android.text.TextUtils.TruncateAt.START);
        dtmfBar.setGravity(Gravity.CENTER);
        dtmfBar.setBackground(UiKit.pill(0x18FFFFFF, 0x2AFFFFFF, dp(1), dp(14)));
        dtmfBar.setPadding(dp(16), dp(8), dp(16), dp(8));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(-1, dp(46));
        barLp.bottomMargin = dp(10);
        panel.addView(dtmfBar, barLp);

        // 4x3 dark-glass DTMF keypad
        String[] keys = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#"};
        String[] letters = {"", "ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ", "", "+", ""};
        for (int row = 0; row < 4; row++) {
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(Gravity.CENTER);
            panel.addView(line, new LinearLayout.LayoutParams(-1, 0, 1f));
            for (int col = 0; col < 3; col++) {
                int idx = row * 3 + col;
                final char digit = keys[idx].charAt(0);
                LinearLayout tile = new LinearLayout(this);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setGravity(Gravity.CENTER);
                tile.setClickable(true);
                tile.setFocusable(true);
                tile.setContentDescription("DTMF " + keys[idx]);
                tile.setBackground(UiKit.ripplePill(0x1EFFFFFF, 0x552DD4BF, dp(20)));
                LinearLayout.LayoutParams kp = new LinearLayout.LayoutParams(0, -1, 1f);
                kp.setMargins(dp(5), dp(4), dp(5), dp(4));
                line.addView(tile, kp);

                TextView d = new TextView(this);
                d.setText(keys[idx]);
                d.setTextColor(Color.WHITE);
                d.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
                d.setIncludeFontPadding(false);
                d.setGravity(Gravity.CENTER);
                tile.addView(d, new LinearLayout.LayoutParams(-2, -2));

                if (!letters[idx].isEmpty()) {
                    TextView l = new TextView(this);
                    l.setText(letters[idx]);
                    l.setTextColor(0x99D1DFDC);
                    l.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
                    l.setLetterSpacing(0.16f);
                    l.setGravity(Gravity.CENTER);
                    tile.addView(l, new LinearLayout.LayoutParams(-2, -2));
                }

                tile.setOnClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    sendDtmfDigit(digit);
                });
            }
        }
        return panel;
    }

    private void sendDtmfDigit(char digit) {
        VoAnyConnection call = activeCall();
        if (call == null) return;
        call.onPlayDtmfTone(digit);
        dtmfHistory.append(digit);
        if (dtmfHistory.length() > 32) dtmfHistory.delete(0, dtmfHistory.length() - 32);
        dtmfBar.setText(dtmfHistory.toString());
        playLocalDtmfTone(digit);
    }

    private void playLocalDtmfTone(char digit) {
        ToneGenerator tg = toneGenerator;
        if (tg == null) return;
        int tone;
        switch (digit) {
            case '0': tone = ToneGenerator.TONE_DTMF_0; break;
            case '1': tone = ToneGenerator.TONE_DTMF_1; break;
            case '2': tone = ToneGenerator.TONE_DTMF_2; break;
            case '3': tone = ToneGenerator.TONE_DTMF_3; break;
            case '4': tone = ToneGenerator.TONE_DTMF_4; break;
            case '5': tone = ToneGenerator.TONE_DTMF_5; break;
            case '6': tone = ToneGenerator.TONE_DTMF_6; break;
            case '7': tone = ToneGenerator.TONE_DTMF_7; break;
            case '8': tone = ToneGenerator.TONE_DTMF_8; break;
            case '9': tone = ToneGenerator.TONE_DTMF_9; break;
            case '*': tone = ToneGenerator.TONE_DTMF_S; break;
            case '#': tone = ToneGenerator.TONE_DTMF_P; break;
            default: return;
        }
        try {
            tg.startTone(tone, 140);
        } catch (RuntimeException ignored) {}
    }

    private LinearLayout buildControlTile(int iconRes, String label, Runnable action) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setClickable(true);
        tile.setFocusable(true);
        tile.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            action.run();
        });

        ImageView icon = new ImageView(this);
        icon.setImageResource(iconRes);
        icon.setImageTintList(ColorStateList.valueOf(Color.WHITE));
        icon.setPadding(dp(16), dp(16), dp(16), dp(16));
        icon.setBackground(UiKit.rippleCircle(0x24FFFFFF, 0x55FFFFFF));
        tile.addView(icon, new LinearLayout.LayoutParams(dp(58), dp(58)));

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(0xFFD1DFDC);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setGravity(Gravity.CENTER);
        tv.setMaxLines(1);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = dp(6);
        tile.addView(tv, lp);
        return tile;
    }

    private LinearLayout buildCircleAction(int iconRes, String label, int bgColor, Runnable action) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setGravity(Gravity.CENTER_HORIZONTAL);
        wrap.setClickable(true);
        wrap.setFocusable(true);
        wrap.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            action.run();
        });

        ImageView btn = new ImageView(this);
        btn.setImageResource(iconRes);
        btn.setImageTintList(ColorStateList.valueOf(Color.WHITE));
        btn.setPadding(dp(20), dp(20), dp(20), dp(20));
        btn.setBackground(UiKit.rippleCircle(bgColor, 0x55FFFFFF));
        btn.setElevation(dp(6));
        wrap.addView(btn, new LinearLayout.LayoutParams(dp(68), dp(68)));

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(0xFFD1DFDC);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = dp(6);
        wrap.addView(tv, lp);
        return wrap;
    }

    private void onRouteClicked() {
        VoAnyConnection call = activeCall();
        if (call == null) return;
        List<VoAnyConnection.AudioOption> options = call.availableAudioOptions();
        if (options.size() <= 2) {
            call.toggleSpeaker();
            return;
        }
        String[] labels = new String[options.size()];
        for (int i = 0; i < options.size(); i++) {
            VoAnyConnection.AudioOption o = options.get(i);
            labels[i] = o.label + (o.routeType == call.activeRoute ? "  (Active)" : "");
        }
        new AlertDialog.Builder(this)
                .setTitle("Audio output")
                .setItems(labels, (d, which) -> call.selectAudioOption(options.get(which)))
                .show();
    }

    private VoAnyConnection activeCall() {
        return displayedCall == TelecomBridge.connection
                && displayedCall != null
                && displayedCall.getState() != Connection.STATE_DISCONNECTED
                ? displayedCall : null;
    }

    private void answer(VoAnyConnection call) {
        if (call == null || call.getState() != Connection.STATE_RINGING) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestedAnswer = call.token;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 30);
            return;
        }
        call.onAnswer();
    }

    private void bindCall(VoAnyConnection next) {
        if (displayedCall == next) {
            render();
            return;
        }
        if (displayedCall != null) displayedCall.removeListener(callObserver);
        displayedCall = next;
        closeScheduled = false;
        keypadOpen = false;
        dtmfHistory.setLength(0);
        if (dtmfBar != null) dtmfBar.setText("");
        if (displayedCall != null) displayedCall.addListener(callObserver);
        render();
    }

    private void renderNetwork(VoAnyState state) {
        if (state == null) return;
        if (state.pathChanging) {
            networkChip.setText("MOBIKE migrating network...");
            networkChip.setTextColor(0xFFFDE68A);
            networkChip.setBackground(UiKit.pill(0x33F59E0B, 0x66F59E0B, dp(1), dp(999)));
        } else {
            String path = state.activePathLabel.isEmpty() ? "VoAny IMS" : "VoAny IMS · " + state.activePathLabel;
            networkChip.setText(path);
            networkChip.setTextColor(0xFF99F6E4);
            networkChip.setBackground(UiKit.pill(0x262DD4BF, 0x442DD4BF, dp(1), dp(999)));
        }
    }

    private void render() {
        handler.removeCallbacks(timerTick);
        VoAnyConnection call = displayedCall;
        if (call == null) {
            nameView.setText("Call unavailable");
            numberView.setText("");
            statusView.setText("");
            avatarView.setText("?");
            keypadOpen = false;
            updateKeypadLayout(false);
            incomingRow.setVisibility(View.GONE);
            ongoingRow.setVisibility(View.VISIBLE);
            setTileEnabled(muteBtn, false);
            setTileEnabled(keypadBtn, false);
            setTileEnabled(routeBtn, false);
            setTileEnabled(holdBtn, false);
            return;
        }

        String addr = call.getAddress() == null ? "Private number" : call.getAddress().getSchemeSpecificPart();
        boolean hasName = call.displayName != null && !call.displayName.isEmpty();
        String primary = hasName ? call.displayName : addr;
        nameView.setText(primary);
        numberView.setText(hasName ? addr : "");
        numberView.setVisibility(hasName && !keypadOpen ? View.VISIBLE : View.GONE);
        String initial = "#";
        if (!primary.isEmpty() && Character.isLetterOrDigit(primary.charAt(0))) {
            initial = String.valueOf(Character.toUpperCase(primary.charAt(0)));
        }
        avatarView.setText(initial);

        int st = call.getState();
        boolean ended = st == Connection.STATE_DISCONNECTED;
        boolean ringing = st == Connection.STATE_RINGING;
        boolean active = st == Connection.STATE_ACTIVE;
        boolean holding = st == Connection.STATE_HOLDING;

        if (ended) {
            keypadOpen = false;
            statusView.setText(call.endReason == null ? "Call ended" : call.endReason);
            statusView.setTextColor(0xFFFCA5A5);
            if (!closeScheduled) {
                closeScheduled = true;
                handler.postDelayed(() -> {
                    if (!isFinishing() && !isDestroyed()) finish();
                }, 1400);
            }
        } else {
            statusView.setTextColor(holding ? 0xFFFDE68A : 0xFF5EEAD4);
            statusView.setText(stateLabel(call, st));
        }

        if ((active || holding) && call.connectedElapsedMs > 0) {
            handler.post(timerTick);
        } else if (!ended) {
            timerView.setVisibility(View.GONE);
        }

        boolean showKeypad = keypadOpen && !ended && !ringing;
        updateKeypadLayout(showKeypad);

        incomingRow.setVisibility(!ended && ringing ? View.VISIBLE : View.GONE);
        ongoingRow.setVisibility(ended || !ringing ? View.VISIBLE : View.GONE);

        boolean controlsActive = !ended && call == TelecomBridge.connection;
        boolean dtmfActive = controlsActive && !ringing;
        boolean holdActive = controlsActive && (active || holding);
        setTileEnabled(muteBtn, controlsActive);
        setTileEnabled(keypadBtn, dtmfActive);
        setTileEnabled(routeBtn, controlsActive);
        setTileEnabled(holdBtn, holdActive);

        // Active visual state for Mute
        setTileHighlighted(muteIcon, call.muted, call.muted ? R.drawable.ic_mic_off : R.drawable.ic_mic);
        muteLabel.setText(call.muted ? "Muted" : "Mute");

        // Active visual state for Keypad
        setTileHighlighted(keypadIcon, showKeypad, R.drawable.ic_dialpad);
        keypadLabel.setText(showKeypad ? "Hide" : "Keypad");

        // Active visual state for Audio Route
        boolean highlightedRoute = call.activeRoute == VoAnyConnection.ROUTE_SPEAKER
                || call.activeRoute == VoAnyConnection.ROUTE_BLUETOOTH
                || call.activeRoute == VoAnyConnection.ROUTE_WIRED_HEADSET;
        int rIcon = call.activeRoute == VoAnyConnection.ROUTE_BLUETOOTH ? R.drawable.ic_bluetooth
                : call.activeRoute == VoAnyConnection.ROUTE_WIRED_HEADSET ? R.drawable.ic_headset
                : R.drawable.ic_speaker;
        setTileHighlighted(routeIcon, highlightedRoute, rIcon);
        routeLabel.setText(VoAnyConnection.routeLabel(call.activeRoute));

        // Active visual state for Hold
        setTileHighlighted(holdIcon, holding, R.drawable.ic_pause);
        holdLabel.setText(holding ? "Resume" : "Hold");
    }

    private void updateKeypadLayout(boolean showKeypad) {
        dtmfPanel.setVisibility(showKeypad ? View.VISIBLE : View.GONE);
        avatarView.setVisibility(showKeypad ? View.GONE : View.VISIBLE);
        LinearLayout.LayoutParams idLp = (LinearLayout.LayoutParams) identityBox.getLayoutParams();
        if (showKeypad) {
            idLp.height = LinearLayout.LayoutParams.WRAP_CONTENT;
            idLp.weight = 0f;
            idLp.topMargin = dp(8);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
            ((LinearLayout.LayoutParams) nameView.getLayoutParams()).topMargin = dp(4);
        } else {
            idLp.height = 0;
            idLp.weight = 1f;
            idLp.topMargin = dp(20);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
            ((LinearLayout.LayoutParams) nameView.getLayoutParams()).topMargin = dp(16);
        }
        identityBox.setLayoutParams(idLp);
    }

    private static void setTileEnabled(LinearLayout tile, boolean enabled) {
        tile.setEnabled(enabled);
        tile.setAlpha(enabled ? 1f : 0.38f);
    }

    private static void setTileHighlighted(ImageView icon, boolean highlighted, int iconRes) {
        icon.setImageResource(iconRes);
        if (highlighted) {
            icon.setImageTintList(ColorStateList.valueOf(0xFF0A1D1A));
            icon.setBackground(UiKit.rippleCircle(Color.WHITE, 0x44000000));
        } else {
            icon.setImageTintList(ColorStateList.valueOf(Color.WHITE));
            icon.setBackground(UiKit.rippleCircle(0x24FFFFFF, 0x55FFFFFF));
        }
    }

    private String stateLabel(VoAnyConnection call, int st) {
        if ("Ending call...".equals(call.detailState)) return "Ending call...";
        switch (st) {
            case Connection.STATE_RINGING: return "Incoming VoAny call";
            case Connection.STATE_DIALING:
                return "Ringing".equals(call.detailState) ? "Ringing..." : "Calling...";
            case Connection.STATE_ACTIVE: return "Connected";
            case Connection.STATE_HOLDING: return "On hold";
            default: return "Connecting...";
        }
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        String token = intent.getStringExtra("call");
        VoAnyConnection target = token == null ? TelecomBridge.connection : CallPresentation.find(token);
        if (target == null && TelecomBridge.lastEnded != null && TelecomBridge.lastEnded.token.equals(token)) {
            target = TelecomBridge.lastEnded;
        }
        bindCall(target);
        if ("answer".equals(intent.getAction())) {
            VoAnyConnection call = CallPresentation.find(intent.getStringExtra("call"));
            intent.setAction("open");
            answer(call);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == 30 && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            answer(CallPresentation.find(requestedAnswer));
        }
    }

    private int dp(int n) { return UiKit.dp(this, n); }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        VoAny.removeListener(voAnyObserver);
        if (displayedCall != null) displayedCall.removeListener(callObserver);
        if (toneGenerator != null) {
            try { toneGenerator.release(); } catch (Exception ignored) {}
            toneGenerator = null;
        }
        super.onDestroy();
    }
}
