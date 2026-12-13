package core.launcher.common.net;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiscoveryProtocolTest {

    @Test
    void encodesAndParsesBeaconPayload() throws Exception {
        byte[] bytes = DiscoveryProtocol.encodeBeacon("192.168.1.10", 54321, true);
        String payload = new String(bytes, StandardCharsets.UTF_8);

        Optional<DiscoveryProtocol.DiscoveredServer> parsed =
                DiscoveryProtocol.parseBeacon(payload, InetAddress.getLoopbackAddress());
        assertTrue(parsed.isPresent());
        assertEquals("192.168.1.10", parsed.get().host());
        assertEquals(54321, parsed.get().port());
        assertTrue(parsed.get().tokenRequired());
    }

    @Test
    void fallsBackToPacketSourceAddressWhenHostIsWildcard() throws Exception {
        byte[] bytes = DiscoveryProtocol.encodeBeacon("0.0.0.0", 54321, false);
        String payload = new String(bytes, StandardCharsets.UTF_8);

        InetAddress source = InetAddress.getByName("192.168.0.55");
        Optional<DiscoveryProtocol.DiscoveredServer> parsed = DiscoveryProtocol.parseBeacon(payload, source);
        assertTrue(parsed.isPresent());
        assertEquals("192.168.0.55", parsed.get().host());
        assertEquals(54321, parsed.get().port());
        assertFalse(parsed.get().tokenRequired());
    }

    @Test
    void recognizesProbeAndRejectsInvalidBeacons() throws Exception {
        String probe = new String(DiscoveryProtocol.encodeProbe(), StandardCharsets.UTF_8);
        assertTrue(DiscoveryProtocol.isProbe(probe));
        assertFalse(DiscoveryProtocol.isProbe("RANDOM_PACKET"));

        assertTrue(DiscoveryProtocol.parseBeacon("GARBAGE", InetAddress.getLoopbackAddress()).isEmpty());
        assertTrue(DiscoveryProtocol.parseBeacon("PSR_LAUNCHER_SERVER_V1|host=1.2.3.4|port=bad",
                InetAddress.getLoopbackAddress()).isEmpty());
        assertTrue(DiscoveryProtocol.parseBeacon("PSR_LAUNCHER_SERVER_V1|host=1.2.3.4|port=70000",
                InetAddress.getLoopbackAddress()).isEmpty());
    }
}
