package org.voany.lib;

/** Immutable atomic snapshot of the entire VoAny service and connection state. */
public final class VoAnyState {
    public enum Phase {
        STOPPED,
        STARTING,
        BLOCKED_WWAN,
        WAITING_NETWORK,
        CONNECTING_EPDG,
        MIGRATING,
        REGISTERING_IMS,
        READY,
        RECONNECTING,
        ERROR
    }

    public final Phase phase;
    public final boolean running;
    public final boolean epdgConnected;
    public final boolean sipRegistered;
    public final boolean mobikeSupported;
    public final boolean pathChanging;
    public final boolean shizukuAuthorized;
    public final boolean simConnected;
    public final int subscriptionId;
    public final String networkState;
    public final String message;
    public final String activePathLabel;
    public final String quarantineNote;
    public final String backendLabel;
    public final String innerAddress;
    public final String pcscf;

    public VoAnyState(
            Phase phase,
            boolean running,
            boolean epdgConnected,
            boolean sipRegistered,
            boolean mobikeSupported,
            boolean pathChanging,
            boolean shizukuAuthorized,
            boolean simConnected,
            int subscriptionId,
            String networkState,
            String message,
            String activePathLabel,
            String quarantineNote,
            String backendLabel,
            String innerAddress,
            String pcscf) {
        this.phase = phase == null ? Phase.STOPPED : phase;
        this.running = running;
        this.epdgConnected = epdgConnected;
        this.sipRegistered = sipRegistered;
        this.mobikeSupported = mobikeSupported;
        this.pathChanging = pathChanging;
        this.shizukuAuthorized = shizukuAuthorized;
        this.simConnected = simConnected;
        this.subscriptionId = subscriptionId;
        this.networkState = networkState == null ? "UNKNOWN" : networkState;
        this.message = message == null ? "" : message;
        this.activePathLabel = activePathLabel == null ? "" : activePathLabel;
        this.quarantineNote = quarantineNote == null ? "" : quarantineNote;
        this.backendLabel = backendLabel == null ? "lwIP" : backendLabel;
        this.innerAddress = innerAddress == null ? "" : innerAddress;
        this.pcscf = pcscf == null ? "" : pcscf;
    }

    public boolean readyForCalls() {
        return phase == Phase.READY
                && running
                && epdgConnected
                && sipRegistered
                && !pathChanging
                && "NOT_REGISTERED".equals(networkState);
    }

    public boolean isConnectingOrTransitioning() {
        return phase == Phase.STARTING
                || phase == Phase.WAITING_NETWORK
                || phase == Phase.CONNECTING_EPDG
                || phase == Phase.MIGRATING
                || phase == Phase.REGISTERING_IMS
                || phase == Phase.RECONNECTING;
    }

    public static VoAnyState initial() {
        return new VoAnyState(
                Phase.STOPPED,
                false, false, false, false, false, false, false,
                -1, "UNKNOWN", "Service stopped", "", "", "lwIP", "", "");
    }
}
