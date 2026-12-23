package org.voany.android.net;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Small SOCKS5 client (RFC 1928 and RFC 1929 username/password authentication).
 *
 * Supports TCP CONNECT (IPv4/IPv6/domain targets) and UDP ASSOCIATE. The tunnel only needs
 * UDP ASSOCIATE, because IKE and ESP are UDP based. This class intentionally has no Android
 * dependencies; callers pass a {@link Binder} to associate every socket with the selected
 * underlying network.
 */
public final class Socks5Client {
    /** Associates created sockets with an Android network (or does nothing in unit tests). */
    public interface Binder {
        void bind(Socket socket) throws IOException;
        void bind(DatagramSocket socket) throws IOException;
    }

    public interface ClosedListener {
        void onClosed();
    }

    public static final Binder DIRECT = new Binder() {
        @Override public void bind(Socket socket) {}
        @Override public void bind(DatagramSocket socket) {}
    };

    private static final int VERSION = 0x05;
    private static final int AUTH_NONE = 0x00;
    private static final int AUTH_USER_PASS = 0x02;
    private static final int AUTH_REJECTED = 0xff;
    private static final int CMD_CONNECT = 0x01;
    private static final int CMD_UDP_ASSOCIATE = 0x03;
    private static final int ATYP_IPV4 = 0x01;
    private static final int ATYP_DOMAIN = 0x03;
    private static final int ATYP_IPV6 = 0x04;
    private static final int MAX_UDP_PACKET = 65535;

    private final InetAddress proxyAddress;
    private final int proxyPort;
    private final String username;
    private final String password;
    private final Binder binder;

    public Socks5Client(InetAddress proxyAddress, int proxyPort, String username, String password,
                        Binder binder) {
        if (proxyAddress == null) throw new IllegalArgumentException("SOCKS5 proxy address is required");
        if (proxyPort < 1 || proxyPort > 65535) throw new IllegalArgumentException("Invalid SOCKS5 proxy port");
        this.proxyAddress = proxyAddress;
        this.proxyPort = proxyPort;
        this.username = username == null ? "" : username;
        this.password = password == null ? "" : password;
        this.binder = binder == null ? DIRECT : binder;
        if (this.username.isEmpty() && !this.password.isEmpty()) {
            throw new IllegalArgumentException("SOCKS5 username is required when a password is set");
        }
        if (utf8(this.username).length > 255 || utf8(this.password).length > 255) {
            throw new IllegalArgumentException("SOCKS5 credentials must be at most 255 bytes");
        }
    }

    /**
     * Connects to {@code targetHost:targetPort} through the proxy.
     * Domain targets are passed to the proxy unresolved, so DNS happens at the proxy.
     */
    public Socket connectTcp(String targetHost, int targetPort, int timeoutMs) throws IOException {
        if (targetHost == null || targetHost.isEmpty()) throw new IllegalArgumentException("Target host is required");
        if (targetPort < 1 || targetPort > 65535) throw new IllegalArgumentException("Invalid target port");
        Socket control = openControl(timeoutMs, true);
        try {
            writeRequest(control.getOutputStream(), CMD_CONNECT, targetHost, targetPort);
            readReply(control.getInputStream());
            return control;
        } catch (IOException e) {
            closeQuietly(control);
            throw e;
        }
    }

    /**
     * Opens a SOCKS5 UDP association. The caller keeps the returned object for the lifetime of
     * the tunnel and must close it to terminate the association.
     */
    public UdpAssociation udpAssociate(int timeoutMs) throws IOException {
        Socket control = openControl(timeoutMs, false);
        try {
            writeRequest(control.getOutputStream(), CMD_UDP_ASSOCIATE, null, 0);
            InetSocketAddress reply = readReply(control.getInputStream());
            InetAddress relayAddress = reply.getAddress();
            if (relayAddress == null || relayAddress.isAnyLocalAddress()) {
                relayAddress = proxyAddress;
            }
            if (reply.getPort() < 1) throw new IOException("SOCKS5 proxy returned an invalid UDP relay port");
            DatagramSocket udp = new DatagramSocket(null);
            try {
                udp.setReuseAddress(true);
                udp.bind(new InetSocketAddress(wildcard(relayAddress), 0));
                binder.bind(udp);
                InetSocketAddress relay = new InetSocketAddress(relayAddress, reply.getPort());
                udp.connect(relay);
                control.setSoTimeout(30000);
                return new UdpAssociation(control, udp, relay);
            } catch (IOException e) {
                closeQuietly(udp);
                throw e;
            }
        } catch (IOException e) {
            closeQuietly(control);
            throw e;
        }
    }

    private Socket openControl(int timeoutMs, boolean resetTimeout) throws IOException {
        int timeout = timeoutMs > 0 ? timeoutMs : 10000;
        Socket socket = new Socket();
        try {
            binder.bind(socket);
            socket.connect(new InetSocketAddress(proxyAddress, proxyPort), timeout);
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.setSoTimeout(timeout);
            handshake(socket);
            if (resetTimeout) socket.setSoTimeout(0);
            return socket;
        } catch (IOException e) {
            closeQuietly(socket);
            throw e;
        }
    }

    private void handshake(Socket socket) throws IOException {
        OutputStream out = socket.getOutputStream();
        InputStream in = socket.getInputStream();
        boolean withAuth = !username.isEmpty();
        if (withAuth) {
            out.write(new byte[]{VERSION, 2, AUTH_NONE, AUTH_USER_PASS});
        } else {
            out.write(new byte[]{VERSION, 1, AUTH_NONE});
        }
        out.flush();
        byte[] methods = readFully(in, 2);
        if ((methods[0] & 0xff) != VERSION) throw new IOException("SOCKS5 proxy is not protocol version 5");
        int selected = methods[1] & 0xff;
        if (selected == AUTH_REJECTED) throw new IOException("SOCKS5 proxy rejected all authentication methods");
        if (selected == AUTH_USER_PASS) {
            if (!withAuth) throw new IOException("SOCKS5 proxy requires username/password authentication");
            byte[] user = utf8(username);
            byte[] pass = utf8(password);
            out.write(0x01);
            out.write(user.length);
            out.write(user);
            out.write(pass.length);
            out.write(pass);
            out.flush();
            byte[] auth = readFully(in, 2);
            if (auth[0] != 0x01 || auth[1] != 0x00) {
                throw new IOException("SOCKS5 username/password authentication failed");
            }
        } else if (selected != AUTH_NONE) {
            throw new IOException("SOCKS5 proxy selected an unsupported authentication method: " + selected);
        }
    }

    private static void writeRequest(OutputStream out, int command, String host, int port) throws IOException {
        out.write(VERSION);
        out.write(command);
        out.write(0x00);
        if (command == CMD_UDP_ASSOCIATE || host == null) {
            out.write(ATYP_IPV4);
            out.write(new byte[4]);
            out.write(0x00);
            out.write(0x00);
        } else {
            writeHostAndPort(out, host, port);
        }
        out.flush();
    }

    private static void writeHostAndPort(OutputStream out, String host, int port) throws IOException {
        String value = host;
        if (value.startsWith("[") && value.endsWith("]")) value = value.substring(1, value.length() - 1);
        byte[] ipv4 = ipv4(value);
        if (ipv4 != null) {
            out.write(ATYP_IPV4);
            out.write(ipv4);
        } else if (value.indexOf(':') >= 0) {
            byte[] ipv6 = ipv6(value);
            if (ipv6 == null) throw new IOException("Invalid IPv6 target address: " + host);
            out.write(ATYP_IPV6);
            out.write(ipv6);
        } else {
            byte[] domain = utf8(value);
            if (domain.length == 0 || domain.length > 255) throw new IOException("Invalid SOCKS5 domain name");
            out.write(ATYP_DOMAIN);
            out.write(domain.length);
            out.write(domain);
        }
        out.write((port >> 8) & 0xff);
        out.write(port & 0xff);
    }

    private static InetSocketAddress readReply(InputStream in) throws IOException {
        byte[] head = readFully(in, 4);
        if ((head[0] & 0xff) != VERSION) throw new IOException("SOCKS5 proxy replied with an invalid version");
        int status = head[1] & 0xff;
        if (status != 0) throw new IOException("SOCKS5 request failed: " + replyMessage(status));
        InetAddress address = readAddress(in, head[3] & 0xff);
        byte[] portBytes = readFully(in, 2);
        int port = ((portBytes[0] & 0xff) << 8) | (portBytes[1] & 0xff);
        return new InetSocketAddress(address, port);
    }

    private static InetAddress readAddress(InputStream in, int atyp) throws IOException {
        switch (atyp) {
            case ATYP_IPV4:
                return InetAddress.getByAddress(readFully(in, 4));
            case ATYP_IPV6:
                return InetAddress.getByAddress(readFully(in, 16));
            case ATYP_DOMAIN: {
                int length = in.read();
                if (length < 1 || length > 255) throw new IOException("Invalid SOCKS5 reply domain");
                String host = new String(readFully(in, length), StandardCharsets.UTF_8);
                try {
                    return InetAddress.getByName(host);
                } catch (IOException e) {
                    throw new IOException("Could not resolve SOCKS5 reply address " + host, e);
                }
            }
            default:
                throw new IOException("Unsupported SOCKS5 address type: " + atyp);
        }
    }

    private static String replyMessage(int code) {
        switch (code) {
            case 1: return "general SOCKS server failure";
            case 2: return "connection not allowed by ruleset";
            case 3: return "network unreachable";
            case 4: return "host unreachable";
            case 5: return "connection refused";
            case 6: return "TTL expired";
            case 7: return "command not supported";
            case 8: return "address type not supported";
            default: return "error code " + code;
        }
    }

    private static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(data, offset, length - offset);
            if (read < 0) throw new IOException("SOCKS5 proxy closed the connection unexpectedly");
            offset += read;
        }
        return data;
    }

    private static byte[] utf8(String value) {
        return value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] ipv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return null;
        byte[] address = new byte[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) return null;
            int value;
            try {
                value = Integer.parseInt(part);
            } catch (NumberFormatException e) {
                return null;
            }
            if (value < 0 || value > 255) return null;
            address[i] = (byte) value;
        }
        return address;
    }

    private static byte[] ipv6(String host) {
        try {
            InetAddress address = InetAddress.getByName(host);
            return address instanceof Inet6Address ? address.getAddress() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static InetAddress wildcard(InetAddress reference) throws IOException {
        return InetAddress.getByAddress(reference instanceof Inet6Address ? new byte[16] : new byte[4]);
    }

    private static void closeQuietly(Closeable closeable) {
        try { closeable.close(); } catch (IOException ignored) {}
    }

    /** An established SOCKS5 UDP association (control TCP connection plus relay UDP socket). */
    public static final class UdpAssociation implements Closeable {
        private final Socket control;
        private final DatagramSocket udp;
        private final InetSocketAddress relay;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Object watcherLock = new Object();
        private final byte[] receiveBuffer = new byte[MAX_UDP_PACKET];
        private volatile ClosedListener closedListener;
        private boolean watcherStarted;

        private UdpAssociation(Socket control, DatagramSocket udp, InetSocketAddress relay) {
            this.control = control;
            this.udp = udp;
            this.relay = relay;
        }

        /**
         * Registers the callback invoked when the proxy closes the control connection. The
         * watcher thread is started lazily here, so a very early close is never missed.
         */
        public void setClosedListener(ClosedListener listener) {
            closedListener = listener;
            if (closed.get()) {
                if (listener != null) listener.onClosed();
                return;
            }
            synchronized (watcherLock) {
                if (watcherStarted) return;
                watcherStarted = true;
                Thread watcher = new Thread(this::watchControl, "voany-socks5-control");
                watcher.setDaemon(true);
                watcher.start();
            }
        }

        private void watchControl() {
            byte[] scratch = new byte[1];
            try {
                InputStream in = control.getInputStream();
                while (!closed.get()) {
                    try {
                        if (in.read(scratch) < 0) break;
                    } catch (SocketTimeoutException ignored) {
                        // Periodic check of the closed flag.
                    }
                }
            } catch (IOException ignored) {
                // Closed locally or the upstream connection failed.
            }
            if (!closed.get()) {
                ClosedListener listener = closedListener;
                if (listener != null) listener.onClosed();
            }
        }

        /** Sends one datagram to {@code destination:port} through the proxy. */
        public void send(InetAddress destination, int port, byte[] data, int offset, int length)
                throws IOException {
            if (closed.get()) throw new SocketException("SOCKS5 UDP association is closed");
            if (destination == null) throw new IllegalArgumentException("UDP destination is required");
            if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid UDP destination port");
            int addressLength;
            if (destination instanceof Inet6Address) addressLength = 16;
            else if (destination instanceof Inet4Address) addressLength = 4;
            else throw new IllegalArgumentException("Unsupported UDP destination address");
            int headerLength = 4 + addressLength + 2;
            if (length < 0 || offset < 0 || offset + length > data.length) {
                throw new IllegalArgumentException("Invalid UDP payload bounds");
            }
            if (headerLength + length > MAX_UDP_PACKET - 28) throw new IOException("SOCKS5 UDP datagram is too large");
            byte[] packet = new byte[headerLength + length];
            packet[0] = 0x00;
            packet[1] = 0x00;
            packet[2] = 0x00; // fragmented datagrams are not supported
            packet[3] = (byte) (addressLength == 4 ? ATYP_IPV4 : ATYP_IPV6);
            System.arraycopy(destination.getAddress(), 0, packet, 4, addressLength);
            int offsetPort = 4 + addressLength;
            packet[offsetPort] = (byte) ((port >> 8) & 0xff);
            packet[offsetPort + 1] = (byte) (port & 0xff);
            System.arraycopy(data, offset, packet, headerLength, length);
            synchronized (this) {
                udp.send(new DatagramPacket(packet, packet.length, relay));
            }
        }

        /**
         * Receives one datagram from the proxy. Fragmented SOCKS5 UDP datagrams (FRAG != 0) are
         * dropped because the association does not implement UDP-level reassembly.
         */
        public Datagram receive() throws IOException {
            while (!closed.get()) {
                DatagramPacket packet = new DatagramPacket(receiveBuffer, receiveBuffer.length);
                udp.receive(packet);
                if (packet.getLength() < 10) continue;
                int base = packet.getOffset();
                int length = packet.getLength();
                byte[] raw = packet.getData();
                if (raw[base] != 0 || raw[base + 1] != 0) continue;
                if (raw[base + 2] != 0) continue; // fragmented; drop
                int atyp = raw[base + 3] & 0xff;
                int index = base + 4;
                InetAddress source;
                if (atyp == ATYP_IPV4) {
                    if (index + 4 + 2 > base + length) continue;
                    source = InetAddress.getByAddress(Arrays.copyOfRange(raw, index, index + 4));
                    index += 4;
                } else if (atyp == ATYP_IPV6) {
                    if (index + 16 + 2 > base + length) continue;
                    source = InetAddress.getByAddress(Arrays.copyOfRange(raw, index, index + 16));
                    index += 16;
                } else if (atyp == ATYP_DOMAIN) {
                    if (index + 1 > base + length) continue;
                    int nameLength = raw[index] & 0xff;
                    index++;
                    if (nameLength == 0 || index + nameLength + 2 > base + length) continue;
                    String name = new String(raw, index, nameLength, StandardCharsets.UTF_8);
                    index += nameLength;
                    try {
                        source = InetAddress.getByName(name);
                    } catch (IOException e) {
                        continue;
                    }
                } else {
                    continue;
                }
                if (index + 2 > base + length) continue;
                int sourcePort = ((raw[index] & 0xff) << 8) | (raw[index + 1] & 0xff);
                index += 2;
                byte[] payload = Arrays.copyOfRange(raw, index, base + length);
                return new Datagram(source, sourcePort, payload);
            }
            throw new SocketException("SOCKS5 UDP association is closed");
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            try { udp.close(); } catch (Exception ignored) {}
            try { control.close(); } catch (Exception ignored) {}
        }
    }

    /** A datagram received from the SOCKS5 UDP relay. */
    public static final class Datagram {
        public final InetAddress source;
        public final int port;
        public final byte[] payload;

        Datagram(InetAddress source, int port, byte[] payload) {
            this.source = source;
            this.port = port;
            this.payload = payload;
        }
    }
}
