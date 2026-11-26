package io.github.coloros.mihomebridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class MiHomeCardPolicyTest {
    @Test public void splitsControlIdIntoDeviceAndHome() {
        MiHomeCardPolicy.Target target = MiHomeCardPolicy.target("d:123456789.@@100000000001");
        assertEquals("d:123456789", target.deviceId());
        assertEquals("100000000001", target.homeId());
    }

    @Test public void keepsDotsInsideBluetoothAndZigbeeDids() {
        assertEquals("d:blt.3.1abcdef", MiHomeCardPolicy.target("d:blt.3.1abcdef.@@1").deviceId());
        assertEquals("d:lumi.158d0001", MiHomeCardPolicy.target("d:lumi.158d0001").deviceId());
        assertEquals("", MiHomeCardPolicy.target("d:lumi.158d0001").homeId());
    }

    @Test public void dropsMalformedHome() {
        assertEquals("", MiHomeCardPolicy.target("d:123.@@abc").homeId());
    }

    @Test public void rejectsScenesEmptyAndUnsafeIds() {
        assertNull(MiHomeCardPolicy.target(null));
        assertNull(MiHomeCardPolicy.target("mise:123"));
        assertNull(MiHomeCardPolicy.target("c:camera"));
        assertNull(MiHomeCardPolicy.target("d:"));
        assertNull(MiHomeCardPolicy.target("d:.@@123"));
        assertNull(MiHomeCardPolicy.target("d:12 3"));
        assertNull(MiHomeCardPolicy.target("d:a:b"));
    }
}
