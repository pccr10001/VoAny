package org.voany.android.net;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Resolves ePDG host names by sending DNS-over-TCP queries through the configured SOCKS5
 * proxy to a user-selected DNS server. This avoids using the local Wi-Fi/cellular resolver
 * while the tunnel is configured to egress through a SOCKS5 proxy.
 */
public final class Socks5DnsResolver {
    private static final int DNS_PORT = 53;

    private final InetAddress[] proxyAddresses;
    private final int proxyPort;
    private final String username;
    private final String password;
    private final String dnsServer;
    private final Socks5Client.Binder binder;
    private final int timeoutMs;

    public Socks5DnsResolver(InetAddress[] proxyAddresses, int proxyPort, String username,
                             String password, String dnsServer, Socks5Client.Binder binder,
                             int timeoutMs) {
        if (proxyAddresses == null || proxyAddresses.length == 0) {
            throw new IllegalArgumentException("SOCKS5 proxy address is required");
        }
        if (proxyPort < 1 || proxyPort > 65535) throw new IllegalArgumentException("Invalid SOCKS5 proxy port");
        this.proxyAddresses = proxyAddresses.clone();
        this.proxyPort = proxyPort;
        this.username = username == null ? "" : username;
        this.password = password == null ? "" : password;
        this.dnsServer = dnsServer == null || dnsServer.trim().isEmpty() ? "1.1.1.1" : dnsServer.trim();
        this.binder = binder == null ? Socks5Client.DIRECT : binder;
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : 10000;
    }

    public InetAddress[] resolve(String host) throws IOException {
        String name = host == null ? "" : host.trim();
        if (name.isEmpty()) throw new IOException("ePDG host is empty");
        InetAddress literal = literalAddress(name);
        if (literal != null) return new InetAddress[]{literal};

        List<InetAddress> addresses = new ArrayList<>();
        IOException last = null;
        for (int type : new int[]{DnsWire.TYPE_A, DnsWire.TYPE_AAAA}) {
            try {
                addresses.addAll(queryType(name, type));
            } catch (IOException e) {
                last = e;
            } catch (RuntimeException e) {
                last = new IOException(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), e);
            }
        }
        if (!addresses.isEmpty()) return addresses.toArray(new InetAddress[0]);
        if (last != null) throw last;
        throw new UnknownHostException("No A/AAAA records for " + host);
    }

    private List<InetAddress> queryType(String host, int type) throws IOException {
        IOException last = null;
        for (InetAddress proxyAddress : proxyAddresses) {
            Socket socket = null;
            try {
                Socks5Client client = new Socks5Client(proxyAddress, proxyPort, username, password, binder);
                socket = client.connectTcp(dnsServer, DNS_PORT, timeoutMs);
                socket.setSoTimeout(timeoutMs);
                int id = ThreadLocalRandom.current().nextInt(0x10000);
                byte[] query = DnsWire.query(host, type, id);
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                out.writeShort(query.length);
                out.write(query);
                out.flush();
                DataInputStream in = new DataInputStream(socket.getInputStream());
                int length = in.readUnsignedShort();
                if (length < 12) throw new IOException("Truncated DNS response");
                byte[] response = new byte[length];
                in.readFully(response);
                return DnsWire.parse(response, id, type);
            } catch (IOException e) {
                last = e;
            } catch (RuntimeException e) {
                last = new IOException(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), e);
            } finally {
                if (socket != null) {
                    try { socket.close(); } catch (IOException ignored) {}
                }
            }
        }
        if (last != null) throw last;
        throw new IOException("SOCKS5 proxy host resolved to no addresses");
    }

    private static InetAddress literalAddress(String host) {
        String value = host;
        if (value.startsWith("[") && value.endsWith("]")) value = value.substring(1, value.length() - 1);
        boolean numeric = value.indexOf(':') >= 0 || value.matches("\\d{1,3}(\\.\\d{1,3}){3}");
        if (!numeric) return null;
        try {
            return InetAddress.getByName(value);
        } catch (UnknownHostException e) {
            return null;
        }
    }
}
