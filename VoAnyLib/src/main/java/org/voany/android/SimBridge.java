package org.voany.android;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import org.voany.lib.MobilityLog;
import java.util.Arrays;
import java.util.concurrent.*;
import rikka.shizuku.Shizuku;

public final class SimBridge {
    public static final int MOBILITY_CAPABILITY = 0;
    public static final int MOBILITY_PROBE_OK = 1;
    public static final int MOBILITY_VERIFIED = 2;
    public static final int MOBILITY_RETRANSMIT = 3;
    public static final int MOBILITY_TIMEOUT = 4;
    public static final int MOBILITY_NO_PATH = 5;
    public static final int MOBILITY_ENDPOINT_UPDATED = 6;

    public interface ConnectionListener {
        void onSimBridgeChanged(boolean connected);
    }

    public interface MobilityListener {
        void onMobilityEvent(boolean mobikeSupported, int eventType, long generation, int detail);
    }

    private static volatile ISimBridge service;
    private static volatile int subscriptionId = -1;
    public static volatile int tunnelSubscription = -1;
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static final ExecutorService cleanup = Executors.newSingleThreadExecutor();
    private static final CopyOnWriteArrayList<ConnectionListener> connectionListeners = new CopyOnWriteArrayList<>();
    private static final CopyOnWriteArrayList<MobilityListener> mobilityListeners = new CopyOnWriteArrayList<>();

    public static volatile String akaState = "Not tested";
    public static volatile String pcscf = "Not received";
    public static volatile String innerAddress = "Not assigned";
    public static volatile boolean mobikeSupported;
    public static volatile long ikeResponses;
    public static volatile long verifiedGeneration;
    public static volatile int outerFamily;

    private static final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ISimBridge.Stub.asInterface(binder);
            MobilityLog.add("SIM", "Shizuku SIM service connected");
            for (ConnectionListener l : connectionListeners) {
                try { l.onSimBridgeChanged(true); } catch (Exception ignored) {}
            }
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            service = null;
            MobilityLog.add("SIM", "Shizuku SIM service disconnected");
            for (ConnectionListener l : connectionListeners) {
                try { l.onSimBridgeChanged(false); } catch (Exception ignored) {}
            }
        }
    };

    public static void addConnectionListener(ConnectionListener listener) {
        if (listener != null) connectionListeners.addIfAbsent(listener);
    }

    public static void removeConnectionListener(ConnectionListener listener) {
        connectionListeners.remove(listener);
    }

    public static void addMobilityListener(MobilityListener listener) {
        if (listener != null) mobilityListeners.addIfAbsent(listener);
    }

    public static void removeMobilityListener(MobilityListener listener) {
        mobilityListeners.remove(listener);
    }

    public static boolean isConnected() {
        ISimBridge bridge = service;
        return bridge != null && bridge.asBinder().pingBinder();
    }

    public static void bind(Context context) {
        if (subscriptionId < 0) {
            subscriptionId = context.getSharedPreferences("voany", Context.MODE_PRIVATE).getInt("subscription", -1);
            tunnelSubscription = subscriptionId;
        }
        if (!Shizuku.pingBinder() || Shizuku.checkSelfPermission() != 0) return;
        if (isConnected()) return;
        Shizuku.bindUserService(new Shizuku.UserServiceArgs(
                new ComponentName(context, SimUserService.class))
                .daemon(false).processNameSuffix("sim").debuggable(false).version(13), connection);
    }

    public static ISimBridge get() {
        ISimBridge bridge = service;
        if (bridge == null || !bridge.asBinder().pingBinder()) {
            throw new IllegalStateException("Shizuku SIM service is not connected");
        }
        return bridge;
    }

    public static void select(int id) { subscriptionId = id; }

    public static Bundle check() throws Exception { return check(subscriptionId); }

    public static Bundle check(int id) throws Exception {
        if (id < 0) throw new IllegalStateException("Select a SIM explicitly before connecting");
        Bundle sim = get().getSim(id);
        if (!sim.getBoolean("ready")) throw new IllegalStateException("Selected SIM must be READY");
        if (!sim.getBoolean("isolated")) throw new IllegalStateException("Selected SIM WWAN must be NOT_REGISTERED");
        if (sim.getString("nai") == null) throw new IllegalStateException("SIM EAP identity is unavailable");
        return sim;
    }

    /** Called on a charon worker. Binder calls have a bounded wait; never run on the UI thread. */
    public static synchronized byte[] authenticate(byte[] rand, byte[] autn) {
        Future<byte[]> pending = worker.submit(() -> {
            try {
                check();
                return get().authenticate(subscriptionId, rand, autn);
            } finally {
                Arrays.fill(rand, (byte) 0); Arrays.fill(autn, (byte) 0);
            }
        });
        try {
            byte[] response = pending.get(20, TimeUnit.SECONDS);
            akaState = AkaCodec.validate(response) == 0xdb ? "SUCCESS (USIM RES/CK/IK)" : "SYNC FAILURE (AUTS)";
            return response;
        } catch (Exception e) {
            // Cancel cannot interrupt Binder. Wipe any response that arrives after the timeout.
            cleanup.submit(() -> {
                try { Arrays.fill(pending.get(), (byte) 0); } catch (Exception ignored) {}
            });
            Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
            if (cause instanceof TimeoutException) akaState = "FAILED (SIM timeout)";
            else if (cause instanceof SecurityException) akaState = "FAILED (telephony permission denied)";
            else if (cause instanceof IllegalStateException) akaState = "FAILED (" + cause.getMessage() + ")";
            else if (cause instanceof IllegalArgumentException) akaState = "FAILED (invalid subscription or AKA response)";
            else akaState = "FAILED (SIM IPC: " + cause.getClass().getSimpleName() + ")";
            return null;
        }
    }

    public static synchronized void onPcscf(String address) {
        if (pcscf.equals("Not received")) pcscf = address;
        else if (!Arrays.asList(pcscf.split(", ")).contains(address)) pcscf += ", " + address;
    }

    public static synchronized void onInnerAddress(String address) {
        if (innerAddress.equals("Not assigned")) innerAddress = address;
        else if (!Arrays.asList(innerAddress.split(", ")).contains(address)) innerAddress += ", " + address;
    }

    public static synchronized void beginInnerAddresses() { innerAddress = "Not assigned"; }

    public static synchronized void resetTunnel() {
        pcscf = "Not received";
        innerAddress = "Not assigned";
        mobikeSupported = false;
        verifiedGeneration = 0;
        outerFamily = 0;
    }

    public static synchronized void onIkeMobility(boolean supported, boolean response) {
        mobikeSupported = supported;
        if (response) ikeResponses++;
    }

    /** Called from native android_service.c via JNI with strict RFC 4555 event classification. */
    public static void onIkeMobilityEvent(boolean supported, int eventType, long generation, int detail) {
        synchronized (SimBridge.class) {
            mobikeSupported = supported;
            if (eventType == MOBILITY_VERIFIED) {
                ikeResponses++;
                if (generation > verifiedGeneration) {
                    verifiedGeneration = generation;
                }
            }
        }
        for (MobilityListener l : mobilityListeners) {
            try { l.onMobilityEvent(supported, eventType, generation, detail); } catch (Exception ignored) {}
        }
    }
}
