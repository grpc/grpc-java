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

import com.google.common.annotations.VisibleForTesting;
import com.google.protobuf.util.Timestamps;
import io.envoyproxy.envoy.service.auth.v3.AuthorizationGrpc;
import io.envoyproxy.envoy.service.auth.v3.CheckRequest;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.ForwardingClientCall;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.MetricRecorder;
import io.grpc.internal.DelayedClientCall;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nullable;

/**
 * A {@link ForwardingClientCall} that delegates to a lightweight {@link DelayedClientCall}
 * to buffer RPC requests safely while waiting for the asynchronous authorization decision.
 */
public final class ExtAuthzClientCall<ReqT, RespT> extends ForwardingClientCall<ReqT, RespT> {

  private final Channel next;
  private final MethodDescriptor<ReqT, RespT> method;
  private final CallOptions callOptions;
  private final AuthorizationGrpc.AuthorizationStub authzStub;
  private final CheckRequestBuilder checkRequestBuilder;
  private final CheckResponseHandler responseHandler;
  private final ExtAuthzConfig config;
  private final MetricRecorder metricRecorder;
  private final String target;
  private final Executor callExecutor;
  private final Context dataPlaneContext;
  private final Context.CancellableContext authzContext;

  private final DelayedAuthzCall<ReqT, RespT> delegate;

  /**
   * Captures {@link Context#current()} at construction time as the data-plane context (re-attached
   * when creating the downstream call and used as the parent for the Check RPC's cancellable
   * context) and arms any {@code callOptions} or {@code Context} deadline timer immediately.
   */
  public ExtAuthzClientCall(
      Executor executor,
      ScheduledExecutorService scheduler,
      CallOptions callOptions,
      Channel next,
      MethodDescriptor<ReqT, RespT> method,
      AuthorizationGrpc.AuthorizationStub authzStub,
      CheckRequestBuilder checkRequestBuilder,
      CheckResponseHandler responseHandler,
      ExtAuthzConfig config,
      MetricRecorder metricRecorder,
      String target) {
    this.callOptions = callOptions;
    this.next = next;
    this.method = method;
    this.authzStub = config.grpcService().timeout()
        .map(t -> authzStub.withDeadlineAfter(t.toMillis(), TimeUnit.MILLISECONDS))
        .orElse(authzStub);
    this.checkRequestBuilder = checkRequestBuilder;
    this.responseHandler = responseHandler;
    this.config = config;
    this.metricRecorder = metricRecorder;
    this.target = target;
    this.callExecutor = executor;
    this.dataPlaneContext = Context.current();
    this.authzContext = this.dataPlaneContext.withCancellation();
    this.delegate = new DelayedAuthzCall<>(
        executor, scheduler, callOptions.getDeadline(), this.authzContext);
  }

  @Override
  protected ClientCall<ReqT, RespT> delegate() {
    return delegate;
  }

  @Override
  public void start(Listener<RespT> responseListener, Metadata headers) {
    // 1. Construct the check request FIRST before handoff (respects metadata thread safety)
    CheckRequest request = checkRequestBuilder.buildRequest(method, headers,
        Timestamps.fromMillis(System.currentTimeMillis()));

    // 2. Start the delayed call (buffers headers and outbound payloads)
    super.start(responseListener, headers);

    // 3. Trigger the async authorization check under the cancellable context
    authzContext.run(() -> {
      authzStub.check(request, new AuthzCallbackObserver<>(
          delegate, next, method, callOptions, callExecutor, responseHandler,
          config, dataPlaneContext, authzContext, metricRecorder, target));
    });
  }

  @Override
  public void cancel(
      @Nullable String message, @Nullable Throwable cause) {
    // Cancel authzContext before super.cancel() because super.cancel() invokes callCancelled(),
    // which calls authzContext.cancel(null); CancellableContext only records the first cause.
    authzContext.cancel(cause);
    super.cancel(message, cause);
  }

  /**
   * Returns the cancellable context used for the authorization check.
   * Visible for testing.
   */
  @VisibleForTesting
  Context.CancellableContext getAuthzContextForTest() {
    return authzContext;
  }

  /**
   * Buffers the data-plane RPC while authorization is pending and cancels {@code authzContext}
   * when the delayed call is cancelled or its deadline expires.
   */
  private static final class DelayedAuthzCall<ReqT, RespT> extends DelayedClientCall<ReqT, RespT> {
    // super(...) may schedule a deadline timer that invokes callCancelled() before this
    // constructor assigns authzContext. Do not add `= false` to cancelled (it would run after
    // super(...) and overwrite true).
    @Nullable private volatile Context.CancellableContext authzContext;
    private volatile boolean cancelled;

    DelayedAuthzCall(
        Executor executor,
        ScheduledExecutorService scheduler,
        @Nullable Deadline deadline,
        Context.CancellableContext authzContext) {
      super("ExtAuthzClientCall", executor, scheduler, deadline);
      this.authzContext = authzContext;
      // DelayedClientCall's constructor schedules the deadline timer inside super(...), so
      // callCancelled() may already have run before this.authzContext was assigned.
      if (cancelled) {
        authzContext.cancel(null);
      }
    }

    @Override
    protected void callCancelled() {
      // Write cancelled before reading authzContext so at least one thread cancels it.
      cancelled = true;
      Context.CancellableContext ctx = this.authzContext;
      if (ctx != null) {
        ctx.cancel(null);
      }
    }
  }
}
