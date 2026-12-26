package li.power.app.voany;

import android.Manifest;
import android.app.NotificationManager;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AlertDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.materialswitch.MaterialSwitch;
import org.voany.android.SimBridge;
import org.voany.lib.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Clean Material 3 Settings & Connection Control Center:
 * - Prominent Start/Stop service button at the top (never hidden in Advanced)
 * - Live 4-stage pipeline + MOBIKE active path / quarantine details
 * - Native System Calling Account setup card
 * - SIM selector with auto-load on Shizuku bind
 * - Interactive permissions checklist
 * - Collapsible Advanced settings (with synced lwIP & IPv6 switches) + live Mobility Log viewer
 */
final class SettingsTab {
    interface Host {
        void onStartServiceRequested();
        void onStopServiceRequested();
        void onRequestPermissions(String[] permissions, int requestCode);
        void onToast(String message);
    }

    private final Context ctx;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScrollView root;

    // Connection Hero Card
    private final TextView heroTitle, heroDetail, pathLine, quarantineLine, techLine;
    private final TextView stepSim, stepNet, stepEpdg, stepSip;
    private final MaterialButton serviceToggleBtn;

    // System Calling Card
    private final TextView sysCallBadge, sysCallDesc;
    private final MaterialSwitch preferSystemSwitch;
    private final MaterialButton openCallingAccountsBtn, allowCallPhoneBtn;

    // SIM Card
    private final Spinner simSpinner;
    private final TextView simWwanBadge, simHint;
    private final List<Bundle> sims = new ArrayList<>();
    private boolean loadingSpinner;
    private int simLoadGeneration;

    // Permissions Card
    private final LinearLayout permRow;

    // Advanced Card
    private final LinearLayout advancedBody;
    private final EditText gatewayInput, smscInput, smsGatewayInput, paniCountryInput;
    private final MaterialSwitch lwipSwitch, ipv6Switch, paniCountrySwitch;
    private final MaterialSwitch socks5Switch;
    private final EditText socks5HostInput, socks5PortInput, socks5DnsInput, socks5UserInput, socks5PasswordInput;
    private boolean updatingSwitches;
    private VoAnyState lastState = VoAny.state();

    SettingsTab(Context context, Host host) {
        this.ctx = context;
        this.host = host;

        root = new ScrollView(ctx);
        root.setFillViewport(true);
        root.setClipToPadding(false);

        LinearLayout content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(8), dp(16), dp(24));
        root.addView(content, new ScrollView.LayoutParams(-1, -2));

        // ============================================================
        // 1. CONNECTION CONTROL HERO CARD
        // ============================================================
        MaterialCardView heroCard = UiKit.card(ctx);
        LinearLayout hero = UiKit.cardContent(ctx, heroCard, 18, 18);
        content.addView(heroCard, cardLp());

        LinearLayout heroHeader = new LinearLayout(ctx);
        heroHeader.setOrientation(LinearLayout.HORIZONTAL);
        heroHeader.setGravity(Gravity.CENTER_VERTICAL);
        hero.addView(heroHeader, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout heroTitles = new LinearLayout(ctx);
        heroTitles.setOrientation(LinearLayout.VERTICAL);
        heroTitle = UiKit.text(ctx, "Service Offline", 19, R.color.voany_ink, true);
        heroDetail = UiKit.text(ctx, "Select a SIM and start VoAny", 13, R.color.voany_muted, false);
        heroTitles.addView(heroTitle);
        heroTitles.addView(heroDetail);
        heroHeader.addView(heroTitles, new LinearLayout.LayoutParams(0, -2, 1f));

        serviceToggleBtn = new MaterialButton(ctx);
        serviceToggleBtn.setText("Start");
        serviceToggleBtn.setCornerRadius(dp(14));
        serviceToggleBtn.setInsetTop(0);
        serviceToggleBtn.setInsetBottom(0);
        serviceToggleBtn.setOnClickListener(v -> {
            if (lastState != null && lastState.running) host.onStopServiceRequested();
            else host.onStartServiceRequested();
        });
        heroHeader.addView(serviceToggleBtn, new LinearLayout.LayoutParams(-2, dp(42)));

        // 4-step live pipeline row
        LinearLayout pipeline = new LinearLayout(ctx);
        pipeline.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams pipeLp = new LinearLayout.LayoutParams(-1, -2);
        pipeLp.topMargin = dp(16);
        hero.addView(pipeline, pipeLp);

        stepSim = pipelineChip("SIM");
        stepNet = pipelineChip("MOBIKE");
        stepEpdg = pipelineChip("ePDG");
        stepSip = pipelineChip("IMS");
        addPipeItem(pipeline, stepSim, true);
        addPipeItem(pipeline, stepNet, true);
        addPipeItem(pipeline, stepEpdg, true);
        addPipeItem(pipeline, stepSip, false);

        pathLine = UiKit.text(ctx, "", 12, R.color.voany_ink, true);
        LinearLayout.LayoutParams plLp = new LinearLayout.LayoutParams(-1, -2);
        plLp.topMargin = dp(12);
        hero.addView(pathLine, plLp);

        quarantineLine = UiKit.text(ctx, "", 12, R.color.voany_warn, true);
        quarantineLine.setVisibility(View.GONE);
        LinearLayout.LayoutParams qlLp = new LinearLayout.LayoutParams(-1, -2);
        qlLp.topMargin = dp(4);
        hero.addView(quarantineLine, qlLp);

        techLine = UiKit.text(ctx, "", 11, R.color.voany_muted, false);
        techLine.setVisibility(View.GONE);
        LinearLayout.LayoutParams tlLp = new LinearLayout.LayoutParams(-1, -2);
        tlLp.topMargin = dp(4);
        hero.addView(techLine, tlLp);

        // ============================================================
        // 2. SYSTEM CALLING INTEGRATION CARD
        // ============================================================
        MaterialCardView telecomCard = UiKit.card(ctx);
        LinearLayout telecom = UiKit.cardContent(ctx, telecomCard, 18, 16);
        content.addView(telecomCard, cardLp());

        LinearLayout tcHead = new LinearLayout(ctx);
        tcHead.setOrientation(LinearLayout.HORIZONTAL);
        tcHead.setGravity(Gravity.CENTER_VERTICAL);
        telecom.addView(tcHead, new LinearLayout.LayoutParams(-1, -2));

        tcHead.addView(UiKit.text(ctx, "System Calling", 16, R.color.voany_ink, true),
                new LinearLayout.LayoutParams(0, -2, 1f));
        sysCallBadge = UiKit.text(ctx, "", 11, R.color.voany_idle, true);
        tcHead.addView(sysCallBadge);

        sysCallDesc = UiKit.text(ctx, "", 13, R.color.voany_muted, false);
        LinearLayout.LayoutParams scdLp = new LinearLayout.LayoutParams(-1, -2);
        scdLp.topMargin = dp(6);
        telecom.addView(sysCallDesc, scdLp);

        preferSystemSwitch = new MaterialSwitch(ctx);
        preferSystemSwitch.setText("Use native Android Phone UI when enabled");
        preferSystemSwitch.setTextColor(UiKit.color(ctx, R.color.voany_ink));
        preferSystemSwitch.setChecked(TelecomBridge.preferSystemCalling());
        preferSystemSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (!updatingSwitches) {
                TelecomBridge.setPreferSystemCalling(checked);
                refreshSystemCallingCard();
            }
        });
        LinearLayout.LayoutParams psSwLp = new LinearLayout.LayoutParams(-1, -2);
        psSwLp.topMargin = dp(8);
        telecom.addView(preferSystemSwitch, psSwLp);

        LinearLayout tcBtns = new LinearLayout(ctx);
        tcBtns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tbLp = new LinearLayout.LayoutParams(-1, -2);
        tbLp.topMargin = dp(8);
        telecom.addView(tcBtns, tbLp);

        openCallingAccountsBtn = outlinedButton("Open Calling Accounts",
                () -> TelecomBridge.openSystemCallingAccountSettings(ctx));
        tcBtns.addView(openCallingAccountsBtn, new LinearLayout.LayoutParams(0, -2, 1f));

        allowCallPhoneBtn = outlinedButton("Allow CALL_PHONE",
                () -> host.onRequestPermissions(new String[]{Manifest.permission.CALL_PHONE}, 24));
        allowCallPhoneBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams acpLp = new LinearLayout.LayoutParams(0, -2, 1f);
        acpLp.leftMargin = dp(8);
        tcBtns.addView(allowCallPhoneBtn, acpLp);

        // ============================================================
        // 3. SIM CARD SELECTION
        // ============================================================
        MaterialCardView simCard = UiKit.card(ctx);
        LinearLayout simBox = UiKit.cardContent(ctx, simCard, 18, 16);
        content.addView(simCard, cardLp());

        LinearLayout simHead = new LinearLayout(ctx);
        simHead.setOrientation(LinearLayout.HORIZONTAL);
        simHead.setGravity(Gravity.CENTER_VERTICAL);
        simBox.addView(simHead, new LinearLayout.LayoutParams(-1, -2));

        simHead.addView(UiKit.text(ctx, "SIM & Isolation", 16, R.color.voany_ink, true),
                new LinearLayout.LayoutParams(0, -2, 1f));
        simWwanBadge = UiKit.text(ctx, "UNKNOWN", 11, R.color.voany_idle, true);
        simHead.addView(simWwanBadge);

        LinearLayout spinnerRow = new LinearLayout(ctx);
        spinnerRow.setOrientation(LinearLayout.HORIZONTAL);
        spinnerRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(-1, -2);
        srLp.topMargin = dp(12);
        simBox.addView(spinnerRow, srLp);

        simSpinner = new Spinner(ctx);
        simSpinner.setBackground(UiKit.pill(
                UiKit.color(ctx, R.color.voany_surface_subtle),
                UiKit.color(ctx, R.color.voany_outline), dp(1), dp(12)));
        simSpinner.setPadding(dp(12), dp(10), dp(12), dp(10));
        spinnerRow.addView(simSpinner, new LinearLayout.LayoutParams(0, dp(46), 1f));

        ImageButton refreshSimsBtn = new ImageButton(ctx);
        refreshSimsBtn.setImageResource(R.drawable.ic_refresh);
        refreshSimsBtn.setImageTintList(ColorStateList.valueOf(UiKit.color(ctx, R.color.voany_primary)));
        refreshSimsBtn.setBackground(UiKit.rippleCircle(UiKit.color(ctx, R.color.voany_primary_soft), 0x330F766E));
        refreshSimsBtn.setContentDescription("Refresh SIMs");
        refreshSimsBtn.setOnClickListener(v -> loadSims(true));
        LinearLayout.LayoutParams rsLp = new LinearLayout.LayoutParams(dp(44), dp(44));
        rsLp.leftMargin = dp(10);
        spinnerRow.addView(refreshSimsBtn, rsLp);

        simHint = UiKit.text(ctx, "Selected SIM must be unregistered on WWAN (no cellular signal).", 12, R.color.voany_muted, false);
        LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(-1, -2);
        shLp.topMargin = dp(8);
        simBox.addView(simHint, shLp);

        MaterialButton radioInfoBtn = outlinedButton("Radio / Network Info (*#*#4636#*#*)", this::openRadioInfo);
        LinearLayout.LayoutParams riLp = new LinearLayout.LayoutParams(-1, -2);
        riLp.topMargin = dp(10);
        simBox.addView(radioInfoBtn, riLp);

        // ============================================================
        // 4. PERMISSIONS CHECKLIST
        // ============================================================
        MaterialCardView permCard = UiKit.card(ctx);
        LinearLayout permBox = UiKit.cardContent(ctx, permCard, 18, 16);
        content.addView(permCard, cardLp());

        permBox.addView(UiKit.text(ctx, "Permissions", 16, R.color.voany_ink, true));
        permRow = new LinearLayout(ctx);
        permRow.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(-1, -2);
        prLp.topMargin = dp(10);
        permBox.addView(permRow, prLp);

        // ============================================================
        // 5. ADVANCED SETTINGS & MOBIKE DIAGNOSTICS
        // ============================================================
        MaterialCardView advCard = UiKit.card(ctx);
        LinearLayout advWrap = UiKit.cardContent(ctx, advCard, 18, 14);
        content.addView(advCard, cardLp());

        LinearLayout advHeader = new LinearLayout(ctx);
        advHeader.setOrientation(LinearLayout.HORIZONTAL);
        advHeader.setGravity(Gravity.CENTER_VERTICAL);
        advHeader.setPadding(0, dp(4), 0, dp(4));
        advWrap.addView(advHeader, new LinearLayout.LayoutParams(-1, -2));

        advHeader.addView(UiKit.text(ctx, "Advanced & Diagnostics", 16, R.color.voany_ink, true),
                new LinearLayout.LayoutParams(0, -2, 1f));
        TextView advChevron = UiKit.text(ctx, "Show", 13, R.color.voany_primary, true);
        advHeader.addView(advChevron);

        advancedBody = new LinearLayout(ctx);
        advancedBody.setOrientation(LinearLayout.VERTICAL);
        advancedBody.setVisibility(View.GONE);
        advWrap.addView(advancedBody, new LinearLayout.LayoutParams(-1, -2));

        advHeader.setOnClickListener(v -> {
            boolean show = advancedBody.getVisibility() == View.GONE;
            advancedBody.setVisibility(show ? View.VISIBLE : View.GONE);
            advChevron.setText(show ? "Hide" : "Show");
            if (show) syncOverridesFromPrefs();
        });

        lwipSwitch = new MaterialSwitch(ctx);
        lwipSwitch.setText("lwIP userspace stack (off: Android VPN)");
        lwipSwitch.setTextColor(UiKit.color(ctx, R.color.voany_ink));
        lwipSwitch.setChecked(VoAny.preferences().getBoolean("lwip", true));
        lwipSwitch.setOnCheckedChangeListener((v, checked) -> {
            if (!updatingSwitches && !VoAny.running) {
                if (!checked && VoAny.preferences().getBoolean("socks5", false)) {
                    updatingSwitches = true;
                    v.setChecked(true);
                    updatingSwitches = false;
                    host.onToast("Disable the SOCKS5 upstream before switching away from lwIP");
                    return;
                }
                VoAny.preferences().edit().putBoolean("lwip", checked).apply();
                VoAny.publishIdleSnapshot();
            }
        });
        LinearLayout.LayoutParams sw1Lp = new LinearLayout.LayoutParams(-1, -2);
        sw1Lp.topMargin = dp(10);
        advancedBody.addView(lwipSwitch, sw1Lp);

        ipv6Switch = new MaterialSwitch(ctx);
        ipv6Switch.setText("Prefer IPv6 for ePDG / IMS");
        ipv6Switch.setTextColor(UiKit.color(ctx, R.color.voany_ink));
        ipv6Switch.setChecked(VoAny.preferences().getBoolean("preferIpv6", false));
        ipv6Switch.setOnCheckedChangeListener((v, checked) -> {
            if (!updatingSwitches && !VoAny.running) {
                VoAny.preferences().edit().putBoolean("preferIpv6", checked).apply();
            }
        });
        advancedBody.addView(ipv6Switch, new LinearLayout.LayoutParams(-1, -2));

        advancedBody.addView(label("SOCKS5 upstream for ePDG / IKE"));
        socks5Switch = new MaterialSwitch(ctx);
        socks5Switch.setText("Route ePDG tunnel via SOCKS5 UDP relay");
        socks5Switch.setTextColor(UiKit.color(ctx, R.color.voany_ink));
        socks5Switch.setChecked(VoAny.preferences().getBoolean("socks5", false));
        socks5Switch.setOnCheckedChangeListener((v, checked) -> {
            if (updatingSwitches || VoAny.running) return;
            try {
                if (checked) persistSocksFields(true);
                VoAny.preferences().edit().putBoolean("socks5", checked).apply();
                VoAny.publishIdleSnapshot();
            } catch (Exception e) {
                updatingSwitches = true;
                v.setChecked(!checked);
                updatingSwitches = false;
                host.onToast(e.getMessage());
            }
        });
        advancedBody.addView(socks5Switch, new LinearLayout.LayoutParams(-1, -2));

        socks5HostInput = styledInput("Proxy host or IP (e.g. 192.168.1.10)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        advancedBody.addView(socks5HostInput, new LinearLayout.LayoutParams(-1, -2));
        socks5PortInput = styledInput("SOCKS5 port (default 1080)", InputType.TYPE_CLASS_NUMBER);
        advancedBody.addView(socks5PortInput, new LinearLayout.LayoutParams(-1, -2));
        socks5DnsInput = styledInput("DNS server (default 1.1.1.1)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        advancedBody.addView(socks5DnsInput, new LinearLayout.LayoutParams(-1, -2));
        socks5UserInput = styledInput("Username (optional, RFC 1929)", InputType.TYPE_CLASS_TEXT);
        advancedBody.addView(socks5UserInput, new LinearLayout.LayoutParams(-1, -2));
        socks5PasswordInput = styledInput("Password (optional)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        advancedBody.addView(socks5PasswordInput, new LinearLayout.LayoutParams(-1, -2));
        advancedBody.addView(outlinedButton("Save SOCKS5 Settings", this::saveSocksSettings), btnLp());
        TextView socks5Note = UiKit.text(ctx,
                "Requires the lwIP backend. The ePDG host is resolved through the proxy using this DNS server "
                        + "(DNS over TCP/53), not the local Wi-Fi DNS. IKE/ESP need a proxy that supports "
                        + "SOCKS5 UDP ASSOCIATE.",
                11, R.color.voany_muted, false);
        socks5Note.setPadding(dp(2), dp(6), dp(2), 0);
        advancedBody.addView(socks5Note, new LinearLayout.LayoutParams(-1, -2));

        advancedBody.addView(label("P-Access-Network-Info Country"));
        paniCountrySwitch = new MaterialSwitch(ctx);
        paniCountrySwitch.setText("Report home country (country=XX)");
        paniCountrySwitch.setTextColor(UiKit.color(ctx, R.color.voany_ink));
        paniCountrySwitch.setChecked(VoAny.preferences().getBoolean("paniCountryEnable", true));
        advancedBody.addView(paniCountrySwitch, new LinearLayout.LayoutParams(-1, -2));
        paniCountryInput = styledInput("Auto from SIM MCC (e.g. GB)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        paniCountryInput.setFilters(new InputFilter[]{new InputFilter.AllCaps(),
                new InputFilter.LengthFilter(2)});
        advancedBody.addView(paniCountryInput, new LinearLayout.LayoutParams(-1, -2));
        advancedBody.addView(outlinedButton("Save PANI Settings", this::savePaniSettings), btnLp());

        advancedBody.addView(label("ePDG Host Override (selected SIM)"));
        gatewayInput = styledInput("Automatic from SIM", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        advancedBody.addView(gatewayInput, new LinearLayout.LayoutParams(-1, -2));
        advancedBody.addView(outlinedButton("Save ePDG Override", this::saveEpdgOverride), btnLp());

        advancedBody.addView(label("IMS SMSC Override"));
        smscInput = styledInput("Automatic from selected SIM", InputType.TYPE_CLASS_PHONE);
        advancedBody.addView(smscInput, new LinearLayout.LayoutParams(-1, -2));
        advancedBody.addView(outlinedButton("Read SIM SMSC", this::readSimSmsc), btnLp());

        advancedBody.addView(label("SMSC / IP-SM-GW SIP URI (optional)"));
        smsGatewayInput = styledInput("sip:SMSC@IMS-domain;user=phone", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        advancedBody.addView(smsGatewayInput, new LinearLayout.LayoutParams(-1, -2));
        advancedBody.addView(outlinedButton("Save IMS SMS Settings", this::saveSmsSettings), btnLp());

        MaterialButton logsBtn = new MaterialButton(ctx);
        logsBtn.setText("View Mobility & Event Log");
        logsBtn.setCornerRadius(dp(14));
        logsBtn.setBackgroundTintList(ColorStateList.valueOf(UiKit.color(ctx, R.color.voany_primary_soft)));
        logsBtn.setTextColor(UiKit.color(ctx, R.color.voany_primary));
        logsBtn.setOnClickListener(v -> showLogDialog());
        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(-1, -2);
        logLp.topMargin = dp(14);
        advancedBody.addView(logsBtn, logLp);

        syncOverridesFromPrefs();
        refreshSystemCallingCard();
        refreshPermissions();
        bindState(VoAny.state());
        loadSims(false);
    }

    View view() { return root; }

    private TextView pipelineChip(String title) {
        TextView tv = UiKit.text(ctx, title, 11, R.color.voany_idle, true);
        tv.setGravity(Gravity.CENTER);
        tv.setMaxLines(1);
        return tv;
    }

    private void addPipeItem(LinearLayout parent, TextView chip, boolean marginRight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
        if (marginRight) lp.rightMargin = dp(6);
        parent.addView(chip, lp);
    }

    private TextView label(String text) {
        TextView tv = UiKit.text(ctx, text, 12, R.color.voany_muted, true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(14);
        lp.bottomMargin = dp(4);
        tv.setLayoutParams(lp);
        return tv;
    }

    private EditText styledInput(String hint, int inputType) {
        EditText et = new EditText(ctx);
        et.setSingleLine(true);
        et.setHint(hint);
        et.setInputType(inputType);
        et.setHintTextColor(UiKit.color(ctx, R.color.voany_muted));
        et.setTextColor(UiKit.color(ctx, R.color.voany_ink));
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        et.setBackground(UiKit.pill(
                UiKit.color(ctx, R.color.voany_surface_subtle),
                UiKit.color(ctx, R.color.voany_outline), dp(1), dp(12)));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        return et;
    }

    private MaterialButton outlinedButton(String text, Runnable action) {
        MaterialButton b = new MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        b.setText(text);
        b.setAllCaps(false);
        b.setCornerRadius(dp(12));
        b.setOnClickListener(v -> {
            try { action.run(); }
            catch (Exception e) { host.onToast(e.getMessage()); }
        });
        return b;
    }

    private LinearLayout.LayoutParams cardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(12);
        return lp;
    }

    private LinearLayout.LayoutParams btnLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        return lp;
    }

    private void openRadioInfo() {
        String[][] targets = {
                {"com.android.phone", "com.android.phone.settings.RadioInfo"},
                {"com.android.phone", "com.android.phone.settings.hiddenmenu.PhoneInformationV2"},
                {"com.android.settings", "com.android.settings.RadioInfo"},
                {"com.android.settings", "com.android.settings.TestingSettings"},
                {"com.android.settings", "com.android.settings.Settings$TestingSettingsActivity"}
        };
        for (String[] target : targets) {
            try {
                Intent intent = new Intent(Intent.ACTION_MAIN);
                intent.setComponent(new ComponentName(target[0], target[1]));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(intent);
                return;
            } catch (ActivityNotFoundException | SecurityException ignored) {
            }
        }
        host.onToast("This ROM does not allow opening Phone / Radio Info (*#*#4636#*#*)");
    }

    private void syncOverridesFromPrefs() {
        int sub = VoAny.subscription();
        gatewayInput.setText(VoAny.preferences().getString("gateway." + sub, ""));
        smscInput.setText(VoAny.preferences().getString("smsc." + sub, ""));
        smsGatewayInput.setText(VoAny.preferences().getString("smsGateway." + sub, ""));
        socks5HostInput.setText(VoAny.preferences().getString("socks5Host", ""));
        socks5PortInput.setText(String.valueOf(VoAny.preferences().getInt("socks5Port", 1080)));
        socks5DnsInput.setText(VoAny.preferences().getString("socks5Dns", "1.1.1.1"));
        socks5UserInput.setText(VoAny.preferences().getString("socks5User", ""));
        socks5PasswordInput.setText(VoAny.preferences().getString("socks5Password", ""));
        boolean previous = updatingSwitches;
        updatingSwitches = true;
        socks5Switch.setChecked(VoAny.preferences().getBoolean("socks5", false));
        updatingSwitches = previous;
        paniCountrySwitch.setChecked(VoAny.preferences().getBoolean("paniCountryEnable", true));
        paniCountryInput.setText(VoAny.preferences().getString("paniCountry", ""));
    }

    private void persistSocksFields(boolean requireHost) {
        String host = socks5HostInput.getText().toString().trim();
        String portText = socks5PortInput.getText().toString().trim();
        int port = 1080;
        if (!portText.isEmpty()) {
            try {
                port = Integer.parseInt(portText);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Enter a valid SOCKS5 port");
            }
            if (port < 1 || port > 65535) throw new IllegalArgumentException("SOCKS5 port must be 1-65535");
        }
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        if (host.isEmpty()) {
            if (requireHost) throw new IllegalStateException("Enter a SOCKS5 proxy host");
        } else if (!host.matches("[A-Za-z0-9._:\\[\\]-]+")) {
            throw new IllegalArgumentException("Enter a valid SOCKS5 hostname or IP address");
        }
        if (requireHost && !VoAny.preferences().getBoolean("lwip", true)) {
            throw new IllegalStateException("Enable the lwIP userspace stack for the SOCKS5 upstream");
        }
        String dns = socks5DnsInput.getText().toString().trim();
        if (dns.isEmpty()) dns = "1.1.1.1";
        if (dns.startsWith("[") && dns.endsWith("]")) dns = dns.substring(1, dns.length() - 1);
        if (dns.length() > 253 || !dns.matches("[A-Za-z0-9._:\\[\\]-]+")) {
            throw new IllegalArgumentException("Enter a valid SOCKS5 DNS server address");
        }
        String user = socks5UserInput.getText().toString();
        String pass = socks5PasswordInput.getText().toString();
        if (user.getBytes(StandardCharsets.UTF_8).length > 255
                || pass.getBytes(StandardCharsets.UTF_8).length > 255) {
            throw new IllegalArgumentException("SOCKS5 username/password must be at most 255 bytes");
        }
        if (user.isEmpty() && !pass.isEmpty()) {
            throw new IllegalStateException("Enter a SOCKS5 username when a password is set");
        }
        VoAny.preferences().edit()
                .putString("socks5Host", host)
                .putInt("socks5Port", port)
                .putString("socks5Dns", dns)
                .putString("socks5User", user)
                .putString("socks5Password", pass)
                .apply();
    }

    private void saveSocksSettings() {
        if (VoAny.running) throw new IllegalStateException("Stop service before changing SOCKS5 settings");
        boolean enabled = socks5Switch.isChecked();
        persistSocksFields(enabled);
        VoAny.preferences().edit().putBoolean("socks5", enabled).apply();
        VoAny.publishIdleSnapshot();
        host.onToast("SOCKS5 upstream settings saved");
    }

    private void savePaniSettings() {
        if (VoAny.running) throw new IllegalStateException("Stop service before changing PANI settings");
        String country = paniCountryInput.getText().toString().trim()
                .toUpperCase(Locale.ROOT).replaceAll("[^A-Z]", "");
        if (!country.isEmpty() && country.length() != 2) {
            throw new IllegalArgumentException("Country must be an ISO alpha-2 code such as GB, or empty to derive it from the SIM MCC");
        }
        VoAny.preferences().edit()
                .putBoolean("paniCountryEnable", paniCountrySwitch.isChecked())
                .putString("paniCountry", country)
                .apply();
        paniCountryInput.setText(country);
        host.onToast(country.isEmpty()
                ? "PANI country will follow the SIM MCC"
                : "PANI country set to " + country);
    }

    private void saveEpdgOverride() {
        if (VoAny.running) throw new IllegalStateException("Stop service before changing ePDG override");
        String hostStr = gatewayInput.getText().toString().trim();
        if (!hostStr.isEmpty() && !hostStr.matches("[A-Za-z0-9.:-]+")) {
            throw new IllegalArgumentException("Enter a valid hostname or IP address");
        }
        VoAny.preferences().edit().putString("gateway." + VoAny.subscription(), hostStr).apply();
        host.onToast("ePDG override saved");
    }

    private void readSimSmsc() {
        VoAny.smsc(value -> main.post(() -> {
            smscInput.setHint(value.isEmpty() ? "SIM SMSC unavailable" : "Automatic: " + value);
            host.onToast(value.isEmpty() ? "SIM returned no SMSC; set an override" : "SIM SMSC: " + value);
        }), error -> main.post(() -> host.onToast(error)));
    }

    private void saveSmsSettings() {
        if (VoAny.subscription() < 0) throw new IllegalStateException("Select a SIM first");
        String centre = smscInput.getText().toString().trim();
        String uri = smsGatewayInput.getText().toString().trim();
        if (!centre.isEmpty()) {
            String normalized = org.voany.android.SimUserService.parseSmscAddress(centre);
            if (normalized == null) {
                throw new IllegalArgumentException("Invalid IMS SMSC Override; enter digits with optional leading +");
            }
            centre = normalized;
            smscInput.setText(centre);
        }
        if (!uri.isEmpty()) org.voany.android.sms.SmsSession.gateway(uri);
        VoAny.preferences().edit()
                .putString("smsc." + VoAny.subscription(), centre)
                .putString("smsGateway." + VoAny.subscription(), uri)
                .apply();
        host.onToast("IMS SMS settings saved");
    }

    private void showLogDialog() {
        String content = MobilityLog.text();
        if (content.isEmpty()) content = "No mobility or IMS events recorded yet.";

        ScrollView scroll = new ScrollView(ctx);
        TextView logView = new TextView(ctx);
        logView.setText(content);
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextColor(UiKit.color(ctx, R.color.voany_ink));
        logView.setTextIsSelectable(true);
        logView.setPadding(dp(18), dp(12), dp(18), dp(12));
        scroll.addView(logView);

        final String copyText = content;
        new AlertDialog.Builder(ctx)
                .setTitle("Mobility & Event Log")
                .setView(scroll)
                .setPositiveButton("Copy", (d, w) -> {
                    ClipboardManager cm = ctx.getSystemService(ClipboardManager.class);
                    cm.setPrimaryClip(ClipData.newPlainText("VoAny Log", copyText));
                    host.onToast("Log copied");
                })
                .setNeutralButton("Clear", (d, w) -> {
                    MobilityLog.clear();
                    host.onToast("Log cleared");
                })
                .setNegativeButton("Close", null)
                .show();
    }

    void bindState(VoAnyState state) {
        if (state == null) return;
        lastState = state;

        // Hero title & primary button
        switch (state.phase) {
            case READY:
                heroTitle.setText("Connected & Ready");
                break;
            case MIGRATING:
                heroTitle.setText("Migrating Network");
                break;
            case WAITING_NETWORK:
                heroTitle.setText("Waiting for Internet");
                break;
            case CONNECTING_EPDG:
                heroTitle.setText("Connecting ePDG");
                break;
            case REGISTERING_IMS:
                heroTitle.setText("Registering IMS");
                break;
            case STARTING:
                heroTitle.setText("Starting Service");
                break;
            case RECONNECTING:
                heroTitle.setText("Reconnecting");
                break;
            case BLOCKED_WWAN:
                heroTitle.setText("Blocked (WWAN Active)");
                break;
            case ERROR:
                heroTitle.setText("Unavailable");
                break;
            default:
                heroTitle.setText("Service Stopped");
                break;
        }
        heroDetail.setText(state.message);

        if (state.running) {
            serviceToggleBtn.setText("Stop");
            serviceToggleBtn.setEnabled(true);
            serviceToggleBtn.setBackgroundTintList(ColorStateList.valueOf(UiKit.color(ctx, R.color.voany_err_soft)));
            serviceToggleBtn.setTextColor(UiKit.color(ctx, R.color.voany_err));
        } else {
            boolean blocked = NetworkPolicy.registered(state.networkState) || !state.shizukuAuthorized;
            serviceToggleBtn.setText("Start");
            serviceToggleBtn.setEnabled(!blocked);
            serviceToggleBtn.setBackgroundTintList(ColorStateList.valueOf(UiKit.color(ctx, R.color.voany_primary)));
            serviceToggleBtn.setTextColor(UiKit.color(ctx, R.color.voany_on_primary));
        }

        // 4-step pipeline colors
        boolean isolated = "NOT_REGISTERED".equals(state.networkState);
        boolean regWwan = NetworkPolicy.registered(state.networkState);
        UiKit.styleBadge(ctx, stepSim, "SIM",
                isolated ? R.color.voany_ok : regWwan ? R.color.voany_err : R.color.voany_idle,
                isolated ? R.color.voany_ok_soft : regWwan ? R.color.voany_err_soft : R.color.voany_idle_soft, false);

        if (state.pathChanging) {
            UiKit.styleBadge(ctx, stepNet, "MOBIKE", R.color.voany_warn, R.color.voany_warn_soft, false);
        } else if (state.epdgConnected && state.mobikeSupported) {
            UiKit.styleBadge(ctx, stepNet, "MOBIKE", R.color.voany_ok, R.color.voany_ok_soft, false);
        } else {
            UiKit.styleBadge(ctx, stepNet, "MOBIKE", R.color.voany_idle, R.color.voany_idle_soft, false);
        }

        UiKit.styleBadge(ctx, stepEpdg, "ePDG",
                state.epdgConnected ? R.color.voany_ok
                        : state.phase == VoAnyState.Phase.CONNECTING_EPDG ? R.color.voany_warn : R.color.voany_idle,
                state.epdgConnected ? R.color.voany_ok_soft
                        : state.phase == VoAnyState.Phase.CONNECTING_EPDG ? R.color.voany_warn_soft : R.color.voany_idle_soft, false);

        UiKit.styleBadge(ctx, stepSip, "IMS",
                state.sipRegistered ? R.color.voany_ok
                        : state.phase == VoAnyState.Phase.REGISTERING_IMS ? R.color.voany_warn : R.color.voany_idle,
                state.sipRegistered ? R.color.voany_ok_soft
                        : state.phase == VoAnyState.Phase.REGISTERING_IMS ? R.color.voany_warn_soft : R.color.voany_idle_soft, false);

        // Path & technical lines
        StringBuilder pathSb = new StringBuilder();
        pathSb.append("Backend: ").append(state.backendLabel);
        if (!state.activePathLabel.isEmpty()) {
            pathSb.append("  ·  Path: ").append(state.activePathLabel);
        }
        pathLine.setText(pathSb.toString());

        if (!state.quarantineNote.isEmpty()) {
            quarantineLine.setText(state.quarantineNote);
            quarantineLine.setVisibility(View.VISIBLE);
        } else {
            quarantineLine.setVisibility(View.GONE);
        }

        if (!state.innerAddress.isEmpty() || !state.pcscf.isEmpty()) {
            techLine.setText("Tunnel IP: " + state.innerAddress + "   ·   P-CSCF: " + state.pcscf);
            techLine.setVisibility(View.VISIBLE);
        } else {
            techLine.setVisibility(View.GONE);
        }

        // WWAN badge on SIM card
        if (isolated) {
            UiKit.styleBadge(ctx, simWwanBadge, "Unregistered (Safe)", R.color.voany_ok, R.color.voany_ok_soft, true);
        } else if (regWwan) {
            UiKit.styleBadge(ctx, simWwanBadge, state.networkState + " (Blocked)", R.color.voany_err, R.color.voany_err_soft, true);
        } else {
            UiKit.styleBadge(ctx, simWwanBadge, "Unknown", R.color.voany_idle, R.color.voany_idle_soft, true);
        }

        // Properly sync ALL running-locked controls (fixes old bug where ipv6 switch stayed enabled!)
        simSpinner.setEnabled(!state.running);
        simHint.setText(state.running
                ? "Stop service to switch SIM or tunnel backend."
                : "Selected SIM must show Unregistered (Safe) on WWAN before starting.");
        updatingSwitches = true;
        lwipSwitch.setEnabled(!state.running);
        ipv6Switch.setEnabled(!state.running);
        paniCountrySwitch.setEnabled(!state.running);
        paniCountryInput.setEnabled(!state.running);
        lwipSwitch.setChecked(VoAny.preferences().getBoolean("lwip", true));
        ipv6Switch.setChecked(VoAny.preferences().getBoolean("preferIpv6", false));
        socks5Switch.setEnabled(!state.running);
        socks5Switch.setChecked(VoAny.preferences().getBoolean("socks5", false));
        socks5HostInput.setEnabled(!state.running);
        socks5PortInput.setEnabled(!state.running);
        socks5DnsInput.setEnabled(!state.running);
        socks5UserInput.setEnabled(!state.running);
        socks5PasswordInput.setEnabled(!state.running);
        paniCountrySwitch.setChecked(VoAny.preferences().getBoolean("paniCountryEnable", true));
        updatingSwitches = false;
    }

    void refreshSystemCallingCard() {
        boolean sysEnabled = TelecomBridge.isSystemAccountEnabled();
        boolean usingSys = TelecomBridge.usingSystemCalling();
        boolean hasCallPerm = TelecomBridge.hasCallPhonePermission();

        if (usingSys && hasCallPerm) {
            UiKit.styleBadge(ctx, sysCallBadge, "System Phone Active", R.color.voany_ok, R.color.voany_ok_soft, true);
            sysCallDesc.setText("Calls integrate directly with the native Android Phone UI, lockscreen, Bluetooth, and system Call Log.");
        } else if (usingSys) {
            UiKit.styleBadge(ctx, sysCallBadge, "Needs CALL_PHONE", R.color.voany_warn, R.color.voany_warn_soft, true);
            sysCallDesc.setText("System calling account is enabled! Grant CALL_PHONE so outgoing calls from VoAny also open the native Phone UI.");
        } else if (sysEnabled) {
            UiKit.styleBadge(ctx, sysCallBadge, "In-App Preferred", R.color.voany_idle, R.color.voany_idle_soft, false);
            sysCallDesc.setText("System calling account is enabled, but you chose VoAny's in-app call screen.");
        } else {
            UiKit.styleBadge(ctx, sysCallBadge, "In-App Fallback", R.color.voany_warn, R.color.voany_warn_soft, false);
            sysCallDesc.setText("Tap 'Open Calling Accounts' and enable 'VoAny IMS' to integrate calls natively into Android's system Phone app.");
        }

        updatingSwitches = true;
        preferSystemSwitch.setChecked(TelecomBridge.preferSystemCalling());
        updatingSwitches = false;
        allowCallPhoneBtn.setVisibility(sysEnabled && !hasCallPerm ? View.VISIBLE : View.GONE);
    }

    void refreshPermissions() {
        permRow.removeAllViews();
        addPermRow("Microphone (voice calls)",
                ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
                () -> host.onRequestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 20));

        if (Build.VERSION.SDK_INT >= 33) {
            addPermRow("Notifications (calls & SMS)",
                    ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
                    () -> host.onRequestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 20));
        }

        addPermRow("Place calls (System Phone)",
                ctx.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED,
                () -> host.onRequestPermissions(new String[]{Manifest.permission.CALL_PHONE}, 24));

        addPermRow("Contacts (caller ID & list)",
                ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED,
                () -> host.onRequestPermissions(new String[]{Manifest.permission.READ_CONTACTS}, 23));

        if (Build.VERSION.SDK_INT >= 34) {
            boolean fsi = ctx.getSystemService(NotificationManager.class).canUseFullScreenIntent();
            addPermRow("Full-screen incoming calls", fsi, () -> {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                        Uri.parse("package:" + ctx.getPackageName()));
                ctx.startActivity(i);
            });
        }
    }

    private void addPermRow(String title, boolean granted, Runnable requestAction) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));

        row.addView(UiKit.text(ctx, title, 13, R.color.voany_ink, false),
                new LinearLayout.LayoutParams(0, -2, 1f));

        TextView chip = UiKit.text(ctx, "", 11, R.color.voany_ok, true);
        if (granted) {
            UiKit.styleBadge(ctx, chip, "Granted", R.color.voany_ok, R.color.voany_ok_soft, false);
        } else {
            UiKit.styleBadge(ctx, chip, "Allow", R.color.voany_primary, R.color.voany_primary_soft, false);
            chip.setOnClickListener(v -> requestAction.run());
        }
        row.addView(chip);
        permRow.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }

    void loadSims(boolean explicitUserTap) {
        if (!SimBridge.isConnected()) {
            SimBridge.bind(ctx);
            if (sims.isEmpty()) {
                ArrayAdapter<String> adapter = new ArrayAdapter<>(ctx,
                        android.R.layout.simple_spinner_dropdown_item,
                        Collections.singletonList("Connecting to Shizuku SIM service..."));
                simSpinner.setOnItemSelectedListener(null);
                simSpinner.setAdapter(adapter);
            }
            if (explicitUserTap) host.onToast("Binding Shizuku SIM service...");
            return;
        }
        final int request = ++simLoadGeneration;
        VoAny.subscriptions(list -> main.post(() -> {
            if (request != simLoadGeneration) return;
            loadingSpinner = true;
            sims.clear();
            sims.addAll(list);
            List<String> labels = new ArrayList<>();
            labels.add(list.isEmpty() ? "No active SIMs found" : "Select a SIM...");
            for (Bundle b : list) {
                labels.add("SIM " + (b.getInt("slot") + 1) + " · " + b.getString("carrier"));
            }
            simSpinner.setOnItemSelectedListener(null);
            simSpinner.setAdapter(new ArrayAdapter<>(ctx, android.R.layout.simple_spinner_dropdown_item, labels));
            int selected = 0;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).getInt("id") == VoAny.subscription()) selected = i + 1;
            }
            simSpinner.setSelection(selected);
            simSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                    if (loadingSpinner || position < 1 || position > sims.size()) return;
                    int sub = sims.get(position - 1).getInt("id");
                    if (sub != VoAny.subscription()) {
                        try {
                            VoAny.select(sub);
                            syncOverridesFromPrefs();
                        } catch (Exception e) {
                            host.onToast(e.getMessage());
                        }
                    }
                }
                @Override public void onNothingSelected(AdapterView<?> parent) {}
            });
            simSpinner.post(() -> { if (request == simLoadGeneration) loadingSpinner = false; });
        }), error -> main.post(() -> {
            if (request == simLoadGeneration && explicitUserTap) host.onToast(error);
        }));
    }

    private int dp(int n) { return UiKit.dp(ctx, n); }
}
