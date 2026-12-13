package org.voany.android.net;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 3GPP TS 33.203 IMS ESP transport mode (null or AES-128-CBC encryption, 96-bit HMAC integrity,
 * 64-packet replay window, and RFC 791 / RFC 8200 inbound ESP fragment reassembly).
 */
public final class UserspaceEsp implements AutoCloseable {
    private static final int MAX_REASSEMBLY_ENTRIES = 16;
    private static final long REASSEMBLY_TIMEOUT_NS = 15_000_000_000L;
    private static final int MAX_REASSEMBLED_PAYLOAD = 65500;

    private final byte[] local, peer, key, cipherKey;
    private final int clientPort, serverPort, peerClient, peerServer, spiC, spiS, peerSpiC, peerSpiS;
    private final String algorithm;
    private final boolean aesCbc;
    private final SecureRandom random;
    private final Map<Long, FragmentEntry> fragments = new LinkedHashMap<>();
    private long seqC, seqS, highC, highS, seenC, seenS;
    private boolean closed;

    private static final class FragmentEntry {
        final long expiresAt = System.nanoTime() + REASSEMBLY_TIMEOUT_NS;
        final TreeMap<Integer, byte[]> slices = new TreeMap<>();
        byte[] baseHeader;
        int totalLength = -1;
        int nextHeaderOffset;
        int protocol;
        boolean ipv6;

        byte[] tryAssemble() {
            if (totalLength <= 0 || baseHeader == null) return null;
            int covered = 0;
            for (Map.Entry<Integer, byte[]> e : slices.entrySet()) {
                int start = e.getKey();
                byte[] chunk = e.getValue();
                if (start > covered) return null;
                covered = Math.max(covered, start + chunk.length);
            }
            if (covered < totalLength) return null;
            int total = baseHeader.length + totalLength;
            if (total > 65535) return null;
            byte[] full = new byte[total];
            System.arraycopy(baseHeader, 0, full, 0, baseHeader.length);
            for (Map.Entry<Integer, byte[]> e : slices.entrySet()) {
                int start = e.getKey();
                byte[] chunk = e.getValue();
                int copyLen = Math.min(chunk.length, totalLength - start);
                if (copyLen > 0) System.arraycopy(chunk, 0, full, baseHeader.length + start, copyLen);
            }
            if (!ipv6) {
                // Clear MF flag & fragment offset; update IPv4 total length & checksum
                full[6] = 0;
                full[7] = 0;
                finish(full, protocol, new Header(baseHeader.length, 9));
            } else {
                finish(full, protocol, new Header(baseHeader.length, nextHeaderOffset));
            }
            return full;
        }
    }

    public UserspaceEsp(byte[] local, byte[] peer, int client, int server, int peerClient, int peerServer,
                        int spiC, int spiS, int peerSpiC, int peerSpiS, boolean sha1, byte[] ik) {
        this(local, peer, client, server, peerClient, peerServer, spiC, spiS, peerSpiC, peerSpiS, sha1, ik, false, null);
    }

    public UserspaceEsp(byte[] local, byte[] peer, int client, int server, int peerClient, int peerServer,
                        int spiC, int spiS, int peerSpiC, int peerSpiS, boolean sha1, byte[] ik,
                        boolean aesCbc, byte[] ck) {
        if ((local.length != 4 && local.length != 16) || local.length != peer.length)
            throw new IllegalArgumentException("IMS ESP address families must match");
        this.local = local.clone();
        this.peer = peer.clone();
        this.clientPort = client;
        this.serverPort = server;
        this.peerClient = peerClient;
        this.peerServer = peerServer;
        this.spiC = spiC;
        this.spiS = spiS;
        this.peerSpiC = peerSpiC;
        this.peerSpiS = peerSpiS;
        this.algorithm = sha1 ? "HmacSHA1" : "HmacMD5";
        if (ik == null || ik.length != 16) throw new IllegalArgumentException("IMS IK must be 16 bytes");
        this.key = Arrays.copyOf(ik, sha1 ? 20 : 16);
        this.aesCbc = aesCbc;
        if (aesCbc) {
            if (ck == null || ck.length != 16) throw new IllegalArgumentException("IMS CK must be 16 bytes for AES-128-CBC");
            this.cipherKey = ck.clone();
            this.random = new SecureRandom();
        } else {
            this.cipherKey = null;
            this.random = null;
        }
    }

    private static int u16(byte[] p, int offset) { return ((p[offset] & 255) << 8) | (p[offset + 1] & 255); }
    private static long u32(byte[] p, int offset) { return ((long) u16(p, offset) << 16) | u16(p, offset + 2); }
    private static void put16(byte[] p, int o, int n) { p[o] = (byte) (n >> 8); p[o + 1] = (byte) n; }
    private static void put32(byte[] p, int o, long n) { put16(p, o, (int) (n >> 16)); put16(p, o + 2, (int) n); }

    private static final class Header {
        final int length, next;
        Header(int length, int next) { this.length = length; this.next = next; }
    }

    private static Header header(byte[] p) throws IOException {
        if (p.length < 20) throw new IOException("Truncated IP packet");
        int version = (p[0] & 255) >> 4;
        if (version == 4) {
            int h = (p[0] & 15) * 4;
            if (h < 20 || h > p.length || (u16(p, 6) & 0x3fff) != 0 || u16(p, 2) != p.length)
                throw new IOException("Invalid or fragmented IPv4 packet");
            return new Header(h, 9);
        }
        if (version == 6 && p.length >= 40 && u16(p, 4) + 40 == p.length) {
            int offset = 40, next = 6;
            while (p[next] == 0 || p[next] == 43 || p[next] == 60) {
                if (offset + 2 > p.length) throw new IOException("Truncated IPv6 extension header");
                int size = ((p[offset + 1] & 255) + 1) * 8;
                if (offset + size > p.length) throw new IOException("Truncated IPv6 extension header");
                next = offset;
                offset += size;
            }
            if (p[next] == 44) throw new IOException("Fragmented IPv6 ESP requires reassembly");
            return new Header(offset, next);
        }
        throw new IOException("Invalid IP packet");
    }

    private byte[] reassembleInboundFragment(byte[] p) throws IOException {
        if (p.length < 20) throw new IOException("Truncated IP packet");
        long now = System.nanoTime();
        fragments.entrySet().removeIf(e -> now >= e.getValue().expiresAt);
        int version = (p[0] & 255) >> 4;

        if (version == 4) {
            int h = (p[0] & 15) * 4;
            if (h < 20 || h > p.length || u16(p, 2) != p.length) throw new IOException("Invalid IPv4 fragment");
            int frag = u16(p, 6);
            boolean more = (frag & 0x2000) != 0;
            int fragOffset = (frag & 0x1fff) * 8;
            int proto = p[9] & 255;
            if (!more && fragOffset == 0) return p; // not fragmented
            if (proto != 50) {
                // Non-ESP fragmented packet (e.g. RTP/UDP): block unprotected IMS on first fragment, pass others to lwIP
                if (fragOffset == 0 && (proto == 6 || proto == 17) && address(p, local, false) && p.length >= h + 4
                        && (u16(p, h + 2) == clientPort || u16(p, h + 2) == serverPort)) {
                    throw new IOException("Unprotected IMS packet rejected");
                }
                return p;
            }
            if (!address(p, peer, true) || !address(p, local, false)) return null;
            int payloadLen = p.length - h;
            if (payloadLen <= 0 || fragOffset + payloadLen > MAX_REASSEMBLED_PAYLOAD)
                throw new IOException("Invalid IPv4 ESP fragment bounds");
            long key = ((long) u16(p, 4)) | (1L << 32);
            return accumulateFragment(key, false, h, 9, proto, fragOffset, more,
                    fragOffset == 0 ? Arrays.copyOf(p, h) : null, Arrays.copyOfRange(p, h, p.length));
        }

        if (version == 6 && p.length >= 40 && u16(p, 4) + 40 == p.length) {
            int offset = 40, next = 6;
            while (p[next] == 0 || p[next] == 43 || p[next] == 60) {
                if (offset + 2 > p.length) throw new IOException("Truncated IPv6 extension header");
                int size = ((p[offset + 1] & 255) + 1) * 8;
                if (offset + size > p.length) throw new IOException("Truncated IPv6 extension header");
                next = offset;
                offset += size;
            }
            if (p[next] != 44) return p; // not fragmented
            if (offset + 8 > p.length) throw new IOException("Truncated IPv6 fragment header");
            int innerProto = p[offset] & 255;
            int fragField = u16(p, offset + 2);
            int fragOffset = fragField & 0xfff8;
            boolean more = (fragField & 1) != 0;
            long fragId = u32(p, offset + 4);
            if (innerProto != 50) {
                if (fragOffset == 0 && (innerProto == 6 || innerProto == 17) && address(p, local, false)
                        && p.length >= offset + 12
                        && (u16(p, offset + 10) == clientPort || u16(p, offset + 10) == serverPort)) {
                    throw new IOException("Unprotected IMS packet rejected");
                }
                return p;
            }
            if (!address(p, peer, true) || !address(p, local, false)) return null;
            int payloadLen = p.length - (offset + 8);
            if (payloadLen <= 0 || fragOffset + payloadLen > MAX_REASSEMBLED_PAYLOAD)
                throw new IOException("Invalid IPv6 ESP fragment bounds");
            long key = fragId | (2L << 32);
            return accumulateFragment(key, true, offset, next, innerProto, fragOffset, more,
                    fragOffset == 0 ? Arrays.copyOf(p, offset) : null, Arrays.copyOfRange(p, offset + 8, p.length));
        }

        return p;
    }

    private byte[] accumulateFragment(long key, boolean ipv6, int headerLen, int nextOffset, int proto,
                                      int fragOffset, boolean more, byte[] firstHeader, byte[] payload) {
        FragmentEntry entry = fragments.get(key);
        if (entry == null) {
            if (fragments.size() >= MAX_REASSEMBLY_ENTRIES) {
                Iterator<Long> it = fragments.keySet().iterator();
                if (it.hasNext()) { it.next(); it.remove(); }
            }
            entry = new FragmentEntry();
            entry.ipv6 = ipv6;
            entry.nextHeaderOffset = nextOffset;
            entry.protocol = proto;
            fragments.put(key, entry);
        }
        if (firstHeader != null) entry.baseHeader = firstHeader;
        entry.slices.put(fragOffset, payload);
        if (!more) entry.totalLength = fragOffset + payload.length;
        byte[] assembled = entry.tryAssemble();
        if (assembled != null) fragments.remove(key);
        return assembled;
    }

    private static boolean address(byte[] p, byte[] expected, boolean source) {
        if (((p[0] & 255) >> 4) == 4 ? expected.length != 4 : expected.length != 16) return false;
        int offset = expected.length == 4 ? (source ? 12 : 16) : (source ? 8 : 24);
        if (offset + expected.length > p.length) return false;
        for (int i = 0; i < expected.length; i++) if (p[offset + i] != expected[i]) return false;
        return true;
    }

    private static void finish(byte[] p, int protocol, Header header) {
        p[header.next] = (byte) protocol;
        if ((p[0] & 255) >> 4 == 4) {
            p[9] = (byte) protocol;
            put16(p, 2, p.length);
            p[10] = p[11] = 0;
            int sum = 0;
            for (int i = 0; i < (p[0] & 15) * 4; i += 2) sum += u16(p, i);
            while (sum >> 16 != 0) sum = (sum & 65535) + (sum >> 16);
            put16(p, 10, ~sum);
        } else {
            put16(p, 4, p.length - 40);
        }
    }

    private byte[] mac(byte[] p, int offset, int length) throws Exception {
        Mac m = Mac.getInstance(algorithm);
        m.init(new SecretKeySpec(key, algorithm));
        m.update(p, offset, length);
        return Arrays.copyOf(m.doFinal(), 12);
    }

    public synchronized byte[] encode(byte[] p) throws Exception {
        if (closed) throw new IOException("ESP closed");
        Header header = header(p);
        int h = header.length, protocol = p[header.next] & 255;
        if ((protocol != 6 && protocol != 17) || !address(p, local, true) || !address(p, peer, false)) return p;
        if (p.length < h + 4) throw new IOException("Truncated transport packet");
        int src = u16(p, h), dst = u16(p, h + 2), spi;
        long seq;
        if (src == clientPort && dst == peerServer) { spi = peerSpiS; seq = ++seqC; }
        else if (src == serverPort && dst == peerClient) { spi = peerSpiC; seq = ++seqS; }
        else return p;
        if (seq > 0xffffffffL) throw new IOException("ESP sequence exhausted; rekey required");
        int data = p.length - h;
        int align = aesCbc ? 16 : 4;
        int padding = (align - (data + 2) % align) % align;
        int payloadLen = data + padding + 2;
        byte[] plain = new byte[payloadLen];
        System.arraycopy(p, h, plain, 0, data);
        for (int i = 0; i < padding; i++) plain[data + i] = (byte) (i + 1);
        plain[payloadLen - 2] = (byte) padding;
        plain[payloadLen - 1] = (byte) protocol;

        byte[] out;
        int esp;
        if (aesCbc) {
            byte[] iv = new byte[16];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(cipherKey, "AES"), new IvParameterSpec(iv));
            byte[] encrypted = cipher.doFinal(plain);
            Arrays.fill(plain, (byte) 0);
            esp = 8 + 16 + encrypted.length;
            out = Arrays.copyOf(p, h + esp + 12);
            put32(out, h, Integer.toUnsignedLong(spi));
            put32(out, h + 4, seq);
            System.arraycopy(iv, 0, out, h + 8, 16);
            System.arraycopy(encrypted, 0, out, h + 24, encrypted.length);
        } else {
            esp = 8 + payloadLen;
            out = Arrays.copyOf(p, h + esp + 12);
            put32(out, h, Integer.toUnsignedLong(spi));
            put32(out, h + 4, seq);
            System.arraycopy(plain, 0, out, h + 8, payloadLen);
        }
        byte[] tag = mac(out, h, esp);
        System.arraycopy(tag, 0, out, h + esp, 12);
        finish(out, 50, header);
        return out;
    }

    private static boolean isFragment(byte[] p) {
        int version = (p[0] & 255) >> 4;
        if (version == 4 && p.length >= 20) return (u16(p, 6) & 0x3fff) != 0;
        if (version == 6 && p.length >= 40) {
            int offset = 40, next = 6;
            while (p[next] == 0 || p[next] == 43 || p[next] == 60) {
                if (offset + 2 > p.length) return false;
                int size = ((p[offset + 1] & 255) + 1) * 8;
                if (offset + size > p.length) return false;
                next = offset;
                offset += size;
            }
            return p[next] == 44;
        }
        return false;
    }

    public synchronized byte[] decode(byte[] input) throws Exception {
        if (closed) throw new IOException("ESP closed");
        byte[] p = reassembleInboundFragment(input);
        if (p == null) return null; // Waiting for remaining IPv4/IPv6 ESP fragments
        if (isFragment(p)) return p; // Non-ESP fragment already checked; pass to lwIP reassembler
        Header header = header(p);
        int h = header.length, proto = p[header.next] & 255;
        if (proto != 50) {
            if ((proto == 6 || proto == 17) && address(p, local, false) && p.length >= h + 4
                    && (u16(p, h + 2) == clientPort || u16(p, h + 2) == serverPort))
                throw new IOException("Unprotected IMS packet rejected");
            return p;
        }
        int minLen = aesCbc ? 52 : 22;
        if (!address(p, peer, true) || !address(p, local, false) || p.length < h + minLen)
            throw new IOException("Unknown inbound ESP peer");
        int spi = (int) u32(p, h);
        boolean client = spi == spiC;
        if (!client && spi != spiS) throw new IOException("Unknown inbound ESP SPI");
        int esp = p.length - h - 12;
        if (aesCbc && (esp - 24) % 16 != 0) throw new IOException("Invalid AES-CBC ESP block length");
        byte[] expected = mac(p, h, esp), tag = Arrays.copyOfRange(p, p.length - 12, p.length);
        if (!MessageDigest.isEqual(expected, tag)) throw new IOException("ESP integrity failed");
        long seq = u32(p, h + 4), high = client ? highC : highS, seen = client ? seenC : seenS;
        if (seq == 0 || (seq <= high && (high - seq >= 64 || (seen & (1L << (high - seq))) != 0)))
            throw new IOException("ESP replay rejected");

        byte[] plain;
        if (aesCbc) {
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(cipherKey, "AES"), new IvParameterSpec(p, h + 8, 16));
            plain = cipher.doFinal(p, h + 24, esp - 24);
        } else {
            plain = Arrays.copyOfRange(p, h + 8, h + esp);
        }
        int padding = plain[plain.length - 2] & 255;
        int protocol = plain[plain.length - 1] & 255;
        int size = plain.length - 2 - padding;
        if (size < 4 || (protocol != 6 && protocol != 17)) throw new IOException("Invalid ESP trailer");
        for (int i = 0; i < padding; i++) if ((plain[size + i] & 255) != i + 1) throw new IOException("Invalid ESP padding");
        if (u16(plain, 0) != (client ? peerServer : peerClient) || u16(plain, 2) != (client ? clientPort : serverPort))
            throw new IOException("ESP port selector mismatch");
        if (seq > high) {
            seen = seq - high >= 64 ? 1 : (seen << (seq - high)) | 1;
            high = seq;
        } else {
            seen |= 1L << (high - seq);
        }
        if (client) { highC = high; seenC = seen; } else { highS = high; seenS = seen; }
        byte[] out = Arrays.copyOf(p, h + size);
        System.arraycopy(plain, 0, out, h, size);
        Arrays.fill(plain, (byte) 0);
        finish(out, protocol, header);
        return out;
    }

    public synchronized void close() {
        closed = true;
        fragments.clear();
        Arrays.fill(key, (byte) 0);
        if (cipherKey != null) Arrays.fill(cipherKey, (byte) 0);
    }
}
