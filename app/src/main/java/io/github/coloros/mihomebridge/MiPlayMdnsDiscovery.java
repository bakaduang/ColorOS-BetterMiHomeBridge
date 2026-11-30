package io.github.coloros.mihomebridge;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java mDNS discovery for Xiaomi MiPlay LAN speakers ({@code _mi-connect._udp.local}).
 * Wire parsing and query building are static and free of Android dependencies for JVM testing.
 */
final class MiPlayMdnsDiscovery {
    static final String SERVICE = "_mi-connect._udp.local";
    static final String MDNS_GROUP = "224.0.0.251";
    static final int MDNS_PORT = 5353;
    static final int DEFAULT_CMD_PORT = 8899;
    private static final Pattern DEVICE_ID_PATTERN = Pattern.compile("\"device_id\"\\s*:\\s*\"([^\"]+)\"");

    record DiscoveredEndpoint(String ip, int cmdPort, String mac, String mdnsName, String deviceId,
                              String modelHint, String idHash, int deviceType, String apps) {}

    /** Builds a DNS PTR query for {@code serviceName} with the QU (unicast reply) bit set. */
    static byte[] buildPtrQuery(String serviceName, boolean requestUnicast) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        // Header: ID=0, Flags=0, QDCOUNT=1, AN=0, NS=0, AR=0
        out.write(0); out.write(0);
        out.write(0); out.write(0);
        out.write(0); out.write(1);
        out.write(0); out.write(0);
        out.write(0); out.write(0);
        out.write(0); out.write(0);
        for (String label : serviceName.split("\\.")) {
            if (label.isEmpty()) continue;
            byte[] bytes = label.getBytes(StandardCharsets.UTF_8);
            out.write(bytes.length & 0xFF);
            out.write(bytes, 0, bytes.length);
        }
        out.write(0);
        // QTYPE = PTR (12)
        out.write(0); out.write(12);
        // QCLASS = IN (1) | QU (0x8000 if requested)
        out.write(requestUnicast ? 0x80 : 0x00);
        out.write(0x01);
        return out.toByteArray();
    }

    /**
     * Parses a single mDNS response packet and returns a {@link DiscoveredEndpoint} if it
     * advertises a MiPlay-capable speaker ({@code apps} contains {@code 5} or {@code dev == 4}
     * with {@code appsData}). Returns {@code null} for unrelated mDNS packets.
     */
    static DiscoveredEndpoint parseResponse(byte[] packet, int length, String sourceIp) {
        if (packet == null || length < 12) return null;
        int flags = u16(packet, 2);
        if ((flags & 0x8000) == 0) return null; // Not a DNS response
        int qdCount = u16(packet, 4);
        int anCount = u16(packet, 6);
        int nsCount = u16(packet, 8);
        int arCount = u16(packet, 10);
        int pos = 12;

        // Skip questions
        for (int i = 0; i < qdCount; i++) {
            NameRead nr = readName(packet, pos, length);
            if (nr == null || nr.nextPos + 4 > length) return null;
            pos = nr.nextPos + 4;
        }

        boolean isMiConnect = false;
        String ptrInstance = "";
        String srvTarget = "";
        String aRecordIp = "";
        Map<String, String> txt = new LinkedHashMap<>();

        int totalRr = anCount + nsCount + arCount;
        for (int i = 0; i < totalRr; i++) {
            NameRead nr = readName(packet, pos, length);
            if (nr == null || nr.nextPos + 10 > length) break;
            int rType = u16(packet, nr.nextPos);
            int rdLen = u16(packet, nr.nextPos + 8);
            int rDataPos = nr.nextPos + 10;
            if (rDataPos + rdLen > length) break;

            String ownerLower = nr.name.toLowerCase(Locale.ROOT);
            if (ownerLower.contains("_mi-connect._udp")) isMiConnect = true;

            if (rType == 12) { // PTR
                NameRead target = readName(packet, rDataPos, length);
                if (target != null && ownerLower.contains("_mi-connect._udp")) {
                    isMiConnect = true;
                    ptrInstance = target.name;
                }
            } else if (rType == 33 && rdLen >= 6) { // SRV
                NameRead target = readName(packet, rDataPos + 6, length);
                if (target != null) srvTarget = target.name;
            } else if (rType == 1 && rdLen == 4) { // A
                aRecordIp = (packet[rDataPos] & 0xFF) + "."
                        + (packet[rDataPos + 1] & 0xFF) + "."
                        + (packet[rDataPos + 2] & 0xFF) + "."
                        + (packet[rDataPos + 3] & 0xFF);
            } else if (rType == 16) { // TXT
                parseTxtRecords(packet, rDataPos, rDataPos + rdLen, txt);
            }
            pos = rDataPos + rdLen;
        }

        if (!isMiConnect && !txt.containsKey("appsData") && !txt.containsKey("apps")) return null;
        String apps = txt.getOrDefault("apps", "");
        int devType = parseInt(txt.get("dev"), 0);
        boolean supportsMiPlayAudio = apps.contains("5") || devType == 4;
        if (!supportsMiPlayAudio) return null;

        int cmdPort = DEFAULT_CMD_PORT;
        String mac = "";
        String deviceId = "";
        String appsDataB64 = txt.get("appsData");
        if (appsDataB64 != null && !appsDataB64.isEmpty()) {
            AppsData parsed = parseAppsData(appsDataB64);
            if (parsed != null) {
                if (parsed.port > 0) cmdPort = parsed.port;
                if (!parsed.mac.isEmpty()) mac = parsed.mac;
                if (!parsed.deviceId.isEmpty()) deviceId = parsed.deviceId;
            }
        }

        String ip = !aRecordIp.isEmpty() ? aRecordIp : (sourceIp != null ? sourceIp : "");
        if (ip.isEmpty()) return null;

        String name = txt.getOrDefault("name", "");
        if (name.isEmpty() && !ptrInstance.isEmpty()) {
            int dot = ptrInstance.indexOf('.');
            name = dot > 0 ? ptrInstance.substring(0, dot) : ptrInstance;
        }
        String modelHint = "";
        if (!srvTarget.isEmpty()) {
            int dot = srvTarget.indexOf('.');
            modelHint = dot > 0 ? srvTarget.substring(0, dot) : srvTarget;
        }
        String idHash = txt.getOrDefault("idHash", "");
        return new DiscoveredEndpoint(ip, cmdPort, mac, name, deviceId, modelHint, idHash, devType, apps);
    }

    record AppsData(int port, String mac, String deviceId) {}

    /**
     * Decodes base64 {@code appsData} from LX06 / XiaoAi mDNS TXT record:
     * byte[0]=0x81, byte[1..2]=len, byte[3..4]=flags, byte[5..6]=u16_be(cmdPort),
     * byte[7..12]=6-byte Wi-Fi MAC, followed by optional JSON containing {@code "device_id"}.
     */
    static AppsData parseAppsData(String base64Text) {
        try {
            String normalized = base64Text.trim().replace('-', '+').replace('_', '/');
            int rem = normalized.length() & 3;
            if (rem != 0) normalized += "====".substring(rem);
            byte[] raw = Base64.getDecoder().decode(normalized);
            int port = DEFAULT_CMD_PORT;
            String mac = "";
            if (raw.length >= 13 && (raw[0] & 0xFF) == 0x81) {
                int candidatePort = u16(raw, 5);
                if (candidatePort >= 1024 && candidatePort <= 65535) port = candidatePort;
                boolean nonZeroMac = false;
                for (int i = 7; i < 13; i++) {
                    if (raw[i] != 0) { nonZeroMac = true; break; }
                }
                if (nonZeroMac) {
                    mac = String.format(Locale.ROOT, "%02x:%02x:%02x:%02x:%02x:%02x",
                            raw[7] & 0xFF, raw[8] & 0xFF, raw[9] & 0xFF,
                            raw[10] & 0xFF, raw[11] & 0xFF, raw[12] & 0xFF);
                }
            }
            String deviceId = "";
            int jsonStart = indexOfByte(raw, (byte) '{');
            if (jsonStart >= 0) {
                String json = new String(raw, jsonStart, raw.length - jsonStart, StandardCharsets.UTF_8);
                Matcher m = DEVICE_ID_PATTERN.matcher(json);
                if (m.find()) deviceId = m.group(1);
            }
            return new AppsData(port, mac, deviceId);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static void parseTxtRecords(byte[] packet, int start, int end, Map<String, String> out) {
        int p = start;
        while (p < end) {
            int entryLen = packet[p++] & 0xFF;
            if (entryLen == 0 || p + entryLen > end) break;
            String entry = new String(packet, p, entryLen, StandardCharsets.UTF_8);
            p += entryLen;
            int eq = entry.indexOf('=');
            if (eq > 0) {
                out.put(entry.substring(0, eq), entry.substring(eq + 1));
            }
        }
    }

    private record NameRead(String name, int nextPos) {}

    private static NameRead readName(byte[] packet, int start, int length) {
        StringBuilder sb = new StringBuilder();
        int pos = start;
        int nextPos = -1;
        int jumps = 0;
        while (pos < length) {
            int len = packet[pos] & 0xFF;
            if (len == 0) {
                if (nextPos < 0) nextPos = pos + 1;
                return new NameRead(sb.toString(), nextPos);
            }
            if ((len & 0xC0) == 0xC0) {
                if (pos + 1 >= length || ++jumps > 16) return null;
                int ptr = ((len & 0x3F) << 8) | (packet[pos + 1] & 0xFF);
                if (ptr >= length) return null;
                if (nextPos < 0) nextPos = pos + 2;
                pos = ptr;
                continue;
            }
            pos++;
            if (pos + len > length) return null;
            if (sb.length() > 0) sb.append('.');
            sb.append(new String(packet, pos, len, StandardCharsets.UTF_8));
            pos += len;
        }
        return null;
    }

    private static int u16(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 8) | (buf[off + 1] & 0xFF);
    }

    private static int indexOfByte(byte[] buf, byte target) {
        for (int i = 0; i < buf.length; i++) if (buf[i] == target) return i;
        return -1;
    }

    private static int parseInt(String s, int fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) { return fallback; }
    }

    /** Active LAN mDNS scanner running silently on background daemon threads inside SystemUI. */
    static final class Scanner {
        private final Context context;
        private final Consumer<DiscoveredEndpoint> onFound;
        private final BiConsumer<String, Throwable> failure;
        private final AtomicBoolean running = new AtomicBoolean();
        private volatile DatagramSocket unicastSocket;
        private volatile MulticastSocket multicastSocket;
        private volatile WifiManager.MulticastLock multicastLock;
        private Thread unicastThread;
        private Thread multicastThread;

        Scanner(Context context, Consumer<DiscoveredEndpoint> onFound, BiConsumer<String, Throwable> failure) {
            this.context = context;
            this.onFound = onFound;
            this.failure = failure;
        }

        synchronized void start() {
            if (!running.compareAndSet(false, true)) return;
            try {
                WifiManager wm = context.getSystemService(WifiManager.class);
                if (wm != null) {
                    multicastLock = wm.createMulticastLock("MiPlayMdns");
                    multicastLock.setReferenceCounted(false);
                    multicastLock.acquire();
                }
            } catch (RuntimeException ignored) {
            }
            unicastThread = new Thread(this::runUnicastLoop, "MiPlayMdns-Q");
            unicastThread.setDaemon(true);
            unicastThread.start();
            multicastThread = new Thread(this::runMulticastLoop, "MiPlayMdns-M");
            multicastThread.setDaemon(true);
            multicastThread.start();
        }

        void sendQueryNow() {
            DatagramSocket sock = unicastSocket;
            if (sock != null && !sock.isClosed()) {
                Thread t = new Thread(() -> sendQuery(sock), "MiPlayMdns-Probe");
                t.setDaemon(true);
                t.start();
            }
        }

        synchronized void stop() {
            if (!running.compareAndSet(true, false)) return;
            closeQuietly(unicastSocket);
            closeQuietly(multicastSocket);
            unicastSocket = null;
            multicastSocket = null;
            WifiManager.MulticastLock lock = multicastLock;
            multicastLock = null;
            if (lock != null) {
                try { if (lock.isHeld()) lock.release(); } catch (RuntimeException ignored) {}
            }
        }

        boolean isRunning() { return running.get(); }

        private void runUnicastLoop() {
            try (MulticastSocket sock = new MulticastSocket(0)) {
                unicastSocket = sock;
                bindToWifi(sock);
                sock.setTimeToLive(255);
                sock.setSoTimeout(1500);
                sendQuery(sock);
                long lastQuery = System.currentTimeMillis();
                byte[] buf = new byte[4096];
                while (running.get()) {
                    long now = System.currentTimeMillis();
                    if (now - lastQuery >= 5000) {
                        sendQuery(sock);
                        lastQuery = now;
                    }
                    try {
                        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                        sock.receive(pkt);
                        handlePacket(pkt);
                    } catch (SocketTimeoutException ignored) {
                    }
                }
            } catch (IOException error) {
                if (running.get()) failure.accept("MiPlay mDNS query socket stopped", error);
            } finally {
                unicastSocket = null;
            }
        }

        private void runMulticastLoop() {
            try {
                MulticastSocket sock = new MulticastSocket(null);
                sock.setReuseAddress(true);
                sock.bind(new InetSocketAddress(MDNS_PORT));
                bindToWifi(sock);
                InetAddress group = InetAddress.getByName(MDNS_GROUP);
                NetworkInterface wifiIf = findWifiInterface();
                if (wifiIf != null) {
                    sock.joinGroup(new InetSocketAddress(group, MDNS_PORT), wifiIf);
                } else {
                    sock.joinGroup(group);
                }
                sock.setSoTimeout(2000);
                multicastSocket = sock;
                byte[] buf = new byte[4096];
                while (running.get()) {
                    try {
                        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                        sock.receive(pkt);
                        handlePacket(pkt);
                    } catch (SocketTimeoutException ignored) {
                    }
                }
                try {
                    if (wifiIf != null) sock.leaveGroup(new InetSocketAddress(group, MDNS_PORT), wifiIf);
                    else sock.leaveGroup(group);
                } catch (IOException ignored) {}
                sock.close();
            } catch (IOException ignored) {
                // Best-effort multicast listener; QU unicast socket handles discovery silently.
            } finally {
                multicastSocket = null;
            }
        }

        @android.annotation.SuppressLint("MissingPermission")
        private void bindToWifi(MulticastSocket sock) {
            try {
                ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
                if (cm != null) {
                    for (Network net : cm.getAllNetworks()) {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                            net.bindSocket(sock);
                            break;
                        }
                    }
                }
                NetworkInterface wifiIf = findWifiInterface();
                if (wifiIf != null) sock.setNetworkInterface(wifiIf);
            } catch (IOException | RuntimeException ignored) {
            }
        }

        private static NetworkInterface findWifiInterface() {
            try {
                Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
                while (ifs != null && ifs.hasMoreElements()) {
                    NetworkInterface nif = ifs.nextElement();
                    if (!nif.isUp() || nif.isLoopback() || !nif.supportsMulticast()) continue;
                    String name = nif.getName();
                    if (name != null && name.startsWith("wlan")) return nif;
                }
            } catch (IOException ignored) {
            }
            return null;
        }

        private void sendQuery(DatagramSocket sock) {
            try {
                InetAddress group = InetAddress.getByName(MDNS_GROUP);
                byte[] query = buildPtrQuery(SERVICE, true);
                sock.send(new DatagramPacket(query, query.length, group, MDNS_PORT));
            } catch (IOException error) {
                if (running.get()) failure.accept("MiPlay mDNS query send failed", error);
            }
        }

        private void handlePacket(DatagramPacket pkt) {
            String srcIp = pkt.getAddress() == null ? "" : pkt.getAddress().getHostAddress();
            DiscoveredEndpoint endpoint = parseResponse(pkt.getData(), pkt.getLength(), srcIp);
            if (endpoint != null) {
                try { onFound.accept(endpoint); }
                catch (RuntimeException error) { failure.accept("MiPlay mDNS callback failed", error); }
            }
        }

        private static void closeQuietly(DatagramSocket s) {
            if (s != null) {
                try { s.close(); } catch (RuntimeException ignored) {}
            }
        }
    }
}
