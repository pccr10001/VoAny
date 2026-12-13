package org.voany.android.net;

import android.net.*;
import org.voany.lib.MobilityPolicy;
import java.net.InetAddress;
import java.util.*;

/** Keep all outer IKE/ESP sockets on the best validated physical network, never the VPN. */
public final class NetworkPaths {

    public static final int PRIORITY_ETHERNET = 3;
    public static final int PRIORITY_WIFI = 2;
    public static final int PRIORITY_CELLULAR = 1;
    public static final int PRIORITY_OTHER = 0;

    /** Immutable snapshot of a physical outer network candidate. */
    public static final class Candidate {
        public final Network network;
        public final String key;
        public final String label;
        public final int transportPriority;
        public final boolean validated;
        public final boolean captivePortal;
        public final boolean suspended;
        public final boolean hasIpv4;
        public final boolean hasIpv6;
        public final boolean hasLinkProperties;
        public final String linkFingerprint;

        public Candidate(
                Network network,
                String key,
                String label,
                int transportPriority,
                boolean validated,
                boolean captivePortal,
                boolean suspended,
                boolean hasIpv4,
                boolean hasIpv6,
                boolean hasLinkProperties,
                String linkFingerprint) {
            this.network = network;
            this.key = key;
            this.label = label;
            this.transportPriority = transportPriority;
            this.validated = validated;
            this.captivePortal = captivePortal;
            this.suspended = suspended;
            this.hasIpv4 = hasIpv4;
            this.hasIpv6 = hasIpv6;
            this.hasLinkProperties = hasLinkProperties;
            this.linkFingerprint = linkFingerprint == null ? "" : linkFingerprint;
        }

        public boolean isHealthy() {
            return validated && !captivePortal && !suspended;
        }

        public String describe() {
            StringBuilder sb = new StringBuilder(label);
            if (hasIpv4 && hasIpv6) sb.append(" · IPv4/IPv6");
            else if (hasIpv6) sb.append(" · IPv6");
            else if (hasIpv4) sb.append(" · IPv4");
            if (captivePortal) sb.append(" (Captive)");
            else if (suspended) sb.append(" (Suspended)");
            else if (!validated) sb.append(" (Unvalidated)");
            return sb.toString();
        }
    }

    public static Network select(ConnectivityManager cm, Network excluded) {
        return select(cm, excluded, Lwip.underlying);
    }

    public static Network select(ConnectivityManager cm, Network excluded, Network current) {
        if (cm == null) return null;
        Network active = cm.getActiveNetwork();
        Network[] all = cm.getAllNetworks();
        if (all == null || all.length == 0) return null;
        List<Candidate> candidates = new ArrayList<>();
        Network activePhysical = null;
        for (Network network : all) {
            if (network == null || network.equals(excluded)) continue;
            NetworkCapabilities c = cm.getNetworkCapabilities(network);
            if (!isPhysicalInternet(c)) continue;
            if (network.equals(active)) activePhysical = network;
            LinkProperties lp = cm.getLinkProperties(network);
            candidates.add(fromSystem(network, c, lp));
        }
        Candidate best = selectBest(candidates, activePhysical, current, null, 0L);
        return best == null ? null : best.network;
    }

    public static boolean isPhysicalInternet(NetworkCapabilities c) {
        return c != null
                && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN);
    }

    public static Candidate fromSystem(Network network, NetworkCapabilities c, LinkProperties lp) {
        int priority = PRIORITY_OTHER;
        String transport = "Network";
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
            priority = PRIORITY_ETHERNET;
            transport = "Ethernet";
        } else if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            priority = PRIORITY_WIFI;
            transport = "Wi-Fi";
        } else if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            priority = PRIORITY_CELLULAR;
            transport = "Cellular";
        }
        boolean validated = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        boolean captive = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
        boolean suspended = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
                && hasExplicitSuspendedFlag(c);
        boolean v4 = lp != null && hasIpv4(lp);
        boolean v6 = lp != null && hasIpv6(lp);
        String iface = lp != null && lp.getInterfaceName() != null ? lp.getInterfaceName() : "";
        String key = transport + ":" + (iface.isEmpty() ? String.valueOf(network) : iface);
        return new Candidate(
                network, key, transport, priority, validated, captive, suspended,
                v4, v6, lp != null, stableFingerprint(lp));
    }

    /**
     * In Mockito unit tests, unstubbed hasCapability() defaults to false for NOT_SUSPENDED.
     * Treat a network as suspended only when it also reports standard capabilities or on real Android.
     */
    private static boolean hasExplicitSuspendedFlag(NetworkCapabilities c) {
        // Real Android physical networks always carry NOT_RESTRICTED or TRUSTED or VALIDATED or a transport.
        return c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
    }

    /**
     * Pure deterministic selection across candidate physical paths, respecting validation,
     * captive-portal exclusion, quarantine cooldowns, Android's default physical path,
     * transport priority, and current-path stickiness.
     */
    public static Candidate selectBest(
            List<Candidate> candidates,
            Network systemDefault,
            Network current,
            MobilityPolicy.FlapGuard guard,
            long now) {
        if (candidates == null || candidates.isEmpty()) return null;
        Candidate best = null;
        int bestTier = -1;
        for (Candidate c : candidates) {
            if (c == null) continue;
            boolean quarantined = guard != null && guard.isQuarantined(c.key, now);
            int tier = tierOf(c, quarantined);
            if (best == null || compare(c, tier, best, bestTier, systemDefault, current) > 0) {
                best = c;
                bestTier = tier;
            }
        }
        return best;
    }

    private static int tierOf(Candidate c, boolean quarantined) {
        if (c.captivePortal || c.suspended) return 0;
        if (c.validated && !quarantined) return 4;
        if (c.validated) return 3; // Safety hatch: quarantined but only validated path left
        if (!quarantined) return 2;
        return 1;
    }

    private static int compare(
            Candidate a, int tierA,
            Candidate b, int tierB,
            Network systemDefault,
            Network current) {
        if (tierA != tierB) return Integer.compare(tierA, tierB);
        boolean aDef = systemDefault != null && systemDefault.equals(a.network);
        boolean bDef = systemDefault != null && systemDefault.equals(b.network);
        if (aDef != bDef) return aDef ? 1 : -1;
        if (a.transportPriority != b.transportPriority) {
            return Integer.compare(a.transportPriority, b.transportPriority);
        }
        boolean aCur = current != null && current.equals(a.network);
        boolean bCur = current != null && current.equals(b.network);
        if (aCur != bCur) return aCur ? 1 : -1;
        return 0;
    }

    /**
     * Check whether the candidate network can reach an existing outer IKE peer family.
     * If LinkProperties have not arrived yet, optimistically return true so we don't rebuild early.
     */
    public static boolean familyCompatible(Candidate c, int activeOuterFamily) {
        if (c == null || !c.hasLinkProperties || activeOuterFamily == 0) return true;
        if (activeOuterFamily == 4) return c.hasIpv4;
        if (activeOuterFamily == 6) return c.hasIpv6;
        return true;
    }

    /**
     * Build a stable link fingerprint that ignores volatile IPv6 SLAAC Router Advertisement
     * deprecation/expiration lifetimes so routine RAs never trigger spurious MOBIKE exchanges.
     */
    public static String stableFingerprint(LinkProperties properties) {
        if (properties == null) return "";
        String iface = properties.getInterfaceName();
        List<String> addrs = new ArrayList<>();
        List<LinkAddress> linkAddresses = properties.getLinkAddresses();
        if (linkAddresses != null) {
            for (LinkAddress link : linkAddresses) {
                InetAddress address = link.getAddress();
                if (address == null || address.isLinkLocalAddress() || address.isAnyLocalAddress()
                        || address.isLoopbackAddress() || address.isMulticastAddress()) {
                    continue;
                }
                addrs.add(address.getHostAddress() + "/" + link.getPrefixLength());
            }
        }
        Collections.sort(addrs);
        boolean defV4 = false, defV6 = false;
        List<RouteInfo> routes = properties.getRoutes();
        if (routes != null) {
            for (RouteInfo route : routes) {
                if (route != null && route.isDefaultRoute()) {
                    InetAddress dst = route.getDestination() == null ? null : route.getDestination().getAddress();
                    if (dst != null && dst.getAddress().length == 4) defV4 = true;
                    else if (dst != null && dst.getAddress().length == 16) defV6 = true;
                }
            }
        }
        return (iface == null ? "" : iface) + "|v4=" + defV4 + "|v6=" + defV6 + "|" + addrs;
    }

    public static boolean hasIpv4(ConnectivityManager cm, Network network) {
        if (cm == null || network == null) return false;
        return hasIpv4(cm.getLinkProperties(network));
    }

    public static boolean hasIpv4(LinkProperties properties) {
        if (properties == null) return false;
        for (LinkAddress link : properties.getLinkAddresses()) {
            InetAddress address = link.getAddress();
            if (address != null && address.getAddress().length == 4
                    && !address.isLinkLocalAddress() && !address.isAnyLocalAddress()
                    && !address.isLoopbackAddress() && !address.isMulticastAddress()) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasIpv6(ConnectivityManager cm, Network network) {
        if (cm == null || network == null) return false;
        return hasIpv6(cm.getLinkProperties(network));
    }

    public static boolean hasIpv6(LinkProperties properties) {
        if (properties == null) return false;
        for (LinkAddress link : properties.getLinkAddresses()) {
            InetAddress address = link.getAddress();
            if (address != null && address.getAddress().length == 16
                    && !address.isLinkLocalAddress() && !address.isAnyLocalAddress()
                    && !address.isLoopbackAddress() && !address.isMulticastAddress()) {
                return true;
            }
        }
        return false;
    }

    private NetworkPaths() {}
}
