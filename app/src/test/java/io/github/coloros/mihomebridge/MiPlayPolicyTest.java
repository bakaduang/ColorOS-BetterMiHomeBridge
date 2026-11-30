package io.github.coloros.mihomebridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.Test;

public final class MiPlayPolicyTest {
    private static MiPlayDevice speaker(String id, String miName, String did, String acct,
                                        boolean probed, boolean connected, long seenMs) {
        return new MiPlayDevice(id, "02:00:00:12:34:56", "小爱音箱-1234", miName, "客厅",
                "192.168.50.39", 8899, "dev-1", did, acct, "LX06", "QUJD",
                50, connected, false, probed, seenMs);
    }

    @Test public void extractsMiotDidFromMiHomeControlId() {
        assertEquals("600000001", MiPlayPolicy.extractDidFromControlId("d:600000001.@@123456"));
        assertEquals("blt.3.abc", MiPlayPolicy.extractDidFromControlId("d:blt.3.abc"));
        assertNull(MiPlayPolicy.extractDidFromControlId("s:scene1"));
        assertNull(MiPlayPolicy.extractDidFromControlId(null));
    }

    @Test public void matchesSameAccountByAccountIdOrMiotDidAndInfersSiblingSpeakers() {
        MiPlayDevice livingRoom = speaker("miplay:aa", "客厅小爱", "600000001", "1234567890", true, false, 1000L);
        MiPlayDevice bedroom = speaker("miplay:bb", "卧室小爱", "999000111", "1234567890", true, false, 1000L);
        MiPlayDevice neighbor = speaker("miplay:cc", "邻居小爱", "888888888", "2222222222", true, false, 1000L);
        MiPlayDevice unprobed = speaker("miplay:dd", "", "", "", false, false, 1000L);

        // Even before MiHome Home relay runs, knowing just one speaker's DID in MiHomeSession
        // infers accountId="1234567890" and exposes both own speakers while hiding neighbor & unprobed.
        List<MiPlayDevice> visible = MiPlayPolicy.visibleDevices(
                List.of(neighbor, bedroom, unprobed, livingRoom),
                true, "", Set.of("600000001"), null, 2000L);
        assertEquals(2, visible.size());
        assertEquals("miplay:bb", visible.get(0).id); // "卧室小爱" sorts before "客厅小爱"
        assertEquals("miplay:aa", visible.get(1).id);

        // Direct accountId match with empty DID set
        assertTrue(MiPlayPolicy.matchesAccount(bedroom, true, "1234567890", Set.of()));
        assertFalse(MiPlayPolicy.matchesAccount(neighbor, true, "1234567890", Set.of()));
        assertFalse(MiPlayPolicy.matchesAccount(unprobed, true, "1234567890", Set.of()));

        // Same-account filter disabled shows all discovered LAN speakers
        List<MiPlayDevice> all = MiPlayPolicy.visibleDevices(
                List.of(neighbor, livingRoom, unprobed), false, "", Set.of(), null, 2000L);
        assertEquals(3, all.size());
    }

    @Test public void activeSpeakerStaysFirstAndSurvivesStaleness() {
        MiPlayDevice staleActive = speaker("miplay:aa", "小爱音箱Pro", "600000001", "1234567890", true, true, 1000L);
        MiPlayDevice staleIdle = speaker("miplay:bb", "旧音箱", "600000002", "1234567890", true, false, 1000L);
        MiPlayDevice freshIdle = speaker("miplay:cc", "AAA音箱", "600000003", "1234567890", true, false, 200_000L);

        List<MiPlayDevice> visible = MiPlayPolicy.visibleDevices(
                List.of(freshIdle, staleIdle, staleActive),
                true, "1234567890", Set.of(), "miplay:aa", 200_000L);
        assertEquals(2, visible.size());
        assertEquals("miplay:aa", visible.get(0).id); // connected speaker first
        assertEquals("miplay:cc", visible.get(1).id); // staleIdle evicted
    }

    @Test public void volumeDisplayNameAndSanitizeBounds() {
        assertEquals(0, MiPlayPolicy.clampVolume(-5));
        assertEquals(100, MiPlayPolicy.clampVolume(150));
        assertEquals(42, MiPlayPolicy.clampVolume(42));
        assertEquals("小爱音箱Pro", MiPlayPolicy.displayName("小爱音箱Pro", "小爱音箱-1234", "LX06"));
        assertEquals("小爱音箱-1234", MiPlayPolicy.displayName("", "小爱音箱-1234", "LX06"));
        assertEquals("LX06", MiPlayPolicy.displayName("", "", "LX06"));
        assertEquals("小爱音箱", MiPlayPolicy.displayName("", "", ""));
        assertEquals("1234567890", MiPlayPolicy.sanitizeAccountId(" 1234567890 "));
        assertEquals("", MiPlayPolicy.sanitizeAccountId("abc123"));
        assertTrue(MiPlayPolicy.isSwitchToSpeaker("miplay:02:00:00:12:34:56"));
        assertFalse(MiPlayPolicy.isSwitchToSpeaker("PHONE_SPEAKER"));
        assertTrue(MiPlayPolicy.shouldAutoReconnect(false, 0));
        assertFalse(MiPlayPolicy.shouldAutoReconnect(true, 0));
    }
}
