package core.launcher.agent.net;

import core.launcher.common.net.DiscoveryProtocol;
import core.launcher.common.util.AppLogger;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * UDP multicast client that automatically discovers a coordinator server on the local network (F7).
 */
public final class MulticastDiscoveryClient {

    private static final Logger LOG = AppLogger.getLogger(MulticastDiscoveryClient.class);

    private MulticastDiscoveryClient() {
    }

    /**
     * Joins the specified multicast group, sends a discovery probe, and waits up to {@code timeoutMs}
     * for a server beacon packet.
     */
    public static Optional<DiscoveryProtocol.DiscoveredServer> discover(
            String multicastGroup,
            int multicastPort,
            long timeoutMs
    ) {
        long deadline = System.currentTimeMillis() + Math.max(500L, timeoutMs);
        LOG.info(() -> String.format(
                "Searching for PSR Launcher Server via UDP multicast %s:%d (timeout=%dms)...",
                multicastGroup,
                multicastPort,
                timeoutMs
        ));

        try (MulticastSocket socket = new MulticastSocket(multicastPort)) {
            socket.setReuseAddress(true);
            InetAddress group = InetAddress.getByName(multicastGroup);
            NetworkInterface nif = selectMulticastInterface();
            InetSocketAddress groupSocketAddr = new InetSocketAddress(group, multicastPort);
            socket.joinGroup(groupSocketAddr, nif);

            try {
                // Send an immediate probe so any active server replies right away
                byte[] probe = DiscoveryProtocol.encodeProbe();
                socket.send(new DatagramPacket(probe, probe.length, group, multicastPort));

                byte[] buf = new byte[512];
                while (true) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {
                        LOG.warning("UDP multicast discovery timed out without finding a server.");
                        return Optional.empty();
                    }
                    socket.setSoTimeout((int) Math.min(remaining, 1000L));
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    try {
                        socket.receive(packet);
                    } catch (SocketTimeoutException ste) {
                        // Re-send probe once per second until deadline
                        socket.send(new DatagramPacket(probe, probe.length, group, multicastPort));
                        continue;
                    }

                    String payload = new String(
                            packet.getData(),
                            packet.getOffset(),
                            packet.getLength(),
                            StandardCharsets.UTF_8
                    );
                    Optional<DiscoveryProtocol.DiscoveredServer> parsed =
                            DiscoveryProtocol.parseBeacon(payload, packet.getAddress());
                    if (parsed.isPresent()) {
                        DiscoveryProtocol.DiscoveredServer server = parsed.get();
                        LOG.info(() -> String.format(
                                "Discovered PSR Launcher Server at %s:%d (tokenRequired=%s)",
                                server.host(),
                                server.port(),
                                server.tokenRequired()
                        ));
                        return parsed;
                    }
                }
            } finally {
                try {
                    socket.leaveGroup(groupSocketAddr, nif);
                } catch (IOException ignored) {
                }
            }
        } catch (IOException ex) {
            LOG.warning(() -> "UDP multicast discovery failed: " + ex.getMessage());
            return Optional.empty();
        }
    }

    private static NetworkInterface selectMulticastInterface() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            NetworkInterface loopbackFallback = null;
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface nif = interfaces.nextElement();
                if (!nif.isUp() || !nif.supportsMulticast()) {
                    continue;
                }
                if (nif.isLoopback()) {
                    loopbackFallback = nif;
                    continue;
                }
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLinkLocalAddress()) {
                        return nif;
                    }
                }
            }
            return loopbackFallback;
        } catch (SocketException ignored) {
            return null;
        }
    }
}
