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

package io.grpc.stub;

import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.SECONDS;

import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ConnectivityState;
import io.grpc.EquivalentAddressGroup;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.NameResolver;
import io.grpc.NameResolverProvider;
import io.grpc.ServerServiceDefinition;
import io.grpc.StringMarshaller;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.inprocess.InProcessSocketAddress;
import io.grpc.stub.ClientCalls.ThreadSafeThreadlessExecutor;
import io.grpc.testing.GrpcCleanupRule;
import java.net.SocketAddress;
import java.net.URI;
import java.util.Collection;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests deferred request delivery with blocking v2 reads (grpc-java #12073). */
@RunWith(JUnit4.class)
public class BlockingV2PrototypeTest {
  private static final MethodDescriptor<String, String> METHOD =
      MethodDescriptor.newBuilder(StringMarshaller.INSTANCE, StringMarshaller.INSTANCE)
          .setFullMethodName("test/stream")
          .setType(MethodDescriptor.MethodType.SERVER_STREAMING)
          .build();

  @Rule public final GrpcCleanupRule cleanup = new GrpcCleanupRule();

  private enum Mode {
    SEPARATE,
    VIRTUAL,
    SHARED
  }

  @Test
  public void sequentialSeparateExecutors() throws Exception {
    compare(Mode.SEPARATE);
  }

  @Test
  public void virtualThreadPerRpc() throws Exception {
    // The stub module compiles against Java 8. Virtual threads require JDK 21+.
    try {
      Thread.class.getMethod("startVirtualThread", Runnable.class);
    } catch (NoSuchMethodException e) {
      Assume.assumeNoException(e);
    }
    compare(Mode.VIRTUAL);
  }

  @Test
  public void sequentialSharedExecutor() throws Exception {
    compare(Mode.SHARED);
  }

  @SuppressWarnings("deprecation")
  private void compare(Mode mode) throws Exception {
    CompletableFuture<StreamObserver<String>> firstReceived = new CompletableFuture<>();
    CompletableFuture<StreamObserver<String>> secondReceived = new CompletableFuture<>();
    ManagedChannel first = cleanup.register(
        InProcessChannelBuilder.forName(server(firstReceived)).directExecutor().build());
    DelayedResolver resolver = new DelayedResolver();
    String secondName = server(secondReceived);
    ManagedChannel second = cleanup.register(
        InProcessChannelBuilder.forTarget("delayed:///second")
            .nameResolverFactory(resolver)
            .directExecutor()
            .build());
    awaitReady(first);
    assertThat(second.getState(false)).isEqualTo(ConnectivityState.IDLE);

    ThreadSafeThreadlessExecutor shared =
        mode == Mode.SHARED ? new ThreadSafeThreadlessExecutor() : null;
    CompletableFuture<Void> started = new CompletableFuture<>();
    FutureTask<Void> reader = new FutureTask<>(() -> {
      BlockingClientCall<String, String> a = start(first, shared);
      if (mode == Mode.VIRTUAL) {
        read(a);
      } else {
        BlockingClientCall<String, String> b = start(second, shared);
        started.complete(null);
        read(a);
        read(b);
      }
      return null;
    });
    FutureTask<Void> other = new FutureTask<>(() -> {
      BlockingClientCall<String, String> b = start(second, null);
      started.complete(null);
      read(b);
      return null;
    });
    try {
      if (mode == Mode.VIRTUAL) {
        Thread.class.getMethod("startVirtualThread", Runnable.class).invoke(null, reader);
        firstReceived.get(5, SECONDS);
        Thread.class.getMethod("startVirtualThread", Runnable.class).invoke(null, other);
      } else {
        new Thread(reader).start();
      }
      StreamObserver<String> pending = firstReceived.get(5, SECONDS);
      started.get(5, SECONDS);
      assertThat(secondReceived.isDone()).isFalse();
      resolver.resolve(secondName);
      awaitReady(second);

      // Keep A unanswered through the observation window, even after B is ready.
      if (mode == Mode.SEPARATE) {
        try {
          secondReceived.get(1, SECONDS);
          throw new AssertionError("B arrived before the first read completed");
        } catch (java.util.concurrent.TimeoutException expected) {
          // B's executor has no reader yet.
        }
      } else {
        secondReceived.get(5, SECONDS);
      }
      reply(pending);
      reply(secondReceived.get(5, SECONDS));
      reader.get(5, SECONDS);
      if (mode == Mode.VIRTUAL) {
        other.get(5, SECONDS);
      }
    } finally {
      reader.cancel(true);
      other.cancel(true);
    }
  }

  private String server(CompletableFuture<StreamObserver<String>> received) throws Exception {
    String name = InProcessServerBuilder.generateName();
    cleanup.register(InProcessServerBuilder.forName(name).directExecutor()
        .addService(ServerServiceDefinition.builder("test")
            .addMethod(METHOD, ServerCalls.asyncServerStreamingCall(
                (String request, StreamObserver<String> observer) -> received.complete(observer)))
            .build())
        .build().start());
    return name;
  }

  private static void awaitReady(ManagedChannel channel) throws Exception {
    long deadline = System.nanoTime() + SECONDS.toNanos(5);
    ConnectivityState state;
    while ((state = channel.getState(true)) != ConnectivityState.READY) {
      CompletableFuture<Void> changed = new CompletableFuture<>();
      channel.notifyWhenStateChanged(state, () -> changed.complete(null));
      changed.get(deadline - System.nanoTime(), java.util.concurrent.TimeUnit.NANOSECONDS);
    }
  }

  private static BlockingClientCall<String, String> start(
      ManagedChannel channel, ThreadSafeThreadlessExecutor shared) {
    if (shared == null) {
      return ClientCalls.blockingV2ServerStreamingCall(channel, METHOD, CallOptions.DEFAULT, "req");
    }
    // Mirror blockingV2ServerStreamingCall, changing only executor ownership.
    ClientCall<String, String> call =
        channel.newCall(METHOD, CallOptions.DEFAULT.withExecutor(shared));
    BlockingClientCall<String, String> stream = new BlockingClientCall<>(call, shared);
    call.start(stream.getListener(), new Metadata());
    call.request(1);
    stream.sendSingleRequest("req");
    stream.halfClose();
    return stream;
  }

  private static void reply(StreamObserver<String> observer) {
    observer.onNext("ok");
    observer.onCompleted();
  }

  private static void read(BlockingClientCall<String, String> stream) throws Exception {
    assertThat(stream.read(15, SECONDS)).isEqualTo("ok");
    assertThat(stream.read(15, SECONDS)).isNull();
  }

  private static final class DelayedResolver extends NameResolverProvider {
    private final CompletableFuture<NameResolver.Listener2> listener = new CompletableFuture<>();

    @Override
    protected boolean isAvailable() {
      return true;
    }

    @Override
    protected int priority() {
      return 5;
    }

    @Override
    public Collection<Class<? extends SocketAddress>> getProducedSocketAddressTypes() {
      return Collections.singleton(InProcessSocketAddress.class);
    }

    @Override
    public String getDefaultScheme() {
      return "delayed";
    }

    @Override
    public NameResolver newNameResolver(URI target, NameResolver.Args args) {
      return new NameResolver() {
        @Override
        public String getServiceAuthority() {
          return "localhost";
        }

        @Override
        public void start(Listener2 value) {
          listener.complete(value);
        }

        @Override
        public void shutdown() {}
      };
    }

    void resolve(String name) throws Exception {
      listener.get(5, SECONDS).onResult(NameResolver.ResolutionResult.newBuilder()
          .setAddressesOrError(io.grpc.StatusOr.fromValue(Collections.singletonList(
              new EquivalentAddressGroup(new InProcessSocketAddress(name)))))
          .build());
    }
  }
}
