package org.voany.android;

import android.net.*;
import org.junit.*;
import org.voany.android.net.*;
import java.net.InetAddress;
import java.util.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class NetworkPathsTest {
    private NetworkCapabilities capability(boolean physical, boolean validated, int transport) {
        NetworkCapabilities c = mock(NetworkCapabilities.class);
        when(c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
        when(c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)).thenReturn(physical);
        when(c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)).thenReturn(validated);
        when(c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)).thenReturn(true);
        if (transport >= 0) when(c.hasTransport(transport)).thenReturn(true);
        return c;
    }

    @Test public void skipsVpnAndLostPhysicalNetworkDuringOverlap() {
        ConnectivityManager cm = mock(ConnectivityManager.class);
        Network vpn = mock(Network.class), wifi = mock(Network.class), other = mock(Network.class);
        NetworkCapabilities virtual = capability(false, true, -1);
        NetworkCapabilities physical = capability(true, true, NetworkCapabilities.TRANSPORT_WIFI);
        when(cm.getAllNetworks()).thenReturn(new Network[]{vpn, wifi, other});
        when(cm.getActiveNetwork()).thenReturn(vpn);
        when(cm.getNetworkCapabilities(vpn)).thenReturn(virtual);
        when(cm.getNetworkCapabilities(wifi)).thenReturn(physical);
        when(cm.getNetworkCapabilities(other)).thenReturn(physical);
        assertSame(wifi, NetworkPaths.select(cm, null, wifi));
        assertSame(other, NetworkPaths.select(cm, wifi, wifi));
    }

    @Test public void prefersNewDefaultPhysicalPathAndWaitsIfNoneRemain() {
        ConnectivityManager cm = mock(ConnectivityManager.class);
        Network first = mock(Network.class), next = mock(Network.class);
        NetworkCapabilities physical = capability(true, true, NetworkCapabilities.TRANSPORT_CELLULAR);
        when(cm.getAllNetworks()).thenReturn(new Network[]{first, next});
        when(cm.getNetworkCapabilities(first)).thenReturn(physical);
        when(cm.getNetworkCapabilities(next)).thenReturn(physical);
        when(cm.getActiveNetwork()).thenReturn(next);
        assertSame(next, NetworkPaths.select(cm, null, first));
        when(cm.getAllNetworks()).thenReturn(new Network[]{next});
        assertNull(NetworkPaths.select(cm, next, first));
    }

    @Test public void vpnModePrefersValidatedCellularOverUnvalidatedDeadWifiEvenWhenWifiWasCurrent() {
        ConnectivityManager cm = mock(ConnectivityManager.class);
        Network vpn = mock(Network.class), deadWifi = mock(Network.class), cell = mock(Network.class);
        NetworkCapabilities vpnCaps = capability(false, true, -1);
        NetworkCapabilities deadWifiCaps = capability(true, false, NetworkCapabilities.TRANSPORT_WIFI);
        NetworkCapabilities cellCaps = capability(true, true, NetworkCapabilities.TRANSPORT_CELLULAR);
        when(cm.getAllNetworks()).thenReturn(new Network[]{vpn, deadWifi, cell});
        when(cm.getActiveNetwork()).thenReturn(vpn);
        when(cm.getNetworkCapabilities(vpn)).thenReturn(vpnCaps);
        when(cm.getNetworkCapabilities(deadWifi)).thenReturn(deadWifiCaps);
        when(cm.getNetworkCapabilities(cell)).thenReturn(cellCaps);

        assertSame(cell, NetworkPaths.select(cm, null, deadWifi));
    }

    @Test public void avoidsCaptivePortalWifiWhenValidatedCellularExists() {
        ConnectivityManager cm = mock(ConnectivityManager.class);
        Network captiveWifi = mock(Network.class), cell = mock(Network.class);
        NetworkCapabilities captiveCaps = capability(true, false, NetworkCapabilities.TRANSPORT_WIFI);
        when(captiveCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)).thenReturn(true);
        NetworkCapabilities cellCaps = capability(true, true, NetworkCapabilities.TRANSPORT_CELLULAR);
        when(cm.getAllNetworks()).thenReturn(new Network[]{captiveWifi, cell});
        when(cm.getActiveNetwork()).thenReturn(captiveWifi);
        when(cm.getNetworkCapabilities(captiveWifi)).thenReturn(captiveCaps);
        when(cm.getNetworkCapabilities(cell)).thenReturn(cellCaps);

        assertSame(cell, NetworkPaths.select(cm, null, captiveWifi));
    }

    @Test public void stableFingerprintIgnoresLinkLocalAndSlaacMetadataChurn() throws Exception {
        LinkAddress globalV6 = mock(LinkAddress.class);
        when(globalV6.getAddress()).thenReturn(InetAddress.getByName("2001:db8::42"));
        when(globalV6.getPrefixLength()).thenReturn(64);
        LinkAddress linkLocal = mock(LinkAddress.class);
        when(linkLocal.getAddress()).thenReturn(InetAddress.getByName("fe80::1"));
        when(linkLocal.getPrefixLength()).thenReturn(64);

        LinkProperties lp1 = mock(LinkProperties.class);
        when(lp1.getInterfaceName()).thenReturn("wlan0");
        when(lp1.getLinkAddresses()).thenReturn(Arrays.asList(globalV6, linkLocal));
        when(lp1.getRoutes()).thenReturn(Collections.emptyList());

        LinkProperties lp2 = mock(LinkProperties.class);
        when(lp2.getInterfaceName()).thenReturn("wlan0");
        when(lp2.getLinkAddresses()).thenReturn(Collections.singletonList(globalV6));
        when(lp2.getRoutes()).thenReturn(Collections.emptyList());

        assertEquals(NetworkPaths.stableFingerprint(lp1), NetworkPaths.stableFingerprint(lp2));

        LinkAddress rotatedV6 = mock(LinkAddress.class);
        when(rotatedV6.getAddress()).thenReturn(InetAddress.getByName("2001:db8::99"));
        when(rotatedV6.getPrefixLength()).thenReturn(64);
        LinkProperties lp3 = mock(LinkProperties.class);
        when(lp3.getInterfaceName()).thenReturn("wlan0");
        when(lp3.getLinkAddresses()).thenReturn(Collections.singletonList(rotatedV6));
        when(lp3.getRoutes()).thenReturn(Collections.emptyList());

        assertNotEquals(NetworkPaths.stableFingerprint(lp1), NetworkPaths.stableFingerprint(lp3));
    }

    @Test public void detectsOuterAddressFamilyCompatibility() {
        Network n = mock(Network.class);
        NetworkPaths.Candidate v4Only = new NetworkPaths.Candidate(n, "k", "Wi-Fi", 2, true, false, false, true, false, true, "fp");
        NetworkPaths.Candidate v6Only = new NetworkPaths.Candidate(n, "k", "Cellular", 1, true, false, false, false, true, true, "fp");
        NetworkPaths.Candidate dual = new NetworkPaths.Candidate(n, "k", "Cellular", 1, true, false, false, true, true, true, "fp");

        assertTrue(NetworkPaths.familyCompatible(v4Only, 4));
        assertFalse(NetworkPaths.familyCompatible(v4Only, 6));
        assertFalse(NetworkPaths.familyCompatible(v6Only, 4));
        assertTrue(NetworkPaths.familyCompatible(v6Only, 6));
        assertTrue(NetworkPaths.familyCompatible(dual, 4));
        assertTrue(NetworkPaths.familyCompatible(dual, 6));
    }
}
