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
import static io.grpc.xds.internal.extauthz.ExtAuthzMetrics.CLIENT_ALLOWED;
import static io.grpc.xds.internal.extauthz.ExtAuthzMetrics.CLIENT_DENIED;
import static io.grpc.xds.internal.extauthz.ExtAuthzMetrics.CLIENT_FAILED;
import static io.grpc.xds.internal.extauthz.ExtAuthzTestHelper.countingChannel;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.MoreExecutors;
import io.envoyproxy.envoy.service.auth.v3.AuthorizationGrpc;
import io.envoyproxy.envoy.service.auth.v3.CheckRequest;
import io.envoyproxy.envoy.service.auth.v3.CheckResponse;
import io.envoyproxy.envoy.service.auth.v3.DeniedHttpResponse;
import io.envoyproxy.envoy.service.auth.v3.OkHttpResponse;
import io.envoyproxy.envoy.type.v3.HttpStatus;
import io.envoyproxy.envoy.type.v3.StatusCode;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ChannelCredentials;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientInterceptors;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.LongCounterMetricInstrument;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.MetricRecorder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.internal.FakeClock;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import io.grpc.testing.GrpcCleanupRule;
import io.grpc.testing.protobuf.SimpleRequest;
import io.grpc.testing.protobuf.SimpleResponse;
import io.grpc.testing.protobuf.SimpleServiceGrpc;
import io.grpc.xds.client.ConfiguredChannelCredentials;
import io.grpc.xds.internal.Matchers;
import io.grpc.xds.internal.extauthz.ExtAuthzTestHelper.CapturingListener;
import io.grpc.xds.internal.grpcservice.GrpcServiceConfig;
import io.grpc.xds.internal.grpcservice.HeaderValue;
import io.grpc.xds.internal.headermutations.HeaderMutationFilter;
import io.grpc.xds.internal.headermutations.HeaderMutations;
import io.grpc.xds.internal.headermutations.HeaderValueOption;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

/** Unit tests for {@link ExtAuthzClientCall}. */
@RunWith(JUnit4.class)
public class ExtAuthzClientCallTest {

  private static final Metadata.Key<String> X_ENVOY_AUTH_FAILURE_MODE_ALLOWED =
      Metadata.Key.of("x-envoy-auth-failure-mode-allowed", Metadata.ASCII_STRING_MARSHALLER);

  @Rule
  public final MockitoRule mocks = MockitoJUnit.rule();
  @Rule
  public final GrpcCleanupRule grpcCleanup = new GrpcCleanupRule();

  @Mock
  private CheckRequestBuilder mockCheckRequestBuilder;
  @Mock
  private CheckResponseHandler mockResponseHandler;
  @Mock
  private AuthorizationGrpc.AuthorizationImplBase authzService;
  @Mock
  private MetricRecorder metricRecorder;

  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor();
  private ManagedChannel channel;
  private volatile Metadata lastBackendHeaders;
  private ExtAuthzConfig config;
  private CallOptions callOptions;

  @Before
  public void setUp() throws Exception {
    // Single in-process server hosting both authz and backend services
    String serverName =
        InProcessServerBuilder.generateName();
    grpcCleanup.register(InProcessServerBuilder
        .forName(serverName)
        .directExecutor()
        .intercept(new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers,
              ServerCallHandler<ReqT, RespT> next) {
            if (SimpleServiceGrpc.getUnaryRpcMethod().getServiceName()
                .equals(call.getMethodDescriptor().getServiceName())) {
              lastBackendHeaders = headers;
            }
            return next.startCall(call, headers);
          }
        })
        .addService(authzService)
        .addService(ServerServiceDefinition.builder(
            SimpleServiceGrpc.getUnaryRpcMethod().getServiceName())
            .addMethod(SimpleServiceGrpc.getUnaryRpcMethod(),
                (ServerCallHandler<SimpleRequest, SimpleResponse>) (call, headers) -> {
                  call.sendHeaders(new Metadata());
                  call.sendMessage(SimpleResponse.getDefaultInstance());
                  call.close(Status.OK, new Metadata());
                  return new ServerCall.Listener<SimpleRequest>() {};
                })
            .build())
        .build()
        .start());
    channel = grpcCleanup.register(InProcessChannelBuilder
        .forName(serverName)
        .directExecutor()
        .build());

    config = buildConfig();
    callOptions = CallOptions.DEFAULT.withExecutor(scheduler);
    when(mockCheckRequestBuilder.buildRequest(
        any(MethodDescriptor.class), any(Metadata.class),
        any(com.google.protobuf.Timestamp.class)))
        .thenReturn(CheckRequest.getDefaultInstance());
  }

  @After
  public void tearDown() {
    scheduler.shutdownNow();
  }

  @Test
  public void cancel_cancelsAuthzContext() {
    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call =
        createCall();

    Context.CancellableContext authzContext =
        call.getAuthzContextForTest();
    assertThat(authzContext.isCancelled()).isFalse();

    call.cancel("user cancelled", null);

    assertThat(authzContext.isCancelled()).isTrue();
  }

  @Test
  public void cancel_whileCheckInFlight_cancelsContext() {
    CountDownLatch checkCalled = new CountDownLatch(1);
    doAnswer(invocation -> {
      checkCalled.countDown();
      // Don't respond to simulate in-flight check
      return null;
    }).when(authzService)
        .check(any(CheckRequest.class),
            ArgumentMatchers.any());

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call =
        createCall();

    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    call.start(listener, new Metadata());

    try {
      assertThat(
          checkCalled.await(5, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      throw new RuntimeException(e);
    }

    Context.CancellableContext authzContext =
        call.getAuthzContextForTest();
    assertThat(authzContext.isCancelled()).isFalse();

    call.cancel("client cancelled", null);

    assertThat(authzContext.isCancelled()).isTrue();
  }

  @Test
  public void cancel_whileCheckInFlight_responseAfterCancelDoesNotForwardToBackend()
      throws Exception {
    AtomicReference<StreamObserver<CheckResponse>> capturedObserver = new AtomicReference<>();
    CountDownLatch checkCalled = new CountDownLatch(1);
    doAnswer(invocation -> {
      capturedObserver.set(invocation.getArgument(1));
      checkCalled.countDown();
      return null;
    }).when(authzService).check(any(CheckRequest.class), any());

    HeaderMutations emptyMutations = HeaderMutations.EMPTY_MUTATIONS;
    AuthzResponse authzResponse =
        AuthzResponse.allow(emptyMutations)
            .setResponseHeaderMutations(emptyMutations)
            .build();
    when(mockResponseHandler.handleResponse(
        any(CheckResponse.class))).thenReturn(authzResponse);

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = createCall(
        MoreExecutors.directExecutor(), channel, config);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    call.start(listener, new Metadata());

    assertThat(checkCalled.await(5, TimeUnit.SECONDS)).isTrue();

    // Cancel while check is pending
    call.cancel("client cancelled", null);
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.CANCELLED);

    lastBackendHeaders = null;

    // Authz responds after cancellation
    capturedObserver.get().onNext(CheckResponse.getDefaultInstance());
    capturedObserver.get().onCompleted();

    // Verify backend received nothing
    assertThat(lastBackendHeaders).isNull();
  }

  @Test
  public void start_dispatchesAuthzCheckUnderChildContext() throws Exception {
    Context.Key<String> testKey = Context.key("test-key");
    Context dataPlaneContext = Context.current().withValue(testKey, "data-plane-val");

    AtomicReference<Context> clientContext = new AtomicReference<>();
    ClientInterceptor interceptor = new ClientInterceptor() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
          MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
        clientContext.set(Context.current());
        return next.newCall(method, callOptions);
      }
    };

    Channel interceptedChannel = ClientInterceptors.intercept(channel, interceptor);
    AuthorizationGrpc.AuthorizationStub interceptedStub =
        AuthorizationGrpc.newStub(interceptedChannel);

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = dataPlaneContext.call(() ->
        new ExtAuthzClientCall<>(
            callOptions.getExecutor(), scheduler, callOptions, channel,
            SimpleServiceGrpc.getUnaryRpcMethod(), interceptedStub,
            mockCheckRequestBuilder, mockResponseHandler, config, metricRecorder, "test-target"));

    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    call.start(listener, new Metadata());

    assertThat(testKey.get(call.getAuthzContextForTest())).isEqualTo("data-plane-val");
    assertThat(testKey.get(clientContext.get())).isEqualTo("data-plane-val");

    assertThat(clientContext.get().isCancelled()).isFalse();
    Throwable cause = new RuntimeException("test cancel");
    call.cancel("client cancelled", cause);
    assertThat(clientContext.get().isCancelled()).isTrue();
    assertThat(clientContext.get().cancellationCause()).isSameInstanceAs(cause);
  }

  @Test
  public void start_triggersCheckRequest() {
    doAnswer(invocation -> {
      return null;
    }).when(authzService)
        .check(any(CheckRequest.class),
            ArgumentMatchers.any());

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call =
        createCall();

    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    call.start(listener, new Metadata());

    verify(authzService)
        .check(any(CheckRequest.class),
            ArgumentMatchers.any());
    call.cancel("cleanup", null);
  }

  @Test
  public void authzCheckCompletes_contextIsCancelled()
      throws InterruptedException {
    CountDownLatch checkDone = new CountDownLatch(1);
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> observer =
          invocation.getArgument(1);
      observer.onNext(CheckResponse.getDefaultInstance());
      observer.onCompleted();
      checkDone.countDown();
      return null;
    }).when(authzService)
        .check(any(CheckRequest.class),
            ArgumentMatchers.any());

    HeaderMutations emptyMutations = HeaderMutations.EMPTY_MUTATIONS;
    AuthzResponse authzResponse =
        AuthzResponse.allow(emptyMutations)
            .setResponseHeaderMutations(emptyMutations)
            .build();
    when(mockResponseHandler.handleResponse(
        any(CheckResponse.class))).thenReturn(authzResponse);

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call =
        createCall();

    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    call.start(listener, new Metadata());

    assertThat(checkDone.await(5, TimeUnit.SECONDS)).isTrue();

    // After observer.onCompleted the context should be cancelled
    Context.CancellableContext authzContext =
        call.getAuthzContextForTest();
    assertThat(authzContext.isCancelled()).isTrue();
  }

  @Test
  public void authzCheckError_contextIsCancelled()
      throws InterruptedException {
    CountDownLatch checkDone = new CountDownLatch(1);
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> observer =
          invocation.getArgument(1);
      observer.onError(
          Status.UNAVAILABLE.asRuntimeException());
      checkDone.countDown();
      return null;
    }).when(authzService)
        .check(any(CheckRequest.class),
            ArgumentMatchers.any());

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call =
        createCall();

    CapturingListener<SimpleResponse> listener =
        new CapturingListener<>();
    call.start(listener, new Metadata());

    assertThat(checkDone.await(5, TimeUnit.SECONDS)).isTrue();

    // After observer.onError the context should be cancelled
    Context.CancellableContext authzContext =
        call.getAuthzContextForTest();
    assertThat(authzContext.isCancelled()).isTrue();
  }

  @Test
  public void authzCheckCompletes_allow_forwardsCall() throws Exception {
    lastBackendHeaders = null;

    CountDownLatch checkDone = new CountDownLatch(1);
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> observer = invocation.getArgument(1);
      observer.onNext(CheckResponse.getDefaultInstance());
      observer.onCompleted();
      checkDone.countDown();
      return null;
    }).when(authzService).check(any(CheckRequest.class), ArgumentMatchers.any());

    HeaderMutations emptyMutations = HeaderMutations.EMPTY_MUTATIONS;
    AuthzResponse authzResponse = AuthzResponse.allow(emptyMutations)
        .setResponseHeaderMutations(emptyMutations)
        .build();
    when(mockResponseHandler.handleResponse(any(CheckResponse.class))).thenReturn(authzResponse);

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = createCall(
        MoreExecutors.directExecutor(),
        channel, config);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    Metadata headers = new Metadata();
    call.start(listener, headers);

    assertThat(checkDone.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(lastBackendHeaders).isNotNull();
  }

  @Test
  public void authzCheckCompletes_allowWithMutations_wrapsCall() throws Exception {
    lastBackendHeaders = null;

    CountDownLatch checkDone = new CountDownLatch(1);
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> observer = invocation.getArgument(1);
      observer.onNext(CheckResponse.getDefaultInstance());
      observer.onCompleted();
      checkDone.countDown();
      return null;
    }).when(authzService).check(any(CheckRequest.class), ArgumentMatchers.any());

    HeaderMutations requestMutations = HeaderMutations.create(
        ImmutableList.of(HeaderValueOption.create(
            HeaderValue.create("foo", "bar"),
            HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD)),
        ImmutableList.of());
    HeaderMutations responseMutations = HeaderMutations.EMPTY_MUTATIONS;
    AuthzResponse authzResponse = AuthzResponse.allow(requestMutations)
        .setResponseHeaderMutations(responseMutations)
        .build();
    when(mockResponseHandler.handleResponse(any(CheckResponse.class))).thenReturn(authzResponse);

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = createCall(
        MoreExecutors.directExecutor(),
        channel, config);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    Metadata headers = new Metadata();
    call.start(listener, headers);

    assertThat(checkDone.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(lastBackendHeaders).isNotNull();
    Metadata.Key<String> fooKey =
        Metadata.Key.of("foo", Metadata.ASCII_STRING_MARSHALLER);
    assertThat(lastBackendHeaders.get(fooKey)).isEqualTo("bar");
  }

  @Test
  public void authzCheckCompletes_deny_failsCall() throws Exception {
    CountDownLatch checkDone = new CountDownLatch(1);
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> observer = invocation.getArgument(1);
      observer.onNext(CheckResponse.getDefaultInstance());
      observer.onCompleted();
      checkDone.countDown();
      return null;
    }).when(authzService).check(any(CheckRequest.class), ArgumentMatchers.any());

    HeaderMutations emptyMutations = HeaderMutations.EMPTY_MUTATIONS;
    AuthzResponse authzResponse = AuthzResponse.deny(Status.PERMISSION_DENIED)
        .setResponseHeaderMutations(emptyMutations)
        .build();
    when(mockResponseHandler.handleResponse(any(CheckResponse.class))).thenReturn(authzResponse);

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = createCall(
        MoreExecutors.directExecutor(), channel, config);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    call.start(listener, new Metadata());

    assertThat(checkDone.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(listener.getCloseStatus()).isEqualTo(Status.PERMISSION_DENIED);
  }

  @Test
  public void authzCheckCompletes_denyWithMutations_failsCallWithTrailers() throws Exception {
    CountDownLatch checkDone = new CountDownLatch(1);
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> observer = invocation.getArgument(1);
      observer.onNext(CheckResponse.getDefaultInstance());
      observer.onCompleted();
      checkDone.countDown();
      return null;
    }).when(authzService).check(any(CheckRequest.class), ArgumentMatchers.any());

    HeaderMutations responseMutations = HeaderMutations.create(
        ImmutableList.of(HeaderValueOption.create(
            HeaderValue.create("foo", "bar"),
            HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD)),
        ImmutableList.of());
    AuthzResponse authzResponse = AuthzResponse.deny(Status.PERMISSION_DENIED)
        .setResponseHeaderMutations(responseMutations)
        .build();
    when(mockResponseHandler.handleResponse(any(CheckResponse.class))).thenReturn(authzResponse);

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = createCall(
        MoreExecutors.directExecutor(), channel, config);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    call.start(listener, new Metadata());

    assertThat(checkDone.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(listener.getCloseStatus()).isEqualTo(Status.PERMISSION_DENIED);
    Metadata.Key<String> fooKey =
        Metadata.Key.of("foo", Metadata.ASCII_STRING_MARSHALLER);
    assertThat(listener.getCloseTrailers().get(fooKey)).isEqualTo("bar");
  }

  @Test
  public void authzCheckError_failClosed_failsCall() throws Exception {
    ExtAuthzConfig failClosedConfig =
        buildConfig(/* failureModeAllow= */ false, /* failureModeAllowHeaderAdd= */ false);

    CountDownLatch checkDone = new CountDownLatch(1);
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> observer = invocation.getArgument(1);
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
      checkDone.countDown();
      return null;
    }).when(authzService).check(any(CheckRequest.class), ArgumentMatchers.any());

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = createCall(
        MoreExecutors.directExecutor(), channel,
        failClosedConfig);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    call.start(listener, new Metadata());

    assertThat(checkDone.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(listener.getCloseStatus().getCause()).isInstanceOf(StatusRuntimeException.class);
    assertThat(
        ((StatusRuntimeException) listener.getCloseStatus().getCause())
            .getStatus().getCode())
        .isEqualTo(Status.Code.UNAVAILABLE);
  }

  @Test
  public void authzCheckError_failOpen_forwardsCall() throws Exception {
    ExtAuthzConfig failOpenConfig =
        buildConfig(/* failureModeAllow= */ true, /* failureModeAllowHeaderAdd= */ false);

    lastBackendHeaders = null;

    CountDownLatch checkDone = new CountDownLatch(1);
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> observer = invocation.getArgument(1);
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
      checkDone.countDown();
      return null;
    }).when(authzService).check(any(CheckRequest.class), ArgumentMatchers.any());

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = createCall(
        MoreExecutors.directExecutor(),
        channel, failOpenConfig);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    Metadata headers = new Metadata();
    call.start(listener, headers);

    assertThat(checkDone.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(lastBackendHeaders).isNotNull();
  }

  @Test
  public void authzCheckError_failOpenWithHeaderAdd_wrapsCall() throws Exception {
    ExtAuthzConfig failOpenWithHeaderConfig =
        buildConfig(/* failureModeAllow= */ true, /* failureModeAllowHeaderAdd= */ true);

    lastBackendHeaders = null;

    CountDownLatch checkDone = new CountDownLatch(1);
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> observer = invocation.getArgument(1);
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
      checkDone.countDown();
      return null;
    }).when(authzService).check(any(CheckRequest.class), ArgumentMatchers.any());

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = createCall(
        MoreExecutors.directExecutor(),
        channel, failOpenWithHeaderConfig);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    Metadata headers = new Metadata();
    call.start(listener, headers);

    assertThat(checkDone.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(lastBackendHeaders).isNotNull();
    assertThat(lastBackendHeaders.get(X_ENVOY_AUTH_FAILURE_MODE_ALLOWED)).isEqualTo("true");
  }

  @Test
  public void drain_executesOnCallExecutor() throws Exception {
    Executor mockExecutor = mock(Executor.class);
    doAnswer(invocation -> {
      Runnable r = invocation.getArgument(0);
      r.run();
      return null;
    }).when(mockExecutor).execute(any(Runnable.class));

    lastBackendHeaders = null;

    CountDownLatch checkDone = new CountDownLatch(1);
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> observer = invocation.getArgument(1);
      observer.onNext(CheckResponse.getDefaultInstance());
      observer.onCompleted();
      checkDone.countDown();
      return null;
    }).when(authzService).check(any(CheckRequest.class), ArgumentMatchers.any());

    when(mockResponseHandler.handleResponse(any(CheckResponse.class))).thenReturn(allowResponse());

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call =
        createCall(mockExecutor, channel, config);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    call.start(listener, new Metadata());

    assertThat(checkDone.await(5, TimeUnit.SECONDS)).isTrue();
    verify(mockExecutor, atLeastOnce()).execute(any(Runnable.class));
  }

  @Test
  public void start_withTimeout_appliesDeadlineToCheckRpc() throws Exception {
    ExtAuthzConfig configWithTimeout = buildConfigWithTimeout(Duration.ofSeconds(10));
    AtomicReference<Deadline> observedDeadline = new AtomicReference<>();
    CountDownLatch checkReceived = new CountDownLatch(1);
    doAnswer(invocation -> {
      observedDeadline.set(Context.current().getDeadline());
      checkReceived.countDown();
      return null;
    }).when(authzService).check(any(CheckRequest.class), ArgumentMatchers.any());

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = createCall(
        MoreExecutors.directExecutor(), channel, configWithTimeout);
    call.start(new CapturingListener<>(), new Metadata());

    assertThat(checkReceived.await(5, TimeUnit.SECONDS)).isTrue();
    Deadline deadline = observedDeadline.get();
    // ExtAuthzFilterTest asserts the shared stub carries no deadline, so one observed here can
    // only have been derived for this individual call.
    assertThat(deadline).isNotNull();
    assertThat(deadline.timeRemaining(TimeUnit.MILLISECONDS)).isAtMost(10_000L);
    call.cancel("cleanup", null);
  }

  @Test
  public void start_withCallOptionsDeadline_propagatesTighterDeadlineToCheckRpc() throws Exception {
    ExtAuthzConfig configWithLongTimeout = buildConfigWithTimeout(Duration.ofSeconds(60));
    AtomicReference<Deadline> observedDeadline = new AtomicReference<>();
    CountDownLatch checkReceived = new CountDownLatch(1);
    doAnswer(invocation -> {
      observedDeadline.set(Context.current().getDeadline());
      checkReceived.countDown();
      return null;
    }).when(authzService).check(any(CheckRequest.class), any());

    CallOptions tighterDeadlineOptions =
        CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS);
    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = createCall(
        MoreExecutors.directExecutor(), scheduler, tighterDeadlineOptions, channel,
        configWithLongTimeout);
    call.start(new CapturingListener<>(), new Metadata());
    try {
      assertThat(checkReceived.await(5, TimeUnit.SECONDS)).isTrue();
      Deadline deadline = observedDeadline.get();
      assertThat(deadline).isNotNull();
      assertThat(deadline.isExpired()).isFalse();
      assertThat(deadline.timeRemaining(TimeUnit.MILLISECONDS)).isAtMost(10_000L);
    } finally {
      call.cancel("cleanup", null);
    }
  }

  @Test
  public void allow_asyncBackendSurvivesAuthzContextClose_andPropagatesDataPlaneContext()
      throws Exception {
    Context.Key<String> testKey = Context.key("backend-key");
    AtomicReference<String> downstreamObservedKey = new AtomicReference<>();
    AtomicReference<ServerCall<SimpleRequest, SimpleResponse>> backendServerCall =
        new AtomicReference<>();
    CountDownLatch backendHalfClosed = new CountDownLatch(1);
    CountDownLatch backendCancelled = new CountDownLatch(1);

    Channel asyncBackendChannel =
        createAsyncBackendChannel(backendServerCall, backendHalfClosed, backendCancelled);
    Channel interceptedBackend = ClientInterceptors.intercept(asyncBackendChannel,
        new ClientInterceptor() {
          @Override
          public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
              MethodDescriptor<ReqT, RespT> method, CallOptions opts, Channel next) {
            downstreamObservedKey.set(testKey.get());
            return next.newCall(method, opts);
          }
        });

    doAnswer(invocation -> {
      StreamObserver<CheckResponse> observer = invocation.getArgument(1);
      observer.onNext(CheckResponse.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(authzService).check(any(CheckRequest.class), ArgumentMatchers.any());
    when(mockResponseHandler.handleResponse(any(CheckResponse.class))).thenReturn(allowResponse());

    Context.CancellableContext dataPlaneCtx =
        Context.ROOT.withValue(testKey, "data-plane-val").withCancellation();
    try {
      ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = dataPlaneCtx.call(() ->
          createCall(scheduler, interceptedBackend, config));

      CapturingListener<SimpleResponse> listener = new CapturingListener<>();
      call.start(listener, new Metadata());
      call.sendMessage(SimpleRequest.newBuilder().setRequestMessage("hello").build());
      call.halfClose();
      call.request(1);

      assertThat(backendHalfClosed.await(5, TimeUnit.SECONDS)).isTrue();
      // authzContext is closed when the Check RPC finishes, yet the live backend RPC survives.
      assertThat(call.getAuthzContextForTest().isCancelled()).isTrue();
      assertThat(downstreamObservedKey.get()).isEqualTo("data-plane-val");
      assertThat(backendCancelled.getCount()).isEqualTo(1);

      SimpleResponse expectedResponse =
          SimpleResponse.newBuilder().setResponseMessage("async-ok").build();
      ServerCall<SimpleRequest, SimpleResponse> serverCall = backendServerCall.get();
      serverCall.sendHeaders(new Metadata());
      serverCall.sendMessage(expectedResponse);
      serverCall.close(Status.OK, new Metadata());

      assertThat(listener.awaitClose(5, TimeUnit.SECONDS)).isTrue();
      assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.OK);
      assertThat(listener.getMessages()).containsExactly(expectedResponse);
      verifyMetric(CLIENT_ALLOWED);
      verifyNoMoreInteractions(metricRecorder);
    } finally {
      dataPlaneCtx.cancel(null);
    }
  }

  @Test
  public void allow_dataPlaneContextCancelAfterAuthzClose_cancelsLiveAsyncBackend()
      throws Exception {
    AtomicReference<ServerCall<SimpleRequest, SimpleResponse>> backendServerCall =
        new AtomicReference<>();
    CountDownLatch backendHalfClosed = new CountDownLatch(1);
    CountDownLatch backendCancelled = new CountDownLatch(1);
    Channel asyncBackendChannel =
        createAsyncBackendChannel(backendServerCall, backendHalfClosed, backendCancelled);

    doAnswer(invocation -> {
      StreamObserver<CheckResponse> observer = invocation.getArgument(1);
      observer.onNext(CheckResponse.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(authzService).check(any(CheckRequest.class), ArgumentMatchers.any());
    when(mockResponseHandler.handleResponse(any(CheckResponse.class))).thenReturn(allowResponse());

    Context.CancellableContext dataPlaneCtx = Context.ROOT.withCancellation();
    try {
      ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = dataPlaneCtx.call(() ->
          createCall(scheduler, asyncBackendChannel, config));

      CapturingListener<SimpleResponse> listener = new CapturingListener<>();
      call.start(listener, new Metadata());
      call.sendMessage(SimpleRequest.getDefaultInstance());
      call.halfClose();
      call.request(1);

      assertThat(backendHalfClosed.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(call.getAuthzContextForTest().isCancelled()).isTrue();
      assertThat(backendCancelled.getCount()).isEqualTo(1);

      // Cancelling dataPlaneContext cancels the live backend RPC (proving dataPlaneContext, not
      // Context.ROOT or fork(), was attached around next.newCall()).
      dataPlaneCtx.cancel(null);

      assertThat(backendCancelled.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(listener.awaitClose(5, TimeUnit.SECONDS)).isTrue();
      assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.CANCELLED);
    } finally {
      dataPlaneCtx.cancel(null);
    }
  }

  @Test
  public void unaryCommit_onNextAllowThenOnError_failClosed_failsWithoutCallingBackend()
      throws Exception {
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> observer = invocation.getArgument(1);
      observer.onNext(allowCheckResponseProto());
      observer.onError(Status.INTERNAL.asRuntimeException());
      return null;
    }).when(authzService).check(any(CheckRequest.class), ArgumentMatchers.any());

    AtomicInteger newCallCount = new AtomicInteger();
    Channel nextChannel = countingChannel(channel, newCallCount);
    ExtAuthzConfig failClosedConfig =
        buildConfig(/* failureModeAllow= */ false, /* failureModeAllowHeaderAdd= */ false);
    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call =
        createCallWithRealResponseHandler(nextChannel, failClosedConfig);

    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    call.start(listener, new Metadata());

    assertThat(listener.awaitClose(5, TimeUnit.SECONDS)).isTrue();
    Status closeStatus = listener.getCloseStatus();
    assertThat(closeStatus.getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(closeStatus.getCause()).isInstanceOf(StatusRuntimeException.class);
    assertThat(((StatusRuntimeException) closeStatus.getCause()).getStatus().getCode())
        .isEqualTo(Status.Code.INTERNAL);
    assertThat(call.getAuthzContextForTest().isCancelled()).isTrue();
    assertThat(newCallCount.get()).isEqualTo(0);
    verifyMetric(CLIENT_FAILED);
    verifyMetric(CLIENT_DENIED);
    verifyNoMoreInteractions(metricRecorder);
  }

  @Test
  public void unaryCommit_onNextDenyThenOnError_failOpenWithHeaderAdd_callsBackendOnce()
      throws Exception {
    CheckResponse denyResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder()
            .setCode(com.google.rpc.Code.UNAUTHENTICATED_VALUE))
        .setDeniedResponse(DeniedHttpResponse.newBuilder()
            .setStatus(HttpStatus.newBuilder().setCode(StatusCode.Unauthorized)))
        .build();
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> observer = invocation.getArgument(1);
      observer.onNext(denyResponse);
      observer.onError(Status.INTERNAL.asRuntimeException());
      return null;
    }).when(authzService).check(any(CheckRequest.class), ArgumentMatchers.any());

    AtomicInteger newCallCount = new AtomicInteger();
    Channel nextChannel = countingChannel(channel, newCallCount);
    ExtAuthzConfig failOpenConfig =
        buildConfig(/* failureModeAllow= */ true, /* failureModeAllowHeaderAdd= */ true);
    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call =
        createCallWithRealResponseHandler(nextChannel, failOpenConfig);

    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    call.start(listener, new Metadata());
    call.request(1);

    assertThat(listener.awaitClose(5, TimeUnit.SECONDS)).isTrue();
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.OK);
    assertThat(newCallCount.get()).isEqualTo(1);
    assertThat(lastBackendHeaders.get(X_ENVOY_AUTH_FAILURE_MODE_ALLOWED)).isEqualTo("true");
    assertThat(call.getAuthzContextForTest().isCancelled()).isTrue();
    verifyMetric(CLIENT_FAILED);
    verifyMetric(CLIENT_ALLOWED);
    verifyNoMoreInteractions(metricRecorder);
  }

  @Test
  public void parentContextCancelledDuringBuildRequest_doesNotHangAndAbortsCleanly()
      throws Exception {
    Context.CancellableContext dataPlaneCtx = Context.ROOT.withCancellation();
    when(mockCheckRequestBuilder.buildRequest(
        any(MethodDescriptor.class), any(Metadata.class),
        any(com.google.protobuf.Timestamp.class)))
        .thenAnswer(invocation -> {
          dataPlaneCtx.cancel(null);
          return CheckRequest.getDefaultInstance();
        });

    AtomicInteger newCallCount = new AtomicInteger();
    Channel nextChannel = countingChannel(channel, newCallCount);
    ExtAuthzConfig failOpenConfig =
        buildConfig(/* failureModeAllow= */ true, /* failureModeAllowHeaderAdd= */ true);
    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = dataPlaneCtx.call(() ->
        createCall(MoreExecutors.directExecutor(), nextChannel, failOpenConfig));

    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    call.start(listener, new Metadata());

    assertThat(listener.awaitClose(5, TimeUnit.SECONDS)).isTrue();
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.CANCELLED);
    assertThat(call.getAuthzContextForTest().isCancelled()).isTrue();
    verifyNoInteractions(authzService);
    assertThat(newCallCount.get()).isEqualTo(0);
    verifyNoInteractions(metricRecorder);
  }

  @Test
  public void constructor_alreadyExpiredCallOptionsDeadline_cancelsAuthzContextSynchronously()
      throws Exception {
    FakeClock fakeClock = new FakeClock();
    AtomicInteger newCallCount = new AtomicInteger();
    Channel nextChannel = countingChannel(channel, newCallCount);
    ExtAuthzConfig failOpenConfig =
        buildConfig(/* failureModeAllow= */ true, /* failureModeAllowHeaderAdd= */ true);
    CallOptions deadlineOptions = CallOptions.DEFAULT.withDeadline(
        Deadline.after(-1, TimeUnit.SECONDS, fakeClock.getDeadlineTicker()));

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = createCall(
        MoreExecutors.directExecutor(), fakeClock.getScheduledExecutorService(),
        deadlineOptions, nextChannel, failOpenConfig);

    // Context.withDeadline cancels authzContext synchronously before fakeClock runs any timer.
    assertThat(call.getAuthzContextForTest().isCancelled()).isTrue();
    assertThat(call.getAuthzContextForTest().cancellationCause())
        .isInstanceOf(TimeoutException.class);

    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    call.start(listener, new Metadata());

    assertThat(listener.awaitClose(5, TimeUnit.SECONDS)).isTrue();
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
    assertThat(listener.getCloseStatus().getDescription())
        .isEqualTo("Deadline exceeded waiting for ExtAuthzClientCall");
    verifyNoInteractions(authzService);
    assertThat(newCallCount.get()).isEqualTo(0);
    verifyNoInteractions(metricRecorder);
  }

  @Test
  public void cancelBeforeStart_preservesCustomMessageAndCause_noBackendOrMetrics()
      throws Exception {
    AtomicInteger newCallCount = new AtomicInteger();
    Channel nextChannel = countingChannel(channel, newCallCount);
    ExtAuthzConfig failOpenConfig =
        buildConfig(/* failureModeAllow= */ true, /* failureModeAllowHeaderAdd= */ true);
    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call =
        createCall(MoreExecutors.directExecutor(), nextChannel, failOpenConfig);

    Throwable customCause = new IllegalStateException("caller abort");
    call.cancel("custom cancel message", customCause);

    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    call.start(listener, new Metadata());

    assertThat(listener.awaitClose(5, TimeUnit.SECONDS)).isTrue();
    Status closeStatus = listener.getCloseStatus();
    assertThat(closeStatus.getCode()).isEqualTo(Status.Code.CANCELLED);
    assertThat(closeStatus.getDescription()).isEqualTo("custom cancel message");
    assertThat(closeStatus.getCause()).isSameInstanceAs(customCause);
    assertThat(call.getAuthzContextForTest().isCancelled()).isTrue();
    assertThat(call.getAuthzContextForTest().cancellationCause()).isSameInstanceAs(customCause);
    verifyNoInteractions(authzService);
    assertThat(newCallCount.get()).isEqualTo(0);
    verifyNoInteractions(metricRecorder);
  }

  @Test
  public void inFlightCallOptionsDeadlineExpiry_failOpen_cancelsCheckRpcWithoutMetrics()
      throws Exception {
    CountDownLatch checkStarted = new CountDownLatch(1);
    CountDownLatch checkCancelledOnServer = new CountDownLatch(1);
    stubPendingCheckRpc(checkStarted, checkCancelledOnServer);

    FakeClock fakeClock = new FakeClock();
    AtomicInteger newCallCount = new AtomicInteger();
    Channel nextChannel = countingChannel(channel, newCallCount);
    ExtAuthzConfig failOpenConfig =
        buildConfig(/* failureModeAllow= */ true, /* failureModeAllowHeaderAdd= */ true);
    CallOptions deadlineOptions = CallOptions.DEFAULT.withDeadline(
        Deadline.after(100, TimeUnit.SECONDS, fakeClock.getDeadlineTicker()));

    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = createCall(
        MoreExecutors.directExecutor(), fakeClock.getScheduledExecutorService(),
        deadlineOptions, nextChannel, failOpenConfig);

    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    call.start(listener, new Metadata());

    assertThat(checkStarted.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(checkCancelledOnServer.getCount()).isEqualTo(1);

    // Trigger the CallOptions deadline timers while the Check RPC is in flight.
    fakeClock.forwardTime(100, TimeUnit.SECONDS);

    assertThat(checkCancelledOnServer.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(listener.awaitClose(5, TimeUnit.SECONDS)).isTrue();
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
    assertThat(call.getAuthzContextForTest().isCancelled()).isTrue();
    assertThat(newCallCount.get()).isEqualTo(0);
    verifyNoInteractions(metricRecorder);
  }

  @Test
  public void inFlightContextDeadlineExpiry_failOpen_cancelsCheckRpcWithoutMetrics()
      throws Exception {
    CountDownLatch checkStarted = new CountDownLatch(1);
    CountDownLatch checkCancelledOnServer = new CountDownLatch(1);
    stubPendingCheckRpc(checkStarted, checkCancelledOnServer);

    FakeClock fakeClock = new FakeClock();
    AtomicInteger newCallCount = new AtomicInteger();
    Channel nextChannel = countingChannel(channel, newCallCount);
    ExtAuthzConfig failOpenConfig =
        buildConfig(/* failureModeAllow= */ true, /* failureModeAllowHeaderAdd= */ true);
    Context.CancellableContext dataPlaneCtx = Context.ROOT.withDeadline(
        Deadline.after(100, TimeUnit.SECONDS, fakeClock.getDeadlineTicker()),
        fakeClock.getScheduledExecutorService());
    try {
      // Keep DelayedClientCall on real-time `this.scheduler` while `dataPlaneCtx` uses `fakeClock`
      // so forwarding `fakeClock` triggers only `dataPlaneCtx`'s TimeoutException cancellation.
      ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = dataPlaneCtx.call(() ->
          createCall(
              MoreExecutors.directExecutor(), scheduler, callOptions, nextChannel, failOpenConfig));

      CapturingListener<SimpleResponse> listener = new CapturingListener<>();
      call.start(listener, new Metadata());

      assertThat(checkStarted.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(checkCancelledOnServer.getCount()).isEqualTo(1);

      // Trigger the parent Context's deadline expiry while the Check RPC is in flight.
      fakeClock.forwardTime(100, TimeUnit.SECONDS);

      assertThat(checkCancelledOnServer.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(listener.awaitClose(5, TimeUnit.SECONDS)).isTrue();
      Status closeStatus = listener.getCloseStatus();
      assertThat(closeStatus.getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
      assertThat(closeStatus.getCause()).isInstanceOf(TimeoutException.class);
      assertThat(call.getAuthzContextForTest().isCancelled()).isTrue();
      assertThat(newCallCount.get()).isEqualTo(0);
      verifyNoInteractions(metricRecorder);
    } finally {
      dataPlaneCtx.cancel(null);
    }
  }

  @Test
  public void inFlightParentContextCancellation_failOpen_cancelsCheckRpcWithoutMetrics()
      throws Exception {
    CountDownLatch checkStarted = new CountDownLatch(1);
    CountDownLatch checkCancelledOnServer = new CountDownLatch(1);
    stubPendingCheckRpc(checkStarted, checkCancelledOnServer);

    AtomicInteger newCallCount = new AtomicInteger();
    Channel nextChannel = countingChannel(channel, newCallCount);
    ExtAuthzConfig failOpenConfig =
        buildConfig(/* failureModeAllow= */ true, /* failureModeAllowHeaderAdd= */ true);
    Context.CancellableContext dataPlaneCtx = Context.ROOT.withCancellation();
    try {
      ExtAuthzClientCall<SimpleRequest, SimpleResponse> call = dataPlaneCtx.call(() ->
          createCall(MoreExecutors.directExecutor(), nextChannel, failOpenConfig));

      CapturingListener<SimpleResponse> listener = new CapturingListener<>();
      call.start(listener, new Metadata());

      assertThat(checkStarted.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(checkCancelledOnServer.getCount()).isEqualTo(1);

      dataPlaneCtx.cancel(null);

      assertThat(checkCancelledOnServer.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(listener.awaitClose(5, TimeUnit.SECONDS)).isTrue();
      assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.CANCELLED);
      assertThat(call.getAuthzContextForTest().isCancelled()).isTrue();
      assertThat(newCallCount.get()).isEqualTo(0);
      verifyNoInteractions(metricRecorder);
    } finally {
      dataPlaneCtx.cancel(null);
    }
  }

  @Test
  public void inFlightCancel_failOpen_preservesCustomMessageAndCause_withoutMetrics()
      throws Exception {
    CountDownLatch checkStarted = new CountDownLatch(1);
    CountDownLatch checkCancelledOnServer = new CountDownLatch(1);
    stubPendingCheckRpc(checkStarted, checkCancelledOnServer);

    AtomicInteger newCallCount = new AtomicInteger();
    Channel nextChannel = countingChannel(channel, newCallCount);
    ExtAuthzConfig failOpenConfig =
        buildConfig(/* failureModeAllow= */ true, /* failureModeAllowHeaderAdd= */ true);
    ExtAuthzClientCall<SimpleRequest, SimpleResponse> call =
        createCall(MoreExecutors.directExecutor(), nextChannel, failOpenConfig);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    call.start(listener, new Metadata());

    assertThat(checkStarted.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(checkCancelledOnServer.getCount()).isEqualTo(1);

    Throwable customCause = new IllegalStateException("in-flight abort");
    call.cancel("custom cancel message", customCause);

    assertThat(checkCancelledOnServer.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(listener.awaitClose(5, TimeUnit.SECONDS)).isTrue();
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.CANCELLED);
    assertThat(listener.getCloseStatus().getDescription()).isEqualTo("custom cancel message");
    assertThat(listener.getCloseStatus().getCause()).isSameInstanceAs(customCause);
    assertThat(newCallCount.get()).isEqualTo(0);
    verifyNoInteractions(metricRecorder);
  }

  private void stubPendingCheckRpc(
      CountDownLatch checkStarted, CountDownLatch checkCancelledOnServer) {
    doAnswer(invocation -> {
      ServerCallStreamObserver<?> obs =
          (ServerCallStreamObserver<?>) invocation.getArgument(1);
      obs.setOnCancelHandler(checkCancelledOnServer::countDown);
      checkStarted.countDown();
      return null;
    }).when(authzService).check(any(CheckRequest.class), ArgumentMatchers.any());
  }

  private Channel createAsyncBackendChannel(
      AtomicReference<ServerCall<SimpleRequest, SimpleResponse>> capturedServerCall,
      CountDownLatch backendHalfClosed,
      CountDownLatch backendCancelled) throws Exception {
    String backendName = InProcessServerBuilder.generateName();
    grpcCleanup.register(InProcessServerBuilder
        .forName(backendName)
        .directExecutor()
        .addService(ServerServiceDefinition.builder(
            SimpleServiceGrpc.getUnaryRpcMethod().getServiceName())
            .addMethod(SimpleServiceGrpc.getUnaryRpcMethod(),
                (ServerCallHandler<SimpleRequest, SimpleResponse>) (call, headers) -> {
                  capturedServerCall.set(call);
                  call.request(2);
                  return new ServerCall.Listener<SimpleRequest>() {
                    @Override
                    public void onHalfClose() {
                      backendHalfClosed.countDown();
                    }

                    @Override
                    public void onCancel() {
                      backendCancelled.countDown();
                    }
                  };
                })
            .build())
        .build()
        .start());
    return grpcCleanup.register(InProcessChannelBuilder
        .forName(backendName)
        .directExecutor()
        .build());
  }

  private void verifyMetric(LongCounterMetricInstrument instrument) {
    verify(metricRecorder).addLongCounter(
        eq(instrument), eq(1L), eq(ImmutableList.of("test-target")), eq(ImmutableList.of()));
  }

  private static AuthzResponse allowResponse() {
    return AuthzResponse.allow(HeaderMutations.EMPTY_MUTATIONS)
        .setResponseHeaderMutations(HeaderMutations.EMPTY_MUTATIONS)
        .build();
  }

  private static CheckResponse allowCheckResponseProto() {
    return CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(com.google.rpc.Code.OK_VALUE))
        .setOkResponse(OkHttpResponse.getDefaultInstance())
        .build();
  }

  private ExtAuthzClientCall<SimpleRequest, SimpleResponse> createCallWithRealResponseHandler(
      Channel next, ExtAuthzConfig config) {
    return createCall(
        MoreExecutors.directExecutor(), scheduler, callOptions, next,
        new CheckResponseHandler(new HeaderMutationFilter(Optional.empty())), config);
  }

  private ExtAuthzClientCall<SimpleRequest, SimpleResponse>
      createCall() {
    return createCall(callOptions.getExecutor(), channel, config);
  }

  private ExtAuthzClientCall<SimpleRequest, SimpleResponse>
      createCall(
          Executor executor, Channel next, ExtAuthzConfig config) {
    return createCall(executor, scheduler, callOptions, next, config);
  }

  private ExtAuthzClientCall<SimpleRequest, SimpleResponse>
      createCall(
          Executor executor,
          ScheduledExecutorService callScheduler,
          CallOptions options,
          Channel next,
          ExtAuthzConfig config) {
    return createCall(executor, callScheduler, options, next, mockResponseHandler, config);
  }

  private ExtAuthzClientCall<SimpleRequest, SimpleResponse>
      createCall(
          Executor executor,
          ScheduledExecutorService callScheduler,
          CallOptions options,
          Channel next,
          CheckResponseHandler handler,
          ExtAuthzConfig config) {
    return new ExtAuthzClientCall<>(
        executor, callScheduler, options,
        next,
        SimpleServiceGrpc.getUnaryRpcMethod(),
        AuthorizationGrpc.newStub(channel),
        mockCheckRequestBuilder, handler,
        config, metricRecorder, "test-target");
  }

  private static ExtAuthzConfig buildConfig() {
    return buildConfig(/* failureModeAllow= */ false, /* failureModeAllowHeaderAdd= */ false);
  }

  private static ExtAuthzConfig buildConfig(
      boolean failureModeAllow, boolean failureModeAllowHeaderAdd) {
    return buildConfig(failureModeAllow, failureModeAllowHeaderAdd, /* timeout= */ null);
  }

  private static ExtAuthzConfig buildConfig(
      boolean failureModeAllow, boolean failureModeAllowHeaderAdd, @Nullable Duration timeout) {
    GrpcServiceConfig.GoogleGrpcConfig googleGrpc =
        GrpcServiceConfig.GoogleGrpcConfig.builder()
            .target("test-cluster")
            .configuredChannelCredentials(
                ConfiguredChannelCredentials.create(
                    mock(ChannelCredentials.class),
                    mock(ConfiguredChannelCredentials
                        .ChannelCredsConfig.class)))
            .build();
    GrpcServiceConfig.Builder grpcServiceBuilder =
        GrpcServiceConfig.builder()
            .googleGrpc(googleGrpc)
            .initialMetadata(ImmutableList.of());
    if (timeout != null) {
      grpcServiceBuilder.timeout(timeout);
    }
    return ExtAuthzConfig.builder()
        .grpcService(grpcServiceBuilder.build())
        .failureModeAllow(failureModeAllow)
        .failureModeAllowHeaderAdd(failureModeAllowHeaderAdd)
        .includePeerCertificate(false)
        .denyAtDisable(false)
        .filterEnabled(
            Matchers.FractionMatcher.create(100, 100))
        .statusOnError(Status.PERMISSION_DENIED)
        .build();
  }

  private static ExtAuthzConfig buildConfigWithTimeout(Duration timeout) {
    return buildConfig(
        /* failureModeAllow= */ false, /* failureModeAllowHeaderAdd= */ false, timeout);
  }
}
