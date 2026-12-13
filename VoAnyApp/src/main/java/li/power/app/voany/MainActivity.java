package li.power.app.voany;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.net.VpnService;
import android.os.*;
import android.telecom.Connection;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AppCompatActivity;
import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import org.voany.android.SimBridge;
import org.voany.android.sms.SmsStore;
import org.voany.lib.*;
import rikka.shizuku.Shizuku;
import java.util.*;

/**
 * Modern Material 3 main shell for VoAny.
 * 100% reactive via VoAnyState, TelecomBridge, SimBridge, SmsStore and CallLogStore observers
 * (eliminating the old 1.5s UI polling loop and stale state races).
 */
public final class MainActivity extends AppCompatActivity {
    private static final int REQ_START_PERMS = 20;
    private static final int REQ_VPN_CONSENT = 21;
    private static final int REQ_CONTACTS = 23;
    private static final int REQ_CALL_PHONE = 24;

    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView subtitleView, statusPill, activeCallBanner;
    private FrameLayout contentContainer;
    private LinearLayout shizukuGate;
    private TextView gateStatusText;
    private BottomNavigationView bottomNav;

    private DialPadTab dialPadTab;
    private MessagesTab messagesTab;
    private ContactsTab contactsTab;
    private SettingsTab settingsTab;

    private int currentNavId = R.id.nav_dialpad;
    private boolean gated = true, requestedShizuku, pendingStartAfterPerms;

    private final Shizuku.OnBinderReceivedListener shizukuReceived = () -> main.post(this::checkShizuku);
    private final Shizuku.OnBinderDeadListener shizukuDead = () -> main.post(this::checkShizuku);
    private final Shizuku.OnRequestPermissionResultListener shizukuPerm = (code, res) -> main.post(this::checkShizuku);

    private final VoAny.StateListener stateListener = this::renderState;
    private final SimBridge.ConnectionListener simConnListener = connected -> main.post(() -> {
        if (connected && settingsTab != null) settingsTab.loadSims(false);
    });
    private final Runnable telecomObserver = () -> main.post(() -> {
        renderActiveCallBanner();
        if (settingsTab != null) settingsTab.refreshSystemCallingCard();
        if (dialPadTab != null) dialPadTab.bindState(VoAny.state());
    });
    private final Runnable smsListener = () -> main.post(() -> {
        if (messagesTab != null) messagesTab.reload();
    });
    private final Runnable callLogListener = () -> main.post(() -> {
        if (dialPadTab != null) dialPadTab.refreshRecents();
    });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            currentNavId = savedInstanceState.getInt("nav", R.id.nav_dialpad);
        }
        getWindow().setDecorFitsSystemWindows(false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(UiKit.color(this, R.color.voany_bg));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        root.requestApplyInsets();

        // Top App Bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(20), dp(12), dp(16), dp(10));
        root.addView(topBar, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout brandCol = new LinearLayout(this);
        brandCol.setOrientation(LinearLayout.VERTICAL);
        TextView brand = UiKit.text(this, "VoAny", 23, R.color.voany_ink, true);
        subtitleView = UiKit.text(this, "IMS over any network", 12, R.color.voany_muted, false);
        brandCol.addView(brand);
        brandCol.addView(subtitleView);
        topBar.addView(brandCol, new LinearLayout.LayoutParams(0, -2, 1f));

        statusPill = UiKit.text(this, "OFFLINE", 11, R.color.voany_idle, true);
        statusPill.setLetterSpacing(0.06f);
        statusPill.setOnClickListener(v -> {
            if (!gated) bottomNav.setSelectedItemId(R.id.nav_settings);
        });
        topBar.addView(statusPill, new LinearLayout.LayoutParams(-2, -2));

        // Return-to-active-call banner
        activeCallBanner = new TextView(this);
        activeCallBanner.setTextColor(Color.WHITE);
        activeCallBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        activeCallBanner.setGravity(Gravity.CENTER);
        activeCallBanner.setBackgroundColor(UiKit.color(this, R.color.voany_ok));
        activeCallBanner.setPadding(dp(16), dp(10), dp(16), dp(10));
        activeCallBanner.setVisibility(View.GONE);
        activeCallBanner.setOnClickListener(v -> CallPresentation.open());
        root.addView(activeCallBanner, new LinearLayout.LayoutParams(-1, -2));

        // Content container (holds Shizuku gate OR the 4 persistent tabs)
        contentContainer = new FrameLayout(this);
        root.addView(contentContainer, new LinearLayout.LayoutParams(-1, 0, 1f));

        shizukuGate = buildShizukuGate();
        contentContainer.addView(shizukuGate, new FrameLayout.LayoutParams(-1, -1));

        // Build persistent tab views (preserves scroll position, search filter & typed digits cleanly!)
        dialPadTab = new DialPadTab(this, new DialPadTab.Host() {
            @Override public void onPlaceCall(String number) { placeCallFlow(number); }
            @Override public void onOpenChat(String number) { ChatActivity.open(MainActivity.this, number); }
            @Override public void onOpenSettings() { bottomNav.setSelectedItemId(R.id.nav_settings); }
        });
        messagesTab = new MessagesTab(this);
        contactsTab = new ContactsTab(this, new ContactsTab.Host() {
            @Override public void onRequestContactsPermission() {
                requestPermissions(new String[]{Manifest.permission.READ_CONTACTS}, REQ_CONTACTS);
            }
            @Override public void onFillDialPad(String number) {
                dialPadTab.setNumber(number);
                bottomNav.setSelectedItemId(R.id.nav_dialpad);
            }
            @Override public void onCallContact(String number) { placeCallFlow(number); }
            @Override public void onMessageContact(String number) { ChatActivity.open(MainActivity.this, number); }
        });
        settingsTab = new SettingsTab(this, new SettingsTab.Host() {
            @Override public void onStartServiceRequested() { startServiceFlow(); }
            @Override public void onStopServiceRequested() { VoAny.stop(); }
            @Override public void onRequestPermissions(String[] permissions, int requestCode) {
                requestPermissions(permissions, requestCode);
            }
            @Override public void onToast(String message) { toast(message); }
        });

        contentContainer.addView(dialPadTab.view(), new FrameLayout.LayoutParams(-1, -1));
        contentContainer.addView(messagesTab.view(), new FrameLayout.LayoutParams(-1, -1));
        contentContainer.addView(contactsTab.view(), new FrameLayout.LayoutParams(-1, -1));
        contentContainer.addView(settingsTab.view(), new FrameLayout.LayoutParams(-1, -1));

        // Bottom Navigation
        root.addView(UiKit.divider(this), new LinearLayout.LayoutParams(-1, dp(1)));
        bottomNav = new BottomNavigationView(this);
        bottomNav.setBackgroundColor(UiKit.color(this, R.color.voany_surface));
        bottomNav.inflateMenu(R.menu.voany_nav);
        bottomNav.setLabelVisibilityMode(BottomNavigationView.LABEL_VISIBILITY_LABELED);
        bottomNav.setItemIconTintList(navColorStateList());
        bottomNav.setItemTextColor(navColorStateList());
        bottomNav.setItemActiveIndicatorEnabled(true);
        bottomNav.setItemActiveIndicatorColor(ColorStateList.valueOf(UiKit.color(this, R.color.voany_primary_soft)));
        bottomNav.setOnItemSelectedListener(item -> {
            currentNavId = item.getItemId();
            updateVisibleTab();
            return true;
        });
        root.addView(bottomNav, new LinearLayout.LayoutParams(-1, -2));

        if (savedInstanceState != null) {
            dialPadTab.setNumber(savedInstanceState.getString("digits", ""));
        }
        handleIncomingIntent(getIntent());

        // Wire reactive observers
        Shizuku.addBinderReceivedListenerSticky(shizukuReceived);
        Shizuku.addBinderDeadListener(shizukuDead);
        Shizuku.addRequestPermissionResultListener(shizukuPerm);
        VoAny.addListener(stateListener);
        SimBridge.addConnectionListener(simConnListener);
        TelecomBridge.addObserver(telecomObserver);
        SmsStore.addListener(smsListener);
        CallLogStore.addListener(callLogListener);

        checkShizuku();
        bottomNav.setSelectedItemId(currentNavId);
        renderState(VoAny.state());
        renderActiveCallBanner();
    }

    private ColorStateList navColorStateList() {
        return new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                new int[]{UiKit.color(this, R.color.voany_primary), UiKit.color(this, R.color.voany_muted)});
    }

    private LinearLayout buildShizukuGate() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setGravity(Gravity.CENTER);
        wrap.setPadding(dp(24), dp(24), dp(24), dp(24));

        MaterialCardView card = UiKit.card(this);
        LinearLayout inner = UiKit.cardContent(ctx(), card, 22, 24);
        inner.setGravity(Gravity.CENTER_HORIZONTAL);
        wrap.addView(card, new LinearLayout.LayoutParams(-1, -2));

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_shield);
        icon.setImageTintList(ColorStateList.valueOf(UiKit.color(this, R.color.voany_primary)));
        icon.setPadding(dp(14), dp(14), dp(14), dp(14));
        icon.setBackground(UiKit.circle(UiKit.color(this, R.color.voany_primary_soft)));
        inner.addView(icon, new LinearLayout.LayoutParams(dp(56), dp(56)));

        TextView heading = UiKit.text(this, "Authorize Shizuku", 21, R.color.voany_ink, true);
        heading.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(-1, -2);
        hLp.topMargin = dp(16);
        inner.addView(heading, hLp);

        gateStatusText = UiKit.text(this, "VoAny uses Shizuku for SIM AKA authentication and WWAN isolation verification.", 14, R.color.voany_muted, false);
        gateStatusText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(-1, -2);
        gLp.topMargin = dp(8);
        gLp.bottomMargin = dp(20);
        inner.addView(gateStatusText, gLp);

        MaterialButton authBtn = new MaterialButton(this);
        authBtn.setText("Authorize Shizuku");
        authBtn.setCornerRadius(dp(14));
        authBtn.setOnClickListener(v -> {
            if (!Shizuku.pingBinder()) {
                toast("Shizuku is not running yet — start it first");
                return;
            }
            try { Shizuku.requestPermission(10); }
            catch (Exception e) { toast(e.getMessage()); }
        });
        inner.addView(authBtn, new LinearLayout.LayoutParams(-1, dp(48)));

        MaterialButton openBtn = new MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        openBtn.setText("Open Shizuku App");
        openBtn.setCornerRadius(dp(14));
        openBtn.setOnClickListener(v -> {
            Intent i = getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");
            if (i != null) startActivity(i);
            else toast("Install and start Shizuku first");
        });
        LinearLayout.LayoutParams oLp = new LinearLayout.LayoutParams(-1, dp(46));
        oLp.topMargin = dp(10);
        inner.addView(openBtn, oLp);

        MaterialButton checkBtn = new MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle);
        checkBtn.setText("Check again");
        checkBtn.setOnClickListener(v -> checkShizuku());
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-2, -2);
        cLp.topMargin = dp(6);
        inner.addView(checkBtn, cLp);

        return wrap;
    }

    private MainActivity ctx() { return this; }

    private void checkShizuku() {
        boolean authorized = VoAny.authorized();
        gated = !authorized;
        if (authorized) {
            SimBridge.bind(this);
            VoAny.refreshNetwork();
            VoAny.publishIdleSnapshot();
            if (settingsTab != null) settingsTab.loadSims(false);
        } else {
            gateStatusText.setText(Shizuku.pingBinder()
                    ? "Shizuku is running. Tap 'Authorize Shizuku' to grant SIM access."
                    : "Shizuku is not running. Start Shizuku, then return to VoAny.");
            if (!requestedShizuku && Shizuku.pingBinder()
                    && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                    && !Shizuku.shouldShowRequestPermissionRationale()) {
                try {
                    requestedShizuku = true;
                    Shizuku.requestPermission(10);
                } catch (Exception ignored) {}
            }
        }
        updateVisibleTab();
    }

    private void updateVisibleTab() {
        shizukuGate.setVisibility(gated ? View.VISIBLE : View.GONE);
        bottomNav.setVisibility(gated ? View.GONE : View.VISIBLE);
        dialPadTab.view().setVisibility(!gated && currentNavId == R.id.nav_dialpad ? View.VISIBLE : View.GONE);
        messagesTab.view().setVisibility(!gated && currentNavId == R.id.nav_messages ? View.VISIBLE : View.GONE);
        contactsTab.view().setVisibility(!gated && currentNavId == R.id.nav_contacts ? View.VISIBLE : View.GONE);
        settingsTab.view().setVisibility(!gated && currentNavId == R.id.nav_settings ? View.VISIBLE : View.GONE);
    }

    private void renderState(VoAnyState state) {
        if (state == null) return;
        boolean ready = state.readyForCalls() && TelecomBridge.enabled();

        if (ready) {
            UiKit.styleBadge(this, statusPill, "READY", R.color.voany_ok, R.color.voany_ok_soft, true);
        } else if (state.phase == VoAnyState.Phase.MIGRATING) {
            UiKit.styleBadge(this, statusPill, "MIGRATING", R.color.voany_warn, R.color.voany_warn_soft, true);
        } else if (state.isConnectingOrTransitioning()) {
            UiKit.styleBadge(this, statusPill, "CONNECTING", R.color.voany_warn, R.color.voany_warn_soft, true);
        } else if (state.phase == VoAnyState.Phase.BLOCKED_WWAN) {
            UiKit.styleBadge(this, statusPill, "WWAN BLOCKED", R.color.voany_err, R.color.voany_err_soft, true);
        } else if (state.phase == VoAnyState.Phase.ERROR) {
            UiKit.styleBadge(this, statusPill, "UNAVAILABLE", R.color.voany_err, R.color.voany_err_soft, true);
        } else {
            UiKit.styleBadge(this, statusPill, "OFFLINE", R.color.voany_idle, R.color.voany_idle_soft, true);
        }

        if (state.running && !state.activePathLabel.isEmpty()) {
            subtitleView.setText(state.activePathLabel + " · " + state.backendLabel);
        } else {
            subtitleView.setText(TelecomBridge.usingSystemCalling() ? "Integrated with System Phone" : "IMS over any network");
        }

        if (dialPadTab != null) dialPadTab.bindState(state);
        if (settingsTab != null) settingsTab.bindState(state);
    }

    private void renderActiveCallBanner() {
        VoAnyConnection c = TelecomBridge.activeConnection();
        if (c != null && c.selfManaged) {
            String who = !c.displayName.isEmpty() ? c.displayName : c.number;
            String st = c.getState() == Connection.STATE_RINGING ? "Incoming call"
                    : c.getState() == Connection.STATE_ACTIVE ? "Active call" : "Calling";
            activeCallBanner.setText(st + " · " + who + "  —  Tap to return");
            activeCallBanner.setVisibility(View.VISIBLE);
        } else {
            activeCallBanner.setVisibility(View.GONE);
        }
    }

    private boolean ensureCorePermissions() {
        List<String> missing = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (TelecomBridge.usingSystemCalling()
                && checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.CALL_PHONE);
        }
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), REQ_START_PERMS);
            return false;
        }
        return true;
    }

    private void startServiceFlow() {
        if (!ensureCorePermissions()) {
            pendingStartAfterPerms = true;
            return;
        }
        pendingStartAfterPerms = false;
        SimBridge.bind(this);
        if (!VoAny.preferences().getBoolean("lwip", true)) {
            Intent consent = VpnService.prepare(this);
            if (consent != null) {
                startActivityForResult(consent, REQ_VPN_CONSENT);
                return;
            }
        }
        try {
            VoAny.start();
        } catch (Exception e) {
            toast(e.getMessage());
        }
    }

    private void placeCallFlow(String number) {
        if (number == null || number.trim().isEmpty()) {
            toast("Enter a phone number");
            return;
        }
        if (!ensureCorePermissions()) return;
        try {
            TelecomBridge.placeCall(number);
        } catch (Exception e) {
            toast(e.getMessage());
        }
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        if ("Messages".equals(intent.getStringExtra("voanyTab"))) {
            currentNavId = R.id.nav_messages;
        }
        if (intent.getData() != null && "tel".equals(intent.getData().getScheme())) {
            dialPadTab.setNumber(intent.getData().getSchemeSpecificPart());
            currentNavId = R.id.nav_dialpad;
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
        if (bottomNav != null) bottomNav.setSelectedItemId(currentNavId);
    }

    @Override
    protected void onResume() {
        super.onResume();
        checkShizuku();
        VoAny.refreshNetwork();
        if (settingsTab != null) {
            settingsTab.refreshSystemCallingCard();
            settingsTab.refreshPermissions();
        }
        if (messagesTab != null) messagesTab.reload();
        if (dialPadTab != null) dialPadTab.refreshRecents();
        renderState(VoAny.state());
        renderActiveCallBanner();
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQ_VPN_CONSENT && result == RESULT_OK) {
            try { VoAny.start(); } catch (Exception e) { toast(e.getMessage()); }
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == REQ_CONTACTS) {
            ContactLookup.invalidate();
            if (contactsTab != null) contactsTab.reload();
            if (messagesTab != null) messagesTab.reload();
        }
        if (settingsTab != null) {
            settingsTab.refreshPermissions();
            settingsTab.refreshSystemCallingCard();
        }
        if (request == REQ_START_PERMS && pendingStartAfterPerms) {
            pendingStartAfterPerms = false;
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                startServiceFlow();
            }
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("nav", currentNavId);
        if (dialPadTab != null) out.putString("digits", dialPadTab.currentNumber());
    }

    private void toast(String message) {
        Toast.makeText(this, message == null || message.isEmpty() ? "Unavailable" : message, Toast.LENGTH_LONG).show();
    }

    private int dp(int n) { return UiKit.dp(this, n); }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        Shizuku.removeBinderReceivedListener(shizukuReceived);
        Shizuku.removeBinderDeadListener(shizukuDead);
        Shizuku.removeRequestPermissionResultListener(shizukuPerm);
        VoAny.removeListener(stateListener);
        SimBridge.removeConnectionListener(simConnListener);
        TelecomBridge.removeObserver(telecomObserver);
        SmsStore.removeListener(smsListener);
        CallLogStore.removeListener(callLogListener);
        super.onDestroy();
    }
}
