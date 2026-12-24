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

  private static final HeaderMutations FAILURE_MODE_ALLOWED_MUTATIONS =
      HeaderMutations.create(
          ImmutableList.of(HeaderValueOption.create(
              HeaderValue.create("x-envoy-auth-failure-mode-allowed", "true"),
              HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD)),
          ImmutableList.of());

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
    switch (authzResponse.decision()) {
      case ALLOW:
        ClientCall<ReqT, RespT> finalCall = newDownstreamCall(
            authzResponse.requestHeaderMutations(),
            authzResponse.responseHeaderMutations());
        completeWithMetrics(
            finalCall, () -> ExtAuthzMetrics.recordClientAllowed(metricRecorder, target));
        break;
      case ERROR:
        // Per gRFC A92, invalid or disallowed mutations on either ok_response or denied_response
        // are treated as Check RPC failures and routed through failure_mode_allow.
        handleCallOutFailure(
            authzResponse.errorDescription().orElse(null),
            authzResponse.errorCause().orElse(null));
        break;
      case DENY:
        // DENY responses always have a status because the deny() factory requires one.
        Status status = authzResponse.status().orElseThrow(
            () -> new AssertionError("DENY response missing status"));
        ClientCall<ReqT, RespT> failingCall;
        if (isHeaderMutationsEmpty(authzResponse.responseHeaderMutations())) {
          failingCall = new FailingClientCall<>(status);
        } else {
          failingCall = new FailingCallWithTrailerMutations<>(
              status,
              authzResponse.responseHeaderMutations(),
              HeaderMutator.HEADER_MUTATOR);
        }
        completeWithMetrics(
            failingCall, () -> ExtAuthzMetrics.recordClientDenied(metricRecorder, target));
        break;
      default:
        throw new AssertionError("Unexpected decision: " + authzResponse.decision());
    }
  }

  @Override
  public void onError(Throwable t) {
    try {
      if (abortIfDataPlaneCancelled()) {
        return;
      }
      handleCallOutFailure(null, t);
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
        handleCallOutFailure("Authz server completed without sending CheckResponse", null);
        return;
      }
      handleCheckResponse(pendingResponse);
    } finally {
      authzContext.close();
    }
  }

  private void handleCallOutFailure(@Nullable String description, @Nullable Throwable cause) {
    if (config.failureModeAllow()) {
      HeaderMutations requestMutations = config.failureModeAllowHeaderAdd()
          ? FAILURE_MODE_ALLOWED_MUTATIONS
          : HeaderMutations.EMPTY_MUTATIONS;
      ClientCall<ReqT, RespT> finalCall =
          newDownstreamCall(requestMutations, HeaderMutations.EMPTY_MUTATIONS);
      completeWithMetrics(
          finalCall,
          () -> {
            ExtAuthzMetrics.recordClientFailed(metricRecorder, target);
            ExtAuthzMetrics.recordClientAllowed(metricRecorder, target);
          });
    } else {
      Status statusToReturn = config.statusOnError();
      if (description != null) {
        statusToReturn = statusToReturn.withDescription(description);
      }
      if (cause != null) {
        statusToReturn = statusToReturn.withCause(cause);
      }
      completeWithMetrics(
          new FailingClientCall<>(statusToReturn),
          () -> {
            ExtAuthzMetrics.recordClientFailed(metricRecorder, target);
            ExtAuthzMetrics.recordClientDenied(metricRecorder, target);
          });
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

  private void setCallAndDrain(ClientCall<ReqT, RespT> call) {
    Runnable drain = delayedCall.setCall(call);
    // drain is null if the call was already set or was cancelled/timed out in-flight.
    if (drain != null) {
      callExecutor.execute(drain);
    }
  }

  // Record metrics between setCall() and execute(drain): setCall() is the atomic claim returning
  // null if cancelled/unstarted, metrics must precede drain so multi-threaded callers observing
  // RPC completion do not race ahead of counters, and try/finally ensures drain still runs if a
  // MetricSink throws (setCall() has already invoked internalStart()).
  private void completeWithMetrics(ClientCall<ReqT, RespT> call, Runnable recordMetrics) {
    Runnable drain = delayedCall.setCall(call);
    if (drain != null) {
      try {
        recordMetrics.run();
      } finally {
        callExecutor.execute(drain);
      }
    }
  }

  private static boolean isHeaderMutationsEmpty(HeaderMutations mutations) {
    return mutations.headers().isEmpty() && mutations.headersToRemove().isEmpty();
  }
}
