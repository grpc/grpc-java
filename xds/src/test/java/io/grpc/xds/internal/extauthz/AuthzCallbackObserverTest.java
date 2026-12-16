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
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.protobuf.ByteString;
import io.envoyproxy.envoy.config.core.v3.HeaderValue;
import io.envoyproxy.envoy.config.core.v3.HeaderValueOption;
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
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.internal.DelayedClientCall;
import io.grpc.internal.FakeClock;
import io.grpc.stub.StreamObserver;
import io.grpc.testing.GrpcCleanupRule;
import io.grpc.testing.protobuf.SimpleRequest;
import io.grpc.testing.protobuf.SimpleResponse;
import io.grpc.testing.protobuf.SimpleServiceGrpc;
import io.grpc.xds.client.ConfiguredChannelCredentials;
import io.grpc.xds.internal.Matchers;
import io.grpc.xds.internal.extauthz.ExtAuthzTestHelper.CapturingListener;
import io.grpc.xds.internal.grpcservice.GrpcServiceConfig;
import io.grpc.xds.internal.grpcservice.HeaderValueParseException;
import io.grpc.xds.internal.headermutations.HeaderMutationDisallowedException;
import io.grpc.xds.internal.headermutations.HeaderMutationFilter;
import io.grpc.xds.internal.headermutations.HeaderMutationRulesConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

/**
 * Behavioral unit tests for {@link AuthzCallbackObserver}.
 */
@RunWith(JUnit4.class)
public class AuthzCallbackObserverTest {

  private static final Metadata.Key<String> FAILURE_MODE_ALLOWED_KEY =
      Metadata.Key.of("x-envoy-auth-failure-mode-allowed", Metadata.ASCII_STRING_MARSHALLER);

  @Rule
  public final MockitoRule mocks = MockitoJUnit.rule();
  @Rule
  public final GrpcCleanupRule grpcCleanup = new GrpcCleanupRule();

  @Mock
  private AuthorizationGrpc.AuthorizationImplBase authzService;
  @Mock
  private MetricRecorder metricRecorder;

  private final CheckResponseHandler responseHandler =
      new CheckResponseHandler(new HeaderMutationFilter(Optional.empty()));
  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor();

  private ManagedChannel channel;
  private volatile Metadata capturedBackendHeaders;
  private volatile SimpleRequest capturedBackendMessage;

  @Before
  public void setUp() throws Exception {
    String serverName = InProcessServerBuilder.generateName();
    grpcCleanup.register(InProcessServerBuilder.forName(serverName)
        .directExecutor()
        .addService(authzService)
        .intercept(new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers,
              ServerCallHandler<ReqT, RespT> next) {
            if (call.getMethodDescriptor().getServiceName().equals(
                SimpleServiceGrpc.getServiceDescriptor().getName())) {
              capturedBackendHeaders = headers;
            }
            return next.startCall(call, headers);
          }
        })
        .addService(ServerServiceDefinition.builder(
            SimpleServiceGrpc.getUnaryRpcMethod().getServiceName())
            .addMethod(SimpleServiceGrpc.getUnaryRpcMethod(),
                (ServerCallHandler<SimpleRequest, SimpleResponse>) (call, headers) -> {
                  call.request(2);
                  return new ServerCall.Listener<SimpleRequest>() {
                    @Override
                    public void onMessage(SimpleRequest message) {
                      capturedBackendMessage = message;
                      call.sendHeaders(new Metadata());
                      call.sendMessage(SimpleResponse.getDefaultInstance());
                      call.close(Status.OK, new Metadata());
                    }
                  };
                })
            .build())
        .build().start());
    channel = grpcCleanup.register(InProcessChannelBuilder.forName(serverName)
        .directExecutor().build());
  }

  @After
  public void tearDown() {
    scheduler.shutdownNow();
  }

  @Test
  public void allow_proxiesCallAndMessageToBackend() {
    capturedBackendHeaders = null;
    capturedBackendMessage = null;
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> obs = invocation.getArgument(1);
      obs.onNext(CheckResponse.newBuilder()
          .setStatus(com.google.rpc.Status.newBuilder().setCode(0).build())
          .setOkResponse(OkHttpResponse.getDefaultInstance())
          .build());
      obs.onCompleted();
      return null;
    }).when(authzService).check(any(), any());

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    Context.CancellableContext authzCtx = Context.current().withCancellation();
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer =
        createObserver(delayedCall, failClosedConfig(), authzCtx);

    SimpleRequest request =
        SimpleRequest.newBuilder().setRequestMessage("allow-payload").build();
    Metadata headers = new Metadata();
    headers.put(Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER), "req-123");

    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, headers);
    delayedCall.sendMessage(request);
    delayedCall.halfClose();
    delayedCall.request(1);

    authzCtx.run(() -> {
      AuthorizationGrpc.newStub(channel)
          .check(CheckRequest.getDefaultInstance(), observer);
    });

    assertThat(capturedBackendHeaders).isNotNull();
    assertThat(capturedBackendHeaders.get(
        Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("req-123");
    assertThat(capturedBackendMessage).isEqualTo(request);
  }

  @Test
  public void allow_withHeaderMutations_backendReceivesMutatedHeadersAndMessage() {
    capturedBackendHeaders = null;
    capturedBackendMessage = null;
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> obs = invocation.getArgument(1);
      obs.onNext(CheckResponse.newBuilder()
          .setStatus(com.google.rpc.Status.newBuilder().setCode(0).build())
          .setOkResponse(OkHttpResponse.newBuilder()
              .addHeaders(HeaderValueOption.newBuilder()
                  .setHeader(HeaderValue.newBuilder().setKey("x-custom").setValue("injected")))
              .build())
          .build());
      obs.onCompleted();
      return null;
    }).when(authzService).check(any(), any());

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    Context.CancellableContext authzCtx = Context.current().withCancellation();
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer =
        createObserver(delayedCall, failClosedConfig(), authzCtx);

    SimpleRequest request =
        SimpleRequest.newBuilder().setRequestMessage("mutated-header-payload").build();
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());
    delayedCall.sendMessage(request);
    delayedCall.halfClose();
    delayedCall.request(1);

    authzCtx.run(() -> {
      AuthorizationGrpc.newStub(channel)
          .check(CheckRequest.getDefaultInstance(), observer);
    });

    assertThat(capturedBackendHeaders).isNotNull();
    assertThat(capturedBackendHeaders.get(
        Metadata.Key.of("x-custom", Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("injected");
    assertThat(capturedBackendMessage).isEqualTo(request);
  }

  @Test
  public void deny_returnsPermissionDeniedWithoutContactingBackend() {
    capturedBackendHeaders = null;
    capturedBackendMessage = null;
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> obs = invocation.getArgument(1);
      obs.onNext(CheckResponse.newBuilder()
          .setStatus(com.google.rpc.Status.newBuilder()
              .setCode(com.google.rpc.Code.PERMISSION_DENIED_VALUE))
          .setDeniedResponse(DeniedHttpResponse.newBuilder()
              .setStatus(HttpStatus.newBuilder().setCode(StatusCode.Forbidden)))
          .build());
      obs.onCompleted();
      return null;
    }).when(authzService).check(any(), any());

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    Context.CancellableContext authzCtx = Context.current().withCancellation();
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer =
        createObserver(delayedCall, failClosedConfig(), authzCtx);

    SimpleRequest request =
        SimpleRequest.newBuilder().setRequestMessage("deny-payload").build();
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());
    delayedCall.sendMessage(request);
    delayedCall.halfClose();
    delayedCall.request(1);

    authzCtx.run(() -> {
      AuthorizationGrpc.newStub(channel)
          .check(CheckRequest.getDefaultInstance(), observer);
    });

    assertThat(listener.getCloseStatus().getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(capturedBackendHeaders).isNull();
    assertThat(capturedBackendMessage).isNull();
  }

  @Test
  public void deny_withTrailerMutations_clientReceivesMutatedTrailers() {
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> obs = invocation.getArgument(1);
      obs.onNext(CheckResponse.newBuilder()
          .setStatus(com.google.rpc.Status.newBuilder()
              .setCode(com.google.rpc.Code.PERMISSION_DENIED_VALUE))
          .setDeniedResponse(DeniedHttpResponse.newBuilder()
              .setStatus(HttpStatus.newBuilder().setCode(StatusCode.Forbidden))
              .addHeaders(HeaderValueOption.newBuilder()
                  .setHeader(HeaderValue.newBuilder().setKey("x-deny-reason").setValue("policy"))))
          .build());
      obs.onCompleted();
      return null;
    }).when(authzService).check(any(), any());

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    Context.CancellableContext authzCtx = Context.current().withCancellation();
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer =
        createObserver(delayedCall, failClosedConfig(), authzCtx);

    SimpleRequest request =
        SimpleRequest.newBuilder().setRequestMessage("deny-trailers-payload").build();
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());
    delayedCall.sendMessage(request);
    delayedCall.halfClose();
    delayedCall.request(1);

    authzCtx.run(() -> {
      AuthorizationGrpc.newStub(channel)
          .check(CheckRequest.getDefaultInstance(), observer);
    });

    assertThat(listener.getCloseStatus().getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(listener.getCloseTrailers().get(
        Metadata.Key.of("x-deny-reason", Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("policy");
  }

  @Test
  public void authzError_failClosed_returnsConfiguredStatus() {
    capturedBackendHeaders = null;
    capturedBackendMessage = null;
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> obs = invocation.getArgument(1);
      obs.onError(Status.UNAVAILABLE.asRuntimeException());
      return null;
    }).when(authzService).check(any(), any());

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    Context.CancellableContext authzCtx = Context.current().withCancellation();
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer =
        createObserver(delayedCall, failClosedConfig(), authzCtx);

    SimpleRequest request =
        SimpleRequest.newBuilder().setRequestMessage("error-closed-payload").build();
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());
    delayedCall.sendMessage(request);
    delayedCall.halfClose();
    delayedCall.request(1);

    authzCtx.run(() -> {
      AuthorizationGrpc.newStub(channel)
          .check(CheckRequest.getDefaultInstance(), observer);
    });

    assertThat(listener.getCloseStatus().getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(capturedBackendHeaders).isNull();
    assertThat(capturedBackendMessage).isNull();
  }

  @Test
  public void authzError_failOpen_proxiesToBackendWithMessage() {
    capturedBackendHeaders = null;
    capturedBackendMessage = null;
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> obs = invocation.getArgument(1);
      obs.onError(Status.UNAVAILABLE.asRuntimeException());
      return null;
    }).when(authzService).check(any(), any());

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    Context.CancellableContext authzCtx = Context.current().withCancellation();
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer =
        createObserver(delayedCall, failOpenConfig(/*headerAdd=*/false), authzCtx);

    SimpleRequest request =
        SimpleRequest.newBuilder().setRequestMessage("error-open-payload").build();
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());
    delayedCall.sendMessage(request);
    delayedCall.halfClose();
    delayedCall.request(1);

    authzCtx.run(() -> {
      AuthorizationGrpc.newStub(channel)
          .check(CheckRequest.getDefaultInstance(), observer);
    });

    assertThat(capturedBackendHeaders).isNotNull();
    assertThat(capturedBackendMessage).isEqualTo(request);
  }

  @Test
  public void authzError_failOpenWithHeaderAdd_backendGetsFailureModeHeader() {
    capturedBackendHeaders = null;
    capturedBackendMessage = null;
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> obs = invocation.getArgument(1);
      obs.onError(Status.UNAVAILABLE.asRuntimeException());
      return null;
    }).when(authzService).check(any(), any());

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    Context.CancellableContext authzCtx = Context.current().withCancellation();
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer =
        createObserver(delayedCall, failOpenConfig(/*headerAdd=*/true), authzCtx);

    SimpleRequest request =
        SimpleRequest.newBuilder().setRequestMessage("error-header-payload").build();
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());
    delayedCall.sendMessage(request);
    delayedCall.halfClose();
    delayedCall.request(1);

    authzCtx.run(() -> {
      AuthorizationGrpc.newStub(channel)
          .check(CheckRequest.getDefaultInstance(), observer);
    });

    assertThat(capturedBackendHeaders).isNotNull();
    assertThat(capturedBackendHeaders.get(
        Metadata.Key.of("x-envoy-auth-failure-mode-allowed",
            Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("true");
    assertThat(capturedBackendMessage).isEqualTo(request);
  }

  @Test
  public void buggyServer_completesWithoutResponse_failsCall() {
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> obs = invocation.getArgument(1);
      obs.onCompleted();
      return null;
    }).when(authzService).check(any(), any());

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    Context.CancellableContext authzCtx = Context.current().withCancellation();
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer =
        createObserver(delayedCall, failClosedConfig(), authzCtx);

    SimpleRequest request =
        SimpleRequest.newBuilder().setRequestMessage("buggy-server-payload").build();
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());
    delayedCall.sendMessage(request);
    delayedCall.halfClose();
    delayedCall.request(1);

    authzCtx.run(() -> {
      AuthorizationGrpc.newStub(channel)
          .check(CheckRequest.getDefaultInstance(), observer);
    });

    assertThat(listener.getCloseStatus().isOk()).isFalse();
    assertThat(listener.getCloseStatus().getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(listener.getCloseStatus().getCause()).isNotNull();
    assertThat(listener.getCloseStatus().getCause().getMessage())
        .contains("server cancelled stream");
  }

  @Test
  public void allow_withResponseOnlyHeaderMutations_backendReceivesMutatedHeadersAndMessage() {
    capturedBackendHeaders = null;
    capturedBackendMessage = null;
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> obs = invocation.getArgument(1);
      obs.onNext(CheckResponse.newBuilder()
          .setStatus(com.google.rpc.Status.newBuilder().setCode(0).build())
          .setOkResponse(OkHttpResponse.newBuilder()
              .addResponseHeadersToAdd(HeaderValueOption.newBuilder()
                  .setHeader(HeaderValue.newBuilder().setKey("x-resp-header").setValue("val"))))
          .build());
      obs.onCompleted();
      return null;
    }).when(authzService).check(any(), any());

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    Context.CancellableContext authzCtx = Context.current().withCancellation();
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer =
        createObserver(delayedCall, failClosedConfig(), authzCtx);

    SimpleRequest request =
        SimpleRequest.newBuilder().setRequestMessage("resp-header-payload").build();
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());
    delayedCall.sendMessage(request);
    delayedCall.halfClose();
    delayedCall.request(1);

    authzCtx.run(() -> {
      AuthorizationGrpc.newStub(channel)
          .check(CheckRequest.getDefaultInstance(), observer);
    });

    assertThat(capturedBackendHeaders).isNotNull();
    assertThat(capturedBackendMessage).isEqualTo(request);
  }

  @Test
  public void allow_withHeadersToRemoveOnly_backendReceivesMutatedHeaders() {
    capturedBackendHeaders = null;
    capturedBackendMessage = null;
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> obs = invocation.getArgument(1);
      obs.onNext(CheckResponse.newBuilder()
          .setStatus(com.google.rpc.Status.newBuilder().setCode(0).build())
          .setOkResponse(OkHttpResponse.newBuilder()
              .addHeadersToRemove("header-to-remove"))
          .build());
      obs.onCompleted();
      return null;
    }).when(authzService).check(any(), any());

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    Context.CancellableContext authzCtx = Context.current().withCancellation();
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer =
        createObserver(delayedCall, failClosedConfig(), authzCtx);

    SimpleRequest request =
        SimpleRequest.newBuilder().setRequestMessage("remove-header-payload").build();
    Metadata headers = new Metadata();
    headers.put(Metadata.Key.of("header-to-remove", Metadata.ASCII_STRING_MARSHALLER), "val");
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, headers);
    delayedCall.sendMessage(request);
    delayedCall.halfClose();
    delayedCall.request(1);

    authzCtx.run(() -> {
      AuthorizationGrpc.newStub(channel)
          .check(CheckRequest.getDefaultInstance(), observer);
    });

    assertThat(capturedBackendHeaders).isNotNull();
    assertThat(capturedBackendHeaders.containsKey(
        Metadata.Key.of("header-to-remove", Metadata.ASCII_STRING_MARSHALLER))).isFalse();
    assertThat(capturedBackendMessage).isEqualTo(request);
  }


  @Test
  public void allow_whenDelayedCallCancelledInFlight_setCallReturnsNull() {
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> obs = invocation.getArgument(1);
      obs.onNext(CheckResponse.newBuilder()
          .setStatus(com.google.rpc.Status.newBuilder().setCode(0).build())
          .setOkResponse(OkHttpResponse.getDefaultInstance())
          .build());
      obs.onCompleted();
      return null;
    }).when(authzService).check(any(), any());

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());
    delayedCall.cancel("cancelled in flight", null);

    Context.CancellableContext authzCtx = Context.current().withCancellation();
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer =
        createObserver(delayedCall, failClosedConfig(), authzCtx);

    authzCtx.run(() -> {
      AuthorizationGrpc.newStub(channel)
          .check(CheckRequest.getDefaultInstance(), observer);
    });

    assertThat(capturedBackendHeaders).isNull();
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.CANCELLED);
    verifyNoInteractions(metricRecorder);
  }

  @Test
  public void allow_whenDelayedCallNotStarted_setCallReturnsNull() {
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> obs = invocation.getArgument(1);
      obs.onNext(CheckResponse.newBuilder()
          .setStatus(com.google.rpc.Status.newBuilder().setCode(0).build())
          .setOkResponse(OkHttpResponse.getDefaultInstance())
          .build());
      obs.onCompleted();
      return null;
    }).when(authzService).check(any(), any());

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    Context.CancellableContext authzCtx = Context.current().withCancellation();
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer =
        createObserver(delayedCall, failClosedConfig(), authzCtx);

    authzCtx.run(() -> {
      AuthorizationGrpc.newStub(channel)
          .check(CheckRequest.getDefaultInstance(), observer);
    });

    assertThat(capturedBackendHeaders).isNull();
    verifyNoInteractions(metricRecorder);
  }


  @Test
  public void deny_withMalformedHeader_failOpenWithHeaderAdd_reachesBackendAndRecordsMetrics() {
    CheckResponse response = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder()
            .setCode(com.google.rpc.Code.PERMISSION_DENIED_VALUE))
        .setDeniedResponse(DeniedHttpResponse.newBuilder()
            .setStatus(HttpStatus.newBuilder().setCode(StatusCode.Forbidden))
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-deny-reason")
                    .setValue("policy\nviolation"))))
        .build();
    SimpleRequest request =
        SimpleRequest.newBuilder().setRequestMessage("malformed-header-payload").build();
    Context.CancellableContext authzCtx = Context.current().withCancellation();

    CapturingListener<SimpleResponse> listener =
        runInProcessCheck(response, failOpenConfig(/*headerAdd=*/true), request, authzCtx);

    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.OK);
    assertThat(capturedBackendMessage).isEqualTo(request);
    assertThat(capturedBackendHeaders.get(FAILURE_MODE_ALLOWED_KEY)).isEqualTo("true");
    assertThat(authzCtx.isCancelled()).isTrue();
    verifyMetric(CLIENT_FAILED);
    verifyMetric(CLIENT_ALLOWED);
    verifyNoMoreInteractions(metricRecorder);
  }

  @Test
  public void onError_authzDeadlineExceededWithLiveDataPlaneDeadline_failsOpenAndRecordsMetrics() {
    Context.CancellableContext dataPlaneCtx =
        Context.ROOT.withDeadline(Deadline.after(1, TimeUnit.HOURS), scheduler);
    Context.CancellableContext authzCtx = dataPlaneCtx.withCancellation();
    try {
      TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
          new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
      CapturingListener<SimpleResponse> listener = new CapturingListener<>();
      SimpleRequest request = SimpleRequest.newBuilder().setRequestMessage("timeout-open").build();
      delayedCall.start(listener, new Metadata());
      delayedCall.sendMessage(request);
      delayedCall.halfClose();
      delayedCall.request(1);

      CallOptions liveDeadlineOptions = CallOptions.DEFAULT.withDeadlineAfter(1, TimeUnit.HOURS);
      AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer = createObserver(
          delayedCall, channel, liveDeadlineOptions, failOpenConfig(/*headerAdd=*/true),
          dataPlaneCtx, authzCtx);

      observer.onError(Status.DEADLINE_EXCEEDED.asRuntimeException());

      assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.OK);
      assertThat(capturedBackendHeaders.get(
          Metadata.Key.of("x-envoy-auth-failure-mode-allowed", Metadata.ASCII_STRING_MARSHALLER)))
          .isEqualTo("true");
      assertThat(capturedBackendMessage).isEqualTo(request);
      assertThat(authzCtx.isCancelled()).isTrue();
      verifyMetric(CLIENT_FAILED);
      verifyMetric(CLIENT_ALLOWED);
      verifyNoMoreInteractions(metricRecorder);
    } finally {
      dataPlaneCtx.cancel(null);
    }
  }

  @Test
  public void onError_callOptionsDeadlineExpired_failOpen_abortsWithoutMetrics() {
    Context.CancellableContext authzCtx = Context.ROOT.withCancellation();
    AtomicInteger newCallCount = new AtomicInteger();
    Channel nextChannel = countingChannel(channel, newCallCount);
    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());

    CallOptions expiredOptions =
        CallOptions.DEFAULT.withDeadline(Deadline.after(-1, TimeUnit.SECONDS));
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer = createObserver(
        delayedCall, nextChannel, expiredOptions, failOpenConfig(/*headerAdd=*/true),
        Context.ROOT, authzCtx);

    observer.onError(Status.UNAVAILABLE.asRuntimeException());

    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
    assertThat(listener.getCloseStatus().getDescription())
        .isEqualTo("Deadline exceeded waiting for ExtAuthzClientCall");
    assertThat(authzCtx.isCancelled()).isTrue();
    assertThat(newCallCount.get()).isEqualTo(0);
    verifyNoInteractions(metricRecorder);
  }

  @Test
  public void onNextAllow_buffersUntilOnCompleted() {
    AtomicInteger newCallCount = new AtomicInteger();
    Channel nextChannel = countingChannel(channel, newCallCount);
    Context.CancellableContext authzCtx = Context.ROOT.withCancellation();
    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());
    delayedCall.sendMessage(SimpleRequest.getDefaultInstance());
    delayedCall.halfClose();
    delayedCall.request(1);

    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer = createObserver(
        delayedCall, nextChannel, CallOptions.DEFAULT, failClosedConfig(),
        Context.ROOT, authzCtx);

    observer.onNext(allowResponse());

    assertThat(newCallCount.get()).isEqualTo(0);
    assertThat(capturedBackendHeaders).isNull();
    assertThat(authzCtx.isCancelled()).isFalse();
    verifyNoInteractions(metricRecorder);

    observer.onCompleted();

    assertThat(newCallCount.get()).isEqualTo(1);
    assertThat(capturedBackendHeaders).isNotNull();
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.OK);
    assertThat(authzCtx.isCancelled()).isTrue();
    verifyMetric(CLIENT_ALLOWED);
    verifyNoMoreInteractions(metricRecorder);
  }

  @Test
  public void onCompleted_afterDataPlaneContextCancelled_abortsBufferedAllowWithoutMetrics() {
    Context.CancellableContext dataPlaneCtx = Context.ROOT.withCancellation();
    Context.CancellableContext authzCtx = dataPlaneCtx.withCancellation();
    AtomicInteger newCallCount = new AtomicInteger();
    Channel nextChannel = countingChannel(channel, newCallCount);
    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());

    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer = createObserver(
        delayedCall, nextChannel, CallOptions.DEFAULT, failClosedConfig(),
        dataPlaneCtx, authzCtx);

    observer.onNext(allowResponse());
    dataPlaneCtx.cancel(null);
    observer.onCompleted();

    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.CANCELLED);
    assertThat(authzCtx.isCancelled()).isTrue();
    assertThat(newCallCount.get()).isEqualTo(0);
    verifyNoInteractions(metricRecorder);
  }

  @Test
  public void onCompleted_contextDeadlineExpiredWithDifferentTicker_abortsWithoutMetrics() {
    // Separate clocks expire contextDeadline without firing dataPlaneCtx's timer task.
    FakeClock tickerClock = new FakeClock();
    FakeClock schedulerClock = new FakeClock();
    Deadline contextDeadline =
        Deadline.after(10, TimeUnit.SECONDS, tickerClock.getDeadlineTicker());
    Context.CancellableContext dataPlaneCtx = Context.ROOT.withDeadline(
        contextDeadline, schedulerClock.getScheduledExecutorService());
    Context.CancellableContext authzCtx = dataPlaneCtx.withCancellation();
    try {
      AtomicInteger newCallCount = new AtomicInteger();
      Channel nextChannel = countingChannel(channel, newCallCount);
      TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
          new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
      CapturingListener<SimpleResponse> listener = new CapturingListener<>();
      delayedCall.start(listener, new Metadata());

      // Pair with a non-expired system-ticker CallOptions deadline to verify cross-Ticker
      // independence in isDataPlaneDeadlineExpired().
      CallOptions callOptions = CallOptions.DEFAULT.withDeadlineAfter(1, TimeUnit.HOURS);
      AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer = createObserver(
          delayedCall, nextChannel, callOptions, failClosedConfig(), dataPlaneCtx, authzCtx);

      observer.onNext(allowResponse());
      // Expire the Context deadline before the scheduler cancels dataPlaneCtx.
      tickerClock.forwardTime(11, TimeUnit.SECONDS);
      assertThat(dataPlaneCtx.isCancelled()).isFalse();
      observer.onCompleted();

      assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
      assertThat(listener.getCloseStatus().getDescription())
          .isEqualTo("Deadline exceeded waiting for ExtAuthzClientCall");
      assertThat(authzCtx.isCancelled()).isTrue();
      assertThat(newCallCount.get()).isEqualTo(0);
      verifyNoInteractions(metricRecorder);
    } finally {
      dataPlaneCtx.cancel(null);
    }
  }

  @Test
  public void onCompleted_withoutPriorOnNext_failClosed_failsWithStatusOnErrorAndRecordsMetrics() {
    Context.CancellableContext authzCtx = Context.ROOT.withCancellation();
    AtomicInteger newCallCount = new AtomicInteger();
    Channel nextChannel = countingChannel(channel, newCallCount);
    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());

    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer = createObserver(
        delayedCall, nextChannel, CallOptions.DEFAULT, failClosedConfig(Status.UNAVAILABLE),
        Context.ROOT, authzCtx);

    observer.onCompleted();

    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(listener.getCloseStatus().getDescription())
        .isEqualTo("Authz server completed without sending CheckResponse");
    assertThat(authzCtx.isCancelled()).isTrue();
    assertThat(newCallCount.get()).isEqualTo(0);
    assertThat(capturedBackendHeaders).isNull();
    verifyMetric(CLIENT_FAILED);
    verifyMetric(CLIENT_DENIED);
    verifyNoMoreInteractions(metricRecorder);
  }

  @Test
  public void onCompleted_responseHandlerThrows_propagatesAndClosesAuthzContext() {
    CheckResponseHandler throwingHandler = mock(CheckResponseHandler.class);
    RuntimeException boom = new RuntimeException("handler failed");
    when(throwingHandler.handleResponse(any(CheckResponse.class))).thenThrow(boom);
    Context.CancellableContext authzCtx = Context.ROOT.withCancellation();
    AtomicInteger newCallCount = new AtomicInteger();
    Channel nextChannel = countingChannel(channel, newCallCount);
    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());

    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer = createObserver(
        delayedCall, nextChannel, CallOptions.DEFAULT, throwingHandler,
        failOpenConfig(/*headerAdd=*/true), Context.ROOT, authzCtx);

    observer.onNext(allowResponse());

    RuntimeException thrown = assertThrows(RuntimeException.class, observer::onCompleted);
    assertThat(thrown).isSameInstanceAs(boom);
    assertThat(listener.getCloseStatus()).isNull();
    assertThat(authzCtx.isCancelled()).isTrue();
    assertThat(newCallCount.get()).isEqualTo(0);
    verifyNoInteractions(metricRecorder);
  }

  @Test
  public void onError_failOpen_nextNewCallThrows_failsInternalAndRestoresContext() {
    Context.Key<String> key = Context.key("ctx-key");
    Context outerCtx = Context.ROOT.withValue(key, "outer");
    Context dataPlaneCtx = Context.ROOT.withValue(key, "data-plane");
    Context.CancellableContext authzCtx = dataPlaneCtx.withCancellation();

    RuntimeException boom = new RuntimeException("fail-open newCall failed");
    AtomicReference<Context> observedContextDuringNewCall = new AtomicReference<>();
    Channel throwingNext = throwingChannel(boom, observedContextDuringNewCall);

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    Metadata startHeaders = new Metadata();
    delayedCall.start(listener, startHeaders);

    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer = createObserver(
        delayedCall, throwingNext, CallOptions.DEFAULT, failOpenConfig(/*headerAdd=*/true),
        dataPlaneCtx, authzCtx);

    Context prev = outerCtx.attach();
    try {
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
      assertThat(Context.current()).isSameInstanceAs(outerCtx);
    } finally {
      outerCtx.detach(prev);
    }

    assertThat(observedContextDuringNewCall.get()).isSameInstanceAs(dataPlaneCtx);
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(listener.getCloseStatus().getDescription())
        .isEqualTo("Failed to create downstream call");
    assertThat(listener.getCloseStatus().getCause()).isSameInstanceAs(boom);
    assertThat(startHeaders.keys()).isEmpty();
    assertThat(listener.getHeaders()).isNull();
    assertThat(listener.getCloseTrailers().keys()).isEmpty();
    assertThat(authzCtx.isCancelled()).isTrue();
    verifyMetric(CLIENT_FAILED);
    verifyMetric(CLIENT_ALLOWED);
    verifyNoMoreInteractions(metricRecorder);
  }

  @Test
  public void onCompleted_allow_nextNewCallThrows_failsInternalWithoutResponseMutations() {
    Context.Key<String> key = Context.key("ctx-key");
    Context outerCtx = Context.ROOT.withValue(key, "outer");
    Context dataPlaneCtx = Context.ROOT.withValue(key, "data-plane");
    Context.CancellableContext authzCtx = dataPlaneCtx.withCancellation();

    RuntimeException boom = new RuntimeException("allow newCall failed");
    AtomicReference<Context> observedContextDuringNewCall = new AtomicReference<>();
    Channel throwingNext = throwingChannel(boom, observedContextDuringNewCall);

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    Metadata startHeaders = new Metadata();
    delayedCall.start(listener, startHeaders);

    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer = createObserver(
        delayedCall, throwingNext, CallOptions.DEFAULT, failClosedConfig(),
        dataPlaneCtx, authzCtx);

    CheckResponse responseWithMutations = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(0).build())
        .setOkResponse(OkHttpResponse.newBuilder()
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-req").setValue("req-val")))
            .addResponseHeadersToAdd(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-resp").setValue("resp-val"))))
        .build();

    Context prev = outerCtx.attach();
    try {
      observer.onNext(responseWithMutations);
      observer.onCompleted();
      assertThat(Context.current()).isSameInstanceAs(outerCtx);
    } finally {
      outerCtx.detach(prev);
    }

    assertThat(observedContextDuringNewCall.get()).isSameInstanceAs(dataPlaneCtx);
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(listener.getCloseStatus().getDescription())
        .isEqualTo("Failed to create downstream call");
    assertThat(listener.getCloseStatus().getCause()).isSameInstanceAs(boom);
    assertThat(startHeaders.keys()).isEmpty();
    assertThat(listener.getHeaders()).isNull();
    assertThat(listener.getCloseTrailers().keys()).isEmpty();
    assertThat(authzCtx.isCancelled()).isTrue();
    verifyMetric(CLIENT_ALLOWED);
    verifyNoMoreInteractions(metricRecorder);
  }

  @Test
  public void deny_withBareBinKey_failClosed_failsWithoutHangingAndDropsValidTrailers() {
    CheckResponse response = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder()
            .setCode(com.google.rpc.Code.PERMISSION_DENIED_VALUE))
        .setDeniedResponse(DeniedHttpResponse.newBuilder()
            .setStatus(HttpStatus.newBuilder().setCode(StatusCode.Unauthorized))
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-good-trailer").setValue("drop")))
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("-bin")
                    .setRawValue(ByteString.copyFromUtf8("YWJj")))))
        .build();
    Context.CancellableContext authzCtx = Context.current().withCancellation();

    CapturingListener<SimpleResponse> listener = runInProcessCheck(
        response, failClosedConfig(Status.UNAVAILABLE), SimpleRequest.getDefaultInstance(),
        authzCtx);

    assertThat(capturedBackendHeaders).isNull();
    assertThat(capturedBackendMessage).isNull();
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(listener.getCloseStatus().getDescription()).contains("-bin");
    assertThat(listener.getCloseStatus().getDescription()).doesNotContain("INTERNAL:");
    assertThat(listener.getCloseStatus().getCause())
        .isInstanceOf(HeaderValueParseException.class);
    assertThat(listener.getCloseTrailers().get(
        Metadata.Key.of("x-good-trailer", Metadata.ASCII_STRING_MARSHALLER))).isNull();
    assertThat(authzCtx.isCancelled()).isTrue();
    verifyMetric(CLIENT_FAILED);
    verifyMetric(CLIENT_DENIED);
    verifyNoMoreInteractions(metricRecorder);
  }

  @Test
  public void ok_withInvalidHeader_failOpenWithHeaderAdd_dropsAllValidMutationsAndReachesBackend() {
    CheckResponse response = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(0))
        .setOkResponse(OkHttpResponse.newBuilder()
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-good").setValue("drop-me")))
            .addResponseHeadersToAdd(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-good-resp").setValue("drop-resp")))
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("bad key").setValue("v"))))
        .build();
    SimpleRequest request = SimpleRequest.newBuilder().setRequestMessage("payload").build();
    Context.CancellableContext authzCtx = Context.current().withCancellation();

    CapturingListener<SimpleResponse> listener =
        runInProcessCheck(response, failOpenConfig(/*headerAdd=*/true), request, authzCtx);

    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.OK);
    assertThat(capturedBackendMessage).isEqualTo(request);
    assertThat(capturedBackendHeaders.get(
        Metadata.Key.of("x-good", Metadata.ASCII_STRING_MARSHALLER))).isNull();
    assertThat(listener.getHeaders().get(
        Metadata.Key.of("x-good-resp", Metadata.ASCII_STRING_MARSHALLER))).isNull();
    assertThat(capturedBackendHeaders.get(FAILURE_MODE_ALLOWED_KEY)).isEqualTo("true");
    assertThat(authzCtx.isCancelled()).isTrue();
    verifyMetric(CLIENT_FAILED);
    verifyMetric(CLIENT_ALLOWED);
    verifyNoMoreInteractions(metricRecorder);
  }

  @Test
  public void ok_withInvalidHeader_failOpenWithoutHeaderAdd_dropsValidMutationsWithoutHeader() {
    CheckResponse response = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(0))
        .setOkResponse(OkHttpResponse.newBuilder()
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-good").setValue("drop-me")))
            .addResponseHeadersToAdd(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-good-resp").setValue("drop-resp")))
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("bad key").setValue("v"))))
        .build();
    SimpleRequest request = SimpleRequest.newBuilder().setRequestMessage("payload-no-hdr").build();
    Context.CancellableContext authzCtx = Context.current().withCancellation();

    CapturingListener<SimpleResponse> listener =
        runInProcessCheck(response, failOpenConfig(/*headerAdd=*/false), request, authzCtx);

    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.OK);
    assertThat(capturedBackendMessage).isEqualTo(request);
    assertThat(capturedBackendHeaders.get(
        Metadata.Key.of("x-good", Metadata.ASCII_STRING_MARSHALLER))).isNull();
    assertThat(listener.getHeaders().get(
        Metadata.Key.of("x-good-resp", Metadata.ASCII_STRING_MARSHALLER))).isNull();
    assertThat(capturedBackendHeaders.get(FAILURE_MODE_ALLOWED_KEY)).isNull();
    assertThat(authzCtx.isCancelled()).isTrue();
    verifyMetric(CLIENT_FAILED);
    verifyMetric(CLIENT_ALLOWED);
    verifyNoMoreInteractions(metricRecorder);
  }

  @Test
  public void ok_withDisallowIsErrorRuleViolation_failClosed_preservesCleanDescription() {
    HeaderMutationRulesConfig strictRules = HeaderMutationRulesConfig.builder()
        .disallowAll(true)
        .disallowIsError(true)
        .build();
    CheckResponseHandler strictHandler =
        new CheckResponseHandler(new HeaderMutationFilter(Optional.of(strictRules)));

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    Context.CancellableContext authzCtx = Context.ROOT.withCancellation();
    AtomicInteger newCallCount = new AtomicInteger();
    Channel nextChannel = countingChannel(channel, newCallCount);
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer = createObserver(
        delayedCall, nextChannel, CallOptions.DEFAULT, strictHandler,
        failClosedConfig(Status.UNAVAILABLE), Context.ROOT, authzCtx);

    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());

    observer.onNext(CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(0))
        .setOkResponse(OkHttpResponse.newBuilder()
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-blocked").setValue("v"))))
        .build());
    observer.onCompleted();

    assertThat(newCallCount.get()).isEqualTo(0);
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(listener.getCloseStatus().getDescription()).contains("x-blocked");
    assertThat(listener.getCloseStatus().getDescription()).doesNotContain("INTERNAL:");
    assertThat(listener.getCloseStatus().getCause())
        .isInstanceOf(HeaderMutationDisallowedException.class);
    assertThat(authzCtx.isCancelled()).isTrue();
    verifyMetric(CLIENT_FAILED);
    verifyMetric(CLIENT_DENIED);
    verifyNoMoreInteractions(metricRecorder);
  }

  @Test
  public void directOnCompleted_withoutOnNext_failOpenWithHeaderAdd_forwardsUnderDataPlaneCtx() {
    Context.Key<String> key = Context.key("dp-key");
    Context dataPlaneCtx = Context.ROOT.withValue(key, "data-plane");
    Context.CancellableContext authzCtx = dataPlaneCtx.withCancellation();
    AtomicReference<Context> observedContext = new AtomicReference<>();
    Channel contextCapturingNext = ClientInterceptors.intercept(
        channel, new ClientInterceptor() {
          @Override
          public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
              MethodDescriptor<ReqT, RespT> method, CallOptions opts, Channel next) {
            observedContext.set(Context.current());
            return next.newCall(method, opts);
          }
        });

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer = createObserver(
        delayedCall, contextCapturingNext, CallOptions.DEFAULT, failOpenConfig(/*headerAdd=*/true),
        dataPlaneCtx, authzCtx);

    SimpleRequest request = SimpleRequest.newBuilder().setRequestMessage("empty-ok").build();
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());
    delayedCall.sendMessage(request);
    delayedCall.halfClose();
    delayedCall.request(1);

    // Directly invokes onCompleted() with pendingResponse == null (matching
    // ClientCalls.StreamObserverToCallListenerAdapter.onClose on an OK stream with 0 messages).
    authzCtx.run(observer::onCompleted);

    assertThat(observedContext.get()).isSameInstanceAs(dataPlaneCtx);
    assertThat(dataPlaneCtx.isCancelled()).isFalse();
    assertThat(authzCtx.isCancelled()).isTrue();
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.OK);
    assertThat(capturedBackendMessage).isEqualTo(request);
    assertThat(capturedBackendHeaders.get(FAILURE_MODE_ALLOWED_KEY)).isEqualTo("true");
    verifyMetric(CLIENT_FAILED);
    verifyMetric(CLIENT_ALLOWED);
    verifyNoMoreInteractions(metricRecorder);
  }

  @Test
  public void onCompleted_afterDataPlaneCancelled_withoutOnNext_abortsWithoutMetrics() {
    Context.CancellableContext dataPlaneCtx = Context.ROOT.withCancellation();
    Context.CancellableContext authzCtx = dataPlaneCtx.withCancellation();
    AtomicInteger newCallCount = new AtomicInteger();
    Channel nextChannel = countingChannel(channel, newCallCount);
    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());

    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer = createObserver(
        delayedCall, nextChannel, CallOptions.DEFAULT, failOpenConfig(/*headerAdd=*/true),
        dataPlaneCtx, authzCtx);

    dataPlaneCtx.cancel(null);
    observer.onCompleted();

    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.CANCELLED);
    assertThat(authzCtx.isCancelled()).isTrue();
    assertThat(newCallCount.get()).isEqualTo(0);
    verifyNoInteractions(metricRecorder);
  }

  @Test
  public void allow_recordsMetricsBeforeExecutingDrain() {
    List<String> events = new ArrayList<>();
    Executor recordingExecutor = task -> {
      events.add("drain");
      task.run();
    };
    MetricRecorder recordingRecorder = new MetricRecorder() {
      @Override
      public void addLongCounter(
          LongCounterMetricInstrument metricInstrument,
          long value,
          List<String> requiredLabelValues,
          List<String> optionalLabelValues) {
        events.add("metric:" + metricInstrument.getName());
      }
    };

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    Context.CancellableContext authzCtx = Context.ROOT.withCancellation();
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer = new AuthzCallbackObserver<>(
        delayedCall, channel, SimpleServiceGrpc.getUnaryRpcMethod(), CallOptions.DEFAULT,
        recordingExecutor, responseHandler, failClosedConfig(), Context.ROOT, authzCtx,
        recordingRecorder, "test-target");

    CapturingListener<SimpleResponse> listener =
        new CapturingListener<>(() -> events.add("onClose"));
    delayedCall.start(listener, new Metadata());
    delayedCall.sendMessage(SimpleRequest.getDefaultInstance());
    delayedCall.halfClose();
    delayedCall.request(1);

    observer.onNext(allowResponse());
    observer.onCompleted();

    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.OK);
    assertThat(events)
        .containsExactly("metric:" + CLIENT_ALLOWED.getName(), "drain", "onClose")
        .inOrder();
    assertThat(authzCtx.isCancelled()).isTrue();
  }

  @Test
  public void allow_metricRecorderThrows_stillDrainsCallAndClosesAuthzContext() {
    RuntimeException boom = new RuntimeException("metric sink failed");
    MetricRecorder throwingRecorder = new MetricRecorder() {
      @Override
      public void addLongCounter(
          LongCounterMetricInstrument metricInstrument,
          long value,
          List<String> requiredLabelValues,
          List<String> optionalLabelValues) {
        throw boom;
      }
    };

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    Context.CancellableContext authzCtx = Context.ROOT.withCancellation();
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer = new AuthzCallbackObserver<>(
        delayedCall, channel, SimpleServiceGrpc.getUnaryRpcMethod(), CallOptions.DEFAULT,
        MoreExecutors.directExecutor(), responseHandler, failClosedConfig(), Context.ROOT,
        authzCtx, throwingRecorder, "test-target");

    SimpleRequest request = SimpleRequest.newBuilder().setRequestMessage("sink-throw").build();
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());
    delayedCall.sendMessage(request);
    delayedCall.halfClose();
    delayedCall.request(1);

    observer.onNext(allowResponse());

    RuntimeException thrown = assertThrows(RuntimeException.class, observer::onCompleted);
    assertThat(thrown).isSameInstanceAs(boom);
    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.OK);
    assertThat(capturedBackendMessage).isEqualTo(request);
    assertThat(authzCtx.isCancelled()).isTrue();
  }

  private CapturingListener<SimpleResponse> runInProcessCheck(
      CheckResponse response,
      ExtAuthzConfig config,
      SimpleRequest request,
      Context.CancellableContext authzCtx) {
    doAnswer(invocation -> {
      StreamObserver<CheckResponse> obs = invocation.getArgument(1);
      obs.onNext(response);
      obs.onCompleted();
      return null;
    }).when(authzService).check(any(), any());

    TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall =
        new TestDelayedCall<>(MoreExecutors.directExecutor(), scheduler, null);
    AuthzCallbackObserver<SimpleRequest, SimpleResponse> observer =
        createObserver(delayedCall, config, authzCtx);
    CapturingListener<SimpleResponse> listener = new CapturingListener<>();
    delayedCall.start(listener, new Metadata());
    delayedCall.sendMessage(request);
    delayedCall.halfClose();
    delayedCall.request(1);

    authzCtx.run(() -> AuthorizationGrpc.newStub(channel)
        .check(CheckRequest.getDefaultInstance(), observer));
    return listener;
  }

  private Channel throwingChannel(
      RuntimeException boom, AtomicReference<Context> observedContext) {
    return ClientInterceptors.intercept(channel, new ClientInterceptor() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
          MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
        observedContext.set(Context.current());
        throw boom;
      }
    });
  }

  private AuthzCallbackObserver<SimpleRequest, SimpleResponse> createObserver(
      TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall,
      ExtAuthzConfig config,
      Context.CancellableContext authzCtx) {
    return createObserver(
        delayedCall, channel, CallOptions.DEFAULT, config, Context.current(), authzCtx);
  }

  private AuthzCallbackObserver<SimpleRequest, SimpleResponse> createObserver(
      TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall,
      Channel next,
      CallOptions callOptions,
      ExtAuthzConfig config,
      Context dataPlaneContext,
      Context.CancellableContext authzCtx) {
    return createObserver(
        delayedCall, next, callOptions, responseHandler, config, dataPlaneContext, authzCtx);
  }

  private AuthzCallbackObserver<SimpleRequest, SimpleResponse> createObserver(
      TestDelayedCall<SimpleRequest, SimpleResponse> delayedCall,
      Channel next,
      CallOptions callOptions,
      CheckResponseHandler handler,
      ExtAuthzConfig config,
      Context dataPlaneContext,
      Context.CancellableContext authzCtx) {
    return new AuthzCallbackObserver<>(
        delayedCall,
        next,
        SimpleServiceGrpc.getUnaryRpcMethod(),
        callOptions,
        MoreExecutors.directExecutor(),
        handler,
        config,
        dataPlaneContext,
        authzCtx,
        metricRecorder,
        "test-target");
  }

  private void verifyMetric(LongCounterMetricInstrument instrument) {
    verify(metricRecorder).addLongCounter(
        eq(instrument), eq(1L), eq(ImmutableList.of("test-target")), eq(ImmutableList.of()));
  }

  private static CheckResponse allowResponse() {
    return CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(0).build())
        .setOkResponse(OkHttpResponse.getDefaultInstance())
        .build();
  }

  private static final class TestDelayedCall<ReqT, RespT>
      extends DelayedClientCall<ReqT, RespT> {
    TestDelayedCall(
        Executor executor,
        ScheduledExecutorService scheduler,
        @Nullable Deadline deadline) {
      super("TestDelayedCall", executor, scheduler, deadline);
    }
  }

  private static ExtAuthzConfig failClosedConfig() {
    return failClosedConfig(Status.PERMISSION_DENIED);
  }

  private static ExtAuthzConfig failClosedConfig(Status statusOnError) {
    return buildConfig(/*failureModeAllow=*/false, /*headerAdd=*/false, statusOnError);
  }

  private static ExtAuthzConfig failOpenConfig(boolean headerAdd) {
    return buildConfig(/*failureModeAllow=*/true, headerAdd, Status.PERMISSION_DENIED);
  }

  private static ExtAuthzConfig buildConfig(
      boolean failureModeAllow, boolean headerAdd, Status statusOnError) {
    GrpcServiceConfig.GoogleGrpcConfig googleGrpc =
        GrpcServiceConfig.GoogleGrpcConfig.builder()
            .target("test-cluster")
            .configuredChannelCredentials(
                ConfiguredChannelCredentials.create(
                    mock(ChannelCredentials.class),
                    mock(ConfiguredChannelCredentials.ChannelCredsConfig.class)))
            .build();
    GrpcServiceConfig grpcServiceConfig =
        GrpcServiceConfig.builder()
            .googleGrpc(googleGrpc)
            .initialMetadata(ImmutableList.of())
            .build();
    return ExtAuthzConfig.builder()
        .grpcService(grpcServiceConfig)
        .failureModeAllow(failureModeAllow)
        .failureModeAllowHeaderAdd(headerAdd)
        .includePeerCertificate(false)
        .denyAtDisable(false)
        .filterEnabled(Matchers.FractionMatcher.create(100, 100))
        .statusOnError(statusOnError)
        .build();
  }
}
