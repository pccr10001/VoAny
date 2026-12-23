package org.voany.android;

import org.junit.Test;
import org.voany.android.net.Socks5Client;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

/** Exercises the SOCKS5 client against a small in-process SOCKS5 server. */
public class Socks5ClientTest {
    @Test
    public void connectsToDomainTargetWithUsernamePassword() throws Exception {
        try (EchoTcp echo = new EchoTcp();
             FakeSocksServer proxy = new FakeSocksServer(echo.port(), "alice", "secret")) {
            Socks5Client client = new Socks5Client(InetAddress.getByName("127.0.0.1"), proxy.port(),
                    "alice", "secret", Socks5Client.DIRECT);
            try (Socket socket = client.connectTcp("connect.example", 8080, 3000)) {
                assertEquals("CONNECT", proxy.seenCommand.get());
                assertEquals(3, proxy.seenAddressType.get());
                assertEquals("connect.example", proxy.seenHost.get());
                assertEquals(8080, proxy.seenPort.get());
                OutputStream out = socket.getOutputStream();
                InputStream in = socket.getInputStream();
                out.write("hello".getBytes(StandardCharsets.UTF_8));
                out.flush();
                byte[] reply = new byte[5];
                readFully(in, reply);
                assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), reply);
            }
        }
    }

    @Test
    public void rejectsWrongPassword() throws Exception {
        try (EchoTcp echo = new EchoTcp();
             FakeSocksServer proxy = new FakeSocksServer(echo.port(), "alice", "secret")) {
            Socks5Client client = new Socks5Client(InetAddress.getByName("127.0.0.1"), proxy.port(),
                    "alice", "wrong", Socks5Client.DIRECT);
            try {
                client.connectTcp("connect.example", 8080, 3000);
                fail("authentication should have failed");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("authentication"));
            }
        }
    }

    @Test
    public void exchangesUdpDatagramsThroughAssociation() throws Exception {
        try (FakeSocksServer proxy = new FakeSocksServer(0, null, null);
             EchoUdp echo = new EchoUdp()) {
            Socks5Client client = new Socks5Client(InetAddress.getByName("127.0.0.1"), proxy.port(),
                    "", "", Socks5Client.DIRECT);
            Socks5Client.UdpAssociation association = client.udpAssociate(3000);
            try {
                byte[] data = new byte[]{1, 2, 3, 4, 5};
                association.send(InetAddress.getByName("127.0.0.1"), echo.port(), data, 0, data.length);
                Socks5Client.Datagram received = association.receive();
                assertArrayEquals(data, received.payload);
                assertTrue(received.source.isLoopbackAddress());
                assertEquals(echo.port(), received.port);
            } finally {
                association.close();
            }
        }
    }

    private static void readFully(InputStream in, byte[] bytes) throws IOException {
        int offset = 0;
        while (offset < bytes.length) {
            int read = in.read(bytes, offset, bytes.length - offset);
            if (read < 0) throw new IOException("unexpected EOF");
            offset += read;
        }
    }

    private static final class EchoTcp implements Closeable {
        private final ServerSocket server;
        private final Thread thread;

        EchoTcp() throws IOException {
            server = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket socket = server.accept()) {
                        InputStream in = socket.getInputStream();
                        OutputStream out = socket.getOutputStream();
                        byte[] buffer = new byte[4096];
                        int read;
                        while ((read = in.read(buffer)) > 0) {
                            out.write(buffer, 0, read);
                            out.flush();
                        }
                    } catch (Exception ignored) {
                    }
                }
            }, "socks5-test-echo-tcp");
            thread.setDaemon(true);
            thread.start();
        }

        int port() { return server.getLocalPort(); }

        @Override public void close() throws IOException { server.close(); }
    }

    private static final class EchoUdp implements Closeable {
        private final DatagramSocket socket;
        private final Thread thread;

        EchoUdp() throws IOException {
            socket = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(() -> {
                byte[] buffer = new byte[65535];
                while (!socket.isClosed()) {
                    try {
                        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                        socket.receive(packet);
                        socket.send(new DatagramPacket(packet.getData(), packet.getLength(),
                                packet.getAddress(), packet.getPort()));
                    } catch (SocketException ignored) {
                        return;
                    } catch (Exception ignored) {
                    }
                }
            }, "socks5-test-echo-udp");
            thread.setDaemon(true);
            thread.start();
        }

        int port() { return socket.getLocalPort(); }

        @Override public void close() { socket.close(); }
    }

    private static final class FakeSocksServer implements Closeable {
        private final ServerSocket server;
        private final int tcpTargetPort;
        private final String requiredUser;
        private final String requiredPassword;
        private volatile boolean closed;
        private final List<Closeable> resources = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<String> seenCommand = new AtomicReference<>();
        final AtomicInteger seenAddressType = new AtomicInteger();
        final AtomicReference<String> seenHost = new AtomicReference<>();
        final AtomicInteger seenPort = new AtomicInteger();

        FakeSocksServer(int tcpTargetPort, String requiredUser, String requiredPassword) throws IOException {
            this.tcpTargetPort = tcpTargetPort;
            this.requiredUser = requiredUser;
            this.requiredPassword = requiredPassword;
            server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            resources.add(server);
            Thread acceptor = new Thread(this::acceptLoop, "socks5-test-server");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() { return server.getLocalPort(); }

        private void acceptLoop() {
            while (!closed) {
                try {
                    Socket socket = server.accept();
                    resources.add(socket);
                    Thread handler = new Thread(() -> handle(socket), "socks5-test-client");
                    handler.setDaemon(true);
                    handler.start();
                } catch (IOException e) {
                    return;
                }
            }
        }

        private void handle(Socket socket) {
            try {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                OutputStream out = socket.getOutputStream();
                if (!negotiateAuth(in, out)) return;
                int version = in.readUnsignedByte();
                int command = in.readUnsignedByte();
                in.readUnsignedByte();
                int atyp = in.readUnsignedByte();
                String host = readTargetHost(in, atyp);
                int port = in.readUnsignedShort();
                seenCommand.set(command == 1 ? "CONNECT" : command == 3 ? "UDP_ASSOCIATE" : String.valueOf(command));
                seenAddressType.set(atyp);
                seenHost.set(host);
                seenPort.set(port);
                if (version != 5) return;
                if (command == 1) handleConnect(socket, in, out);
                else if (command == 3) handleUdp(socket, in, out);
                else writeReply(out, 7, "127.0.0.1", 0);
            } catch (Exception ignored) {
            }
        }

        private boolean negotiateAuth(DataInputStream in, OutputStream out) throws IOException {
            int version = in.readUnsignedByte();
            int count = in.readUnsignedByte();
            boolean offersUserPass = false;
            boolean offersNone = false;
            for (int i = 0; i < count; i++) {
                int method = in.readUnsignedByte();
                if (method == 2) offersUserPass = true;
                if (method == 0) offersNone = true;
            }
            if (version != 5) return false;
            if (requiredUser != null) {
                if (!offersUserPass) {
                    out.write(new byte[]{5, (byte) 0xff});
                    out.flush();
                    return false;
                }
                out.write(new byte[]{5, 2});
                out.flush();
                in.readUnsignedByte();
                byte[] user = new byte[in.readUnsignedByte()];
                in.readFully(user);
                byte[] pass = new byte[in.readUnsignedByte()];
                in.readFully(pass);
                boolean ok = requiredUser.equals(new String(user, StandardCharsets.UTF_8))
                        && requiredPassword.equals(new String(pass, StandardCharsets.UTF_8));
                out.write(new byte[]{1, (byte) (ok ? 0 : 1)});
                out.flush();
                return ok;
            }
            if (!offersNone) {
                out.write(new byte[]{5, (byte) 0xff});
                out.flush();
                return false;
            }
            out.write(new byte[]{5, 0});
            out.flush();
            return true;
        }

        private static String readTargetHost(DataInputStream in, int atyp) throws IOException {
            if (atyp == 1) {
                byte[] bytes = new byte[4];
                in.readFully(bytes);
                return InetAddress.getByAddress(bytes).getHostAddress();
            }
            if (atyp == 4) {
                byte[] bytes = new byte[16];
                in.readFully(bytes);
                return InetAddress.getByAddress(bytes).getHostAddress();
            }
            if (atyp == 3) {
                byte[] name = new byte[in.readUnsignedByte()];
                in.readFully(name);
                return new String(name, StandardCharsets.UTF_8);
            }
            throw new IOException("unsupported address type");
        }

        private void handleConnect(Socket socket, DataInputStream in, OutputStream out) throws IOException {
            Socket target = new Socket("127.0.0.1", tcpTargetPort);
            resources.add(target);
            writeReply(out, 0, "127.0.0.1", target.getLocalPort());
            Thread forward = new Thread(() -> copy(target, in), "socks5-test-forward");
            forward.setDaemon(true);
            forward.start();
            copy(socket, target.getInputStream());
        }

        private void handleUdp(Socket control, DataInputStream in, OutputStream out) throws IOException {
            DatagramSocket relay = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
            resources.add(relay);
            relay.setSoTimeout(1000);
            writeReply(out, 0, "127.0.0.1", relay.getLocalPort());
            byte[] buffer = new byte[65535];
            while (!closed && !control.isClosed()) {
                try {
                    DatagramPacket incoming = new DatagramPacket(buffer, buffer.length);
                    relay.receive(incoming);
                    ByteArrayInputStream raw = new ByteArrayInputStream(incoming.getData(),
                            incoming.getOffset(), incoming.getLength());
                    DataInputStream header = new DataInputStream(raw);
                    header.readUnsignedShort();
                    if (header.readUnsignedByte() != 0) continue;
                    int atyp = header.readUnsignedByte();
                    String host = readTargetHost(header, atyp);
                    int port = header.readUnsignedShort();
                    byte[] payload = new byte[raw.available()];
                    header.readFully(payload);
                    try (DatagramSocket upstream = new DatagramSocket()) {
                        upstream.setSoTimeout(3000);
                        upstream.send(new DatagramPacket(payload, payload.length,
                                InetAddress.getByName(host), port));
                        DatagramPacket replyPacket = new DatagramPacket(new byte[65535], 65535);
                        upstream.receive(replyPacket);
                        byte[] address = replyPacket.getAddress().getAddress();
                        byte[] response = new byte[4 + address.length + 2 + replyPacket.getLength()];
                        response[3] = (byte) (address.length == 4 ? 1 : 4);
                        System.arraycopy(address, 0, response, 4, address.length);
                        int offset = 4 + address.length;
                        response[offset] = (byte) (replyPacket.getPort() >> 8);
                        response[offset + 1] = (byte) replyPacket.getPort();
                        System.arraycopy(replyPacket.getData(), replyPacket.getOffset(), response,
                                offset + 2, replyPacket.getLength());
                        relay.send(new DatagramPacket(response, response.length,
                                incoming.getAddress(), incoming.getPort()));
                    }
                } catch (SocketException ignored) {
                    return;
                } catch (Exception ignored) {
                }
            }
        }

        private static void writeReply(OutputStream out, int status, String host, int port) throws IOException {
            byte[] address = InetAddress.getByName(host).getAddress();
            byte[] reply = new byte[4 + address.length + 2];
            reply[0] = 5;
            reply[1] = (byte) status;
            reply[3] = (byte) (address.length == 4 ? 1 : 4);
            System.arraycopy(address, 0, reply, 4, address.length);
            int offset = 4 + address.length;
            reply[offset] = (byte) (port >> 8);
            reply[offset + 1] = (byte) port;
            out.write(reply);
            out.flush();
        }

        private static void copy(Socket from, InputStream source) {
            try {
                OutputStream out = from.getOutputStream();
                byte[] buffer = new byte[4096];
                int read;
                while ((read = source.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                    out.flush();
                }
            } catch (Exception ignored) {
            }
        }

        @Override
        public void close() {
            closed = true;
            synchronized (resources) {
                for (Closeable resource : resources) {
                    try { resource.close(); } catch (Exception ignored) {}
                }
                resources.clear();
            }
        }
    }
}
