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
package org.apache.tomcat.websocket;

import java.io.IOException;
import java.io.OutputStream;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.websocket.ClientEndpointConfig;
import javax.websocket.Endpoint;
import javax.websocket.EndpointConfig;
import javax.websocket.Extension;
import javax.websocket.SendHandler;
import javax.websocket.SendResult;
import javax.websocket.Session;

import org.junit.Assert;
import org.junit.Test;

/*
 * Write timeouts apply to the complete message. Every write for a message must
 * use the same timeout expiry, even when the message is written in several
 * parts over an extended period.
 */
public class TestWsRemoteEndpointImplBase {

    private static final int PART_COUNT = 3;
    private static final long PART_DELAY_MS = 50;
    private static final long SEND_TIMEOUT_MS = 10000;


    @Test
    public void testSendWriterTimeoutAppliesToCompleteMessage() throws Exception {
        TesterRemoteEndpoint remoteEndpoint = createRemoteEndpoint();

        char[] part = new char[Constants.DEFAULT_BUFFER_SIZE];
        Arrays.fill(part, 'A');

        long start = System.currentTimeMillis();
        try (Writer w = remoteEndpoint.getSendWriter()) {
            for (int i = 0; i < PART_COUNT; i++) {
                w.write(part);
                w.flush();
                Thread.sleep(PART_DELAY_MS);
            }
        }

        remoteEndpoint.assertSingleTimeoutExpiry(true, start + Constants.DEFAULT_BLOCKING_SEND_TIMEOUT);
    }


    @Test
    public void testSendStreamTimeoutAppliesToCompleteMessage() throws Exception {
        TesterRemoteEndpoint remoteEndpoint = createRemoteEndpoint();

        byte[] part = new byte[Constants.DEFAULT_BUFFER_SIZE];
        Arrays.fill(part, (byte) 'A');

        long start = System.currentTimeMillis();
        try (OutputStream os = remoteEndpoint.getSendStream()) {
            for (int i = 0; i < PART_COUNT; i++) {
                os.write(part);
                os.flush();
                Thread.sleep(PART_DELAY_MS);
            }
        }

        remoteEndpoint.assertSingleTimeoutExpiry(true, start + Constants.DEFAULT_BLOCKING_SEND_TIMEOUT);
    }


    @Test
    public void testAsyncTextTimeoutAppliesToCompleteMessage() throws Exception {
        TesterRemoteEndpoint remoteEndpoint = createRemoteEndpoint();
        remoteEndpoint.setSendTimeout(SEND_TIMEOUT_MS);

        // Text messages are encoded and written in parts
        char[] chars = new char[Constants.DEFAULT_BUFFER_SIZE * PART_COUNT];
        Arrays.fill(chars, 'A');

        final CountDownLatch latch = new CountDownLatch(1);
        final SendResult[] sendResult = new SendResult[1];

        long start = System.currentTimeMillis();
        remoteEndpoint.sendStringByCompletion(new String(chars), new SendHandler() {
            @Override
            public void onResult(SendResult result) {
                sendResult[0] = result;
                latch.countDown();
            }
        });

        Assert.assertTrue(latch.await(10, TimeUnit.SECONDS));
        Assert.assertTrue(sendResult[0].isOK());
        remoteEndpoint.assertSingleTimeoutExpiry(false, start + SEND_TIMEOUT_MS);
    }


    private static TesterRemoteEndpoint createRemoteEndpoint() throws Exception {
        TesterRemoteEndpoint remoteEndpoint = new TesterRemoteEndpoint();
        // Associates the session with the remote endpoint
        new WsSession(new EndpointHolder(new TesterEndpoint()), remoteEndpoint, new WsWebSocketContainer(),
                Collections.<Extension>emptyList(), null, Collections.<String,String>emptyMap(), false,
                ClientEndpointConfig.Builder.create().build());
        return remoteEndpoint;
    }


    /*
     * Records the timeout expiry of every write and consumes the data. Each
     * write completes after a short delay so the parts of a message are
     * written at different times.
     */
    private static class TesterRemoteEndpoint extends WsRemoteEndpointImplBase {

        private final List<Boolean> blockingWrites = Collections.synchronizedList(new ArrayList<Boolean>());
        private final List<Long> writeTimeoutExpiries = Collections.synchronizedList(new ArrayList<Long>());

        TesterRemoteEndpoint() {
            setTransformation(new TesterTransformation());
        }

        @Override
        protected void doWrite(SendHandler handler, long blockingWriteTimeoutExpiry, ByteBuffer... data) {
            Assert.fail("All writes should provide whether the write is blocking");
        }

        @Override
        protected void doWrite(SendHandler handler, boolean blocking, long writeTimeoutExpiry,
                ByteBuffer... data) {
            blockingWrites.add(Boolean.valueOf(blocking));
            writeTimeoutExpiries.add(Long.valueOf(writeTimeoutExpiry));
            for (ByteBuffer byteBuffer : data) {
                byteBuffer.position(byteBuffer.limit());
            }
            try {
                Thread.sleep(PART_DELAY_MS);
            } catch (InterruptedException e) {
                handler.onResult(new SendResult(e));
                return;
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

        void assertSingleTimeoutExpiry(boolean blocking, long minimumExpiry) {
            // The message must have been written in multiple parts
            Assert.assertTrue(writeTimeoutExpiries.size() >= PART_COUNT);
            for (Boolean blockingWrite : blockingWrites) {
                Assert.assertEquals(Boolean.valueOf(blocking), blockingWrite);
            }
            Long expected = writeTimeoutExpiries.get(0);
            Assert.assertTrue(expected.longValue() >= minimumExpiry);
            Assert.assertNotEquals(Long.MAX_VALUE, expected.longValue());
            for (Long writeTimeoutExpiry : writeTimeoutExpiries) {
                Assert.assertEquals(expected, writeTimeoutExpiry);
            }
        }
    }


    public static class TesterEndpoint extends Endpoint {

        @Override
        public void onOpen(Session session, EndpointConfig config) {
            // NO-OP
        }
    }


    /*
     * Pass-through transformation.
     */
    private static class TesterTransformation implements Transformation {

        @Override
        public void setNext(Transformation t) {
            // NO-OP
        }

        @Override
        public boolean validateRsvBits(int i) {
            return true;
        }

        @Override
        public Extension getExtensionResponse() {
            return null;
        }

        @Override
        public TransformationResult getMoreData(byte opCode, boolean fin, int rsv, ByteBuffer dest)
                throws IOException {
            return TransformationResult.UNDERFLOW;
        }

        @Override
        public boolean validateRsv(int rsv, byte opCode) {
            return true;
        }

        @Override
        public List<MessagePart> sendMessagePart(List<MessagePart> messageParts) throws IOException {
            return messageParts;
        }

        @Override
        public void close() {
            // NO-OP
        }
    }
}
