package org.voany.android.net;

import java.io.IOException;
import java.net.*;
import java.util.*;
import android.os.ParcelFileDescriptor;
import android.net.Network;

/** Socket descriptors belong exclusively to lwIP, never Android's kernel. */
public final class Lwip {
    static { System.loadLibrary("androidbridge"); }
    public static volatile boolean selected;
    public static volatile Network underlying;
    public static volatile UserspaceEsp security;
    private static final Set<String> seenUdpFlows = Collections.synchronizedSet(new LinkedHashSet<>());
    private static volatile long inboundUdpTotal;

    public static native void init();
    public static native int socket(boolean ipv6, boolean tcp) throws IOException;
    public static native void bind(int fd, byte[] address, int port) throws IOException;
    public static native void listen(int fd) throws IOException;
    public static native int accept(int fd) throws IOException;
    public static native boolean peerMatches(int fd, byte[] address, int port);
    public static native int port(int fd) throws IOException;
    public static native void connect(int fd, byte[] address, int port) throws IOException;
    public static native void timeout(int fd, int ms) throws IOException;
    public static native void send(int fd, byte[] bytes, byte[] address, int port) throws IOException;
    public static native byte[] recv(int fd, int max) throws IOException;
    /** Receives a UDP datagram and writes sender metadata into peerOut: [len(4|16), ipBytes..., portHi, portLo]. */
    public static native byte[] recvFrom(int fd, int max, byte[] peerOut) throws IOException;
    public static native void close(int fd);

    public static void resetFlowStats() {
        seenUdpFlows.clear();
        inboundUdpTotal = 0;
    }

    public static long inboundUdpCount() {
        return inboundUdpTotal;
    }

    private static void observeInboundUdp(byte[] p) {
        if (p == null || p.length < 28) return;
        int version = (p[0] & 255) >> 4;
        int h, proto, srcOff;
        int addrLen;
        if (version == 4) {
            h = (p[0] & 15) * 4;
            proto = p[9] & 255;
            srcOff = 12;
            addrLen = 4;
        } else if (version == 6 && p.length >= 48) {
            h = 40;
            proto = p[6] & 255;
            srcOff = 8;
            addrLen = 16;
        } else return;
        if (proto != 17 || p.length < h + 8) return;
        inboundUdpTotal++;
        if (seenUdpFlows.size() >= 12) return;
        int srcPort = ((p[h] & 255) << 8) | (p[h + 1] & 255);
        int dstPort = ((p[h + 2] & 255) << 8) | (p[h + 3] & 255);
        try {
            String src = InetAddress.getByAddress(Arrays.copyOfRange(p, srcOff, srcOff + addrLen)).getHostAddress();
            String flow = src + ":" + srcPort + "->" + dstPort;
            if (seenUdpFlows.add(flow)) {
                android.util.Log.i("VoAnyIms", "lwIP inbound UDP flow: " + flow + " (" + p.length + "B)");
            }
        } catch (Exception ignored) {}
    }

    public static byte[] transform(byte[] packet, boolean inbound) {
        try {
            UserspaceEsp current = security;
            byte[] result = current == null ? packet : (inbound ? current.decode(packet) : current.encode(packet));
            if (inbound && result != null && result == packet) {
                observeInboundUdp(result);
            }
            return result;
        } catch (Exception e) {
            android.util.Log.i("VoAnyIms", "Userspace ESP dropped packet: " + e.getMessage());
            return null;
        }
    }

    public static boolean bindOuter(int fd) {
        Network network = underlying;
        if (network == null) return false;
        try (ParcelFileDescriptor descriptor = ParcelFileDescriptor.fromFd(fd)) {
            network.bindSocket(descriptor.getFileDescriptor());
            return true;
        } catch (IOException e) {
            android.util.Log.i("VoAnyIms", "Outer socket bind failed: " + e.getClass().getSimpleName());
            return false;
        }
    }

    public static void verify() {
        int a = -1, b = -1;
        try {
            init();
            byte[] ip = InetAddress.getByName("127.0.0.1").getAddress();
            a = socket(false, false); b = socket(false, false);
            bind(a, ip, 0); bind(b, ip, 0); timeout(b, 2000);
            byte[] data = new byte[]{1, 2, 3, 4};
            send(a, data, ip, port(b));
            if (!Arrays.equals(data, recv(b, 64))) throw new IOException("Loopback mismatch");
            android.util.Log.i("VoAnyIms", "lwIP native UDP loopback passed");
        } catch (Exception e) { android.util.Log.e("VoAnyIms", "lwIP self-test failed", e); }
        finally { if (a >= 0) close(a); if (b >= 0) close(b); }
        int listener = -1, client = -1, accepted = -1;
        try {
            byte[] ip = InetAddress.getByName("127.0.0.1").getAddress();
            listener = socket(false, true); bind(listener, ip, 0); listen(listener);
            client = socket(false, true); connect(client, ip, port(listener));
            accepted = accept(listener); timeout(accepted, 2000);
            byte[] data = new byte[]{5, 6, 7, 8}; send(client, data, null, 0);
            if (!Arrays.equals(data, recv(accepted, 64))) throw new IOException("TCP loopback mismatch");
            android.util.Log.i("VoAnyIms", "lwIP TCP loopback passed");
        } catch (Exception e) { android.util.Log.e("VoAnyIms", "lwIP TCP self-test failed", e); }
        finally { if (accepted >= 0) close(accepted); if (client >= 0) close(client); if (listener >= 0) close(listener); }
    }

    private Lwip() {}
}
