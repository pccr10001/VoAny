package org.voany.lib;

import java.util.*;

/**
 * MOBIKE verification policy and flaky-network flap dampening / quarantine.
 *
 * Pure logic with explicit timestamps so every unstable-Wi-Fi / Cellular flap sequence
 * can be deterministically unit-tested.
 */
public final class MobilityPolicy {
    public enum Result { WAIT_FOR_NETWORK, WAIT_FOR_REPLY, VERIFIED, REBUILD }

    public enum SwitchAction { KEEP, SWITCH_IMMEDIATELY, DEBOUNCE }

    public static final long MOBIKE_TIMEOUT_MS = 12_000L;
    public static final long UPGRADE_DEBOUNCE_MS = 1_000L;
    public static final long RAPID_FLAP_WINDOW_MS = 25_000L;
    public static final long STRIKE_WINDOW_MS = 120_000L;
    public static final long STABLE_RESET_MS = 60_000L;
    public static final long BASE_QUARANTINE_MS = 45_000L;
    public static final long MAX_QUARANTINE_MS = 180_000L;
    public static final int STRIKES_FOR_QUARANTINE = 2;

    /** Legacy response-count check retained for compatibility. */
    public static Result check(boolean network, boolean supported, long before, long replies, long now, long deadline) {
        if (!network) return Result.WAIT_FOR_NETWORK;
        if (!supported) return Result.REBUILD;
        if (replies > before) return Result.VERIFIED;
        return now >= deadline ? Result.REBUILD : Result.WAIT_FOR_REPLY;
    }

    /**
     * Strict generation-based MOBIKE check:
     * - No network: pause and retain IKE/IMS (do not rebuild).
     * - No peer MOBIKE support or incompatible outer IP family: rebuild immediately.
     * - Verified generation must match/exceed the current target path generation (prevents
     *   stale Round-1 / old-path replies from falsely confirming a new path).
     */
    public static Result checkGeneration(
            boolean hasNetwork,
            boolean mobikeSupported,
            boolean familyCompatible,
            long targetGeneration,
            long verifiedGeneration,
            long now,
            long deadline) {
        if (!hasNetwork) return Result.WAIT_FOR_NETWORK;
        if (!mobikeSupported) return Result.REBUILD;
        if (!familyCompatible) return Result.REBUILD;
        if (verifiedGeneration >= targetGeneration && targetGeneration > 0) return Result.VERIFIED;
        return deadline > 0 && now >= deadline ? Result.REBUILD : Result.WAIT_FOR_REPLY;
    }

    /**
     * Decide whether to keep the current path, fail over immediately (0ms), or apply a
     * settle debounce before upgrading to a newly available network (e.g., unstable Wi-Fi
     * reappearing while Cellular is healthy).
     */
    public static SwitchAction decideSwitch(
            String currentKey,
            boolean currentStillAlive,
            boolean currentValidated,
            boolean currentQuarantined,
            String bestKey,
            boolean bestValidated,
            boolean bestQuarantined) {
        if (bestKey == null) {
            return currentKey == null ? SwitchAction.KEEP : SwitchAction.SWITCH_IMMEDIATELY;
        }
        if (bestKey.equals(currentKey)) {
            return SwitchAction.KEEP;
        }
        if (currentKey == null || !currentStillAlive) {
            return SwitchAction.SWITCH_IMMEDIATELY;
        }
        // Fail over immediately if current lost validation or got quarantined while best is healthier
        if ((!currentValidated && bestValidated) || (currentQuarantined && !bestQuarantined)) {
            return SwitchAction.SWITCH_IMMEDIATELY;
        }
        // Never leave a healthy validated network for an unvalidated or quarantined one
        if (currentValidated && (!bestValidated || bestQuarantined)) {
            return SwitchAction.KEEP;
        }
        // Both current and best are healthy; debounce upgrades so flaky Wi-Fi must prove stability first
        return SwitchAction.DEBOUNCE;
    }

    /**
     * Tracks per-path failures and rapid flaps, quarantining chronically unstable paths
     * (e.g. packet-dropping Wi-Fi) while healthy alternatives exist.
     */
    public static final class FlapGuard {
        private static final class Entry {
            final ArrayDeque<Long> strikes = new ArrayDeque<>();
            long quarantineUntil;
            int quarantineLevel;
            long selectedSince;
            String label = "";
        }

        private final Map<String, Entry> entries = new HashMap<>();

        private Entry entry(String key, String label) {
            Entry e = entries.get(key);
            if (e == null) {
                e = new Entry();
                entries.put(key, e);
            }
            if (label != null && !label.isEmpty()) {
                e.label = label;
            }
            return e;
        }

        private static void prune(Entry e, long now) {
            while (!e.strikes.isEmpty() && now - e.strikes.peekFirst() > STRIKE_WINDOW_MS) {
                e.strikes.removeFirst();
            }
        }

        public synchronized void onSelected(String key, String label, long now) {
            if (key == null) return;
            Entry e = entry(key, label);
            e.selectedSince = now;
        }

        public synchronized void onStableVerified(String key, long now) {
            if (key == null) return;
            Entry e = entries.get(key);
            if (e == null) return;
            if (e.selectedSince > 0 && now - e.selectedSince >= STABLE_RESET_MS) {
                e.strikes.clear();
                e.quarantineLevel = 0;
                e.quarantineUntil = 0;
            }
        }

        /** Record a hard failure (MOBIKE timeout, IKE blackhole, repeated retransmits). Returns true if quarantined. */
        public synchronized boolean onFailure(String key, String label, long now) {
            if (key == null) return false;
            Entry e = entry(key, label);
            prune(e, now);
            e.strikes.addLast(now);
            if (e.strikes.size() >= STRIKES_FOR_QUARANTINE) {
                long duration = Math.min(MAX_QUARANTINE_MS, BASE_QUARANTINE_MS << Math.min(e.quarantineLevel, 2));
                e.quarantineUntil = Math.max(e.quarantineUntil, now + duration);
                e.quarantineLevel = Math.min(e.quarantineLevel + 1, 3);
                e.strikes.clear();
                return true;
            }
            return false;
        }

        /**
         * Record that a network disappeared or lost NET_CAPABILITY_VALIDATED.
         * If it was active and failed within RAPID_FLAP_WINDOW_MS, count as a flap strike.
         */
        public synchronized boolean onLostOrInvalidated(String key, String label, boolean wasCurrent, long now) {
            if (key == null) return false;
            Entry e = entry(key, label);
            if (wasCurrent && e.selectedSince > 0 && now - e.selectedSince <= RAPID_FLAP_WINDOW_MS) {
                e.selectedSince = 0;
                return onFailure(key, label, now);
            }
            if (wasCurrent) {
                e.selectedSince = 0;
            }
            return false;
        }

        public synchronized boolean isQuarantined(String key, long now) {
            if (key == null) return false;
            Entry e = entries.get(key);
            return e != null && now < e.quarantineUntil;
        }

        public synchronized long remainingQuarantineMs(String key, long now) {
            if (key == null) return 0;
            Entry e = entries.get(key);
            return e == null ? 0 : Math.max(0, e.quarantineUntil - now);
        }

        public synchronized long nextExpiryMs(long now) {
            long soonest = 0;
            for (Entry e : entries.values()) {
                if (e.quarantineUntil > now && (soonest == 0 || e.quarantineUntil < soonest)) {
                    soonest = e.quarantineUntil;
                }
            }
            return soonest;
        }

        public synchronized String summary(long now) {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Entry> item : entries.entrySet()) {
                long rem = item.getValue().quarantineUntil - now;
                if (rem > 0) {
                    if (sb.length() > 0) sb.append(", ");
                    String name = item.getValue().label.isEmpty() ? item.getKey() : item.getValue().label;
                    sb.append("Avoiding unstable ").append(name).append(" (").append((rem + 999) / 1000).append("s)");
                }
            }
            return sb.toString();
        }

        public synchronized void reset() {
            entries.clear();
        }
    }

    private MobilityPolicy() {}
}
