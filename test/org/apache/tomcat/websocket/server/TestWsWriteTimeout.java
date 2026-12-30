/*
 *  Licensed to the Apache Software Foundation (ASF) under one or more
 *  contributor license agreements.  See the NOTICE file distributed with
 *  this work for additional information regarding copyright ownership.
 *  The ASF licenses this file to You under the Apache License, Version 2.0
 *  (the "License"); you may not use this file except in compliance with
 *  the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.apache.tomcat.websocket.server;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.servlet.ServletContextEvent;
import javax.websocket.DeploymentException;
import javax.websocket.Endpoint;
import javax.websocket.EndpointConfig;
import javax.websocket.SendHandler;
import javax.websocket.SendResult;
import javax.websocket.Session;
import javax.websocket.server.ServerContainer;
import javax.websocket.server.ServerEndpointConfig;

import org.junit.Assert;
import org.junit.Test;

import org.apache.catalina.Context;
import org.apache.catalina.servlets.DefaultServlet;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.unittest.TesterServletContext;
import org.apache.tomcat.websocket.WebSocketBaseTest;

/*
 * Tests that WebSocket write timeouts are not lost.
 */
public class TestWsWriteTimeout extends WebSocketBaseTest {

    private static final String PATH = "/largeMessage";
    private static final long SEND_TIMEOUT_MS = 3000;
    // Large enough that it can't be buffered by the network stack
    private static final int MESSAGE_SIZE = 8 * 1024 * 1024;
    private static final long CLIENT_READ_LIMIT_MS = 30000;
    private static final int SOCKET_BUFFER_SIZE = 256 * 1024;


    /*
     * Two writes with exactly the same timeout expiry must both time out.
     */
    @Test
    public void testSameTimeoutExpiry() throws Exception {
        WsServerContainer sc = new WsServerContainer(new TesterServletContext());
        WsWriteTimeout wsWriteTimeout = sc.getTimeout();

        // Both writes have already expired and have identical expiry times
        long timeoutExpiry = System.currentTimeMillis() - 1000;
        TesterRemoteEndpoint endpoint1 = new TesterRemoteEndpoint(sc, timeoutExpiry);
        TesterRemoteEndpoint endpoint2 = new TesterRemoteEndpoint(sc, timeoutExpiry);

        try {
            wsWriteTimeout.register(endpoint1);
            wsWriteTimeout.register(endpoint2);

            wsWriteTimeout.backgroundProcess();

            Assert.assertTrue(endpoint1.isTimedOut());
            Assert.assertTrue(endpoint2.isTimedOut());
        } finally {
            wsWriteTimeout.unregister(endpoint1);
            wsWriteTimeout.unregister(endpoint2);
        }
    }


    /*
     * A new write changes the timeout expiry of an endpoint that is already
     * registered. Once the writes complete and the endpoints are unregistered,
     * no stale registration may remain.
     */
    @Test
    public void testTimeoutExpiryChangedWhileRegistered() throws Exception {
        WsServerContainer sc = new WsServerContainer(new TesterServletContext());
        WsWriteTimeout wsWriteTimeout = sc.getTimeout();

        long now = System.currentTimeMillis();
        TesterRemoteEndpoint endpoint1 = new TesterRemoteEndpoint(sc, now + 100000);
        TesterRemoteEndpoint endpoint2 = new TesterRemoteEndpoint(sc, now + 200000);

        try {
            wsWriteTimeout.register(endpoint1);
            wsWriteTimeout.register(endpoint2);

            // New write for endpoint2 with a different timeout expiry
            endpoint2.setTimeoutExpiry(now + 50000);
            wsWriteTimeout.register(endpoint2);

            // The writes complete
            wsWriteTimeout.unregister(endpoint2);
            wsWriteTimeout.unregister(endpoint1);

            // Neither endpoint is registered so neither may time out
            endpoint1.setTimeoutExpiry(now - 1000);
            endpoint2.setTimeoutExpiry(now - 1000);
            wsWriteTimeout.backgroundProcess();

            Assert.assertFalse(endpoint1.isTimedOut());
            Assert.assertFalse(endpoint2.isTimedOut());
        } finally {
            wsWriteTimeout.unregister(endpoint1);
            wsWriteTimeout.unregister(endpoint2);
        }
    }


    /*
     * A client that reads slowly, but often enough that each part of a large
     * message is written well within the send timeout, must not be able to
     * extend the write of the complete message beyond the send timeout.
     */
    @Test
    public void testAsyncWriteTimeoutAppliesToCompleteMessage() throws Exception {
        Tomcat tomcat = getTomcatInstance();
        // No file system docBase required
        Context ctx = tomcat.addContext("", null);
        ctx.addApplicationListener(LargeMessageConfig.class.getName());
        Tomcat.addServlet(ctx, "default", new DefaultServlet());
        ctx.addServletMappingDecoded("/", "default");
        // Limit the data buffered by the network stack so the slow reads
        // throttle the server. Note: Low values of socket.txBufSize can
        // trigger very poor performance.
        Assert.assertTrue(tomcat.getConnector().setProperty("socket.txBufSize", String.valueOf(SOCKET_BUFFER_SIZE)));

        tomcat.start();

        LargeMessageEndpoint.reset();

        try (Socket socket = new Socket()) {
            socket.setReceiveBufferSize(SOCKET_BUFFER_SIZE);
            socket.connect(new InetSocketAddress("localhost", getPort()));
            socket.setSoTimeout(5000);

            OutputStream os = socket.getOutputStream();
            os.write(createUpgradeRequest(PATH).getBytes(StandardCharsets.ISO_8859_1));
            os.flush();

            // Read approximately 320kB/s. The server is able to write each
            // part of the message well within the send timeout but writing
            // the complete message takes far longer than the send timeout.
            InputStream is = socket.getInputStream();
            byte[] buf = new byte[32 * 1024];
            long deadline = System.currentTimeMillis() + CLIENT_READ_LIMIT_MS;
            try {
                while (!LargeMessageEndpoint.isComplete() && System.currentTimeMillis() < deadline) {
                    if (is.read(buf) == -1) {
                        // Server closed the connection
                        break;
                    }
                    Thread.sleep(100);
                }
            } catch (IOException ioe) {
                // Server closed the connection
            }
        }

        Assert.assertTrue("The write did not complete",
                LargeMessageEndpoint.awaitComplete(10, TimeUnit.SECONDS));
        Assert.assertFalse("The write should have timed out",
                LargeMessageEndpoint.getSendResult().isOK());
        long duration = LargeMessageEndpoint.getDuration();
        Assert.assertTrue("The write took [" + duration + "] ms to time out",
                duration < SEND_TIMEOUT_MS + 10000);
    }


    private static String createUpgradeRequest(String path) {
        String[] upgradeRequestLines = { "GET " + path + " HTTP/1.1",
                "Connection: Upgrade", "Host: localhost:8080",
                "Origin: localhost:8080",
                "Sec-WebSocket-Key: OEvAoAKn5jsuqv2/YJ1Wfg==",
                "Sec-WebSocket-Version: 13", "Upgrade: websocket" };
        StringBuilder sb = new StringBuilder();
        for (String line : upgradeRequestLines) {
            sb.append(line);
            sb.append("\r\n");
        }
        sb.append("\r\n");
        return sb.toString();
    }


    private static class TesterRemoteEndpoint extends WsRemoteEndpointImplServer {

        private final WsWriteTimeout wsWriteTimeout;
        private volatile long timeoutExpiry;
        private volatile boolean timedOut = false;

        TesterRemoteEndpoint(WsServerContainer serverContainer, long timeoutExpiry) {
            super(null, null, serverContainer);
            this.wsWriteTimeout = serverContainer.getTimeout();
            this.timeoutExpiry = timeoutExpiry;
        }

        void setTimeoutExpiry(long timeoutExpiry) {
            this.timeoutExpiry = timeoutExpiry;
        }

        boolean isTimedOut() {
            return timedOut;
        }

        @Override
        protected long getTimeoutExpiry() {
            return timeoutExpiry;
        }

        @Override
        protected void onTimeout(boolean useDispatch, long now) {
            timedOut = true;
            wsWriteTimeout.unregister(this);
        }
    }


    public static class LargeMessageConfig extends WsContextListener {

        @Override
        public void contextInitialized(ServletContextEvent sce) {
            super.contextInitialized(sce);
            ServerContainer sc = (ServerContainer) sce.getServletContext().getAttribute(
                    Constants.SERVER_CONTAINER_SERVLET_CONTEXT_ATTRIBUTE);
            try {
                sc.addEndpoint(ServerEndpointConfig.Builder.create(LargeMessageEndpoint.class, PATH).build());
            } catch (DeploymentException e) {
                throw new IllegalStateException(e);
            }
        }
    }


    public static class LargeMessageEndpoint extends Endpoint {

        // Have to be static to be able to retrieve results from test case
        private static volatile CountDownLatch completeLatch = new CountDownLatch(1);
        private static volatile SendResult sendResult = null;
        private static volatile long duration = -1;

        static void reset() {
            completeLatch = new CountDownLatch(1);
            sendResult = null;
            duration = -1;
        }

        static boolean isComplete() {
            return completeLatch.getCount() == 0;
        }

        static boolean awaitComplete(long timeout, TimeUnit unit) throws InterruptedException {
            return completeLatch.await(timeout, unit);
        }

        static SendResult getSendResult() {
            return sendResult;
        }

        static long getDuration() {
            return duration;
        }

        @Override
        public void onOpen(Session session, EndpointConfig config) {
            session.getAsyncRemote().setSendTimeout(SEND_TIMEOUT_MS);

            char[] chars = new char[MESSAGE_SIZE];
            Arrays.fill(chars, 'A');
            String message = new String(chars);

            final long start = System.currentTimeMillis();
            session.getAsyncRemote().sendText(message, new SendHandler() {
                @Override
                public void onResult(SendResult result) {
                    duration = System.currentTimeMillis() - start;
                    sendResult = result;
                    completeLatch.countDown();
                }
            });
        }
    }
}
