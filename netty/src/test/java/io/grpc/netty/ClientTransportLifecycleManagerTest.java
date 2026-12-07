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

package io.grpc.netty;

import static com.google.common.truth.Truth.assertThat;
import static org.mockito.Mockito.verify;

import io.grpc.Status;
import io.grpc.internal.ManagedClientTransport;
import io.grpc.internal.SimpleDisconnectError;
import io.netty.handler.codec.http2.StreamBufferingEncoder.Http2ChannelClosedException;
import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

/** Unit tests for {@link ClientTransportLifecycleManager}. */
@RunWith(JUnit4.class)
public class ClientTransportLifecycleManagerTest {

  @Rule
  public final MockitoRule mocks = MockitoJUnit.rule();

  @Mock
  private ManagedClientTransport.Listener listener;

  private ClientTransportLifecycleManager manager;

  @Before
  public void setUp() {
    manager = new ClientTransportLifecycleManager(listener);
  }

  @Test
  public void realNetworkErrorOverridesSelfInitiatedShutdownStatus() {
    Status gracefulStatus = Status.UNAVAILABLE.withDescription("Channel shutdown invoked");
    manager.notifyShutdown(gracefulStatus, SimpleDisconnectError.SUBCHANNEL_SHUTDOWN);

    Status networkStatus = Status.UNAVAILABLE
        .withCause(new IOException("Connection reset by peer"))
        .withDescription("Connection reset by peer");
    boolean wasFirstShutdown =
        manager.notifyShutdown(networkStatus, SimpleDisconnectError.SOCKET_ERROR);

    assertThat(wasFirstShutdown).isFalse();
    assertThat(manager.getShutdownStatus()).isSameInstanceAs(networkStatus);
  }

  @Test
  public void statusWithNoDiagnosticCauseDoesNotOverrideSelfInitiatedShutdown() {
    // Mirrors what happens on every ordinary graceful shutdown: the deliberate close() and the
    // channelInactive() it triggers both report generic, cause-less statuses. Neither carries any
    // new information, so neither should be allowed to clobber the original shutdown reason.
    Status gracefulStatus = Status.UNAVAILABLE.withDescription("shutdown called");
    manager.notifyShutdown(gracefulStatus, SimpleDisconnectError.SUBCHANNEL_SHUTDOWN);

    Status genericCloseStatus =
        Status.UNAVAILABLE.withDescription("Transport closed for unknown reason");
    manager.notifyShutdown(genericCloseStatus, SimpleDisconnectError.UNKNOWN);

    assertThat(manager.getShutdownStatus()).isSameInstanceAs(gracefulStatus);
  }

  @Test
  public void secondSelfInitiatedShutdownDoesNotOverrideFirst() {
    Status first = Status.UNAVAILABLE.withDescription("Channel shutdown invoked");
    manager.notifyShutdown(first, SimpleDisconnectError.SUBCHANNEL_SHUTDOWN);

    Status second = Status.UNAVAILABLE.withDescription("Another shutdown");
    manager.notifyShutdown(second, SimpleDisconnectError.SUBCHANNEL_SHUTDOWN);

    assertThat(manager.getShutdownStatus()).isSameInstanceAs(first);
  }

  @Test
  public void realNetworkErrorDoesNotOverrideAnotherRealNetworkError() {
    Status first = Status.UNAVAILABLE.withDescription("Connection reset");
    manager.notifyShutdown(first, SimpleDisconnectError.CONNECTION_RESET);

    Status second = Status.UNAVAILABLE.withDescription("Socket error");
    manager.notifyShutdown(second, SimpleDisconnectError.SOCKET_ERROR);

    // The first non-self-initiated shutdown status wins; it is not a self-initiated shutdown
    // that should be superseded.
    assertThat(manager.getShutdownStatus()).isSameInstanceAs(first);
  }

  @Test
  public void routineClosedChannelExceptionDoesNotOverrideSelfInitiatedShutdown() {
    Status gracefulStatus = Status.UNAVAILABLE.withDescription("Channel shutdown invoked");
    manager.notifyShutdown(gracefulStatus, SimpleDisconnectError.SUBCHANNEL_SHUTDOWN);

    Status closedChannelStatus = Status.UNAVAILABLE
        .withCause(new ClosedChannelException())
        .withDescription("closed channel artifact");
    manager.notifyShutdown(closedChannelStatus, SimpleDisconnectError.SOCKET_ERROR);

    assertThat(manager.getShutdownStatus()).isSameInstanceAs(gracefulStatus);
  }

  @Test
  public void routineHttp2ChannelClosedExceptionDoesNotOverrideSelfInitiatedShutdown() {
    Status gracefulStatus = Status.UNAVAILABLE.withDescription("Channel shutdown invoked");
    manager.notifyShutdown(gracefulStatus, SimpleDisconnectError.SUBCHANNEL_SHUTDOWN);

    Status bufferedStreamStatus = Status.UNAVAILABLE
        .withCause(new Http2ChannelClosedException())
        .withDescription("buffered stream artifact");
    manager.notifyShutdown(bufferedStreamStatus, SimpleDisconnectError.SOCKET_ERROR);

    assertThat(manager.getShutdownStatus()).isSameInstanceAs(gracefulStatus);
  }

  @Test
  public void listenerIsOnlyNotifiedOnceRegardlessOfOverride() {
    Status gracefulStatus = Status.UNAVAILABLE.withDescription("Channel shutdown invoked");
    manager.notifyShutdown(gracefulStatus, SimpleDisconnectError.SUBCHANNEL_SHUTDOWN);

    Status networkStatus = Status.UNAVAILABLE
        .withCause(new IOException("Connection reset by peer"))
        .withDescription("Connection reset by peer");
    manager.notifyShutdown(networkStatus, SimpleDisconnectError.SOCKET_ERROR);

    verify(listener).transportShutdown(gracefulStatus, SimpleDisconnectError.SUBCHANNEL_SHUTDOWN);
  }
}
