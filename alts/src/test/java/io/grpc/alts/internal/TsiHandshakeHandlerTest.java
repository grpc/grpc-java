/*
 * Copyright 2026 The gRPC Authors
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

package io.grpc.alts.internal;

import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.ChannelLogger;
import io.grpc.ChannelLogger.ChannelLogLevel;
import io.grpc.SecurityLevel;
import io.grpc.Status;
import io.grpc.alts.internal.TsiHandshakeHandler.HandshakeValidator;
import io.grpc.netty.InternalProtocolNegotiationEvent;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;

@RunWith(JUnit4.class)
public class TsiHandshakeHandlerTest {
  private static final long HANDSHAKE_TIMEOUT_SECONDS = 5;
  private final AsyncSemaphore semaphore = new AsyncSemaphore(1);
  private final AltsHandshakerStub stub = mock(AltsHandshakerStub.class);
  private final ChannelLogger logger = mock(ChannelLogger.class);
  private final AltsHandshakerClient client =
      new AltsHandshakerClient(stub, new AltsHandshakerOptions(null), logger);
  private final HandshakeValidator validator = mock(HandshakeValidator.class);
  private Throwable failure;
  private EmbeddedChannel channel;
  private ChannelHandlerContext ctx;

  @Before
  public void setUp() {
    initChannel(/* isClient= */ true);
  }

  private void initChannel(boolean isClient) {
    if (channel != null) {
      channel.finishAndReleaseAll();
    }
    failure = null;
    channel = new EmbeddedChannel(
        new TsiHandshakeHandler(new ChannelInboundHandlerAdapter(),
            new NettyTsiHandshaker(new AltsTsiHandshaker(isClient, client, logger)),
            validator, semaphore, HANDSHAKE_TIMEOUT_SECONDS, logger),
        new ChannelInboundHandlerAdapter() {
          @Override
          public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            failure = cause;
            // The transport's WriteBufferingAndExceptionHandler closes on negotiation failure.
            ctx.close();
          }
        });
    ctx = channel.pipeline().firstContext();
  }

  @After
  public void tearDown() {
    channel.finishAndReleaseAll();
  }

  @Test
  public void handshakeCompletesBeforeTimeoutAndReturnsPermit() throws Exception {
    byte[] peerFrame = MockAltsHandshakerResp.getOutFrame().toByteArray();
    when(stub.send(any())).thenReturn(MockAltsHandshakerResp.getOkResponse(0),
        MockAltsHandshakerResp.getFinishedResponse(peerFrame.length));
    when(validator.validatePeerObject(any())).thenReturn(
        new HandshakeValidator.SecurityDetails(SecurityLevel.PRIVACY_AND_INTEGRITY, null));

    startHandshake();
    ChannelFuture next = semaphore.acquire(ctx);
    assertThat(next.isDone()).isFalse();
    channel.advanceTimeBy(HANDSHAKE_TIMEOUT_SECONDS - 1, SECONDS);
    // Simulate receiving the peer's handshake frame before the deadline.
    channel.writeInbound(Unpooled.wrappedBuffer(peerFrame));

    assertThat(channel.pipeline().get(TsiFrameHandler.class)).isNotNull();
    assertThat(next.isSuccess()).isTrue();
    channel.advanceTimeBy(1, SECONDS);
    channel.runScheduledPendingTasks();
    assertThat(failure).isNull();
    assertThat(channel.isActive()).isTrue();
    // The next waiter holds the only permit, so another acquire must remain pending.
    assertThat(semaphore.acquire(ctx).isDone()).isFalse();
  }

  @Test
  public void handshakeTimeoutClosesChannelAndReturnsPermit() throws Exception {
    when(stub.send(any())).thenReturn(MockAltsHandshakerResp.getOkResponse(0));
    // Simulate another connection holding the only permit while this handshake waits.
    assertThat(semaphore.acquire(ctx).isSuccess()).isTrue();
    startHandshake();
    channel.advanceTimeBy(HANDSHAKE_TIMEOUT_SECONDS - 1, SECONDS);

    // The other connection releases its permit, so this handshake can send its first frame.
    semaphore.release();
    channel.runPendingTasks();
    assertThat(channel.outboundMessages()).hasSize(1);

    // Queue a waiter to observe when this handshake returns the permit.
    ChannelFuture next = semaphore.acquire(ctx);
    assertThat(next.isDone()).isFalse();
    doAnswer(invocation -> {
      assertThat(next.isDone()).isFalse();
      return null;
    }).when(stub).close();

    // The peer never replies. Only one second remains because queuing counts toward the timeout.
    channel.advanceTimeBy(1, SECONDS);
    channel.runScheduledPendingTasks();

    assertHandshakeTimedOut();
    verify(stub).close();
    // Closing the channel hands the only permit to the waiter. A further acquire must wait.
    assertThat(next.isSuccess()).isTrue();
    // The next waiter holds the only permit, so another acquire must remain pending.
    assertThat(semaphore.acquire(ctx).isDone()).isFalse();
  }

  @Test
  public void handshakeTimeoutWhileQueuedCancelsAcquire() throws Exception {
    assertThat(semaphore.acquire(ctx).isSuccess()).isTrue();
    ChannelPromise pendingAcquire = ctx.newPromise();
    startHandshake(pendingAcquire);
    ChannelFuture next = semaphore.acquire(ctx);
    assertThat(pendingAcquire.isDone()).isFalse();
    assertThat(next.isDone()).isFalse();

    channel.advanceTimeBy(HANDSHAKE_TIMEOUT_SECONDS, SECONDS);
    channel.runScheduledPendingTasks();

    assertHandshakeTimedOut();
    // Cancellation must happen before the original holder returns its permit.
    assertThat(pendingAcquire.isCancelled()).isTrue();
    assertThat(next.isDone()).isFalse();
    assertThat(channel.outboundMessages()).isEmpty();
    verify(stub, never()).send(any());

    semaphore.release();
    assertThat(next.isSuccess()).isTrue();
    assertThat(semaphore.acquire(ctx).isDone()).isFalse();
  }

  @Test
  public void handshakeTimeoutDuringPermitHandoffReturnsPermitOnce() throws Exception {
    assertThat(semaphore.acquire(ctx).isSuccess()).isTrue();
    ChannelPromise pendingAcquire = new DefaultChannelPromise(channel, channel.eventLoop()) {
      @Override
      public ChannelPromise setSuccess() {
        // release() has popped this promise, but has not completed it yet. Let the timeout
        // close the channel now, before operationComplete receives the transferred permit.
        channel.advanceTimeBy(HANDSHAKE_TIMEOUT_SECONDS, SECONDS);
        channel.runScheduledPendingTasks();
        assertHandshakeTimedOut();
        assertThat(isDone()).isFalse();
        return super.setSuccess();
      }
    };
    startHandshake(pendingAcquire);
    ChannelFuture next = semaphore.acquire(ctx);
    ChannelFuture afterNext = semaphore.acquire(ctx);
    assertThat(pendingAcquire.isDone()).isFalse();

    semaphore.release();
    channel.runPendingTasks();

    assertThat(pendingAcquire.isSuccess()).isTrue();
    assertThat(next.isSuccess()).isTrue();
    // The late callback must return exactly one permit, without starting a handshake.
    assertThat(afterNext.isDone()).isFalse();
    assertThat(channel.outboundMessages()).isEmpty();
    verify(stub, never()).send(any());

    semaphore.release();
    assertThat(afterNext.isSuccess()).isTrue();
    assertThat(semaphore.acquire(ctx).isDone()).isFalse();
  }

  @Test
  public void serverSilentConnectionDoesNotAcquirePermitAndTimesOut() throws Exception {
    initChannel(/* isClient= */ false);
    startHandshake();

    ChannelFuture probe = semaphore.acquire(ctx);
    assertThat(probe.isSuccess()).isTrue();
    semaphore.release();

    // Empty read must not acquire a permit or invoke the handshaker.
    channel.writeInbound(Unpooled.EMPTY_BUFFER);
    probe = semaphore.acquire(ctx);
    assertThat(probe.isSuccess()).isTrue();
    semaphore.release();
    verify(stub, never()).send(any());

    channel.advanceTimeBy(HANDSHAKE_TIMEOUT_SECONDS, SECONDS);
    channel.runScheduledPendingTasks();

    assertHandshakeTimedOut();
    verify(stub, never()).send(any());
    assertThat(semaphore.acquire(ctx).isSuccess()).isTrue();
  }

  @Test
  public void serverSilentDisconnectDoesNotAcquirePermit() throws Exception {
    initChannel(/* isClient= */ false);
    startHandshake();

    channel.close();

    verify(stub, never()).send(any());
    assertThat(semaphore.acquire(ctx).isSuccess()).isTrue();
  }

  @Test
  public void serverAcquiresPermitOnFirstByteAndCompletesHandshake() throws Exception {
    initChannel(/* isClient= */ false);
    byte[] peerFrame = MockAltsHandshakerResp.getOutFrame().toByteArray();
    when(stub.send(any())).thenReturn(
        MockAltsHandshakerResp.getEmptyOutFrameResponse(1),
        MockAltsHandshakerResp.getFinishedResponse(peerFrame.length));
    when(validator.validatePeerObject(any())).thenReturn(
        new HandshakeValidator.SecurityDetails(SecurityLevel.PRIVACY_AND_INTEGRITY, null));

    startHandshake();
    ChannelFuture probe = semaphore.acquire(ctx);
    assertThat(probe.isSuccess()).isTrue();
    semaphore.release();

    // First inbound byte acquires the permit and starts the server handshake.
    channel.writeInbound(Unpooled.wrappedBuffer(new byte[] {1}));
    ChannelFuture next = semaphore.acquire(ctx);
    assertThat(next.isDone()).isFalse();
    verify(stub, times(1)).send(any());

    channel.writeInbound(Unpooled.wrappedBuffer(peerFrame));
    assertThat(channel.pipeline().get(TsiFrameHandler.class)).isNotNull();
    assertThat(next.isSuccess()).isTrue();
    assertThat(semaphore.acquire(ctx).isDone()).isFalse();
  }

  @Test
  public void serverQueuesOnFirstByteAndProcessesBufferedBytesOnPermit() throws Exception {
    initChannel(/* isClient= */ false);
    when(stub.send(any())).thenReturn(MockAltsHandshakerResp.getFinishedResponse(4));
    when(validator.validatePeerObject(any())).thenReturn(
        new HandshakeValidator.SecurityDetails(SecurityLevel.PRIVACY_AND_INTEGRITY, null));
    assertThat(semaphore.acquire(ctx).isSuccess()).isTrue();

    startHandshake();
    // Arrival of multiple chunks before permit grant must queue once and buffer all bytes.
    channel.writeInbound(Unpooled.wrappedBuffer(new byte[] {1, 2}));
    channel.writeInbound(Unpooled.wrappedBuffer(new byte[] {3, 4}));
    ChannelFuture next = semaphore.acquire(ctx);
    assertThat(next.isDone()).isFalse();
    assertThat(channel.outboundMessages()).isEmpty();
    verify(stub, never()).send(any());

    semaphore.release();
    channel.runPendingTasks();

    ArgumentCaptor<HandshakerReq> reqCaptor = ArgumentCaptor.forClass(HandshakerReq.class);
    verify(stub, times(1)).send(reqCaptor.capture());
    assertThat(reqCaptor.getValue().getServerStart().getInBytes().toByteArray())
        .isEqualTo(new byte[] {1, 2, 3, 4});
    assertThat(channel.outboundMessages()).hasSize(1);
    assertThat(channel.pipeline().get(TsiFrameHandler.class)).isNotNull();
    assertThat(next.isSuccess()).isTrue();
    assertThat(semaphore.acquire(ctx).isDone()).isFalse();
  }

  @Test
  public void serverChannelInactiveWhileQueuedReleasesPermitOnLateDelivery() throws Exception {
    initChannel(/* isClient= */ false);
    assertThat(semaphore.acquire(ctx).isSuccess()).isTrue();
    startHandshake();

    channel.writeInbound(Unpooled.wrappedBuffer(new byte[] {1}));
    channel.pipeline().fireChannelInactive();
    ChannelFuture next = semaphore.acquire(ctx);
    assertThat(next.isDone()).isFalse();

    semaphore.release();
    channel.runPendingTasks();

    verify(stub, never()).send(any());
    assertThat(next.isSuccess()).isTrue();
    assertThat(semaphore.acquire(ctx).isDone()).isFalse();
  }

  @Test
  public void serverBuffersUpToMaxBytesWhileQueuedAndProcessesOnPermit() throws Exception {
    initChannel(/* isClient= */ false);
    int maxBytes = TsiHandshakeHandler.MAX_BYTES_BUFFERED_WHILE_QUEUED;
    byte[] maxPayload = new byte[maxBytes];
    maxPayload[0] = 1;
    maxPayload[maxBytes - 1] = 2;
    when(stub.send(any())).thenReturn(MockAltsHandshakerResp.getFinishedResponse(maxBytes));
    when(validator.validatePeerObject(any())).thenReturn(
        new HandshakeValidator.SecurityDetails(SecurityLevel.PRIVACY_AND_INTEGRITY, null));
    assertThat(semaphore.acquire(ctx).isSuccess()).isTrue();

    startHandshake();
    channel.writeInbound(Unpooled.wrappedBuffer(maxPayload));
    assertThat(failure).isNull();
    assertThat(channel.isOpen()).isTrue();
    verify(stub, never()).send(any());

    semaphore.release();
    channel.runPendingTasks();

    ArgumentCaptor<HandshakerReq> reqCaptor = ArgumentCaptor.forClass(HandshakerReq.class);
    verify(stub, times(1)).send(reqCaptor.capture());
    byte[] sent = reqCaptor.getValue().getServerStart().getInBytes().toByteArray();
    assertThat(sent).hasLength(maxBytes);
    assertThat(sent[0]).isEqualTo(1);
    assertThat(sent[maxBytes - 1]).isEqualTo(2);
    assertThat(channel.pipeline().get(TsiFrameHandler.class)).isNotNull();
  }

  @Test
  public void serverExceedingMaxBufferedBytesWhileQueuedFailsAndCancelsAcquire() throws Exception {
    initChannel(/* isClient= */ false);
    assertThat(semaphore.acquire(ctx).isSuccess()).isTrue();
    startHandshake();

    channel.writeInbound(Unpooled.wrappedBuffer(
        new byte[TsiHandshakeHandler.MAX_BYTES_BUFFERED_WHILE_QUEUED]));
    ChannelFuture next = semaphore.acquire(ctx);
    assertThat(failure).isNull();
    assertThat(channel.isOpen()).isTrue();
    assertThat(next.isDone()).isFalse();

    // One byte over the limit must fail immediately and cancel the pending acquire.
    channel.writeInbound(Unpooled.wrappedBuffer(new byte[] {1}));
    assertThat(failure).isNotNull();
    Status status = Status.fromThrowable(failure);
    assertThat(status.getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(channel.isOpen()).isFalse();
    verify(logger).log(
        ChannelLogLevel.WARNING,
        "ALTS handshake: too many bytes received while waiting for permit");
    verify(stub, never()).send(any());

    semaphore.release();
    assertThat(next.isSuccess()).isTrue();
    assertThat(semaphore.acquire(ctx).isDone()).isFalse();
  }

  @Test
  public void clientBytesReceivedWhileQueuedWaitsForPermitAndSendsClientInitFirst()
      throws Exception {
    byte[] peerFrame = MockAltsHandshakerResp.getOutFrame().toByteArray();
    when(stub.send(any())).thenReturn(MockAltsHandshakerResp.getOkResponse(0),
        MockAltsHandshakerResp.getFinishedResponse(peerFrame.length));
    when(validator.validatePeerObject(any())).thenReturn(
        new HandshakeValidator.SecurityDetails(SecurityLevel.PRIVACY_AND_INTEGRITY, null));
    assertThat(semaphore.acquire(ctx).isSuccess()).isTrue();

    startHandshake();
    // A misbehaving peer speaking before the client acquires a permit must not bypass the queue.
    channel.writeInbound(Unpooled.wrappedBuffer(peerFrame));
    verify(stub, never()).send(any());
    assertThat(channel.outboundMessages()).isEmpty();

    semaphore.release();
    channel.runPendingTasks();

    ArgumentCaptor<HandshakerReq> reqCaptor = ArgumentCaptor.forClass(HandshakerReq.class);
    verify(stub, times(2)).send(reqCaptor.capture());
    assertThat(reqCaptor.getAllValues().get(0).hasClientStart()).isTrue();
    assertThat(reqCaptor.getAllValues().get(1).hasNext()).isTrue();
    assertThat(reqCaptor.getAllValues().get(1).getNext().getInBytes().toByteArray())
        .isEqualTo(peerFrame);
    // One frame from startClientHandshake() and one from the finished next() response.
    assertThat(channel.outboundMessages()).hasSize(2);
    assertThat(channel.pipeline().get(TsiFrameHandler.class)).isNotNull();
  }

  private void assertHandshakeTimedOut() {
    assertThat(failure).isNotNull();
    Status status = Status.fromThrowable(failure);
    assertThat(status.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(status.getDescription()).isEqualTo("ALTS handshake timed out");
    assertThat(channel.isOpen()).isFalse();
    verify(logger).log(ChannelLogLevel.WARNING, "ALTS handshake timed out");
  }

  private void startHandshake(ChannelPromise pendingAcquire) throws Exception {
    ChannelHandlerContext acquireCtx = mock(ChannelHandlerContext.class, delegatesTo(ctx));
    when(acquireCtx.newPromise()).thenReturn(pendingAcquire);
    channel.freezeTime();
    ((TsiHandshakeHandler) ctx.handler()).userEventTriggered(
        acquireCtx, InternalProtocolNegotiationEvent.getDefault());
  }

  private void startHandshake() {
    channel.freezeTime();
    channel.pipeline().fireUserEventTriggered(InternalProtocolNegotiationEvent.getDefault());
  }
}
