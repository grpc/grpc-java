/*
 * Copyright 2025 The gRPC Authors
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

package io.grpc.xds.internal.extauthz;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.protobuf.ByteString;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ForwardingClientCallListener.SimpleForwardingClientCallListener;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.internal.DelayedClientCall;
import io.grpc.internal.FakeClock;
import io.grpc.testing.GrpcCleanupRule;
import io.grpc.testing.TestMethodDescriptors;
import io.grpc.xds.internal.extauthz.ExtAuthzTestHelper.CapturingClientCall;
import io.grpc.xds.internal.extauthz.ExtAuthzTestHelper.CapturingListener;
import io.grpc.xds.internal.grpcservice.HeaderValue;
import io.grpc.xds.internal.headermutations.HeaderMutations;
import io.grpc.xds.internal.headermutations.HeaderMutator;
import io.grpc.xds.internal.headermutations.HeaderValueOption;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Unit tests for {@link MutatingClientCall}.
 */
@RunWith(JUnit4.class)
public class MutatingClientCallTest {

  private static final Metadata.Key<String> REQ_KEY =
      Metadata.Key.of("x-req-key", Metadata.ASCII_STRING_MARSHALLER);
  private static final Metadata.Key<String> RESP_KEY =
      Metadata.Key.of("x-resp-key", Metadata.ASCII_STRING_MARSHALLER);

  @Rule
  public final GrpcCleanupRule grpcCleanup = new GrpcCleanupRule();

  private HeaderMutations requestMutations;
  private HeaderMutations responseMutations;

  @Before
  public void setUp() {
    HeaderValueOption requestOption = HeaderValueOption.create(
        HeaderValue.create("x-req-key", "req-value"),
        HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD);
    HeaderValueOption responseOption = HeaderValueOption.create(
        HeaderValue.create("x-resp-key", "resp-value"),
        HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD);
    requestMutations = HeaderMutations.create(ImmutableList.of(requestOption), ImmutableList.of());
    responseMutations =
        HeaderMutations.create(ImmutableList.of(responseOption), ImmutableList.of());
  }

  private MutatingClientCall<Void, Void> newMutatingCall(
      ClientCall<Void, Void> delegate,
      HeaderMutations reqMutations,
      HeaderMutations respMutations) {
    return new MutatingClientCall<>(
        delegate, reqMutations, respMutations, HeaderMutator.HEADER_MUTATOR);
  }

  private ManagedChannel newInProcessChannel(ServerCallHandler<Void, Void> handler)
      throws Exception {
    MethodDescriptor<Void, Void> method = TestMethodDescriptors.voidMethod();
    String serverName = InProcessServerBuilder.generateName();
    grpcCleanup.register(InProcessServerBuilder.forName(serverName)
        .directExecutor()
        .addService(ServerServiceDefinition.builder(method.getServiceName())
            .addMethod(method, handler)
            .build())
        .build()
        .start());
    return grpcCleanup.register(
        InProcessChannelBuilder.forName(serverName).directExecutor().build());
  }

  private CapturingListener<Void> executeInProcessCall(
      ServerCallHandler<Void, Void> handler,
      HeaderMutations reqMutations,
      HeaderMutations respMutations) throws Exception {
    ManagedChannel channel = newInProcessChannel(handler);
    MutatingClientCall<Void, Void> call = newMutatingCall(
        channel.newCall(TestMethodDescriptors.voidMethod(), CallOptions.DEFAULT),
        reqMutations, respMutations);
    CapturingListener<Void> listener = new CapturingListener<>();
    call.start(listener, new Metadata());
    call.sendMessage(null);
    call.halfClose();
    call.request(1);
    return listener;
  }

  @Test
  public void start_appliesRequestMutationsSymmetrically() {
    CapturingClientCall<Void, Void> delegate = new CapturingClientCall<>();
    CapturingListener<Void> listener = new CapturingListener<>();
    MutatingClientCall<Void, Void> call =
        newMutatingCall(delegate, requestMutations, responseMutations);
    Metadata headers = new Metadata();

    call.start(listener, headers);

    assertThat(delegate.isStarted()).isTrue();
    assertThat(delegate.getHeaders()).isSameInstanceAs(headers);
    assertThat(delegate.getHeaders().get(REQ_KEY)).isEqualTo("req-value");
    assertThat(delegate.getHeaders().get(RESP_KEY)).isNull();
    assertThat(delegate.getListener()).isNotNull();
    assertThat(delegate.getListener()).isNotSameInstanceAs(listener);
  }

  @Test
  public void onHeaders_appliesResponseMutationsSymmetrically() {
    CapturingClientCall<Void, Void> delegate = new CapturingClientCall<>();
    CapturingListener<Void> listener = new CapturingListener<>();
    MutatingClientCall<Void, Void> call =
        newMutatingCall(delegate, requestMutations, responseMutations);
    call.start(listener, new Metadata());

    assertThat(delegate.getListener()).isNotNull();

    Metadata responseHeaders = new Metadata();
    delegate.getListener().onHeaders(responseHeaders);

    assertThat(listener.getHeaders()).isSameInstanceAs(responseHeaders);
    assertThat(listener.getHeaders().get(RESP_KEY)).isEqualTo("resp-value");
    assertThat(listener.getHeaders().get(REQ_KEY)).isNull();
  }

  @Test
  public void listenerCallbacks_areDelegatedCorrectly() {
    CapturingClientCall<Void, Void> delegate = new CapturingClientCall<>();
    CapturingListener<Void> listener = new CapturingListener<>();
    MutatingClientCall<Void, Void> call =
        newMutatingCall(delegate, requestMutations, responseMutations);
    call.start(listener, new Metadata());

    assertThat(delegate.getListener()).isNotNull();

    Metadata responseHeaders = new Metadata();
    delegate.getListener().onHeaders(responseHeaders);
    assertThat(listener.getHeaders()).isSameInstanceAs(responseHeaders);

    delegate.getListener().onMessage(null);
    assertThat(listener.getMessages()).containsExactly((Void) null);

    delegate.getListener().onReady();
    assertThat(listener.isOnReadyCalled()).isTrue();

    Status expectedStatus = Status.OK;
    Metadata expectedTrailers = new Metadata();
    delegate.getListener().onClose(expectedStatus, expectedTrailers);
    assertThat(listener.getCloseStatus()).isEqualTo(expectedStatus);
    assertThat(listener.getCloseTrailers()).isSameInstanceAs(expectedTrailers);
    assertThat(listener.getCloseTrailers().get(RESP_KEY)).isNull();
  }

  @Test
  public void emptyRequestMutations_nonEmptyResponseMutations_wrapsListener() {
    HeaderMutations emptyRequest = HeaderMutations.EMPTY_MUTATIONS;
    CapturingClientCall<Void, Void> delegate = new CapturingClientCall<>();
    MutatingClientCall<Void, Void> call =
        newMutatingCall(delegate, emptyRequest, responseMutations);

    Metadata.Key<String> existingKey =
        Metadata.Key.of("x-existing", Metadata.ASCII_STRING_MARSHALLER);
    Metadata headers = new Metadata();
    headers.put(existingKey, "keep");
    CapturingListener<Void> listener = new CapturingListener<>();
    call.start(listener, headers);

    assertThat(delegate.isStarted()).isTrue();
    assertThat(delegate.getHeaders()).isSameInstanceAs(headers);
    assertThat(delegate.getHeaders().get(existingKey)).isEqualTo("keep");
    assertThat(delegate.getHeaders().get(REQ_KEY)).isNull();
    assertThat(delegate.getListener()).isNotNull();
    assertThat(delegate.getListener()).isNotSameInstanceAs(listener);

    Metadata responseHeaders = new Metadata();
    delegate.getListener().onHeaders(responseHeaders);
    assertThat(listener.getHeaders()).isSameInstanceAs(responseHeaders);
    assertThat(listener.getHeaders().get(RESP_KEY)).isEqualTo("resp-value");
  }

  @Test
  public void start_emptyResponseMutations_headersPassThroughUnmodified() {
    HeaderMutations emptyResponseMutations = HeaderMutations.EMPTY_MUTATIONS;
    CapturingClientCall<Void, Void> delegate = new CapturingClientCall<>();
    MutatingClientCall<Void, Void> call =
        newMutatingCall(delegate, requestMutations, emptyResponseMutations);

    CapturingListener<Void> listener = new CapturingListener<>();
    Metadata headers = new Metadata();
    call.start(listener, headers);

    assertThat(delegate.getHeaders().get(REQ_KEY)).isEqualTo("req-value");
    assertThat(delegate.getListener()).isSameInstanceAs(listener);

    Metadata.Key<String> responseKey =
        Metadata.Key.of("x-response-header", Metadata.ASCII_STRING_MARSHALLER);
    Metadata responseHeaders = new Metadata();
    responseHeaders.put(responseKey, "original-value");
    delegate.getListener().onHeaders(responseHeaders);

    assertThat(listener.getHeaders().get(responseKey)).isEqualTo("original-value");
    assertThat(listener.getHeaders().get(RESP_KEY)).isNull();
    assertThat(listener.getHeaders().get(REQ_KEY)).isNull();
  }

  @Test
  public void onClose_trailersOnly_appliesResponseMutationsToTrailers() {
    CapturingClientCall<Void, Void> delegate = new CapturingClientCall<>();
    CapturingListener<Void> listener = new CapturingListener<>();
    MutatingClientCall<Void, Void> call =
        newMutatingCall(delegate, HeaderMutations.EMPTY_MUTATIONS, responseMutations);
    call.start(listener, new Metadata());

    Metadata trailers = new Metadata();
    delegate.getListener().onClose(Status.PERMISSION_DENIED, trailers);

    assertThat(listener.getHeaders()).isNull();
    assertThat(listener.getCloseStatus()).isEqualTo(Status.PERMISSION_DENIED);
    assertThat(listener.getCloseTrailers()).isSameInstanceAs(trailers);
    assertThat(listener.getCloseTrailers().get(RESP_KEY)).isEqualTo("resp-value");
  }

  @Test
  public void onClose_afterOnHeaders_doesNotReapplyResponseMutationsToTrailers() {
    CapturingClientCall<Void, Void> delegate = new CapturingClientCall<>();
    CapturingListener<Void> listener = new CapturingListener<>();
    MutatingClientCall<Void, Void> call =
        newMutatingCall(delegate, HeaderMutations.EMPTY_MUTATIONS, responseMutations);
    call.start(listener, new Metadata());

    Metadata responseHeaders = new Metadata();
    delegate.getListener().onHeaders(responseHeaders);
    Metadata trailers = new Metadata();
    delegate.getListener().onClose(Status.OK, trailers);

    assertThat(listener.getHeaders()).isSameInstanceAs(responseHeaders);
    assertThat(listener.getHeaders().get(RESP_KEY)).isEqualTo("resp-value");
    assertThat(listener.getCloseStatus()).isEqualTo(Status.OK);
    assertThat(listener.getCloseTrailers()).isSameInstanceAs(trailers);
    assertThat(listener.getCloseTrailers().get(RESP_KEY)).isNull();
  }

  @Test
  public void onClose_afterOnHeadersThrows_doesNotReapplyResponseMutations() {
    CapturingClientCall<Void, Void> delegate = new CapturingClientCall<>();
    CapturingListener<Void> capturing = new CapturingListener<>();
    ClientCall.Listener<Void> throwingListener =
        new SimpleForwardingClientCallListener<Void>(capturing) {
          @Override
          public void onHeaders(Metadata headers) {
            super.onHeaders(headers);
            throw new RuntimeException("listener failure");
          }
        };
    MutatingClientCall<Void, Void> call =
        newMutatingCall(delegate, HeaderMutations.EMPTY_MUTATIONS, responseMutations);
    call.start(throwingListener, new Metadata());

    Metadata responseHeaders = new Metadata();
    assertThrows(
        RuntimeException.class, () -> delegate.getListener().onHeaders(responseHeaders));

    Metadata trailers = new Metadata();
    delegate.getListener().onClose(Status.CANCELLED, trailers);

    assertThat(capturing.getHeaders().get(RESP_KEY)).isEqualTo("resp-value");
    assertThat(capturing.getCloseStatus()).isEqualTo(Status.CANCELLED);
    assertThat(capturing.getCloseTrailers()).isSameInstanceAs(trailers);
    assertThat(capturing.getCloseTrailers().get(RESP_KEY)).isNull();
  }

  @Test
  public void onHeaders_headersToRemoveOnly_wrapsListenerAndRemovesHeader() {
    Metadata.Key<String> removeKey =
        Metadata.Key.of("x-remove-me", Metadata.ASCII_STRING_MARSHALLER);
    HeaderMutations removeOnly =
        HeaderMutations.create(ImmutableList.of(), ImmutableList.of("x-remove-me"));
    CapturingClientCall<Void, Void> delegate = new CapturingClientCall<>();
    CapturingListener<Void> listener = new CapturingListener<>();
    MutatingClientCall<Void, Void> call =
        newMutatingCall(delegate, HeaderMutations.EMPTY_MUTATIONS, removeOnly);
    call.start(listener, new Metadata());

    assertThat(delegate.getListener()).isNotSameInstanceAs(listener);

    Metadata responseHeaders = new Metadata();
    responseHeaders.put(removeKey, "gone");
    delegate.getListener().onHeaders(responseHeaders);

    assertThat(listener.getHeaders().get(removeKey)).isNull();
  }

  @Test
  public void onClose_trailersOnly_headersToRemoveOnly_removesTrailer() {
    Metadata.Key<String> removeKey =
        Metadata.Key.of("x-remove-me", Metadata.ASCII_STRING_MARSHALLER);
    HeaderMutations removeOnly =
        HeaderMutations.create(ImmutableList.of(), ImmutableList.of("x-remove-me"));
    CapturingClientCall<Void, Void> delegate = new CapturingClientCall<>();
    CapturingListener<Void> listener = new CapturingListener<>();
    MutatingClientCall<Void, Void> call =
        newMutatingCall(delegate, HeaderMutations.EMPTY_MUTATIONS, removeOnly);
    call.start(listener, new Metadata());

    Metadata trailers = new Metadata();
    trailers.put(removeKey, "gone");
    delegate.getListener().onClose(Status.PERMISSION_DENIED, trailers);

    assertThat(listener.getHeaders()).isNull();
    assertThat(listener.getCloseTrailers().get(removeKey)).isNull();
  }

  @Test
  public void start_invalidRequestMutation_failsWithInternalAndSwapsToFailingCall()
      throws Exception {
    HeaderMutations invalidRequestMutations = HeaderMutations.create(
        ImmutableList.of(HeaderValueOption.create(
            HeaderValue.create("invalid key", "val"),
            HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD)),
        ImmutableList.of());
    AtomicBoolean serverCalled = new AtomicBoolean();
    ManagedChannel channel = newInProcessChannel((call, headers) -> {
      serverCalled.set(true);
      return new ServerCall.Listener<Void>() {};
    });
    MutatingClientCall<Void, Void> call = newMutatingCall(
        channel.newCall(TestMethodDescriptors.voidMethod(), CallOptions.DEFAULT),
        invalidRequestMutations,
        responseMutations);
    CapturingListener<Void> listener = new CapturingListener<>();

    call.start(listener, new Metadata());

    assertThat(serverCalled.get()).isFalse();
    assertThat(listener.getHeaders()).isNull();
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(listener.getCloseStatus().getDescription()).contains("request header mutations");
    assertThat(listener.getCloseStatus().getCause()).isInstanceOf(IllegalArgumentException.class);
    assertThat(listener.getCloseTrailers().keys()).isEmpty();
    assertThat(call.isReady()).isFalse();

    // Subsequent lifecycle calls must hit FailingClientCall cleanly (an unstarted ClientCallImpl
    // would throw IllegalStateException("Not started")).
    call.request(1);
    call.sendMessage(null);
    call.halfClose();
    call.cancel("cancelled", null);
    assertThat(serverCalled.get()).isFalse();
  }

  @Test
  public void start_delegateThrowsIllegalStateException_propagatesException() throws Exception {
    ManagedChannel channel = newInProcessChannel(
        (call, headers) -> new ServerCall.Listener<Void>() {});
    ClientCall<Void, Void> delegate =
        channel.newCall(TestMethodDescriptors.voidMethod(), CallOptions.DEFAULT);
    delegate.start(new CapturingListener<>(), new Metadata());
    MutatingClientCall<Void, Void> call = newMutatingCall(
        delegate, HeaderMutations.EMPTY_MUTATIONS, HeaderMutations.EMPTY_MUTATIONS);
    CapturingListener<Void> listener = new CapturingListener<>();

    assertThrows(IllegalStateException.class, () -> call.start(listener, new Metadata()));
    assertThat(listener.getCloseStatus()).isNull();
    delegate.cancel("cleanup", null);
  }

  @Test
  public void onClose_invalidResponseMutation_failsWithInternalAndCleanTrailers() {
    HeaderMutations invalidResponseMutations = HeaderMutations.create(
        ImmutableList.of(
            HeaderValueOption.create(
                HeaderValue.create("x-partial", "should-not-leak"),
                HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD),
            HeaderValueOption.create(
                HeaderValue.create("invalid key", "val"),
                HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD)),
        ImmutableList.of());
    CapturingClientCall<Void, Void> delegate = new CapturingClientCall<>();
    CapturingListener<Void> listener = new CapturingListener<>();
    MutatingClientCall<Void, Void> call =
        newMutatingCall(delegate, HeaderMutations.EMPTY_MUTATIONS, invalidResponseMutations);
    call.start(listener, new Metadata());

    Metadata.Key<String> serverKey =
        Metadata.Key.of("x-server-trailer", Metadata.ASCII_STRING_MARSHALLER);
    Metadata trailers = new Metadata();
    trailers.put(serverKey, "from-server");
    delegate.getListener().onClose(Status.OK, trailers);

    assertThat(listener.getHeaders()).isNull();
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(listener.getCloseStatus().getDescription()).contains("response header mutations");
    assertThat(listener.getCloseStatus().getCause()).isInstanceOf(IllegalArgumentException.class);
    assertThat(listener.getCloseTrailers()).isNotSameInstanceAs(trailers);
    assertThat(listener.getCloseTrailers().keys()).isEmpty();
  }

  @Test
  public void delayedClientCall_invalidRequestMutation_drainsCleanlyAndClosesWithInternal() {
    HeaderMutations invalidRequestMutations = HeaderMutations.create(
        ImmutableList.of(HeaderValueOption.create(
            HeaderValue.create("invalid key", "val"),
            HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD)),
        ImmutableList.of());
    FakeClock fakeClock = new FakeClock();
    DelayedClientCall<Void, Void> delayedCall = new DelayedClientCall<Void, Void>(
        "test", MoreExecutors.directExecutor(), fakeClock.getScheduledExecutorService(), null) {};
    CapturingListener<Void> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());
    delayedCall.sendMessage(null);
    delayedCall.halfClose();
    delayedCall.request(1);

    CapturingClientCall<Void, Void> underlyingDelegate = new CapturingClientCall<>();
    MutatingClientCall<Void, Void> mutating =
        newMutatingCall(underlyingDelegate, invalidRequestMutations, responseMutations);

    Runnable drain = delayedCall.setCall(mutating);
    assertThat(drain).isNotNull();
    drain.run();

    assertThat(underlyingDelegate.isStarted()).isFalse();
    assertThat(underlyingDelegate.getSentMessages()).isEmpty();
    assertThat(listener.getHeaders()).isNull();
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(listener.getCloseStatus().getDescription()).contains("request header mutations");
    assertThat(listener.getCloseStatus().getCause()).isInstanceOf(IllegalArgumentException.class);
    assertThat(listener.getCloseTrailers().keys()).isEmpty();
    assertThat(delayedCall.isReady()).isFalse();

    // Subsequent cancel after setCall() + drain must complete cleanly without hanging or throwing.
    delayedCall.cancel("after failure", null);
  }

  @Test
  public void inProcess_invalidResponseMutationOnHeaders_cancelsCallCleanly() throws Exception {
    HeaderMutations invalidResponseMutations = HeaderMutations.create(
        ImmutableList.of(
            HeaderValueOption.create(
                HeaderValue.create("x-partial", "should-not-leak"),
                HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD),
            HeaderValueOption.create(
                HeaderValue.create("invalid key", "val"),
                HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD)),
        ImmutableList.of());

    CapturingListener<Void> listener = executeInProcessCall(
        (call, headers) -> {
          call.request(1);
          return new ServerCall.Listener<Void>() {
            @Override
            public void onHalfClose() {
              call.sendHeaders(new Metadata());
              call.sendMessage(null);
              call.close(Status.OK, new Metadata());
            }
          };
        },
        HeaderMutations.EMPTY_MUTATIONS,
        invalidResponseMutations);

    assertThat(listener.getHeaders()).isNull();
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.CANCELLED);
    assertThat(listener.getCloseStatus().getCause()).isInstanceOf(IllegalArgumentException.class);
    assertThat(listener.getCloseTrailers().keys()).isEmpty();
  }

  @Test
  public void inProcess_trailersOnlyError_mutatesRequestAndAppliesResponseHeadersToTrailers()
      throws Exception {
    Metadata.Key<String> reqKey =
        Metadata.Key.of("x-authz-req", Metadata.ASCII_STRING_MARSHALLER);
    Metadata.Key<String> serverTrailerKey =
        Metadata.Key.of("x-server-trailer", Metadata.ASCII_STRING_MARSHALLER);
    Metadata.Key<String> addedKey =
        Metadata.Key.of("x-authz-added", Metadata.ASCII_STRING_MARSHALLER);
    Metadata.Key<byte[]> binKey =
        Metadata.Key.of("x-authz-bin", Metadata.BINARY_BYTE_MARSHALLER);

    AtomicReference<Metadata> serverReceivedHeaders = new AtomicReference<>();
    byte[] binPayload = new byte[] {1, 2, 3, 4};

    HeaderMutations reqMutations = HeaderMutations.create(
        ImmutableList.of(HeaderValueOption.create(
            HeaderValue.create("x-authz-req", "from-authz"),
            HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD)),
        ImmutableList.of());
    HeaderMutations realResponseMutations = HeaderMutations.create(
        ImmutableList.of(
            HeaderValueOption.create(
                HeaderValue.create("x-authz-added", "added-val"),
                HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD),
            HeaderValueOption.create(
                HeaderValue.create("x-authz-bin", ByteString.copyFrom(binPayload)),
                HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD)),
        ImmutableList.of());

    CapturingListener<Void> listener = executeInProcessCall(
        (call, headers) -> {
          serverReceivedHeaders.set(headers);
          Metadata serverTrailers = new Metadata();
          serverTrailers.put(serverTrailerKey, "from-server");
          call.close(Status.PERMISSION_DENIED.withDescription("backend denied"), serverTrailers);
          return new ServerCall.Listener<Void>() {};
        },
        reqMutations,
        realResponseMutations);

    assertThat(serverReceivedHeaders.get().get(reqKey)).isEqualTo("from-authz");
    assertThat(listener.getHeaders()).isNull();
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(listener.getCloseStatus().getDescription()).isEqualTo("backend denied");
    assertThat(listener.getCloseTrailers().get(serverTrailerKey)).isEqualTo("from-server");
    assertThat(listener.getCloseTrailers().get(addedKey)).isEqualTo("added-val");
    assertThat(listener.getCloseTrailers().get(binKey)).isEqualTo(binPayload);
  }
}
