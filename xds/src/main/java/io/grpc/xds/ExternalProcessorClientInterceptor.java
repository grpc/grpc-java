/*
 * Copyright 2024 The gRPC Authors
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

package io.grpc.xds;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static io.grpc.xds.internal.extproc.ExternalProcessorUtil.applyHeaderMutations;
import static io.grpc.xds.internal.extproc.ExternalProcessorUtil.collectAttributes;
import static io.grpc.xds.internal.extproc.ExternalProcessorUtil.markDataPlaneCallClosed;
import static io.grpc.xds.internal.extproc.ExternalProcessorUtil.markExtProcStreamCompleted;
import static io.grpc.xds.internal.extproc.ExternalProcessorUtil.markExtProcStreamFailed;
import static io.grpc.xds.internal.extproc.ExternalProcessorUtil.outboundStreamToByteString;
import static io.grpc.xds.internal.extproc.ExternalProcessorUtil.toHeaderMap;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.math.LongMath;
import com.google.protobuf.ByteString;
import com.google.protobuf.Struct;
import io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ProcessingMode;
import io.envoyproxy.envoy.service.ext_proc.v3.BodyMutation;
import io.envoyproxy.envoy.service.ext_proc.v3.BodyResponse;
import io.envoyproxy.envoy.service.ext_proc.v3.CommonResponse;
import io.envoyproxy.envoy.service.ext_proc.v3.ExternalProcessorGrpc;
import io.envoyproxy.envoy.service.ext_proc.v3.HttpBody;
import io.envoyproxy.envoy.service.ext_proc.v3.HttpHeaders;
import io.envoyproxy.envoy.service.ext_proc.v3.HttpTrailers;
import io.envoyproxy.envoy.service.ext_proc.v3.ImmediateResponse;
import io.envoyproxy.envoy.service.ext_proc.v3.ProcessingRequest;
import io.envoyproxy.envoy.service.ext_proc.v3.ProcessingResponse;
import io.envoyproxy.envoy.service.ext_proc.v3.ProtocolConfiguration;
import io.envoyproxy.envoy.service.ext_proc.v3.StreamedBodyResponse;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.DoubleHistogramMetricInstrument;
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall;
import io.grpc.ForwardingClientCallListener.SimpleForwardingClientCallListener;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.MetricInstrumentRegistry;
import io.grpc.MetricRecorder;
import io.grpc.Status;
import io.grpc.internal.DelayedClientCall;
import io.grpc.internal.GrpcUtil;
import io.grpc.internal.SerializingExecutor;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.MetadataUtils;
import io.grpc.xds.ExternalProcessorFilter.ExternalProcessorFilterConfig;
import io.grpc.xds.Filter.FilterContext;
import io.grpc.xds.internal.extproc.DataPlaneCallState;
import io.grpc.xds.internal.extproc.ExtProcStreamState;
import io.grpc.xds.internal.extproc.KnownLengthInputStream;
import io.grpc.xds.internal.extproc.RequestPhase;
import io.grpc.xds.internal.extproc.ResponsePhase;
import io.grpc.xds.internal.grpcservice.CachedChannelManager;
import io.grpc.xds.internal.grpcservice.HeaderValue;
import io.grpc.xds.internal.headermutations.HeaderMutationDisallowedException;
import io.grpc.xds.internal.headermutations.HeaderMutationFilter;
import io.grpc.xds.internal.headermutations.HeaderMutationRulesConfig;
import io.grpc.xds.internal.headermutations.HeaderMutator;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import javax.annotation.concurrent.GuardedBy;

/**
 * Client-side interceptor for external processing filter.
 */
final class ExternalProcessorClientInterceptor implements ClientInterceptor {

  private static final String EXT_PROC_STREAM_FAILED_MESSAGE = "External processor stream failed";

  @VisibleForTesting
  static DoubleHistogramMetricInstrument clientHeadersDuration;
  @VisibleForTesting
  static DoubleHistogramMetricInstrument clientHalfCloseDuration;
  @VisibleForTesting
  static DoubleHistogramMetricInstrument serverHeadersDuration;
  @VisibleForTesting
  static DoubleHistogramMetricInstrument serverTrailersDuration;

  // Copied from io.grpc.opentelemetry.internal.OpenTelemetryConstants.LATENCY_BUCKETS
  private static final List<Double> LATENCY_BUCKETS = ImmutableList.of(
      0d,     0.00001d, 0.00005d, 0.0001d, 0.0003d, 0.0006d, 0.0008d, 0.001d, 0.002d,
      0.003d, 0.004d,   0.005d,   0.006d,  0.008d,  0.01d,   0.013d,  0.016d, 0.02d,
      0.025d, 0.03d,    0.04d,    0.05d,   0.065d,  0.08d,   0.1d,    0.13d,  0.16d,
      0.2d,   0.25d,    0.3d,     0.4d,    0.5d,    0.65d,   0.8d,    1d,     2d,
      5d,     10d,      20d,      50d,     100d);

  static {
    initMetricInstruments();
  }

  static synchronized void initMetricInstruments() {
    if (GrpcUtil.getFlag("GRPC_EXPERIMENTAL_XDS_EXT_PROC_ON_CLIENT", false)) {
      if (clientHeadersDuration == null) {
        MetricInstrumentRegistry registry = MetricInstrumentRegistry.getDefaultRegistry();

        clientHeadersDuration = registry.registerDoubleHistogram(
            "grpc.client_ext_proc.client_headers_duration",
            "Time between when the ext_proc filter sees the client's headers and when "
                + "it allows those headers to continue on to the next filter",
            "s",
            LATENCY_BUCKETS,
            ImmutableList.of("grpc.target"),
            ImmutableList.of(),
            true);

        clientHalfCloseDuration = registry.registerDoubleHistogram(
            "grpc.client_ext_proc.client_half_close_duration",
            "Time between when the ext_proc filter sees the client's half-close and when "
                + "it allows that half-close to continue on to the next filter",
            "s",
            LATENCY_BUCKETS,
            ImmutableList.of("grpc.target"),
            ImmutableList.of(),
            true);

        serverHeadersDuration = registry.registerDoubleHistogram(
            "grpc.client_ext_proc.server_headers_duration",
            "Time between when the ext_proc filter sees the server's headers and when "
                + "it allows those headers to continue on to the next filter",
            "s",
            LATENCY_BUCKETS,
            ImmutableList.of("grpc.target"),
            ImmutableList.of(),
            true);

        serverTrailersDuration = registry.registerDoubleHistogram(
            "grpc.client_ext_proc.server_trailers_duration",
            "Time between when the ext_proc filter sees the server's trailers and when "
                + "it allows those trailers to continue on to the next filter",
            "s",
            LATENCY_BUCKETS,
            ImmutableList.of("grpc.target"),
            ImmutableList.of(),
            true);
      }
    }
  }

  private final ExternalProcessorFilterConfig filterConfig;
  private final ScheduledExecutorService scheduler;
  private final MetricRecorder metricsRecorder;
  private final ManagedChannel extProcChannel;

  @VisibleForTesting
  ExternalProcessorClientInterceptor(ExternalProcessorFilterConfig filterConfig,
      CachedChannelManager cachedChannelManager,
      ScheduledExecutorService scheduler,
      FilterContext context) {
    this.filterConfig = filterConfig;
    checkNotNull(cachedChannelManager, "cachedChannelManager");
    this.scheduler = checkNotNull(scheduler, "scheduler");
    this.metricsRecorder = checkNotNull(context.metricsRecorder(), "metricsRecorder");
    this.extProcChannel = cachedChannelManager.getChannel(filterConfig.getGrpcServiceConfig());
  }

  @VisibleForTesting
  ExternalProcessorFilterConfig getFilterConfig() {
    return filterConfig;
  }

  @Override
  @SuppressWarnings("unchecked")
  public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
      MethodDescriptor<ReqT, RespT> method,
      CallOptions callOptions,
      Channel next) {
    // TODO: Avoid tying extProcStub to a per-call executor (e.g., ThreadlessExecutor), since the
    // ext_proc RPC can outlive the data-plane RPC and drop cleanups or fail after executor
    // shutdown.
    SerializingExecutor serializingExecutor = new SerializingExecutor(callOptions.getExecutor());
    
    ExternalProcessorGrpc.ExternalProcessorStub extProcStub = ExternalProcessorGrpc.newStub(
        extProcChannel)
        .withExecutor(serializingExecutor);
    
    if (filterConfig.getGrpcServiceConfig().timeout().isPresent()) {
      long timeoutNanos = filterConfig.getGrpcServiceConfig().timeout().get().toNanos();
      if (timeoutNanos > 0) {
        extProcStub = extProcStub.withDeadlineAfter(timeoutNanos, TimeUnit.NANOSECONDS);
      }
    }
    if (filterConfig.getGrpcServiceConfig().initialMetadata() != null
        && !filterConfig.getGrpcServiceConfig().initialMetadata().isEmpty()) {
      Metadata extraHeaders = new Metadata();
      for (HeaderValue headerValue : filterConfig.getGrpcServiceConfig().initialMetadata()) {
        String key = headerValue.key();
        if (key.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
          if (headerValue.rawValue().isPresent()) {
            Metadata.Key<byte[]> metadataKey =
                Metadata.Key.of(key, Metadata.BINARY_BYTE_MARSHALLER);
            extraHeaders.put(metadataKey, headerValue.rawValue().get().toByteArray());
          }
        } else {
          if (headerValue.value().isPresent()) {
            Metadata.Key<String> metadataKey =
                Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER);
            extraHeaders.put(metadataKey, headerValue.value().get());
          }
        }
      }
      extProcStub = extProcStub.withInterceptors(
          MetadataUtils.newAttachHeadersInterceptor(extraHeaders));
    }

    // The filter chain is preceded by RawMessageClientInterceptor when payload access is
    // required, in which case ReqT and RespT are InputStream.
    ClientCall<ReqT, RespT> rawCall =
        new SimpleForwardingClientCall<ReqT, RespT>(
            next.newCall(method, callOptions.withExecutor(serializingExecutor))) {
          private final AtomicBoolean cancelled = new AtomicBoolean(false);

          @Override
          public void cancel(@Nullable String message, @Nullable Throwable cause) {
            if (cancelled.compareAndSet(false, true)) {
              super.cancel(message, cause);
            }
          }
        };

    // Create a local subclass instance to buffer outbound actions
    DataPlaneDelayedCall<ReqT, RespT> delayedCall =
        new DataPlaneDelayedCall<>(
            serializingExecutor, scheduler, callOptions.getDeadline());

    DataPlaneClientCall<ReqT, RespT> dataPlaneCall = new DataPlaneClientCall<>(
        delayedCall, rawCall, extProcStub, filterConfig, filterConfig.getMutationRulesConfig(),
        scheduler, method, next, metricsRecorder, next.authority());

    return dataPlaneCall;
  }

  // --- SHARED UTILITY METHODS ---

  /**
   * A local subclass to expose the protected constructor of DelayedClientCall.
   */
  private static class DataPlaneDelayedCall<ReqT, RespT> extends DelayedClientCall<ReqT, RespT> {
    DataPlaneDelayedCall(
        Executor executor, ScheduledExecutorService scheduler, @Nullable Deadline deadline) {
      super("ext_proc", executor, scheduler, deadline);
    }
  }

  /**
   * Handles the bidirectional stream with the External Processor.
   * Buffers the actual RPC start until the Ext Proc header response is received.
   */
  static class DataPlaneClientCall<ReqT, RespT>
      extends SimpleForwardingClientCall<ReqT, RespT> {

    private final ExternalProcessorGrpc.ExternalProcessorStub stub;
    private final ExternalProcessorFilterConfig config;
    private final ClientCall<ReqT, RespT> rawCall;
    private final DataPlaneDelayedCall<ReqT, RespT> delayedCall;
    private final ScheduledExecutorService scheduler;
    final Object streamLock = new Object();
    private final AtomicReference<RequestPhase> requestPhase =
        new AtomicReference<>(RequestPhase.IDLE);
    private final AtomicReference<ResponsePhase> responsePhase =
        new AtomicReference<>(ResponsePhase.IDLE);

    /** Moves {@code phase} forward to {@code next}; never moves it backwards. */
    private static <E extends Enum<E>> void advancePhase(AtomicReference<E> phase, E next) {
      phase.accumulateAndGet(next, (current, target) ->
          target.compareTo(current) > 0 ? target : current);
    }

    private static boolean isDrainCompleteMarker(BodyResponse bodyResponse) {
      return bodyResponse.hasResponse()
          && bodyResponse.getResponse().hasBodyMutation()
          && bodyResponse.getResponse().getBodyMutation().hasStreamedResponse()
          && bodyResponse.getResponse().getBodyMutation().getStreamedResponse()
              .getDrainComplete();
    }

    private boolean isRequestHeaderConfigured() {
      ProcessingMode.HeaderSendMode mode = currentProcessingMode.getRequestHeaderMode();
      return mode == ProcessingMode.HeaderSendMode.SEND
          || mode == ProcessingMode.HeaderSendMode.DEFAULT;
    }

    private boolean isResponseHeaderConfigured() {
      ProcessingMode.HeaderSendMode mode = currentProcessingMode.getResponseHeaderMode();
      return mode == ProcessingMode.HeaderSendMode.SEND
          || mode == ProcessingMode.HeaderSendMode.DEFAULT;
    }

    private boolean isResponseTrailerConfigured() {
      return currentProcessingMode.getResponseTrailerMode() == ProcessingMode.HeaderSendMode.SEND;
    }

    @Nullable private volatile ClientCallStreamObserver<ProcessingRequest>
        extProcClientCallRequestObserver;
    // The ext_proc request stream, retained after extProcClientCallRequestObserver is cleared so
    // that a misbehaving ext_proc server sending responses after the stream completed can be
    // cancelled.
    @Nullable private volatile ClientCallStreamObserver<ProcessingRequest> extProcRequestStream;
    private final AtomicBoolean extProcCancelledForLateResponse = new AtomicBoolean(false);
    @GuardedBy("streamLock")
    private final Queue<ReqT> pendingDrainingMessages =
        new ConcurrentLinkedQueue<>();
    @Nullable private volatile DataPlaneListener<RespT> wrappedListener;
    private final HeaderMutationFilter mutationFilter;
    private final AtomicInteger pendingRequests = new AtomicInteger(0);
    private final ProcessingMode currentProcessingMode;

    // Default initial window size
    private static final long DEFAULT_INITIAL_WINDOW_SIZE = 65536;

    // Outbound (sending) windows
    @GuardedBy("streamLock")
    private long downstreamToSidestreamWindow = DEFAULT_INITIAL_WINDOW_SIZE;
    @GuardedBy("streamLock")
    private long upstreamToSidestreamWindow = DEFAULT_INITIAL_WINDOW_SIZE;

    // Inbound (receiving) windows
    @GuardedBy("streamLock")
    private long sidestreamToUpstreamWindow = DEFAULT_INITIAL_WINDOW_SIZE;
    @GuardedBy("streamLock")
    private long sidestreamToDownstreamWindow = DEFAULT_INITIAL_WINDOW_SIZE;

    // Threshold to trigger standalone client window updates
    private static final long WINDOW_UPDATE_THRESHOLD = DEFAULT_INITIAL_WINDOW_SIZE / 2;

    // Path 1: Pending/buffered request body messages from downstream
    @GuardedBy("streamLock")
    private final Queue<ByteString> pendingRequestBodyMessages = new ConcurrentLinkedQueue<>();
    // Deferred half-close flag for upstream direction
    private final AtomicBoolean pendingUpstreamHalfClose = new AtomicBoolean(false);

    // Path 2: Buffered request body messages from ext_proc server to forward upstream
    @GuardedBy("streamLock")
    private final Queue<ByteString> pendingUpstreamBodyMessages =
        new ConcurrentLinkedQueue<>();
    // Path 4: Outstanding requests from downstream for pulling responses
    @GuardedBy("streamLock")
    private int downstreamRequestsPending = 0;
    // Buffered mutated response bodies from ext_proc server
    @GuardedBy("streamLock")
    private final Queue<ByteString> pendingMutatedResponseBodies =
        new ConcurrentLinkedQueue<>();

    // Accumulated client window updates to send to ext_proc
    @GuardedBy("streamLock")
    private long accumulatedWindowUpdateSidestreamToUpstream = 0;
    @GuardedBy("streamLock")
    private long accumulatedWindowUpdateSidestreamToDownstream = 0;

    // Flag to track if FlowControlInit was sent in the initial message
    @GuardedBy("streamLock")
    private boolean flowControlInitSent = false;

    private final MethodDescriptor<?, ?> method;
    private final Channel channel;
    private final MetricRecorder metricsRecorder;
    private final String target;
    private volatile Context callContext = Context.ROOT;

    private volatile long clientHeadersStartNanos;
    private volatile long clientHalfCloseStartNanos;
    private volatile long serverHeadersStartNanos;
    private volatile long serverTrailersStartNanos;

    private boolean protocolConfigSent = false;
    private ImmutableMap<String, Struct> collectedAttributes;
    private boolean requestAttributesSent = false;
    @Nullable private volatile Metadata requestHeaders;
    final AtomicReference<DataPlaneCallState> dataPlaneCallState =
        new AtomicReference<>(DataPlaneCallState.IDLE);
    final AtomicReference<ExtProcStreamState> extProcStreamState =
        new AtomicReference<>(ExtProcStreamState.ACTIVE);
    final AtomicBoolean outboundPassThroughMode = new AtomicBoolean(false);
    final AtomicBoolean requestSideClosed = new AtomicBoolean(false);
    final AtomicBoolean appHalfClosed = new AtomicBoolean(false);
    final AtomicBoolean isProcessingTrailers = new AtomicBoolean(false);
    final AtomicBoolean pendingHalfClose = new AtomicBoolean(false);
    final AtomicBoolean bodyMessageSentToExtProc = new AtomicBoolean(false);
    final AtomicBoolean aborted = new AtomicBoolean(false);
    final AtomicBoolean cancelCalled = new AtomicBoolean(false);
    final AtomicBoolean requestDraining = new AtomicBoolean(false);
    final AtomicBoolean responseDraining = new AtomicBoolean(false);
    final AtomicBoolean requestDrainComplete = new AtomicBoolean(false);
    final AtomicBoolean responseDrainComplete = new AtomicBoolean(false);
    final AtomicBoolean requestEosSent = new AtomicBoolean(false);
    final AtomicBoolean responseTrailersSent = new AtomicBoolean(false);

    protected DataPlaneClientCall(
        DataPlaneDelayedCall<ReqT, RespT> delayedCall,
        ClientCall<ReqT, RespT> rawCall,
        ExternalProcessorGrpc.ExternalProcessorStub stub,
        ExternalProcessorFilterConfig config,
        Optional<HeaderMutationRulesConfig> mutationRulesConfig,
        ScheduledExecutorService scheduler,
        MethodDescriptor<?, ?> method,
        Channel channel,
        MetricRecorder metricsRecorder,
        String target) {
      super(delayedCall);
      this.delayedCall = delayedCall;
      this.rawCall = rawCall;
      this.stub = stub;
      this.config = config;
      this.currentProcessingMode = config.getExternalProcessor().getProcessingMode();
      this.mutationFilter = new HeaderMutationFilter(mutationRulesConfig);
      this.scheduler = scheduler;
      this.method = method;
      this.channel = channel;
      this.metricsRecorder = checkNotNull(metricsRecorder, "metricsRecorder");
      this.target = checkNotNull(target, "target");
    }

    private boolean activateCall() {
      if ((extProcStreamState.get() == ExtProcStreamState.FAILED && !shouldFailOpen())
          || !dataPlaneCallState.compareAndSet(
              DataPlaneCallState.IDLE, DataPlaneCallState.ACTIVE)) {
        return false;
      }
      if (clientHeadersStartNanos > 0) {
        long durationNanos = System.nanoTime() - clientHeadersStartNanos;
        recordDuration(clientHeadersDuration, durationNanos);
        clientHeadersStartNanos = 0;
      }
      Runnable toRun = delayedCall.setCall(rawCall);
      if (toRun != null) {
        callContext.run(toRun);
      }
      drainPendingRequests();
      onReadyNotify();
      return true;
    }

    private void recordDuration(DoubleHistogramMetricInstrument instrument, long durationNanos) {
      if (instrument != null) {
        double durationSecs = (double) durationNanos / 1_000_000_000.0;
        metricsRecorder.recordDoubleHistogram(
            instrument,
            durationSecs,
            ImmutableList.of(target),
            ImmutableList.of());
      }
    }

    /**
     * Validates whether the body response uses unsupported gRPC message compression.
     * If compression is unsupported, the ext_proc stream is treated as failed (see
     * {@link #internalOnError}) and this method returns false.
     *
     * @param bodyResponse the response to validate
     * @return true if validation passes (compression is supported or not used),
     *     false if validation fails
     */
    private boolean validateCompressionSupport(BodyResponse bodyResponse) {
      if (bodyResponse.hasResponse() && bodyResponse.getResponse().hasBodyMutation()) {
        BodyMutation mutation = 
            bodyResponse.getResponse().getBodyMutation();
        if (mutation.hasStreamedResponse()
            && mutation.getStreamedResponse().getGrpcMessageCompressed()) {
          String message = "gRPC message compression not supported in ext_proc";
          internalOnError(
              Status.UNAVAILABLE.withDescription(message).asRuntimeException(), message);
          return false;
        }
      }
      return true;
    }

    @Override
    public void start(Listener<RespT> responseListener, Metadata headers) {
      checkState(!cancelCalled.get(), "call was cancelled");
      this.callContext = Context.current();
      clientHeadersStartNanos = System.nanoTime();
      this.requestHeaders = headers;
      this.wrappedListener = new DataPlaneListener<>(responseListener, this);

      // DelayedClientCall.start will buffer the listener and headers until setCall is called.
      super.start(wrappedListener, headers);

      stub.process(new ClientResponseObserver<ProcessingRequest, ProcessingResponse>() {
        @Override
        public void beforeStart(ClientCallStreamObserver<ProcessingRequest> requestStream) {
          synchronized (streamLock) {
            extProcClientCallRequestObserver = requestStream;
            extProcRequestStream = requestStream;
          }
          requestStream.setOnReadyHandler(DataPlaneClientCall.this::onExtProcStreamReady);
        }

        @Override
        public void onNext(ProcessingResponse response) {
          try {
            if (config.getObservabilityMode()) {
              return;
            }

            if (extProcStreamState.get().isCompleted()
                || dataPlaneCallState.get() == DataPlaneCallState.CLOSED) {
              // The ext_proc stream has completed (e.g. after response_trailers) or the data plane
              // call has been closed, so no further responses are expected. Never act on them
              // (e.g. a late response_body must not reach the application after onClose()). If
              // the response carries an event response, also fail the side stream so the
              // misbehaving ext_proc server notices; a frame without one (e.g. a window update
              // racing with the stream completing) is simply dropped.
              if (response.getResponseCase() != ProcessingResponse.ResponseCase.RESPONSE_NOT_SET) {
                cancelExtProcStreamForLateResponse();
              }
              return;
            }

            if (response.hasServerWindowUpdate()) {
              ProcessingResponse.ServerWindowUpdate update = response.getServerWindowUpdate();
              boolean wasReady;
              synchronized (streamLock) {
                wasReady = isReady();
                downstreamToSidestreamWindow = LongMath.saturatedAdd(
                    downstreamToSidestreamWindow,
                    update.getWindowIncrementDownstreamToSidestream());
                upstreamToSidestreamWindow = LongMath.saturatedAdd(
                    upstreamToSidestreamWindow,
                    update.getWindowIncrementUpstreamToSidestream());
                drainPendingRequestBodyMessages();
                drainPendingRequests();
                if (wrappedListener != null) {
                  wrappedListener.drainSavedMessages();
                }
              }
              // If isReady() becomes true (depends on updated downstreamToSidestreamWindow),
              // notify the client application via onReadyNotify() (runs unlocked).
              if (!wasReady && isReady()) {
                onReadyNotify();
              }
            }

            if (response.hasImmediateResponse()) {
              if (config.getDisableImmediateResponse()) {
                internalOnError(Status.UNAVAILABLE
                    .withDescription(
                        "Immediate response is disabled but received from external processor")
                    .asRuntimeException());
                return;
              }
              handleImmediateResponse(response.getImmediateResponse(), wrappedListener);
              return;
            }

            if (response.hasRequestHeaders()) {
              if (!isRequestHeaderConfigured()) {
                internalOnError(Status.UNAVAILABLE
                    .withDescription("Protocol error: received response out of order. "
                        + "Filter is not configured to send client headers.")
                    .asRuntimeException());
                return;
              }
              RequestPhase phase = requestPhase.get();
              if (phase.compareTo(RequestPhase.HEADERS_SENT) < 0) {
                internalOnError(Status.UNAVAILABLE
                    .withDescription("Protocol error: received response out of order. "
                        + "Received request_headers before request_headers was sent.")
                    .asRuntimeException());
                return;
              }
              if (phase == RequestPhase.END_OF_STREAM_RECEIVED) {
                internalOnError(Status.UNAVAILABLE
                    .withDescription("Protocol error: received response out of order. "
                        + "Received request_headers after end-of-stream in "
                        + "client-to-server direction.")
                    .asRuntimeException());
                return;
              }
              if (phase == RequestPhase.HEADERS_RECEIVED) {
                internalOnError(Status.UNAVAILABLE
                    .withDescription("Protocol error: received response out of order. "
                        + "Duplicate request_headers response.")
                    .asRuntimeException());
                return;
              }
              advancePhase(requestPhase, RequestPhase.HEADERS_RECEIVED);
            } else if (response.hasResponseHeaders()) {
              if (!isResponseHeaderConfigured()) {
                internalOnError(Status.UNAVAILABLE
                    .withDescription("Protocol error: received response out of order. "
                        + "Filter is not configured to send server headers.")
                    .asRuntimeException());
                return;
              }
              ResponsePhase phase = responsePhase.get();
              if (phase.compareTo(ResponsePhase.HEADERS_SENT) < 0) {
                internalOnError(Status.UNAVAILABLE
                    .withDescription("Protocol error: received response out of order. "
                        + "Received response_headers before response_headers was sent.")
                    .asRuntimeException());
                return;
              }
              if (phase.compareTo(ResponsePhase.HEADERS_RECEIVED) >= 0) {
                internalOnError(Status.UNAVAILABLE
                    .withDescription("Protocol error: received response out of order. "
                        + "Duplicate response_headers response.")
                    .asRuntimeException());
                return;
              }
              advancePhase(responsePhase, ResponsePhase.HEADERS_RECEIVED);
            } else if (response.hasResponseTrailers()) {
              if (!isResponseTrailerConfigured()) {
                internalOnError(Status.UNAVAILABLE
                    .withDescription("Protocol error: received response out of order. "
                        + "Filter is not configured to send server trailers.")
                    .asRuntimeException());
                return;
              }
              ResponsePhase phase = responsePhase.get();
              if (isResponseHeaderConfigured()
                  && phase.compareTo(ResponsePhase.HEADERS_RECEIVED) < 0) {
                internalOnError(Status.UNAVAILABLE
                    .withDescription("Protocol error: received response out of order. "
                        + "Received response_trailers before response_headers response.")
                    .asRuntimeException());
                return;
              }
              if (phase != ResponsePhase.TRAILERS_SENT) {
                internalOnError(Status.UNAVAILABLE
                    .withDescription("Protocol error: received response out of order. "
                        + "Received response_trailers before response_trailers was sent.")
                    .asRuntimeException());
                return;
              }
              // No duplicate/after-end-of-stream check is needed here: a response_trailers
              // response completes the call and the external processor stream (see
              // checkEndOfStream), and onNext() ignores any later response.
            } else if (response.hasRequestBody()) {
              if (currentProcessingMode.getRequestBodyMode()
                  != ProcessingMode.BodySendMode.GRPC) {
                internalOnError(Status.UNAVAILABLE
                    .withDescription(
                        "Protocol error: received unexpected request_body response when"
                            + " request_body_mode is not GRPC.")
                    .asRuntimeException());
                return;
              }
              boolean isRequestDrainActive = requestDraining.get()
                  || (response.getRequestDrainRequests()
                      && !requestEosSent.get()
                      && !requestDrainComplete.get());
              RequestPhase phase = requestPhase.get();
              // A body must not be acted on before the request_headers response, including before
              // request_headers has even been sent (IDLE). A drain_complete marker in IDLE carries
              // no message and is left to the drain_complete validation.
              if (!isRequestDrainActive
                  && isRequestHeaderConfigured()
                  && (phase == RequestPhase.HEADERS_SENT
                      || (phase == RequestPhase.IDLE
                          && !isDrainCompleteMarker(response.getRequestBody())))) {
                internalOnError(Status.UNAVAILABLE
                    .withDescription(
                        "Protocol error: received request_body before request_headers response.")
                    .asRuntimeException());
                return;
              }
              if (phase == RequestPhase.END_OF_STREAM_RECEIVED) {
                internalOnError(Status.UNAVAILABLE
                    .withDescription(
                        "Protocol error: received request_body after end-of-stream in "
                            + "client-to-server direction.")
                    .asRuntimeException());
                return;
              }
            } else if (response.hasResponseBody()) {
              if (currentProcessingMode.getResponseBodyMode()
                  != ProcessingMode.BodySendMode.GRPC) {
                internalOnError(Status.UNAVAILABLE
                    .withDescription(
                        "Protocol error: received unexpected response_body response when"
                            + " response_body_mode is not GRPC.")
                    .asRuntimeException());
                return;
              }
              boolean isResponseDrainActive = responseDraining.get()
                  || (response.getRequestDrainResponses()
                      && !responseTrailersSent.get()
                      && !responseDrainComplete.get());
              // A body must not be delivered before the response_headers response, including
              // before the backend has even sent response headers (IDLE); otherwise the
              // application could see onMessage() before onHeaders(). A drain_complete marker in
              // IDLE carries no message and is left to the drain_complete validation.
              ResponsePhase phase = responsePhase.get();
              if (!isResponseDrainActive
                  && isResponseHeaderConfigured()
                  && (phase == ResponsePhase.HEADERS_SENT
                      || (phase == ResponsePhase.IDLE
                          && !isDrainCompleteMarker(response.getResponseBody())))) {
                internalOnError(Status.UNAVAILABLE
                    .withDescription(
                        "Protocol error: received response_body before headers response.")
                    .asRuntimeException());
                return;
              }
            }

            // Phase 1: Validate & mutate headers/trailers and validate/handle bodies before
            // initiating any drain.
            if (response.hasRequestHeaders()) {
              if (response.getRequestHeaders().hasResponse()) {
                if (response.getRequestHeaders().getResponse().getStatus()
                    == CommonResponse.ResponseStatus.CONTINUE_AND_REPLACE) {
                  internalOnError(Status.UNAVAILABLE
                      .withDescription("CONTINUE_AND_REPLACE is not supported")
                      .asRuntimeException());
                  return;
                }
                applyHeaderMutations(
                    requestHeaders,
                    response.getRequestHeaders().getResponse().getHeaderMutation(),
                    mutationFilter,
                    HeaderMutator.HEADER_MUTATOR);
              }
            } else if (response.hasRequestBody()) {
              if (!validateCompressionSupport(response.getRequestBody())
                  || !handleRequestBodyResponse(response.getRequestBody())) {
                return;
              }
            } else if (response.hasResponseHeaders()) {
              if (response.getResponseHeaders().hasResponse()) {
                if (response.getResponseHeaders().getResponse().getStatus()
                    == CommonResponse.ResponseStatus.CONTINUE_AND_REPLACE) {
                  internalOnError(Status.UNAVAILABLE
                      .withDescription("CONTINUE_AND_REPLACE is not supported")
                      .asRuntimeException());
                  return;
                }
                Metadata target = wrappedListener.isTrailersOnly()
                    ? wrappedListener.getSavedTrailers() : wrappedListener.getSavedHeaders();
                applyHeaderMutations(
                    target,
                    response.getResponseHeaders().getResponse().getHeaderMutation(),
                    mutationFilter,
                    HeaderMutator.HEADER_MUTATOR);
              }
            } else if (response.hasResponseBody()) {
              if (!validateCompressionSupport(response.getResponseBody())
                  || !handleResponseBodyResponse(response.getResponseBody(), wrappedListener)) {
                return;
              }
            } else if (response.hasResponseTrailers()) {
              if (response.getResponseTrailers().hasHeaderMutation()) {
                applyHeaderMutations(
                    wrappedListener.getSavedTrailers(),
                    response.getResponseTrailers().getHeaderMutation(),
                    mutationFilter,
                    HeaderMutator.HEADER_MUTATOR);
              }
            }

            // Phase 2: Initiate draining after payload validation and body handling succeed.
            boolean isTerminalResponse = response.hasResponseTrailers()
                || (response.hasResponseHeaders() && wrappedListener.isTrailersOnly());
            if (!isTerminalResponse) {
              if (response.getRequestDrainRequests()
                  && currentProcessingMode.getRequestBodyMode()
                      == ProcessingMode.BodySendMode.GRPC) {
                synchronized (streamLock) {
                  if (!requestEosSent.get()
                      && !requestDrainComplete.get()
                      && requestDraining.compareAndSet(false, true)) {
                    ProcessingRequest.Builder builder = ProcessingRequest.newBuilder()
                        .setRequestBody(HttpBody.newBuilder()
                            .setDrainComplete(true)
                            .build());
                    mergeAccumulatedWindowUpdates(builder);
                    sendToExtProc(builder.build());
                  }
                }
              }
              if (response.getRequestDrainResponses()
                  && currentProcessingMode.getResponseBodyMode()
                      == ProcessingMode.BodySendMode.GRPC) {
                synchronized (streamLock) {
                  if (!responseTrailersSent.get()
                      && !responseDrainComplete.get()
                      && responseDraining.compareAndSet(false, true)) {
                    ProcessingRequest.Builder builder = ProcessingRequest.newBuilder()
                        .setResponseBody(HttpBody.newBuilder()
                            .setDrainComplete(true)
                            .build());
                    mergeAccumulatedWindowUpdates(builder);
                    sendToExtProc(builder.build());
                  }
                }
              }
            }

            // Phase 3: Activate call / deliver headers or close after drain initiation.
            if (response.hasRequestHeaders()) {
              activateCall();
            } else if (response.hasResponseHeaders()) {
              if (wrappedListener.isTrailersOnly()) {
                wrappedListener.proceedWithClose();
              } else {
                wrappedListener.proceedWithHeaders();
              }
            } else if (response.hasResponseTrailers()) {
              wrappedListener.proceedWithClose();
            }

            checkEndOfStream(response);
          } catch (Throwable t) {
            internalOnError(t);
          }
        }

        @Override
        public void onError(Throwable t) {
          if (markExtProcStreamFailed(extProcStreamState)) {
            synchronized (streamLock) {
              extProcClientCallRequestObserver = null;
            }
            if (shouldFailOpen()) {
              handleFailOpen(wrappedListener);
            } else {
              failClosed(t);
            }
          }
        }

        @Override
        public void onCompleted() {
          ExtProcStreamState state = extProcStreamState.get();
          if (state == ExtProcStreamState.ACTIVE) {
            boolean requestDrainRequired =
                requestDraining.get()
                    || (currentProcessingMode.getRequestBodyMode()
                            == ProcessingMode.BodySendMode.GRPC
                        && !requestDrainComplete.get()
                        && !pendingUpstreamHalfClose.get()
                        && !requestSideClosed.get());
            boolean responseDrainRequired =
                responseDraining.get()
                    || (currentProcessingMode.getResponseBodyMode()
                            == ProcessingMode.BodySendMode.GRPC
                        && !responseDrainComplete.get());
            boolean canCloseCleanly = !requestDrainRequired && !responseDrainRequired;
            if (config.getObservabilityMode() || canCloseCleanly) {
              if (markExtProcStreamCompleted(extProcStreamState)) {
                synchronized (streamLock) {
                  extProcClientCallRequestObserver = null;
                }
                handleFailOpen(wrappedListener);
              }
            } else {
              internalOnError(Status.UNAVAILABLE
                  .withDescription("External processor stream completed without drain")
                  .asRuntimeException());
            }
          }
        }
      });

      this.collectedAttributes = collectAttributes(
          config.getRequestAttributes(), method, channel.authority(), headers);

      boolean sendRequestHeaders =
          currentProcessingMode.getRequestHeaderMode() == ProcessingMode.HeaderSendMode.SEND
          || currentProcessingMode.getRequestHeaderMode()
              == ProcessingMode.HeaderSendMode.DEFAULT;

      if (sendRequestHeaders) {
        sendToExtProc(ProcessingRequest.newBuilder()
            .setRequestHeaders(HttpHeaders.newBuilder()
                .setHeaders(toHeaderMap(headers, config.getForwardRulesConfig()))
                .setEndOfStream(false)
                .build())
            .build());
      }

      if (config.getObservabilityMode() || !sendRequestHeaders) {
        activateCall();
      }
    }

    private void sendToExtProc(ProcessingRequest request) {
      synchronized (streamLock) {
        if (extProcStreamState.get().isCompleted() || extProcClientCallRequestObserver == null) {
          return;
        }
        
        if (request.hasRequestHeaders()) {
          advancePhase(requestPhase, RequestPhase.HEADERS_SENT);
        } else if (request.hasResponseHeaders()) {
          advancePhase(responsePhase, ResponsePhase.HEADERS_SENT);
        } else if (request.hasResponseTrailers()) {
          advancePhase(responsePhase, ResponsePhase.TRAILERS_SENT);
        }

        ProcessingRequest requestToSend = request;
        if (!protocolConfigSent) {
          requestToSend = ProcessingRequest.newBuilder(requestToSend)
              .setProtocolConfig(ProtocolConfiguration.newBuilder()
                  .setRequestBodyMode(currentProcessingMode.getRequestBodyMode())
                  .setResponseBodyMode(currentProcessingMode.getResponseBodyMode())
                  .build())
              .build();
          protocolConfigSent = true;
        }

        boolean isClientServerMessage =
            requestToSend.hasRequestHeaders() || requestToSend.hasRequestBody();
        if (isClientServerMessage
            && !requestAttributesSent
            && collectedAttributes != null
            && !collectedAttributes.isEmpty()) {
          requestToSend = ProcessingRequest.newBuilder(requestToSend)
              .putAllAttributes(collectedAttributes)
              .build();
          requestAttributesSent = true;
        }

        if (config.getObservabilityMode()) {
          requestToSend = ProcessingRequest.newBuilder(requestToSend)
              .setObservabilityMode(true)
              .build();
        } else if (!flowControlInitSent) {
          requestToSend = ProcessingRequest.newBuilder(requestToSend)
              .setFlowControlInit(ProcessingRequest.FlowControlInit.newBuilder()
                  .setInitialWindowDownstreamToSidestream(DEFAULT_INITIAL_WINDOW_SIZE)
                  .setInitialWindowSidestreamToUpstream(DEFAULT_INITIAL_WINDOW_SIZE)
                  .setInitialWindowUpstreamToSidestream(DEFAULT_INITIAL_WINDOW_SIZE)
                  .setInitialWindowSidestreamToDownstream(DEFAULT_INITIAL_WINDOW_SIZE)
                  .build())
              .build();
          flowControlInitSent = true;
        }

        extProcClientCallRequestObserver.onNext(requestToSend);
      }
    }

    // Note: This method not only modifies the builder, but has the side effect of modifying
    // the window update bookkeeping.
    @GuardedBy("streamLock")
    void mergeAccumulatedWindowUpdates(ProcessingRequest.Builder requestBuilder) {
      long incrementUpstream = accumulatedWindowUpdateSidestreamToUpstream;
      long incrementDownstream = accumulatedWindowUpdateSidestreamToDownstream;

      if (incrementUpstream > 0 || incrementDownstream > 0) {
        requestBuilder.setClientWindowUpdate(
            ProcessingRequest.ClientWindowUpdate.newBuilder()
                .setWindowIncrementSidestreamToUpstream(incrementUpstream)
                .setWindowIncrementSidestreamToDownstream(incrementDownstream)
                .build());
        accumulatedWindowUpdateSidestreamToUpstream -= incrementUpstream;
        accumulatedWindowUpdateSidestreamToDownstream -= incrementDownstream;
        sidestreamToUpstreamWindow =
            LongMath.saturatedAdd(sidestreamToUpstreamWindow, incrementUpstream);
        sidestreamToDownstreamWindow =
            LongMath.saturatedAdd(sidestreamToDownstreamWindow, incrementDownstream);
      }
    }

    private void trySendAccumulatedWindowUpdates() {
      synchronized (streamLock) {
        if (extProcStreamState.get().isCompleted()) {
          return;
        }
        long incrementUpstream = accumulatedWindowUpdateSidestreamToUpstream;
        long incrementDownstream = accumulatedWindowUpdateSidestreamToDownstream;

        boolean shouldSend = (incrementUpstream > 0 || incrementDownstream > 0) && (
            (incrementUpstream >= WINDOW_UPDATE_THRESHOLD)
            || (incrementDownstream >= WINDOW_UPDATE_THRESHOLD)
            || (sidestreamToUpstreamWindow <= 0 && accumulatedWindowUpdateSidestreamToUpstream > 0)
            || (sidestreamToDownstreamWindow <= 0
                && accumulatedWindowUpdateSidestreamToDownstream > 0)
        );

        if (shouldSend) {
          accumulatedWindowUpdateSidestreamToUpstream -= incrementUpstream;
          accumulatedWindowUpdateSidestreamToDownstream -= incrementDownstream;
          sidestreamToUpstreamWindow =
              LongMath.saturatedAdd(sidestreamToUpstreamWindow, incrementUpstream);
          sidestreamToDownstreamWindow =
              LongMath.saturatedAdd(sidestreamToDownstreamWindow, incrementDownstream);

          sendToExtProc(ProcessingRequest.newBuilder()
              .setClientWindowUpdate(ProcessingRequest.ClientWindowUpdate.newBuilder()
                  .setWindowIncrementSidestreamToUpstream(incrementUpstream)
                  .setWindowIncrementSidestreamToDownstream(incrementDownstream)
                  .build())
              .build());
        }
      }
    }

    private void onExtProcStreamReady() {
      drainPendingRequests();
      onReadyNotify();
    }

    void drainPendingRequests() {
      synchronized (streamLock) {
        if (config.getObservabilityMode()) {
          if (!isResponseSidecarCompletedOrReady()) {
            return;
          }
          int toRequest = pendingRequests.getAndSet(0);
          if (toRequest > 0) {
            super.request(toRequest);
          }
          return;
        }
        if (currentProcessingMode.getResponseBodyMode() != ProcessingMode.BodySendMode.GRPC
            || responseDrainComplete.get()
            || extProcStreamState.get().isCompleted()) {
          int toRequest = pendingRequests.getAndSet(0);
          if (toRequest > 0) {
            super.request(toRequest);
          }
          return;
        }

        // Normal mode flow control: pull 1 message at a time
        if (dataPlaneCallState.get() != DataPlaneCallState.IDLE
            && isResponseSidecarReady()
            && upstreamToSidestreamWindow > 0
            && pendingRequests.get() > 0) {
          super.request(1);
          pendingRequests.decrementAndGet();
        }
      }
    }

    /**
     * Cancels the ext_proc stream (once) after the server sent a response when none was expected,
     * since the ext_proc stream had already completed or the data plane call had been closed.
     * Cancelling is allowed even after the stream was half-closed by {@link #closeExtProcStream}.
     */
    private void cancelExtProcStreamForLateResponse() {
      if (!extProcCancelledForLateResponse.compareAndSet(false, true)) {
        return;
      }
      synchronized (streamLock) {
        ClientCallStreamObserver<ProcessingRequest> stream = extProcRequestStream;
        if (stream != null) {
          try {
            stream.onError(Status.UNAVAILABLE
                .withDescription("Protocol error: received ProcessingResponse after the external "
                    + "processing stream completed")
                .asRuntimeException());
          } catch (Throwable ignored) {
            // The stream may already be closed.
          }
        }
      }
    }

    private void closeExtProcStream() {
      synchronized (streamLock) {
        if (markExtProcStreamCompleted(extProcStreamState)) {
          if (extProcClientCallRequestObserver != null) {
            extProcClientCallRequestObserver.onCompleted();
            extProcClientCallRequestObserver = null;
          }
        }
      }
    }

    private void internalOnError(Throwable t) {
      internalOnError(t, EXT_PROC_STREAM_FAILED_MESSAGE);
    }

    /**
     * Treats the ext_proc stream as failed. If failing closed, the data plane RPC fails with
     * INTERNAL and the given description.
     */
    private void internalOnError(Throwable t, String failClosedDescription) {
      if (markExtProcStreamFailed(extProcStreamState)) {
        synchronized (streamLock) {
          if (extProcClientCallRequestObserver != null) {
            try {
              extProcClientCallRequestObserver.onError(t);
            } catch (Throwable ignored) {
              // Ignore exception if observer is already closed/completed
            }
            extProcClientCallRequestObserver = null;
          }
        }
        if (shouldFailOpen()) {
          handleFailOpen(wrappedListener);
        } else {
          failClosed(t, failClosedDescription);
        }
      }
    }

    /**
     * Whether an ext_proc stream failure should let the data plane RPC continue. Per gRFC A93,
     * the RPC fails with INTERNAL unless {@code failure_mode_allow} is set and the filter is in
     * observability mode or has not yet sent any client or server messages to the ext_proc stream.
     */
    private boolean shouldFailOpen() {
      return config.getFailureModeAllow()
          && (config.getObservabilityMode() || !bodyMessageSentToExtProc.get());
    }

    /**
     * Fails the data plane RPC with INTERNAL because the ext_proc stream failed and the filter is
     * not allowed to fail open (gRFC A93). The caller is closed directly here rather than via the
     * upstream {@code onClose}, because the server may already have closed (with its status
     * buffered while waiting on ext_proc), in which case cancelling upstream produces no further
     * callback. The caller is closed before cancelling upstream, so the upstream close resulting
     * from the cancel is a no-op in {@code DataPlaneListener.onClose} (first close wins).
     */
    private void failClosed(Throwable cause) {
      failClosed(cause, EXT_PROC_STREAM_FAILED_MESSAGE);
    }

    private void failClosed(Throwable cause, String description) {
      wrappedListener.failWithError(Status.INTERNAL.withDescription(description).withCause(cause));
      cancelDownstream(description, cause);
    }

    private void onReadyNotify() {
      wrappedListener.onReadyNotify();
    }

    void onReady() {
      boolean isPassThrough;
      boolean isCompleted;
      boolean isRequestDrainComplete;

      synchronized (streamLock) {
        isPassThrough = outboundPassThroughMode.get();
        isCompleted = extProcStreamState.get().isCompleted();
        isRequestDrainComplete = requestDrainComplete.get();
      }

      if (isPassThrough) {
        onReadyNotify();
        return;
      }

      if (isCompleted || isRequestDrainComplete) {
        drainPendingDrainingMessages();
        onReadyNotify();
        return;
      }

      // Normal or Draining operation
      drainPendingUpstreamBodyMessages();
      trySendAccumulatedWindowUpdates();
      drainPendingRequests();
      onReadyNotify();
    }

    @GuardedBy("streamLock")
    private boolean isRequestSidecarReady() {
      if (extProcStreamState.get().isCompleted()
          || requestDraining.get()
          || requestDrainComplete.get()) {
        return false;
      }
      return extProcClientCallRequestObserver != null
          && extProcClientCallRequestObserver.isReady();
    }

    @GuardedBy("streamLock")
    boolean isResponseSidecarReady() {
      if (extProcStreamState.get().isCompleted()
          || responseDraining.get()
          || responseDrainComplete.get()) {
        return false;
      }
      ClientCallStreamObserver<ProcessingRequest> observer = extProcClientCallRequestObserver;
      return observer != null && observer.isReady();
    }

    @GuardedBy("streamLock")
    private boolean isResponseSidecarCompletedOrReady() {
      ExtProcStreamState state = extProcStreamState.get();
      // responseDraining being false only means it is not currently draining; if draining in this
      // direction has already completed, the sidecar will not be used again for responses.
      if (state.isCompleted() || responseDrainComplete.get()) {
        return true;
      }
      if (responseDraining.get()) {
        return false;
      }
      ClientCallStreamObserver<ProcessingRequest> observer = extProcClientCallRequestObserver;
      return observer != null && observer.isReady();
    }

    boolean isUpstreamReady() {
      if (requestSideClosed.get()) {
        return false;
      }
      return method.getType().clientSendsOneMessage() || super.isReady();
    }

    @Override
    public boolean isReady() {
      synchronized (streamLock) {
        if (outboundPassThroughMode.get() || extProcStreamState.get().isCompleted()) {
          return super.isReady();
        }
        if (dataPlaneCallState.get() == DataPlaneCallState.IDLE && !config.getObservabilityMode()) {
          return false;
        }
        boolean sidecarReady = isRequestSidecarReady();
        if (config.getObservabilityMode()) {
          return super.isReady() && sidecarReady;
        }
        return downstreamToSidestreamWindow > 0 && sidecarReady
            && pendingRequestBodyMessages.isEmpty();
      }
    }

    @Override
    public void request(int numMessages) {
      if (responseDrainComplete.get() || extProcStreamState.get().isCompleted()) {
        super.request(numMessages);
        return;
      }
      if (!config.getObservabilityMode()
          && currentProcessingMode.getResponseBodyMode() != ProcessingMode.BodySendMode.GRPC) {
        super.request(numMessages);
        return;
      }
      synchronized (streamLock) {
        if (responseDrainComplete.get() || extProcStreamState.get().isCompleted()) {
          super.request(numMessages);
          return;
        }
        // We send response bodies to ext_proc server (either in normal GRPC mode or
        // observability mode).
        // Gated by ext_proc server readiness.
        // i.e. normal GRPC response body mode
        boolean normalFlowControl = !config.getObservabilityMode();

        if (normalFlowControl) {
          pendingRequests.addAndGet(numMessages);
          downstreamRequestsPending += numMessages;
          drainPendingMutatedResponseBodies(/* decrementPendingRequests= */ true);
          if (isResponseSidecarReady()) {
            drainPendingRequests();
          }
        } else {
          // Observability mode: gate on readiness but pull all at once
          if (isResponseSidecarCompletedOrReady()) {
            super.request(numMessages);
          } else {
            pendingRequests.addAndGet(numMessages);
          }
        }
      }
    }

    @SuppressWarnings("unchecked")
    @Override
    public void sendMessage(ReqT message) {
      checkState(!cancelCalled.get(), "call was cancelled");
      if (aborted.get()) {
        return;
      }
      if (pendingUpstreamHalfClose.get() || requestSideClosed.get()) {
        // External processor already closed the request stream. Discard further messages.
        return;
      }

      if (outboundPassThroughMode.get()
          || currentProcessingMode.getRequestBodyMode() == ProcessingMode.BodySendMode.NONE) {
        proceedWithSendMessage(message);
        return;
      }

      // Mode is GRPC
      final ByteString bodyByteString;
      try {
        bodyByteString = outboundStreamToByteString((InputStream) message);
      } catch (IOException e) {
        cancelDownstream("Failed to serialize message for External Processor", e);
        return;
      }

      synchronized (streamLock) {
        if (aborted.get() || pendingUpstreamHalfClose.get() || requestSideClosed.get()) {
          return;
        }
        if (outboundPassThroughMode.get()) {
          proceedWithSendMessage((ReqT) new KnownLengthInputStream(bodyByteString));
          return;
        }

        ExtProcStreamState state = extProcStreamState.get();
        if (requestDraining.get() || requestDrainComplete.get() || state.isCompleted()) {
          pendingDrainingMessages.add((ReqT) new KnownLengthInputStream(bodyByteString));
          return;
        }

        if (config.getObservabilityMode()) {
          bodyMessageSentToExtProc.set(true);
          sendToExtProc(ProcessingRequest.newBuilder()
              .setRequestBody(HttpBody.newBuilder()
                  .setBody(bodyByteString)
                  .setEndOfStream(false)
                  .build())
              .build());
          proceedWithSendMessage((ReqT) new KnownLengthInputStream(bodyByteString));
        } else {
          if (downstreamToSidestreamWindow <= 0 || !pendingRequestBodyMessages.isEmpty()) {
            pendingRequestBodyMessages.add(bodyByteString);
          } else {
            sendRequestBodyToExtProc(bodyByteString);
          }
        }
      }
    }

    @GuardedBy("streamLock")
    private void sendRequestBodyToExtProc(ByteString body) {
      downstreamToSidestreamWindow -= body.size();
      bodyMessageSentToExtProc.set(true);
      ProcessingRequest.Builder builder = ProcessingRequest.newBuilder()
          .setRequestBody(HttpBody.newBuilder()
              .setBody(body)
              .setEndOfStream(false)
              .build());
      mergeAccumulatedWindowUpdates(builder);
      sendToExtProc(builder.build());
    }

    @GuardedBy("streamLock")
    private void drainPendingRequestBodyMessages() {
      while (!isCancelledOrAborted()
          && !extProcStreamState.get().isCompleted()
          && !requestDraining.get()
          && !requestDrainComplete.get()
          && downstreamToSidestreamWindow > 0
          && !pendingRequestBodyMessages.isEmpty()) {
        ByteString body = pendingRequestBodyMessages.poll();
        sendRequestBodyToExtProc(body);
      }
      if (!isCancelledOrAborted()
          && !extProcStreamState.get().isCompleted()
          && !requestDraining.get()
          && !requestDrainComplete.get()
          && pendingRequestBodyMessages.isEmpty()
          && pendingHalfClose.compareAndSet(true, false)) {
        internalHalfClose();
      }
    }

    private boolean isCancelledOrAborted() {
      return cancelCalled.get() || aborted.get();
    }

    // The delegate ClientCall is not thread-safe, but it is driven from both the application
    // thread and the ext_proc callback thread (e.g. draining, fail-open and onReady handling).
    // All sendMessage/halfClose/isReady calls on the delegate are made while holding streamLock
    // so that they are mutually exclusive across those threads.
    private void proceedWithSendMessage(ReqT message) {
      synchronized (streamLock) {
        if (isCancelledOrAborted()) {
          return;
        }
        super.sendMessage(message);
      }
    }

    private void proceedWithHalfClose() {
      synchronized (streamLock) {
        if (isCancelledOrAborted()) {
          return;
        }
        if (clientHalfCloseStartNanos > 0) {
          long durationNanos = System.nanoTime() - clientHalfCloseStartNanos;
          recordDuration(clientHalfCloseDuration, durationNanos);
          clientHalfCloseStartNanos = 0;
        }
        super.halfClose();
      }
    }

    @Override
    public void halfClose() {
      checkState(!cancelCalled.get(), "call was cancelled");
      internalHalfClose();
    }

    private void internalHalfClose() {
      if (aborted.get()) {
        return;
      }
      if (appHalfClosed.compareAndSet(false, true)) {
        clientHalfCloseStartNanos = System.nanoTime();
      }
      if (outboundPassThroughMode.get()) {
        if (requestSideClosed.compareAndSet(false, true)) {
          proceedWithHalfClose();
        }
        return;
      }

      boolean sendHalfCloseNow = false;
      synchronized (streamLock) {
        if (outboundPassThroughMode.get()) {
          sendHalfCloseNow = true;
        } else if (extProcStreamState.get().isCompleted()
            || requestDraining.get()
            || requestDrainComplete.get()) {
          pendingHalfClose.set(true);
        } else if (currentProcessingMode.getRequestBodyMode()
            == ProcessingMode.BodySendMode.NONE) {
          sendHalfCloseNow = true;
        } else if (!pendingRequestBodyMessages.isEmpty()) {
          pendingHalfClose.set(true);
        } else {
          // Mode is GRPC
          requestEosSent.set(true);
          ProcessingRequest.Builder builder = ProcessingRequest.newBuilder()
              .setRequestBody(HttpBody.newBuilder()
                  .setEndOfStream(true)
                  .setEndOfStreamWithoutMessage(true)
                  .build());
          mergeAccumulatedWindowUpdates(builder);
          sendToExtProc(builder.build());
          if (config.getObservabilityMode()) {
            sendHalfCloseNow = true;
          }
        }
      }

      if (sendHalfCloseNow && requestSideClosed.compareAndSet(false, true)) {
        proceedWithHalfClose();
      }
    }

    void cancelDownstream(@Nullable String message, @Nullable Throwable cause) {
      aborted.set(true);
      delayedCall.cancel(message, cause);
    }

    @Override
    public void cancel(@Nullable String message, @Nullable Throwable cause) {
      synchronized (streamLock) {
        cancelCalled.set(true);
        if (markExtProcStreamFailed(extProcStreamState)) {
          if (extProcClientCallRequestObserver != null) {
            extProcClientCallRequestObserver.onError(
                Status.CANCELLED
                    .withDescription(message)
                    .withCause(cause)
                    .asRuntimeException());
            extProcClientCallRequestObserver = null;
          }
        }
      }
      delayedCall.cancel(message, cause);
    }

    @SuppressWarnings("unchecked")
    private boolean handleRequestBodyResponse(BodyResponse bodyResponse) {
      if (requestDrainComplete.get()) {
        internalOnError(Status.UNAVAILABLE
            .withDescription(
                "Protocol error: received request_body response after request drain completed.")
            .asRuntimeException());
        return false;
      }
      if (bodyResponse.hasResponse() && bodyResponse.getResponse().hasBodyMutation()) {
        BodyMutation mutation = bodyResponse.getResponse().getBodyMutation();
        if (mutation.hasStreamedResponse()) {
          StreamedBodyResponse streamed = mutation.getStreamedResponse();
          if (streamed.getDrainComplete()) {
            return handleRequestDrainComplete();
          }
          boolean isEndOfStream = streamed.getEndOfStream();
          boolean isEndOfStreamWithoutMessage =
              isEndOfStream && streamed.getEndOfStreamWithoutMessage();
          if (!isEndOfStreamWithoutMessage) {
            ByteString body = streamed.getBody();
            boolean sendImmediately = false;
            synchronized (streamLock) {
              sidestreamToUpstreamWindow -= body.size();
              if (pendingUpstreamBodyMessages.isEmpty() && isUpstreamReady()) {
                sendImmediately = true;
                accumulatedWindowUpdateSidestreamToUpstream += body.size();
              } else {
                pendingUpstreamBodyMessages.add(body);
              }
            }
            if (sendImmediately) {
              proceedWithSendMessage((ReqT) new KnownLengthInputStream(body));
              trySendAccumulatedWindowUpdates();
            }
          }
          if (isEndOfStream) {
            advancePhase(requestPhase, RequestPhase.END_OF_STREAM_RECEIVED);
            boolean closeNow = false;
            synchronized (streamLock) {
              if (pendingUpstreamBodyMessages.isEmpty()) {
                closeNow = true;
              } else {
                pendingUpstreamHalfClose.set(true);
              }
            }
            if (closeNow && requestSideClosed.compareAndSet(false, true)) {
              proceedWithHalfClose();
            }
          }
        }
      }
      return true;
    }

    private boolean handleResponseBodyResponse(
        BodyResponse bodyResponse, DataPlaneListener<RespT> listener) {
      if (responseDrainComplete.get()) {
        internalOnError(Status.UNAVAILABLE
            .withDescription(
                "Protocol error: received response_body response after response drain completed.")
            .asRuntimeException());
        return false;
      }
      if (bodyResponse.hasResponse() && bodyResponse.getResponse().hasBodyMutation()) {
        BodyMutation mutation = bodyResponse.getResponse().getBodyMutation();
        if (mutation.hasStreamedResponse()) {
          StreamedBodyResponse streamed = mutation.getStreamedResponse();
          if (streamed.getDrainComplete()) {
            return handleResponseDrainComplete();
          }
          ByteString body = streamed.getBody();
          final int bodySize = body.size();
          synchronized (streamLock) {
            sidestreamToDownstreamWindow -= bodySize;
          }
          deliverResponseBody(body, listener);
        }
      }
      return true;
    }

    private void deliverResponseBody(ByteString body, DataPlaneListener<RespT> listener) {
      boolean shouldDeliver = false;
      synchronized (streamLock) {
        if (listener.getSavedHeaders() == null && downstreamRequestsPending > 0) {
          downstreamRequestsPending--;
          shouldDeliver = true;
        } else {
          pendingMutatedResponseBodies.add(body);
        }
      }
      if (shouldDeliver) {
        final int bodySize = body.size();
        callContext.run(() -> {
          try {
            listener.onExternalBody(body);
          } finally {
            synchronized (streamLock) {
              accumulatedWindowUpdateSidestreamToDownstream += bodySize;
            }
            trySendAccumulatedWindowUpdates();
          }
        });
      }
    }

    private void drainPendingMutatedResponseBodies(boolean decrementPendingRequests) {
      List<ByteString> toDeliver = new ArrayList<>();
      synchronized (streamLock) {
        if (wrappedListener != null && wrappedListener.getSavedHeaders() != null) {
          return;
        }
        while (downstreamRequestsPending > 0 && !pendingMutatedResponseBodies.isEmpty()) {
          ByteString body = pendingMutatedResponseBodies.poll();
          downstreamRequestsPending--;
          if (decrementPendingRequests) {
            pendingRequests.decrementAndGet();
          }
          toDeliver.add(body);
        }
      }
      for (ByteString body : toDeliver) {
        final int bodySize = body.size();
        callContext.run(() -> {
          try {
            wrappedListener.onExternalBody(body);
          } finally {
            synchronized (streamLock) {
              accumulatedWindowUpdateSidestreamToDownstream += bodySize;
            }
            trySendAccumulatedWindowUpdates();
          }
        });
      }
    }

    // Used to immediately flush any mutated response chunks that we already received and buffered
    // before the stream failed, ensuring the application receives them in the correct order
    void drainPendingMutatedResponseBodiesDirect(DataPlaneListener<RespT> listener) {
      List<ByteString> toDeliver = new ArrayList<>();
      synchronized (streamLock) {
        ByteString body;
        while ((body = pendingMutatedResponseBodies.poll()) != null) {
          toDeliver.add(body);
        }
      }
      for (ByteString body : toDeliver) {
        listener.onExternalBody(body);
      }
    }

    @SuppressWarnings("unchecked")
    void drainPendingUpstreamBodyMessages() {
      while (true) {
        ByteString body = null;
        boolean triggerHalfClose = false;
        synchronized (streamLock) {
          if (!pendingUpstreamBodyMessages.isEmpty() && isUpstreamReady()) {
            body = pendingUpstreamBodyMessages.poll();
            accumulatedWindowUpdateSidestreamToUpstream += body.size();
            if (pendingUpstreamBodyMessages.isEmpty() && pendingUpstreamHalfClose.get()) {
              triggerHalfClose = requestSideClosed.compareAndSet(false, true);
              pendingUpstreamHalfClose.set(false);
            }
          }
        }
        if (body == null) {
          break;
        }
        proceedWithSendMessage((ReqT) new KnownLengthInputStream(body));
        trySendAccumulatedWindowUpdates();
        if (triggerHalfClose) {
          proceedWithHalfClose();
        }
      }
    }

    private void handleImmediateResponse(
        ImmediateResponse immediate, DataPlaneListener<RespT> listener)
        throws HeaderMutationDisallowedException {
      Status status = immediate.hasGrpcStatus()
          ? Status.fromCodeValue(immediate.getGrpcStatus().getStatus())
          : Status.UNKNOWN;
      if (!immediate.getDetails().isEmpty()) {
        status = status.withDescription(immediate.getDetails());
      }

      Metadata trailers = new Metadata();
      if (immediate.hasHeaders()) {
        applyHeaderMutations(
            trailers, immediate.getHeaders(), mutationFilter, HeaderMutator.HEADER_MUTATOR);
      }

      listener.setImmediateResponse(status, trailers);
      requestSideClosed.set(true);
      synchronized (streamLock) {
        ReqT msg;
        while ((msg = pendingDrainingMessages.poll()) != null) {
          if (msg instanceof InputStream) {
            GrpcUtil.closeQuietly((InputStream) msg);
          }
        }
        pendingRequestBodyMessages.clear();
        pendingUpstreamBodyMessages.clear();
        pendingMutatedResponseBodies.clear();
        requestDraining.set(false);
        responseDraining.set(false);
      }

      if (!isProcessingTrailers.get()) {
        // If sent in response to any other event, it will cause the data plane RPC to
        // immediately fail with the specified status as if it were an out-of-band
        // cancellation.
        cancelDownstream(status.getDescription(), null);
      }
      closeExtProcStream();
      listener.closeAfterImmediateResponse();
    }

    @GuardedBy("streamLock")
    private void closePendingDrainingMessages() {
      ReqT queued;
      while ((queued = pendingDrainingMessages.poll()) != null) {
        if (queued instanceof InputStream) {
          GrpcUtil.closeQuietly((InputStream) queued);
        }
      }
    }

    @SuppressWarnings("unchecked")
    private void drainPendingDrainingMessages() {
      while (true) {
        Object msg = null; // Can be ByteString or ReqT
        boolean isMutated = false;
        boolean triggerHalfClose = false;

        synchronized (streamLock) {
          if (isCancelledOrAborted()) {
            pendingUpstreamBodyMessages.clear();
            pendingRequestBodyMessages.clear();
            closePendingDrainingMessages();
            return;
          }
          if (!pendingUpstreamBodyMessages.isEmpty() && isUpstreamReady()) {
            msg = pendingUpstreamBodyMessages.poll();
            isMutated = true;
            if (pendingUpstreamBodyMessages.isEmpty() && pendingUpstreamHalfClose.get()) {
              triggerHalfClose = requestSideClosed.compareAndSet(false, true);
              pendingUpstreamHalfClose.set(false);
              pendingRequestBodyMessages.clear();
              closePendingDrainingMessages();
              outboundPassThroughMode.set(true);
            }
          } else if (pendingUpstreamBodyMessages.isEmpty() && pendingUpstreamHalfClose.get()) {
            triggerHalfClose = requestSideClosed.compareAndSet(false, true);
            pendingUpstreamHalfClose.set(false);
            pendingRequestBodyMessages.clear();
            closePendingDrainingMessages();
            outboundPassThroughMode.set(true);
          } else if (pendingUpstreamBodyMessages.isEmpty()
              && !pendingRequestBodyMessages.isEmpty() && isUpstreamReady()) {
            msg = pendingRequestBodyMessages.poll();
            isMutated = true;
          } else if (pendingUpstreamBodyMessages.isEmpty()
              && pendingRequestBodyMessages.isEmpty()
              && !pendingDrainingMessages.isEmpty() && isUpstreamReady()) {
            msg = pendingDrainingMessages.poll();
            isMutated = false;
          }

          if (msg == null && !triggerHalfClose) {
            if (pendingUpstreamBodyMessages.isEmpty()
                && pendingRequestBodyMessages.isEmpty()
                && pendingDrainingMessages.isEmpty()) {
              if (appHalfClosed.get()) {
                triggerHalfClose = requestSideClosed.compareAndSet(false, true);
              }
              outboundPassThroughMode.set(true);
            }
          }
        }

        if (msg != null) {
          if (isMutated) {
            proceedWithSendMessage((ReqT) new KnownLengthInputStream((ByteString) msg));
          } else {
            proceedWithSendMessage((ReqT) msg);
          }
        }

        if (triggerHalfClose) {
          proceedWithHalfClose();
          break;
        }

        if (msg == null) {
          break;
        }
      }
    }

    private boolean handleRequestDrainComplete() {
      boolean unexpected = false;
      synchronized (streamLock) {
        if (!requestDraining.get()) {
          unexpected = true;
        } else {
          requestDrainComplete.set(true);
          requestDraining.set(false);
          // The drain replaces the request_headers response, if one was still outstanding.
          advancePhase(requestPhase, RequestPhase.HEADERS_RECEIVED);
        }
      }
      if (unexpected) {
        internalOnError(Status.UNAVAILABLE
            .withDescription("Received unexpected request drain_complete from external processor")
            .asRuntimeException());
        return false;
      }
      activateCall();
      drainPendingDrainingMessages();
      if (wrappedListener != null) {
        wrappedListener.onReadyNotify();
      }
      return true;
    }

    private boolean handleResponseDrainComplete() {
      if (!responseDraining.get()) {
        internalOnError(Status.UNAVAILABLE
            .withDescription("Received unexpected response drain_complete from external processor")
            .asRuntimeException());
        return false;
      }
      wrappedListener.unblockAfterResponseDrain();
      return true;
    }

    private void handleFailOpen(DataPlaneListener<RespT> listener) {
      if (!activateCall()) {
        drainPendingRequests();
      }
      listener.unblockAfterStreamComplete();
      closeExtProcStream();
    }

    private void checkEndOfStream(ProcessingResponse response) {
      boolean terminal = false;
      if (response.hasResponseTrailers()) {
        terminal = true;
      } else if (response.hasResponseHeaders() && wrappedListener.isTrailersOnly()) {
        terminal = true;
      }

      if (terminal) {
        wrappedListener.unblockAfterStreamComplete();
        closeExtProcStream();
      }
    }

    long getServerHeadersStartNanos() {
      return serverHeadersStartNanos;
    }

    void setServerHeadersStartNanos(long serverHeadersStartNanos) {
      this.serverHeadersStartNanos = serverHeadersStartNanos;
    }

    long getServerTrailersStartNanos() {
      return serverTrailersStartNanos;
    }

    void setServerTrailersStartNanos(long serverTrailersStartNanos) {
      this.serverTrailersStartNanos = serverTrailersStartNanos;
    }

    AtomicReference<ExtProcStreamState> getExtProcStreamState() {
      return extProcStreamState;
    }

    ProcessingMode getCurrentProcessingMode() {
      return currentProcessingMode;
    }

    ExternalProcessorFilterConfig getConfig() {
      return config;
    }

    Context getCallContext() {
      return callContext;
    }

    ScheduledExecutorService getScheduler() {
      return scheduler;
    }

    AtomicBoolean getIsProcessingTrailers() {
      return isProcessingTrailers;
    }
  }

  private static class DataPlaneListener<RespT> extends SimpleForwardingClientCallListener<RespT> {
    private final DataPlaneClientCall<?, RespT> dataPlaneClientCall;
    // Path 3: Upstream response bodies queued because upstream to sidestream window is not
    // available, ext_proc response draining is active, or response headers are not yet delivered
    // to the application when bodies are forwarded directly.
    private final Queue<RespT> savedMessages = new ConcurrentLinkedQueue<>();
    private boolean inboundPassThrough = false;
    @Nullable private volatile Metadata savedHeaders;
    @Nullable private volatile Metadata savedTrailers;
    @Nullable private volatile Status savedStatus;
    private final AtomicBoolean terminationTriggered = new AtomicBoolean(false);
    private final AtomicBoolean responseHeadersSent = new AtomicBoolean(false);
    private final AtomicBoolean trailersOnly = new AtomicBoolean(false);

    protected DataPlaneListener(
        ClientCall.Listener<RespT> delegate,
        DataPlaneClientCall<?, RespT> dataPlaneClientCall) {
      super(delegate);
      this.dataPlaneClientCall = dataPlaneClientCall;
    }

    boolean isTrailersOnly() {
      return trailersOnly.get();
    }

    Metadata getSavedHeaders() {
      return savedHeaders;
    }

    Metadata getSavedTrailers() {
      return savedTrailers;
    }

    void setImmediateResponse(Status status, Metadata trailers) {
      this.savedStatus = status;
      this.savedTrailers = trailers;
    }

    @Override
    public void onReady() {
      dataPlaneClientCall.onReady();
    }

    @Override
    public void onHeaders(Metadata headers) {
      if (dataPlaneClientCall.dataPlaneCallState.get() == DataPlaneCallState.CLOSED) {
        return;
      }
      dataPlaneClientCall.setServerHeadersStartNanos(System.nanoTime());
      responseHeadersSent.set(true);
      boolean sendResponseHeaders =
          dataPlaneClientCall.getCurrentProcessingMode().getResponseHeaderMode()
              == ProcessingMode.HeaderSendMode.SEND
          || dataPlaneClientCall.getCurrentProcessingMode().getResponseHeaderMode()
              == ProcessingMode.HeaderSendMode.DEFAULT;


      if (dataPlaneClientCall.responseDrainComplete.get()
          || dataPlaneClientCall.getExtProcStreamState().get().isCompleted()
          || !sendResponseHeaders) {
        proceedWithHeaders(headers);
        return;
      }

      if (dataPlaneClientCall.responseDraining.get()) {
        this.savedHeaders = headers;
        return;
      }

      this.savedHeaders = headers;
      dataPlaneClientCall.sendToExtProc(ProcessingRequest.newBuilder()
          .setResponseHeaders(HttpHeaders.newBuilder()
              .setHeaders(
                  toHeaderMap(headers, dataPlaneClientCall.getConfig().getForwardRulesConfig()))
              .build())
          .build());

      if (dataPlaneClientCall.getConfig().getObservabilityMode()) {
        proceedWithHeaders();
      }
    }

    @SuppressWarnings("unchecked")
    @GuardedBy("dataPlaneClientCall.streamLock")
    private void bufferSavedMessage(RespT message) {
      if (message instanceof InputStream) {
        try {
          ByteString copiedBody = ByteString.readFrom((InputStream) message);
          savedMessages.add((RespT) new KnownLengthInputStream(copiedBody));
        } catch (IOException e) {
          dataPlaneClientCall.cancelDownstream(
              "Failed to copy inbound message for buffering", e);
        }
      } else {
        savedMessages.add(message);
      }
    }

    @SuppressWarnings("unchecked")
    @Override
    public void onMessage(RespT message) {
      if (dataPlaneClientCall.dataPlaneCallState.get() == DataPlaneCallState.CLOSED) {
        if (message instanceof InputStream) {
          GrpcUtil.closeQuietly((InputStream) message);
        }
        return;
      }
      synchronized (dataPlaneClientCall.streamLock) {
        if (inboundPassThrough) {
          dataPlaneClientCall.getCallContext().run(() -> delegate().onMessage(message));
          return;
        }

        boolean sendBodyToExtProc =
            dataPlaneClientCall.getCurrentProcessingMode().getResponseBodyMode()
                == ProcessingMode.BodySendMode.GRPC
            && !dataPlaneClientCall.responseDrainComplete.get()
            && !dataPlaneClientCall.getExtProcStreamState().get().isCompleted();

        if (!sendBodyToExtProc) {
          if (savedHeaders != null) {
            bufferSavedMessage(message);
          } else {
            dataPlaneClientCall.getCallContext().run(() -> delegate().onMessage(message));
          }
          return;
        }

        if (dataPlaneClientCall.responseDraining.get()) {
          bufferSavedMessage(message);
          return;
        }

        try {
          ByteString bodyByteString = ByteString.readFrom((InputStream) message);
          // TODO: Consider having separate classes handling normal mode and observability mode
          if (dataPlaneClientCall.getConfig().getObservabilityMode()) {
            // Deliver (or buffer) for the app before copying to ext_proc: an ext_proc failure
            // reported inline during the send may close the call, after which no further
            // messages may be delivered.
            if (savedHeaders != null) {
              savedMessages.add((RespT) new KnownLengthInputStream(bodyByteString));
            } else {
              dataPlaneClientCall.getCallContext().run(
                  () -> delegate().onMessage((RespT) bodyByteString.newInput()));
            }
            sendResponseBodyToExtProc(bodyByteString, false);
          } else {
            if (dataPlaneClientCall.upstreamToSidestreamWindow <= 0 || !savedMessages.isEmpty()) {
              savedMessages.add((RespT) new KnownLengthInputStream(bodyByteString));
            } else {
              dataPlaneClientCall.upstreamToSidestreamWindow -= bodyByteString.size();
              sendResponseBodyToExtProc(bodyByteString, false);
            }
            dataPlaneClientCall.drainPendingRequests();
          }
        } catch (IOException e) {
          dataPlaneClientCall.cancelDownstream("Failed to read server response", e);
        }
      }
    }

    void drainSavedMessages() {
      synchronized (dataPlaneClientCall.streamLock) {
        if (dataPlaneClientCall.getConfig().getObservabilityMode()
            || dataPlaneClientCall.getCurrentProcessingMode().getResponseBodyMode()
                != ProcessingMode.BodySendMode.GRPC) {
          return;
        }
        while (dataPlaneClientCall.isResponseSidecarReady()
            && dataPlaneClientCall.upstreamToSidestreamWindow > 0
            && !savedMessages.isEmpty()) {
          RespT msg = savedMessages.poll();
          if (msg != null) {
            try {
              ByteString bodyByteString = ByteString.readFrom((InputStream) msg);
              dataPlaneClientCall.upstreamToSidestreamWindow -= bodyByteString.size();
              sendResponseBodyToExtProc(bodyByteString, false);
            } catch (IOException e) {
              dataPlaneClientCall.cancelDownstream("Failed to read buffered response body", e);
            }
          }
        }
        dataPlaneClientCall.drainPendingRequests();
      }
    }

    @Override
    public void onClose(Status status, Metadata trailers) {
      if (dataPlaneClientCall.dataPlaneCallState.get() == DataPlaneCallState.CLOSED) {
        // The caller was already closed, e.g. directly on an ext_proc fail-closed failure. This
        // is typically the upstream close resulting from cancelling the call.
        return;
      }
      dataPlaneClientCall.setServerTrailersStartNanos(System.nanoTime());
      if (dataPlaneClientCall.getExtProcStreamState().get().isCompleted()) {
        // The ext_proc stream is done, so the close is no longer gated on it. Genuine ext_proc
        // failures have already closed the caller if failing closed (handled by the early return
        // above), so a failed stream here means fail-open or an application-initiated cancel;
        // either way, deliver the upstream close unchanged.
        if (markDataPlaneCallClosed(dataPlaneClientCall.dataPlaneCallState)) {
          proceedWithClose(status, trailers);
        }
        return;
      }

      if (this.savedStatus == null) {
        this.savedStatus = status;
        this.savedTrailers = trailers;
      }

      // If we are still waiting for the external processor to validate response headers,
      // buffer the close status/trailers and defer the close until headers are processed.
      if (savedHeaders != null) {
        return;
      }

      if (dataPlaneClientCall.responseDraining.get()) {
        return;
      }

      if (!responseHeadersSent.get()) {
        trailersOnly.set(true);
      }

      triggerCloseHandshake();
    }

    void onReadyNotify() {
      if (dataPlaneClientCall.dataPlaneCallState.get() == DataPlaneCallState.CLOSED) {
        return;
      }
      if (dataPlaneClientCall.isReady()) {
        dataPlaneClientCall.getCallContext().run(() -> delegate().onReady());
      }
    }

    void proceedWithHeaders() {
      Metadata headersToDeliver = savedHeaders;
      if (headersToDeliver != null) {
        proceedWithHeaders(headersToDeliver);
        boolean isDraining;
        boolean isDirectPassThrough;
        boolean flushSavedDirectly;
        synchronized (dataPlaneClientCall.streamLock) {
          savedHeaders = null;
          isDraining = dataPlaneClientCall.responseDraining.get();
          isDirectPassThrough = dataPlaneClientCall.responseDrainComplete.get()
              || dataPlaneClientCall.getExtProcStreamState().get().isCompleted();
          flushSavedDirectly =
              dataPlaneClientCall.getCurrentProcessingMode().getResponseBodyMode()
                  != ProcessingMode.BodySendMode.GRPC
              || dataPlaneClientCall.getConfig().getObservabilityMode();
        }
        if (!isDraining) {
          if (isDirectPassThrough) {
            dataPlaneClientCall.drainPendingMutatedResponseBodiesDirect(this);
            proceedWithSavedMessages();
          } else {
            dataPlaneClientCall.drainPendingMutatedResponseBodies(
                /* decrementPendingRequests= */ false);
            if (flushSavedDirectly) {
              synchronized (dataPlaneClientCall.streamLock) {
                RespT msg;
                while ((msg = savedMessages.poll()) != null) {
                  final RespT finalMsg = msg;
                  dataPlaneClientCall.getCallContext().run(() -> delegate().onMessage(finalMsg));
                }
              }
            } else if (!savedMessages.isEmpty()) {
              drainSavedMessages();
            }
          }
        }
        onReadyNotify();
        if (savedStatus != null && !dataPlaneClientCall.responseDraining.get()) {
          triggerCloseHandshake();
        }
      }
    }

    private void proceedWithHeaders(Metadata headers) {
      if (dataPlaneClientCall.getServerHeadersStartNanos() > 0) {
        long durationNanos = System.nanoTime() - dataPlaneClientCall.getServerHeadersStartNanos();
        dataPlaneClientCall.recordDuration(serverHeadersDuration, durationNanos);
        dataPlaneClientCall.setServerHeadersStartNanos(0);
      }
      dataPlaneClientCall.getCallContext().run(() -> delegate().onHeaders(headers));
    }

    /** Delivers the buffered server close, if any, unless the caller was already closed. */
    void proceedWithClose() {
      if (savedStatus != null) {
        if (markDataPlaneCallClosed(dataPlaneClientCall.dataPlaneCallState)) {
          proceedWithClose(savedStatus, savedTrailers);
        }
        savedStatus = null;
        savedTrailers = null;
      }
    }

    private void proceedWithClose(Status status, Metadata trailers) {
      if (dataPlaneClientCall.getServerTrailersStartNanos() > 0) {
        long durationNanos = System.nanoTime() - dataPlaneClientCall.getServerTrailersStartNanos();
        dataPlaneClientCall.recordDuration(serverTrailersDuration, durationNanos);
        dataPlaneClientCall.setServerTrailersStartNanos(0);
      }
      dataPlaneClientCall.getCallContext().run(() -> delegate().onClose(status, trailers));
    }

    void failWithError(Status errorStatus) {
      synchronized (dataPlaneClientCall.streamLock) {
        savedHeaders = null;
        dataPlaneClientCall.pendingMutatedResponseBodies.clear();
        RespT msg;
        while ((msg = savedMessages.poll()) != null) {
          if (msg instanceof InputStream) {
            GrpcUtil.closeQuietly((InputStream) msg);
          }
        }
      }
      if (markDataPlaneCallClosed(dataPlaneClientCall.dataPlaneCallState)) {
        proceedWithClose(errorStatus, new Metadata());
      }
      savedStatus = null;
      savedTrailers = null;
    }

    @SuppressWarnings("unchecked")
    void onExternalBody(ByteString body) {
      // If needed, downstream reading can be made more optimal by creating a wrapped
      // Inputstream wraps the underlying bytestring and that implements HasByteBuffer,
      // Detachable, KnownLength
      dataPlaneClientCall.getCallContext().run(
          () -> delegate().onMessage((RespT) body.newInput()));
    }

    void unblockAfterStreamComplete() {
      proceedWithHeaders();
      // 1. Drain mutated responses first
      dataPlaneClientCall.drainPendingMutatedResponseBodiesDirect(this);
      // 2. Drain raw responses
      proceedWithSavedMessages();
      dataPlaneClientCall.responseDraining.set(false);
      // 3. Drain outbound requests
      dataPlaneClientCall.drainPendingDrainingMessages();
      dataPlaneClientCall.requestDraining.set(false);
      onReadyNotify();
      proceedWithClose();
    }

    void closeAfterImmediateResponse() {
      synchronized (dataPlaneClientCall.streamLock) {
        savedHeaders = null;
        dataPlaneClientCall.pendingMutatedResponseBodies.clear();
        RespT msg;
        while ((msg = savedMessages.poll()) != null) {
          if (msg instanceof InputStream) {
            GrpcUtil.closeQuietly((InputStream) msg);
          }
        }
      }
      proceedWithClose();
    }

    void unblockAfterResponseDrain() {
      Metadata headersToDeliver = null;
      synchronized (dataPlaneClientCall.streamLock) {
        if (!dataPlaneClientCall.responseDraining.get()) {
          return;
        }
        headersToDeliver = savedHeaders;
      }
      if (headersToDeliver != null) {
        proceedWithHeaders(headersToDeliver);
      }
      synchronized (dataPlaneClientCall.streamLock) {
        // The drain replaces the response_headers response, if one was still outstanding.
        DataPlaneClientCall.advancePhase(
            dataPlaneClientCall.responsePhase, ResponsePhase.HEADERS_RECEIVED);
        savedHeaders = null;
      }
      // TODO: Respect remaining downstream request() credit when draining and unblocking after
      // response drain; if ext_proc is not 1:1 on responses before draining, flushing all queued
      // messages unconditionally can over-deliver on splits/injections and stall on drops when
      // upstream is not asked for a replacement message.
      dataPlaneClientCall.drainPendingMutatedResponseBodiesDirect(this);
      synchronized (dataPlaneClientCall.streamLock) {
        proceedWithSavedMessages();
        dataPlaneClientCall.responseDrainComplete.set(true);
        dataPlaneClientCall.responseDraining.set(false);
      }
      dataPlaneClientCall.drainPendingRequests();
      if (savedStatus != null) {
        triggerCloseHandshake();
      }
    }

    private void proceedWithSavedMessages() {
      synchronized (dataPlaneClientCall.streamLock) {
        RespT msg;
        while ((msg = savedMessages.poll()) != null) {
          final RespT finalMsg = msg;
          dataPlaneClientCall.getCallContext().run(() -> delegate().onMessage(finalMsg));
        }
        inboundPassThrough = true;
      }
    }

    private void triggerCloseHandshake() {
      if (dataPlaneClientCall.getExtProcStreamState().get().isCompleted()
          || !terminationTriggered.compareAndSet(false, true)) {
        return;
      }

      boolean closeNow = dataPlaneClientCall.getConfig().getObservabilityMode();

      if (dataPlaneClientCall.responseDrainComplete.get()) {
        closeNow = true;
      } else {
        boolean sendResponseHeaders =
            dataPlaneClientCall.getCurrentProcessingMode().getResponseHeaderMode()
                == ProcessingMode.HeaderSendMode.SEND
            || dataPlaneClientCall.getCurrentProcessingMode().getResponseHeaderMode()
                == ProcessingMode.HeaderSendMode.DEFAULT;

        boolean sendResponseTrailers =
            dataPlaneClientCall.getCurrentProcessingMode().getResponseTrailerMode()
                == ProcessingMode.HeaderSendMode.SEND;

        if (trailersOnly.get()) {
          if (sendResponseHeaders) {
            dataPlaneClientCall.responseTrailersSent.set(true);
            dataPlaneClientCall.sendToExtProc(ProcessingRequest.newBuilder()
                .setResponseHeaders(HttpHeaders.newBuilder()
                    .setHeaders(
                        toHeaderMap(
                            savedTrailers,
                            dataPlaneClientCall.getConfig().getForwardRulesConfig()))
                    .setEndOfStream(true)
                    .build())
                .build());
          } else {
            closeNow = true;
          }
        } else if (sendResponseTrailers) {
          dataPlaneClientCall.getIsProcessingTrailers().set(true);
          dataPlaneClientCall.responseTrailersSent.set(true);
          dataPlaneClientCall.sendToExtProc(ProcessingRequest.newBuilder()
              .setResponseTrailers(HttpTrailers.newBuilder()
                  .setTrailers(
                      toHeaderMap(
                          savedTrailers,
                          dataPlaneClientCall.getConfig().getForwardRulesConfig()))
                  .build())
              .build());
        } else {
          closeNow = true;
        }
      }

      if (closeNow) {
        proceedWithClose();
        if (dataPlaneClientCall.getConfig().getObservabilityMode()) {
          @SuppressWarnings("unused")
          ScheduledFuture<?> unused = dataPlaneClientCall.getScheduler().schedule(
              dataPlaneClientCall::closeExtProcStream,
              dataPlaneClientCall.getConfig().getDeferredCloseTimeoutNanos(),
              TimeUnit.NANOSECONDS);
        } else {
          dataPlaneClientCall.closeExtProcStream();
        }
      }
    }

    @GuardedBy("dataPlaneClientCall.streamLock")
    private void sendResponseBodyToExtProc(
        @Nullable ByteString bodyByteString, boolean endOfStream) {
      if (dataPlaneClientCall.getExtProcStreamState().get().isCompleted()
          || dataPlaneClientCall.getCurrentProcessingMode().getResponseBodyMode()
              != ProcessingMode.BodySendMode.GRPC) {
        return;
      }

      HttpBody.Builder bodyBuilder =
          HttpBody.newBuilder();
      if (bodyByteString != null) {
        bodyBuilder.setBody(bodyByteString);
      }
      bodyBuilder.setEndOfStream(endOfStream);

      dataPlaneClientCall.bodyMessageSentToExtProc.set(true);
      ProcessingRequest.Builder builder = ProcessingRequest.newBuilder()
          .setResponseBody(bodyBuilder.build());
      dataPlaneClientCall.mergeAccumulatedWindowUpdates(builder);
      dataPlaneClientCall.sendToExtProc(builder.build());
    }
  }
}
