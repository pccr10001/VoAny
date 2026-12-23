package org.voany.android.net;

import org.junit.Test;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

public class Socks5DnsResolverTest {
    @Test
    public void resolvesBothAddressFamiliesThroughSocks5() throws Exception {
        try (FakeSocksDnsServer server = new FakeSocksDnsServer()) {
            Socks5DnsResolver resolver = new Socks5DnsResolver(
                    new InetAddress[]{InetAddress.getByName("127.0.0.1")}, server.port(),
                    "", "", "1.1.1.1", Socks5Client.DIRECT, 3000);
            InetAddress[] addresses = resolver.resolve("epdg.example");
            assertEquals(2, addresses.length);
            List<InetAddress> values = new ArrayList<>(Arrays.asList(addresses));
            assertTrue(values.contains(InetAddress.getByName("192.0.2.10")));
            assertTrue(values.contains(InetAddress.getByName("2001:db8::10")));
            assertEquals("1.1.1.1", server.connectedHost.get());
            assertEquals(53, server.connectedPort.get());
            assertEquals(2, server.queries.get());
        }
    }

    @Test
    public void literalAddressNeedsNoDns() throws Exception {
        Socks5DnsResolver resolver = new Socks5DnsResolver(
                new InetAddress[]{InetAddress.getByName("127.0.0.1")}, 1080,
                "", "", "1.1.1.1", Socks5Client.DIRECT, 3000);
        InetAddress[] addresses = resolver.resolve("192.0.2.55");
        assertEquals(1, addresses.length);
        assertEquals("192.0.2.55", addresses[0].getHostAddress());
    }

    private static final class FakeSocksDnsServer implements Closeable {
        private final ServerSocket server;
        private volatile boolean closed;
        final AtomicReference<String> connectedHost = new AtomicReference<>();
        final AtomicInteger connectedPort = new AtomicInteger();
        final AtomicInteger queries = new AtomicInteger();

        FakeSocksDnsServer() throws IOException {
            server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
            Thread acceptor = new Thread(this::acceptLoop, "socks5-dns-test-accept");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() { return server.getLocalPort(); }

        private void acceptLoop() {
            while (!closed) {
                try {
                    Socket socket = server.accept();
                    Thread handler = new Thread(() -> handle(socket), "socks5-dns-test-handler");
                    handler.setDaemon(true);
                    handler.start();
                } catch (IOException e) {
                    return;
                }
            }
        }

        private void handle(Socket socket) {
            try (Socket ignored = socket) {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                OutputStream out = socket.getOutputStream();
                int version = in.readUnsignedByte();
                int count = in.readUnsignedByte();
                for (int i = 0; i < count; i++) in.readUnsignedByte();
                if (version != 5) return;
                out.write(new byte[]{5, 0});
                out.flush();
                in.readUnsignedByte();
                in.readUnsignedByte();
                in.readUnsignedByte();
                int atyp = in.readUnsignedByte();
                String host;
                if (atyp == 1) {
                    byte[] bytes = new byte[4];
                    in.readFully(bytes);
                    host = InetAddress.getByAddress(bytes).getHostAddress();
                } else if (atyp == 4) {
                    byte[] bytes = new byte[16];
                    in.readFully(bytes);
                    host = InetAddress.getByAddress(bytes).getHostAddress();
                } else {
                    byte[] bytes = new byte[in.readUnsignedByte()];
                    in.readFully(bytes);
                    host = new String(bytes, StandardCharsets.UTF_8);
                }
                connectedHost.set(host);
                connectedPort.set(in.readUnsignedShort());
                out.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 0, 0});
                out.flush();
                while (!closed) {
                    int length = in.readUnsignedShort();
                    byte[] query = new byte[length];
                    in.readFully(query);
                    int id = ((query[0] & 0xff) << 8) | (query[1] & 0xff);
                    int type = ((query[query.length - 4] & 0xff) << 8) | (query[query.length - 3] & 0xff);
                    byte[] response = dnsResponse(query, id, type);
                    out.write((response.length >> 8) & 0xff);
                    out.write(response.length & 0xff);
                    out.write(response);
                    out.flush();
                    queries.incrementAndGet();
                }
            } catch (IOException ignored) {
            }
        }

        private static byte[] dnsResponse(byte[] query, int id, int type) throws IOException {
            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(raw);
            out.writeShort(id);
            out.writeShort(0x8180);
            out.writeShort(1);
            out.writeShort(1);
            out.writeShort(0);
            out.writeShort(0);
            out.write(query, 12, query.length - 12);
            out.writeShort(0xc00c);
            out.writeShort(type);
            out.writeShort(1);
            out.writeInt(60);
            if (type == DnsWire.TYPE_A) {
                out.writeShort(4);
                out.write(new byte[]{(byte) 192, 0, 2, 10});
            } else if (type == DnsWire.TYPE_AAAA) {
                out.writeShort(16);
                out.write(new byte[]{
                        0x20, 0x01, 0x0d, (byte) 0xb8, 0, 0, 0, 0,
                        0, 0, 0, 0, 0, 0, 0, 0x10
                });
            } else {
                out.writeShort(0);
            }
            out.flush();
            return raw.toByteArray();
        }

        @Override public void close() {
            closed = true;
            try { server.close(); } catch (IOException ignored) {}
        }
    }
}
