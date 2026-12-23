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

import com.google.common.collect.ImmutableList;
import io.envoyproxy.envoy.service.auth.v3.CheckResponse;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Deadline;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.MetricRecorder;
import io.grpc.Status;
import io.grpc.internal.DelayedClientCall;
import io.grpc.stub.StreamObserver;
import io.grpc.xds.internal.grpcservice.HeaderValue;
import io.grpc.xds.internal.headermutations.HeaderMutations;
import io.grpc.xds.internal.headermutations.HeaderMutator;
import io.grpc.xds.internal.headermutations.HeaderValueOption;
import java.util.concurrent.Executor;
import javax.annotation.Nullable;

/**
 * A {@link StreamObserver} that handles the response from the external authorization service,
 * transitioning the delayed gRPC call based on the authorization decision.
 */
final class AuthzCallbackObserver<ReqT, RespT> implements StreamObserver<CheckResponse> {

  private static final Metadata.Key<String> X_ENVOY_AUTH_FAILURE_MODE_ALLOWED =
      Metadata.Key.of("x-envoy-auth-failure-mode-allowed", Metadata.ASCII_STRING_MARSHALLER);

  private final DelayedClientCall<ReqT, RespT> delayedCall;
  private final Channel next;
  private final MethodDescriptor<ReqT, RespT> method;
  private final CallOptions callOptions;
  private final Executor callExecutor;
  private final CheckResponseHandler responseHandler;
  private final ExtAuthzConfig config;
  private final Context dataPlaneContext;
  private final Context.CancellableContext authzContext;
  private final MetricRecorder metricRecorder;
  private final String target;
  // No synchronization needed: gRPC guarantees serial delivery with happens-before between
  // StreamObserver.onNext() and onCompleted()/onError().
  @Nullable private CheckResponse pendingResponse;

  AuthzCallbackObserver(
      DelayedClientCall<ReqT, RespT> delayedCall,
      Channel next,
      MethodDescriptor<ReqT, RespT> method,
      CallOptions callOptions,
      Executor callExecutor,
      CheckResponseHandler responseHandler,
      ExtAuthzConfig config,
      Context dataPlaneContext,
      Context.CancellableContext authzContext,
      MetricRecorder metricRecorder,
      String target) {
    this.delayedCall = delayedCall;
    this.next = next;
    this.method = method;
    this.callOptions = callOptions;
    this.callExecutor = callExecutor;
    this.responseHandler = responseHandler;
    this.config = config;
    this.dataPlaneContext = dataPlaneContext;
    this.authzContext = authzContext;
    this.metricRecorder = metricRecorder;
    this.target = target;
  }

  @Override
  public void onNext(CheckResponse value) {
    // Buffer until onCompleted() confirms unary Status.OK so a response followed by a non-OK
    // close status does not trigger a backend call or conflicting metrics.
    pendingResponse = value;
  }

  private void handleCheckResponse(CheckResponse value) {
    AuthzResponse authzResponse = responseHandler.handleResponse(value);
    if (authzResponse.decision() == AuthzResponse.Decision.ALLOW) {
      ClientCall<ReqT, RespT> finalCall = newDownstreamCall(
          authzResponse.requestHeaderMutations(),
          authzResponse.responseHeaderMutations());
      if (setCallAndDrain(finalCall)) {
        ExtAuthzMetrics.recordClientAllowed(metricRecorder, target);
      }
    } else {
      // TODO: Treat response validation failures as failures instead of authorization denials,
      // per the clarified ext_authz spec. Count them in failed_rpcs instead of denied_rpcs.
      // DENY responses always have a status because the deny() factory requires one.
      Status status = authzResponse.status().orElseThrow(
          () -> new IllegalArgumentException("DENY response missing status"));
      ClientCall<ReqT, RespT> failingCall;
      if (isHeaderMutationsEmpty(authzResponse.responseHeaderMutations())) {
        failingCall = new FailingClientCall<>(status);
      } else {
        failingCall = new FailingCallWithTrailerMutations<>(
            status,
            authzResponse.responseHeaderMutations(),
            HeaderMutator.HEADER_MUTATOR);
      }
      if (setCallAndDrain(failingCall)) {
        ExtAuthzMetrics.recordClientDenied(metricRecorder, target);
      }
    }
  }

  @Override
  public void onError(Throwable t) {
    try {
      if (abortIfDataPlaneCancelled()) {
        return;
      }
      if (config.failureModeAllow()) {
        HeaderMutations requestMutations = config.failureModeAllowHeaderAdd()
            ? HeaderMutations.create(
                ImmutableList.of(HeaderValueOption.create(
                    HeaderValue.create(X_ENVOY_AUTH_FAILURE_MODE_ALLOWED.name(), "true"),
                    HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD)),
                ImmutableList.of())
            : HeaderMutations.EMPTY_MUTATIONS;
        ClientCall<ReqT, RespT> finalCall =
            newDownstreamCall(requestMutations, HeaderMutations.EMPTY_MUTATIONS);
        if (setCallAndDrain(finalCall)) {
          ExtAuthzMetrics.recordClientFailed(metricRecorder, target);
          ExtAuthzMetrics.recordClientAllowed(metricRecorder, target);
        }
      } else {
        failAndRecord(config.statusOnError().withCause(t));
      }
    } finally {
      authzContext.close();
    }
  }

  @Override
  public void onCompleted() {
    try {
      if (abortIfDataPlaneCancelled()) {
        return;
      }
      if (pendingResponse == null) {
        failAndRecord(config.statusOnError()
            .withDescription("Authz server completed without sending CheckResponse"));
        return;
      }
      try {
        handleCheckResponse(pendingResponse);
      } catch (RuntimeException e) {
        // A processing failure is not an authz communication failure, so failure_mode_allow
        // must not apply here.
        failAndRecord(
            Status.INTERNAL.withCause(e).withDescription("Failed to process authz response"));
      }
    } finally {
      authzContext.close();
    }
  }

  private void failAndRecord(Status status) {
    if (setCallAndDrain(new FailingClientCall<>(status))) {
      ExtAuthzMetrics.recordClientFailed(metricRecorder, target);
      ExtAuthzMetrics.recordClientDenied(metricRecorder, target);
    }
  }

  /**
   * Checks whether the data-plane RPC was cancelled or its deadline expired while the Check RPC
   * was in flight, returning {@code true} to skip downstream call creation,
   * {@code failure_mode_allow}, and metrics. Resolves {@code delayedCall} if
   * {@code dataPlaneContext} was cancelled or a data-plane deadline expired (since
   * {@code DelayedClientCall} does not listen to parent {@link Context} cancellations and its
   * deadline timer may not have fired yet). If only {@code authzContext} is cancelled,
   * intentionally leaves {@code delayedCall} to {@code ExtAuthzClientCall.cancel()} or
   * {@code DelayedClientCall}'s deadline timer so the caller's exact status/cause is preserved. Has
   * no side effects when returning {@code false}.
   */
  private boolean abortIfDataPlaneCancelled() {
    // Read authzContext before dataPlaneContext: Context marks the parent cancelled before
    // propagating to children, so authzCancelled == true guarantees parent cancellation is
    // already visible on dataPlaneContext.
    boolean authzCancelled = authzContext.isCancelled();
    if (dataPlaneContext.isCancelled()) {
      // Prefer Contexts.statusFromCancelled() when dataPlaneContext is already cancelled so
      // caller cancellation or Context deadline TimeoutException cause is preserved.
      setCallAndDrain(new FailingClientCall<>(Contexts.statusFromCancelled(dataPlaneContext)));
      return true;
    }
    if (isDataPlaneDeadlineExpired()) {
      setCallAndDrain(new FailingClientCall<>(
          Status.DEADLINE_EXCEEDED.withDescription(
              "Deadline exceeded waiting for ExtAuthzClientCall")));
      return true;
    }
    // When only authzContext is cancelled, ExtAuthzClientCall.cancel() or DelayedClientCall's
    // deadline timer resolves delayedCall with the caller's exact message/cause.
    return authzCancelled;
  }

  private boolean isDataPlaneDeadlineExpired() {
    // Check CallOptions and Context deadlines independently so mismatched Tickers do not throw
    // AssertionError in Deadline.minimum().
    Deadline callDeadline = callOptions.getDeadline();
    if (callDeadline != null && callDeadline.isExpired()) {
      return true;
    }
    Deadline contextDeadline = dataPlaneContext.getDeadline();
    return contextDeadline != null && contextDeadline.isExpired();
  }

  /**
   * Creates the downstream {@link ClientCall} under {@code dataPlaneContext} and wraps it in a
   * {@link MutatingClientCall} when header mutations are present.
   *
   * <p>Callbacks run under {@code authzContext} (which is closed in {@code finally}), whereas
   * {@link Channel#newCall} captures {@link Context#current()} for the live downstream RPC. If
   * creating the downstream call throws an unchecked exception, returns a bare
   * {@link FailingClientCall} with {@link Status#INTERNAL} so deadline-less RPCs do not hang and
   * response header mutations are not applied to the failure.
   */
  private ClientCall<ReqT, RespT> newDownstreamCall(
      HeaderMutations requestMutations, HeaderMutations responseMutations) {
    ClientCall<ReqT, RespT> delegate;
    Context previous = dataPlaneContext.attach();
    try {
      delegate = next.newCall(method, callOptions);
    } catch (RuntimeException e) {
      return new FailingClientCall<>(
          Status.INTERNAL.withCause(e).withDescription("Failed to create downstream call"));
    } finally {
      dataPlaneContext.detach(previous);
    }
    if (isHeaderMutationsEmpty(requestMutations) && isHeaderMutationsEmpty(responseMutations)) {
      return delegate;
    }
    return new MutatingClientCall<>(
        delegate, requestMutations, responseMutations, HeaderMutator.HEADER_MUTATOR);
  }

  private boolean setCallAndDrain(ClientCall<ReqT, RespT> call) {
    Runnable drain = delayedCall.setCall(call);
    // drain is null if the call was already set or was cancelled/timed out in-flight.
    if (drain != null) {
      callExecutor.execute(drain);
      return true;
    }
    return false;
  }

  private static boolean isHeaderMutationsEmpty(HeaderMutations mutations) {
    return mutations.headers().isEmpty() && mutations.headersToRemove().isEmpty();
  }
}
