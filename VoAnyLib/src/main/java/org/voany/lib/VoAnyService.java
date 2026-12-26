package org.voany.lib;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.net.*;
import android.os.*;
import org.strongswan.android.data.*;
import org.strongswan.android.logic.*;
import org.voany.android.*;
import org.voany.android.ims.ImsController;
import org.voany.android.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Foreground owner of registration policy, MOBIKE path tracking, native tunnel and IMS lifetime. */
public final class VoAnyService extends Service implements VpnStateService.VpnStateListener {
    public static final String STOP = "org.voany.lib.STOP";
    public static final int NOTIFICATION_ID = 201;
    private static final String CHANNEL = "voany.connection";
    private static final long TEARDOWN_SAFETY_MS = 5_000L;
    private static final long CONNECT_HANDOFF_SAFETY_MS = 10_000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService io = Executors.newSingleThreadScheduledExecutor();
    private VpnStateService vpn;
    private NetworkPathTracker pathTracker;

    private boolean bound, watched, connecting, pendingConnect, imsStarted, tearingDown;
    private long pendingConnectSince, vpnConnIdAtConnect, tearingDownSince;
    private volatile boolean destroyed, stopping;
    private volatile long generation;
    private IBinder watchedBinder;
    private volatile Socks5TunnelRelay socksRelay;
    private long nextAttempt, started;

    private NetworkPaths.Candidate activePath;
    private long activePathGen;
    private boolean pathChanging, pathProbeOk;
    private long pathTargetGen, pathDeadline, pathOutageStart;
    private int imsFailures;
    private long nextImsAttempt;
    private final Map<String, Long> failedGateways = new ConcurrentHashMap<>();
    private volatile String lastGatewayIp;
    private volatile boolean lastGatewayHasAlternate;

    private int subscription;
    private String notificationText = "";
    private Notification callNotification;
    private volatile Notification activeNotification;
    private static VoAnyService instance;

    private final Runnable advanceTask = this::advance;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            vpn = ((VpnStateService.LocalBinder) b).getService();
            vpn.registerListener(VoAnyService.this);
            advance();
        }
        @Override public void onServiceDisconnected(ComponentName n) {
            vpn = null;
            shutdown("Tunnel service disconnected");
        }
    };

    private final ISimStateListener sink = new ISimStateListener.Stub() {
        @Override public void onRegistrationChanged(int id, String registration, boolean ready, boolean isolated) {
            main.post(() -> {
                if (!stopping && !destroyed && id == subscription) {
                    applyNetwork(registration, ready && isolated);
                }
            });
        }
    };

    private final SimBridge.ConnectionListener simConnectionListener = connected -> main.post(() -> {
        if (!stopping && !destroyed) {
            if (connected) {
                io.execute(this::poll);
            }
            advance();
        }
    });

    private final Consumer<String> imsStateObserver = imsState -> main.post(() -> {
        if (!stopping && !destroyed) {
            if (imsState != null && imsState.startsWith("REGISTERED")) {
                imsFailures = 0;
            }
            advance();
        }
    });

    private final SimBridge.MobilityListener mobilityListener = (supported, eventType, gen, detail) ->
            main.post(() -> handleMobilityEvent(supported, eventType, gen, detail));

    @Override
    public void onCreate() {
        super.onCreate();
        VoAny.initialize(this);
        instance = this;
        VoAny.running = true;
        subscription = VoAny.subscription();
        started = SystemClock.elapsedRealtime();

        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(
                new NotificationChannel(CHANNEL, "VoAny connection", NotificationManager.IMPORTANCE_LOW));
        nm.cancel(CharonVpnService.VPN_STATE_NOTIFICATION_ID);
        updateNotification("Starting VoAny", ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);

        if (subscription < 0) {
            shutdown("Select a SIM in Settings first");
            return;
        }

        NetworkManager.externallyManaged = true;
        SimBridge.addConnectionListener(simConnectionListener);
        SimBridge.addMobilityListener(mobilityListener);
        ImsController.stateObservers.add(imsStateObserver);
        SimBridge.bind(this);

        pathTracker = new NetworkPathTracker(this, this::onPathCommitted);
        pathTracker.start();
        activePath = pathTracker.current();
        activePathGen = pathTracker.currentGeneration();

        bound = bindService(new Intent(this, VpnStateService.class), connection, BIND_AUTO_CREATE);
        publish(VoAnyState.Phase.STARTING, "Verifying SIM isolation...");
        io.scheduleWithFixedDelay(this::poll, 0, 1, TimeUnit.SECONDS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && STOP.equals(intent.getAction())) {
            shutdown("Service stopped");
            return START_NOT_STICKY;
        }
        if (stopping) return START_NOT_STICKY;
        VoAny.preferences().edit().putBoolean("serviceWanted", true).apply();
        return START_STICKY;
    }

    static void requestStop(String reason) {
        VoAnyService svc = instance;
        if (svc != null) {
            svc.main.post(() -> svc.shutdown(reason));
        }
    }

    private void poll() {
        if (destroyed || stopping) return;
        if (!VoAny.authorized()) {
            main.post(() -> shutdown("Shizuku is not running or permission was revoked"));
            return;
        }
        try {
            ISimBridge bridge = SimBridge.get();
            Bundle registration = bridge.getRegistration(subscription);
            if ((!watched || watchedBinder != bridge.asBinder()) && !stopping && !destroyed) {
                bridge.watchRegistration(subscription, sink);
                watched = true;
                watchedBinder = bridge.asBinder();
                if (stopping || destroyed) {
                    SimBridge.get().watchRegistration(subscription, null);
                    return;
                }
            }
            main.post(() -> {
                if (!destroyed && !stopping) {
                    applyNetwork(registration.getString("registration", "UNKNOWN"),
                            registration.getBoolean("ready") && registration.getBoolean("isolated"));
                    advance();
                }
            });
        } catch (Exception e) {
            android.util.Log.w("VoAnySIM", "poll failed", e);
            String detail = e.getMessage();
            String summary = (detail == null || detail.isEmpty())
                    ? e.getClass().getSimpleName()
                    : e.getClass().getSimpleName() + ": " + detail;
            main.post(() -> {
                if (destroyed || stopping) return;
                VoAny.network = "UNKNOWN";
                if (VoAny.epdg || connecting || pendingConnect || SystemClock.elapsedRealtime() - started > 10_000L) {
                    shutdown("Cannot verify SIM registration: " + summary);
                } else {
                    SimBridge.bind(this);
                    publish(VoAnyState.Phase.STARTING, "Waiting for Shizuku SIM service...");
                }
            });
        }
    }

    private void applyNetwork(String registration, boolean ready) {
        VoAny.network = registration;
        if (!NetworkPolicy.mayConnect(registration, ready)) {
            shutdown(NetworkPolicy.registered(registration)
                    ? "SIM registered on cellular (" + registration + ") — service stopped"
                    : "SIM isolation could not be verified — service stopped");
        }
    }

    private void onPathCommitted(NetworkPaths.Candidate previous, NetworkPaths.Candidate current,
                                 long pathGen, String reason) {
        if (stopping || destroyed) return;
        activePath = current;
        activePathGen = pathGen;
        long now = SystemClock.elapsedRealtime();
        boolean socks = VoAny.preferences().getBoolean("socks5", false);

        if (socks) {
            // The upstream SOCKS5 association is tied to the selected underlying network.
            // Rebuild the ePDG instead of attempting a MOBIKE exchange through the proxy.
            if (vpn == null) {
                NetworkManager.notifyPathChanged(current != null, pathGen);
                return;
            }
            boolean up = vpn.getState() == VpnStateService.State.CONNECTED && !tearingDown;
            if (up || connecting || pendingConnect || imsStarted) {
                MobilityLog.add("EPDG", "SOCKS5 upstream path "
                        + (current == null ? "lost" : "changed to " + current.label) + " — rebuilding ePDG");
                stopTunnel();
                nextAttempt = 0;
                if (current == null) {
                    publish(VoAnyState.Phase.WAITING_NETWORK, "No Internet — SOCKS5 upstream unavailable");
                } else {
                    publish(VoAnyState.Phase.RECONNECTING, "Restarting SOCKS5 upstream on " + current.label);
                }
            } else {
                NetworkManager.notifyPathChanged(current != null, pathGen);
                nextAttempt = 0;
            }
            advance();
            return;
        }

        if (vpn == null) {
            NetworkManager.notifyPathChanged(current != null, pathGen);
            return;
        }

        if (vpn.getState() == VpnStateService.State.CONNECTED && !tearingDown) {
            pathChanging = true;
            pathProbeOk = false;
            pathTargetGen = pathGen;

            if (current == null) {
                if (pathOutageStart == 0) pathOutageStart = now;
                pathDeadline = 0;
                NetworkManager.notifyPathChanged(false, pathGen);
                MobilityLog.add("MOBIKE", "All physical networks lost — retaining IKE/IMS");
                publish(VoAnyState.Phase.WAITING_NETWORK, "No Internet — retaining ePDG session");
            } else if (!SimBridge.mobikeSupported) {
                MobilityLog.add("MOBIKE", "Peer lacks MOBIKE — rebuilding ePDG on " + current.label);
                stopTunnel();
                nextAttempt = 0;
                publish(VoAnyState.Phase.RECONNECTING, "Peer has no MOBIKE — rebuilding ePDG");
            } else if (!NetworkPaths.familyCompatible(current, SimBridge.outerFamily)) {
                MobilityLog.add("MOBIKE", "Outer IPv" + SimBridge.outerFamily + " incompatible with "
                        + current.describe() + " — fast rebuild");
                stopTunnel();
                nextAttempt = 0;
                publish(VoAnyState.Phase.RECONNECTING, "Switching address family on " + current.label);
            } else {
                pathDeadline = now + MobilityPolicy.MOBIKE_TIMEOUT_MS;
                NetworkManager.notifyPathChanged(true, pathGen);
                MobilityLog.add("MOBIKE", "Migrating ePDG to " + current.describe() + " (gen=" + pathGen + ")");
                publish(VoAnyState.Phase.MIGRATING, "Migrating to " + current.label + " (MOBIKE)...");
                scheduleAdvanceAt(pathDeadline + 50L);
            }
        } else if (connecting || pendingConnect || imsStarted) {
            NetworkManager.notifyPathChanged(current != null, pathGen);
            if (current != null) {
                MobilityLog.add("MOBIKE", "Path changed mid-setup to " + current.label + " — restarting connect");
                stopTunnel();
                nextAttempt = 0;
            }
        } else {
            NetworkManager.notifyPathChanged(current != null, pathGen);
            nextAttempt = 0;
        }
        advance();
    }

    private void handleMobilityEvent(boolean supported, int eventType, long gen, int detail) {
        if (stopping || destroyed) return;
        long now = SystemClock.elapsedRealtime();
        String pathLabel = activePath == null ? "current path" : activePath.label;

        switch (eventType) {
            case SimBridge.MOBILITY_CAPABILITY:
                MobilityLog.add("MOBIKE", "ePDG MOBIKE " + (supported ? "negotiated" : "not supported by peer"));
                break;

            case SimBridge.MOBILITY_PROBE_OK:
                if (pathChanging && gen >= pathTargetGen) {
                    pathProbeOk = true;
                    MobilityLog.add("MOBIKE", "Path probe succeeded on " + pathLabel + "; updating SA addresses");
                    publish(VoAnyState.Phase.MIGRATING, "Updating SA addresses on " + pathLabel + "...");
                }
                break;

            case SimBridge.MOBILITY_ENDPOINT_UPDATED:
                MobilityLog.add("MOBIKE", "Outer IKE/ESP endpoint updated on " + pathLabel);
                break;

            case SimBridge.MOBILITY_VERIFIED:
                if (pathChanging && gen >= pathTargetGen) {
                    pathChanging = false;
                    pathProbeOk = false;
                    boolean hadOutage = pathOutageStart > 0 && (now - pathOutageStart) > 2_000L;
                    pathOutageStart = 0;
                    if (pathTracker != null) pathTracker.reportPathVerified(gen);
                    MobilityLog.add("MOBIKE", "Migration verified on " + pathLabel + " (gen=" + gen + ")");
                    if (imsStarted) {
                        ImsController.verifyAfterMobility(hadOutage);
                    }
                    advance();
                } else if (!pathChanging && pathTracker != null) {
                    pathTracker.reportPathVerified(gen);
                }
                break;

            case SimBridge.MOBILITY_RETRANSMIT:
                if (detail >= 2) {
                    MobilityLog.add("MOBIKE", "Packet loss on " + pathLabel + " (IKE retransmit #" + detail + ")");
                }
                break;

            case SimBridge.MOBILITY_TIMEOUT:
                MobilityLog.add("MOBIKE", "IKE blackhole / timeout on " + pathLabel);
                boolean failedOver = pathTracker != null && pathTracker.reportPathFailure("IKE retransmit timeout");
                if (!failedOver && pathChanging) {
                    stopTunnel();
                    nextAttempt = 0;
                    publish(VoAnyState.Phase.RECONNECTING, "Network unresponsive — rebuilding ePDG");
                    advance();
                }
                break;

            default:
                break;
        }
    }

    private void scheduleAdvanceAt(long targetElapsedMs) {
        long delay = Math.max(50L, targetElapsedMs - SystemClock.elapsedRealtime());
        main.removeCallbacks(advanceTask);
        main.postDelayed(advanceTask, delay);
    }

    private void advance() {
        if (vpn == null || stopping || destroyed) return;
        long now = SystemClock.elapsedRealtime();

        if (!NetworkPolicy.mayConnect(VoAny.network, true)) {
            if (!"UNKNOWN".equals(VoAny.network)) return;
            publish(VoAnyState.Phase.STARTING, "Checking SIM WWAN isolation...");
            return;
        }
        String socksError = socks5ConfigError();
        if (socksError != null) {
            shutdown(socksError);
            return;
        }

        // Clear pendingConnect once CharonVpnService picks up the connection attempt
        if (pendingConnect) {
            if (vpn.getState() != VpnStateService.State.DISABLED || vpn.getConnectionID() != vpnConnIdAtConnect) {
                pendingConnect = false;
            } else if (now - pendingConnectSince > CONNECT_HANDOFF_SAFETY_MS) {
                MobilityLog.add("EPDG", "Tunnel start handoff timed out; resetting");
                pendingConnect = false;
            } else {
                publish(VoAnyState.Phase.CONNECTING_EPDG, "Starting ePDG tunnel...");
                return;
            }
        }

        if (tearingDown) {
            if (vpn.getState() != VpnStateService.State.DISABLED && now - tearingDownSince < TEARDOWN_SAFETY_MS) {
                publish(VoAnyState.Phase.RECONNECTING, "Resetting ePDG tunnel...");
                return;
            }
            tearingDown = false;
        }

        // Active MOBIKE migration check
        if (pathChanging && vpn.getErrorState() == VpnStateService.ErrorState.NO_ERROR
                && vpn.getState() == VpnStateService.State.CONNECTED) {
            boolean compat = NetworkPaths.familyCompatible(activePath, SimBridge.outerFamily);
            MobilityPolicy.Result result = MobilityPolicy.checkGeneration(
                    activePath != null,
                    SimBridge.mobikeSupported,
                    compat,
                    pathTargetGen,
                    SimBridge.verifiedGeneration,
                    now,
                    pathDeadline);
            if (result == MobilityPolicy.Result.WAIT_FOR_NETWORK) {
                publish(VoAnyState.Phase.WAITING_NETWORK, "No Internet — retaining ePDG session");
                return;
            }
            if (result == MobilityPolicy.Result.VERIFIED) {
                pathChanging = false;
                pathProbeOk = false;
                boolean hadOutage = pathOutageStart > 0 && (now - pathOutageStart) > 2_000L;
                pathOutageStart = 0;
                if (pathTracker != null) pathTracker.reportPathVerified(SimBridge.verifiedGeneration);
                MobilityLog.add("MOBIKE", "Migration verified (gen=" + SimBridge.verifiedGeneration + ")");
                if (imsStarted) ImsController.verifyAfterMobility(hadOutage);
            } else if (result == MobilityPolicy.Result.REBUILD) {
                if (pathDeadline > 0 && now >= pathDeadline && pathTracker != null) {
                    boolean failedOver = pathTracker.reportPathFailure("MOBIKE timeout");
                    if (failedOver) {
                        // Tracker already switched to a healthy alternative and started a fresh MOBIKE probe
                        return;
                    }
                }
                MobilityLog.add("MOBIKE", "MOBIKE did not verify in time — rebuilding ePDG");
                stopTunnel();
                nextAttempt = 0;
                publish(VoAnyState.Phase.RECONNECTING, "MOBIKE timed out — rebuilding ePDG");
                scheduleAdvanceAt(now + 200L);
                return;
            } else {
                String label = activePath == null ? "network" : activePath.label;
                String msg = pathProbeOk
                        ? "Updating SA addresses on " + label + "..."
                        : "Migrating ePDG to " + label + " (MOBIKE)...";
                publish(VoAnyState.Phase.MIGRATING, msg);
                if (pathDeadline > now) scheduleAdvanceAt(pathDeadline + 50L);
                return;
            }
        }

        // Tunnel error handling (with 3GPP TS 24.302 Section 7.2.2 ePDG multi-IP failover)
        if (vpn.getErrorState() != VpnStateService.ErrorState.NO_ERROR) {
            VpnStateService.ErrorState err = vpn.getErrorState();
            String failedIp = lastGatewayIp;
            boolean rotateGateway = false;
            if (failedIp != null) {
                failedGateways.put(failedIp, now + 120_000L);
                rotateGateway = lastGatewayHasAlternate;
            }
            boolean failedOver = pathTracker != null && (err == VpnStateService.ErrorState.UNREACHABLE
                    || err == VpnStateService.ErrorState.LOOKUP_FAILED)
                    && pathTracker.reportPathFailure("ePDG " + err);
            long delay = (pathChanging || failedOver) ? 1_000L : rotateGateway ? 1_500L : 10_000L;
            MobilityLog.add("EPDG", "Tunnel error on " + (failedIp == null ? "ePDG" : failedIp) + ": " + err
                    + (rotateGateway ? " — failing over to next ePDG IP" : " (retry in " + (delay / 1000) + "s)"));
            stopTunnel();
            nextAttempt = now + delay;
            publish(VoAnyState.Phase.RECONNECTING, rotateGateway
                    ? "ePDG " + failedIp + " rejected — trying next ePDG..."
                    : "ePDG " + err + " — retrying in " + (delay / 1000) + "s");
            scheduleAdvanceAt(nextAttempt + 50L);
            return;
        }

        // Unexpected ePDG drop while IMS was active
        if (vpn.getState() != VpnStateService.State.CONNECTED && imsStarted) {
            long delay = pathChanging ? 500L : 3_000L;
            MobilityLog.add("EPDG", "ePDG dropped unexpectedly — reconnecting in " + (delay / 1000.0) + "s");
            stopTunnel();
            nextAttempt = now + delay;
            publish(VoAnyState.Phase.RECONNECTING, "ePDG disconnected — reconnecting...");
            scheduleAdvanceAt(nextAttempt + 50L);
            return;
        }

        boolean epdgUp = vpn.getState() == VpnStateService.State.CONNECTED;
        if (epdgUp && lastGatewayIp != null) {
            failedGateways.remove(lastGatewayIp);
        }
        boolean sipUp = epdgUp && ImsController.isRegistered();
        if (sipUp) {
            publish(VoAnyState.Phase.READY, "Ready for calls & SMS");
            return;
        }

        if (epdgUp) {
            if (!imsStarted) {
                if (now < nextImsAttempt) {
                    publish(VoAnyState.Phase.REGISTERING_IMS, "Retrying IMS registration...");
                    scheduleAdvanceAt(nextImsAttempt + 50L);
                    return;
                }
                if (SimBridge.pcscf.matches("[0-9a-fA-F:., ]+") && SimBridge.innerAddress.matches("[0-9a-fA-F:., ]+")) {
                    imsStarted = true;
                    MobilityLog.add("IMS", "Starting IMS registration (P-CSCF=" + SimBridge.pcscf + ")");
                    ImsController.start(this, subscription, SimBridge.pcscf, 5060, true, "", "", "");
                    publish(VoAnyState.Phase.REGISTERING_IMS, "Registering with IMS...");
                } else {
                    publish(VoAnyState.Phase.REGISTERING_IMS, "Waiting for P-CSCF configuration...");
                }
            } else if (ImsController.state.startsWith("FAILED")) {
                imsFailures++;
                String detail = ImsController.state;
                imsStarted = false;
                if (imsFailures <= 2) {
                    long delay = imsFailures == 1 ? 2_000L : 5_000L;
                    nextImsAttempt = now + delay;
                    MobilityLog.add("IMS", detail + " — retrying IMS over existing ePDG in " + (delay / 1000) + "s");
                    publish(VoAnyState.Phase.REGISTERING_IMS, detail + " (retrying...)");
                    scheduleAdvanceAt(nextImsAttempt + 50L);
                } else {
                    MobilityLog.add("IMS", detail + " (" + imsFailures + "x) — rebuilding ePDG");
                    imsFailures = 0;
                    stopTunnel();
                    nextAttempt = now + 5_000L;
                    publish(VoAnyState.Phase.RECONNECTING, detail + " — rebuilding ePDG");
                    scheduleAdvanceAt(nextAttempt + 50L);
                }
            } else {
                publish(VoAnyState.Phase.REGISTERING_IMS, ImsController.state);
            }
            return;
        }

        if (vpn.getState() == VpnStateService.State.CONNECTING) {
            publish(VoAnyState.Phase.CONNECTING_EPDG, "Authenticating ePDG (IKEv2 EAP-AKA)...");
            return;
        }

        if (vpn.getState() == VpnStateService.State.DISABLED && !connecting) {
            Network network = pathTracker != null ? pathTracker.selectNow() : NetworkPaths.select(getSystemService(ConnectivityManager.class), null);
            if (network == null) {
                publish(VoAnyState.Phase.WAITING_NETWORK, "Waiting for Internet connection");
                return;
            }
            if (now < nextAttempt) {
                long sec = Math.max(1L, (nextAttempt - now + 999L) / 1000L);
                publish(VoAnyState.Phase.RECONNECTING, "Reconnecting in " + sec + "s...");
                scheduleAdvanceAt(nextAttempt + 50L);
                return;
            }
            connecting = true;
            long token = generation;
            boolean socks = VoAny.preferences().getBoolean("socks5", false);
            String via = socks ? "SOCKS5 DNS " + socks5DnsServer()
                    : activePath == null ? "Internet" : activePath.label;
            publish(VoAnyState.Phase.CONNECTING_EPDG, "Resolving ePDG via " + via + "...");
            io.execute(() -> connect(network, token));
        }
    }

    private void connect(Network network, long token) {
        try {
            if (stopping || destroyed || generation != token) return;
            Bundle sim = SimBridge.check(subscription);
            String override = VoAny.preferences().getString("gateway." + subscription, "").trim();
            String host = override.isEmpty() ? sim.getString("epdg") : override;
            long nowMs = SystemClock.elapsedRealtime();
            failedGateways.entrySet().removeIf(e -> nowMs >= e.getValue());
            boolean preferIpv6 = VoAny.preferences().getBoolean("preferIpv6", false);
            boolean socks = VoAny.preferences().getBoolean("socks5", false);
            boolean hasIpv6 = !socks && NetworkPaths.hasIpv6(getSystemService(ConnectivityManager.class), network);
            boolean ipv6Available = socks || hasIpv6;
            java.net.InetAddress[] resolved;
            String socksDns = socks5DnsServer();
            if (socks) {
                MobilityLog.add("EPDG", "Resolving " + host + " via SOCKS5 DNS " + socksDns);
                resolved = socksDnsResolver(network).resolve(host);
                if (resolved.length == 0) throw new java.net.UnknownHostException("No ePDG address for " + host);
            } else {
                resolved = network.getAllByName(host);
            }
            java.net.InetAddress gatewayAddress = IpEndpoints.outer(resolved, preferIpv6,
                    ipv6Available, failedGateways.keySet());
            String gateway = gatewayAddress.getHostAddress();
            if (socks) MobilityLog.add("EPDG", "Resolved " + host + " via SOCKS5 DNS "
                    + socksDns + " -> " + gateway);
            boolean hasAlt = false;
            for (java.net.InetAddress addr : resolved) {
                String ip = addr.getHostAddress();
                if (!ip.equals(gateway) && !failedGateways.containsKey(ip)
                        && (addr.getAddress().length != 16 || ipv6Available)) {
                    hasAlt = true;
                    break;
                }
            }
            lastGatewayIp = gateway;
            lastGatewayHasAlternate = hasAlt;
            int resolvedFamily = gatewayAddress.getAddress().length == 16 ? 6 : 4;
            if (stopping || destroyed || generation != token) return;

            Lwip.selected = VoAny.preferences().getBoolean("lwip", true);
            if (Lwip.selected) Lwip.init();
            Lwip.underlying = network;
            stopSocksRelay();
            Socks5TunnelRelay relay = null;
            if (socks) {
                relay = startSocksRelay(network, gatewayAddress);
                if (stopping || destroyed || generation != token) {
                    if (socksRelay == relay) stopSocksRelay();
                    return;
                }
            }

            VpnProfileSource db = new VpnProfileSource(this);
            db.open();
            VpnProfile p;
            try {
                String saved = VoAny.preferences().getString("profile." + subscription, null);
                p = saved == null ? null : db.getVpnProfile(UUID.fromString(saved));
                boolean existing = p != null;
                if (!existing) p = new VpnProfile();
                p.setName("VoAny SIM " + (sim.getInt("slot") + 1));
                // In SOCKS mode strongSwan talks to the loopback relay on its dynamic
                // high port. A non-500 server port makes it use UDP-encapsulated IKE/ESP
                // from the first exchange.
                p.setGateway(socks ? Socks5TunnelRelay.LOOPBACK_GATEWAY : gateway);
                p.setPort(socks ? relay.getLocalPort() : 500);
                p.setRemoteId("@ims");
                p.setFlags(VpnProfile.FLAGS_SUPPRESS_CERT_REQS
                        | (!socks && resolvedFamily == 6 ? VpnProfile.FLAGS_IPv6_TRANSPORT : 0));
                p.setVpnType(VpnType.IKEV2_EAP_AKA);
                p.setUsername(sim.getString("nai"));
                p.setLocalId(sim.getString("nai"));
                p.setSelectedAppsHandling(VpnProfile.SelectedAppsHandling.SELECTED_APPS_ONLY);
                p.setSelectedApps(new TreeSet<>(Collections.singleton(getPackageName())));
                if (existing) {
                    if (!db.updateVpnProfile(p)) throw new IllegalStateException("Cannot update tunnel profile");
                } else {
                    if (db.insertProfile(p) == null) throw new IllegalStateException("Cannot save tunnel profile");
                    VoAny.preferences().edit().putString("profile." + subscription, p.getUUID().toString()).apply();
                }
            } finally {
                db.close();
            }

            Bundle profile = new Bundle();
            profile.putString(VpnProfileDataSource.KEY_UUID, p.getUUID().toString());
            main.post(() -> {
                if (destroyed || stopping || generation != token) return;
                if (!NetworkPolicy.mayConnect(VoAny.network, true)) return;
                if (!Lwip.selected && VpnService.prepare(this) != null) {
                    shutdown("Allow Android VPN in Settings first");
                    return;
                }
                if (vpn == null) {
                    connecting = false;
                    return;
                }
                SimBridge.select(subscription);
                SimBridge.tunnelSubscription = subscription;
                SimBridge.resetTunnel();
                SimBridge.outerFamily = resolvedFamily;
                vpnConnIdAtConnect = vpn.getConnectionID();
                pendingConnect = true;
                pendingConnectSince = SystemClock.elapsedRealtime();
                connecting = false;
                nextAttempt = SystemClock.elapsedRealtime() + 10_000L;
                MobilityLog.add("EPDG", "Connecting to " + host + " (" + gateway + ", IPv" + resolvedFamily + ")");
                vpn.connect(profile, true);
                publish(VoAnyState.Phase.CONNECTING_EPDG, "Connecting ePDG (" + gateway + ")...");
            });
        } catch (Exception e) {
            stopSocksRelay();
            main.post(() -> {
                if (!destroyed && !stopping && generation == token) {
                    connecting = false;
                    String err = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    MobilityLog.add("EPDG", "Connect setup failed: " + err);
                    boolean failedOver = pathTracker != null && pathTracker.reportPathFailure("DNS/setup: " + err);
                    long delay = failedOver ? 1_000L : 10_000L;
                    nextAttempt = SystemClock.elapsedRealtime() + delay;
                    publish(VoAnyState.Phase.RECONNECTING, err);
                    scheduleAdvanceAt(nextAttempt + 50L);
                }
            });
        }
    }

    private String socks5ConfigError() {
        android.content.SharedPreferences prefs = VoAny.preferences();
        if (!prefs.getBoolean("socks5", false)) return null;
        if (!prefs.getBoolean("lwip", true)) return "SOCKS5 upstream requires the lwIP userspace backend";
        String host = prefs.getString("socks5Host", "").trim();
        if (host.isEmpty()) return "Configure the SOCKS5 proxy host in Advanced settings";
        int port = prefs.getInt("socks5Port", 1080);
        if (port < 1 || port > 65535) return "Invalid SOCKS5 proxy port";
        String user = prefs.getString("socks5User", "");
        String pass = prefs.getString("socks5Password", "");
        if (user.isEmpty() && !pass.isEmpty()) return "SOCKS5 username is required when a password is set";
        if (user.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 255
                || pass.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 255) {
            return "SOCKS5 username/password must be at most 255 bytes";
        }
        return null;
    }

    private String socks5DnsServer() {
        String dns = VoAny.preferences().getString("socks5Dns", "1.1.1.1").trim();
        return dns.isEmpty() ? "1.1.1.1" : dns;
    }

    private Socks5DnsResolver socksDnsResolver(Network network) throws Exception {
        android.content.SharedPreferences prefs = VoAny.preferences();
        String proxyHost = prefs.getString("socks5Host", "").trim();
        if (proxyHost.startsWith("[") && proxyHost.endsWith("]")) {
            proxyHost = proxyHost.substring(1, proxyHost.length() - 1);
        }
        if (proxyHost.isEmpty()) throw new java.io.IOException("SOCKS5 proxy host is not configured");
        final java.net.InetAddress[] proxyAddresses = network.getAllByName(proxyHost);
        if (proxyAddresses == null || proxyAddresses.length == 0) {
            throw new java.io.IOException("SOCKS5 proxy host resolved to no addresses");
        }
        Socks5Client.Binder binder = new Socks5Client.Binder() {
            @Override public void bind(java.net.Socket socket) throws java.io.IOException {
                network.bindSocket(socket);
            }
            @Override public void bind(java.net.DatagramSocket socket) throws java.io.IOException {
                network.bindSocket(socket);
            }
        };
        return new Socks5DnsResolver(proxyAddresses, prefs.getInt("socks5Port", 1080),
                prefs.getString("socks5User", ""), prefs.getString("socks5Password", ""),
                socks5DnsServer(), binder, 5000);
    }

    private Socks5TunnelRelay startSocksRelay(Network network, java.net.InetAddress gateway) throws Exception {
        android.content.SharedPreferences prefs = VoAny.preferences();
        final Socks5TunnelRelay relay = new Socks5TunnelRelay(network, gateway,
                prefs.getString("socks5Host", "").trim(),
                prefs.getInt("socks5Port", 1080),
                prefs.getString("socks5User", ""),
                prefs.getString("socks5Password", ""));
        relay.setFailureListener(() -> main.post(() -> onSocksRelayFailure(relay)));
        socksRelay = relay;
        try {
            relay.start();
        } catch (Exception e) {
            if (socksRelay == relay) socksRelay = null;
            relay.close();
            throw e;
        }
        MobilityLog.add("EPDG", "Routing ePDG IKE/ESP via SOCKS5 "
                + prefs.getString("socks5Host", "").trim() + ":" + prefs.getInt("socks5Port", 1080));
        return relay;
    }

    private void stopSocksRelay() {
        Socks5TunnelRelay relay = socksRelay;
        socksRelay = null;
        if (relay != null) relay.close();
    }

    private void onSocksRelayFailure(Socks5TunnelRelay failed) {
        if (destroyed || stopping || socksRelay != failed) return;
        MobilityLog.add("EPDG", "SOCKS5 upstream lost — rebuilding ePDG");
        stopTunnel();
        nextAttempt = SystemClock.elapsedRealtime() + 1_000L;
        publish(VoAnyState.Phase.RECONNECTING, "SOCKS5 upstream lost — reconnecting...");
        scheduleAdvanceAt(nextAttempt + 50L);
    }

    private void stopTunnel() {
        generation++;
        connecting = false;
        pendingConnect = false;
        imsStarted = false;
        imsFailures = 0;
        nextImsAttempt = 0;
        pathChanging = false;
        pathProbeOk = false;
        pathOutageStart = 0;
        ImsController.stop();
        stopSocksRelay();
        if (vpn != null) {
            boolean needsTeardown = vpn.getState() != VpnStateService.State.DISABLED;
            tearingDown = needsTeardown;
            tearingDownSince = SystemClock.elapsedRealtime();
            vpn.disconnect();
        } else {
            tearingDown = false;
        }
        SimBridge.resetTunnel();
    }

    private void shutdown(String reason) {
        if (destroyed || stopping) return;
        stopping = true;
        MobilityLog.add("SIM", "Service stopping: " + reason);
        VoAny.preferences().edit().putBoolean("serviceWanted", false).apply();
        stopTunnel();
        String backend = VoAny.backendLabel();
        VoAnyState.Phase endPhase = NetworkPolicy.registered(VoAny.network)
                ? VoAnyState.Phase.BLOCKED_WWAN
                : "Service stopped".equals(reason) ? VoAnyState.Phase.STOPPED : VoAnyState.Phase.ERROR;
        VoAny.publishState(new VoAnyState(
                endPhase, false, false, false, false, false,
                VoAny.authorized(), SimBridge.isConnected(), subscription, VoAny.network,
                reason, "", "", backend, "", ""));
        stopSelf();
    }

    @Override
    public void stateChanged() {
        if (!destroyed && !stopping) advance();
    }

    private void publish(VoAnyState.Phase phase, String msg) {
        boolean epdgUp = vpn != null && vpn.getState() == VpnStateService.State.CONNECTED && !tearingDown;
        boolean sipUp = epdgUp && !pathChanging && ImsController.isRegistered();
        String pathLabel = activePath == null ? "No Internet" : activePath.describe();
        String quarantine = pathTracker == null ? "" : pathTracker.quarantineSummary();
        String backend = VoAny.backendLabel();
        String inner = "Not assigned".equals(SimBridge.innerAddress) ? "" : SimBridge.innerAddress;
        String pcscf = "Not received".equals(SimBridge.pcscf) ? "" : SimBridge.pcscf;

        VoAny.publishState(new VoAnyState(
                phase, !stopping && !destroyed, epdgUp, sipUp,
                SimBridge.mobikeSupported, pathChanging,
                VoAny.authorized(), SimBridge.isConnected(),
                subscription, VoAny.network, msg, pathLabel, quarantine, backend, inner, pcscf));
        updateNotification(msg, 0);
    }

    private void updateNotification(String text, int type) {
        if (callNotification != null) {
            activeNotification = callNotification;
            if (type != 0) startForeground(NOTIFICATION_ID, callNotification, type);
            return;
        }
        if (type == 0 && text.equals(notificationText)) return;
        notificationText = text;
        Notification built = buildStatusNotification(this, text);
        activeNotification = built;
        if (type == 0) {
            getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, built);
        } else {
            startForeground(NOTIFICATION_ID, built, type);
        }
    }

    private static Notification buildStatusNotification(Context ctx, String text) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                    new NotificationChannel(CHANNEL, "VoAny connection", NotificationManager.IMPORTANCE_LOW));
        }
        Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
        Notification.Builder builder = new Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.sym_call_outgoing)
                .setContentTitle("VoAny")
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setOngoing(true);
        if (launch != null) {
            builder.setContentIntent(PendingIntent.getActivity(ctx, 0, launch, PendingIntent.FLAG_IMMUTABLE));
        }
        return builder.build();
    }

    /** True while VoAnyService owns the unified foreground notification. */
    public static boolean isForegroundOwner() {
        VoAnyService service = instance;
        return service != null && !service.stopping && !service.destroyed;
    }

    /** Shared foreground notification reused by CharonVpnService so the app shows only one status notification. */
    public static Notification sharedForegroundNotification(Context ctx) {
        VoAnyService service = instance;
        if (service != null) {
            Notification current = service.callNotification != null ? service.callNotification : service.activeNotification;
            if (current != null) return current;
        }
        String fallback = VoAny.message != null && !VoAny.message.isEmpty() ? VoAny.message : "Connecting VoAny";
        return buildStatusNotification(ctx, fallback);
    }

    /** CallStyle must be the foreground service's own notification, with the same ID. */
    public static boolean showCallNotification(Notification notification) {
        VoAnyService service = instance;
        if (service == null || service.stopping || service.destroyed) return false;
        int type = service.getForegroundServiceType();
        if (type == 0) type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
        service.callNotification = notification;
        service.activeNotification = notification;
        service.startForeground(NOTIFICATION_ID, notification, type);
        return true;
    }

    public static void clearCallNotification() {
        VoAnyService service = instance;
        if (service == null || service.stopping || service.destroyed) return;
        service.callNotification = null;
        service.notificationText = "";
        service.updateNotification(VoAny.message, 0);
    }

    public static void beginCallForeground() {
        VoAnyService service = instance;
        if (service == null || service.stopping || service.destroyed) {
            throw new IllegalStateException("VoAny service is stopped");
        }
        service.updateNotification("Call in progress",
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                        | ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                        | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
    }

    public static void endCallForeground() {
        VoAnyService service = instance;
        if (service != null && !service.stopping && !service.destroyed) {
            service.callNotification = null;
            service.notificationText = "";
            service.updateNotification(VoAny.message, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        }
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        destroyed = true;
        generation++;
        instance = null;
        VoAny.running = false;
        main.removeCallbacksAndMessages(null);
        SimBridge.removeConnectionListener(simConnectionListener);
        SimBridge.removeMobilityListener(mobilityListener);
        ImsController.stateObservers.remove(imsStateObserver);
        if (pathTracker != null) {
            pathTracker.stop();
            pathTracker = null;
        }
        NetworkManager.externallyManaged = false;
        io.execute(() -> {
            try { SimBridge.get().watchRegistration(subscription, null); } catch (Exception ignored) {}
        });
        io.shutdown();
        if (vpn != null) vpn.unregisterListener(this);
        stopTunnel();
        if (bound) unbindService(connection);
        stopForeground(STOP_FOREGROUND_REMOVE);
        if (!stopping) {
            VoAny.publishIdleSnapshot();
        }
        super.onDestroy();
    }
}
