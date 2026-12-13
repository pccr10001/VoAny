package org.voany.android.ims;

import org.voany.android.sip.SipMessage;
import java.io.IOException;
import java.util.*;

public final class ImsSecurity {
    public static final class ServerProposal {
        public final String raw;
        public final boolean sha1;
        public final boolean aesCbc;
        public final int portC, portS;
        public final int spiC, spiS;
        public final double q;
        ServerProposal(String raw, boolean sha1, boolean aesCbc, int portC, int portS, int spiC, int spiS, double q) {
            this.raw = raw; this.sha1 = sha1; this.aesCbc = aesCbc;
            this.portC = portC; this.portS = portS; this.spiC = spiC; this.spiS = spiS; this.q = q;
        }
    }

    /**
     * RFC 3329 Section 2.3.1 + 3GPP TS 33.203 Annex H:
     * Select the supported ipsec-3gpp proposal with the highest q preference.
     * Per TS 33.203 Table H.1, omitted prot defaults to esp, omitted mod defaults to trans,
     * and omitted ealg defaults to null.
     */
    public static ServerProposal selectSecurityServer(List<String> headers, boolean allowSha1, boolean allowAesCbc) throws IOException {
        ServerProposal best = null;
        int bestStrength = -1;
        for (String header : headers) {
            if (header == null) continue;
            for (String offer : header.split(",")) {
                String trimmed = offer.trim();
                if (!trimmed.toLowerCase(Locale.ROOT).startsWith("ipsec-3gpp;")) continue;
                String prot = SipMessage.parameter(trimmed, "prot");
                String mod = SipMessage.parameter(trimmed, "mod");
                if ((prot != null && !prot.equalsIgnoreCase("esp")) || (mod != null && !mod.equalsIgnoreCase("trans"))) continue;
                String alg = SipMessage.parameter(trimmed, "alg");
                boolean sha1;
                if ("hmac-sha-1-96".equalsIgnoreCase(alg)) {
                    if (!allowSha1) continue;
                    sha1 = true;
                } else if ("hmac-md5-96".equalsIgnoreCase(alg)) {
                    sha1 = false;
                } else continue;
                String ealg = SipMessage.parameter(trimmed, "ealg");
                boolean aesCbc;
                if (ealg == null || "null".equalsIgnoreCase(ealg)) {
                    aesCbc = false;
                } else if ("aes-cbc".equalsIgnoreCase(ealg)) {
                    if (!allowAesCbc) continue;
                    aesCbc = true;
                } else continue;
                int portC, portS, spiC, spiS;
                try {
                    portC = parseRange(trimmed, "port-c", 1, 65535);
                    portS = parseRange(trimmed, "port-s", 1, 65535);
                    spiC = parseSpi(trimmed, "spi-c");
                    spiS = parseSpi(trimmed, "spi-s");
                } catch (IOException ignored) {
                    continue;
                }
                double q = -1.0;
                String qStr = SipMessage.parameter(trimmed, "q");
                if (qStr != null) {
                    try {
                        q = Double.parseDouble(qStr);
                        if (Double.isNaN(q) || q < 0.0 || q > 1.0) continue;
                    } catch (NumberFormatException ignored) {
                        continue;
                    }
                }
                int strength = (aesCbc ? 2 : 0) + (sha1 ? 1 : 0);
                if (best == null || q > best.q || (q == best.q && strength > bestStrength)) {
                    best = new ServerProposal(trimmed, sha1, aesCbc, portC, portS, spiC, spiS, q);
                    bestStrength = strength;
                }
            }
        }
        if (best == null) throw new IOException("No supported IMS ipsec-3gpp Security-Server proposal");
        return best;
    }

    private static int parseRange(String offer, String name, int min, int max) throws IOException {
        try {
            int value = Integer.parseInt(SipMessage.parameter(offer, name));
            if (value < min || value > max) throw new NumberFormatException();
            return value;
        } catch (RuntimeException e) {
            throw new IOException("Invalid IMS IPsec " + name);
        }
    }

    private static int parseSpi(String offer, String name) throws IOException {
        try {
            long value = Long.parseLong(SipMessage.parameter(offer, name));
            if (value < 256 || value > 0xffffffffL) throw new NumberFormatException();
            return (int) value;
        } catch (RuntimeException e) {
            throw new IOException("Invalid IMS IPsec " + name);
        }
    }

    /** TS 33.203 pads the 128-bit IK with four zero bytes for HMAC-SHA1. */
    public static byte[] integrityKey(boolean sha1, byte[] ik) {
        if (ik.length != 16) throw new IllegalArgumentException("IMS IK must be 128 bits");
        return Arrays.copyOf(ik, sha1 ? 20 : 16);
    }
    public static SipMessage reply(SipMessage request) {
        boolean notify = request.startLine.startsWith("NOTIFY ");
        boolean reg = "reg".equalsIgnoreCase(request.first("Event") == null ? "" : request.first("Event").split(";",2)[0].trim());
        int status = request.startLine.startsWith("OPTIONS ") || (notify && reg) ? 200 : notify ? 489 : 501;
        return dialogReply(request,status);
    }
    public static SipMessage dialogReply(SipMessage request,int status) {
        List<SipMessage.Header> headers = new ArrayList<>();
        for (String name : new String[]{"Via","From","To","Call-ID","CSeq"})
            for (String value : request.values(name)) headers.add(new SipMessage.Header(name,
                    name.equals("To") && SipMessage.parameter(value,"tag") == null ? value + ";tag=voany" : value));
        String reason=status==200 ? "OK" : status==400 ? "Bad Request" : status==415 ? "Unsupported Media Type"
                : status==422 ? "Session Interval Too Small" : status==480 ? "Temporarily Unavailable"
                : status==481 ? "Call/Transaction Does Not Exist" : status==488 ? "Not Acceptable Here"
                : status==489 ? "Bad Event" : status==500 ? "Server Internal Error" : "Not Implemented";
        return new SipMessage("SIP/2.0 " + status + " " + reason, headers, new byte[0]);
    }
    private ImsSecurity() {}
}
