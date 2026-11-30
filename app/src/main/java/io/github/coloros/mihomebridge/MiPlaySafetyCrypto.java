package io.github.coloros.mihomebridge;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java implementation of Xiaomi MiPlay command framing, Auth_Ack HMAC-SHA1,
 * SafetyKeyDeal key derivation, stateful SafetyDataDeal AES-128-CBC + AV_CRC_32_IEEE,
 * and OPackBuf / DeviceInfo / Notify payload codecs.
 */
final class MiPlaySafetyCrypto {
    static final byte FRAME_MAGIC = 0x24; // '$'
    static final int MAX_FRAME_BYTES = 1024 * 1024;
    private static final int[] AV_CRC_32_TABLE = buildAvCrc32IeeeTable();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    record Frame(int cmd, int seq, byte[] payload) {}
    record OPackEntry(String key, int valType, byte[] data) {}
    record NotifyEvent(String key, int valType, int intValue, byte[] bytesValue) {}

    private MiPlaySafetyCrypto() {}

    /** Computes lowercase hex MD5 of UTF-8 input. */
    static String md5Hex(byte[] input) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            return toHex(md.digest(input));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }

    static String md5Hex(String input) {
        return md5Hex(input.getBytes(StandardCharsets.UTF_8));
    }

    /** Computes lowercase hex HMAC for SafetyAuth algType: 1=MD5, 2=SHA1, 4=SHA256. */
    static String hmacHex(int authAlgType, byte[] message, byte[] key) {
        String algorithm = switch (authAlgType) {
            case 1 -> "HmacMD5";
            case 2 -> "HmacSHA1";
            case 4 -> "HmacSHA256";
            default -> throw new IllegalArgumentException("Unsupported authAlgorithmType: " + authAlgType);
        };
        try {
            Mac mac = Mac.getInstance(algorithm);
            mac.init(new SecretKeySpec(key, algorithm));
            return toHex(mac.doFinal(message));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }

    static String hmacHex(int authAlgType, String message, String key) {
        return hmacHex(authAlgType, message.getBytes(StandardCharsets.UTF_8), key.getBytes(StandardCharsets.UTF_8));
    }

    /** Legacy step-1 Auth_Ack(41): HMAC-SHA1(key=MD5("0.0.0.0").hexdigest(), msg=challenge). */
    static byte[] computeAuthAck(byte[] challenge) {
        String key = md5Hex("0.0.0.0");
        return hmacHex(2, challenge, key.getBytes(StandardCharsets.UTF_8)).getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * SafetyKeyDeal: concatenates remoteIp + remotePort + localIp + localPort, maps digits
     * '0'..'9' -> 'a'..'j' (+0x31), then returns 32-char lowercase hex MD5.
     */
    static String deriveAuthKey(String remoteIp, int remotePort, String localIp, int localPort) {
        String raw = remoteIp + remotePort + localIp + localPort;
        byte[] mapped = new byte[raw.length()];
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            mapped[i] = (byte) ((c >= '0' && c <= '9') ? (c + 0x31) : c);
        }
        return md5Hex(mapped);
    }

    /** Selects 16-byte AES key or IV slice from 32-char authKey: type 1 = [0..16), type 2 = [16..32). */
    static byte[] selectAesSlice(String authKey, int sliceType) {
        if (authKey == null || authKey.length() < 32) {
            throw new IllegalArgumentException("authKey too short");
        }
        String sub = sliceType == 1 ? authKey.substring(0, 16) : authKey.substring(16, 32);
        return sub.getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * FFmpeg AV_CRC_32_IEEE big-endian CRC32 (poly 0x04C11DB7, init 0xFFFFFFFF, no final XOR).
     * Verified against libaudiomirror-jni.so av_crc and live LX06 speaker packets.
     */
    static int avCrc32Ieee(byte[] data, int offset, int length) {
        int crc = 0xFFFFFFFF;
        for (int i = offset, end = offset + length; i < end; i++) {
            int idx = ((crc & 0xFF) ^ (data[i] & 0xFF)) & 0xFF;
            crc = AV_CRC_32_TABLE[idx] ^ (crc >>> 8);
        }
        return crc;
    }

    private static int[] buildAvCrc32IeeeTable() {
        int[] table = new int[256];
        for (int i = 0; i < 256; i++) {
            int c = i << 24;
            for (int j = 0; j < 8; j++) {
                c = (c << 1) ^ ((c & 0x80000000) != 0 ? 0x04C11DB7 : 0);
            }
            table[i] = Integer.reverseBytes(c);
        }
        return table;
    }

    /**
     * Stateful AES-128-CBC + AV_CRC_32_IEEE SafetyDataDeal codec matching Xiaomi's C++ implementation.
     * Uses key as initial IV for both directions (matching Xiaomi's SafetyDataDeal constructor) and
     * chains CBC IV across frames in each direction.
     */
    static final class SafetyCodec {
        private final boolean encrypted;
        private final int integrityType;
        private final SecretKeySpec keySpec;
        private final byte[] encIv = new byte[16];
        private final byte[] decIv = new byte[16];

        SafetyCodec(boolean encrypted, int integrityType, byte[] aesKey, byte[] aesIv, boolean useKeyAsIv) {
            this.encrypted = encrypted;
            this.integrityType = integrityType;
            byte[] key16 = new byte[16];
            System.arraycopy(aesKey, 0, key16, 0, Math.min(16, aesKey.length));
            this.keySpec = new SecretKeySpec(key16, "AES");
            byte[] ivSource = useKeyAsIv ? key16 : aesIv;
            System.arraycopy(ivSource, 0, encIv, 0, Math.min(16, ivSource.length));
            System.arraycopy(ivSource, 0, decIv, 0, Math.min(16, ivSource.length));
        }

        synchronized byte[] encrypt(byte[] plain) {
            byte[] src = plain == null ? new byte[0] : plain;
            int padLen = 16 - (src.length & 0x0F); // 1..16 zero bytes
            byte[] body;
            if (encrypted) {
                byte[] padded = new byte[src.length + padLen];
                System.arraycopy(src, 0, padded, 0, src.length);
                try {
                    Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
                    cipher.init(Cipher.ENCRYPT_MODE, keySpec, new IvParameterSpec(encIv));
                    body = cipher.doFinal(padded);
                    System.arraycopy(body, body.length - 16, encIv, 0, 16);
                } catch (GeneralSecurityException error) {
                    throw new IllegalStateException(error);
                }
            } else {
                padLen = 0;
                body = src;
            }
            int flags = (encrypted ? 0x80 : 0)
                    | (encrypted ? 0x40 : 0)
                    | (integrityType == 1 ? 0x20 : 0);
            ByteArrayOutputStream hdr = new ByteArrayOutputStream(16);
            hdr.write(1); // flag count
            hdr.write(flags);
            if (encrypted) hdr.write(padLen & 0xFF);
            if (integrityType == 1) {
                int crc = avCrc32Ieee(body, 0, body.length);
                writeIntBe(hdr, crc);
            }
            byte[] hdrBody = hdr.toByteArray();
            byte[] out = new byte[2 + hdrBody.length + body.length];
            out[0] = (byte) ((hdrBody.length >> 8) & 0xFF);
            out[1] = (byte) (hdrBody.length & 0xFF);
            System.arraycopy(hdrBody, 0, out, 2, hdrBody.length);
            System.arraycopy(body, 0, out, 2 + hdrBody.length, body.length);
            return out;
        }

        synchronized byte[] decrypt(byte[] wrapped) throws IOException {
            if (wrapped == null || wrapped.length < 4) {
                throw new IOException("Safety payload too short");
            }
            int hdrTailLen = ((wrapped[0] & 0xFF) << 8) | (wrapped[1] & 0xFF);
            int totalHdrLen = 2 + hdrTailLen;
            if (totalHdrLen > wrapped.length || totalHdrLen < 4) {
                throw new IOException("Invalid safety header length: " + hdrTailLen);
            }
            int pos = 2;
            int flagCount = wrapped[pos++] & 0xFF;
            int flags = flagCount > 0 && pos < totalHdrLen ? (wrapped[pos++] & 0xFF) : 0;
            // Skip any extra flag bytes beyond the first
            for (int i = 1; i < flagCount && pos < totalHdrLen; i++) pos++;
            boolean isEnc = (flags & 0x80) != 0;
            boolean hasPad = (flags & 0x40) != 0;
            boolean hasCrc = (flags & 0x20) != 0;
            int padLen = hasPad && pos < totalHdrLen ? (wrapped[pos++] & 0xFF) : 0;
            int expectedCrc = 0;
            if (hasCrc) {
                if (pos + 4 > totalHdrLen) throw new IOException("Truncated safety CRC");
                expectedCrc = readIntBe(wrapped, pos);
            }
            int bodyLen = wrapped.length - totalHdrLen;
            if (hasCrc) {
                int actualCrc = avCrc32Ieee(wrapped, totalHdrLen, bodyLen);
                if (actualCrc != expectedCrc) {
                    throw new IOException(String.format("Safety CRC mismatch: expected=0x%08x actual=0x%08x",
                            expectedCrc, actualCrc));
                }
            }
            if (!isEnc) {
                return Arrays.copyOfRange(wrapped, totalHdrLen, wrapped.length);
            }
            if (bodyLen == 0 || (bodyLen & 0x0F) != 0) {
                throw new IOException("Ciphertext not block-aligned: " + bodyLen);
            }
            byte[] cipherBytes = Arrays.copyOfRange(wrapped, totalHdrLen, wrapped.length);
            byte[] plain;
            try {
                Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, keySpec, new IvParameterSpec(decIv));
                plain = cipher.doFinal(cipherBytes);
                System.arraycopy(cipherBytes, cipherBytes.length - 16, decIv, 0, 16);
            } catch (GeneralSecurityException error) {
                throw new IOException("AES decrypt failed", error);
            }
            if (hasPad) {
                if (padLen > plain.length) throw new IOException("Invalid zero padding length: " + padLen);
                return Arrays.copyOf(plain, plain.length - padLen);
            }
            return plain;
        }
    }

    /** Packs a command frame: '$' + u16_be(cmd) + u16_be(seq) + u32_be(len) + payload. */
    static byte[] encodeFrame(int cmd, int seq, byte[] payload, SafetyCodec safety) {
        byte[] wire = safety != null ? safety.encrypt(payload) : (payload == null ? new byte[0] : payload);
        byte[] out = new byte[9 + wire.length];
        out[0] = FRAME_MAGIC;
        out[1] = (byte) ((cmd >> 8) & 0xFF);
        out[2] = (byte) (cmd & 0xFF);
        out[3] = (byte) ((seq >> 8) & 0xFF);
        out[4] = (byte) (seq & 0xFF);
        out[5] = (byte) ((wire.length >> 24) & 0xFF);
        out[6] = (byte) ((wire.length >> 16) & 0xFF);
        out[7] = (byte) ((wire.length >> 8) & 0xFF);
        out[8] = (byte) (wire.length & 0xFF);
        System.arraycopy(wire, 0, out, 9, wire.length);
        return out;
    }

    /** Reads one command frame from an InputStream and decrypts if safety is active. */
    static Frame readFrame(InputStream in, SafetyCodec safety) throws IOException {
        byte[] hdr = readExact(in, 9);
        if (hdr[0] != FRAME_MAGIC) {
            throw new IOException("Invalid MiPlay frame magic: 0x" + Integer.toHexString(hdr[0] & 0xFF));
        }
        int cmd = ((hdr[1] & 0xFF) << 8) | (hdr[2] & 0xFF);
        int seq = ((hdr[3] & 0xFF) << 8) | (hdr[4] & 0xFF);
        int len = readIntBe(hdr, 5);
        if (len < 0 || len > MAX_FRAME_BYTES) {
            throw new IOException("Invalid MiPlay frame length: " + len);
        }
        byte[] wire = len == 0 ? new byte[0] : readExact(in, len);
        byte[] payload = safety != null ? safety.decrypt(wire) : wire;
        return new Frame(cmd, seq, payload);
    }

    /** Packs OPackBuf data message: u8(keyLen) + key + u8(valType=30) + u32_be(len) + data. */
    static byte[] packOPack(int valType, byte[] data, boolean isAck) {
        byte[] key = (isAck ? "ack" : "cmd").getBytes(StandardCharsets.US_ASCII);
        byte[] body = data == null ? new byte[0] : data;
        byte[] out = new byte[1 + key.length + 1 + 4 + body.length];
        int p = 0;
        out[p++] = (byte) key.length;
        System.arraycopy(key, 0, out, p, key.length);
        p += key.length;
        out[p++] = (byte) (valType & 0xFF);
        out[p++] = (byte) ((body.length >> 24) & 0xFF);
        out[p++] = (byte) ((body.length >> 16) & 0xFF);
        out[p++] = (byte) ((body.length >> 8) & 0xFF);
        out[p++] = (byte) (body.length & 0xFF);
        System.arraycopy(body, 0, out, p, body.length);
        return out;
    }

    /** Parses OPackBuf data message produced by SafetyInfo/SafetyAuth. */
    static OPackEntry parseOPack(byte[] payload) throws IOException {
        if (payload == null || payload.length < 3) throw new IOException("OPackBuf too short");
        int keyLen = payload[0] & 0xFF;
        if (1 + keyLen + 1 > payload.length) throw new IOException("Truncated OPackBuf key");
        String key = new String(payload, 1, keyLen, StandardCharsets.UTF_8);
        int pos = 1 + keyLen;
        int valType = payload[pos++] & 0xFF;
        int dataLen;
        if (valType == 20 || valType == 21 || valType == 22 || valType == 30) {
            if (pos + 4 > payload.length) throw new IOException("Truncated OPackBuf u32 len");
            dataLen = readIntBe(payload, pos);
            pos += 4;
        } else if (valType == 12 || valType == 13 || valType == 14) {
            if (pos + 2 > payload.length) throw new IOException("Truncated OPackBuf u16 len");
            dataLen = ((payload[pos] & 0xFF) << 8) | (payload[pos + 1] & 0xFF);
            pos += 2;
        } else {
            dataLen = payload.length - pos;
        }
        if (dataLen < 0 || pos + dataLen > payload.length) {
            throw new IOException("Truncated OPackBuf data: " + dataLen);
        }
        return new OPackEntry(key, valType, Arrays.copyOfRange(payload, pos, pos + dataLen));
    }

    /**
     * Parses GetDeviceInfo_Ack(31): u8 status + u16_be totalLen + sequence of
     * (u8 keyLen, key, u8 type, u16/u32 valLen, valBytes).
     */
    static Map<String, String> parseDeviceInfo(byte[] payload) {
        Map<String, String> map = new LinkedHashMap<>();
        if (payload == null || payload.length < 3) return map;
        int pos = 3; // skip u8 status + u16_be bodyLen
        while (pos + 2 <= payload.length) {
            int keyLen = payload[pos++] & 0xFF;
            if (keyLen == 0 || pos + keyLen + 1 > payload.length) break;
            String key = new String(payload, pos, keyLen, StandardCharsets.UTF_8);
            pos += keyLen;
            int valType = payload[pos++] & 0xFF;
            int valLen;
            if (valType == 12 || valType == 13 || valType == 14) {
                if (pos + 2 > payload.length) break;
                valLen = ((payload[pos] & 0xFF) << 8) | (payload[pos + 1] & 0xFF);
                pos += 2;
            } else if (valType == 20 || valType == 21 || valType == 22 || valType == 30) {
                if (pos + 4 > payload.length) break;
                valLen = readIntBe(payload, pos);
                pos += 4;
            } else {
                // Scalar fallback (1 byte)
                if (pos + 1 > payload.length) break;
                map.put(key, Integer.toString(payload[pos++] & 0xFF));
                continue;
            }
            if (valLen < 0 || pos + valLen > payload.length) break;
            map.put(key, new String(payload, pos, valLen, StandardCharsets.UTF_8));
            pos += valLen;
        }
        return map;
    }

    /**
     * Parses Notify(34) payload matching CmdSource::onRecvNotify.
     * Buffer types (12..14, 20..22, 30) extract bytesValue; scalar types extract intValue
     * (int32_be for 4-byte volume/sync-volume/playRate or uint8 for 1-byte state/mode/keys).
     */
    static NotifyEvent parseNotify(byte[] payload) {
        if (payload == null || payload.length < 3) return null;
        int keyLen = payload[0] & 0xFF;
        if (1 + keyLen + 1 > payload.length) return null;
        String key = new String(payload, 1, keyLen, StandardCharsets.UTF_8);
        int pos = 1 + keyLen;
        int valType = payload[pos++] & 0xFF;
        if (valType == 20 || valType == 21 || valType == 22 || valType == 30) {
            if (pos + 4 > payload.length) return null;
            int len = readIntBe(payload, pos);
            pos += 4;
            if (len < 0 || pos + len > payload.length) return null;
            return new NotifyEvent(key, valType, 0, Arrays.copyOfRange(payload, pos, pos + len));
        }
        if (valType == 12 || valType == 13 || valType == 14) {
            if (pos + 2 > payload.length) return null;
            int len = ((payload[pos] & 0xFF) << 8) | (payload[pos + 1] & 0xFF);
            pos += 2;
            if (len < 0 || pos + len > payload.length) return null;
            return new NotifyEvent(key, valType, 0, Arrays.copyOfRange(payload, pos, pos + len));
        }
        int rem = payload.length - pos;
        int intVal = 0;
        if (("volume".equals(key) || "sync-volume".equals(key) || "playRate".equals(key)) && rem >= 4) {
            intVal = readIntBe(payload, pos);
        } else if (rem >= 1) {
            intVal = payload[pos] & 0xFF;
        }
        byte[] raw = rem > 0 ? Arrays.copyOfRange(payload, pos, payload.length) : new byte[0];
        return new NotifyEvent(key, valType, intVal, raw);
    }

    static byte[] int32Be(int value) {
        return new byte[]{
                (byte) ((value >> 24) & 0xFF),
                (byte) ((value >> 16) & 0xFF),
                (byte) ((value >> 8) & 0xFF),
                (byte) (value & 0xFF)
        };
    }

    static int readIntBe(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 24)
                | ((buf[off + 1] & 0xFF) << 16)
                | ((buf[off + 2] & 0xFF) << 8)
                | (buf[off + 3] & 0xFF);
    }

    private static void writeIntBe(ByteArrayOutputStream out, int value) {
        out.write((value >> 24) & 0xFF);
        out.write((value >> 16) & 0xFF);
        out.write((value >> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static byte[] readExact(InputStream in, int length) throws IOException {
        byte[] buf = new byte[length];
        int off = 0;
        while (off < length) {
            int n = in.read(buf, off, length - off);
            if (n < 0) throw new EOFException("MiPlay stream closed");
            off += n;
        }
        return buf;
    }

    static String toHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int b = bytes[i] & 0xFF;
            out[i * 2] = HEX[b >>> 4];
            out[i * 2 + 1] = HEX[b & 0x0F];
        }
        return new String(out);
    }

    /** Parses a flat JSON object of string/number values (used by SafetyInfo/SafetyAuth without Android stubs). */
    static Map<String, String> parseFlatJson(String json) throws IOException {
        Map<String, String> map = new LinkedHashMap<>();
        if (json == null) throw new IOException("Null JSON");
        int n = json.length(), i = 0;
        while (i < n && json.charAt(i) != '{') i++;
        if (i >= n) throw new IOException("Expected '{' in JSON");
        i++;
        while (i < n) {
            i = skipWs(json, i);
            if (i < n && json.charAt(i) == '}') return map;
            if (i >= n || json.charAt(i) != '"') throw new IOException("Expected JSON key at " + i);
            int[] next = {i};
            String key = readJsonString(json, next);
            i = skipWs(json, next[0]);
            if (i >= n || json.charAt(i) != ':') throw new IOException("Expected ':' at " + i);
            i = skipWs(json, i + 1);
            if (i >= n) throw new IOException("Truncated JSON value");
            String val;
            if (json.charAt(i) == '"') {
                next[0] = i;
                val = readJsonString(json, next);
                i = next[0];
            } else {
                int start = i;
                while (i < n && json.charAt(i) != ',' && json.charAt(i) != '}' && !Character.isWhitespace(json.charAt(i))) i++;
                val = json.substring(start, i);
            }
            map.put(key, val);
            i = skipWs(json, i);
            if (i < n && json.charAt(i) == ',') { i++; continue; }
            if (i < n && json.charAt(i) == '}') return map;
            throw new IOException("Unexpected JSON token at " + i);
        }
        throw new IOException("Unterminated JSON object");
    }

    static String escapeJson(String value) {
        if (value == null || value.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    private static int skipWs(String s, int i) {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        return i;
    }

    private static String readJsonString(String s, int[] pos) throws IOException {
        int i = pos[0] + 1; // skip opening '"'
        StringBuilder sb = new StringBuilder();
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') { pos[0] = i; return sb.toString(); }
            if (c == '\\' && i < s.length()) {
                char esc = s.charAt(i++);
                switch (esc) {
                    case '"', '\\', '/' -> sb.append(esc);
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (i + 4 > s.length()) throw new IOException("Bad unicode escape");
                        sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                    }
                    default -> sb.append(esc);
                }
            } else {
                sb.append(c);
            }
        }
        throw new IOException("Unterminated JSON string");
    }
}
