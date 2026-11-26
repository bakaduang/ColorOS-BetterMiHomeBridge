package io.github.coloros.mihomebridge;

/**
 * MiHome ships the HyperOS control-center card renderer ({@code MiJiaControlViewHostService}) on every platform.
 * It speaks the MiLink card-frame Messenger protocol; the codes and keys below are read from that library.
 */
final class MiHomeCardPolicy {
    static final String[] ACTIONS = {"com.miLink.card.frame.show.os4", "com.miLink.card.frame.show"};
    /** Host -> MiHome. */
    static final int CREATE = 1, HIDE = 2, HIDDEN = 4, BACK = 7;
    /** MiHome -> host. */
    static final int HIDE_REQUEST = 3, CONTENT_ERROR = 9, SURFACE = 8, READY = 12;
    /** MiHome -> host, added by this module: an activity the card wanted to start from the background. */
    static final int LAUNCH = 0x4D48;
    static final String DEVICE_INFO = "deviceInfo", HOST_TOKEN = "hostToken", CARD_ID = "mlCardId", SYSTEM_WINDOW = "keyCardIsSystemWindow";
    static final String PACKAGE = "surfacePackage", NEED_BACK = "needOnBackPress", INTENT = "intent";
    static final String CATEGORY = "mijia", DEVICE_TYPE = "mijia_iot";
    static final long CONNECT_TIMEOUT_MS = 6000, BACK_TIMEOUT_MS = 700;

    /** One MiHome device card: {@code d:<did>} plus the home the controls provider encoded after {@code .@@}. */
    record Target(String deviceId, String homeId) {}

    /** Controls provider ids are {@code d:<did>.@@<homeId>}; dids may themselves contain dots (blt.*, lumi.*). */
    static Target target(String controlId) {
        if (controlId == null || !controlId.startsWith("d:") || controlId.length() > 192) return null;
        String body = controlId.substring(2);
        int split = body.indexOf(".@@");
        String did = split < 0 ? body : body.substring(0, split), home = split < 0 ? "" : body.substring(split + 3);
        if (did.isEmpty()) return null;
        for (int i = 0; i < did.length(); i++) {
            char c = did.charAt(i);
            if (c <= ' ' || c == ':' || c == '/' || c > '~') return null;
        }
        for (int i = 0; i < home.length(); i++) if (home.charAt(i) < '0' || home.charAt(i) > '9') { home = ""; break; }
        return new Target("d:" + did, home);
    }

    private MiHomeCardPolicy() {}
}
