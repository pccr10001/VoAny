package org.voany.android.net;

import android.content.Context;
import android.net.*;
import android.os.*;
import org.strongswan.android.logic.CharonVpnService;
import org.voany.lib.MobilityLog;
import org.voany.lib.MobilityPolicy;
import java.util.*;

/**
 * Single authoritative owner of physical outer network selection, settle debouncing,
 * and flaky-network quarantine. Serializes all ConnectivityManager events onto the
 * main looper to eliminate multi-callback races over Lwip.underlying.
 */
public final class NetworkPathTracker {

    public interface Listener {
        void onPathCommitted(NetworkPaths.Candidate previous, NetworkPaths.Candidate current,
                             long generation, String reason);
    }

    private final ConnectivityManager cm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private final MobilityPolicy.FlapGuard flapGuard = new MobilityPolicy.FlapGuard();

    private final Map<Network, NetworkCapabilities> capsMap = new LinkedHashMap<>();
    private final Map<Network, LinkProperties> linksMap = new LinkedHashMap<>();
    private Network defaultPhysical;
    private NetworkPaths.Candidate committed;
    private long generation;
    private boolean started;

    private String pendingDebounceKey;
    private Runnable pendingDebounceTask;
    private Runnable quarantineExpiryTask;

    private final ConnectivityManager.NetworkCallback physicalCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) {
            main.post(() -> handleUpdate(network, cm.getNetworkCapabilities(network), cm.getLinkProperties(network), "available"));
        }
        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            main.post(() -> handleUpdate(network, caps, linksMap.get(network) != null ? linksMap.get(network) : cm.getLinkProperties(network), "capabilities"));
        }
        @Override public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
            main.post(() -> handleUpdate(network, capsMap.get(network) != null ? capsMap.get(network) : cm.getNetworkCapabilities(network), lp, "link"));
        }
        @Override public void onLost(Network network) {
            main.post(() -> handleLost(network));
        }
    };

    private final ConnectivityManager.NetworkCallback defaultCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) {
            main.post(() -> handleDefault(network, cm.getNetworkCapabilities(network)));
        }
        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            main.post(() -> handleDefault(network, caps));
        }
        @Override public void onLost(Network network) {
            main.post(() -> {
                if (!started) return;
                if (network.equals(defaultPhysical)) {
                    defaultPhysical = null;
                    evaluate("default-lost");
                }
            });
        }
    };

    public NetworkPathTracker(Context context, Listener listener) {
        this.cm = context.getSystemService(ConnectivityManager.class);
        this.listener = listener;
    }

    public void start() {
        if (started || cm == null) return;
        started = true;
        seedInitialSnapshot();
        NetworkRequest req = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build();
        cm.registerNetworkCallback(req, physicalCallback);
        cm.registerDefaultNetworkCallback(defaultCallback);
        evaluate("startup");
    }

    public void stop() {
        if (!started) return;
        started = false;
        cancelDebounce();
        cancelQuarantineExpiry();
        try { cm.unregisterNetworkCallback(physicalCallback); } catch (Exception ignored) {}
        try { cm.unregisterNetworkCallback(defaultCallback); } catch (Exception ignored) {}
        capsMap.clear();
        linksMap.clear();
        defaultPhysical = null;
        committed = null;
        flapGuard.reset();
    }

    private void seedInitialSnapshot() {
        Network active = cm.getActiveNetwork();
        Network[] all = cm.getAllNetworks();
        if (all == null) return;
        for (Network n : all) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (!NetworkPaths.isPhysicalInternet(c)) continue;
            capsMap.put(n, c);
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp != null) linksMap.put(n, lp);
            if (n.equals(active)) defaultPhysical = n;
        }
    }

    private void handleDefault(Network network, NetworkCapabilities caps) {
        if (!started) return;
        if (NetworkPaths.isPhysicalInternet(caps)) {
            defaultPhysical = network;
            capsMap.put(network, caps);
            LinkProperties lp = cm.getLinkProperties(network);
            if (lp != null) linksMap.put(network, lp);
            evaluate("default-changed");
        } else if (network != null && network.equals(defaultPhysical)) {
            defaultPhysical = null;
            evaluate("default-vpn");
        }
    }

    private void handleUpdate(Network network, NetworkCapabilities caps, LinkProperties lp, String reason) {
        if (!started || network == null) return;
        if (!NetworkPaths.isPhysicalInternet(caps)) {
            handleLost(network);
            return;
        }
        NetworkCapabilities oldCaps = capsMap.put(network, caps);
        if (lp != null) linksMap.put(network, lp);

        boolean wasValidated = oldCaps != null && oldCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        boolean nowValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        if (wasValidated && !nowValidated) {
            NetworkPaths.Candidate c = NetworkPaths.fromSystem(network, caps, linksMap.get(network));
            boolean wasCurrent = committed != null && network.equals(committed.network);
            boolean quarantined = flapGuard.onLostOrInvalidated(c.key, c.label, wasCurrent, now());
            MobilityLog.add("NET", c.label + " lost Internet validation" + (quarantined ? " -> quarantined" : ""));
            if (quarantined) scheduleQuarantineExpiry();
        }
        evaluate(reason);
    }

    private void handleLost(Network network) {
        if (!started || network == null) return;
        NetworkCapabilities oldCaps = capsMap.remove(network);
        LinkProperties oldLp = linksMap.remove(network);
        if (network.equals(defaultPhysical)) defaultPhysical = null;
        if (oldCaps != null) {
            NetworkPaths.Candidate old = NetworkPaths.fromSystem(network, oldCaps, oldLp);
            boolean wasCurrent = committed != null && network.equals(committed.network);
            boolean quarantined = flapGuard.onLostOrInvalidated(old.key, old.label, wasCurrent, now());
            if (wasCurrent || quarantined) {
                MobilityLog.add("NET", old.label + " lost" + (quarantined ? " (rapid flap -> quarantined)" : ""));
            }
            if (quarantined) scheduleQuarantineExpiry();
        }
        evaluate("lost");
    }

    private List<NetworkPaths.Candidate> candidates() {
        List<NetworkPaths.Candidate> list = new ArrayList<>(capsMap.size());
        for (Map.Entry<Network, NetworkCapabilities> entry : capsMap.entrySet()) {
            Network n = entry.getKey();
            NetworkCapabilities c = entry.getValue();
            if (!NetworkPaths.isPhysicalInternet(c)) continue;
            list.add(NetworkPaths.fromSystem(n, c, linksMap.get(n)));
        }
        return list;
    }

    private NetworkPaths.Candidate findLive(List<NetworkPaths.Candidate> list, Network target) {
        if (target == null) return null;
        for (NetworkPaths.Candidate c : list) {
            if (target.equals(c.network)) return c;
        }
        return null;
    }

    private void evaluate(String reason) {
        if (!started) return;
        long now = now();
        List<NetworkPaths.Candidate> list = candidates();
        Network currentNet = committed == null ? null : committed.network;
        NetworkPaths.Candidate liveCurrent = findLive(list, currentNet);
        NetworkPaths.Candidate best = NetworkPaths.selectBest(list, defaultPhysical, currentNet, flapGuard, now);

        // Same network object still selected: check if link addresses/routes genuinely changed
        if (committed != null && best != null && best.network.equals(committed.network)) {
            cancelDebounce();
            boolean fingerprintChanged = !best.linkFingerprint.equals(committed.linkFingerprint);
            boolean healthChanged = best.validated != committed.validated || best.captivePortal != committed.captivePortal;
            if (fingerprintChanged) {
                commit(best, "link-changed:" + reason);
            } else if (healthChanged) {
                // Metadata update without tearing sockets or triggering MOBIKE
                committed = best;
            }
            return;
        }

        boolean currentAlive = liveCurrent != null;
        boolean currentValidated = liveCurrent != null && liveCurrent.isHealthy();
        boolean currentQuarantined = liveCurrent != null && flapGuard.isQuarantined(liveCurrent.key, now);
        boolean bestValidated = best != null && best.isHealthy();
        boolean bestQuarantined = best != null && flapGuard.isQuarantined(best.key, now);

        MobilityPolicy.SwitchAction action = MobilityPolicy.decideSwitch(
                committed == null ? null : committed.key,
                currentAlive,
                currentValidated,
                currentQuarantined,
                best == null ? null : best.key,
                bestValidated,
                bestQuarantined);

        if (action == MobilityPolicy.SwitchAction.KEEP) {
            cancelDebounce();
            if (liveCurrent != null) {
                boolean fingerprintChanged = !liveCurrent.linkFingerprint.equals(committed.linkFingerprint);
                if (fingerprintChanged) {
                    commit(liveCurrent, "link-changed:" + reason);
                } else {
                    committed = liveCurrent;
                }
            }
            return;
        }

        if (action == MobilityPolicy.SwitchAction.SWITCH_IMMEDIATELY) {
            cancelDebounce();
            commit(best, reason);
            return;
        }

        // DEBOUNCE: wait for the newly preferred candidate to remain stable before migrating off healthy path
        if (best != null && !best.key.equals(pendingDebounceKey)) {
            cancelDebounce();
            pendingDebounceKey = best.key;
            final String targetKey = best.key;
            MobilityLog.add("MOBIKE", "Holding upgrade to " + best.label + " for " + MobilityPolicy.UPGRADE_DEBOUNCE_MS + "ms stability check");
            pendingDebounceTask = () -> {
                pendingDebounceTask = null;
                pendingDebounceKey = null;
                if (!started) return;
                long t = now();
                List<NetworkPaths.Candidate> fresh = candidates();
                NetworkPaths.Candidate next = NetworkPaths.selectBest(fresh, defaultPhysical,
                        committed == null ? null : committed.network, flapGuard, t);
                if (next != null && targetKey.equals(next.key) && next.isHealthy() && !flapGuard.isQuarantined(next.key, t)) {
                    commit(next, "debounced-upgrade");
                }
            };
            main.postDelayed(pendingDebounceTask, MobilityPolicy.UPGRADE_DEBOUNCE_MS);
        }
    }

    private void commit(NetworkPaths.Candidate next, String reason) {
        NetworkPaths.Candidate previous = committed;
        if (previous == null && next == null) return;
        if (previous != null && next != null
                && previous.network.equals(next.network)
                && previous.linkFingerprint.equals(next.linkFingerprint)) {
            committed = next;
            return;
        }
        committed = next;
        generation++;
        Network nextNet = next == null ? null : next.network;
        Lwip.underlying = nextNet;
        CharonVpnService.updateUnderlyingNetwork(nextNet);
        if (next != null) {
            flapGuard.onSelected(next.key, next.label, now());
        }
        String fromDesc = previous == null ? "None" : previous.describe();
        String toDesc = next == null ? "None" : next.describe();
        MobilityLog.add("MOBIKE", "Path #" + generation + ": " + fromDesc + " -> " + toDesc + " (" + reason + ")");
        if (listener != null) {
            listener.onPathCommitted(previous, next, generation, reason);
        }
    }

    /**
     * Record a MOBIKE timeout or IKE blackhole on the current path.
     * Quarantines the flaky path if strike threshold reached and immediately fails over
     * to any healthier alternative if available.
     *
     * @return true if tracker immediately switched to an alternative path
     */
    public boolean reportPathFailure(String reason) {
        NetworkPaths.Candidate cur = committed;
        if (cur == null) return false;
        long t = now();
        boolean quarantined = flapGuard.onFailure(cur.key, cur.label, t);
        MobilityLog.add("MOBIKE", "Path failure on " + cur.label + ": " + reason
                + (quarantined ? " -> quarantined" : " (strike recorded)"));
        if (quarantined) {
            scheduleQuarantineExpiry();
            long beforeGen = generation;
            evaluate("path-quarantined");
            return generation > beforeGen && committed != null && !cur.key.equals(committed.key);
        }
        return false;
    }

    public void reportPathVerified(long verifiedGen) {
        NetworkPaths.Candidate cur = committed;
        if (cur != null && verifiedGen >= generation) {
            flapGuard.onStableVerified(cur.key, now());
        }
    }

    public NetworkPaths.Candidate current() {
        return committed;
    }

    public long currentGeneration() {
        return generation;
    }

    public String quarantineSummary() {
        return flapGuard.summary(now());
    }

    public Network selectNow() {
        if (committed != null) return committed.network;
        return NetworkPaths.select(cm, null);
    }

    private void cancelDebounce() {
        if (pendingDebounceTask != null) {
            main.removeCallbacks(pendingDebounceTask);
            pendingDebounceTask = null;
        }
        pendingDebounceKey = null;
    }

    private void scheduleQuarantineExpiry() {
        cancelQuarantineExpiry();
        long expiry = flapGuard.nextExpiryMs(now());
        if (expiry <= 0) return;
        long delay = Math.max(500L, expiry - now() + 250L);
        quarantineExpiryTask = () -> {
            quarantineExpiryTask = null;
            if (started) {
                evaluate("quarantine-expired");
                scheduleQuarantineExpiry();
            }
        };
        main.postDelayed(quarantineExpiryTask, delay);
    }

    private void cancelQuarantineExpiry() {
        if (quarantineExpiryTask != null) {
            main.removeCallbacks(quarantineExpiryTask);
            quarantineExpiryTask = null;
        }
    }

    private static long now() {
        return SystemClock.elapsedRealtime();
    }
}
