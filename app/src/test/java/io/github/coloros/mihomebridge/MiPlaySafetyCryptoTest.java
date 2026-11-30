package io.github.coloros.mihomebridge;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.Test;

public final class MiPlaySafetyCryptoTest {
    @Test public void avCrc32IeeeMatchesFfmpegVector() {
        byte[] data = "123456789".getBytes(StandardCharsets.US_ASCII);
        assertEquals(0xe7e67603, MiPlaySafetyCrypto.avCrc32Ieee(data, 0, data.length));
    }

    @Test public void safetyKeyDealMatchesLiveVerifiedDerivation() {
        // Verified live against LX06 at 192.168.50.39:8899 from 192.168.50.82:17911
        String authKey = MiPlaySafetyCrypto.deriveAuthKey("192.168.50.39", 8899, "192.168.50.82", 17911);
        assertEquals("6029e5d47131a8e9838c31ff8adbdbfb", authKey);
        assertArrayEquals(authKey.substring(0, 16).getBytes(StandardCharsets.US_ASCII),
                MiPlaySafetyCrypto.selectAesSlice(authKey, 1));
        assertArrayEquals(authKey.substring(16, 32).getBytes(StandardCharsets.US_ASCII),
                MiPlaySafetyCrypto.selectAesSlice(authKey, 2));
    }

    @Test public void authAckUsesMd5ZeroIpKey() {
        byte[] challenge = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        byte[] ack = MiPlaySafetyCrypto.computeAuthAck(challenge);
        assertEquals(40, ack.length); // lowercase SHA-1 hex
        String expected = MiPlaySafetyCrypto.hmacHex(2, "0123456789abcdef", MiPlaySafetyCrypto.md5Hex("0.0.0.0"));
        assertEquals(expected, new String(ack, StandardCharsets.US_ASCII));
    }

    @Test public void safetyCodecStatefulRoundtripAndEmptyPadding() throws Exception {
        String authKey = MiPlaySafetyCrypto.deriveAuthKey("192.168.50.39", 8899, "192.168.50.82", 40000);
        byte[] key = MiPlaySafetyCrypto.selectAesSlice(authKey, 1);
        byte[] iv = MiPlaySafetyCrypto.selectAesSlice(authKey, 2);
        var sender = new MiPlaySafetyCrypto.SafetyCodec(true, 1, key, iv, true);
        var receiver = new MiPlaySafetyCrypto.SafetyCodec(true, 1, key, iv, true);

        byte[][] messages = {
                new byte[0], // empty payload -> 16-byte zero block
                "{\"authMsg\":\"abc\"}".getBytes(StandardCharsets.UTF_8),
                "0123456789abcdef".getBytes(StandardCharsets.US_ASCII), // exact 16-byte boundary -> +16 pad
                MiPlaySafetyCrypto.int32Be(42),
                "wfd://192.168.50.82:45678?mirrorMode=1".getBytes(StandardCharsets.US_ASCII)
        };
        for (byte[] plain : messages) {
            byte[] wrapped = sender.encrypt(plain);
            assertArrayEquals(plain, receiver.decrypt(wrapped));
        }

        // Corrupted ciphertext must fail AV_CRC_32_IEEE check
        byte[] tampered = sender.encrypt("hello".getBytes(StandardCharsets.UTF_8));
        tampered[tampered.length - 1] ^= 0x01;
        assertThrows(IOException.class, () -> receiver.decrypt(tampered));
    }

    @Test public void frameAndOPackRoundtrip() throws Exception {
        byte[] opack = MiPlaySafetyCrypto.packOPack(30, "{\"result\":\"0\"}".getBytes(StandardCharsets.UTF_8), true);
        MiPlaySafetyCrypto.OPackEntry entry = MiPlaySafetyCrypto.parseOPack(opack);
        assertEquals("ack", entry.key());
        assertEquals(30, entry.valType());
        assertEquals("{\"result\":\"0\"}", new String(entry.data(), StandardCharsets.UTF_8));

        String authKey = MiPlaySafetyCrypto.deriveAuthKey("192.168.50.39", 8899, "192.168.50.82", 50000);
        byte[] key = MiPlaySafetyCrypto.selectAesSlice(authKey, 1);
        byte[] iv = MiPlaySafetyCrypto.selectAesSlice(authKey, 2);
        var enc = new MiPlaySafetyCrypto.SafetyCodec(true, 1, key, iv, true);
        var dec = new MiPlaySafetyCrypto.SafetyCodec(true, 1, key, iv, true);

        byte[] wire = MiPlaySafetyCrypto.encodeFrame(MiPlayCmdSession.CMD_SAFETY_AUTH, 7, opack, enc);
        MiPlaySafetyCrypto.Frame frame = MiPlaySafetyCrypto.readFrame(new ByteArrayInputStream(wire), dec);
        assertEquals(MiPlayCmdSession.CMD_SAFETY_AUTH, frame.cmd());
        assertEquals(7, frame.seq());
        assertArrayEquals(opack, frame.payload());
    }

    @Test public void parseDeviceInfoAndNotify() throws Exception {
        ByteArrayOutputStream kv = new ByteArrayOutputStream();
        kv.write(0); // status
        kv.write(0); kv.write(0); // bodyLen placeholder
        writeKv(kv, "accountId", "1234567890");
        writeKv(kv, "miotDid", "600000001");
        writeKv(kv, "miName", "小爱音箱Pro");
        writeKv(kv, "roomName", "客厅");
        writeKv(kv, "model", "LX06");

        Map<String, String> info = MiPlaySafetyCrypto.parseDeviceInfo(kv.toByteArray());
        assertEquals("1234567890", info.get("accountId"));
        assertEquals("600000001", info.get("miotDid"));
        assertEquals("小爱音箱Pro", info.get("miName"));
        assertEquals("客厅", info.get("roomName"));
        assertEquals("LX06", info.get("model"));

        // Notify volume (int32 BE)
        ByteArrayOutputStream volNotify = new ByteArrayOutputStream();
        byte[] vKey = "volume".getBytes(StandardCharsets.US_ASCII);
        volNotify.write(vKey.length);
        volNotify.write(vKey);
        volNotify.write(4); // scalar int32
        volNotify.write(MiPlaySafetyCrypto.int32Be(35));
        MiPlaySafetyCrypto.NotifyEvent ev = MiPlaySafetyCrypto.parseNotify(volNotify.toByteArray());
        assertNotNull(ev);
        assertEquals("volume", ev.key());
        assertEquals(35, ev.intValue());

        // Notify key-pause (uint8)
        ByteArrayOutputStream keyNotify = new ByteArrayOutputStream();
        byte[] kKey = "key-pause".getBytes(StandardCharsets.US_ASCII);
        keyNotify.write(kKey.length);
        keyNotify.write(kKey);
        keyNotify.write(1);
        keyNotify.write(1);
        MiPlaySafetyCrypto.NotifyEvent kev = MiPlaySafetyCrypto.parseNotify(keyNotify.toByteArray());
        assertNotNull(kev);
        assertEquals("key-pause", kev.key());
        assertEquals(1, kev.intValue());
        assertTrue(MiPlaySafetyCrypto.parseNotify(new byte[]{1}) == null);

        Map<String, String> parsed = MiPlaySafetyCrypto.parseFlatJson(
                "{\"result\":\"0\",\"authAlgorithmType\":\"4\",\"integrityType\":1,\"aesKeyType\":\"1\"}");
        assertEquals("0", parsed.get("result"));
        assertEquals("4", parsed.get("authAlgorithmType"));
        assertEquals("1", parsed.get("integrityType"));
        assertEquals("a\\\"b\\\\c", MiPlaySafetyCrypto.escapeJson("a\"b\\c"));
    }

    private static void writeKv(ByteArrayOutputStream out, String key, String val) throws IOException {
        byte[] k = key.getBytes(StandardCharsets.UTF_8);
        byte[] v = val.getBytes(StandardCharsets.UTF_8);
        out.write(k.length);
        out.write(k);
        out.write(0x0C); // u16 string type
        out.write((v.length >> 8) & 0xFF);
        out.write(v.length & 0xFF);
        out.write(v);
    }
}
