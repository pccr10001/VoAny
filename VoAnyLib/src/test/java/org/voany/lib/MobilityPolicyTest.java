package org.voany.lib;

import android.net.Network;
import org.junit.Test;
import org.voany.android.net.NetworkPaths;
import java.util.Arrays;
import java.util.Collections;
import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;
import static org.voany.lib.MobilityPolicy.Result.*;
import static org.voany.lib.MobilityPolicy.SwitchAction.*;

public class MobilityPolicyTest {
    @Test public void losingAllNetworksRetainsSessionEvenAfterDeadline() {
        assertEquals(WAIT_FOR_NETWORK, MobilityPolicy.check(false, true, 8, 8, 20000, 10000));
        assertEquals(WAIT_FOR_NETWORK, MobilityPolicy.checkGeneration(false, true, true, 5, 4, 20000, 10000));
    }

    @Test public void peerWithoutMobikeRebuildsImmediately() {
        assertEquals(REBUILD, MobilityPolicy.check(true, false, 8, 8, 1, 10000));
        assertEquals(REBUILD, MobilityPolicy.checkGeneration(true, false, true, 5, 4, 1, 10000));
    }

    @Test public void incompatibleOuterAddressFamilyRebuildsImmediately() {
        // e.g. IPv4-only outer IKE_SA migrating to pure IPv6-only network
        assertEquals(REBUILD, MobilityPolicy.checkGeneration(true, true, false, 5, 4, 500, 12000));
    }

    @Test public void oldRepliesAndStaleGenerationsDoNotConfirmNewPath() {
        assertEquals(WAIT_FOR_REPLY, MobilityPolicy.check(true, true, 8, 8, 9999, 10000));
        assertEquals(WAIT_FOR_REPLY, MobilityPolicy.check(true, true, 8, 7, 9999, 10000));
        // Stale gen 4 reply cannot verify path gen 5
        assertEquals(WAIT_FOR_REPLY, MobilityPolicy.checkGeneration(true, true, true, 5, 4, 5000, 12000));
    }

    @Test public void authenticatedGenerationReplyConfirmsMigration() {
        assertEquals(VERIFIED, MobilityPolicy.check(true, true, 8, 9, 500, 10000));
        assertEquals(VERIFIED, MobilityPolicy.checkGeneration(true, true, true, 5, 5, 500, 12000));
    }

    @Test public void unresponsivePathRebuildsAtDeadline() {
        assertEquals(REBUILD, MobilityPolicy.check(true, true, 8, 8, 10000, 10000));
        assertEquals(REBUILD, MobilityPolicy.checkGeneration(true, true, true, 5, 4, 12000, 12000));
    }

    @Test public void neverLeavesHealthyValidatedNetworkForUnvalidatedOrQuarantinedWifi() {
        assertEquals(KEEP, MobilityPolicy.decideSwitch("CELL:rmnet0", true, true, false, "WIFI:wlan0", false, false));
        assertEquals(KEEP, MobilityPolicy.decideSwitch("CELL:rmnet0", true, true, false, "WIFI:wlan0", true, true));
    }

    @Test public void failsOverImmediatelyWhenCurrentLosesValidationOrDisappears() {
        assertEquals(SWITCH_IMMEDIATELY, MobilityPolicy.decideSwitch("WIFI:wlan0", false, false, false, "CELL:rmnet0", true, false));
        assertEquals(SWITCH_IMMEDIATELY, MobilityPolicy.decideSwitch("WIFI:wlan0", true, false, false, "CELL:rmnet0", true, false));
        assertEquals(SWITCH_IMMEDIATELY, MobilityPolicy.decideSwitch("WIFI:wlan0", true, true, true, "CELL:rmnet0", true, false));
    }

    @Test public void debouncesUpgradeFromHealthyCellularToNewlyValidatedWifi() {
        assertEquals(DEBOUNCE, MobilityPolicy.decideSwitch("CELL:rmnet0", true, true, false, "WIFI:wlan0", true, false));
    }

    /**
     * Full torture simulation of the exact worst-case flap storm:
     * WiFi -> Cellular -> WiFi -> Cellular -> WiFi packet loss -> Unstable WiFi
     * -> Phone auto-switches to Cellular -> Reconnects to unstable WiFi -> Switches back to Cellular.
     */
    @Test public void tortureSequenceQuarantinesFlakyWifiAndPinsToHealthyCellularWithSafetyHatch() {
        MobilityPolicy.FlapGuard guard = new MobilityPolicy.FlapGuard();
        Network wifiNet = mock(Network.class);
        Network cellNet = mock(Network.class);

        NetworkPaths.Candidate goodWifi = new NetworkPaths.Candidate(
                wifiNet, "Wi-Fi:wlan0", "Wi-Fi", NetworkPaths.PRIORITY_WIFI, true, false, false, true, false, true, "wlan0|v4=true|v6=false|[192.168.1.5/24]");
        NetworkPaths.Candidate lossyWifi = new NetworkPaths.Candidate(
                wifiNet, "Wi-Fi:wlan0", "Wi-Fi", NetworkPaths.PRIORITY_WIFI, false, false, false, true, false, true, "wlan0|v4=true|v6=false|[192.168.1.5/24]");
        NetworkPaths.Candidate goodCell = new NetworkPaths.Candidate(
                cellNet, "Cellular:rmnet0", "Cellular", NetworkPaths.PRIORITY_CELLULAR, true, false, false, true, true, true, "rmnet0|v4=true|v6=true|[10.1.2.3/32]");

        long t = 10_000L;

        // 1. Start on validated Wi-Fi
        NetworkPaths.Candidate chosen = NetworkPaths.selectBest(Arrays.asList(goodWifi, goodCell), wifiNet, null, guard, t);
        assertSame(goodWifi, chosen);
        guard.onSelected(goodWifi.key, goodWifi.label, t);

        // 2. Wi-Fi drops quickly (t+5s -> rapid flap strike #1); fail over immediately to Cellular
        t += 5_000L;
        assertFalse(guard.onLostOrInvalidated(goodWifi.key, goodWifi.label, true, t));
        chosen = NetworkPaths.selectBest(Collections.singletonList(goodCell), cellNet, wifiNet, guard, t);
        assertSame(goodCell, chosen);
        guard.onSelected(goodCell.key, goodCell.label, t);

        // 3. Phone reconnects to Wi-Fi and briefly validates (t+10s) -> debounced upgrade back to Wi-Fi
        t += 5_000L;
        chosen = NetworkPaths.selectBest(Arrays.asList(goodWifi, goodCell), wifiNet, cellNet, guard, t);
        assertSame(goodWifi, chosen);
        assertEquals(DEBOUNCE, MobilityPolicy.decideSwitch(goodCell.key, true, true, false, goodWifi.key, true, false));
        guard.onSelected(goodWifi.key, goodWifi.label, t);

        // 4. Wi-Fi suffers packet loss and loses NET_CAPABILITY_VALIDATED (t+16s -> rapid flap strike #2 => QUARANTINED!)
        t += 6_000L;
        assertTrue("Second rapid flap must quarantine flaky Wi-Fi",
                guard.onLostOrInvalidated(goodWifi.key, goodWifi.label, true, t));
        assertTrue(guard.isQuarantined(goodWifi.key, t));
        assertTrue(guard.summary(t).contains("Avoiding unstable Wi-Fi"));

        // Even while dead Wi-Fi stays associated (and in VPN mode with systemDefault=null), pick Cellular immediately!
        chosen = NetworkPaths.selectBest(Arrays.asList(lossyWifi, goodCell), null, wifiNet, guard, t);
        assertSame(goodCell, chosen);
        guard.onSelected(goodCell.key, goodCell.label, t);

        // 5. Phone auto-reconnects to unstable Wi-Fi & Android momentarily marks Wi-Fi validated + default!
        // Quarantine MUST keep VoAny pinned to healthy Cellular with ZERO disruption!
        t += 8_000L;
        chosen = NetworkPaths.selectBest(Arrays.asList(goodWifi, goodCell), wifiNet, cellNet, guard, t);
        assertSame("Quarantined Wi-Fi must NOT steal traffic from healthy Cellular", goodCell, chosen);
        assertEquals(KEEP, MobilityPolicy.decideSwitch(goodCell.key, true, true, false, chosen.key, true, false));

        // 6. Safety hatch: if Cellular ALSO disappears while Wi-Fi is quarantined, use Wi-Fi rather than going offline!
        t += 5_000L;
        chosen = NetworkPaths.selectBest(Collections.singletonList(goodWifi), wifiNet, cellNet, guard, t);
        assertSame("Safety hatch must still use quarantined Wi-Fi if no other network exists", goodWifi, chosen);

        // 7. After cooldown expires (45s), Wi-Fi becomes eligible again
        t += 45_000L;
        assertFalse(guard.isQuarantined(goodWifi.key, t));
        chosen = NetworkPaths.selectBest(Arrays.asList(goodWifi, goodCell), wifiNet, cellNet, guard, t);
        assertSame(goodWifi, chosen);

        // 8. If Wi-Fi fails MOBIKE twice more -> exponential backoff increases quarantine duration (90s)
        guard.onFailure(goodWifi.key, goodWifi.label, t);
        assertTrue(guard.onFailure(goodWifi.key, goodWifi.label, t + 1_000L));
        assertTrue(guard.remainingQuarantineMs(goodWifi.key, t + 1_000L) >= 89_000L);
    }
}
