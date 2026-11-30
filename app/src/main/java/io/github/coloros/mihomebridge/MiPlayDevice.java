package io.github.coloros.mihomebridge;

import java.util.Locale;
import java.util.Objects;

/** Immutable state snapshot of one discovered LAN XiaoAi speaker supporting MiPlay. */
final class MiPlayDevice {
    static final String ID_PREFIX = "miplay:";

    final String id;
    final String mac;
    final String mdnsName;
    final String miName;
    final String roomName;
    final String ip;
    final int port;
    final String deviceId;
    final String miotDid;
    final String accountId;
    final String model;
    final String idHash;
    final int volume;
    final boolean connected;
    final boolean connecting;
    final boolean probed;
    final long lastSeenMs;

    MiPlayDevice(String id, String mac, String mdnsName, String miName, String roomName,
                 String ip, int port, String deviceId, String miotDid, String accountId,
                 String model, String idHash, int volume, boolean connected, boolean connecting,
                 boolean probed, long lastSeenMs) {
        this.id = Objects.requireNonNull(id, "id");
        this.mac = nonNull(mac);
        this.mdnsName = nonNull(mdnsName);
        this.miName = nonNull(miName);
        this.roomName = nonNull(roomName);
        this.ip = nonNull(ip);
        this.port = port > 0 ? port : 8899;
        this.deviceId = nonNull(deviceId);
        this.miotDid = nonNull(miotDid);
        this.accountId = nonNull(accountId);
        this.model = nonNull(model);
        this.idHash = nonNull(idHash);
        this.volume = MiPlayPolicy.clampVolume(volume);
        this.connected = connected;
        this.connecting = connecting;
        this.probed = probed;
        this.lastSeenMs = lastSeenMs;
    }

    static boolean isMiPlayId(String id) {
        return id != null && id.startsWith(ID_PREFIX);
    }

    static String makeId(String mac, String deviceId, String ip) {
        String key = mac != null && !mac.isBlank() ? mac.toLowerCase(Locale.ROOT)
                : deviceId != null && !deviceId.isBlank() ? deviceId
                : nonNull(ip);
        return ID_PREFIX + key;
    }

    String displayName() {
        return MiPlayPolicy.displayName(miName, mdnsName, model);
    }

    String subtitle() {
        if (!roomName.isBlank()) return roomName;
        if (!model.isBlank()) return model;
        return "";
    }

    MiPlayDevice withEndpoint(String newIp, int newPort, String newMdnsName, String newDeviceId,
                              String newIdHash, long seenMs) {
        return new MiPlayDevice(
                id,
                mac,
                newMdnsName != null && !newMdnsName.isBlank() ? newMdnsName : mdnsName,
                miName,
                roomName,
                newIp != null && !newIp.isBlank() ? newIp : ip,
                newPort > 0 ? newPort : port,
                newDeviceId != null && !newDeviceId.isBlank() ? newDeviceId : deviceId,
                miotDid,
                accountId,
                model,
                newIdHash != null && !newIdHash.isBlank() ? newIdHash : idHash,
                volume,
                connected,
                connecting,
                probed,
                seenMs);
    }

    MiPlayDevice withDeviceInfo(String newMiName, String newRoomName, String newMiotDid,
                                String newAccountId, String newModel, String newDeviceId) {
        return new MiPlayDevice(
                id,
                mac,
                mdnsName,
                newMiName != null && !newMiName.isBlank() ? newMiName : miName,
                newRoomName != null && !newRoomName.isBlank() ? newRoomName : roomName,
                ip,
                port,
                newDeviceId != null && !newDeviceId.isBlank() ? newDeviceId : deviceId,
                newMiotDid != null && !newMiotDid.isBlank() ? newMiotDid : miotDid,
                newAccountId != null && !newAccountId.isBlank() ? newAccountId : accountId,
                newModel != null && !newModel.isBlank() ? newModel : model,
                idHash,
                volume,
                connected,
                connecting,
                true,
                lastSeenMs);
    }

    MiPlayDevice withVolume(int newVolume) {
        int clamped = MiPlayPolicy.clampVolume(newVolume);
        if (clamped == volume) return this;
        return new MiPlayDevice(id, mac, mdnsName, miName, roomName, ip, port, deviceId,
                miotDid, accountId, model, idHash, clamped, connected, connecting, probed, lastSeenMs);
    }

    MiPlayDevice withConnection(boolean newConnected, boolean newConnecting) {
        if (newConnected == connected && newConnecting == connecting) return this;
        return new MiPlayDevice(id, mac, mdnsName, miName, roomName, ip, port, deviceId,
                miotDid, accountId, model, idHash, volume, newConnected, newConnecting, probed, lastSeenMs);
    }

    private static String nonNull(String s) {
        return s == null ? "" : s.trim();
    }
}
