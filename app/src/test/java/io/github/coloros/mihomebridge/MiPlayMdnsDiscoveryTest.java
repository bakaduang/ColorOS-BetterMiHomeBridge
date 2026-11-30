package io.github.coloros.mihomebridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class MiPlayMdnsDiscoveryTest {
    /** 356-byte mDNS response in the exact layout an LX06 broadcasts; MAC, name, idHash and device_id are fictitious. */
    private static final String LX06_MDNS_HEX =
            
            "0000840000010001000000030b5f6d692d636f6e6e656374045f756470056c6f63616c00000c8001"
            + "c00c000c00010000000a001411e5b08fe788b1e99fb3e7aeb12d31323334c00cc034002100010000"
            + "000a000d00000000dd5a044c583036c01dc034001000010000000a00e70d76657273696f6e3d3635"
            + "35343508617070733d5b355d0a666c6167733d41673d3d166e616d653de5b08fe788b1e99fb3e7ae"
            + "b12d313233340b6964486173683d51554a44056465763d34057365633d329561707073446174613d"
            + "6751426d42494d697777494141424930566741414141414141414141414141414141414141414141"
            + "65776f4a496d3170593238694f69423743676b4a496d526c646d6c6a5a5639705a43493649434977"
            + "4d4441774d4441774d4330784d5445784c5451794d6a49744f444d7a4d7930304e4451304e545531"
            + "4e5459324e6a596949416f4a6653414b6653414bc05a000100010000000a0004c0a83227";

    @Test public void parsesRealLx06MdnsResponse() {
        byte[] packet = hexToBytes(LX06_MDNS_HEX);
        assertEquals(356, packet.length);
        MiPlayMdnsDiscovery.DiscoveredEndpoint ep = MiPlayMdnsDiscovery.parseResponse(packet, packet.length, "192.168.50.39");
        assertNotNull(ep);
        assertEquals("192.168.50.39", ep.ip());
        assertEquals(8899, ep.cmdPort());
        assertEquals("02:00:00:12:34:56", ep.mac());
        assertEquals("小爱音箱-1234", ep.mdnsName());
        assertEquals("00000000-1111-4222-8333-444455556666", ep.deviceId());
        assertEquals("LX06", ep.modelHint());
        assertEquals("QUJD", ep.idHash());
        assertEquals(4, ep.deviceType());
        assertEquals("[5]", ep.apps());
    }

    @Test public void buildsValidPtrQueryWithQuBit() {
        byte[] query = MiPlayMdnsDiscovery.buildPtrQuery(MiPlayMdnsDiscovery.SERVICE, true);
        assertTrue(query.length > 16);
        assertEquals(0, query[2] & 0x80); // query, not response
        assertEquals(1, query[5]);       // QDCOUNT = 1
        assertEquals(0x00, query[query.length - 4] & 0xFF);
        assertEquals(0x0C, query[query.length - 3] & 0xFF); // QTYPE PTR
        assertEquals(0x80, query[query.length - 2] & 0xFF); // QU bit
        assertEquals(0x01, query[query.length - 1] & 0xFF); // QCLASS IN
        // Query packets must not parse as responses
        assertNull(MiPlayMdnsDiscovery.parseResponse(query, query.length, "192.168.50.1"));
    }

    @Test public void ignoresTruncatedOrNonResponsePackets() {
        assertNull(MiPlayMdnsDiscovery.parseResponse(new byte[4], 4, "192.168.50.1"));
        assertNull(MiPlayMdnsDiscovery.parseResponse(null, 0, "192.168.50.1"));
    }

    private static byte[] hexToBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
