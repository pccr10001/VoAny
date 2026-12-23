package org.voany.android.net;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Minimal DNS wire format support for A/AAAA queries sent through SOCKS5. */
final class DnsWire {
    static final int TYPE_A = 1;
    static final int TYPE_AAAA = 28;

    private DnsWire() {}

    static byte[] query(String host, int type, int id) throws IOException {
        String name = host == null ? "" : host.trim();
        if (name.startsWith("[") && name.endsWith("]")) name = name.substring(1, name.length() - 1);
        while (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        if (name.isEmpty() || name.length() > 253) throw new IOException("Invalid DNS name: " + host);
        ByteArrayOutputStream labels = new ByteArrayOutputStream();
        for (String label : name.split("\\.", -1)) {
            if (label.isEmpty()) throw new IOException("Invalid DNS name: " + host);
            byte[] bytes = label.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > 63) throw new IOException("DNS label is too long: " + label);
            labels.write(bytes.length);
            labels.write(bytes);
        }
        labels.write(0);

        ByteArrayOutputStream out = new ByteArrayOutputStream(16 + labels.size());
        write16(out, id);
        write16(out, 0x0100); // standard query, recursion desired
        write16(out, 1);      // QDCOUNT
        write16(out, 0);      // ANCOUNT
        write16(out, 0);      // NSCOUNT
        write16(out, 0);      // ARCOUNT
        out.write(labels.toByteArray());
        write16(out, type);
        write16(out, 1);      // IN
        return out.toByteArray();
    }

    static List<InetAddress> parse(byte[] message, int expectedId, int expectedType) throws IOException {
        if (message == null || message.length < 12) throw new IOException("Truncated DNS response");
        int id = u16(message, 0);
        if (id != expectedId) throw new IOException("DNS response ID mismatch");
        int flags = u16(message, 2);
        if ((flags & 0x8000) == 0) throw new IOException("DNS message is not a response");
        int rcode = flags & 0x0f;
        if (rcode == 3) return Collections.emptyList(); // NXDOMAIN
        if (rcode != 0) throw new IOException("DNS query failed: RCODE " + rcode);
        int questions = u16(message, 4);
        int answers = u16(message, 6);
        int offset = 12;
        for (int i = 0; i < questions; i++) {
            offset = skipName(message, offset);
            if (offset + 4 > message.length) throw new IOException("Truncated DNS question");
            offset += 4;
        }
        List<InetAddress> addresses = new ArrayList<>();
        for (int i = 0; i < answers; i++) {
            offset = skipName(message, offset);
            if (offset + 10 > message.length) throw new IOException("Truncated DNS answer");
            int type = u16(message, offset);
            int clazz = u16(message, offset + 2);
            int length = u16(message, offset + 8);
            offset += 10;
            if (offset + length > message.length) throw new IOException("Truncated DNS record data");
            if (clazz == 1 && type == expectedType) {
                if (type == TYPE_A && length == 4) {
                    addresses.add(InetAddress.getByAddress(Arrays.copyOfRange(message, offset, offset + 4)));
                } else if (type == TYPE_AAAA && length == 16) {
                    addresses.add(InetAddress.getByAddress(Arrays.copyOfRange(message, offset, offset + 16)));
                }
            }
            offset += length;
        }
        return addresses;
    }

    private static int skipName(byte[] message, int offset) throws IOException {
        int labels = 0;
        while (true) {
            if (offset >= message.length) throw new IOException("Truncated DNS name");
            int length = message[offset] & 0xff;
            if (length == 0) return offset + 1;
            if ((length & 0xc0) == 0xc0) {
                if (offset + 1 >= message.length) throw new IOException("Truncated DNS name pointer");
                return offset + 2;
            }
            if ((length & 0xc0) != 0) throw new IOException("Invalid DNS label");
            offset += length + 1;
            if (offset > message.length) throw new IOException("Truncated DNS name");
            if (++labels > 128) throw new IOException("DNS name is too long");
        }
    }

    private static int u16(byte[] data, int offset) throws IOException {
        if (offset < 0 || offset + 1 >= data.length) throw new IOException("Truncated DNS message");
        return ((data[offset] & 0xff) << 8) | (data[offset + 1] & 0xff);
    }

    private static void write16(ByteArrayOutputStream out, int value) {
        out.write((value >> 8) & 0xff);
        out.write(value & 0xff);
    }
}
