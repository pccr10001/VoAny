package org.voany.android.net;

import org.junit.Test;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import static org.junit.Assert.*;

public class DnsWireTest {
    @Test
    public void encodesAnIpv4Question() throws Exception {
        byte[] actual = DnsWire.query("example.com", DnsWire.TYPE_A, 0x1234);
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(expected);
        out.writeShort(0x1234);
        out.writeShort(0x0100);
        out.writeShort(1);
        out.writeShort(0);
        out.writeShort(0);
        out.writeShort(0);
        for (String label : "example.com".split("\\.")) {
            out.writeByte(label.length());
            out.write(label.getBytes(StandardCharsets.UTF_8));
        }
        out.writeByte(0);
        out.writeShort(DnsWire.TYPE_A);
        out.writeShort(1);
        out.flush();
        assertArrayEquals(expected.toByteArray(), actual);
    }

    @Test
    public void parsesIpv4AnswerWithCompressedName() throws Exception {
        byte[] response = response(0x1234, 0x8180, DnsWire.TYPE_A, new byte[]{(byte) 192, 0, 2, 1});
        List<InetAddress> addresses = DnsWire.parse(response, 0x1234, DnsWire.TYPE_A);
        assertEquals(1, addresses.size());
        assertEquals("192.0.2.1", addresses.get(0).getHostAddress());
    }

    @Test
    public void parsesIpv6Answer() throws Exception {
        byte[] rdata = new byte[]{
                0x20, 0x01, 0x0d, (byte) 0xb8, 0, 0, 0, 0,
                0, 0, 0, 0, 0, 0, 0, 1
        };
        byte[] response = response(0x2222, 0x8180, DnsWire.TYPE_AAAA, rdata);
        List<InetAddress> addresses = DnsWire.parse(response, 0x2222, DnsWire.TYPE_AAAA);
        assertEquals(1, addresses.size());
        assertEquals(InetAddress.getByName("2001:db8::1"), addresses.get(0));
    }

    @Test
    public void returnsNoAddressesForNxDomain() throws Exception {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(raw);
        out.writeShort(0x3333);
        out.writeShort(0x8183);
        out.writeShort(1);
        out.writeShort(0);
        out.writeShort(0);
        out.writeShort(0);
        writeName(out, "example.com");
        out.writeShort(DnsWire.TYPE_A);
        out.writeShort(1);
        out.flush();
        assertTrue(DnsWire.parse(raw.toByteArray(), 0x3333, DnsWire.TYPE_A).isEmpty());
    }

    private static byte[] response(int id, int flags, int type, byte[] rdata) throws Exception {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(raw);
        out.writeShort(id);
        out.writeShort(flags);
        out.writeShort(1);
        out.writeShort(1);
        out.writeShort(0);
        out.writeShort(0);
        writeName(out, "example.com");
        out.writeShort(type);
        out.writeShort(1);
        out.writeShort(0xc00c);
        out.writeShort(type);
        out.writeShort(1);
        out.writeInt(60);
        out.writeShort(rdata.length);
        out.write(rdata);
        out.flush();
        return raw.toByteArray();
    }

    private static void writeName(DataOutputStream out, String name) throws Exception {
        for (String label : name.split("\\.")) {
            out.writeByte(label.length());
            out.write(label.getBytes(StandardCharsets.UTF_8));
        }
        out.writeByte(0);
    }
}
