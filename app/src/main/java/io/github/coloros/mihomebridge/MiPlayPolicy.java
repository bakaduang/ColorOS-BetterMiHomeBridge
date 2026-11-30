package io.github.coloros.mihomebridge;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Pure-Java policy for MiPlay account matching, device freshness, volume bounds, and session transitions. */
final class MiPlayPolicy {
    static final long DEVICE_STALE_MS = 90_000L;
    static final int MAX_RECONNECT_ATTEMPTS = 2;
    static final int MIN_VOLUME = 0;
    static final int MAX_VOLUME = 100;

    enum State { IDLE, CONNECTING, CONNECTED, DISCONNECTING }

    static int clampVolume(int volume) {
        return Math.max(MIN_VOLUME, Math.min(MAX_VOLUME, volume));
    }

    static boolean isStale(long lastSeenMs, long nowMs) {
        return nowMs - lastSeenMs > DEVICE_STALE_MS;
    }

    static boolean shouldAutoReconnect(boolean userInitiated, int attempts) {
        return !userInitiated && attempts >= 0 && attempts < MAX_RECONNECT_ATTEMPTS;
    }

    static String displayName(String miName, String mdnsName, String model) {
        if (miName != null && !miName.isBlank()) return miName.trim();
        if (mdnsName != null && !mdnsName.isBlank()) return mdnsName.trim();
        if (model != null && !model.isBlank()) return model.trim();
        return "小爱音箱";
    }

    /** Extracts the raw MiOT device ID from a MiHome ControlsProviderService controlId ({@code d:<did>.@@<homeId>}). */
    static String extractDidFromControlId(String controlId) {
        MiHomeCardPolicy.Target target = MiHomeCardPolicy.target(controlId);
        if (target == null) return null;
        String id = target.deviceId();
        return id.startsWith("d:") && id.length() > 2 ? id.substring(2) : null;
    }

    /**
     * Checks whether a discovered speaker belongs to the user's MiHome account.
     * Uses only non-secret numeric account IDs and MiOT device IDs (never reads credentials/tokens).
     */
    static boolean matchesAccount(MiPlayDevice device, boolean requireSameAccount,
                                  String userAccountId, Set<String> knownDids) {
        if (device == null) return false;
        if (!requireSameAccount) return true;
        if (!device.probed) return false;
        if (userAccountId != null && !userAccountId.isBlank()
                && !device.accountId.isBlank()
                && userAccountId.trim().equals(device.accountId)) {
            return true;
        }
        return knownDids != null && !knownDids.isEmpty()
                && !device.miotDid.isBlank()
                && knownDids.contains(device.miotDid);
    }

    /**
     * If the user's MiHome numeric account ID has not been relayed from MiHome yet, but one of the
     * discovered LAN speakers has a {@code miotDid} that matches the user's known MiHome DIDs,
     * infer the user's numeric {@code accountId} from that speaker so sibling same-account speakers
     * on the LAN also match immediately.
     */
    static String inferAccountId(String currentAccountId, Collection<MiPlayDevice> devices, Set<String> knownDids) {
        if (currentAccountId != null && !currentAccountId.isBlank()) return currentAccountId.trim();
        if (devices == null || knownDids == null || knownDids.isEmpty()) return "";
        for (MiPlayDevice device : devices) {
            if (device != null && device.probed && !device.miotDid.isBlank()
                    && !device.accountId.isBlank() && knownDids.contains(device.miotDid)) {
                return device.accountId;
            }
        }
        return "";
    }

    /** Filters and deterministically sorts visible speakers (connected/connecting first, then display name). */
    static List<MiPlayDevice> visibleDevices(Collection<MiPlayDevice> discovered, boolean requireSameAccount,
                                             String userAccountId, Set<String> knownDids,
                                             String activeSpeakerId, long nowMs) {
        if (discovered == null || discovered.isEmpty()) return List.of();
        String effectiveAccount = inferAccountId(userAccountId, discovered, knownDids);
        List<MiPlayDevice> out = new ArrayList<>();
        for (MiPlayDevice device : discovered) {
            if (device == null) continue;
            boolean isActive = activeSpeakerId != null && activeSpeakerId.equals(device.id);
            if (!isActive && isStale(device.lastSeenMs, nowMs)) continue;
            if (!isActive && !matchesAccount(device, requireSameAccount, effectiveAccount, knownDids)) continue;
            out.add(device);
        }
        out.sort(Comparator
                .comparing((MiPlayDevice d) -> !(d.connected || d.connecting))
                .thenComparing(d -> d.displayName().toLowerCase(java.util.Locale.ROOT))
                .thenComparing(d -> d.id));
        return out;
    }

    static Set<String> extractDids(Collection<String> controlIds) {
        Set<String> result = new LinkedHashSet<>();
        if (controlIds == null) return result;
        for (String id : controlIds) {
            String did = extractDidFromControlId(id);
            if (did != null && !did.isBlank()) result.add(did);
        }
        return result;
    }

    /** Validates a numeric Xiaomi account ID string (digits only, reasonable length). */
    static String sanitizeAccountId(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 32) return "";
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < '0' || c > '9') return "";
        }
        return trimmed;
    }

    /** Returns true when tapping targetId should start or switch MiPlay, false when it should stop MiPlay and let native routing run. */
    static boolean isSwitchToSpeaker(String targetId) {
        return MiPlayDevice.isMiPlayId(targetId);
    }

    private MiPlayPolicy() {}
}
