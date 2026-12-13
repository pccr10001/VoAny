package li.power.app.voany;

import android.Manifest;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.telecom.*;
import org.voany.android.ims.ImsController;
import org.voany.lib.*;
import java.util.Arrays;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dual-mode Android Telecom integration:
 * 1. Primary: System-managed PhoneAccount (CAPABILITY_CALL_PROVIDER) for native System Dialer,
 *    native InCallUI, native Call Log, Bluetooth/Car/Watch controls, and proximity sensor.
 * 2. Fallback: Self-managed PhoneAccount (CAPABILITY_SELF_MANAGED) so calling works out-of-the-box
 *    even before the user toggles VoAny IMS on in Android Calling Accounts.
 */
public final class TelecomBridge {
    private static final String PREF_PREFER_SYSTEM = "preferSystemCalling";
    private static Context app;
    private static final Handler main = new Handler(Looper.getMainLooper());
    static VoAnyConnection connection, lastEnded;
    private static boolean announced, registered;
    private static final CopyOnWriteArrayList<Runnable> observers = new CopyOnWriteArrayList<>();

    public static PhoneAccountHandle systemAccount() {
        return new PhoneAccountHandle(new ComponentName(app, VoAnyConnectionService.class), "voany.system");
    }

    public static PhoneAccountHandle selfAccount() {
        return new PhoneAccountHandle(new ComponentName(app, VoAnyConnectionService.class), "voany.self");
    }

    /** Returns whichever account is currently active (system-managed when enabled, else self-managed). */
    public static PhoneAccountHandle account() {
        return usingSystemCalling() ? systemAccount() : selfAccount();
    }

    public static void addObserver(Runnable observer) {
        if (observer != null) observers.addIfAbsent(observer);
    }

    public static void removeObserver(Runnable observer) {
        observers.remove(observer);
    }

    static void notifyObservers() {
        main.post(() -> {
            for (Runnable r : observers) {
                try { r.run(); } catch (Exception ignored) {}
            }
        });
    }

    public static void initialize(Context context) {
        app = context.getApplicationContext();
        TelecomManager telecom = app.getSystemService(TelecomManager.class);
        try {
            telecom.unregisterPhoneAccount(new PhoneAccountHandle(new ComponentName(app, VoAnyConnectionService.class), "voany"));
        } catch (Exception ignored) {}

        // 1. Register system-managed Call Provider PhoneAccount for native Android Phone integration
        try {
            PhoneAccount systemAcct = PhoneAccount.builder(systemAccount(), "VoAny IMS")
                    .setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER)
                    .setShortDescription("IMS calling over any network via VoAny")
                    .setHighlightColor(0xFF0F766E)
                    .setIcon(Icon.createWithResource(app, R.mipmap.ic_launcher))
                    .setSupportedUriSchemes(Arrays.asList(PhoneAccount.SCHEME_TEL, PhoneAccount.SCHEME_SIP))
                    .build();
            telecom.registerPhoneAccount(systemAcct);
        } catch (Exception e) {
            MobilityLog.add("CALL", "System PhoneAccount registration skipped: " + e.getMessage());
        }

        // 2. Register self-managed fallback PhoneAccount with native Call Log integration
        //    (same EXTRA_LOG_SELF_MANAGED_CALLS flag used by Google Meet & WhatsApp)
        try {
            Bundle selfExtras = new Bundle();
            selfExtras.putBoolean(PhoneAccount.EXTRA_LOG_SELF_MANAGED_CALLS, true);
            PhoneAccount selfAcct = PhoneAccount.builder(selfAccount(), "VoAny")
                    .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                    .setShortDescription("IMS calling via VoAny")
                    .setHighlightColor(0xFF0F766E)
                    .setIcon(Icon.createWithResource(app, R.mipmap.ic_launcher))
                    .setSupportedUriSchemes(Arrays.asList(PhoneAccount.SCHEME_TEL, PhoneAccount.SCHEME_SIP))
                    .setExtras(selfExtras)
                    .build();
            telecom.registerPhoneAccount(selfAcct);
            registered = true;
        } catch (Exception e) {
            MobilityLog.add("CALL", "Self-managed PhoneAccount registration failed: " + e.getMessage());
        }

        CallPresentation.initialize(app);
        ImsController.callObservers.add((state, caller) -> main.post(() -> changed(state, caller)));
    }

    public static boolean enabled() {
        return registered || isSystemAccountEnabled();
    }

    public static boolean preferSystemCalling() {
        return app == null || VoAny.preferences().getBoolean(PREF_PREFER_SYSTEM, true);
    }

    public static void setPreferSystemCalling(boolean prefer) {
        if (app == null) return;
        VoAny.preferences().edit().putBoolean(PREF_PREFER_SYSTEM, prefer).apply();
        notifyObservers();
    }

    public static boolean isSystemAccountEnabled() {
        if (app == null) return false;
        try {
            TelecomManager telecom = app.getSystemService(TelecomManager.class);
            PhoneAccount acct = telecom.getPhoneAccount(systemAccount());
            return acct != null && acct.isEnabled();
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean usingSystemCalling() {
        return preferSystemCalling() && isSystemAccountEnabled();
    }

    public static boolean hasCallPhonePermission() {
        return app != null && app.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED;
    }

    public static void openSystemCallingAccountSettings(Context context) {
        try {
            Intent intent = new Intent(TelecomManager.ACTION_CHANGE_PHONE_ACCOUNTS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Exception e) {
            Intent fallback = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + context.getPackageName()));
            fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(fallback);
        }
    }

    public static VoAnyConnection activeConnection() {
        VoAnyConnection c = connection;
        return c != null && c.getState() != Connection.STATE_DISCONNECTED ? c : null;
    }

    public static void placeCall(String rawNumber) {
        if (!VoAny.ready()) {
            throw new IllegalStateException(VoAny.isMigrating()
                    ? "Switching network via MOBIKE — wait a moment and try again"
                    : "IMS is not ready yet");
        }
        if (!enabled()) throw new IllegalStateException("Telecom account is unavailable");
        String number = rawNumber == null ? "" : rawNumber.replaceAll("[\\s\\-()]", "");
        if (!number.matches("\\+?[0-9]{2,20}")) throw new IllegalArgumentException("Enter a valid phone number");
        TelecomManager manager = app.getSystemService(TelecomManager.class);
        if (app.getSystemService(android.telephony.TelephonyManager.class).isEmergencyNumber(number)) {
            throw new IllegalArgumentException("Use the native cellular dialer for emergency numbers");
        }

        // Use system-managed account when enabled + CALL_PHONE granted; otherwise fall back cleanly to self-managed
        boolean useSystem = usingSystemCalling() && hasCallPhonePermission();
        PhoneAccountHandle target = useSystem ? systemAccount() : selfAccount();
        if (!useSystem && !manager.isOutgoingCallPermitted(target)) {
            throw new IllegalStateException("Another call is currently active");
        }
        Bundle extras = new Bundle();
        extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, target);
        try {
            MobilityLog.add("CALL", "Placing " + (useSystem ? "system-managed" : "in-app") + " call to " + number);
            manager.placeCall(Uri.fromParts("tel", number, null), extras);
        } catch (SecurityException e) {
            if (useSystem && registered) {
                // Seamless fallback to self-managed if OEM restricted CALL_PHONE on provider account
                Bundle fallback = new Bundle();
                fallback.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, selfAccount());
                manager.placeCall(Uri.fromParts("tel", number, null), fallback);
            } else {
                throw new IllegalStateException("Android denied the VoAny Telecom call", e);
            }
        }
    }

    private static String extractCallerNumber(String caller) {
        if (caller == null) return null;
        Matcher m = Pattern.compile("(?:sips?|tel):([^@;>]+)", Pattern.CASE_INSENSITIVE).matcher(caller);
        return m.find() ? m.group(1) : null;
    }

    private static void changed(String state, String caller) {
        if (state.equals("Incoming call / Ringing") && !announced && connection == null) {
            PhoneAccountHandle target = account();
            TelecomManager telecom = app.getSystemService(TelecomManager.class);
            if (!enabled() || (target.equals(selfAccount()) && !telecom.isIncomingCallPermitted(target))) {
                VoAny.reject();
                MobilityLog.add("CALL", "Incoming call rejected: Android Telecom not permitted");
                return;
            }
            announced = true;
            Bundle extras = new Bundle();
            String num = extractCallerNumber(caller);
            if (num != null) {
                extras.putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, Uri.fromParts("tel", num, null));
            }
            try {
                MobilityLog.add("CALL", "Announcing incoming call via " + (target.equals(systemAccount()) ? "system Phone UI" : "in-app UI"));
                telecom.addNewIncomingCall(target, extras);
            } catch (Exception e) {
                // If system account unexpectedly fails, fall back once to self-managed
                if (target.equals(systemAccount()) && registered) {
                    try {
                        telecom.addNewIncomingCall(selfAccount(), extras);
                        return;
                    } catch (Exception ignored) {}
                }
                announced = false;
                VoAny.reject();
                MobilityLog.add("CALL", "addNewIncomingCall failed: " + e.getMessage());
            }
            return;
        }

        if (connection != null) {
            connection.updateDetail(state);
            if (state.startsWith("Connected")) {
                connection.markActive();
            } else if (state.startsWith("On hold")) {
                if (connection.getState() != Connection.STATE_HOLDING) connection.setOnHold();
            } else if (state.equals("Ringing") && connection.getState() == Connection.STATE_DIALING) {
                connection.setDialing();
            } else if (isTerminalState(state)) {
                int code;
                if (state.equals("Incoming call cancelled")) {
                    code = DisconnectCause.MISSED;
                } else if (state.startsWith("Incoming call declined") || state.startsWith("Incoming call rejected")) {
                    code = DisconnectCause.REJECTED;
                } else if (isErrorState(state)) {
                    code = DisconnectCause.ERROR;
                } else {
                    code = DisconnectCause.REMOTE;
                }
                VoAnyConnection active = connection;
                connection = null;
                announced = false;
                active.finish(code, humanReason(state));
            }
        } else if (isTerminalState(state)) {
            announced = false;
        }
        notifyObservers();
    }

    private static boolean isTerminalState(String state) {
        return state.startsWith("Ended")
                || state.startsWith("Failed:")
                || state.startsWith("Incoming call failed")
                || state.startsWith("Incoming call ended")
                || state.startsWith("Incoming call rejected")
                || state.startsWith("Incoming call declined")
                || state.equals("Incoming call cancelled")
                || state.startsWith("Hangup not confirmed")
                || state.equals("Idle");
    }

    private static boolean isErrorState(String state) {
        return state.startsWith("Failed") || state.contains("failed") || state.contains("not confirmed");
    }

    private static String humanReason(String raw) {
        if (raw == null || raw.isEmpty() || "Idle".equals(raw)) return "Call ended";
        if (raw.startsWith("Ended by peer")) return "Remote party hung up";
        if (raw.startsWith("Ended / BYE 200")) return "Call ended";
        if (raw.startsWith("Ended / cancelled")) return "Call cancelled";
        if (raw.equals("Incoming call cancelled")) return "Missed call";
        if (raw.startsWith("Incoming call declined")) return "Declined";
        if (raw.startsWith("Failed: INVITE rejected:")) return raw.substring("Failed: ".length());
        return raw;
    }

    static void released(VoAnyConnection ended) {
        if (connection == ended) {
            connection = null;
            announced = false;
        }
        notifyObservers();
    }

    private TelecomBridge() {}
}
