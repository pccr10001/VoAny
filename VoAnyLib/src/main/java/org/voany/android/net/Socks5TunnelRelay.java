package org.voany.android.net;

import android.net.Network;
import android.util.Log;
import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bridges strongSwan's IKE/ESP UDP traffic to an upstream SOCKS5 UDP association.
 *
 * In SOCKS mode VoAny configures strongSwan with {@link #LOOPBACK_GATEWAY} and the dynamic
 * server port returned by {@link #getLocalPort()} instead of the real ePDG. That makes strongSwan use
 * UDP-encapsulated IKE/ESP from the start (RFC 7296 allows port 4500 from the first exchange)
 * and it keeps the relay off the privileged IKE/NAT-T ports. All packets sent to the loopback
 * gateway are forwarded through the SOCKS5 proxy to the real ePDG NAT-T port; responses are
 * presented back to strongSwan from the loopback gateway so the SA remains opaque to the
 * proxy and the underlying network can change without a MOBIKE exchange.
 */
public final class Socks5TunnelRelay implements Closeable {
    /** Fake ePDG address strongSwan is configured with while SOCKS mode is active. */
    public static final String LOOPBACK_GATEWAY = "127.0.0.2";
    /** Real ePDG NAT-T port. */
    public static final int EPDG_PORT = 4500;

    private static final String TAG = "VoAnySocks5";
    private static final int MAX_PACKET = 65535;
    private static final Object ACTIVE_LOCK = new Object();
    private static volatile Socks5TunnelRelay active;

    private final Network network;
    private final InetAddress gateway;
    private final String proxyHost;
    private final int proxyPort;
    private final String username;
    private final String password;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile Runnable onFailure;

    private DatagramSocket local;
    private Socks5Client.UdpAssociation association;
    private Thread uplink;
    private Thread downlink;
    private volatile InetSocketAddress charon;
    private volatile int localPort;

    public Socks5TunnelRelay(Network network, InetAddress gateway, String proxyHost, int proxyPort,
                             String username, String password) {
        this.network = network;
        this.gateway = gateway;
        this.proxyHost = proxyHost;
        this.proxyPort = proxyPort;
        this.username = username == null ? "" : username;
        this.password = password == null ? "" : password;
    }

    public void setFailureListener(Runnable listener) {
        onFailure = listener;
    }

    /** True while a relay is active, which tells CharonVpnService to keep strongSwan off the real network. */
    public static boolean isActive() {
        return active != null;
    }

    /** Dynamic loopback port strongSwan must use while this relay is active. */
    public int getLocalPort() {
        return localPort;
    }

    private void activate() throws IOException {
        synchronized (ACTIVE_LOCK) {
            if (closed.get()) throw new IOException("SOCKS5 relay was closed");
            active = this;
        }
    }

    private void deactivate() {
        synchronized (ACTIVE_LOCK) {
            if (active == this) active = null;
        }
    }

    public void start() throws IOException {
        if (network == null) throw new IOException("No underlying network for the SOCKS5 proxy");
        if (gateway == null) throw new IOException("No ePDG address for the SOCKS5 proxy");
        String host = proxyHost == null ? "" : proxyHost.trim();
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        if (host.isEmpty()) throw new IOException("SOCKS5 proxy host is not configured");
        if (proxyPort < 1 || proxyPort > 65535) throw new IOException("Invalid SOCKS5 proxy port");
        if (username.isEmpty() && !password.isEmpty()) {
            throw new IOException("SOCKS5 username is required when a password is set");
        }
        final String proxy = host;
        try {
            if (!openAssociation(proxy)) throw new IOException("Could not establish a SOCKS5 UDP association");
            if (closed.get()) throw new IOException("SOCKS5 relay was closed");
            local = new DatagramSocket(null);
            try {
                local.bind(new InetSocketAddress(LOOPBACK_GATEWAY, 0));
                localPort = local.getLocalPort();
                if (localPort < 1) throw new IOException("Could not determine the SOCKS5 relay port");
            } catch (IOException e) {
                closeQuietly(local);
                local = null;
                throw e;
            }
            association.setClosedListener(() -> fail("SOCKS5 proxy closed the control connection"));
            activate();
            uplink = new Thread(this::pumpUplink, "voany-socks5-up");
            uplink.setDaemon(true);
            downlink = new Thread(this::pumpDownlink, "voany-socks5-down");
            downlink.setDaemon(true);
            uplink.start();
            downlink.start();
            if (closed.get()) throw new IOException("SOCKS5 relay was closed during startup");
            Log.i(TAG, "SOCKS5 tunnel relay " + LOOPBACK_GATEWAY + ":" + localPort
                    + " -> " + gateway.getHostAddress() + ":" + EPDG_PORT + " via " + proxy + ":" + proxyPort);
        } catch (IOException e) {
            closed.set(true);
            deactivate();
            closeResources();
            throw e;
        } catch (RuntimeException e) {
            closed.set(true);
            deactivate();
            closeResources();
            throw new IOException(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), e);
        }
    }

    private boolean openAssociation(String host) throws IOException {
        InetAddress[] addresses = network.getAllByName(host);
        IOException last = null;
        for (InetAddress address : addresses) {
            Socks5Client client;
            try {
                client = new Socks5Client(address, proxyPort, username, password, new Socks5Client.Binder() {
                    @Override public void bind(Socket socket) throws IOException {
                        network.bindSocket(socket);
                    }
                    @Override public void bind(DatagramSocket socket) throws IOException {
                        network.bindSocket(socket);
                    }
                });
            } catch (RuntimeException e) {
                throw new IOException(e.getMessage() == null ? "Invalid SOCKS5 proxy settings" : e.getMessage(), e);
            }
            try {
                Socks5Client.UdpAssociation opened = client.udpAssociate(7000);
                if (association != null) association.close();
                association = opened;
                return true;
            } catch (IOException e) {
                last = e;
                Log.i(TAG, "SOCKS5 proxy " + address.getHostAddress() + ":" + proxyPort
                        + " failed: " + e.getMessage());
            }
        }
        if (last != null) throw last;
        throw new IOException("SOCKS5 proxy host resolved to no addresses: " + host);
    }

    private void pumpUplink() {
        byte[] buffer = new byte[MAX_PACKET];
        while (!closed.get()) {
            try {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                local.receive(packet);
                if (!packet.getAddress().isLoopbackAddress()) continue;
                charon = new InetSocketAddress(packet.getAddress(), packet.getPort());
                association.send(gateway, EPDG_PORT, packet.getData(), packet.getOffset(), packet.getLength());
            } catch (IOException e) {
                if (!closed.get()) fail("SOCKS5 uplink failed: " + e.getMessage());
                return;
            } catch (RuntimeException e) {
                if (!closed.get()) fail("SOCKS5 uplink failed: " + e);
                return;
            }
        }
    }

    private void pumpDownlink() {
        while (!closed.get()) {
            try {
                Socks5Client.Datagram packet = association.receive();
                InetSocketAddress target = charon;
                if (target == null) continue;
                byte[] payload = packet.payload;
                local.send(new DatagramPacket(payload, payload.length, target));
            } catch (SocketException e) {
                if (!closed.get()) fail("SOCKS5 downlink failed: " + e.getMessage());
                return;
            } catch (IOException e) {
                if (!closed.get()) fail("SOCKS5 downlink failed: " + e.getMessage());
                return;
            } catch (RuntimeException e) {
                if (!closed.get()) fail("SOCKS5 downlink failed: " + e);
                return;
            }
        }
    }

    private void fail(String reason) {
        if (!closed.compareAndSet(false, true)) return;
        Log.i(TAG, reason);
        closeResources();
        deactivate();
        Runnable callback = onFailure;
        if (callback != null) callback.run();
    }

    private void closeResources() {
        Socks5Client.UdpAssociation current = association;
        association = null;
        if (current != null) current.close();
        DatagramSocket socket = local;
        local = null;
        if (socket != null) closeQuietly(socket);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        closeResources();
        deactivate();
    }

    private static void closeQuietly(DatagramSocket socket) {
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {}
    }
}
