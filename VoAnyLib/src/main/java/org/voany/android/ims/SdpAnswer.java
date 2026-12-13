package org.voany.android.ims;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * RFC 3264 / 3GPP TS 26.114 / GSMA IR.92 SDP offer/answer helper.
 * Preserves offered payload numbers, RTP/AVP or RTP/AVPF profile, telephone-event DTMF,
 * RFC 3264 media direction (hold/resume), and RFC 3312 segmented QoS preconditions.
 */
public final class SdpAnswer {
    public static void validate(byte[] offer) throws IOException {
        QosPreconditions.parse(offer);
        int media = 0;
        for (String line : new String(offer, StandardCharsets.US_ASCII).split("\\r?\\n")) {
            if (line.startsWith("m=")) {
                media++;
                if (!line.startsWith("m=audio ")) throw new IOException("Only one audio stream is supported");
                String[] fields = line.trim().split("\\s+");
                if (fields.length < 4 || (!"RTP/AVP".equals(fields[2]) && !"RTP/AVPF".equals(fields[2]))) {
                    throw new IOException("Unsupported media profile");
                }
            }
        }
        if (media != 1) throw new IOException("Only one audio stream is supported");
    }

    public static String offerDirection(byte[] sdp) {
        String sessionDir = "sendrecv";
        String audioDir = null;
        boolean seenMedia = false, inAudio = false;
        for (String raw : new String(sdp, StandardCharsets.US_ASCII).split("\\r?\\n")) {
            String line = raw.trim();
            if (line.startsWith("m=")) {
                seenMedia = true;
                inAudio = line.startsWith("m=audio ");
            } else if ("a=sendonly".equals(line) || "a=recvonly".equals(line)
                    || "a=inactive".equals(line) || "a=sendrecv".equals(line)) {
                String dir = line.substring(2);
                if (!seenMedia) sessionDir = dir;
                else if (inAudio) audioDir = dir;
            }
        }
        return audioDir != null ? audioDir : sessionDir;
    }

    public static String answerDirection(String offerDir, boolean localHold) {
        if ("inactive".equals(offerDir)) return "inactive";
        if ("sendonly".equals(offerDir)) return localHold ? "inactive" : "recvonly";
        if ("recvonly".equals(offerDir)) return localHold ? "inactive" : "sendonly";
        return localHold ? "sendonly" : "sendrecv";
    }

    /** Replace direction attribute and bump RFC 3264 o= session version for mid-call re-INVITE / UPDATE. */
    public static String withDirection(String sdp, String direction) {
        StringBuilder out = new StringBuilder();
        boolean replacedDir = false;
        for (String raw : sdp.split("\\r?\\n")) {
            if (raw.isEmpty()) continue;
            String line = raw;
            if (line.startsWith("o=")) {
                String[] parts = line.substring(2).trim().split("\\s+");
                if (parts.length >= 6) {
                    try {
                        long v = Long.parseLong(parts[2]) + 1L;
                        parts[2] = String.valueOf(v);
                        line = "o=" + String.join(" ", parts);
                    } catch (NumberFormatException ignored) {}
                }
            } else if ("a=sendrecv".equals(line) || "a=sendonly".equals(line)
                    || "a=recvonly".equals(line) || "a=inactive".equals(line)) {
                line = "a=" + direction;
                replacedDir = true;
            }
            out.append(line).append("\r\n");
        }
        if (!replacedDir) out.append("a=").append(direction).append("\r\n");
        return out.toString();
    }

    public static String create(String local, byte[] offer, int payload) throws IOException {
        return create(local, offer, payload, -1, false);
    }

    public static String create(String local, byte[] offer, int payload, int dtmfPayload, boolean localHold) throws IOException {
        String[] lines = new String(offer, StandardCharsets.US_ASCII).split("\r?\n");
        String mapping = null, fmtp = null, dtmfMapping = null, dtmfFmtp = null;
        String profile = "RTP/AVP";
        int media = 0;
        boolean offered = false, dtmfOffered = false;
        for (String line : lines) {
            if (line.startsWith("m=")) {
                media++;
                if (!line.startsWith("m=audio ")) throw new IOException("Only one audio stream is supported");
                String[] fields = line.trim().split("\\s+");
                if (fields.length < 4 || (!"RTP/AVP".equals(fields[2]) && !"RTP/AVPF".equals(fields[2]))) {
                    throw new IOException("Unsupported media profile");
                }
                profile = fields[2];
                for (int i = 3; i < fields.length; i++) {
                    if (fields[i].equals(String.valueOf(payload))) offered = true;
                    if (dtmfPayload >= 0 && fields[i].equals(String.valueOf(dtmfPayload))) dtmfOffered = true;
                }
            }
            if (line.startsWith("a=rtpmap:" + payload + " ")) mapping = line;
            if (line.startsWith("a=fmtp:" + payload + " ")) fmtp = line;
            if (dtmfPayload >= 0 && line.startsWith("a=rtpmap:" + dtmfPayload + " ")) dtmfMapping = line;
            if (dtmfPayload >= 0 && line.startsWith("a=fmtp:" + dtmfPayload + " ")) dtmfFmtp = line;
        }
        if (media != 1 || !offered || payload < 0 || payload > 127) throw new IOException("Invalid audio offer");
        String dir = answerDirection(offerDirection(offer), localHold);
        StringBuilder result = new StringBuilder();
        for (String line : local.split("\r?\n")) {
            if (line.isEmpty() || line.startsWith("a=")) continue;
            if (line.startsWith("m=audio ")) {
                String[] f = line.split(" ");
                line = "m=audio " + f[1] + " " + profile + " " + payload
                        + (dtmfOffered ? " " + dtmfPayload : "");
            }
            result.append(line).append("\r\n");
        }
        if (mapping != null) result.append(mapping).append("\r\n");
        if (fmtp != null) result.append(fmtp).append("\r\n");
        if (dtmfOffered) {
            if (dtmfMapping != null) result.append(dtmfMapping).append("\r\n");
            if (dtmfFmtp != null) result.append(dtmfFmtp).append("\r\n");
        }
        result.append("a=ptime:20\r\n");
        result.append("a=maxptime:240\r\n");
        result.append("a=").append(dir).append("\r\n");
        return result.append(QosPreconditions.parse(offer).answerAttributes(true)).toString();
    }

    private SdpAnswer() {}
}
