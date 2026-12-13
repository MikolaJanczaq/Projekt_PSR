package core.launcher.common.net;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Wire format and constants for UDP multicast LAN server discovery (F7).
 * <p>
 * Beacon payload: {@code PSR_LAUNCHER_SERVER_V1|host=<ip>|port=<tcpPort>|tokenRequired=<true|false>}
 * Probe payload:  {@code PSR_LAUNCHER_DISCOVER_V1}
 */
public final class DiscoveryProtocol {

    public static final String DEFAULT_MULTICAST_GROUP = "239.255.42.42";
    public static final int DEFAULT_MULTICAST_PORT = 54322;
    public static final long DEFAULT_BEACON_INTERVAL_MS = 2000L;
    public static final long DEFAULT_DISCOVERY_TIMEOUT_MS = 5000L;

    public static final String BEACON_PREFIX = "PSR_LAUNCHER_SERVER_V1";
    public static final String PROBE_PAYLOAD = "PSR_LAUNCHER_DISCOVER_V1";

    private DiscoveryProtocol() {
    }

    public record DiscoveredServer(String host, int port, boolean tokenRequired) {
    }

    public static byte[] encodeBeacon(String advertisedHost, int tcpPort, boolean tokenRequired) {
        String host = (advertisedHost == null || advertisedHost.isBlank()) ? "0.0.0.0" : advertisedHost.trim();
        String payload = BEACON_PREFIX
                + "|host=" + host
                + "|port=" + tcpPort
                + "|tokenRequired=" + tokenRequired;
        return payload.getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] encodeProbe() {
        return PROBE_PAYLOAD.getBytes(StandardCharsets.UTF_8);
    }

    public static boolean isProbe(String payload) {
        return payload != null && PROBE_PAYLOAD.equals(payload.trim());
    }

    public static Optional<DiscoveredServer> parseBeacon(String payload, InetAddress packetSource) {
        if (payload == null || !payload.startsWith(BEACON_PREFIX + "|")) {
            return Optional.empty();
        }
        String host = null;
        int port = -1;
        boolean tokenRequired = false;

        String[] parts = payload.trim().split("\\|");
        for (int i = 1; i < parts.length; i++) {
            int eq = parts[i].indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = parts[i].substring(0, eq).trim();
            String val = parts[i].substring(eq + 1).trim();
            switch (key) {
                case "host" -> host = val;
                case "port" -> {
                    try {
                        port = Integer.parseInt(val);
                    } catch (NumberFormatException ignored) {
                        return Optional.empty();
                    }
                }
                case "tokenRequired" -> tokenRequired = Boolean.parseBoolean(val);
                default -> {
                }
            }
        }

        if (port <= 0 || port > 65535) {
            return Optional.empty();
        }
        if (host == null || host.isBlank() || "0.0.0.0".equals(host) || "::".equals(host)) {
            if (packetSource != null) {
                host = packetSource.getHostAddress();
            } else {
                return Optional.empty();
            }
        }
        return Optional.of(new DiscoveredServer(host, port, tokenRequired));
    }
}
