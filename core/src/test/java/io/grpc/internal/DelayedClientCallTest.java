/*
 * Copyright 2020 The gRPC Authors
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

package io.grpc.internal;

import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.google.common.util.concurrent.MoreExecutors;
import io.grpc.ClientCall;
import io.grpc.ClientCall.Listener;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall;
import io.grpc.ForwardingTestUtil;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

/** Tests for {@link DelayedClientCall}. */
@RunWith(JUnit4.class)
public class DelayedClientCallTest {
  @Rule
  public final MockitoRule mockitoRule = MockitoJUnit.rule();
  @Mock
  private ClientCall<String, Integer> mockRealCall;
  @Mock
  private ClientCall.Listener<Integer> listener;
  @Captor
  ArgumentCaptor<Status> statusCaptor;

  private final FakeClock fakeClock = new FakeClock();
  private final Executor callExecutor = MoreExecutors.directExecutor();

  @Test
  public void allMethodsForwarded() throws Exception {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "test", callExecutor, fakeClock.getScheduledExecutorService(), null);
    callMeMaybe(delayedClientCall.setCall(mockRealCall));
    ForwardingTestUtil.testMethodsForwarded(
        ClientCall.class,
        mockRealCall,
        delayedClientCall,
        Arrays.asList(ClientCall.class.getMethod("toString"),
            ClientCall.class.getMethod("start", Listener.class, Metadata.class)),
        new ForwardingTestUtil.ArgumentProvider() {
          @Override
          public Object get(Method method, int argPos, Class<?> clazz) {
            if (!Modifier.isFinal(clazz.getModifiers())) {
              return mock(clazz);
            }
            if (clazz.equals(String.class)) {
              return "message";
            }
            return null;
          }
        });
  }

  // Coverage for deadline exceeded before call started is enforced by
  // AbstractInteropTest.deadlineInPast().
  @Test
  public void deadlineExceededWhileCallIsStartedButStillPending() {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "tESt", callExecutor, fakeClock.getScheduledExecutorService(),
        Deadline.after(10, SECONDS, fakeClock.getDeadlineTicker()));

    delayedClientCall.start(listener, new Metadata());
    fakeClock.forwardTime(10, SECONDS);
    verify(listener).onClose(statusCaptor.capture(), any(Metadata.class));
    assertThat(statusCaptor.getValue().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
    assertThat(statusCaptor.getValue().getDescription())
        .isEqualTo("Deadline CallOptions was exceeded after 10.000000000s waiting for tESt");
  }

  @Test
  public void listenerEventsPropagated() {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "test", callExecutor, fakeClock.getScheduledExecutorService(),
        Deadline.after(10, SECONDS, fakeClock.getDeadlineTicker()));
    delayedClientCall.start(listener, new Metadata());
    callMeMaybe(delayedClientCall.setCall(mockRealCall));
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Listener<Integer>> listenerCaptor = ArgumentCaptor.forClass(Listener.class);
    verify(mockRealCall).start(listenerCaptor.capture(), any(Metadata.class));
    Listener<Integer> realCallListener = listenerCaptor.getValue();
    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("key", Metadata.ASCII_STRING_MARSHALLER), "value");
    realCallListener.onHeaders(metadata);
    verify(listener).onHeaders(metadata);
    realCallListener.onMessage(3);
    verify(listener).onMessage(3);
    realCallListener.onReady();
    verify(listener).onReady();
    Metadata trailer = new Metadata();
    trailer.put(Metadata.Key.of("key2", Metadata.ASCII_STRING_MARSHALLER), "value2");
    realCallListener.onClose(Status.DATA_LOSS, trailer);
    verify(listener).onClose(statusCaptor.capture(), eq(trailer));
    assertThat(statusCaptor.getValue().getCode()).isEqualTo(Status.Code.DATA_LOSS);
  }

  @Test
  public void setCallThenStart() {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "test", callExecutor, fakeClock.getScheduledExecutorService(), null);
    callMeMaybe(delayedClientCall.setCall(mockRealCall));
    delayedClientCall.start(listener, new Metadata());
    delayedClientCall.request(1);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Listener<Integer>> listenerCaptor = ArgumentCaptor.forClass(Listener.class);
    verify(mockRealCall).start(listenerCaptor.capture(), any(Metadata.class));
    Listener<Integer> realCallListener = listenerCaptor.getValue();
    verify(mockRealCall).request(1);
    realCallListener.onMessage(1);
    verify(listener).onMessage(1);
  }

  @Test
  public void startThenSetCall() {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "test", callExecutor, fakeClock.getScheduledExecutorService(), null);
    delayedClientCall.start(listener, new Metadata());
    delayedClientCall.request(1);
    Runnable r = delayedClientCall.setCall(mockRealCall);
    assertThat(r).isNotNull();
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Listener<Integer>> listenerCaptor = ArgumentCaptor.forClass(Listener.class);
    // start() must be called before setCall() returns (not in runnable), to ensure the in-use
    // counts keeping the channel alive after shutdown() don't momentarily decrease to zero.
    verify(mockRealCall).start(listenerCaptor.capture(), any(Metadata.class));
    r.run();
    Listener<Integer> realCallListener = listenerCaptor.getValue();
    verify(mockRealCall).request(1);
    realCallListener.onMessage(1);
    verify(listener).onMessage(1);
  }

  @Test
  @SuppressWarnings("unchecked")
  public void cancelThenSetCall() {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "test", callExecutor, fakeClock.getScheduledExecutorService(), null);
    delayedClientCall.start(listener, new Metadata());
    delayedClientCall.request(1);
    delayedClientCall.cancel("cancel", new StatusException(Status.CANCELLED));
    Runnable r = delayedClientCall.setCall(mockRealCall);
    assertThat(r).isNull();
    verify(mockRealCall, never()).start(any(Listener.class), any(Metadata.class));
    verify(mockRealCall, never()).request(1);
    verify(mockRealCall, never()).cancel(any(), any());
    verify(listener).onClose(any(), any());
  }

  @Test
  @SuppressWarnings("unchecked")
  public void setCallThenCancel() {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "test", callExecutor, fakeClock.getScheduledExecutorService(), null);
    delayedClientCall.start(listener, new Metadata());
    delayedClientCall.request(1);
    Runnable r = delayedClientCall.setCall(mockRealCall);
    assertThat(r).isNotNull();
    r.run();
    delayedClientCall.cancel("cancel", new StatusException(Status.CANCELLED));
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Listener<Integer>> listenerCaptor = ArgumentCaptor.forClass(Listener.class);
    verify(mockRealCall).start(listenerCaptor.capture(), any(Metadata.class));
    Listener<Integer> realCallListener = listenerCaptor.getValue();
    verify(mockRealCall).request(1);
    verify(mockRealCall).cancel(any(), any());
    realCallListener.onClose(Status.CANCELLED, null);
    verify(listener).onClose(Status.CANCELLED, null);
  }

  @Test
  public void drainPendingCallFails_cancelsRealCallAndIgnoresLaterCalls() {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "test", callExecutor, fakeClock.getScheduledExecutorService(), null);
    delayedClientCall.start(listener, new Metadata());
    delayedClientCall.request(1);
    delayedClientCall.request(2);
    RuntimeException error = new RuntimeException("fail");
    doThrow(error).when(mockRealCall).request(1);

    Runnable r = delayedClientCall.setCall(mockRealCall);
    assertThat(r).isNotNull();
    // Must not throw
    r.run();

    verify(mockRealCall).cancel(eq("Failed to drain pending calls"), same(error));
    // Remaining pending calls are discarded
    verify(mockRealCall, never()).request(2);

    // The real call was cancelled, so later calls from the application, which never cancelled,
    // must be ignored rather than reaching the real call (where they would throw)
    delayedClientCall.sendMessage("later");
    delayedClientCall.request(3);
    delayedClientCall.setMessageCompression(true);
    delayedClientCall.halfClose();
    delayedClientCall.cancel("app cancel", null);
    assertThat(delayedClientCall.isReady()).isFalse();
    verify(mockRealCall, never()).sendMessage(any());
    verify(mockRealCall, never()).request(3);
    verify(mockRealCall, never()).setMessageCompression(anyBoolean());
    verify(mockRealCall, never()).halfClose();
    verify(mockRealCall, never()).isReady();
    verify(mockRealCall).cancel(any(), any());

    // Callbacks from the real call are delivered to the application listener
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Listener<Integer>> listenerCaptor = ArgumentCaptor.forClass(Listener.class);
    verify(mockRealCall).start(listenerCaptor.capture(), any(Metadata.class));
    Status cancelled = Status.CANCELLED.withCause(error);
    listenerCaptor.getValue().onClose(cancelled, new Metadata());
    verify(listener).onClose(same(cancelled), any(Metadata.class));
  }

  @Test
  public void drainPendingCallThrowsError_cancelsRealCallAndRethrows() {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "test", callExecutor, fakeClock.getScheduledExecutorService(), null);
    delayedClientCall.start(listener, new Metadata());
    delayedClientCall.request(1);
    delayedClientCall.request(2);
    Error error = new Error("fake error");
    doThrow(error).when(mockRealCall).request(1);

    Runnable r = delayedClientCall.setCall(mockRealCall);
    assertThat(r).isNotNull();
    Error thrown = assertThrows(Error.class, r::run);
    assertThat(thrown).isSameInstanceAs(error);

    // Cleaned up as for other exceptions before rethrowing
    verify(mockRealCall).cancel(eq("Failed to drain pending calls"), same(error));
    verify(mockRealCall, never()).request(2);

    // Later calls from the application are ignored
    delayedClientCall.request(3);
    delayedClientCall.halfClose();
    verify(mockRealCall, never()).request(3);
    verify(mockRealCall, never()).halfClose();

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Listener<Integer>> listenerCaptor = ArgumentCaptor.forClass(Listener.class);
    verify(mockRealCall).start(listenerCaptor.capture(), any(Metadata.class));
    Status cancelled = Status.CANCELLED.withCause(error);
    listenerCaptor.getValue().onClose(cancelled, new Metadata());
    verify(listener).onClose(same(cancelled), any(Metadata.class));
  }

  @Test
  public void delayedCallsRunUnderContext() throws Exception {
    Context.Key<Object> contextKey = Context.key("foo");
    Object goldenValue = new Object();
    DelayedClientCall<String, Integer> delayedClientCall =
        Context.current().withValue(contextKey, goldenValue).call(() ->
            new DelayedClientCall<>(
                "test", callExecutor, fakeClock.getScheduledExecutorService(), null));
    AtomicReference<Context> readyContext = new AtomicReference<>();
    delayedClientCall.start(new ClientCall.Listener<Integer>() {
      @Override public void onReady() {
        readyContext.set(Context.current());
      }
    }, new Metadata());
    AtomicReference<Context> startContext = new AtomicReference<>();
    Runnable r = delayedClientCall.setCall(new SimpleForwardingClientCall<String, Integer>(
        mockRealCall) {
      @Override public void start(Listener<Integer> listener, Metadata metadata) {
        startContext.set(Context.current());
        listener.onReady(); // Delayed until call finishes draining
        assertThat(readyContext.get()).isNull();
        super.start(listener, metadata);
      }
    });
    assertThat(r).isNotNull();
    r.run();
    assertThat(contextKey.get(startContext.get())).isEqualTo(goldenValue);
    assertThat(contextKey.get(readyContext.get())).isEqualTo(goldenValue);
  }

  @Test
  public void listenerThrowsInPendingCallback_cancelsRealCall() {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "test", callExecutor, fakeClock.getScheduledExecutorService(), null);
    final RuntimeException boom = new RuntimeException("boom");
    ClientCall.Listener<Integer> throwingListener = new ClientCall.Listener<Integer>() {
      @Override
      public void onMessage(Integer msg) {
        throw boom;
      }
    };
    delayedClientCall.start(throwingListener, new Metadata());
    // Deliver onMessage while the wrapping DelayedListener is still buffering, by firing
    // it from within realCall.start() — drainPendingCalls has not yet flipped the listener
    // to pass-through. The queued onMessage is then drained and throws; the fix must catch
    // the throwable and cancel the real call rather than let it escape.
    Runnable r = delayedClientCall.setCall(new SimpleForwardingClientCall<String, Integer>(
        mockRealCall) {
      @Override
      public void start(Listener<Integer> listener, Metadata metadata) {
        super.start(listener, metadata);
        listener.onMessage(42);
      }
    });
    assertThat(r).isNotNull();
    r.run(); // Must not propagate `boom`.
    verify(mockRealCall).cancel(eq("Failed to read message."), eq(boom));
  }

  @Test
  public void listenerThrowsInPendingOnHeaders_cancelsRealCall() {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "test", callExecutor, fakeClock.getScheduledExecutorService(), null);
    final RuntimeException boom = new RuntimeException("boom");
    ClientCall.Listener<Integer> throwingListener = new ClientCall.Listener<Integer>() {
      @Override
      public void onHeaders(Metadata headers) {
        throw boom;
      }
    };
    delayedClientCall.start(throwingListener, new Metadata());
    Runnable r = delayedClientCall.setCall(new SimpleForwardingClientCall<String, Integer>(
        mockRealCall) {
      @Override
      public void start(Listener<Integer> listener, Metadata metadata) {
        super.start(listener, metadata);
        listener.onHeaders(new Metadata());
      }
    });
    assertThat(r).isNotNull();
    r.run();
    verify(mockRealCall).cancel(eq("Failed to read headers"), eq(boom));
  }

  @Test
  public void listenerThrowsInPendingOnReady_cancelsRealCall() {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "test", callExecutor, fakeClock.getScheduledExecutorService(), null);
    final RuntimeException boom = new RuntimeException("boom");
    ClientCall.Listener<Integer> throwingListener = new ClientCall.Listener<Integer>() {
      @Override
      public void onReady() {
        throw boom;
      }
    };
    delayedClientCall.start(throwingListener, new Metadata());
    Runnable r = delayedClientCall.setCall(new SimpleForwardingClientCall<String, Integer>(
        mockRealCall) {
      @Override
      public void start(Listener<Integer> listener, Metadata metadata) {
        super.start(listener, metadata);
        listener.onReady();
      }
    });
    assertThat(r).isNotNull();
    r.run();
    verify(mockRealCall).cancel(eq("Failed to call onReady."), eq(boom));
  }

  @Test
  public void onCloseExceptionCaughtAndLogged() {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "test", callExecutor, fakeClock.getScheduledExecutorService(), null);
    final RuntimeException boom = new RuntimeException("boom");
    final AtomicReference<Status> observed = new AtomicReference<>();
    ClientCall.Listener<Integer> throwingListener = new ClientCall.Listener<Integer>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        observed.set(status);
        throw boom;
      }
    };
    delayedClientCall.start(throwingListener, new Metadata());
    Runnable r = delayedClientCall.setCall(new SimpleForwardingClientCall<String, Integer>(
        mockRealCall) {
      @Override
      public void start(Listener<Integer> listener, Metadata metadata) {
        super.start(listener, metadata);
        listener.onClose(Status.DATA_LOSS, new Metadata());
      }
    });
    assertThat(r).isNotNull();
    r.run(); // Must not propagate `boom`.
    assertThat(observed.get().getCode()).isEqualTo(Status.Code.DATA_LOSS);
    verify(mockRealCall, never()).cancel(any(), any());
  }

  @Test
  public void listenerThrowsInPassThroughOnMessage_cancelsRealCall() {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "test", callExecutor, fakeClock.getScheduledExecutorService(), null);
    final RuntimeException boom = new RuntimeException("boom");
    ClientCall.Listener<Integer> throwingListener = new ClientCall.Listener<Integer>() {
      @Override
      public void onMessage(Integer msg) {
        throw boom;
      }
    };
    delayedClientCall.start(throwingListener, new Metadata());
    Runnable r = delayedClientCall.setCall(mockRealCall);
    assertThat(r).isNotNull();
    r.run(); // drain completes, listener transitions to passThrough
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Listener<Integer>> listenerCaptor = ArgumentCaptor.forClass(Listener.class);
    verify(mockRealCall).start(listenerCaptor.capture(), any(Metadata.class));
    Listener<Integer> realCallListener = listenerCaptor.getValue();
    realCallListener.onMessage(42); // dispatched on passThrough fast path
    verify(mockRealCall).cancel(eq("Failed to read message."), eq(boom));
  }

  @Test
  public void listenerThrowsInPassThroughOnHeaders_cancelsRealCall() {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "test", callExecutor, fakeClock.getScheduledExecutorService(), null);
    final RuntimeException boom = new RuntimeException("boom");
    ClientCall.Listener<Integer> throwingListener = new ClientCall.Listener<Integer>() {
      @Override
      public void onHeaders(Metadata headers) {
        throw boom;
      }
    };
    delayedClientCall.start(throwingListener, new Metadata());
    Runnable r = delayedClientCall.setCall(mockRealCall);
    assertThat(r).isNotNull();
    r.run();
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Listener<Integer>> listenerCaptor = ArgumentCaptor.forClass(Listener.class);
    verify(mockRealCall).start(listenerCaptor.capture(), any(Metadata.class));
    Listener<Integer> realCallListener = listenerCaptor.getValue();
    realCallListener.onHeaders(new Metadata());
    verify(mockRealCall).cancel(eq("Failed to read headers"), eq(boom));
  }

  @Test
  public void listenerThrowsInPassThroughOnReady_cancelsRealCall() {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "test", callExecutor, fakeClock.getScheduledExecutorService(), null);
    final RuntimeException boom = new RuntimeException("boom");
    ClientCall.Listener<Integer> throwingListener = new ClientCall.Listener<Integer>() {
      @Override
      public void onReady() {
        throw boom;
      }
    };
    delayedClientCall.start(throwingListener, new Metadata());
    Runnable r = delayedClientCall.setCall(mockRealCall);
    assertThat(r).isNotNull();
    r.run();
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Listener<Integer>> listenerCaptor = ArgumentCaptor.forClass(Listener.class);
    verify(mockRealCall).start(listenerCaptor.capture(), any(Metadata.class));
    Listener<Integer> realCallListener = listenerCaptor.getValue();
    realCallListener.onReady();
    verify(mockRealCall).cancel(eq("Failed to call onReady."), eq(boom));
  }

  @Test
  public void listenerThrowsInPassThrough_subsequentCallbacksSwallowedAndOnCloseOverridden() {
    DelayedClientCall<String, Integer> delayedClientCall = new DelayedClientCall<>(
        "test", callExecutor, fakeClock.getScheduledExecutorService(), null);
    final RuntimeException boom = new RuntimeException("boom");
    final AtomicReference<Integer> lastMessage = new AtomicReference<>();
    final AtomicReference<Status> closeStatus = new AtomicReference<>();
    final AtomicReference<Metadata> closeTrailers = new AtomicReference<>();
    ClientCall.Listener<Integer> throwingListener = new ClientCall.Listener<Integer>() {
      @Override
      public void onMessage(Integer msg) {
        lastMessage.set(msg);
        if (msg == 1) {
          throw boom;
        }
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        closeStatus.set(status);
        closeTrailers.set(trailers);
      }
    };
    delayedClientCall.start(throwingListener, new Metadata());
    Runnable r = delayedClientCall.setCall(mockRealCall);
    assertThat(r).isNotNull();
    r.run();
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Listener<Integer>> listenerCaptor = ArgumentCaptor.forClass(Listener.class);
    verify(mockRealCall).start(listenerCaptor.capture(), any(Metadata.class));
    Listener<Integer> realCallListener = listenerCaptor.getValue();

    realCallListener.onMessage(1); // throws -> exceptionStatus captured
    assertThat(lastMessage.get()).isEqualTo(1);
    verify(mockRealCall).cancel(eq("Failed to read message."), eq(boom));

    // Later callbacks are swallowed — the listener must not see message 2.
    realCallListener.onMessage(2);
    assertThat(lastMessage.get()).isEqualTo(1);

    // Transport onClose with OK must be overridden by the captured CANCELLED status.
    Metadata serverTrailers = new Metadata();
    serverTrailers.put(Metadata.Key.of("k", Metadata.ASCII_STRING_MARSHALLER), "v");
    realCallListener.onClose(Status.OK, serverTrailers);
    assertThat(closeStatus.get().getCode()).isEqualTo(Status.Code.CANCELLED);
    assertThat(closeStatus.get().getCause()).isEqualTo(boom);
    // Trailers replaced to avoid mixing sources.
    assertThat(closeTrailers.get()).isNotSameInstanceAs(serverTrailers);
  }

  private void callMeMaybe(Runnable r) {
    if (r != null) {
      r.run();
    }
  }
}
