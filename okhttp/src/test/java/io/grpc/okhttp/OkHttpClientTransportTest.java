/*
 * Copyright 2014 The gRPC Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.grpc.okhttp;

import static com.google.common.truth.Truth.assertThat;
import static io.grpc.internal.ClientStreamListener.RpcProgress.MISCARRIED;
import static io.grpc.internal.ClientStreamListener.RpcProgress.PROCESSED;
import static io.grpc.internal.ClientStreamListener.RpcProgress.REFUSED;
import static io.grpc.okhttp.Headers.CONTENT_TYPE_HEADER;
import static io.grpc.okhttp.Headers.HTTP_SCHEME_HEADER;
import static io.grpc.okhttp.Headers.METHOD_HEADER;
import static io.grpc.okhttp.Headers.TE_HEADER;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.google.common.base.Preconditions;
import com.google.common.base.Stopwatch;
import com.google.common.base.Supplier;
import com.google.common.base.Throwables;
import com.google.common.base.Ticker;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.grpc.Attributes;
import io.grpc.CallOptions;
import io.grpc.ClientStreamTracer;
import io.grpc.HttpConnectProxiedSocketAddress;
import io.grpc.InternalChannelz.SocketStats;
import io.grpc.InternalChannelz.TransportStats;
import io.grpc.InternalInstrumented;
import io.grpc.InternalStatus;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Status;
import io.grpc.Status.Code;
import io.grpc.internal.AbstractStream;
import io.grpc.internal.ClientStream;
import io.grpc.internal.ClientStreamListener;
import io.grpc.internal.ClientTransport;
import io.grpc.internal.DisconnectError;
import io.grpc.internal.FakeClock;
import io.grpc.internal.GoAwayDisconnectError;
import io.grpc.internal.GrpcUtil;
import io.grpc.internal.ManagedClientTransport;
import io.grpc.internal.SimpleDisconnectError;
import io.grpc.okhttp.OkHttpClientTransport.ClientFrameHandler;
import io.grpc.okhttp.OkHttpFrameLogger.Direction;
import io.grpc.okhttp.internal.Protocol;
import io.grpc.okhttp.internal.framed.ErrorCode;
import io.grpc.okhttp.internal.framed.FrameReader;
import io.grpc.okhttp.internal.framed.FrameWriter;
import io.grpc.okhttp.internal.framed.Header;
import io.grpc.okhttp.internal.framed.HeadersMode;
import io.grpc.okhttp.internal.framed.Http2;
import io.grpc.okhttp.internal.framed.Settings;
import io.grpc.okhttp.internal.framed.Variant;
import io.grpc.testing.TestMethodDescriptors;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.annotation.Nullable;
import javax.net.SocketFactory;
import javax.net.ssl.HandshakeCompletedListener;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import okio.Buffer;
import okio.BufferedSink;
import okio.BufferedSource;
import okio.ByteString;
import okio.Okio;
import okio.Pipe;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.AdditionalAnswers;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

/**
 * Tests for {@link OkHttpClientTransport}.
 */
@RunWith(JUnit4.class)
public class OkHttpClientTransportTest {
  private static final int TIME_OUT_MS = 2000;
  private static final int INITIAL_WINDOW_SIZE = 65535;
  private static final String NETWORK_ISSUE_MESSAGE = "network issue";
  private static final String ERROR_MESSAGE = "simulated error";
  // The gRPC header length, which includes 1 byte compression flag and 4 bytes message length.
  private static final int HEADER_LENGTH = 5;
  private static final Status SHUTDOWN_REASON = Status.UNAVAILABLE.withDescription("for test");
  private static final HttpConnectProxiedSocketAddress NO_PROXY = null;
  private static final int DEFAULT_START_STREAM_ID = 3;
  private static final byte TYPE_HEADERS = 0x1;
  private static final byte TYPE_CONTINUATION = 0x9;
  private static final byte FLAG_NONE = 0x0;
  private static final byte FLAG_END_HEADERS = 0x4;
  private static final Attributes EAG_ATTRS = Attributes.EMPTY;
  private static final Logger logger = Logger.getLogger(OkHttpClientTransport.class.getName());
  private static final ClientStreamTracer[] tracers = new ClientStreamTracer[] {
      new ClientStreamTracer() {}
  };

  @Rule public final Timeout globalTimeout = Timeout.seconds(10);
  @Rule public final MockitoRule mocks = MockitoJUnit.rule();

  private MethodDescriptor<Void, Void> method = TestMethodDescriptors.voidMethod();

  @Mock
  private ManagedClientTransport.Listener transportListener;

  private final Queue<Buffer> capturedBuffer = new ArrayDeque<>();
  private OkHttpClientTransport clientTransport;
  private final MockFrameReader frameReader = new MockFrameReader();
  private FakeVariant variant;
  private final MockSocket socket = new MockSocket(frameReader);
  private final FrameWriter frameWriter = mock(FrameWriter.class, AdditionalAnswers.delegatesTo(
      new MockFrameWriter(socket, capturedBuffer)));
  private Pipe serverToClientPipe;
  private Buffer serverOut;
  private FrameWriter serverFrameWriter;
  private ExecutorService executor = Executors.newCachedThreadPool();
  private long nanoTime; // backs a ticker, for testing ping round-trip time measurement
  private SettableFuture<Void> connectedFuture;
  private Runnable tooManyPingsRunnable = new Runnable() {
    @Override public void run() {
      throw new AssertionError();
    }
  };
  private OkHttpChannelBuilder channelBuilder = OkHttpChannelBuilder.forAddress("127.0.0.1", 1234)
      .usePlaintext()
      .executor(new FakeClock().getScheduledExecutorService()) // Executor unused
      .scheduledExecutorService(new FakeClock().getScheduledExecutorService()) // Executor unused
      .transportExecutor(executor)
      .flowControlWindow(INITIAL_WINDOW_SIZE);

  @After
  public void tearDown() {
    if (serverToClientPipe != null) {
      try {
        serverToClientPipe.sink().close();
      } catch (IOException ignored) {
        // The reader may already have closed the source with unread bytes remaining.
      }
    }
    try {
      executor.shutdownNow();
      executor.awaitTermination(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      // Ignore in a test and continue on as normal.
      Thread.currentThread().interrupt();
    }
  }

  private void initTransport() throws Exception {
    startTransport(
        DEFAULT_START_STREAM_ID, null, true, null, null);
  }

  private void initTransport(int startId) throws Exception {
    startTransport(startId, null, true, null, null);
  }

  private void initTransportWithRealReader() throws Exception {
    serverToClientPipe = new Pipe(64 * 1024);
    socket.setServerToClientPipe(serverToClientPipe);
    serverOut = new Buffer();
    serverFrameWriter = new Http2().newWriter(serverOut, false);
    startTransport(
        DEFAULT_START_STREAM_ID,
        null,
        true,
        null,
        null,
        false,
        new FakeVariant(Okio.buffer(serverToClientPipe.source()), frameWriter));
  }

  private void startTransport(int startId, @Nullable Runnable connectingCallback,
                              boolean waitingForConnected, String userAgent,
                              HostnameVerifier hostnameVerifier) throws Exception {
    startTransport(startId, connectingCallback, waitingForConnected, userAgent, hostnameVerifier,
            false);
  }

  private void startTransport(int startId, @Nullable Runnable connectingCallback,
                              boolean waitingForConnected, String userAgent,
                              HostnameVerifier hostnameVerifier, boolean useSslSocket)
          throws Exception {
    startTransport(
        startId,
        connectingCallback,
        waitingForConnected,
        userAgent,
        hostnameVerifier,
        useSslSocket,
        new FakeVariant(frameReader, frameWriter));
  }

  private void startTransport(int startId, @Nullable Runnable connectingCallback,
                              boolean waitingForConnected, String userAgent,
                              HostnameVerifier hostnameVerifier, boolean useSslSocket,
                              FakeVariant fakeVariant)
          throws Exception {
    connectedFuture = SettableFuture.create();
    final Ticker ticker = new Ticker() {
      @Override
      public long read() {
        return nanoTime;
      }
    };
    Supplier<Stopwatch> stopwatchSupplier = new Supplier<Stopwatch>() {
      @Override
      public Stopwatch get() {
        return Stopwatch.createUnstarted(ticker);
      }
    };
    channelBuilder.socketFactory(
            new FakeSocketFactory(useSslSocket ? new MockSslSocket(socket) : socket));
    if (hostnameVerifier != null) {
      channelBuilder = channelBuilder.hostnameVerifier(hostnameVerifier);
    }
    variant = fakeVariant;
    clientTransport = new OkHttpClientTransport(
        channelBuilder.buildTransportFactory(),
        userAgent,
        stopwatchSupplier,
        variant,
        connectingCallback,
        connectedFuture,
        tooManyPingsRunnable);
    clientTransport.start(transportListener);
    if (waitingForConnected) {
      connectedFuture.get(TIME_OUT_MS, TimeUnit.MILLISECONDS);
    }
    if (startId != DEFAULT_START_STREAM_ID) {
      clientTransport.setNextStreamId(startId);
    }
  }

  @Test
  public void testToString() throws Exception {
    InetSocketAddress address = InetSocketAddress.createUnresolved("hostname", 31415);
    clientTransport = new OkHttpClientTransport(
        channelBuilder.buildTransportFactory(),
        address,
        "hostname",
        /*userAgent=*/ null,
        EAG_ATTRS,
        NO_PROXY,
        tooManyPingsRunnable,
        null);
    String s = clientTransport.toString();
    assertTrue("Unexpected: " + s, s.contains("OkHttpClientTransport"));
    assertTrue("Unexpected: " + s, s.contains(address.toString()));
  }

  @Test
  public void testTransportExecutorWithTooFewThreads() throws Exception {
    ExecutorService fixedPoolExecutor = Executors.newFixedThreadPool(1);
    channelBuilder.transportExecutor(fixedPoolExecutor);
    InetSocketAddress address = InetSocketAddress.createUnresolved("hostname", 31415);
    clientTransport = new OkHttpClientTransport(
        channelBuilder.buildTransportFactory(),
        address,
        "hostname",
        null,
        EAG_ATTRS,
        NO_PROXY,
        tooManyPingsRunnable,
        null);
    clientTransport.start(transportListener);
    ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
    verify(transportListener, timeout(TIME_OUT_MS)).transportShutdown(statusCaptor.capture(),
        eq(new GoAwayDisconnectError(GrpcUtil.Http2Error.INTERNAL_ERROR)));
    Status capturedStatus = statusCaptor.getValue();
    assertEquals("Timed out waiting for second handshake thread. "
        + "The transport executor pool may have run out of threads",
        capturedStatus.getDescription());
  }

  /**
   * Test logging is functioning correctly for client received Http/2 frames. Not intended to test
   * actual frame content being logged.
   */
  @Test
  public void testClientHandlerFrameLogger() throws Exception {
    final List<LogRecord> logs = new ArrayList<>();
    Handler handler = new Handler() {
      @Override
      public void publish(LogRecord record) {
        logs.add(record);
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() throws SecurityException {
      }
    };
    logger.addHandler(handler);
    logger.setLevel(Level.ALL);

    initTransport();
    assertThat(logs).hasSize(1);
    LogRecord log = logs.remove(0);
    assertThat(log.getMessage()).startsWith(Direction.OUTBOUND + " SETTINGS: ack=false");
    assertThat(log.getLevel()).isEqualTo(Level.FINE);

    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.request(1);

    frameHandler().headers(false, false, 3, 0, grpcResponseHeaders(), HeadersMode.HTTP_20_HEADERS);
    assertThat(logs).hasSize(1);
    log = logs.remove(0);
    assertThat(log.getMessage()).startsWith(Direction.INBOUND + " HEADERS: streamId=" + 3);
    assertThat(log.getLevel()).isEqualTo(Level.FINE);

    final String message = "Hello Client";
    Buffer buffer = createMessageFrame(message);
    frameHandler().data(false, 3, buffer, (int) buffer.size(),
        (int) buffer.size());
    assertThat(logs).hasSize(1);
    log = logs.remove(0);
    assertThat(log.getMessage()).startsWith(Direction.INBOUND + " DATA: streamId=" + 3);
    assertThat(log.getLevel()).isEqualTo(Level.FINE);

    // At most 64 bytes of data frame will be logged.
    frameHandler().data(false, 3, createMessageFrame(new String(new char[1000])),
        1000, 1000);
    assertThat(logs).hasSize(1);
    log = logs.remove(0);
    String data = log.getMessage();
    assertThat(data).endsWith("...");
    assertThat(data.substring(data.indexOf("bytes="), data.indexOf("..."))).hasLength(64 * 2 + 6);

    // A SETTINGS ACK frame is sent out after receiving SETTINGS frame.
    frameHandler().settings(false, new Settings());
    assertThat(logs).hasSize(2);
    log = logs.remove(0);
    assertThat(log.getMessage()).startsWith(Direction.INBOUND + " SETTINGS: ack=false");
    assertThat(log.getLevel()).isEqualTo(Level.FINE);
    log = logs.remove(0);
    assertThat(log.getMessage()).startsWith(Direction.OUTBOUND + " SETTINGS: ack=true");
    assertThat(log.getLevel()).isEqualTo(Level.FINE);

    // A PING ACK frame is sent out after receiving PING frame.
    frameHandler().ping(false, 0, 0);
    assertThat(logs).hasSize(2);
    log = logs.remove(0);
    assertThat(log.getMessage()).startsWith(Direction.INBOUND + " PING: ack=false");
    assertThat(log.getLevel()).isEqualTo(Level.FINE);
    log = logs.remove(0);
    assertThat(log.getMessage()).startsWith(Direction.OUTBOUND + " PING: ack=true");
    assertThat(log.getLevel()).isEqualTo(Level.FINE);

    // As server push is not supported, a RST_STREAM is sent out after receiving PUSH_PROMISE frame.
    frameHandler().pushPromise(3, 3, grpcResponseHeaders());
    assertThat(logs).hasSize(2);
    log = logs.remove(0);
    assertThat(log.getMessage()).startsWith(Direction.INBOUND + " PUSH_PROMISE");
    assertThat(log.getLevel()).isEqualTo(Level.FINE);
    log = logs.remove(0);
    assertThat(log.getMessage()).startsWith(Direction.OUTBOUND + " RST_STREAM");
    assertThat(log.getLevel()).isEqualTo(Level.FINE);

    frameHandler().rstStream(3, ErrorCode.CANCEL);
    assertThat(logs).hasSize(1);
    log = logs.remove(0);
    assertThat(log.getMessage()).startsWith(Direction.INBOUND + " RST_STREAM");
    assertThat(log.getLevel()).isEqualTo(Level.FINE);

    // Outbound GO_AWAY is responded after receiving inbound GO_AWAY frame.
    frameHandler().goAway(3, ErrorCode.CANCEL, ByteString.EMPTY);
    assertThat(logs).hasSize(2);
    log = logs.remove(0);
    assertThat(log.getMessage()).startsWith(Direction.INBOUND + " GO_AWAY");
    assertThat(log.getLevel()).isEqualTo(Level.FINE);
    log = logs.remove(0);
    assertThat(log.getMessage()).startsWith(Direction.OUTBOUND + " GO_AWAY");
    assertThat(log.getLevel()).isEqualTo(Level.FINE);

    frameHandler().windowUpdate(3, 32);
    assertThat(logs).hasSize(1);
    log = logs.remove(0);
    assertThat(log.getMessage()).startsWith(Direction.INBOUND + " WINDOW_UPDATE");
    assertThat(log.getLevel()).isEqualTo(Level.FINE);

    logger.removeHandler(handler);
  }

  @Test
  public void maxMessageSizeShouldBeEnforced() throws Exception {
    channelBuilder.maxInboundMessageSize(1);
    initTransport();

    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.request(1);
    assertContainStream(3);
    frameHandler().headers(false, false, 3, 0, grpcResponseHeaders(), HeadersMode.HTTP_20_HEADERS);
    assertNotNull(listener.headers);

    // Receive the message.
    final String message = "Hello Client";
    Buffer buffer = createMessageFrame(message);
    frameHandler().data(false, 3, buffer, (int) buffer.size(),
        (int) buffer.size());

    listener.waitUntilStreamClosed();
    assertEquals(Code.RESOURCE_EXHAUSTED, listener.status.getCode());
    shutdownAndVerify();
  }

  @Test
  public void maxInboundMetadataSize_passedToFrameReader() throws Exception {
    channelBuilder.maxInboundMetadataSize(1234);
    initTransport();

    assertEquals(1234, variant.readerMaxHeaderListSize);
    shutdownAndVerify();
  }

  @Test
  public void maxInboundMetadataSize_withinSlack_failsStreamOnly() throws Exception {
    channelBuilder.maxInboundMetadataSize(1024);
    initTransportWithRealReader();
    assertEquals(1024, variant.readerMaxHeaderListSize);

    MockStreamListener listener1 = new MockStreamListener();
    ClientStream stream1 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream1.start(listener1);
    stream1.request(1);
    stream1.halfClose();
    assertContainStream(3);

    // 102 + (32 + 6 + 9076) = 9216 = 1024 + 8192 (exact slack boundary).
    serverFrameWriter.synReply(false, 3, responseHeadersWithValue(9076));
    flushServerFrames();

    listener1.waitUntilStreamClosed();
    assertNull(listener1.headers);
    assertEquals(Code.RESOURCE_EXHAUSTED, listener1.status.getCode());
    assertEquals(
        "Response header metadata larger than 1024: 9216",
        listener1.status.getDescription());
    verify(frameWriter, timeout(TIME_OUT_MS)).rstStream(eq(3), eq(ErrorCode.CANCEL));
    assertEquals(0, activeStreamCount());

    // Connection stays up and a subsequent stream still succeeds.
    MockStreamListener listener2 = new MockStreamListener();
    ClientStream stream2 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream2.start(listener2);
    stream2.request(1);
    stream2.halfClose();
    assertContainStream(5);

    serverFrameWriter.synReply(false, 5, grpcResponseHeaders());
    serverFrameWriter.synReply(true, 5, grpcResponseTrailers());
    flushServerFrames();

    listener2.waitUntilStreamClosed();
    assertEquals(Status.OK, listener2.status);
    assertNotNull(listener2.headers);
    verify(frameWriter, never()).rstStream(eq(5), any(ErrorCode.class));
    verify(frameWriter, never()).goAway(anyInt(), any(ErrorCode.class), any(byte[].class));
    verify(transportListener, never())
        .transportShutdown(any(Status.class), any(DisconnectError.class));
    verify(transportListener, never()).transportTerminated();
    shutdownAndVerifyRealReader();
  }

  @Test
  public void maxInboundMetadataSize_wireSizeExceedsLimitPlusSlack_closesConnection()
      throws Exception {
    channelBuilder.maxInboundMetadataSize(1024);
    initTransportWithRealReader();

    MockStreamListener listener1 = new MockStreamListener();
    ClientStream stream1 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream1.start(listener1);
    stream1.request(1);
    MockStreamListener listener2 = new MockStreamListener();
    ClientStream stream2 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream2.start(listener2);
    stream2.request(1);
    assertEquals(2, activeStreamCount());
    assertContainStream(3);
    assertContainStream(5);

    // Dynamic table size updates (0x20) produce no headers; 8192 + 1025 = 9217 > 1024 + 8192.
    writeFrameHeader(serverOut, 8192, TYPE_HEADERS, FLAG_NONE, 3);
    serverOut.write(repeatedBytes(0x20, 8192));
    writeFrameHeader(serverOut, 1025, TYPE_CONTINUATION, FLAG_END_HEADERS, 3);
    flushServerFrames();

    verifyFrameHandlerFailure(
        "Header block size exceeded max allowed size (9216)", listener1, listener2);
  }

  @Test
  public void maxInboundMetadataSize_decodedSizeExceedsLimitPlusSlack_closesConnection()
      throws Exception {
    channelBuilder.maxInboundMetadataSize(1024);
    initTransportWithRealReader();

    MockStreamListener listener1 = new MockStreamListener();
    ClientStream stream1 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream1.start(listener1);
    stream1.request(1);
    MockStreamListener listener2 = new MockStreamListener();
    ClientStream stream2 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream2.start(listener2);
    stream2.request(1);
    assertEquals(2, activeStreamCount());
    assertContainStream(3);
    assertContainStream(5);

    // 0x88 is static table entry ":status: 200" (42 octets); 220 * 42 = 9240 > 1024 + 8192.
    writeFrameHeader(serverOut, 220, TYPE_HEADERS, FLAG_END_HEADERS, 3);
    serverOut.write(repeatedBytes(0x88, 220));
    flushServerFrames();

    verifyFrameHandlerFailure(
        "Header list size exceeded max allowed size (9216)", listener1, listener2);
  }

  @Test
  public void defaultMaxInboundMetadataSize_oversizedContinuationFrame_closesConnection()
      throws Exception {
    initTransportWithRealReader();
    assertEquals(Integer.MAX_VALUE, variant.readerMaxHeaderListSize);

    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.request(1);
    assertContainStream(3);

    writeFrameHeader(serverOut, 0, TYPE_HEADERS, FLAG_NONE, 3);
    writeFrameHeader(serverOut, 16385, TYPE_CONTINUATION, FLAG_END_HEADERS, 3);
    flushServerFrames();

    verifyFrameHandlerFailure("FRAME_SIZE_ERROR: 16385", listener);
  }

  @Test
  public void defaultMaxInboundMetadataSize_tooManySmallHeaderFragments_closesConnection()
      throws Exception {
    initTransportWithRealReader();
    assertEquals(Integer.MAX_VALUE, variant.readerMaxHeaderListSize);

    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.request(1);
    assertContainStream(3);

    // 17 small non-final fragments (HEADERS + 16 CONTINUATION frames).
    writeFrameHeader(serverOut, 0, TYPE_HEADERS, FLAG_NONE, 3);
    for (int i = 0; i < 16; i++) {
      writeFrameHeader(serverOut, 0, TYPE_CONTINUATION, FLAG_NONE, 3);
    }
    flushServerFrames();

    verifyFrameHandlerFailure("ENHANCE_YOUR_CALM: too many small header block fragments", listener);
  }

  @Test
  public void defaultMaxInboundMetadataSize_acceptsLargeResponseHeaders() throws Exception {
    initTransportWithRealReader();
    assertEquals(Integer.MAX_VALUE, variant.readerMaxHeaderListSize);

    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.request(1);
    stream.halfClose();
    assertContainStream(3);

    String largeValue = repeatedAscii('a', 20000);
    serverFrameWriter.synReply(false, 3, responseHeadersWithValue(20000));
    // Verify the encoded header block spanned HEADERS + CONTINUATION (> 16 KiB frame payload).
    assertThat(serverOut.size()).isGreaterThan(16384L + 9);
    serverFrameWriter.synReply(true, 3, grpcResponseTrailers());
    flushServerFrames();

    listener.waitUntilStreamClosed();
    assertEquals(Status.OK, listener.status);
    assertNotNull(listener.headers);
    assertEquals(
        largeValue,
        listener.headers.get(Metadata.Key.of("custom", Metadata.ASCII_STRING_MARSHALLER)));
    verify(frameWriter, never()).goAway(anyInt(), any(ErrorCode.class), any(byte[].class));
    verify(transportListener, never())
        .transportShutdown(any(Status.class), any(DisconnectError.class));
    verify(transportListener, never()).transportTerminated();
    shutdownAndVerifyRealReader();
  }

  @Test
  public void includeInitialWindowSizeInFirstSettings() throws Exception {
    channelBuilder.flowControlWindow(65535);
    initTransport();

    ArgumentCaptor<Settings> settings = ArgumentCaptor.forClass(Settings.class);
    verify(frameWriter, timeout(TIME_OUT_MS)).settings(settings.capture());
    assertEquals(65535, settings.getValue().get(7));
  }

  /**
   * A "large" window size is anything over 65535 (the starting size for any connection-level
   * flow control value).
   */
  @Test
  public void includeInitialWindowSizeInFirstSettings_largeWindowSize() throws Exception {
    channelBuilder.flowControlWindow(75535); // 65535 + 10000
    initTransport();

    ArgumentCaptor<Settings> settings = ArgumentCaptor.forClass(Settings.class);
    verify(frameWriter, timeout(TIME_OUT_MS)).settings(settings.capture());
    assertEquals(75535, settings.getValue().get(7));

    verify(frameWriter, timeout(TIME_OUT_MS)).windowUpdate(0, 10000);
  }

  /**
   * When nextFrame throws IOException, the transport should be aborted.
   */
  @Test
  public void nextFrameThrowIoException() throws Exception {
    initTransport();
    MockStreamListener listener1 = new MockStreamListener();
    MockStreamListener listener2 = new MockStreamListener();
    ClientStream stream1 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream1.start(listener1);
    stream1.request(1);
    ClientStream stream2 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream2.start(listener2);
    stream2.request(1);
    assertEquals(2, activeStreamCount());
    assertContainStream(3);
    assertContainStream(5);
    frameReader.throwIoExceptionForNextFrame();
    listener1.waitUntilStreamClosed();
    listener2.waitUntilStreamClosed();

    assertEquals(0, activeStreamCount());
    assertEquals(Status.INTERNAL.getCode(), listener1.status.getCode());
    assertEquals(NETWORK_ISSUE_MESSAGE, listener1.status.getCause().getMessage());
    assertEquals(Status.INTERNAL.getCode(), listener2.status.getCode());
    assertEquals(NETWORK_ISSUE_MESSAGE, listener2.status.getCause().getMessage());
    verify(transportListener, timeout(TIME_OUT_MS)).transportShutdown(isA(Status.class),
        any(DisconnectError.class));
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    shutdownAndVerify();
  }

  /**
   * Test that even if an Error is thrown from the reading loop of the transport,
   * it can still clean up and call transportShutdown() and transportTerminated() as expected
   * by the channel.
   */
  @Test
  public void nextFrameThrowsError() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.request(1);
    assertEquals(1, activeStreamCount());
    assertContainStream(3);
    frameReader.throwErrorForNextFrame();
    listener.waitUntilStreamClosed();

    assertEquals(0, activeStreamCount());
    assertEquals(Status.INTERNAL.getCode(), listener.status.getCode());
    assertEquals(ERROR_MESSAGE, listener.status.getCause().getMessage());
    verify(transportListener, timeout(TIME_OUT_MS)).transportShutdown(isA(Status.class),
        any(DisconnectError.class));
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    shutdownAndVerify();
  }

  @Test
  public void nextFrameReturnFalse() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.request(1);
    frameReader.nextFrameAtEndOfStream();
    listener.waitUntilStreamClosed();
    assertEquals(Status.UNAVAILABLE.getCode(), listener.status.getCode());
    verify(transportListener, timeout(TIME_OUT_MS)).transportShutdown(isA(Status.class),
        any(DisconnectError.class));
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    shutdownAndVerify();
  }

  /**
   * Regression test for b/427727093. While startGoAway() is failing the active streams, a stream
   * listener that runs inline (e.g., the application uses a direct executor) cancels another
   * stream on the same transport. That reentrantly calls finishStream(), which used to remove the
   * other stream from the streams map while startGoAway() was still iterating it.
   */
  @Test
  public void startGoAway_listenerCancelsAnotherActiveStreamInline() throws Exception {
    initTransport();
    CancelOnCloseListener listener1 = new CancelOnCloseListener();
    MockStreamListener listener2 = new MockStreamListener();
    startStream(listener1);
    ClientStream stream2 = startStream(listener2);
    listener1.streamToCancel = stream2;
    assertEquals(2, activeStreamCount());
    // HashMap iterates Integer keys 3 then 5, so stream1 (id 3) is failed first.
    assertContainStream(3);
    assertContainStream(5);

    // Same code path as ClientFrameHandler.run() when the reader loop ends with an exception.
    clientTransport.onException(new IOException(NETWORK_ISSUE_MESSAGE));

    listener1.waitUntilStreamClosed();
    listener2.waitUntilStreamClosed();
    assertEquals(0, activeStreamCount());
    assertEquals(Status.UNAVAILABLE.getCode(), listener1.status.getCode());
    assertEquals(REFUSED, listener1.rpcProgress);
    verify(transportListener, timeout(TIME_OUT_MS)).transportShutdown(isA(Status.class),
        any(DisconnectError.class));
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    shutdownAndVerify();
  }

  /**
   * While startGoAway() is failing the active streams, a listener cancels another active stream.
   * finishStream() then calls startPendingStreams(), which must not start a pending stream on a
   * transport that is going away; the pending stream must be failed as MISCARRIED instead.
   */
  @Test
  public void startGoAway_listenerCancelsActiveStreamInline_doesNotStartPendingStream()
      throws Exception {
    initTransport();
    setMaxConcurrentStreams(2);
    CancelOnCloseListener listener1 = new CancelOnCloseListener();
    MockStreamListener listener2 = new MockStreamListener();
    MockStreamListener listener3 = new MockStreamListener();
    startStream(listener1);
    ClientStream stream2 = startStream(listener2);
    listener1.streamToCancel = stream2;
    // The third stream should be pending.
    startStream(listener3);
    waitForStreamPending(1);
    assertEquals(2, activeStreamCount());

    clientTransport.onException(new IOException(NETWORK_ISSUE_MESSAGE));

    listener1.waitUntilStreamClosed();
    listener2.waitUntilStreamClosed();
    listener3.waitUntilStreamClosed();
    assertEquals(0, activeStreamCount());
    assertEquals(0, clientTransport.getPendingStreamSize());
    assertEquals(Status.UNAVAILABLE.getCode(), listener3.status.getCode());
    assertEquals(MISCARRIED, listener3.rpcProgress);
    verify(frameWriter, never())
        .synStream(anyBoolean(), anyBoolean(), eq(7), anyInt(), anyListHeader());
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    shutdownAndVerify();
  }

  /**
   * While startGoAway() is failing the pending streams, a pending stream's listener cancels
   * another pending stream, which used to remove it from pendingStreams while startGoAway() was
   * iterating it.
   */
  @Test
  public void startGoAway_pendingStreamListenerCancelsAnotherPendingStreamInline()
      throws Exception {
    initTransport();
    setMaxConcurrentStreams(0);
    CancelOnCloseListener listener1 = new CancelOnCloseListener();
    MockStreamListener listener2 = new MockStreamListener();
    MockStreamListener listener3 = new MockStreamListener();
    startStream(listener1);
    startStream(listener2);
    ClientStream stream3 = startStream(listener3);
    listener1.streamToCancel = stream3;
    waitForStreamPending(3);

    clientTransport.onException(new IOException(NETWORK_ISSUE_MESSAGE));

    listener1.waitUntilStreamClosed();
    listener2.waitUntilStreamClosed();
    listener3.waitUntilStreamClosed();
    assertEquals(0, clientTransport.getPendingStreamSize());
    assertEquals(Status.UNAVAILABLE.getCode(), listener1.status.getCode());
    assertEquals(MISCARRIED, listener1.rpcProgress);
    assertEquals(Status.UNAVAILABLE.getCode(), listener2.status.getCode());
    assertEquals(MISCARRIED, listener2.rpcProgress);
    assertEquals(Status.CANCELLED.getCode(), listener3.status.getCode());
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    shutdownAndVerify();
  }

  /** Same as the startGoAway() variant, for the active-stream loop in shutdownNow(). */
  @Test
  public void shutdownNow_listenerCancelsAnotherActiveStreamInline() throws Exception {
    initTransport();
    CancelOnCloseListener listener1 = new CancelOnCloseListener();
    MockStreamListener listener2 = new MockStreamListener();
    startStream(listener1);
    ClientStream stream2 = startStream(listener2);
    listener1.streamToCancel = stream2;
    assertEquals(2, activeStreamCount());

    clientTransport.shutdownNow(Status.UNAVAILABLE.withDescription("shutdownNow"));

    listener1.waitUntilStreamClosed();
    listener2.waitUntilStreamClosed();
    assertEquals(0, activeStreamCount());
    assertEquals(Status.UNAVAILABLE.getCode(), listener1.status.getCode());
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    shutdownAndVerify();
  }

  /** Same as the startGoAway() variant, for the pending-stream loop in shutdownNow(). */
  @Test
  public void shutdownNow_pendingStreamListenerCancelsAnotherPendingStreamInline()
      throws Exception {
    initTransport();
    setMaxConcurrentStreams(0);
    CancelOnCloseListener listener1 = new CancelOnCloseListener();
    MockStreamListener listener2 = new MockStreamListener();
    MockStreamListener listener3 = new MockStreamListener();
    startStream(listener1);
    startStream(listener2);
    ClientStream stream3 = startStream(listener3);
    listener1.streamToCancel = stream3;
    waitForStreamPending(3);

    clientTransport.shutdownNow(Status.UNAVAILABLE.withDescription("shutdownNow"));

    listener1.waitUntilStreamClosed();
    listener2.waitUntilStreamClosed();
    listener3.waitUntilStreamClosed();
    assertEquals(0, clientTransport.getPendingStreamSize());
    assertEquals(Status.UNAVAILABLE.getCode(), listener1.status.getCode());
    assertEquals(MISCARRIED, listener1.rpcProgress);
    assertEquals(Status.UNAVAILABLE.getCode(), listener2.status.getCode());
    assertEquals(MISCARRIED, listener2.rpcProgress);
    assertEquals(Status.CANCELLED.getCode(), listener3.status.getCode());
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    shutdownAndVerify();
  }

  private ClientStream startStream(ClientStreamListener listener) {
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    return stream;
  }

  /**
   * Cancels {@link #streamToCancel} from inside {@link #closed}, i.e., inline on the thread that
   * is closing this stream while holding the transport lock, like an application callback running
   * on a direct executor.
   */
  private static class CancelOnCloseListener extends MockStreamListener {
    ClientStream streamToCancel;

    @Override
    public void closed(Status status, RpcProgress rpcProgress, Metadata trailers) {
      super.closed(status, rpcProgress, trailers);
      streamToCancel.cancel(Status.CANCELLED.withDescription("cancelled by another listener"));
    }
  }

  @Test
  public void readMessages() throws Exception {
    initTransport();
    final int numMessages = 10;
    final String message = "Hello Client";
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.request(numMessages);
    assertContainStream(3);
    frameHandler().headers(false, false, 3, 0, grpcResponseHeaders(), HeadersMode.HTTP_20_HEADERS);
    assertNotNull(listener.headers);
    for (int i = 0; i < numMessages; i++) {
      Buffer buffer = createMessageFrame(message + i);
      frameHandler().data(false, 3, buffer, (int) buffer.size(),
          (int) buffer.size());
    }
    frameHandler().headers(true, true, 3, 0, grpcResponseTrailers(), HeadersMode.HTTP_20_HEADERS);
    listener.waitUntilStreamClosed();
    assertEquals(Status.OK, listener.status);
    assertNotNull(listener.trailers);
    assertEquals(numMessages, listener.messages.size());
    for (int i = 0; i < numMessages; i++) {
      assertEquals(message + i, listener.messages.get(i));
    }
    shutdownAndVerify();
  }

  @Test
  public void receivedHeadersForInvalidStreamShouldKillConnection() throws Exception {
    initTransport();
    // Empty headers block without correct content type or status
    frameHandler().headers(false, false, 3, 0, new ArrayList<Header>(),
        HeadersMode.HTTP_20_HEADERS);
    verify(frameWriter, timeout(TIME_OUT_MS))
        .goAway(eq(0), eq(ErrorCode.PROTOCOL_ERROR), any(byte[].class));
    verify(transportListener).transportShutdown(isA(Status.class),
        any(DisconnectError.class));
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    shutdownAndVerify();
  }

  @Test
  public void receivedDataForInvalidStreamShouldKillConnection() throws Exception {
    initTransport();
    frameHandler().data(false, 3, createMessageFrame(new String(new char[1000])),
        1000, 1000);
    verify(frameWriter, timeout(TIME_OUT_MS))
        .goAway(eq(0), eq(ErrorCode.PROTOCOL_ERROR), any(byte[].class));
    verify(transportListener).transportShutdown(isA(Status.class),
        any(DisconnectError.class));
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    shutdownAndVerify();
  }

  @Test
  public void invalidInboundHeadersCancelStream() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.request(1);
    assertContainStream(3);
    // Headers block without correct content type or status
    frameHandler().headers(false, false, 3, 0, Arrays.asList(new Header("random", "4")),
        HeadersMode.HTTP_20_HEADERS);
    // Now wait to receive 1000 bytes of data so we can have a better error message before
    // cancelling the streaam.
    frameHandler().data(false, 3,
        createMessageFrame(new String(new char[1000])), 1000, 1000);
    verify(frameWriter, timeout(TIME_OUT_MS)).rstStream(eq(3), eq(ErrorCode.CANCEL));
    assertNull(listener.headers);
    assertEquals(Status.INTERNAL.getCode(), listener.status.getCode());
    assertNotNull(listener.trailers);
    assertEquals("4", listener.trailers
        .get(Metadata.Key.of("random", Metadata.ASCII_STRING_MARSHALLER)));
    shutdownAndVerify();
  }

  @Test
  public void invalidInboundTrailersPropagateToMetadata() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.request(1);
    assertContainStream(3);
    // Headers block with EOS without correct content type or status
    frameHandler().headers(true, true, 3, 0, Arrays.asList(new Header("random", "4")),
        HeadersMode.HTTP_20_HEADERS);
    assertNull(listener.headers);
    assertEquals(Status.INTERNAL.getCode(), listener.status.getCode());
    assertNotNull(listener.trailers);
    assertEquals("4", listener.trailers
        .get(Metadata.Key.of("random", Metadata.ASCII_STRING_MARSHALLER)));
    shutdownAndVerify();
  }

  @Test
  public void readStatus() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    assertContainStream(3);
    frameHandler().headers(true, true, 3, 0, grpcResponseTrailers(), HeadersMode.HTTP_20_HEADERS);
    listener.waitUntilStreamClosed();
    assertEquals(Status.Code.OK, listener.status.getCode());
    shutdownAndVerify();
  }

  @Test
  public void receiveReset() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    assertContainStream(3);
    frameHandler().rstStream(3, ErrorCode.PROTOCOL_ERROR);
    listener.waitUntilStreamClosed();

    assertThat(listener.status.getDescription()).contains("Rst Stream");
    assertThat(listener.status.getCode()).isEqualTo(Code.INTERNAL);
    shutdownAndVerify();
  }


  @Test
  public void receiveResetNoError() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    assertContainStream(3);
    frameHandler().headers(false, false, 3, 0, grpcResponseHeaders(), HeadersMode.HTTP_20_HEADERS);
    Buffer buffer = createMessageFrame("a message");
    frameHandler().data(false, 3, buffer, (int) buffer.size(),
        (int) buffer.size());
    frameHandler().headers(true, true, 3, 0, grpcResponseTrailers(), HeadersMode.HTTP_20_HEADERS);
    frameHandler().rstStream(3, ErrorCode.NO_ERROR);
    stream.request(1);
    listener.waitUntilStreamClosed();

    assertTrue(listener.status.isOk());
    shutdownAndVerify();
  }

  @Test
  public void cancelStream() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    getStream(3).cancel(Status.CANCELLED);
    verify(frameWriter, timeout(TIME_OUT_MS)).rstStream(eq(3), eq(ErrorCode.CANCEL));
    listener.waitUntilStreamClosed();
    assertEquals(OkHttpClientTransport.toGrpcStatus(ErrorCode.CANCEL).getCode(),
        listener.status.getCode());
    shutdownAndVerify();
  }

  @Test
  public void addDefaultUserAgent() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    Header userAgentHeader = new Header(GrpcUtil.USER_AGENT_KEY.name(),
            GrpcUtil.getGrpcUserAgent("okhttp", null));
    List<Header> expectedHeaders = Arrays.asList(HTTP_SCHEME_HEADER, METHOD_HEADER,
            new Header(Header.TARGET_AUTHORITY, "notarealauthority:80"),
            new Header(Header.TARGET_PATH, "/" + method.getFullMethodName()),
            userAgentHeader, CONTENT_TYPE_HEADER, TE_HEADER);
    verify(frameWriter, timeout(TIME_OUT_MS))
        .synStream(eq(false), eq(false), eq(3), eq(0), eq(expectedHeaders));
    getStream(3).cancel(Status.CANCELLED);
    shutdownAndVerify();
  }

  @Test
  public void overrideDefaultUserAgent() throws Exception {
    startTransport(3, null, true, "fakeUserAgent", null);
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    List<Header> expectedHeaders = Arrays.asList(HTTP_SCHEME_HEADER, METHOD_HEADER,
        new Header(Header.TARGET_AUTHORITY, "notarealauthority:80"),
        new Header(Header.TARGET_PATH, "/" + method.getFullMethodName()),
        new Header(GrpcUtil.USER_AGENT_KEY.name(),
            GrpcUtil.getGrpcUserAgent("okhttp", "fakeUserAgent")),
        CONTENT_TYPE_HEADER, TE_HEADER);
    verify(frameWriter, timeout(TIME_OUT_MS))
        .synStream(eq(false), eq(false), eq(3), eq(0), eq(expectedHeaders));
    getStream(3).cancel(Status.CANCELLED);
    shutdownAndVerify();
  }

  @Test
  public void cancelStreamForDeadlineExceeded() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    getStream(3).cancel(Status.DEADLINE_EXCEEDED);
    verify(frameWriter, timeout(TIME_OUT_MS)).rstStream(eq(3), eq(ErrorCode.CANCEL));
    listener.waitUntilStreamClosed();
    shutdownAndVerify();
  }

  @Test
  public void writeMessage() throws Exception {
    initTransport();
    final String message = "Hello Server";
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    InputStream input = new ByteArrayInputStream(message.getBytes(UTF_8));
    assertEquals(12, input.available());
    stream.writeMessage(input);
    stream.flush();
    verify(frameWriter, timeout(TIME_OUT_MS))
        .data(eq(false), eq(3), any(Buffer.class), eq(12 + HEADER_LENGTH));
    Buffer sentFrame = capturedBuffer.poll();
    assertEquals(createMessageFrame(message), sentFrame);
    stream.cancel(Status.CANCELLED);
    shutdownAndVerify();
  }

  @Test
  public void perRpcAuthoritySpecified_verificationSkippedInPlainTextConnection()
          throws Exception {
    initTransport();
    final String message = "Hello Server";
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
            clientTransport.newStream(method, new Metadata(),
                    CallOptions.DEFAULT.withAuthority("some-authority"), tracers);
    stream.start(listener);
    InputStream input = new ByteArrayInputStream(message.getBytes(UTF_8));
    assertEquals(12, input.available());
    stream.writeMessage(input);
    stream.flush();
    verify(frameWriter, timeout(TIME_OUT_MS))
            .data(eq(false), eq(3), any(Buffer.class), eq(12 + HEADER_LENGTH));
    Buffer sentFrame = capturedBuffer.poll();
    assertEquals(createMessageFrame(message), sentFrame);
    stream.cancel(Status.CANCELLED);
    shutdownAndVerify();
  }

  @Test
  public void perRpcAuthoritySpecified_hostnameVerification_ignoredForNonSslSocket()
          throws Exception {
    startTransport(
            DEFAULT_START_STREAM_ID, null, true, null,
            (hostname, session) -> false, false);
    ClientStream unused =
            clientTransport.newStream(method, new Metadata(),
                    CallOptions.DEFAULT.withAuthority("some-authority"), tracers);
    shutdownAndVerify();
  }

  @Test
  public void perRpcAuthoritySpecified_hostnameVerification_SslSocket_successCase()
          throws Exception {
    startTransport(
            DEFAULT_START_STREAM_ID, null, true, null,
            (hostname, session) -> true, true);
    ClientStream unused =
            clientTransport.newStream(method, new Metadata(),
                    CallOptions.DEFAULT.withAuthority("some-authority"), tracers);
    shutdownAndVerify();
  }

  @Test
  public void perRpcAuthoritySpecified_hostnameVerification_SslSocket_flagDisabled()
          throws Exception {
    startTransport(
            DEFAULT_START_STREAM_ID, null, true, null,
            (hostname, session) -> false, true);
    ClientStream clientStream =
            clientTransport.newStream(method, new Metadata(),
                    CallOptions.DEFAULT.withAuthority("some-authority"), tracers);
    assertThat(clientStream).isInstanceOf(OkHttpClientStream.class);
    shutdownAndVerify();
  }

  @Test
  public void transportTracer_windowSizeDefault() throws Exception {
    initTransport();
    TransportStats stats = getTransportStats(clientTransport);
    assertEquals(INITIAL_WINDOW_SIZE / 2, stats.remoteFlowControlWindow); // Lower bound
    assertEquals(INITIAL_WINDOW_SIZE, stats.localFlowControlWindow);
  }

  @Test
  public void transportTracer_windowSize_remote() throws Exception {
    initTransport();
    TransportStats before = getTransportStats(clientTransport);
    assertEquals(INITIAL_WINDOW_SIZE / 2, before.remoteFlowControlWindow); // Lower bound
    assertEquals(INITIAL_WINDOW_SIZE, before.localFlowControlWindow);

    frameHandler().windowUpdate(0, 1000);
    TransportStats after = getTransportStats(clientTransport);
    assertEquals(INITIAL_WINDOW_SIZE / 2, after.remoteFlowControlWindow);
    assertEquals(INITIAL_WINDOW_SIZE + 1000, after.localFlowControlWindow);
  }

  @Test
  public void windowUpdate() throws Exception {
    initTransport();
    MockStreamListener listener1 = new MockStreamListener();
    MockStreamListener listener2 = new MockStreamListener();
    ClientStream stream1 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream1.start(listener1);
    stream1.request(2);

    ClientStream stream2 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream2.start(listener2);
    stream2.request(2);
    assertEquals(2, activeStreamCount());
    stream1 = getStream(3);
    stream2 = getStream(5);

    frameHandler().headers(false, false, 3, 0, grpcResponseHeaders(), HeadersMode.HTTP_20_HEADERS);
    frameHandler().headers(false, false, 5, 0, grpcResponseHeaders(), HeadersMode.HTTP_20_HEADERS);

    int messageLength = INITIAL_WINDOW_SIZE / 4;
    byte[] fakeMessage = new byte[messageLength];
    int paddingLength = 2;

    // Stream 1 receives a message
    Buffer buffer = createMessageFrame(fakeMessage, paddingLength);
    int messageFrameLength = (int) buffer.size();
    frameHandler().data(false, 3, buffer, messageFrameLength - paddingLength,
        messageFrameLength);

    // Stream 2 receives a message
    buffer = createMessageFrame(fakeMessage, paddingLength);
    frameHandler().data(false, 5, buffer, messageFrameLength - paddingLength,
        messageFrameLength);

    verify(frameWriter, timeout(TIME_OUT_MS))
        .windowUpdate(eq(0), eq((long) 2 * messageFrameLength));
    reset(frameWriter);

    // Stream 1 receives another message
    buffer = createMessageFrame(fakeMessage);
    messageFrameLength = (int) buffer.size();
    frameHandler().data(false, 3, buffer, messageFrameLength, messageFrameLength);

    verify(frameWriter, timeout(TIME_OUT_MS))
        .windowUpdate(eq(3), eq((long) 2 * messageFrameLength + paddingLength));

    // Stream 2 receives another message
    buffer = createMessageFrame(fakeMessage);
    frameHandler().data(false, 5, buffer, messageFrameLength, messageFrameLength);

    verify(frameWriter, timeout(TIME_OUT_MS))
        .windowUpdate(eq(5), eq((long) 2 * messageFrameLength + paddingLength));
    verify(frameWriter, timeout(TIME_OUT_MS))
        .windowUpdate(eq(0), eq((long) 2 * messageFrameLength));

    stream1.cancel(Status.CANCELLED);
    verify(frameWriter, timeout(TIME_OUT_MS)).rstStream(eq(3), eq(ErrorCode.CANCEL));
    listener1.waitUntilStreamClosed();
    assertEquals(OkHttpClientTransport.toGrpcStatus(ErrorCode.CANCEL).getCode(),
        listener1.status.getCode());

    stream2.cancel(Status.CANCELLED);
    verify(frameWriter, timeout(TIME_OUT_MS)).rstStream(eq(5), eq(ErrorCode.CANCEL));
    listener2.waitUntilStreamClosed();
    assertEquals(OkHttpClientTransport.toGrpcStatus(ErrorCode.CANCEL).getCode(),
        listener2.status.getCode());
    shutdownAndVerify();
  }

  @Test
  public void windowUpdateWithInboundFlowControl() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    int messageLength = INITIAL_WINDOW_SIZE / 2 + 1;
    byte[] fakeMessage = new byte[messageLength];

    frameHandler().headers(false, false, 3, 0, grpcResponseHeaders(), HeadersMode.HTTP_20_HEADERS);
    Buffer buffer = createMessageFrame(fakeMessage);
    long messageFrameLength = buffer.size();
    frameHandler().data(false, 3, buffer, (int) messageFrameLength,
        (int) messageFrameLength);
    ArgumentCaptor<Integer> idCaptor = ArgumentCaptor.forClass(Integer.class);
    verify(frameWriter, timeout(TIME_OUT_MS)).windowUpdate(
        idCaptor.capture(), eq(messageFrameLength));
    // Should only send window update for the connection.
    assertEquals(1, idCaptor.getAllValues().size());
    assertEquals(0, (int)idCaptor.getValue());

    stream.request(1);
    // We return the bytes for the stream window as we read the message.
    verify(frameWriter, timeout(TIME_OUT_MS)).windowUpdate(eq(3), eq(messageFrameLength));

    getStream(3).cancel(Status.CANCELLED);
    verify(frameWriter, timeout(TIME_OUT_MS)).rstStream(eq(3), eq(ErrorCode.CANCEL));
    listener.waitUntilStreamClosed();
    assertEquals(OkHttpClientTransport.toGrpcStatus(ErrorCode.CANCEL).getCode(),
        listener.status.getCode());
    shutdownAndVerify();
  }

  /**
   * Outbound flow control where the initial flow control window stays at the default size of 65535.
   */
  @Test
  public void outboundFlowControl() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);

    // Outbound window always starts at 65535 until changed by Settings.INITIAL_WINDOW_SIZE
    int initialOutboundWindowSize = 65535;
    int messageLength = initialOutboundWindowSize / 2 + 1;

    // The first message should be sent out.
    InputStream input = new ByteArrayInputStream(new byte[messageLength]);
    stream.writeMessage(input);
    stream.flush();
    verify(frameWriter, timeout(TIME_OUT_MS)).data(
        eq(false), eq(3), any(Buffer.class), eq(messageLength + HEADER_LENGTH));

    // The second message should be partially sent out.
    input = new ByteArrayInputStream(new byte[messageLength]);
    stream.writeMessage(input);
    stream.flush();
    int partiallySentSize = initialOutboundWindowSize - messageLength - HEADER_LENGTH;
    verify(frameWriter, timeout(TIME_OUT_MS))
        .data(eq(false), eq(3), any(Buffer.class), eq(partiallySentSize));

    // Get more credit so the rest of the data should be sent out.
    frameHandler().windowUpdate(3, initialOutboundWindowSize);
    frameHandler().windowUpdate(0, initialOutboundWindowSize);
    verify(frameWriter, timeout(TIME_OUT_MS)).data(
        eq(false), eq(3), any(Buffer.class),
        eq(messageLength + HEADER_LENGTH - partiallySentSize));

    stream.cancel(Status.CANCELLED);
    listener.waitUntilStreamClosed();
    shutdownAndVerify();
  }

  /**
   * The server closes the call while the client's END_STREAM is still queued in the outbound flow
   * controller. That END_STREAM will never be written, so the client must reset the stream;
   * otherwise the server never sees the stream close.
   */
  @Test
  public void serverClosesWhileEndOfStreamBlockedByFlowControl_sendsReset() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);

    // Larger than the outbound window, so the tail of the message stays queued.
    stream.writeMessage(new ByteArrayInputStream(new byte[INITIAL_WINDOW_SIZE]));
    stream.flush();
    verify(frameWriter, timeout(TIME_OUT_MS))
        .data(eq(false), eq(3), any(Buffer.class), eq(INITIAL_WINDOW_SIZE));
    // END_STREAM is queued behind the tail.
    stream.halfClose();

    frameHandler().headers(true, true, 3, 0, grpcResponseTrailers(), HeadersMode.HTTP_20_HEADERS);
    listener.waitUntilStreamClosed();

    assertEquals(Status.Code.OK, listener.status.getCode());
    verify(frameWriter, timeout(TIME_OUT_MS)).rstStream(eq(3), eq(ErrorCode.CANCEL));
    verify(frameWriter, never()).data(eq(true), eq(3), any(Buffer.class), anyInt());
    shutdownAndVerify();
  }

  @Test
  public void serverClosesAfterEndOfStreamSent_noReset() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);

    stream.writeMessage(new ByteArrayInputStream(new byte[10]));
    stream.halfClose();
    verify(frameWriter, timeout(TIME_OUT_MS))
        .data(eq(true), eq(3), any(Buffer.class), eq(10 + HEADER_LENGTH));

    frameHandler().headers(true, true, 3, 0, grpcResponseTrailers(), HeadersMode.HTTP_20_HEADERS);
    listener.waitUntilStreamClosed();

    assertEquals(Status.Code.OK, listener.status.getCode());
    verify(frameWriter, never()).rstStream(eq(3), any(ErrorCode.class));
    shutdownAndVerify();
  }

  /**
   * Outbound flow control where the initial window size is reduced before a stream is started.
   */
  @Test
  public void outboundFlowControl_smallWindowSize() throws Exception {
    initTransport();

    int initialOutboundWindowSize = 100;
    setInitialWindowSize(initialOutboundWindowSize);

    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
            clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);

    int messageLength = 75;
    // The first message should be sent out.
    InputStream input = new ByteArrayInputStream(new byte[messageLength]);
    stream.writeMessage(input);
    stream.flush();
    verify(frameWriter, timeout(TIME_OUT_MS)).data(
            eq(false), eq(3), any(Buffer.class), eq(messageLength + HEADER_LENGTH));

    // The second message should be partially sent out.
    input = new ByteArrayInputStream(new byte[messageLength]);
    stream.writeMessage(input);
    stream.flush();
    int partiallySentSize = initialOutboundWindowSize - messageLength - HEADER_LENGTH;
    verify(frameWriter, timeout(TIME_OUT_MS))
            .data(eq(false), eq(3), any(Buffer.class), eq(partiallySentSize));

    // Get more credit so the rest of the data should be sent out.
    frameHandler().windowUpdate(3, initialOutboundWindowSize);
    verify(frameWriter, timeout(TIME_OUT_MS)).data(
            eq(false), eq(3), any(Buffer.class),
            eq(messageLength + HEADER_LENGTH - partiallySentSize));

    stream.cancel(Status.CANCELLED);
    listener.waitUntilStreamClosed();
    shutdownAndVerify();
  }

  /**
   * Outbound flow control where the initial window size is increased before a stream is started.
   */
  @Test
  public void outboundFlowControl_bigWindowSize() throws Exception {
    initTransport();

    int initialOutboundWindowSize = 131070; // 65535 * 2
    setInitialWindowSize(initialOutboundWindowSize);
    frameHandler().windowUpdate(0, 65535);

    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
            clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);

    int messageLength = 100000;
    // The first message should be sent out.
    InputStream input = new ByteArrayInputStream(new byte[messageLength]);
    stream.writeMessage(input);
    stream.flush();
    verify(frameWriter, timeout(TIME_OUT_MS)).data(
            eq(false), eq(3), any(Buffer.class), eq(messageLength + HEADER_LENGTH));

    // The second message should be partially sent out.
    input = new ByteArrayInputStream(new byte[messageLength]);
    stream.writeMessage(input);
    stream.flush();
    int partiallySentSize = initialOutboundWindowSize - messageLength - HEADER_LENGTH;
    verify(frameWriter, timeout(TIME_OUT_MS))
            .data(eq(false), eq(3), any(Buffer.class), eq(partiallySentSize));

    // Get more credit so the rest of the data should be sent out.
    frameHandler().windowUpdate(0, initialOutboundWindowSize);
    frameHandler().windowUpdate(3, initialOutboundWindowSize);
    verify(frameWriter, timeout(TIME_OUT_MS)).data(
            eq(false), eq(3), any(Buffer.class),
            eq(messageLength + HEADER_LENGTH - partiallySentSize));

    stream.cancel(Status.CANCELLED);
    listener.waitUntilStreamClosed();
    shutdownAndVerify();
  }

  @Test
  public void outboundFlowControlWithInitialWindowSizeChange() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    int messageLength = 20;
    setInitialWindowSize(HEADER_LENGTH + 10);
    InputStream input = new ByteArrayInputStream(new byte[messageLength]);
    stream.writeMessage(input);
    stream.flush();
    // part of the message can be sent.
    verify(frameWriter, timeout(TIME_OUT_MS))
        .data(eq(false), eq(3), any(Buffer.class), eq(HEADER_LENGTH + 10));
    // Avoid connection flow control.
    frameHandler().windowUpdate(0, HEADER_LENGTH + 10);

    // Increase initial window size
    setInitialWindowSize(HEADER_LENGTH + 20);
    // The rest data should be sent.
    verify(frameWriter, timeout(TIME_OUT_MS)).data(eq(false), eq(3), any(Buffer.class), eq(10));
    frameHandler().windowUpdate(0, 10);

    // Decrease initial window size to HEADER_LENGTH, since we've already sent
    // out HEADER_LENGTH + 20 bytes data, the window size should be -20 now.
    setInitialWindowSize(HEADER_LENGTH);
    // Get 20 tokens back, still can't send any data.
    frameHandler().windowUpdate(3, 20);
    input = new ByteArrayInputStream(new byte[messageLength]);
    stream.writeMessage(input);
    stream.flush();
    // Only the previous two write operations happened.
    verify(frameWriter, timeout(TIME_OUT_MS).times(2))
        .data(anyBoolean(), anyInt(), any(Buffer.class), anyInt());

    // Get enough tokens to send the pending message.
    frameHandler().windowUpdate(3, HEADER_LENGTH + 20);
    verify(frameWriter, timeout(TIME_OUT_MS))
        .data(eq(false), eq(3), any(Buffer.class), eq(HEADER_LENGTH + 20));

    stream.cancel(Status.CANCELLED);
    listener.waitUntilStreamClosed();
    shutdownAndVerify();
  }

  @Test
  public void outboundFlowControlWithInitialWindowSizeChangeInMiddleOfStream() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    int messageLength = 20;
    setInitialWindowSize(HEADER_LENGTH + 10);
    InputStream input = new ByteArrayInputStream(new byte[messageLength]);
    stream.writeMessage(input);
    stream.flush();
    // part of the message can be sent.
    verify(frameWriter, timeout(TIME_OUT_MS))
        .data(eq(false), eq(3), any(Buffer.class), eq(HEADER_LENGTH + 10));
    // Avoid connection flow control.
    frameHandler().windowUpdate(0, HEADER_LENGTH + 20);

    // Increase initial window size
    setInitialWindowSize(HEADER_LENGTH + 20);

    // wait until pending frames sent (inOrder doesn't support timeout)
    verify(frameWriter, timeout(TIME_OUT_MS).atLeastOnce())
        .data(eq(false), eq(3), any(Buffer.class), eq(10));
    // It should ack the settings, then send remaining message.
    InOrder inOrder = inOrder(frameWriter);
    inOrder.verify(frameWriter).ackSettings(any(Settings.class));
    inOrder.verify(frameWriter).data(eq(false), eq(3), any(Buffer.class), eq(10));

    stream.cancel(Status.CANCELLED);
    listener.waitUntilStreamClosed();
    shutdownAndVerify();
  }

  @Test
  public void stopNormally() throws Exception {
    initTransport();
    MockStreamListener listener1 = new MockStreamListener();
    MockStreamListener listener2 = new MockStreamListener();
    ClientStream stream1 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream1.start(listener1);
    ClientStream stream2 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream2.start(listener2);
    assertEquals(2, activeStreamCount());
    clientTransport.shutdown(SHUTDOWN_REASON);

    assertEquals(2, activeStreamCount());
    verify(transportListener).transportShutdown(same(SHUTDOWN_REASON),
        eq(SimpleDisconnectError.SUBCHANNEL_SHUTDOWN));

    stream1.cancel(Status.CANCELLED);
    stream2.cancel(Status.CANCELLED);
    listener1.waitUntilStreamClosed();
    listener2.waitUntilStreamClosed();
    assertEquals(0, activeStreamCount());
    assertEquals(Status.CANCELLED.getCode(), listener1.status.getCode());
    assertEquals(Status.CANCELLED.getCode(), listener2.status.getCode());
    verify(frameWriter, timeout(TIME_OUT_MS)).goAway(eq(0), eq(ErrorCode.NO_ERROR), (byte[]) any());
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    shutdownAndVerify();
  }

  @Test
  public void receiveGoAway() throws Exception {
    initTransport();
    // start 2 streams.
    MockStreamListener listener1 = new MockStreamListener();
    MockStreamListener listener2 = new MockStreamListener();
    ClientStream stream1 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream1.start(listener1);
    stream1.request(1);
    ClientStream stream2 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream2.start(listener2);
    stream2.request(1);
    assertEquals(2, activeStreamCount());

    // Receive goAway, max good id is 3.
    frameHandler().goAway(3, ErrorCode.CANCEL, ByteString.EMPTY);

    // Transport should be in STOPPING state.
    verify(transportListener).transportShutdown(isA(Status.class),
        any(DisconnectError.class));
    verify(transportListener, never()).transportTerminated();

    // Stream 2 should be closed.
    listener2.waitUntilStreamClosed();
    assertEquals(1, activeStreamCount());
    assertEquals(Status.CANCELLED.getCode(), listener2.status.getCode());

    // New stream should be failed.
    assertNewStreamFail();

    // But stream 1 should be able to send.
    final String sentMessage = "Should I also go away?";
    ClientStream stream = getStream(3);
    InputStream input = new ByteArrayInputStream(sentMessage.getBytes(UTF_8));
    assertEquals(22, input.available());
    stream.writeMessage(input);
    stream.flush();
    verify(frameWriter, timeout(TIME_OUT_MS))
        .data(eq(false), eq(3), any(Buffer.class), eq(22 + HEADER_LENGTH));
    Buffer sentFrame = capturedBuffer.poll();
    assertEquals(createMessageFrame(sentMessage), sentFrame);

    // And read.
    frameHandler().headers(false, false, 3, 0, grpcResponseHeaders(), HeadersMode.HTTP_20_HEADERS);
    final String receivedMessage = "No, you are fine.";
    Buffer buffer = createMessageFrame(receivedMessage);
    frameHandler().data(false, 3, buffer, (int) buffer.size(),
        (int) buffer.size());
    frameHandler().headers(true, true, 3, 0, grpcResponseTrailers(), HeadersMode.HTTP_20_HEADERS);
    listener1.waitUntilStreamClosed();
    assertEquals(1, listener1.messages.size());
    assertEquals(receivedMessage, listener1.messages.get(0));

    // The transport should be stopped after all active streams finished.
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    shutdownAndVerify();
  }

  @Test
  public void streamIdExhausted() throws Exception {
    int startId = Integer.MAX_VALUE - 2;
    initTransport(startId);

    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.request(1);

    // New stream should be failed.
    assertNewStreamFail();

    // The alive stream should be functional, receives a message.
    frameHandler().headers(
        false, false, startId, 0, grpcResponseHeaders(), HeadersMode.HTTP_20_HEADERS);
    assertNotNull(listener.headers);
    String message = "hello";
    Buffer buffer = createMessageFrame(message);
    frameHandler().data(false, startId, buffer, (int) buffer.size(), (int) buffer.size());

    getStream(startId).cancel(Status.CANCELLED);
    // Receives the second message after be cancelled.
    buffer = createMessageFrame(message);
    frameHandler().data(false, startId, buffer, (int) buffer.size(), (int) buffer.size());

    listener.waitUntilStreamClosed();
    // Should only have the first message delivered.
    assertEquals(message, listener.messages.get(0));
    verify(frameWriter, timeout(TIME_OUT_MS)).rstStream(eq(startId), eq(ErrorCode.CANCEL));
    verify(transportListener).transportShutdown(isA(Status.class),
        any(DisconnectError.class));
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    shutdownAndVerify();
  }

  @Test
  public void pendingStreamSucceed() throws Exception {
    initTransport();
    setMaxConcurrentStreams(1);
    final MockStreamListener listener1 = new MockStreamListener();
    final MockStreamListener listener2 = new MockStreamListener();
    ClientStream stream1 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream1.start(listener1);
    // The second stream should be pending.
    ClientStream stream2 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream2.start(listener2);
    String sentMessage = "hello";
    InputStream input = new ByteArrayInputStream(sentMessage.getBytes(UTF_8));
    assertEquals(5, input.available());
    stream2.writeMessage(input);
    stream2.flush();
    stream2.halfClose();

    waitForStreamPending(1);
    assertEquals(1, activeStreamCount());

    // Finish the first stream
    stream1.cancel(Status.CANCELLED);
    listener1.waitUntilStreamClosed();

    // The second stream should be active now, and the pending data should be sent out.
    assertEquals(1, activeStreamCount());
    assertEquals(0, clientTransport.getPendingStreamSize());
    verify(frameWriter, timeout(TIME_OUT_MS))
        .data(eq(true), eq(5), any(Buffer.class), eq(5 + HEADER_LENGTH));
    Buffer sentFrame = capturedBuffer.poll();
    assertEquals(createMessageFrame(sentMessage), sentFrame);
    stream2.cancel(Status.CANCELLED);
    shutdownAndVerify();
  }

  @Test
  public void pendingStreamCancelled() throws Exception {
    initTransport();
    setMaxConcurrentStreams(0);
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    waitForStreamPending(1);
    stream.cancel(Status.CANCELLED);
    // The second cancel should be an no-op.
    stream.cancel(Status.UNKNOWN);
    listener.waitUntilStreamClosed();
    assertEquals(0, clientTransport.getPendingStreamSize());
    assertEquals(Status.CANCELLED.getCode(), listener.status.getCode());
    shutdownAndVerify();
  }

  @Test
  public void pendingStreamFailedByGoAway() throws Exception {
    initTransport();
    setMaxConcurrentStreams(1);
    final MockStreamListener listener1 = new MockStreamListener();
    final MockStreamListener listener2 = new MockStreamListener();
    ClientStream stream1 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream1.start(listener1);
    // The second stream should be pending.
    ClientStream stream2 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream2.start(listener2);

    waitForStreamPending(1);
    assertEquals(1, activeStreamCount());

    // Receives GO_AWAY.
    frameHandler().goAway(99, ErrorCode.CANCEL, ByteString.EMPTY);

    listener2.waitUntilStreamClosed();
    assertEquals(Status.CANCELLED.getCode(), listener2.status.getCode());
    assertEquals(0, clientTransport.getPendingStreamSize());

    // active stream should not be affected.
    assertEquals(1, activeStreamCount());
    getStream(3).cancel(Status.CANCELLED);
    shutdownAndVerify();
  }

  @Test
  public void pendingStreamSucceedAfterShutdown() throws Exception {
    initTransport();
    setMaxConcurrentStreams(0);
    final MockStreamListener listener = new MockStreamListener();
    // The second stream should be pending.
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    waitForStreamPending(1);

    clientTransport.shutdown(SHUTDOWN_REASON);
    setMaxConcurrentStreams(1);
    verify(frameWriter, timeout(TIME_OUT_MS))
        .synStream(anyBoolean(), anyBoolean(), eq(3), anyInt(), anyListHeader());
    assertEquals(1, activeStreamCount());
    stream.cancel(Status.CANCELLED);
    shutdownAndVerify();
  }

  @Test
  public void pendingStreamFailedByIdExhausted() throws Exception {
    int startId = Integer.MAX_VALUE - 4;
    initTransport(startId);
    setMaxConcurrentStreams(1);

    final MockStreamListener listener1 = new MockStreamListener();
    final MockStreamListener listener2 = new MockStreamListener();
    final MockStreamListener listener3 = new MockStreamListener();

    ClientStream stream1 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream1.start(listener1);

    // The second and third stream should be pending.
    ClientStream stream2 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream2.start(listener2);
    ClientStream stream3 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream3.start(listener3);

    waitForStreamPending(2);
    assertEquals(1, activeStreamCount());

    // Now finish stream1, stream2 should be started and exhaust the id,
    // so stream3 should be failed.
    stream1.cancel(Status.CANCELLED);
    listener1.waitUntilStreamClosed();
    listener3.waitUntilStreamClosed();
    assertEquals(Status.UNAVAILABLE.getCode(), listener3.status.getCode());
    assertEquals(0, clientTransport.getPendingStreamSize());
    assertEquals(1, activeStreamCount());
    stream2 = getStream(startId + 2);
    stream2.cancel(Status.CANCELLED);
    shutdownAndVerify();
  }

  @Test
  public void receivingWindowExceeded() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.request(1);

    frameHandler().headers(false, false, 3, 0, grpcResponseHeaders(), HeadersMode.HTTP_20_HEADERS);

    int messageLength = INITIAL_WINDOW_SIZE + 1;
    byte[] fakeMessage = new byte[messageLength];
    Buffer buffer = createMessageFrame(fakeMessage);
    int messageFrameLength = (int) buffer.size();
    frameHandler().data(false, 3, buffer, messageFrameLength, messageFrameLength);

    listener.waitUntilStreamClosed();
    assertEquals(Status.INTERNAL.getCode(), listener.status.getCode());
    assertEquals("Received data size exceeded our receiving window size",
        listener.status.getDescription());
    verify(frameWriter, timeout(TIME_OUT_MS)).rstStream(eq(3), eq(ErrorCode.FLOW_CONTROL_ERROR));
    shutdownAndVerify();
  }

  @Test
  public void unaryHeadersShouldNotBeFlushed() throws Exception {
    // By default the method is a Unary call
    shouldHeadersBeFlushed(false);
    shutdownAndVerify();
  }

  @Test
  public void serverStreamingHeadersShouldNotBeFlushed() throws Exception {
    method = method.toBuilder().setType(MethodType.SERVER_STREAMING).build();
    shouldHeadersBeFlushed(false);
    shutdownAndVerify();
  }

  @Test
  public void clientStreamingHeadersShouldBeFlushed() throws Exception {
    method = method.toBuilder().setType(MethodType.CLIENT_STREAMING).build();
    shouldHeadersBeFlushed(true);
    shutdownAndVerify();
  }

  @Test
  public void duplexStreamingHeadersShouldNotBeFlushed() throws Exception {
    method = method.toBuilder().setType(MethodType.BIDI_STREAMING).build();
    shouldHeadersBeFlushed(true);
    shutdownAndVerify();
  }

  private void shouldHeadersBeFlushed(boolean shouldBeFlushed) throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    verify(frameWriter, timeout(TIME_OUT_MS)).synStream(
        eq(false), eq(false), eq(3), eq(0), ArgumentMatchers.<Header>anyList());
    if (shouldBeFlushed) {
      verify(frameWriter, timeout(TIME_OUT_MS)).flush();
    } else {
      verify(frameWriter, timeout(TIME_OUT_MS).times(0)).flush();
    }
    stream.cancel(Status.CANCELLED);
  }

  @Test
  public void receiveDataWithoutHeader() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.request(1);
    Buffer buffer = createMessageFrame(new byte[1]);
    frameHandler().data(false, 3, buffer, (int) buffer.size(),
        (int) buffer.size());

    // Trigger the failure by a trailer.
    frameHandler().headers(
        true, true, 3, 0, grpcResponseHeaders(), HeadersMode.HTTP_20_HEADERS);

    listener.waitUntilStreamClosed();
    assertEquals(Status.INTERNAL.getCode(), listener.status.getCode());
    assertTrue(listener.status.getDescription().startsWith("headers not received before payload"));
    assertEquals(0, listener.messages.size());
    shutdownAndVerify();
  }

  @Test
  public void receiveDataWithoutHeaderAndTrailer() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.request(1);
    Buffer buffer = createMessageFrame(new byte[1]);
    frameHandler().data(false, 3, buffer, (int) buffer.size(),
        (int) buffer.size());

    // Trigger the failure by a data frame.
    buffer = createMessageFrame(new byte[1]);
    frameHandler().data(true, 3, buffer, (int) buffer.size(),
        (int) buffer.size());

    listener.waitUntilStreamClosed();
    assertEquals(Status.INTERNAL.getCode(), listener.status.getCode());
    assertTrue(listener.status.getDescription().startsWith("headers not received before payload"));
    assertEquals(0, listener.messages.size());
    shutdownAndVerify();
  }

  @Test
  public void receiveLongEnoughDataWithoutHeaderAndTrailer() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.request(1);
    Buffer buffer = createMessageFrame(new byte[1000]);
    frameHandler().data(false, 3, buffer, (int) buffer.size(),
        (int) buffer.size());

    // Once we receive enough detail, we cancel the stream. so we should have sent cancel.
    verify(frameWriter, timeout(TIME_OUT_MS)).rstStream(eq(3), eq(ErrorCode.CANCEL));

    listener.waitUntilStreamClosed();
    assertEquals(Status.INTERNAL.getCode(), listener.status.getCode());
    assertTrue(listener.status.getDescription().startsWith("headers not received before payload"));
    assertEquals(0, listener.messages.size());
    shutdownAndVerify();
  }

  @Test
  public void receiveDataForUnknownStreamUpdateConnectionWindow() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.cancel(Status.CANCELLED);

    Buffer buffer = createMessageFrame(
        new byte[INITIAL_WINDOW_SIZE / 2 + 1]);
    frameHandler().data(false, 3, buffer, (int) buffer.size(),
        (int) buffer.size());
    // Should still update the connection window even stream 3 is gone.
    verify(frameWriter, timeout(TIME_OUT_MS)).windowUpdate(0,
        HEADER_LENGTH + INITIAL_WINDOW_SIZE / 2 + 1);
    buffer = createMessageFrame(
        new byte[INITIAL_WINDOW_SIZE / 2 + 1]);

    // This should kill the connection, since we never created stream 5.
    frameHandler().data(false, 5, buffer, (int) buffer.size(),
        (int) buffer.size());
    verify(frameWriter, timeout(TIME_OUT_MS))
        .goAway(eq(0), eq(ErrorCode.PROTOCOL_ERROR), any(byte[].class));
    verify(transportListener).transportShutdown(isA(Status.class),
        any(DisconnectError.class));
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    shutdownAndVerify();
  }

  @Test
  public void receiveWindowUpdateForUnknownStream() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    stream.cancel(Status.CANCELLED);
    // This should be ignored.
    frameHandler().windowUpdate(3, 73);
    listener.waitUntilStreamClosed();
    // This should kill the connection, since we never created stream 5.
    frameHandler().windowUpdate(5, 73);
    verify(frameWriter, timeout(TIME_OUT_MS))
        .goAway(eq(0), eq(ErrorCode.PROTOCOL_ERROR), any(byte[].class));
    verify(transportListener).transportShutdown(isA(Status.class),
        any(DisconnectError.class));
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    shutdownAndVerify();
  }

  @Test
  public void shouldBeInitiallyReady() throws Exception {
    initTransport();
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    assertTrue(stream.isReady());
    assertTrue(listener.isOnReadyCalled());
    stream.cancel(Status.CANCELLED);
    assertFalse(stream.isReady());
    shutdownAndVerify();
  }

  @Test
  public void notifyOnReady() throws Exception {
    initTransport();
    // exactly one byte below the threshold
    int messageLength =
        AbstractStream.TransportState.DEFAULT_ONREADY_THRESHOLD - HEADER_LENGTH - 1;
    setInitialWindowSize(0);
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    assertTrue(stream.isReady());
    // Be notified at the beginning.
    assertTrue(listener.isOnReadyCalled());

    // Write a message that will not exceed the notification threshold and queue it.
    InputStream input = new ByteArrayInputStream(new byte[messageLength]);
    stream.writeMessage(input);
    stream.flush();
    assertTrue(stream.isReady());

    // Write another two messages, still be queued.
    input = new ByteArrayInputStream(new byte[messageLength]);
    stream.writeMessage(input);
    stream.flush();
    assertFalse(stream.isReady());
    input = new ByteArrayInputStream(new byte[messageLength]);
    stream.writeMessage(input);
    stream.flush();
    assertFalse(stream.isReady());

    // Let the first message out.
    frameHandler().windowUpdate(0, HEADER_LENGTH + messageLength);
    frameHandler().windowUpdate(3, HEADER_LENGTH + messageLength);
    assertFalse(stream.isReady());
    assertFalse(listener.isOnReadyCalled());

    // Let the second message out.
    frameHandler().windowUpdate(0, HEADER_LENGTH + messageLength);
    frameHandler().windowUpdate(3, HEADER_LENGTH + messageLength);
    assertTrue(stream.isReady());
    assertTrue(listener.isOnReadyCalled());

    stream.cancel(Status.CANCELLED);
    shutdownAndVerify();
  }

  @Test
  public void transportReady() throws Exception {
    initTransport();
    verifyNoInteractions(transportListener);
    frameHandler().settings(false, new Settings());
    verify(transportListener).transportReady();
    shutdownAndVerify();
  }

  @Test
  public void ping() throws Exception {
    initTransport();
    PingCallbackImpl callback1 = new PingCallbackImpl();
    clientTransport.ping(callback1, MoreExecutors.directExecutor());
    assertEquals(1, getTransportStats(clientTransport).keepAlivesSent);
    // add'l ping will be added as listener to outstanding operation
    PingCallbackImpl callback2 = new PingCallbackImpl();
    clientTransport.ping(callback2, MoreExecutors.directExecutor());
    assertEquals(1, getTransportStats(clientTransport).keepAlivesSent);

    ArgumentCaptor<Integer> captor1 = ArgumentCaptor.forClass(int.class);
    ArgumentCaptor<Integer> captor2 = ArgumentCaptor.forClass(int.class);
    verify(frameWriter, timeout(TIME_OUT_MS)).ping(eq(false), captor1.capture(), captor2.capture());
    // callback not invoked until we see acknowledgement
    assertEquals(0, callback1.invocationCount);
    assertEquals(0, callback2.invocationCount);

    int payload1 = captor1.getValue();
    int payload2 = captor2.getValue();
    // getting a bad ack won't complete the future
    // to make the ack "bad", we modify the payload so it doesn't match
    frameHandler().ping(true, payload1, payload2 - 1);
    // operation not complete because ack was wrong
    assertEquals(0, callback1.invocationCount);
    assertEquals(0, callback2.invocationCount);

    nanoTime += 10101;

    // reading the proper response should complete the future
    frameHandler().ping(true, payload1, payload2);
    assertEquals(1, callback1.invocationCount);
    assertEquals(10101, callback1.roundTripTime);
    assertNull(callback1.failureCause);
    // callback2 piggy-backed on same operation
    assertEquals(1, callback2.invocationCount);
    assertEquals(10101, callback2.roundTripTime);
    assertNull(callback2.failureCause);

    // now that previous ping is done, next request returns a different future
    callback1 = new PingCallbackImpl();
    clientTransport.ping(callback1, MoreExecutors.directExecutor());
    assertEquals(2, getTransportStats(clientTransport).keepAlivesSent);
    assertEquals(0, callback1.invocationCount);
    shutdownAndVerify();
  }

  @Test
  public void ping_failsWhenTransportShutdown() throws Exception {
    initTransport();
    PingCallbackImpl callback = new PingCallbackImpl();
    clientTransport.ping(callback, MoreExecutors.directExecutor());
    assertEquals(1, getTransportStats(clientTransport).keepAlivesSent);
    assertEquals(0, callback.invocationCount);

    clientTransport.shutdown(SHUTDOWN_REASON);
    // ping failed on channel shutdown
    assertEquals(1, callback.invocationCount);
    assertSame(SHUTDOWN_REASON, callback.failureCause);

    // now that handler is in terminal state, all future pings fail immediately
    callback = new PingCallbackImpl();
    clientTransport.ping(callback, MoreExecutors.directExecutor());
    assertEquals(1, getTransportStats(clientTransport).keepAlivesSent);
    assertEquals(1, callback.invocationCount);
    assertSame(SHUTDOWN_REASON, callback.failureCause);
    shutdownAndVerify();
  }

  @Test
  public void ping_failsIfTransportFails() throws Exception {
    initTransport();
    PingCallbackImpl callback = new PingCallbackImpl();
    clientTransport.ping(callback, MoreExecutors.directExecutor());
    assertEquals(1, getTransportStats(clientTransport).keepAlivesSent);
    assertEquals(0, callback.invocationCount);

    clientTransport.onException(new IOException());
    // ping failed on error
    assertEquals(1, callback.invocationCount);
    assertEquals(Status.Code.UNAVAILABLE, callback.failureCause.getCode());

    // now that handler is in terminal state, all future pings fail immediately
    callback = new PingCallbackImpl();
    clientTransport.ping(callback, MoreExecutors.directExecutor());
    assertEquals(1, getTransportStats(clientTransport).keepAlivesSent);
    assertEquals(1, callback.invocationCount);
    assertEquals(Status.Code.UNAVAILABLE, callback.failureCause.getCode());
    shutdownAndVerify();
  }

  @Test
  public void shutdownDuringConnecting() throws Exception {
    SettableFuture<Void> delayed = SettableFuture.create();
    Runnable connectingCallback = () -> Futures.getUnchecked(delayed);
    startTransport(
        DEFAULT_START_STREAM_ID,
        connectingCallback,
        false,
        null, null);
    clientTransport.shutdown(SHUTDOWN_REASON);
    delayed.set(null);
    shutdownAndVerify();
  }

  @Test
  public void invalidAuthorityPropagates() {
    clientTransport = new OkHttpClientTransport(
        channelBuilder.buildTransportFactory(),
        new InetSocketAddress("localhost", 1234),
        "invalid_authority",
        "userAgent",
        EAG_ATTRS,
        NO_PROXY,
        tooManyPingsRunnable,
        null);

    String host = clientTransport.getOverridenHost();
    int port = clientTransport.getOverridenPort();

    assertEquals("invalid_authority", host);
    assertEquals(1234, port);
  }

  @Test
  public void unreachableServer() throws Exception {
    clientTransport = new OkHttpClientTransport(
        channelBuilder.buildTransportFactory(),
        new InetSocketAddress("localhost", 0),
        "authority",
        "userAgent",
        EAG_ATTRS,
        NO_PROXY,
        tooManyPingsRunnable,
        null);

    ManagedClientTransport.Listener listener = mock(ManagedClientTransport.Listener.class);
    clientTransport.start(listener);
    ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
    verify(listener, timeout(TIME_OUT_MS)).transportShutdown(statusCaptor.capture(),
        eq(new GoAwayDisconnectError(GrpcUtil.Http2Error.INTERNAL_ERROR)));
    Status status = statusCaptor.getValue();
    assertEquals(Status.UNAVAILABLE.getCode(), status.getCode());
    assertTrue(status.getCause().toString(), status.getCause() instanceof IOException);

    MockStreamListener streamListener = new MockStreamListener();
    clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers)
        .start(streamListener);
    streamListener.waitUntilStreamClosed();
    assertEquals(Status.UNAVAILABLE.getCode(), streamListener.status.getCode());
  }

  @Test
  public void customSocketFactory() throws Exception {
    RuntimeException exception = new RuntimeException("thrown by socket factory");
    SocketFactory socketFactory = new RuntimeExceptionThrowingSocketFactory(exception);

    clientTransport =
        new OkHttpClientTransport(
            channelBuilder.socketFactory(socketFactory).buildTransportFactory(),
            new InetSocketAddress("localhost", 0),
            "authority",
            "userAgent",
            EAG_ATTRS,
            NO_PROXY,
            tooManyPingsRunnable,
            null);

    ManagedClientTransport.Listener listener = mock(ManagedClientTransport.Listener.class);
    clientTransport.start(listener);
    ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
    verify(listener, timeout(TIME_OUT_MS)).transportShutdown(statusCaptor.capture(),
        eq(new GoAwayDisconnectError(GrpcUtil.Http2Error.INTERNAL_ERROR)));
    Status status = statusCaptor.getValue();
    assertEquals(Status.UNAVAILABLE.getCode(), status.getCode());
    assertSame(exception, status.getCause());
  }

  @Test
  public void proxy_200() throws Exception {
    ServerSocket serverSocket = new ServerSocket(0);
    InetSocketAddress targetAddress = InetSocketAddress.createUnresolved("theservice", 80);
    clientTransport = new OkHttpClientTransport(
        channelBuilder.buildTransportFactory(),
        targetAddress,
        "authority",
        "userAgent",
        EAG_ATTRS,
        HttpConnectProxiedSocketAddress.newBuilder()
            .setTargetAddress(targetAddress)
            .setProxyAddress(new InetSocketAddress("localhost", serverSocket.getLocalPort()))
            .build(),
        tooManyPingsRunnable,
        null);
    clientTransport.start(transportListener);

    Socket sock = serverSocket.accept();
    serverSocket.close();

    BufferedReader reader = new BufferedReader(new InputStreamReader(sock.getInputStream(), UTF_8));
    assertEquals("CONNECT theservice:80 HTTP/1.1", reader.readLine());
    assertEquals("Host: theservice:80", reader.readLine());
    while (!"".equals(reader.readLine())) {}

    sock.getOutputStream().write("HTTP/1.1 200 OK\r\nServer: test\r\n\r\n".getBytes(UTF_8));
    sock.getOutputStream().flush();

    assertEquals("PRI * HTTP/2.0", reader.readLine());
    assertEquals("", reader.readLine());
    assertEquals("SM", reader.readLine());
    assertEquals("", reader.readLine());

    // Empty SETTINGS
    sock.getOutputStream().write(new byte[] {0, 0, 0, 0, 0x4, 0});
    // GOAWAY
    sock.getOutputStream().write(new byte[] {
        0, 0, 0, 8, 0x7, 0,
        0, 0, 0, 0, // last stream id
        0, 0, 0, 0, // error code
    });
    sock.getOutputStream().flush();

    verify(transportListener, timeout(TIME_OUT_MS)).transportShutdown(isA(Status.class),
        any(DisconnectError.class));
    while (sock.getInputStream().read() != -1) {}
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    sock.close();
  }

  @Test
  public void proxy_500() throws Exception {
    ServerSocket serverSocket = new ServerSocket(0);
    InetSocketAddress targetAddress = InetSocketAddress.createUnresolved("theservice", 80);
    clientTransport = new OkHttpClientTransport(
        channelBuilder.buildTransportFactory(),
        targetAddress,
        "authority",
        "userAgent",
        EAG_ATTRS,
        HttpConnectProxiedSocketAddress.newBuilder()
            .setTargetAddress(targetAddress)
            .setProxyAddress(new InetSocketAddress("localhost", serverSocket.getLocalPort()))
            .build(),
        tooManyPingsRunnable,
        null);
    clientTransport.start(transportListener);

    Socket sock = serverSocket.accept();
    serverSocket.close();

    BufferedReader reader = new BufferedReader(new InputStreamReader(sock.getInputStream(), UTF_8));
    assertEquals("CONNECT theservice:80 HTTP/1.1", reader.readLine());
    assertEquals("Host: theservice:80", reader.readLine());
    while (!"".equals(reader.readLine())) {}

    final String errorText = "text describing error";
    sock.getOutputStream().write("HTTP/1.1 500 OH NO\r\n\r\n".getBytes(UTF_8));
    sock.getOutputStream().write(errorText.getBytes(UTF_8));
    sock.getOutputStream().flush();
    sock.shutdownOutput();

    assertEquals(-1, sock.getInputStream().read());

    ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
    verify(transportListener, timeout(TIME_OUT_MS)).transportShutdown(statusCaptor.capture(),
        eq(new GoAwayDisconnectError(GrpcUtil.Http2Error.INTERNAL_ERROR)));
    Status status = statusCaptor.getValue();
    assertTrue("Status didn't contain error code: " + statusCaptor.getValue(),
        status.getDescription().contains("500"));
    assertTrue("Status didn't contain error description: " + statusCaptor.getValue(),
        status.getDescription().contains("OH NO"));
    assertTrue("Status didn't contain error text: " + statusCaptor.getValue(),
        status.getDescription().contains(errorText));
    assertEquals("Not UNAVAILABLE: " + statusCaptor.getValue(),
        Status.UNAVAILABLE.getCode(), status.getCode());
    sock.close();
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
  }

  @Test
  public void proxy_immediateServerClose() throws Exception {
    ServerSocket serverSocket = new ServerSocket(0);
    InetSocketAddress targetAddress = InetSocketAddress.createUnresolved("theservice", 80);
    clientTransport = new OkHttpClientTransport(
        channelBuilder.buildTransportFactory(),
        targetAddress,
        "authority",
        "userAgent",
        EAG_ATTRS,
        HttpConnectProxiedSocketAddress.newBuilder()
            .setTargetAddress(targetAddress)
            .setProxyAddress(new InetSocketAddress("localhost", serverSocket.getLocalPort()))
            .build(),
        tooManyPingsRunnable,
        null);
    clientTransport.start(transportListener);

    Socket sock = serverSocket.accept();
    serverSocket.close();
    sock.close();

    ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
    verify(transportListener, timeout(TIME_OUT_MS)).transportShutdown(statusCaptor.capture(),
        eq(new GoAwayDisconnectError(GrpcUtil.Http2Error.INTERNAL_ERROR)));
    Status status = statusCaptor.getValue();
    assertTrue("Status didn't contain proxy: " + statusCaptor.getValue(),
        status.getDescription().contains("proxy"));
    assertEquals("Not UNAVAILABLE: " + statusCaptor.getValue(),
        Status.UNAVAILABLE.getCode(), status.getCode());
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
  }

  @Test
  public void proxy_serverHangs() throws Exception {
    ServerSocket serverSocket = new ServerSocket(0);
    InetSocketAddress targetAddress = InetSocketAddress.createUnresolved("theservice", 80);
    clientTransport = new OkHttpClientTransport(
        channelBuilder.buildTransportFactory(),
        targetAddress,
        "authority",
        "userAgent",
        EAG_ATTRS,
        HttpConnectProxiedSocketAddress.newBuilder()
            .setTargetAddress(targetAddress)
            .setProxyAddress(new InetSocketAddress("localhost", serverSocket.getLocalPort()))
            .build(),
        tooManyPingsRunnable,
        null);
    clientTransport.proxySocketTimeout = 10;
    clientTransport.start(transportListener);

    Socket sock = serverSocket.accept();
    serverSocket.close();

    BufferedReader reader = new BufferedReader(new InputStreamReader(sock.getInputStream(), UTF_8));
    assertEquals("CONNECT theservice:80 HTTP/1.1", reader.readLine());
    assertEquals("Host: theservice:80", reader.readLine());
    while (!"".equals(reader.readLine())) {}

    verify(transportListener, timeout(200)).transportShutdown(any(Status.class),
        any(DisconnectError.class));
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    sock.close();
  }

  @Test
  public void tls_serverHangs() throws Exception {
    ServerSocket serverSocket = new ServerSocket(0);
    clientTransport =
        new OkHttpClientTransport(
            channelBuilder.useTransportSecurity().buildTransportFactory(),
            new InetSocketAddress("localhost", serverSocket.getLocalPort()),
            "authority",
            "userAgent",
            EAG_ATTRS,
            NO_PROXY,
            tooManyPingsRunnable,
            null);
    clientTransport.proxySocketTimeout = 10;
    clientTransport.start(transportListener);

    Socket sock = serverSocket.accept();
    serverSocket.close();

    ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
    verify(transportListener, timeout(200))
        .transportShutdown(statusCaptor.capture(), any(DisconnectError.class));
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
    assertThat(statusCaptor.getValue().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(Throwables.getRootCause(statusCaptor.getValue().getCause()))
        .isInstanceOf(SocketTimeoutException.class);
    sock.close();
  }

  @Test
  public void goAway_notUtf8() throws Exception {
    initTransport();
    // 0xFF is never permitted in UTF-8. 0xF0 should have 3 continuations following, and 0x0a isn't
    // a continuation.
    frameHandler().goAway(
        0, ErrorCode.ENHANCE_YOUR_CALM, ByteString.of((byte) 0xFF, (byte) 0xF0, (byte) 0x0a));

    shutdownAndVerify();
  }

  @Test
  public void goAway_notTooManyPings() throws Exception {
    final AtomicBoolean run = new AtomicBoolean();
    tooManyPingsRunnable = new Runnable() {
      @Override
      public void run() {
        run.set(true);
      }
    };
    initTransport();
    frameHandler().goAway(0, ErrorCode.ENHANCE_YOUR_CALM, ByteString.encodeUtf8("not_many_pings"));
    assertFalse(run.get());

    shutdownAndVerify();
  }

  @Test
  public void goAway_tooManyPings() throws Exception {
    final AtomicBoolean run = new AtomicBoolean();
    tooManyPingsRunnable = new Runnable() {
      @Override
      public void run() {
        run.set(true);
      }
    };
    initTransport();
    frameHandler().goAway(0, ErrorCode.ENHANCE_YOUR_CALM, ByteString.encodeUtf8("too_many_pings"));
    assertTrue(run.get());

    shutdownAndVerify();
  }

  @Test
  public void goAway_streamListenerRpcProgress() throws Exception {
    initTransport();
    setMaxConcurrentStreams(2);
    MockStreamListener listener1 = new MockStreamListener();
    MockStreamListener listener2 = new MockStreamListener();
    MockStreamListener listener3 = new MockStreamListener();
    ClientStream stream1 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream1.start(listener1);
    ClientStream stream2 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream2.start(listener2);
    ClientStream stream3 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream3.start(listener3);
    waitForStreamPending(1);

    assertEquals(2, activeStreamCount());
    assertContainStream(DEFAULT_START_STREAM_ID);
    assertContainStream(DEFAULT_START_STREAM_ID + 2);

    frameHandler()
        .goAway(DEFAULT_START_STREAM_ID, ErrorCode.CANCEL, ByteString.encodeUtf8("blablabla"));

    listener2.waitUntilStreamClosed();
    listener3.waitUntilStreamClosed();
    assertNull(listener1.rpcProgress);
    assertEquals(REFUSED, listener2.rpcProgress);
    assertEquals(MISCARRIED, listener3.rpcProgress);
    assertEquals(1, activeStreamCount());
    assertContainStream(DEFAULT_START_STREAM_ID);

    getStream(DEFAULT_START_STREAM_ID).cancel(Status.CANCELLED);

    listener1.waitUntilStreamClosed();
    assertEquals(PROCESSED, listener1.rpcProgress);

    shutdownAndVerify();
  }

  @Test
  public void reset_streamListenerRpcProgress() throws Exception {
    initTransport();
    MockStreamListener listener1 = new MockStreamListener();
    MockStreamListener listener2 = new MockStreamListener();
    MockStreamListener listener3 = new MockStreamListener();
    ClientStream stream1 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream1.start(listener1);
    ClientStream stream2 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream2.start(listener2);
    ClientStream stream3 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream3.start(listener3);

    assertEquals(3, activeStreamCount());
    assertContainStream(DEFAULT_START_STREAM_ID);
    assertContainStream(DEFAULT_START_STREAM_ID + 2);
    assertContainStream(DEFAULT_START_STREAM_ID + 4);

    frameHandler().rstStream(DEFAULT_START_STREAM_ID + 2, ErrorCode.REFUSED_STREAM);

    listener2.waitUntilStreamClosed();
    assertNull(listener1.rpcProgress);
    assertEquals(REFUSED, listener2.rpcProgress);
    assertNull(listener3.rpcProgress);

    frameHandler().rstStream(DEFAULT_START_STREAM_ID, ErrorCode.CANCEL);
    listener1.waitUntilStreamClosed();
    assertEquals(PROCESSED, listener1.rpcProgress);
    assertNull(listener3.rpcProgress);

    getStream(DEFAULT_START_STREAM_ID + 4).cancel(Status.CANCELLED);

    listener3.waitUntilStreamClosed();
    assertEquals(PROCESSED, listener3.rpcProgress);

    shutdownAndVerify();
  }

  @Test
  public void shutdownNow_streamListenerRpcProgress() throws Exception {
    initTransport();
    setMaxConcurrentStreams(2);
    MockStreamListener listener1 = new MockStreamListener();
    MockStreamListener listener2 = new MockStreamListener();
    MockStreamListener listener3 = new MockStreamListener();
    ClientStream stream1 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream1.start(listener1);
    ClientStream stream2 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream2.start(listener2);
    ClientStream stream3 =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream3.start(listener3);
    waitForStreamPending(1);

    assertEquals(2, activeStreamCount());
    assertContainStream(DEFAULT_START_STREAM_ID);
    assertContainStream(DEFAULT_START_STREAM_ID + 2);

    clientTransport.shutdownNow(Status.INTERNAL);

    listener1.waitUntilStreamClosed();
    listener2.waitUntilStreamClosed();
    listener3.waitUntilStreamClosed();

    assertEquals(PROCESSED, listener1.rpcProgress);
    assertEquals(PROCESSED, listener2.rpcProgress);
    assertEquals(MISCARRIED, listener3.rpcProgress);
  }

  @Test
  public void finishedStreamRemovedFromInUseState() throws Exception {
    initTransport();
    setMaxConcurrentStreams(1);
    final MockStreamListener listener = new MockStreamListener();
    OkHttpClientStream stream = clientTransport.newStream(
            method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    OkHttpClientStream pendingStream = clientTransport.newStream(
            method, new Metadata(), CallOptions.DEFAULT, tracers);
    pendingStream.start(listener);
    waitForStreamPending(1);
    clientTransport.finishStream(stream.transportState().id(), Status.OK, PROCESSED,
        false, null, null);
    verify(transportListener).transportInUse(true);
    clientTransport.finishStream(pendingStream.transportState().id(), Status.OK, PROCESSED,
        false, null, null);
    verify(transportListener).transportInUse(false);
  }

  private int activeStreamCount() {
    return clientTransport.getActiveStreams().length;
  }

  private OkHttpClientStream getStream(int streamId) {
    return clientTransport.getStream(streamId);
  }

  void assertContainStream(int streamId) {
    assertNotNull(clientTransport.getStream(streamId));
  }

  private ClientFrameHandler frameHandler() throws Exception {
    return clientTransport.getHandler();
  }

  private void waitForStreamPending(int expected) throws Exception {
    int duration = TIME_OUT_MS / 10;
    for (int i = 0; i < 10; i++) {
      if (clientTransport.getPendingStreamSize() == expected) {
        return;
      }
      Thread.sleep(duration);
    }
    assertEquals(expected, clientTransport.getPendingStreamSize());
  }

  private void assertNewStreamFail() throws Exception {
    MockStreamListener listener = new MockStreamListener();
    ClientStream stream =
        clientTransport.newStream(method, new Metadata(), CallOptions.DEFAULT, tracers);
    stream.start(listener);
    listener.waitUntilStreamClosed();
    assertFalse(listener.status.isOk());
  }

  private void setMaxConcurrentStreams(int num) throws Exception {
    Settings settings = new Settings();
    OkHttpSettingsUtil.set(settings, OkHttpSettingsUtil.MAX_CONCURRENT_STREAMS, num);
    frameHandler().settings(false, settings);
  }

  private void setInitialWindowSize(int size) throws Exception {
    Settings settings = new Settings();
    OkHttpSettingsUtil.set(settings, OkHttpSettingsUtil.INITIAL_WINDOW_SIZE, size);
    frameHandler().settings(false, settings);
  }

  private static Buffer createMessageFrame(String message) {
    return createMessageFrame(message.getBytes(UTF_8));
  }

  private static Buffer createMessageFrame(byte[] message) {
    return createMessageFrame(message,0);
  }

  private static Buffer createMessageFrame(byte[] message, int paddingLength) {
    Buffer buffer = new Buffer();
    buffer.writeByte(0 /* UNCOMPRESSED */);
    buffer.writeInt(message.length);
    buffer.write(message);
    buffer.write(new byte[paddingLength]);
    return buffer;
  }

  private List<Header> grpcResponseHeaders() {
    return ImmutableList.of(
        new Header(":status", "200"),
        CONTENT_TYPE_HEADER);
  }

  private List<Header> grpcResponseTrailers() {
    return ImmutableList.of(
        new Header(InternalStatus.CODE_KEY.name(), "0"),
        // Adding Content-Type and :status for testing responses with only a single HEADERS frame.
        new Header(":status", "200"),
        CONTENT_TYPE_HEADER);
  }

  /** Returns {@link #grpcResponseHeaders} plus a header of 32 + 6 + {@code valueLength} octets. */
  private List<Header> responseHeadersWithValue(int valueLength) {
    return ImmutableList.<Header>builder()
        .addAll(grpcResponseHeaders())
        .add(new Header("custom", repeatedAscii('a', valueLength)))
        .build();
  }

  private void flushServerFrames() throws IOException {
    if (serverOut.size() > 0) {
      serverToClientPipe.sink().write(serverOut, serverOut.size());
    }
  }

  private static void writeFrameHeader(
      Buffer out, int length, byte type, byte flags, int streamId) {
    out.writeByte((length >>> 16) & 0xff);
    out.writeByte((length >>> 8) & 0xff);
    out.writeByte(length & 0xff);
    out.writeByte(type);
    out.writeByte(flags);
    out.writeInt(streamId);
  }

  private static byte[] repeatedBytes(int value, int count) {
    byte[] bytes = new byte[count];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static String repeatedAscii(char value, int count) {
    char[] chars = new char[count];
    Arrays.fill(chars, value);
    return new String(chars);
  }

  private void verifyFrameHandlerFailure(
      String expectedCauseMessage, MockStreamListener... listeners) throws Exception {
    for (MockStreamListener listener : listeners) {
      listener.waitUntilStreamClosed();
      assertEquals(Code.INTERNAL, listener.status.getCode());
      assertThat(listener.status.getCause()).isInstanceOf(IOException.class);
      assertThat(listener.status.getCause()).hasMessageThat().contains(expectedCauseMessage);
    }
    assertEquals(0, activeStreamCount());
    verify(frameWriter, timeout(TIME_OUT_MS))
        .goAway(eq(0), eq(ErrorCode.PROTOCOL_ERROR), eq(new byte[0]));
    verify(frameWriter, timeout(TIME_OUT_MS)).close();
    verify(transportListener, timeout(TIME_OUT_MS)).transportShutdown(
        isA(Status.class), eq(new GoAwayDisconnectError(GrpcUtil.Http2Error.PROTOCOL_ERROR)));
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
  }

  private static List<Header> anyListHeader() {
    return any();
  }

  private static class MockFrameReader implements FrameReader {
    final CountDownLatch closed = new CountDownLatch(1);

    enum Result {
      THROW_EXCEPTION,
      RETURN_FALSE,
      THROW_ERROR
    }

    final LinkedBlockingQueue<Result> nextResults = new LinkedBlockingQueue<>();

    @Override
    public void close() throws IOException {
      closed.countDown();
    }

    void assertClosed() {
      try {
        if (!closed.await(TIME_OUT_MS, TimeUnit.MILLISECONDS)) {
          fail("Failed waiting frame reader to be closed.");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        fail("Interrupted while waiting for frame reader to be closed.");
      }
    }

    // The wait is safe; nextFrame is called in a loop and can have spurious wakeups
    @SuppressWarnings("WaitNotInLoop")
    @Override
    public boolean nextFrame(FrameReader.Handler handler) throws IOException {
      Result result;
      try {
        result = nextResults.take();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException(e);
      }
      switch (result) {
        case THROW_EXCEPTION:
          throw new IOException(NETWORK_ISSUE_MESSAGE);
        case RETURN_FALSE:
          return false;
        case THROW_ERROR:
          throw new Error(ERROR_MESSAGE);
        default:
          throw new UnsupportedOperationException("unimplemented: " + result);
      }
    }

    void throwIoExceptionForNextFrame() {
      nextResults.add(Result.THROW_EXCEPTION);
    }

    void throwErrorForNextFrame() {
      nextResults.add(Result.THROW_ERROR);
    }

    void nextFrameAtEndOfStream() {
      nextResults.add(Result.RETURN_FALSE);
    }

    @Override
    public void readConnectionPreface() throws IOException {
      // not used.
    }
  }

  private static class MockStreamListener implements ClientStreamListener {
    Status status;
    Metadata headers;
    Metadata trailers;
    RpcProgress rpcProgress;
    CountDownLatch closed = new CountDownLatch(1);
    ArrayList<String> messages = new ArrayList<>();
    boolean onReadyCalled;

    MockStreamListener() {
    }

    @Override
    public void headersRead(Metadata headers) {
      this.headers = headers;
    }

    @Override
    public void messagesAvailable(MessageProducer producer) {
      InputStream inputStream;
      while ((inputStream = producer.next()) != null) {
        String msg = getContent(inputStream);
        if (msg != null) {
          messages.add(msg);
        }
      }
    }

    @Override
    public void closed(Status status, RpcProgress rpcProgress, Metadata trailers) {
      this.status = status;
      this.trailers = trailers;
      this.rpcProgress = rpcProgress;
      closed.countDown();
    }

    @Override
    public void onReady() {
      onReadyCalled = true;
    }

    boolean isOnReadyCalled() {
      boolean value = onReadyCalled;
      onReadyCalled = false;
      return value;
    }

    void waitUntilStreamClosed() throws InterruptedException {
      if (!closed.await(TIME_OUT_MS, TimeUnit.MILLISECONDS)) {
        fail("Failed waiting stream to be closed.");
      }
    }

    @SuppressWarnings("Finally") // We don't care about suppressed exceptions in the test
    static String getContent(InputStream message) {
      BufferedReader br = new BufferedReader(new InputStreamReader(message, UTF_8));
      try {
        // Only one line message is used in this test.
        return br.readLine();
      } catch (IOException e) {
        return null;
      } finally {
        try {
          message.close();
        } catch (IOException e) {
          // Ignore
        }
      }
    }
  }

  private static class MockSocket extends Socket {
    final MockFrameReader frameReader;
    private final PipedOutputStream outputStream = new PipedOutputStream();
    private final PipedInputStream outputStreamSink = new PipedInputStream();
    private final PipedOutputStream inputStreamSource = new PipedOutputStream();
    private final PipedInputStream inputStream = new PipedInputStream();
    @Nullable private volatile Pipe serverToClientPipe;

    MockSocket(MockFrameReader frameReader) {
      this.frameReader = frameReader;
      try {
        outputStreamSink.connect(outputStream);
        inputStream.connect(inputStreamSource);
      } catch (IOException ex) {
        throw new AssertionError(ex);
      }
    }

    void setServerToClientPipe(Pipe serverToClientPipe) {
      this.serverToClientPipe = serverToClientPipe;
    }

    @Override
    public synchronized void close() {
      frameReader.nextFrameAtEndOfStream();
      Pipe pipe = this.serverToClientPipe;
      if (pipe != null) {
        try {
          pipe.sink().close();
        } catch (IOException ignored) {
          // The reader may already have closed the source with unread bytes remaining.
        }
      }
    }

    @Override
    public SocketAddress getLocalSocketAddress() {
      return InetSocketAddress.createUnresolved("localhost", 4000);
    }

    @Override
    public OutputStream getOutputStream() {
      return outputStream;
    }

    @Override
    public InputStream getInputStream() {
      return inputStream;
    }
  }

  private static class MockSslSocket extends SSLSocket {
    private Socket delegate;

    MockSslSocket(Socket socket) {
      delegate = socket;
    }

    @Override
    public String[] getSupportedCipherSuites() {
      return new String[0];
    }

    @Override
    public String[] getEnabledCipherSuites() {
      return new String[0];
    }

    @Override
    public void setEnabledCipherSuites(String[] suites) {

    }

    @Override
    public String[] getSupportedProtocols() {
      return new String[0];
    }

    @Override
    public String[] getEnabledProtocols() {
      return new String[0];
    }

    @Override
    public void setEnabledProtocols(String[] protocols) {

    }

    @Override
    public SSLSession getSession() {
      return null;
    }

    @Override
    public void addHandshakeCompletedListener(HandshakeCompletedListener listener) {

    }

    @Override
    public void removeHandshakeCompletedListener(HandshakeCompletedListener listener) {

    }

    @Override
    public void startHandshake() throws IOException {

    }

    @Override
    public void setUseClientMode(boolean mode) {

    }

    @Override
    public boolean getUseClientMode() {
      return false;
    }

    @Override
    public void setNeedClientAuth(boolean need) {

    }

    @Override
    public boolean getNeedClientAuth() {
      return false;
    }

    @Override
    public void setWantClientAuth(boolean want) {

    }

    @Override
    public boolean getWantClientAuth() {
      return false;
    }

    @Override
    public void setEnableSessionCreation(boolean flag) {

    }

    @Override
    public boolean getEnableSessionCreation() {
      return false;
    }

    @Override
    public synchronized void close() throws IOException {
      delegate.close();
    }

    @Override
    public SocketAddress getLocalSocketAddress() {
      return delegate.getLocalSocketAddress();
    }

    @Override
    public OutputStream getOutputStream() throws IOException {
      return delegate.getOutputStream();
    }

    @Override
    public InputStream getInputStream() throws IOException {
      return delegate.getInputStream();
    }
  }

  static class PingCallbackImpl implements ClientTransport.PingCallback {
    int invocationCount;
    long roundTripTime;
    Status failureCause;

    @Override
    public void onSuccess(long roundTripTimeNanos) {
      invocationCount++;
      this.roundTripTime = roundTripTimeNanos;
    }

    @Override
    public void onFailure(Status cause) {
      invocationCount++;
      this.failureCause = cause;
    }
  }

  private void shutdownAndVerify() {
    clientTransport.shutdown(SHUTDOWN_REASON);
    assertEquals(0, activeStreamCount());
    try {
      verify(frameWriter, timeout(TIME_OUT_MS)).close();
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
    frameReader.assertClosed();
  }

  private void shutdownAndVerifyRealReader() throws Exception {
    clientTransport.shutdown(SHUTDOWN_REASON);
    assertEquals(0, activeStreamCount());
    verify(frameWriter, timeout(TIME_OUT_MS)).close();
    verify(transportListener, timeout(TIME_OUT_MS)).transportTerminated();
  }

  private static TransportStats getTransportStats(InternalInstrumented<SocketStats> obj)
      throws ExecutionException, InterruptedException {
    return obj.getStats().get().data;
  }

  /** A FrameWriter to mock with CALL_REAL_METHODS option. */
  private static class MockFrameWriter implements FrameWriter {

    private Socket socket;
    private final Queue<Buffer> capturedBuffer;

    public MockFrameWriter(Socket socket, Queue<Buffer> capturedBuffer) {
      // Sets a socket to close. Some tests assumes that FrameWriter will close underlying sink
      // which will eventually close the socket.
      this.socket = socket;
      this.capturedBuffer = capturedBuffer;
    }

    @Override
    public void close() throws IOException {
      socket.close();
    }

    @Override
    public int maxDataLength() {
      return Integer.MAX_VALUE;
    }

    @Override
    public void data(boolean outFinished, int streamId, Buffer source, int byteCount)
        throws IOException {
      // simulate the side effect, and captures to internal queue.
      Buffer capture = new Buffer();
      capture.write(source, byteCount);
      capturedBuffer.add(capture);
    }

    // rest of methods are unimplemented

    @Override
    public void connectionPreface() throws IOException {}

    @Override
    public void ackSettings(Settings peerSettings) throws IOException {}

    @Override
    public void pushPromise(int streamId, int promisedStreamId, List<Header> requestHeaders)
        throws IOException {}

    @Override
    public void flush() throws IOException {}

    @Override
    public void synStream(boolean outFinished, boolean inFinished, int streamId,
        int associatedStreamId, List<Header> headerBlock) throws IOException {}

    @Override
    public void synReply(boolean outFinished, int streamId, List<Header> headerBlock)
        throws IOException {}

    @Override
    public void headers(int streamId, List<Header> headerBlock) throws IOException {}

    @Override
    public void rstStream(int streamId, ErrorCode errorCode) throws IOException {}

    @Override
    public void settings(Settings okHttpSettings) throws IOException {}

    @Override
    public void ping(boolean ack, int payload1, int payload2) throws IOException {}

    @Override
    public void goAway(int lastGoodStreamId, ErrorCode errorCode, byte[] debugData)
        throws IOException {}

    @Override
    public void windowUpdate(int streamId, long windowSizeIncrement) throws IOException {}
  }

  private static class RuntimeExceptionThrowingSocketFactory extends SocketFactory {
    RuntimeException exception;

    private RuntimeExceptionThrowingSocketFactory(RuntimeException exception) {
      this.exception = exception;
    }

    @Override
    public Socket createSocket(String s, int i) {
      throw exception;
    }

    @Override
    public Socket createSocket(String s, int i, InetAddress inetAddress, int i1) {
      throw exception;
    }

    @Override
    public Socket createSocket(InetAddress inetAddress, int i) {
      throw exception;
    }

    @Override
    public Socket createSocket(InetAddress inetAddress, int i, InetAddress inetAddress1, int i1) {
      throw exception;
    }
  }

  static class FakeSocketFactory extends SocketFactory {
    private Socket socket;

    public FakeSocketFactory(Socket socket) {
      this.socket = Preconditions.checkNotNull(socket, "socket");
    }

    @Override public Socket createSocket() {
      Preconditions.checkNotNull(this.socket, "socket");
      Socket socket = this.socket;
      this.socket = null;
      return socket;
    }

    @Override public Socket createSocket(InetAddress host, int port) {
      return createSocket();
    }

    @Override public Socket createSocket(
        InetAddress host, int port, InetAddress localAddress, int localPort) {
      return createSocket();
    }

    @Override public Socket createSocket(String host, int port) {
      return createSocket();
    }

    @Override public Socket createSocket(
        String host, int port, InetAddress localHost, int localPort) {
      return createSocket();
    }
  }

  static class FakeVariant implements Variant {
    @Nullable private FrameReader frameReader;
    @Nullable private BufferedSource realReaderSource;
    private FrameWriter frameWriter;
    volatile int readerMaxHeaderListSize = -1;

    public FakeVariant(FrameReader frameReader, FrameWriter frameWriter) {
      this.frameReader = frameReader;
      this.frameWriter = frameWriter;
    }

    public FakeVariant(BufferedSource realReaderSource, FrameWriter frameWriter) {
      this.realReaderSource = Preconditions.checkNotNull(realReaderSource, "realReaderSource");
      this.frameWriter = frameWriter;
    }

    @Override public Protocol getProtocol() {
      return Protocol.HTTP_2;
    }

    @Override public FrameReader newReader(BufferedSource source, boolean client) {
      if (realReaderSource != null) {
        BufferedSource readerSource = realReaderSource;
        realReaderSource = null;
        return new Http2().newReader(readerSource, client);
      }
      Preconditions.checkNotNull(this.frameReader, "frameReader");
      FrameReader frameReader = this.frameReader;
      this.frameReader = null;
      return frameReader;
    }

    @Override public FrameReader newReader(
        BufferedSource source, boolean client, int maxHeaderListSize) {
      readerMaxHeaderListSize = maxHeaderListSize;
      if (realReaderSource != null) {
        BufferedSource readerSource = realReaderSource;
        realReaderSource = null;
        return new Http2().newReader(readerSource, client, maxHeaderListSize);
      }
      return newReader(source, client);
    }

    @Override public FrameWriter newWriter(BufferedSink sink, boolean client) {
      Preconditions.checkNotNull(this.frameWriter, "frameWriter");
      FrameWriter frameWriter = this.frameWriter;
      this.frameWriter = null;
      return frameWriter;
    }
  }
}
