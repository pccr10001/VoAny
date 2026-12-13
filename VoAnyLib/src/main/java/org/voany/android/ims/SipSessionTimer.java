package org.voany.android.ims;

import org.voany.android.sip.SipMessage;
import java.util.Locale;

/**
 * RFC 4028 SIP Session Timers (mandatory per 3GPP TS 24.229 & GSMA IR.92 Section 2.4.4).
 */
public final class SipSessionTimer {
    public static final int DEFAULT_EXPIRES = 1800;
    public static final int MIN_SE = 90;

    public static final class Negotiation {
        public final boolean active;
        public final boolean reject422;
        public final int expiresSeconds;
        public final int minSeSeconds;
        public final String refresher; // "uac" or "uas", or null if inactive
        public final boolean weRefresh;
        public final boolean requireTimer;

        private Negotiation(boolean active, boolean reject422, int expiresSeconds, int minSeSeconds,
                            String refresher, boolean weRefresh, boolean requireTimer) {
            this.active = active;
            this.reject422 = reject422;
            this.expiresSeconds = expiresSeconds;
            this.minSeSeconds = minSeSeconds;
            this.refresher = refresher;
            this.weRefresh = weRefresh;
            this.requireTimer = requireTimer;
        }

        public static Negotiation inactive() {
            return new Negotiation(false, false, 0, MIN_SE, null, false, false);
        }

        public static Negotiation tooSmall(int minSe) {
            return new Negotiation(false, true, 0, Math.max(MIN_SE, minSe), null, false, false);
        }

        public static Negotiation active(int expires, int minSe, String refresher, boolean weRefresh, boolean requireTimer) {
            return new Negotiation(true, false, expires, minSe, refresher, weRefresh, requireTimer);
        }

        public String headerValue() {
            return active ? expiresSeconds + ";refresher=" + refresher : null;
        }

        public long refreshDelayNanos() {
            return active ? Math.max(1L, expiresSeconds / 2L) * 1_000_000_000L : Long.MAX_VALUE;
        }

        public long expiryNanos() {
            return active ? Math.max(1L, (long) expiresSeconds) * 1_000_000_000L : Long.MAX_VALUE;
        }
    }

    public static int parseDelta(String header) {
        if (header == null) return -1;
        String first = header.split(";", 2)[0].trim();
        try {
            int val = Integer.parseInt(first);
            return val > 0 ? val : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    public static String parseRefresher(String header) {
        if (header == null) return null;
        String r = SipMessage.parameter(header, "refresher");
        if ("uac".equalsIgnoreCase(r)) return "uac";
        if ("uas".equalsIgnoreCase(r)) return "uas";
        return null;
    }

    public static boolean hasToken(SipMessage message, String headerName, String token) {
        for (String h : message.values(headerName)) {
            for (String item : h.split(",")) {
                if (item.trim().equalsIgnoreCase(token)) return true;
            }
        }
        return false;
    }

    /** Negotiate RFC 4028 Session-Expires as UAS on an incoming INVITE / re-INVITE / UPDATE. */
    public static Negotiation negotiateAsUas(SipMessage request) {
        String seHeader = request.first("Session-Expires");
        if (seHeader == null) seHeader = request.first("x");
        int peerMinSe = parseDelta(request.first("Min-SE"));
        int effectiveMinSe = Math.max(MIN_SE, peerMinSe > 0 ? peerMinSe : MIN_SE);
        if (seHeader == null) {
            return Negotiation.inactive();
        }
        int se = parseDelta(seHeader);
        if (se < effectiveMinSe) {
            return Negotiation.tooSmall(effectiveMinSe);
        }
        String requestedRefresher = parseRefresher(seHeader);
        boolean peerSupportsTimer = hasToken(request, "Supported", "timer")
                || hasToken(request, "Require", "timer");
        String chosen;
        if ("uac".equals(requestedRefresher) && peerSupportsTimer) {
            chosen = "uac";
        } else if ("uas".equals(requestedRefresher)) {
            chosen = "uas";
        } else {
            chosen = peerSupportsTimer ? "uac" : "uas";
        }
        boolean weRefresh = "uas".equals(chosen);
        boolean requireTimer = "uac".equals(chosen);
        return Negotiation.active(se, effectiveMinSe, chosen, weRefresh, requireTimer);
    }

    /** Parse RFC 4028 Session-Expires from a 200 OK received by UAC. */
    public static Negotiation parseAsUac(SipMessage response) {
        String seHeader = response.first("Session-Expires");
        if (seHeader == null) seHeader = response.first("x");
        if (seHeader == null) return Negotiation.inactive();
        int se = parseDelta(seHeader);
        if (se < MIN_SE) return Negotiation.inactive();
        String refresher = parseRefresher(seHeader);
        if (refresher == null) refresher = "uac";
        boolean weRefresh = "uac".equals(refresher.toLowerCase(Locale.ROOT));
        return Negotiation.active(se, MIN_SE, refresher, weRefresh, false);
    }

    private SipSessionTimer() {}
}
