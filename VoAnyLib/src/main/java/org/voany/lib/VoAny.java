package org.voany.lib;

import android.content.*;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import org.voany.android.SimBridge;
import org.voany.android.ims.ImsController;
import org.voany.android.net.Lwip;
import rikka.shizuku.Shizuku;

/** Public library facade. UI callers never own the IKE/SIP/socket lifecycle. */
public final class VoAny {
    public interface StateListener {
        void onStateChanged(VoAnyState state);
    }

    private static Context app;
    private static final ExecutorService io = Executors.newSingleThreadExecutor();
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<StateListener> listeners = new CopyOnWriteArrayList<>();

    public static volatile String network = "UNKNOWN", message = "Service stopped";
    public static volatile boolean running, epdg, sip;
    private static volatile VoAnyState currentState = VoAnyState.initial();
    private static volatile boolean networkRefreshInFlight;

    static {
        SimBridge.addConnectionListener(connected -> {
            if (connected) refreshNetwork();
            publishIdleSnapshot();
        });
    }

    public static void initialize(Context context) {
        app = context.getApplicationContext();
        publishIdleSnapshot();
    }

    public static Context context() {
        if (app == null) throw new IllegalStateException("VoAny.initialize is required");
        return app;
    }

    public static SharedPreferences preferences() {
        return context().getSharedPreferences("voany", Context.MODE_PRIVATE);
    }

    /** Human-readable tunnel backend label for state/status surfaces. */
    public static String backendLabel() {
        if (!preferences().getBoolean("lwip", true)) return "Android VPN";
        return preferences().getBoolean("socks5", false) ? "lwIP + SOCKS5" : "lwIP";
    }

    public static boolean authorized() {
        try {
            return Shizuku.pingBinder() && Shizuku.checkSelfPermission() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    public static int subscription() {
        return app == null ? -1 : preferences().getInt("subscription", -1);
    }

    public static VoAnyState state() {
        return currentState;
    }

    public static void addListener(StateListener listener) {
        if (listener == null) return;
        listeners.addIfAbsent(listener);
        final VoAnyState snap = currentState;
        main.post(() -> {
            if (listeners.contains(listener)) {
                try { listener.onStateChanged(snap); } catch (Exception ignored) {}
            }
        });
    }

    public static void removeListener(StateListener listener) {
        listeners.remove(listener);
    }

    static void publishState(VoAnyState next) {
        if (next == null) return;
        currentState = next;
        running = next.running;
        epdg = next.epdgConnected;
        sip = next.sipRegistered;
        network = next.networkState;
        message = next.message;
        main.post(() -> {
            VoAnyState latest = currentState;
            for (StateListener l : listeners) {
                try { l.onStateChanged(latest); } catch (Exception ignored) {}
            }
        });
    }

    public static void publishIdleSnapshot() {
        if (running || app == null) return;
        boolean auth = authorized();
        boolean simConn = SimBridge.isConnected();
        int sub = subscription();
        String net = network;
        String backend = backendLabel();
        VoAnyState.Phase phase;
        String msg = message;
        if (!auth) {
            phase = VoAnyState.Phase.ERROR;
            if (msg == null || msg.isEmpty() || "Service stopped".equals(msg)) {
                msg = "Shizuku authorization required";
            }
        } else if (NetworkPolicy.registered(net)) {
            phase = VoAnyState.Phase.BLOCKED_WWAN;
            msg = "SIM is registered on cellular (" + net + ") — ePDG blocked";
        } else {
            phase = VoAnyState.Phase.STOPPED;
        }
        publishState(new VoAnyState(
                phase, false, false, false, false, false,
                auth, simConn, sub, net, msg, "", "", backend, "", ""));
    }

    public static void select(int id) {
        if (running) throw new IllegalStateException("Stop service before changing SIM");
        preferences().edit().putInt("subscription", id).apply();
        SimBridge.select(id);
        network = "UNKNOWN";
        publishIdleSnapshot();
        refreshNetwork();
    }

    public static void subscriptions(Consumer<List<Bundle>> success, Consumer<String> failure) {
        io.execute(() -> {
            try {
                success.accept(SimBridge.get().getSubscriptions());
            } catch (Exception e) {
                failure.accept(e.getMessage());
            }
        });
    }

    public static void refreshNetwork() {
        if (running || !authorized() || subscription() < 0 || networkRefreshInFlight) return;
        final int selected = subscription();
        networkRefreshInFlight = true;
        io.execute(() -> {
            try {
                String result = SimBridge.get().getRegistration(selected).getString("registration", "UNKNOWN");
                if (!running && subscription() == selected) {
                    network = result;
                    publishIdleSnapshot();
                }
            } catch (Exception e) {
                android.util.Log.w("VoAnySIM", "refreshNetwork failed", e);
                if (!running && subscription() == selected) {
                    network = "UNKNOWN";
                    publishIdleSnapshot();
                }
            } finally {
                networkRefreshInFlight = false;
            }
        });
    }

    public static void start() {
        if (!authorized()) throw new IllegalStateException("Start Shizuku and authorize VoAny first");
        if (subscription() < 0) throw new IllegalStateException("Select a SIM in Settings");
        if (NetworkPolicy.registered(network)) throw new IllegalStateException("Network Registered: ePDG is disabled");
        if (running) return;
        running = true;
        message = "Starting service...";
        String backend = backendLabel();
        publishState(new VoAnyState(
                VoAnyState.Phase.STARTING, true, false, false, false, false,
                true, SimBridge.isConnected(), subscription(), network,
                "Starting service...", "", "", backend, "", ""));
        context().startForegroundService(new Intent(context(), VoAnyService.class));
    }

    public static void stop() {
        if (app == null) return;
        preferences().edit().putBoolean("serviceWanted", false).apply();
        VoAnyService.requestStop("Service stopped");
        context().stopService(new Intent(context(), VoAnyService.class));
        if (!running) {
            message = "Service stopped";
            publishIdleSnapshot();
        }
    }

    public static boolean ready() {
        VoAnyState s = currentState;
        if (s != null && s.running == running) {
            return s.readyForCalls();
        }
        return running && epdg && sip && "NOT_REGISTERED".equals(network);
    }

    public static boolean isMigrating() {
        VoAnyState s = currentState;
        return s != null && s.running && s.pathChanging;
    }

    public static void dial(String number) { ImsController.dial(context(), number); }
    public static void answer() { ImsController.answer(); }
    public static void reject() { ImsController.reject(); }
    public static void hangup() { ImsController.hangup(); }
    public static void setHold(boolean hold) { ImsController.setHold(hold); }
    public static void sendDtmf(char digit) { ImsController.sendDtmf(digit); }

    public static void sendSms(String number, String text, boolean deliveryReport,
                               LongConsumer queued, Consumer<String> failure) {
        if (!ready()) throw new IllegalStateException("IMS is not ready for SMS");
        ImsController.sendSms(number, text, deliveryReport, queued, failure);
    }

    public static void messages(Consumer<List<org.voany.android.sms.SmsStore.Message>> result,
                                Consumer<String> failure) {
        final int selected = subscription();
        io.execute(() -> {
            try {
                result.accept(org.voany.android.sms.SmsStore.get(context()).list(selected));
            } catch (Exception e) {
                failure.accept("Cannot read IMS messages: " + e.getClass().getSimpleName());
            }
        });
    }

    public static void smsc(Consumer<String> result, Consumer<String> failure) {
        final int selected = subscription();
        io.execute(() -> {
            try {
                result.accept(SimBridge.get().getSim(selected).getString("smsc", ""));
            } catch (Exception e) {
                failure.accept("Cannot read selected SIM SMSC: " + e.getClass().getSimpleName());
            }
        });
    }

    private VoAny() {}
}
