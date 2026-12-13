package core.launcher.common.net;

import core.launcher.common.model.NodeInfo;
import core.launcher.common.model.TaskResult;
import core.launcher.common.model.TaskSpec;
import core.launcher.common.model.TaskStatus;
import core.launcher.common.protocol.CancelTaskMessage;
import core.launcher.common.protocol.DisconnectMessage;
import core.launcher.common.protocol.ErrorMessage;
import core.launcher.common.protocol.HeartbeatMessage;
import core.launcher.common.protocol.Message;
import core.launcher.common.protocol.RegisterAckMessage;
import core.launcher.common.protocol.RegisterMessage;
import core.launcher.common.protocol.RunTaskMessage;
import core.launcher.common.protocol.TaskFinishedMessage;
import core.launcher.common.util.LamportClock;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TcpConnectionTest {

    @Test
    void bidirectionalProtocolRoundTripOverTcp() throws Exception {
        BlockingQueue<Message> serverReceived = new LinkedBlockingQueue<>();
        BlockingQueue<Message> clientReceived = new LinkedBlockingQueue<>();
        CountDownLatch serverDisconnected = new CountDownLatch(1);

        try (ServerSocket serverSocket = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            int port = serverSocket.getLocalPort();
            TcpConnection[] serverConnHolder = new TcpConnection[1];
            CountDownLatch acceptedLatch = new CountDownLatch(1);

            Thread acceptThread = new Thread(() -> {
                try {
                    Socket s = serverSocket.accept();
                    TcpConnection conn = new TcpConnection(s, new ConnectionListener() {
                        @Override
                        public void onMessage(TcpConnection connection, Message message) {
                            serverReceived.offer(message);
                        }

                        @Override
                        public void onDisconnected(TcpConnection connection, Throwable cause) {
                            serverDisconnected.countDown();
                        }
                    });
                    serverConnHolder[0] = conn;
                    conn.start("test-server");
                    acceptedLatch.countDown();
                } catch (Exception ignored) {
                }
            });
            acceptThread.start();

            Socket clientSocket = new Socket(InetAddress.getLoopbackAddress(), port);
            TcpConnection clientConn = new TcpConnection(clientSocket, new ConnectionListener() {
                @Override
                public void onMessage(TcpConnection connection, Message message) {
                    clientReceived.offer(message);
                }

                @Override
                public void onDisconnected(TcpConnection connection, Throwable cause) {
                }
            });
            clientConn.start("test-client");

            assertTrue(acceptedLatch.await(5, TimeUnit.SECONDS), "Server should accept client socket");
            TcpConnection serverConn = serverConnHolder[0];
            assertNotNull(serverConn);

            try {
                NodeInfo info = new NodeInfo("node-1", "host-a", "127.0.0.1", "Windows 11", 8, 4, "1.0.0");
                assertTrue(clientConn.send(RegisterMessage.create(info, "secret", 1L)));
                Message m1 = serverReceived.poll(5, TimeUnit.SECONDS);
                RegisterMessage reg = assertInstanceOf(RegisterMessage.class, m1);
                assertEquals("node-1", reg.nodeId());
                assertEquals("secret", reg.authToken());
                assertEquals(4, reg.nodeInfo().maxConcurrentTasks());

                assertTrue(serverConn.send(RegisterAckMessage.create("node-1", 1L, 3000L, 2L)));
                RegisterAckMessage ack = assertInstanceOf(RegisterAckMessage.class,
                        clientReceived.poll(5, TimeUnit.SECONDS));
                assertEquals(1L, ack.sessionEpoch());
                assertEquals(3000L, ack.heartbeatIntervalMs());

                TaskSpec spec = new TaskSpec("task-1", "job-1", "echo", List.of("hi"), true, null,
                        Map.of("K", "V"), 5000L, 65536);
                assertTrue(serverConn.send(RunTaskMessage.create("node-1", 1L, spec, 3L)));
                RunTaskMessage run = assertInstanceOf(RunTaskMessage.class,
                        clientReceived.poll(5, TimeUnit.SECONDS));
                assertEquals("task-1", run.taskSpec().taskId());
                assertEquals("V", run.taskSpec().env().get("K"));

                TaskResult result = new TaskResult("task-1", "node-1", TaskStatus.COMPLETED, 0,
                        "hi\n", "", false, 100L, 150L, null);
                assertTrue(clientConn.send(TaskFinishedMessage.create("node-1", 1L, result, 4L)));
                TaskFinishedMessage fin = assertInstanceOf(TaskFinishedMessage.class,
                        serverReceived.poll(5, TimeUnit.SECONDS));
                assertEquals(TaskStatus.COMPLETED, fin.result().status());
                assertEquals("hi\n", fin.result().stdout());

                assertTrue(serverConn.send(CancelTaskMessage.create("node-1", 1L, "task-1", "stop", 5L)));
                assertInstanceOf(CancelTaskMessage.class, clientReceived.poll(5, TimeUnit.SECONDS));

                assertTrue(serverConn.send(ErrorMessage.create("node-1", 1L, "ERR", "details", null, 6L)));
                assertInstanceOf(ErrorMessage.class, clientReceived.poll(5, TimeUnit.SECONDS));

                assertTrue(clientConn.send(DisconnectMessage.create("node-1", 1L, "bye", 7L)));
                assertInstanceOf(DisconnectMessage.class, serverReceived.poll(5, TimeUnit.SECONDS));
            } finally {
                clientConn.close();
                assertTrue(serverDisconnected.await(5, TimeUnit.SECONDS),
                        "Server should observe disconnect after client closes socket");
                serverConn.close();
            }
        }
    }

    @Test
    void highVolumeMessagesSurvivePeriodicStreamReset() throws Exception {
        int messageCount = 150;
        CountDownLatch receivedAll = new CountDownLatch(messageCount);

        try (ServerSocket serverSocket = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            int port = serverSocket.getLocalPort();
            TcpConnection[] serverConnHolder = new TcpConnection[1];
            CountDownLatch accepted = new CountDownLatch(1);

            Thread acceptThread = new Thread(() -> {
                try {
                    Socket s = serverSocket.accept();
                    TcpConnection conn = new TcpConnection(s, new ConnectionListener() {
                        @Override
                        public void onMessage(TcpConnection connection, Message message) {
                            receivedAll.countDown();
                        }

                        @Override
                        public void onDisconnected(TcpConnection connection, Throwable cause) {
                        }
                    });
                    serverConnHolder[0] = conn;
                    conn.start("reset-server");
                    accepted.countDown();
                } catch (Exception ignored) {
                }
            });
            acceptThread.start();

            try (TcpConnection clientConn = new TcpConnection(
                    new Socket(InetAddress.getLoopbackAddress(), port),
                    new ConnectionListener() {
                        @Override
                        public void onMessage(TcpConnection connection, Message message) {
                        }

                        @Override
                        public void onDisconnected(TcpConnection connection, Throwable cause) {
                        }
                    })) {
                clientConn.start("reset-client");
                assertTrue(accepted.await(5, TimeUnit.SECONDS));

                for (int i = 1; i <= messageCount; i++) {
                    assertTrue(clientConn.send(HeartbeatMessage.create(
                            "node-1", 1L, List.of(), 2, 12.5, 1024L, i)));
                }
                assertTrue(receivedAll.await(10, TimeUnit.SECONDS),
                        "All 150 messages should arrive across stream resets");
            } finally {
                if (serverConnHolder[0] != null) {
                    serverConnHolder[0].close();
                }
            }
        }
    }

    @Test
    void lamportClockAdvancesMonotonicallyOnTickAndReceive() {
        LamportClock clock = new LamportClock();
        assertEquals(0L, clock.current());
        assertEquals(1L, clock.tick());
        assertEquals(2L, clock.tick());
        assertEquals(11L, clock.onReceive(10L));
        assertEquals(12L, clock.onReceive(5L));
        assertEquals(13L, clock.tick());
    }
}
