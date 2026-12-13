package li.power.app.voany;

import android.annotation.TargetApi;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.OutcomeReceiver;
import android.os.SystemClock;
import android.telecom.*;
import android.widget.Toast;
import org.voany.android.ims.ImsController;
import org.voany.lib.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Android Telecom Connection supporting BOTH system-managed (native InCallUI)
 * and self-managed (in-app CallActivity) modes with reactive audio-route & mute tracking.
 */
final class VoAnyConnection extends Connection {

    static final int ROUTE_EARPIECE = 1;
    static final int ROUTE_SPEAKER = 2;
    static final int ROUTE_BLUETOOTH = 3;
    static final int ROUTE_WIRED_HEADSET = 4;

    static final class AudioOption {
        final int routeType;
        final String label;
        final CallEndpoint endpoint; // non-null on API 34+
        final int legacyRouteMask;

        AudioOption(int routeType, String label, CallEndpoint endpoint, int legacyRouteMask) {
            this.routeType = routeType;
            this.label = label;
            this.endpoint = endpoint;
            this.legacyRouteMask = legacyRouteMask;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();

    final String token = UUID.randomUUID().toString();
    final boolean selfManaged;
    final boolean incoming;
    final String number;
    final String displayName;
    final long createdWallMs = System.currentTimeMillis();

    private boolean finished, localHangup, everActive, rejected;
    volatile long connectedElapsedMs;
    volatile String endReason;
    volatile String detailState = "";
    volatile boolean muted;
    volatile int activeRoute = ROUTE_EARPIECE;
    private volatile List<CallEndpoint> endpoints = Collections.emptyList();
    private volatile int supportedLegacyMask = CallAudioState.ROUTE_EARPIECE | CallAudioState.ROUTE_SPEAKER;

    VoAnyConnection(boolean selfManaged, boolean incoming, String number, String displayName) {
        this.selfManaged = selfManaged;
        this.incoming = incoming;
        this.number = number == null ? "" : number;
        this.displayName = displayName == null ? "" : displayName;
        if (selfManaged) {
            setConnectionProperties(Connection.PROPERTY_SELF_MANAGED);
        }
        setAudioModeIsVoip(true);
        setConnectionCapabilities(Connection.CAPABILITY_MUTE
                | Connection.CAPABILITY_HOLD
                | Connection.CAPABILITY_SUPPORT_HOLD);
        if (!this.displayName.isEmpty()) {
            setCallerDisplayName(this.displayName, TelecomManager.PRESENTATION_ALLOWED);
        }
    }

    void addListener(Runnable listener) {
        if (listener != null) listeners.addIfAbsent(listener);
    }

    void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    private void notifyListeners() {
        main.post(() -> {
            for (Runnable r : listeners) {
                try { r.run(); } catch (Exception ignored) {}
            }
        });
    }

    void updateDetail(String state) {
        if (state == null) return;
        detailState = state;
        notifyListeners();
    }

    void markActive() {
        if (!everActive) {
            everActive = true;
            connectedElapsedMs = SystemClock.elapsedRealtime();
        }
        if (getState() != STATE_ACTIVE) {
            setActive();
        }
        notifyListeners();
    }

    @Override
    public void onShowIncomingCallUi() {
        if (selfManaged) {
            CallPresentation.update(this, true);
        }
    }

    @Override
    public void onStateChanged(int state) {
        if (selfManaged && TelecomBridge.connection == this) {
            CallPresentation.update(this, false);
        }
        notifyListeners();
        TelecomBridge.notifyObservers();
    }

    @Override
    public void onAnswer() {
        try {
            VoAnyService.beginCallForeground();
            detailState = "Connecting...";
            VoAny.answer();
            notifyListeners();
        } catch (Exception e) {
            VoAny.reject();
            finish(DisconnectCause.ERROR, e.getMessage());
        }
    }

    @Override
    public void onAnswer(int videoState) {
        onAnswer();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onCallAudioStateChanged(CallAudioState audio) {
        if (audio == null) return;
        muted = audio.isMuted();
        ImsController.telecomMuted = muted;
        supportedLegacyMask = audio.getSupportedRouteMask();
        activeRoute = mapLegacyRoute(audio.getRoute());
        android.util.Log.i("VoAnyTelecom", "Audio route=" + audio.getRoute() + " muted=" + muted);
        notifyListeners();
    }

    @Override
    @TargetApi(34)
    public void onAvailableCallEndpointsChanged(List<CallEndpoint> available) {
        endpoints = available == null ? Collections.emptyList() : new ArrayList<>(available);
        notifyListeners();
    }

    @Override
    @TargetApi(34)
    public void onCallEndpointChanged(CallEndpoint endpoint) {
        if (endpoint != null) {
            activeRoute = mapEndpointType(endpoint.getEndpointType());
            android.util.Log.i("VoAnyTelecom", "Telecom audio endpoint=" + endpoint.getEndpointType());
            notifyListeners();
        }
    }

    @Override
    @TargetApi(34)
    public void onMuteStateChanged(boolean isMuted) {
        muted = isMuted;
        ImsController.telecomMuted = isMuted;
        notifyListeners();
    }

    void toggleMute() {
        if (finished) return;
        muted = !muted;
        ImsController.telecomMuted = muted;
        notifyListeners();
    }

    List<AudioOption> availableAudioOptions() {
        List<AudioOption> result = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 34 && !endpoints.isEmpty()) {
            for (CallEndpoint ep : endpoints) {
                int rt = mapEndpointType(ep.getEndpointType());
                CharSequence name = ep.getEndpointName();
                String label = name != null && name.length() > 0 ? name.toString() : routeLabel(rt);
                result.add(new AudioOption(rt, label, ep, toLegacyMask(rt)));
            }
            return result;
        }
        if ((supportedLegacyMask & CallAudioState.ROUTE_BLUETOOTH) != 0) {
            result.add(new AudioOption(ROUTE_BLUETOOTH, "Bluetooth", null, CallAudioState.ROUTE_BLUETOOTH));
        }
        if ((supportedLegacyMask & CallAudioState.ROUTE_WIRED_HEADSET) != 0) {
            result.add(new AudioOption(ROUTE_WIRED_HEADSET, "Headset", null, CallAudioState.ROUTE_WIRED_HEADSET));
        }
        if ((supportedLegacyMask & CallAudioState.ROUTE_EARPIECE) != 0) {
            result.add(new AudioOption(ROUTE_EARPIECE, "Earpiece", null, CallAudioState.ROUTE_EARPIECE));
        }
        result.add(new AudioOption(ROUTE_SPEAKER, "Speaker", null, CallAudioState.ROUTE_SPEAKER));
        return result;
    }

    void selectAudioOption(AudioOption option) {
        if (finished || option == null) return;
        if (Build.VERSION.SDK_INT >= 34 && option.endpoint != null) {
            requestCallEndpointChange(option.endpoint, CallPresentation.context().getMainExecutor(),
                    new OutcomeReceiver<Void, CallEndpointException>() {
                        @Override public void onResult(Void result) {
                            activeRoute = option.routeType;
                            notifyListeners();
                        }
                        @Override public void onError(CallEndpointException error) {
                            android.util.Log.w("VoAnyTelecom", "Telecom audio route change failed", error);
                            Toast.makeText(CallPresentation.context(), "Audio route failed: " + error.getMessage(), Toast.LENGTH_SHORT).show();
                        }
                    });
            return;
        }
        setAudioRouteCompat(option.legacyRouteMask);
        activeRoute = option.routeType;
        notifyListeners();
    }

    void toggleSpeaker() {
        if (finished) return;
        boolean wantSpeaker = activeRoute != ROUTE_SPEAKER;
        List<AudioOption> opts = availableAudioOptions();
        if (wantSpeaker) {
            for (AudioOption o : opts) {
                if (o.routeType == ROUTE_SPEAKER) { selectAudioOption(o); return; }
            }
        } else {
            // Prefer Bluetooth/Headset if available, else Earpiece
            for (int pref : new int[]{ROUTE_BLUETOOTH, ROUTE_WIRED_HEADSET, ROUTE_EARPIECE}) {
                for (AudioOption o : opts) {
                    if (o.routeType == pref) { selectAudioOption(o); return; }
                }
            }
        }
        route(wantSpeaker);
    }

    void route(boolean speaker) {
        if (finished) return;
        if (Build.VERSION.SDK_INT >= 34) {
            int type = speaker ? CallEndpoint.TYPE_SPEAKER : CallEndpoint.TYPE_EARPIECE;
            for (CallEndpoint endpoint : endpoints) {
                if (endpoint.getEndpointType() == type) {
                    selectAudioOption(new AudioOption(speaker ? ROUTE_SPEAKER : ROUTE_EARPIECE,
                            routeLabel(speaker ? ROUTE_SPEAKER : ROUTE_EARPIECE), endpoint,
                            speaker ? CallAudioState.ROUTE_SPEAKER : CallAudioState.ROUTE_EARPIECE));
                    return;
                }
            }
        }
        setAudioRouteCompat(speaker ? CallAudioState.ROUTE_SPEAKER : CallAudioState.ROUTE_EARPIECE);
        activeRoute = speaker ? ROUTE_SPEAKER : ROUTE_EARPIECE;
        notifyListeners();
    }

    @SuppressWarnings("deprecation")
    private void setAudioRouteCompat(int mask) {
        setAudioRoute(mask);
    }

    @Override
    public void onHold() {
        if (finished) return;
        detailState = "Holding call";
        VoAny.setHold(true);
        setOnHold();
        notifyListeners();
    }

    @Override
    public void onUnhold() {
        if (finished) return;
        detailState = "Resuming call";
        VoAny.setHold(false);
        setActive();
        notifyListeners();
    }

    @Override
    public void onPlayDtmfTone(char c) {
        if (!finished) VoAny.sendDtmf(c);
    }

    @Override
    public void onReject() {
        rejected = true;
        VoAny.reject();
        finish(DisconnectCause.REJECTED, "Declined");
    }

    @Override
    public void onDisconnect() {
        localHangup = true;
        detailState = "Ending call...";
        notifyListeners();
        VoAny.hangup();
        // Safety deadline so a dead network can never wedge the Telecom connection
        main.postDelayed(() -> {
            if (!finished) {
                finish(DisconnectCause.LOCAL, "Call ended");
            }
        }, 6_000L);
    }

    @Override
    public void onAbort() {
        localHangup = true;
        VoAny.hangup();
        finish(DisconnectCause.CANCELED, "Cancelled");
    }

    void finish(int code, String reason) {
        if (finished) return;
        finished = true;
        endReason = reason == null || reason.isEmpty() ? "Call ended" : reason;
        TelecomBridge.lastEnded = this;

        int durationSec = everActive && connectedElapsedMs > 0
                ? (int) Math.max(0, (SystemClock.elapsedRealtime() - connectedElapsedMs) / 1000L)
                : 0;
        int direction;
        if (!incoming) {
            direction = CallLogStore.DIR_OUTGOING;
        } else if (everActive) {
            direction = CallLogStore.DIR_INCOMING;
        } else if (rejected) {
            direction = CallLogStore.DIR_REJECTED;
        } else {
            direction = CallLogStore.DIR_MISSED;
        }
        try {
            if (CallPresentation.context() != null) {
                CallLogStore.get(CallPresentation.context()).record(
                        VoAny.subscription(), number, displayName, direction, createdWallMs, durationSec, endReason);
            }
        } catch (Exception ignored) {}

        if (localHangup && (code == DisconnectCause.REMOTE || code == DisconnectCause.ERROR)) {
            code = DisconnectCause.LOCAL;
            endReason = "Call ended";
        } else if (incoming && !everActive && !rejected && !localHangup && code == DisconnectCause.REMOTE) {
            code = DisconnectCause.MISSED;
        }
        if (code == DisconnectCause.ERROR && CallPresentation.context() != null) {
            Toast.makeText(CallPresentation.context(), endReason, Toast.LENGTH_LONG).show();
        }
        setDisconnected(new DisconnectCause(code, endReason));
        destroy();
        if (selfManaged) {
            CallPresentation.clear();
        }
        TelecomBridge.released(this);
        VoAnyService.endCallForeground();
        notifyListeners();
    }

    static String routeLabel(int routeType) {
        switch (routeType) {
            case ROUTE_SPEAKER: return "Speaker";
            case ROUTE_BLUETOOTH: return "Bluetooth";
            case ROUTE_WIRED_HEADSET: return "Headset";
            default: return "Earpiece";
        }
    }

    @TargetApi(34)
    private static int mapEndpointType(int type) {
        switch (type) {
            case CallEndpoint.TYPE_SPEAKER: return ROUTE_SPEAKER;
            case CallEndpoint.TYPE_BLUETOOTH: return ROUTE_BLUETOOTH;
            case CallEndpoint.TYPE_WIRED_HEADSET: return ROUTE_WIRED_HEADSET;
            default: return ROUTE_EARPIECE;
        }
    }

    private static int mapLegacyRoute(int route) {
        switch (route) {
            case CallAudioState.ROUTE_SPEAKER: return ROUTE_SPEAKER;
            case CallAudioState.ROUTE_BLUETOOTH: return ROUTE_BLUETOOTH;
            case CallAudioState.ROUTE_WIRED_HEADSET: return ROUTE_WIRED_HEADSET;
            default: return ROUTE_EARPIECE;
        }
    }

    private static int toLegacyMask(int routeType) {
        switch (routeType) {
            case ROUTE_SPEAKER: return CallAudioState.ROUTE_SPEAKER;
            case ROUTE_BLUETOOTH: return CallAudioState.ROUTE_BLUETOOTH;
            case ROUTE_WIRED_HEADSET: return CallAudioState.ROUTE_WIRED_HEADSET;
            default: return CallAudioState.ROUTE_EARPIECE;
        }
    }
}
