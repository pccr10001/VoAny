package org.voany.android.net;

import java.io.IOException;
import java.net.*;
import java.util.Arrays;

/** Unconnected lwIP UDP DatagramSocket adapter using sendto/recvfrom (never drops peer port changes). */
public final class LwipDatagram extends DatagramSocket {
    private int fd = -1;
    private final InetAddress local;
    private int port;

    public LwipDatagram(InetAddress local) throws IOException {
        this(local, 0);
    }

    public LwipDatagram(InetAddress local, int requestedPort) throws IOException {
        super((SocketAddress) null);
        this.local = local;
        try {
            fd = Lwip.socket(local.getAddress().length == 16, false);
            Lwip.bind(fd, local.getAddress(), requestedPort);
            port = Lwip.port(fd);
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    @Override public InetAddress getLocalAddress() { return local; }
    @Override public int getLocalPort() { return port; }
    @Override public void setSoTimeout(int timeout) throws SocketException {
        try { Lwip.timeout(fd, timeout); } catch (IOException e) { throw new SocketException(e.getMessage()); }
    }

    @Override public void send(DatagramPacket packet) throws IOException {
        byte[] payload = Arrays.copyOfRange(packet.getData(), packet.getOffset(), packet.getOffset() + packet.getLength());
        Lwip.send(fd, payload, packet.getAddress().getAddress(), packet.getPort());
    }

    @Override public void receive(DatagramPacket packet) throws IOException {
        byte[] peer = new byte[19]; // [addrLen, addr(4 or 16), portHi, portLo]
        byte[] bytes = Lwip.recvFrom(fd, packet.getLength(), peer);
        System.arraycopy(bytes, 0, packet.getData(), packet.getOffset(), bytes.length);
        packet.setLength(bytes.length);
        int addrLen = peer[0] & 255;
        if (addrLen == 4 || addrLen == 16) {
            packet.setAddress(InetAddress.getByAddress(Arrays.copyOfRange(peer, 1, 1 + addrLen)));
            int peerPort = ((peer[1 + addrLen] & 255) << 8) | (peer[2 + addrLen] & 255);
            packet.setPort(peerPort);
        }
    }

    @Override public void close() {
        int current = fd;
        fd = -1;
        if (current >= 0) Lwip.close(current);
        super.close();
    }
}
