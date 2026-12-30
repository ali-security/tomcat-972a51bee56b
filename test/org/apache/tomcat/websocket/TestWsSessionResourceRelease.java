/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.tomcat.websocket;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import javax.naming.NamingException;
import javax.servlet.ServletContextEvent;
import javax.websocket.ClientEndpointConfig;
import javax.websocket.CloseReason;
import javax.websocket.ContainerProvider;
import javax.websocket.DeploymentException;
import javax.websocket.EncodeException;
import javax.websocket.Encoder;
import javax.websocket.Endpoint;
import javax.websocket.EndpointConfig;
import javax.websocket.Extension;
import javax.websocket.OnMessage;
import javax.websocket.SendHandler;
import javax.websocket.SendResult;
import javax.websocket.Session;
import javax.websocket.WebSocketContainer;
import javax.websocket.server.ServerContainer;
import javax.websocket.server.ServerEndpoint;
import javax.websocket.server.ServerEndpointConfig;

import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import org.apache.tomcat.SimpleInstanceManager;
import org.apache.tomcat.websocket.server.WsContextListener;

/*
 * Checks that the resources associated with a WebSocket session - the end point
 * instance and the encoders, both of which may be held by the instance manager
 * - are released when the session can not be established and when a session
 * for an annotated POJO end point closes.
 */
public class TestWsSessionResourceRelease extends WebSocketBaseTest {

    private static final String PATH_BASIC = "/basic";
    private static final String PATH_TRACKED = "/tracked";
    private static final String PATH_ENCODER_INIT_FAIL = "/encoderInitFail";
    private static final String PATH_ENDPOINT_CREATE_FAIL = "/endpointCreateFail";
    private static final String PATH_CONFIGURATOR_FAIL = "/configuratorFail";
    private static final String PATH_ON_OPEN_FAIL = "/onOpenFail";
    private static final String PATH_POJO = "/pojo";

    private static final int WAIT_LOOPS = 100;
    private static final int WAIT_DELAY = 100;

    private static volatile TrackingInstanceManager serverInstanceManager;


    @Before
    public void resetCounters() {
        serverInstanceManager = null;
        TrackedEncoder.INIT_COUNT.set(0);
        TrackedEncoder.DESTROY_COUNT.set(0);
        OnOpenFailEndpoint.ON_CLOSE_COUNT.set(0);
    }


    /*
     * Server: an encoder fails to initialise. The encoders created before the
     * failure must still be released.
     */
    @Test
    public void testServerEncoderInitFailure() throws Exception {
        doTestServerSessionCreationFailure(PATH_ENCODER_INIT_FAIL, TrackedEncoder.class, InitFailEncoder.class);
    }


    /*
     * Server: the end point instance can not be created. The encoders that
     * were created for the session must still be released.
     */
    @Test
    public void testServerEndpointCreationFailure() throws Exception {
        doTestServerSessionCreationFailure(PATH_ENDPOINT_CREATE_FAIL, TrackedEncoder.class);
    }


    /*
     * Server: the configurator fails to provide the end point instance. The
     * encoders that were created for the session must still be released.
     */
    @Test
    public void testServerConfiguratorFailure() throws Exception {
        doTestServerSessionCreationFailure(PATH_CONFIGURATOR_FAIL, TrackedEncoder.class);
    }


    private void doTestServerSessionCreationFailure(String path, Class<?>... encoderClasses) throws Exception {
        startServer(ServerConfig.class);

        Session session = connectIgnoringFailure(path);
        try {
            TrackingInstanceManager instanceManager = serverInstanceManager;
            Assert.assertNotNull(instanceManager);
            waitForRelease(instanceManager, TrackedEncoder.class, encoderClasses);

            Assert.assertTrue("The server did not create the encoders",
                    instanceManager.getCreatedCount(TrackedEncoder.class) > 0);
            for (Class<?> encoderClass : encoderClasses) {
                Assert.assertEquals("Encoder [" + encoderClass.getName() + "] was not released", 0,
                        instanceManager.getLiveCount(encoderClass));
            }
            Assert.assertEquals(TrackedEncoder.INIT_COUNT.get(), TrackedEncoder.DESTROY_COUNT.get());
        } finally {
            closeQuietly(session);
        }
    }


    /*
     * Server: the end point's onOpen method throws. The session is never
     * registered with the container so it has to be closed immediately,
     * releasing the end point instance and the encoders.
     */
    @Test
    public void testServerOnOpenFailure() throws Exception {
        startServer(ServerConfig.class);

        Session session = connectIgnoringFailure(PATH_ON_OPEN_FAIL);
        try {
            TrackingInstanceManager instanceManager = serverInstanceManager;
            Assert.assertNotNull(instanceManager);
            waitForRelease(instanceManager, OnOpenFailEndpoint.class, TrackedEncoder.class);

            Assert.assertTrue("The server did not create the end point",
                    instanceManager.getCreatedCount(OnOpenFailEndpoint.class) > 0);
            Assert.assertEquals("End point was not released", 0,
                    instanceManager.getLiveCount(OnOpenFailEndpoint.class));
            Assert.assertEquals("Encoder was not released", 0, instanceManager.getLiveCount(TrackedEncoder.class));
            Assert.assertEquals(1, TrackedEncoder.INIT_COUNT.get());
            Assert.assertEquals(1, TrackedEncoder.DESTROY_COUNT.get());
            Assert.assertEquals(1, OnOpenFailEndpoint.ON_CLOSE_COUNT.get());
        } finally {
            closeQuietly(session);
        }
    }


    /*
     * Server: the frame used to process the WebSocket protocol can not be
     * created after the session has been created. The session is never
     * registered with the container and the close message can not be sent so
     * the close has to be completed without it, releasing the end point
     * instance and the encoders.
     */
    @Test
    public void testServerFrameCreationFailure() throws Exception {
        startServer(FrameFailServerConfig.class);

        Session session = connectIgnoringFailure(PATH_TRACKED);
        try {
            TrackingInstanceManager instanceManager = serverInstanceManager;
            Assert.assertNotNull(instanceManager);
            waitForRelease(instanceManager, BasicEndpoint.class, TrackedEncoder.class);

            Assert.assertTrue("The server did not create the end point",
                    instanceManager.getCreatedCount(BasicEndpoint.class) > 0);
            Assert.assertEquals("End point was not released", 0, instanceManager.getLiveCount(BasicEndpoint.class));
            Assert.assertEquals("Encoder was not released", 0, instanceManager.getLiveCount(TrackedEncoder.class));
            Assert.assertEquals(1, TrackedEncoder.INIT_COUNT.get());
            Assert.assertEquals(1, TrackedEncoder.DESTROY_COUNT.get());
        } finally {
            closeQuietly(session);
        }
    }


    /*
     * Server: an annotated POJO end point is wrapped before use. The POJO the
     * instance manager created must be destroyed when the session closes, not
     * the wrapper.
     */
    @Test
    public void testServerPojoEndpointReleased() throws Exception {
        startServer(ServerConfig.class);

        WebSocketContainer wsContainer = ContainerProvider.getWebSocketContainer();
        Session session = wsContainer.connectToServer(new BasicEndpoint(),
                ClientEndpointConfig.Builder.create().build(), getUri(PATH_POJO));
        session.close();

        TrackingInstanceManager instanceManager = serverInstanceManager;
        Assert.assertNotNull(instanceManager);
        waitForRelease(instanceManager, PojoEndpoint.class);

        Assert.assertEquals(1, instanceManager.getCreatedCount(PojoEndpoint.class));
        Assert.assertEquals("POJO end point was not released", 0, instanceManager.getLiveCount(PojoEndpoint.class));
    }


    /*
     * Client: the end point's onOpen method throws. The session is never
     * registered with the container so it has to be closed immediately,
     * releasing the end point instance and the encoders.
     */
    @Test
    public void testClientOnOpenFailure() throws Exception {
        doTestClientOnOpenFailure(false);
    }


    /*
     * Client: the end point's onOpen method closes the session and then
     * throws. The close process that was started has to be completed, as
     * nothing else will complete it, releasing the encoders.
     */
    @Test
    public void testClientOnOpenCloseThenFailure() throws Exception {
        doTestClientOnOpenFailure(true);
    }


    private void doTestClientOnOpenFailure(boolean closeFirst) throws Exception {
        startServer(ServerConfig.class);

        TrackingInstanceManager instanceManager = new TrackingInstanceManager();
        WsWebSocketContainer wsContainer = new WsWebSocketContainer();
        wsContainer.setInstanceManager(instanceManager);

        OnOpenFailClientEndpoint endpoint = new OnOpenFailClientEndpoint(closeFirst);
        try {
            wsContainer.connectToServer(endpoint, createClientConfig(TrackedEncoder.class), getUri(PATH_BASIC));
            Assert.fail("The failure in onOpen was not reported");
        } catch (RuntimeException expected) {
            // Expected
        } finally {
            wsContainer.destroy();
        }

        Assert.assertEquals(1, instanceManager.getCreatedCount(OnOpenFailClientEndpoint.class));
        Assert.assertEquals("End point was not released", 0,
                instanceManager.getLiveCount(OnOpenFailClientEndpoint.class));
        Assert.assertEquals(1, instanceManager.getCreatedCount(TrackedEncoder.class));
        Assert.assertEquals("Encoder was not released", 0, instanceManager.getLiveCount(TrackedEncoder.class));
        Assert.assertEquals(1, TrackedEncoder.INIT_COUNT.get());
        Assert.assertEquals(1, TrackedEncoder.DESTROY_COUNT.get());
        Assert.assertTrue("End point onClose was not called", endpoint.isOnCloseCalled());
    }


    /*
     * Client: the frame used to process the WebSocket protocol can not be
     * created after the session has been created. The session is never
     * registered with the container and the close message can not be sent so
     * the close has to be completed without it, releasing the end point
     * instance and the encoders.
     */
    @Test
    public void testClientFrameCreationFailure() throws Exception {
        startServer(ServerConfig.class);

        TrackingInstanceManager instanceManager = new TrackingInstanceManager();
        WsWebSocketContainer wsContainer = new WsWebSocketContainer();
        wsContainer.setInstanceManager(instanceManager);
        // An invalid buffer size means the frame can not be created
        wsContainer.setDefaultMaxTextMessageBufferSize(-1);

        RecordingClientEndpoint endpoint = new RecordingClientEndpoint();
        try {
            wsContainer.connectToServer(endpoint, createClientConfig(TrackedEncoder.class), getUri(PATH_BASIC));
            Assert.fail("The frame creation failure was not reported");
        } catch (RuntimeException expected) {
            // Expected
        } finally {
            wsContainer.destroy();
        }

        Assert.assertEquals(1, instanceManager.getCreatedCount(RecordingClientEndpoint.class));
        Assert.assertEquals("End point was not released", 0,
                instanceManager.getLiveCount(RecordingClientEndpoint.class));
        Assert.assertEquals(1, instanceManager.getCreatedCount(TrackedEncoder.class));
        Assert.assertEquals("Encoder was not released", 0, instanceManager.getLiveCount(TrackedEncoder.class));
        Assert.assertEquals(1, TrackedEncoder.INIT_COUNT.get());
        Assert.assertEquals(1, TrackedEncoder.DESTROY_COUNT.get());
        Assert.assertTrue("End point onClose was not called", endpoint.isOnCloseCalled());
    }


    /*
     * Client: an encoder fails to initialise. The encoders created before the
     * failure must still be released.
     */
    @Test
    public void testClientEncoderInitFailure() throws Exception {
        doTestClientSessionCreationFailure(new EndpointHolder(new BasicEndpoint()),
                TrackedEncoder.class, InitFailEncoder.class);
    }


    /*
     * Client: an encoder can not be created. The encoders created before the
     * failure must still be released.
     */
    @Test
    public void testClientEncoderCreationFailure() throws Exception {
        doTestClientSessionCreationFailure(new EndpointHolder(new BasicEndpoint()),
                TrackedEncoder.class, CtorFailEncoder.class);
    }


    /*
     * Client: the end point instance can not be created. The encoders that
     * were created for the session must still be released.
     */
    @Test
    public void testClientEndpointCreationFailure() throws Exception {
        doTestClientSessionCreationFailure(new EndpointClassHolder(CtorFailEndpoint.class), TrackedEncoder.class);
    }


    /*
     * The client session is created exactly as WsWebSocketContainer creates it
     * once the handshake has completed. No connection is used, so the
     * connection the container would have opened plays no part in the test.
     */
    @SafeVarargs
    private final void doTestClientSessionCreationFailure(ClientEndpointHolder clientEndpointHolder,
            Class<? extends Encoder>... encoderClasses) throws Exception {
        TrackingInstanceManager instanceManager = new TrackingInstanceManager();
        WsWebSocketContainer wsContainer = new WsWebSocketContainer();
        wsContainer.setInstanceManager(instanceManager);

        try {
            new WsSession(clientEndpointHolder, new TesterRemoteEndpoint(), wsContainer,
                    Collections.<Extension>emptyList(), null, Collections.<String,String>emptyMap(), false,
                    createClientConfig(encoderClasses));
            Assert.fail("The session creation failure was not reported");
        } catch (DeploymentException | RuntimeException expected) {
            // Expected
        } finally {
            wsContainer.destroy();
        }

        Assert.assertEquals(1, instanceManager.getCreatedCount(TrackedEncoder.class));
        for (Class<?> encoderClass : encoderClasses) {
            Assert.assertEquals("Encoder [" + encoderClass.getName() + "] was not released", 0,
                    instanceManager.getLiveCount(encoderClass));
        }
        Assert.assertEquals(1, TrackedEncoder.INIT_COUNT.get());
        Assert.assertEquals(1, TrackedEncoder.DESTROY_COUNT.get());
    }


    @SafeVarargs
    private static ClientEndpointConfig createClientConfig(Class<? extends Encoder>... encoderClasses) {
        List<Class<? extends Encoder>> encoders = new ArrayList<>(Arrays.asList(encoderClasses));
        return ClientEndpointConfig.Builder.create().encoders(encoders).build();
    }


    private URI getUri(String path) throws Exception {
        return new URI("ws://localhost:" + getPort() + path);
    }


    private Session connectIgnoringFailure(String path) throws Exception {
        WebSocketContainer wsContainer = ContainerProvider.getWebSocketContainer();
        try {
            return wsContainer.connectToServer(new BasicEndpoint(),
                    ClientEndpointConfig.Builder.create().build(), getUri(path));
        } catch (DeploymentException | RuntimeException e) {
            // The server may drop the connection before the client completes
            // the handshake. That is fine as the server side is under test.
            return null;
        }
    }


    private static void closeQuietly(Session session) throws InterruptedException {
        if (session == null) {
            return;
        }
        // Give the client the chance to process the close (or the dropped
        // connection) triggered by the server before closing the session.
        // Otherwise the session waits for the close timeout to expire.
        int count = 0;
        while (count < WAIT_LOOPS && session.isOpen()) {
            Thread.sleep(WAIT_DELAY);
            count++;
        }
        if (session.isOpen()) {
            try {
                session.close();
            } catch (IOException | RuntimeException e) {
                // Ignore - the server may already have closed the connection
            }
        }
    }


    private static void waitForRelease(TrackingInstanceManager instanceManager, Class<?> trigger,
            Class<?>... others) throws InterruptedException {
        int count = 0;
        while (count < WAIT_LOOPS) {
            if (instanceManager.getCreatedCount(trigger) > 0 &&
                    instanceManager.getLiveCount(trigger) == 0 &&
                    getLiveCount(instanceManager, others) == 0) {
                return;
            }
            Thread.sleep(WAIT_DELAY);
            count++;
        }
    }


    private static int getLiveCount(TrackingInstanceManager instanceManager, Class<?>... classes) {
        int result = 0;
        for (Class<?> clazz : classes) {
            result += instanceManager.getLiveCount(clazz);
        }
        return result;
    }


    /*
     * Tracks the instances the instance manager registered, like an instance
     * manager that provides dependency injection does, so the tests can check
     * that every registered instance is destroyed.
     */
    public static class TrackingInstanceManager extends SimpleInstanceManager {

        private final Map<Object,Object> liveInstances =
                Collections.synchronizedMap(new IdentityHashMap<Object,Object>());
        private final Map<Class<?>,AtomicInteger> createdCounts = new ConcurrentHashMap<>();

        @Override
        public Object newInstance(Class<?> clazz) throws IllegalAccessException, InvocationTargetException,
                NamingException, InstantiationException, NoSuchMethodException {
            Object o = super.newInstance(clazz);
            register(o);
            return o;
        }

        @Override
        public void newInstance(Object o) throws IllegalAccessException, InvocationTargetException,
                NamingException {
            register(o);
        }

        @Override
        public void destroyInstance(Object o) {
            liveInstances.remove(o);
        }

        private void register(Object o) {
            liveInstances.put(o, o);
            AtomicInteger count = createdCounts.get(o.getClass());
            if (count == null) {
                createdCounts.putIfAbsent(o.getClass(), new AtomicInteger());
                count = createdCounts.get(o.getClass());
            }
            count.incrementAndGet();
        }

        public int getCreatedCount(Class<?> clazz) {
            AtomicInteger count = createdCounts.get(clazz);
            return count == null ? 0 : count.get();
        }

        public int getLiveCount(Class<?> clazz) {
            int result = 0;
            synchronized (liveInstances) {
                for (Object o : liveInstances.keySet()) {
                    if (o.getClass() == clazz) {
                        result++;
                    }
                }
            }
            return result;
        }
    }


    private static WsWebSocketContainer getServerContainer(ServletContextEvent sce) {
        return (WsWebSocketContainer) sce.getServletContext().getAttribute(
                org.apache.tomcat.websocket.server.Constants.SERVER_CONTAINER_SERVLET_CONTEXT_ATTRIBUTE);
    }


    /*
     * A remote end point that is not connected to anything.
     */
    private static class TesterRemoteEndpoint extends WsRemoteEndpointImplBase {

        @Override
        protected void doWrite(SendHandler handler, long blockingWriteTimeoutExpiry, ByteBuffer... data) {
            for (ByteBuffer byteBuffer : data) {
                byteBuffer.position(byteBuffer.limit());
            }
            handler.onResult(new SendResult());
        }

        @Override
        protected boolean isMasked() {
            return false;
        }

        @Override
        protected void doClose() {
            // NO-OP
        }
    }


    public static class ServerConfig extends WsContextListener {

        @Override
        public void contextInitialized(ServletContextEvent sce) {
            super.contextInitialized(sce);
            WsWebSocketContainer sc = getServerContainer(sce);
            TrackingInstanceManager instanceManager = new TrackingInstanceManager();
            sc.setInstanceManager(instanceManager);
            serverInstanceManager = instanceManager;
            try {
                ServerContainer serverContainer = (ServerContainer) sc;
                serverContainer.addEndpoint(
                        ServerEndpointConfig.Builder.create(BasicEndpoint.class, PATH_BASIC).build());
                serverContainer.addEndpoint(
                        ServerEndpointConfig.Builder.create(BasicEndpoint.class, PATH_TRACKED)
                                .encoders(Arrays.<Class<? extends Encoder>>asList(TrackedEncoder.class))
                                .build());
                serverContainer.addEndpoint(
                        ServerEndpointConfig.Builder.create(BasicEndpoint.class, PATH_ENCODER_INIT_FAIL)
                                .encoders(Arrays.<Class<? extends Encoder>>asList(
                                        TrackedEncoder.class, InitFailEncoder.class))
                                .build());
                serverContainer.addEndpoint(
                        ServerEndpointConfig.Builder.create(CtorFailEndpoint.class, PATH_ENDPOINT_CREATE_FAIL)
                                .encoders(Arrays.<Class<? extends Encoder>>asList(TrackedEncoder.class))
                                .build());
                serverContainer.addEndpoint(
                        ServerEndpointConfig.Builder.create(BasicEndpoint.class, PATH_CONFIGURATOR_FAIL)
                                .encoders(Arrays.<Class<? extends Encoder>>asList(TrackedEncoder.class))
                                .configurator(new FailingConfigurator())
                                .build());
                serverContainer.addEndpoint(
                        ServerEndpointConfig.Builder.create(OnOpenFailEndpoint.class, PATH_ON_OPEN_FAIL)
                                .encoders(Arrays.<Class<? extends Encoder>>asList(TrackedEncoder.class))
                                .build());
                serverContainer.addEndpoint(PojoEndpoint.class);
            } catch (DeploymentException e) {
                throw new IllegalStateException(e);
            }
        }
    }


    /*
     * An invalid buffer size means the frame used to process the WebSocket
     * protocol can not be created once the session has been created.
     */
    public static class FrameFailServerConfig extends ServerConfig {

        @Override
        public void contextInitialized(ServletContextEvent sce) {
            super.contextInitialized(sce);
            getServerContainer(sce).setDefaultMaxTextMessageBufferSize(-1);
        }
    }


    public static class BasicEndpoint extends Endpoint {

        @Override
        public void onOpen(Session session, EndpointConfig config) {
            // NO-OP
        }
    }


    public static class CtorFailEndpoint extends Endpoint {

        public CtorFailEndpoint() {
            throw new IllegalStateException("End point creation failure triggered by test");
        }

        @Override
        public void onOpen(Session session, EndpointConfig config) {
            // NO-OP
        }
    }


    public static class OnOpenFailEndpoint extends Endpoint {

        static final AtomicInteger ON_CLOSE_COUNT = new AtomicInteger();

        @Override
        public void onOpen(Session session, EndpointConfig config) {
            throw new IllegalStateException("onOpen failure triggered by test");
        }

        @Override
        public void onClose(Session session, CloseReason closeReason) {
            ON_CLOSE_COUNT.incrementAndGet();
        }
    }


    public static class RecordingClientEndpoint extends Endpoint {

        private volatile boolean onCloseCalled = false;

        @Override
        public void onOpen(Session session, EndpointConfig config) {
            // NO-OP
        }

        @Override
        public void onClose(Session session, CloseReason closeReason) {
            onCloseCalled = true;
        }

        public boolean isOnCloseCalled() {
            return onCloseCalled;
        }
    }


    public static class OnOpenFailClientEndpoint extends RecordingClientEndpoint {

        private final boolean closeFirst;

        public OnOpenFailClientEndpoint(boolean closeFirst) {
            this.closeFirst = closeFirst;
        }

        @Override
        public void onOpen(Session session, EndpointConfig config) {
            if (closeFirst) {
                try {
                    session.close();
                } catch (IOException ioe) {
                    throw new IllegalStateException(ioe);
                }
            }
            throw new IllegalStateException("onOpen failure triggered by test");
        }
    }


    @ServerEndpoint(PATH_POJO)
    public static class PojoEndpoint {

        @OnMessage
        public String echo(String message) {
            return message;
        }
    }


    public static class FailingConfigurator extends ServerEndpointConfig.Configurator {

        @Override
        public <T> T getEndpointInstance(Class<T> clazz) throws InstantiationException {
            throw new IllegalStateException("Configurator failure triggered by test");
        }
    }


    public static class TrackedEncoder implements Encoder.Text<Long> {

        static final AtomicInteger INIT_COUNT = new AtomicInteger();
        static final AtomicInteger DESTROY_COUNT = new AtomicInteger();

        @Override
        public void init(EndpointConfig endpointConfig) {
            INIT_COUNT.incrementAndGet();
        }

        @Override
        public void destroy() {
            DESTROY_COUNT.incrementAndGet();
        }

        @Override
        public String encode(Long object) throws EncodeException {
            return object.toString();
        }
    }


    public static class InitFailEncoder implements Encoder.Text<Integer> {

        @Override
        public void init(EndpointConfig endpointConfig) {
            throw new IllegalStateException("Encoder initialisation failure triggered by test");
        }

        @Override
        public void destroy() {
            // NO-OP
        }

        @Override
        public String encode(Integer object) throws EncodeException {
            return object.toString();
        }
    }


    public static class CtorFailEncoder implements Encoder.Text<Short> {

        public CtorFailEncoder() {
            throw new IllegalStateException("Encoder creation failure triggered by test");
        }

        @Override
        public void init(EndpointConfig endpointConfig) {
            // NO-OP
        }

        @Override
        public void destroy() {
            // NO-OP
        }

        @Override
        public String encode(Short object) throws EncodeException {
            return object.toString();
        }
    }
}
