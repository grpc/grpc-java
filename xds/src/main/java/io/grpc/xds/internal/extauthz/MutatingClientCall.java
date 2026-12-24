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

import io.grpc.ClientCall;
import io.grpc.ForwardingClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.xds.internal.headermutations.HeaderMutations;
import io.grpc.xds.internal.headermutations.HeaderMutator;

/**
 * A {@link ForwardingClientCall} that applies request header mutations on {@link #start} and
 * response header mutations on {@link ClientCall.Listener#onHeaders}, or on
 * {@link ClientCall.Listener#onClose} when the call closes without receiving server initial
 * headers (including Trailers-Only responses and headerless failures).
 *
 * <p>Callers should still pre-validate {@link HeaderMutations} upfront when failure routing (such
 * as {@code failure_mode_allow}) is required; if mutation unexpectedly throws at runtime, this
 * wrapper fails the call closed with {@link Status#INTERNAL} in {@link #start} and
 * {@link ClientCall.Listener#onClose}, while exceptions in {@link ClientCall.Listener#onHeaders}
 * propagate so the underlying call cancels the stream without re-applying mutations on close.
 */
final class MutatingClientCall<ReqT, RespT> extends ForwardingClientCall<ReqT, RespT> {

  // Volatile so concurrent cancel()/request()/isReady() observe the FailingClientCall swap from
  // start().
  private volatile ClientCall<ReqT, RespT> delegate;
  private final HeaderMutations requestHeaderMutations;
  private final HeaderMutations responseHeaderMutations;
  private final HeaderMutator headerMutator;

  MutatingClientCall(
      ClientCall<ReqT, RespT> delegate,
      HeaderMutations requestHeaderMutations,
      HeaderMutations responseHeaderMutations,
      HeaderMutator headerMutator) {
    this.delegate = delegate;
    this.requestHeaderMutations = requestHeaderMutations;
    this.responseHeaderMutations = responseHeaderMutations;
    this.headerMutator = headerMutator;
  }

  @Override
  protected ClientCall<ReqT, RespT> delegate() {
    return delegate;
  }

  @Override
  public void start(Listener<RespT> responseListener, Metadata headers) {
    try {
      headerMutator.applyMutations(requestHeaderMutations, headers);
    } catch (RuntimeException e) {
      // Swap to FailingClientCall so the listener closes immediately without starting the
      // underlying RPC, and subsequent call operations become no-ops.
      ClientCall<ReqT, RespT> failingCall = new FailingClientCall<>(
          Status.INTERNAL
              .withDescription("Failed to apply request header mutations")
              .withCause(e));
      delegate = failingCall;
      failingCall.start(responseListener, headers);
      return;
    }
    Listener<RespT> listener =
        (responseHeaderMutations.headers().isEmpty()
            && responseHeaderMutations.headersToRemove().isEmpty())
            ? responseListener
            : new ResponseMutatingListener<>(
                responseListener, responseHeaderMutations, headerMutator);
    super.start(listener, headers);
  }

  private static final class ResponseMutatingListener<RespT>
      extends ForwardingClientCallListener.SimpleForwardingClientCallListener<RespT> {
    private final HeaderMutations responseHeaderMutations;
    private final HeaderMutator headerMutator;
    // No synchronization needed: gRPC guarantees serial ClientCall.Listener delivery with
    // happens-before ordering across onHeaders() and onClose(). Flipped before mutating and
    // delegating so downstream exceptions or reentrant cancellation never re-apply mutations.
    private boolean responseMutationsApplied;

    ResponseMutatingListener(
        Listener<RespT> delegate,
        HeaderMutations responseHeaderMutations,
        HeaderMutator headerMutator) {
      super(delegate);
      this.responseHeaderMutations = responseHeaderMutations;
      this.headerMutator = headerMutator;
    }

    @Override
    public void onHeaders(Metadata headers) {
      // Intentionally not wrapped in try/catch: the underlying call (ClientCallImpl or any
      // downstream DelayedClientCall) catches exceptions thrown from onHeaders(), cancels
      // the stream, and invokes onClose() (where responseMutationsApplied is already true).
      applyResponseMutationsOnce(headers);
      super.onHeaders(headers);
    }

    @Override
    public void onClose(Status status, Metadata trailers) {
      try {
        applyResponseMutationsOnce(trailers);
      } catch (RuntimeException e) {
        super.onClose(
            Status.INTERNAL
                .withDescription("Failed to apply response header mutations")
                .withCause(e),
            new Metadata());
        return;
      }
      super.onClose(status, trailers);
    }

    private void applyResponseMutationsOnce(Metadata metadata) {
      if (!responseMutationsApplied) {
        responseMutationsApplied = true;
        headerMutator.applyMutations(responseHeaderMutations, metadata);
      }
    }
  }
}
