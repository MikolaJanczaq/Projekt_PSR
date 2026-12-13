package core.launcher.server.net;

import core.launcher.common.net.DiscoveryProtocol;
import core.launcher.common.util.AppLogger;
import core.launcher.server.ServerConfig;

import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * UDP multicast discovery beacon running on the coordinator server (F7).
 * Periodically broadcasts the server's LAN address and TCP port to the configured multicast
 * group and immediately replies to incoming agent discovery probes.
 */
public final class MulticastBeacon implements Closeable {

    private static final Logger LOG = AppLogger.getLogger(MulticastBeacon.class);

    private final ServerConfig config;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ScheduledExecutorService scheduler;

    private MulticastSocket socket;
    private InetAddress groupAddress;
    private byte[] beaconBytes;
    private Thread probeListenerThread;

    public MulticastBeacon(ServerConfig config) {
        this.config = config;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "server-multicast-beacon");
            t.setDaemon(true);
            return t;
        });
    }

    public boolean start() {
        if (!running.compareAndSet(false, true)) {
            return true;
        }
        try {
            this.groupAddress = InetAddress.getByName(config.discoveryGroup());
            String advertisedHost = resolveAdvertisedHost(config.bindHost());
            boolean tokenRequired = config.authToken() != null && !config.authToken().isBlank();
            this.beaconBytes = DiscoveryProtocol.encodeBeacon(advertisedHost, config.port(), tokenRequired);

            MulticastSocket ms = new MulticastSocket(config.discoveryPort());
            ms.setReuseAddress(true);
            ms.setTimeToLive(1);
            NetworkInterface nif = selectMulticastInterface();
            if (nif != null) {
                ms.joinGroup(new InetSocketAddress(groupAddress, config.discoveryPort()), nif);
            } else {
                ms.joinGroup(new InetSocketAddress(groupAddress, config.discoveryPort()), null);
            }
            this.socket = ms;

            this.probeListenerThread = new Thread(this::listenForProbes, "server-multicast-listener");
            this.probeListenerThread.setDaemon(true);
            this.probeListenerThread.start();

            scheduler.scheduleAtFixedRate(
                    this::sendBeaconSafely,
                    0L,
                    DiscoveryProtocol.DEFAULT_BEACON_INTERVAL_MS,
                    TimeUnit.MILLISECONDS
            );

            LOG.info(() -> String.format(
                    "UDP Multicast discovery beacon started on %s:%d (advertising %s:%d)",
                    config.discoveryGroup(),
                    config.discoveryPort(),
                    advertisedHost,
                    config.port()
            ));
            return true;
        } catch (IOException ex) {
            running.set(false);
            LOG.log(Level.WARNING,
                    "UDP Multicast discovery could not start on " + config.discoveryGroup() + ":"
                            + config.discoveryPort() + " (continuing without auto-discovery): " + ex.getMessage());
            closeQuietly();
            return false;
        }
    }

    private void sendBeaconSafely() {
        if (!running.get() || socket == null || socket.isClosed()) {
            return;
        }
        try {
            DatagramPacket packet = new DatagramPacket(
                    beaconBytes,
                    beaconBytes.length,
                    groupAddress,
                    config.discoveryPort()
            );
            socket.send(packet);
        } catch (IOException ex) {
            if (running.get()) {
                LOG.fine(() -> "Failed to send multicast beacon: " + ex.getMessage());
            }
        }
    }

    private void listenForProbes() {
        byte[] buf = new byte[512];
        while (running.get() && socket != null && !socket.isClosed()) {
            try {
                DatagramPacket incoming = new DatagramPacket(buf, buf.length);
                socket.receive(incoming);
                String payload = new String(
                        incoming.getData(),
                        incoming.getOffset(),
                        incoming.getLength(),
                        StandardCharsets.UTF_8
                );
                if (DiscoveryProtocol.isProbe(payload)) {
                    LOG.fine(() -> "Received UDP discovery probe from " + incoming.getSocketAddress());
                    // Reply both directly to the probing agent and to the multicast group
                    DatagramPacket directReply = new DatagramPacket(
                            beaconBytes,
                            beaconBytes.length,
                            incoming.getAddress(),
                            incoming.getPort()
                    );
                    socket.send(directReply);
                    sendBeaconSafely();
                }
            } catch (SocketException se) {
                if (running.get()) {
                    LOG.fine(() -> "Multicast listener socket closed: " + se.getMessage());
                }
                break;
            } catch (IOException ex) {
                if (running.get()) {
                    LOG.fine(() -> "Multicast listener I/O warning: " + ex.getMessage());
                }
            }
        }
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        scheduler.shutdownNow();
        closeQuietly();
        LOG.info("UDP Multicast discovery beacon stopped.");
    }

    private void closeQuietly() {
        if (socket != null) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static String resolveAdvertisedHost(String bindHost) {
        if (bindHost != null && !bindHost.isBlank()
                && !"0.0.0.0".equals(bindHost.trim())
                && !"::".equals(bindHost.trim())) {
            return bindHost.trim();
        }
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface nif = interfaces.nextElement();
                if (!nif.isUp() || nif.isLoopback() || nif.isVirtual()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (SocketException ignored) {
        }
        return "127.0.0.1";
    }

    static NetworkInterface selectMulticastInterface() {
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
