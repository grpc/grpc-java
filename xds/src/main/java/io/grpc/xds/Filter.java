/*
 * Copyright 2021 The gRPC Authors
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

import com.github.udpa.udpa.type.v1.TypedStruct;
import com.google.auto.value.AutoValue;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.MoreObjects;
import com.google.common.collect.ImmutableList;
import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientInterceptors;
import io.grpc.InternalServerInterceptors;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.MetricRecorder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.xds.client.Bootstrapper.BootstrapInfo;
import io.grpc.xds.client.Bootstrapper.ServerInfo;
import java.io.Closeable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.annotation.Nullable;

/**
 * Defines the parsing functionality of an HTTP filter.
 *
 * <p>A Filter may optionally implement either {@link Filter#buildClientInterceptor} or
 * {@link Filter#buildServerInterceptor} or both, and return true from corresponding
 * {@link Provider#isClientFilter()}, {@link Provider#isServerFilter()} to indicate that the filter
 * is capable of working on the client side or server side or both, respectively.
 */
interface Filter extends Closeable {

  /** Represents an opaque data structure holding configuration for a filter. */
  interface FilterConfig {
    String typeUrl();
  }

  /** Result of unwrapping a UDPA or xDS {@code TypedStruct} envelope, if present. */
  final class UnpackedFilterConfig {
    final String typeUrl;
    final Message rawConfig;

    UnpackedFilterConfig(String typeUrl, Message rawConfig) {
      this.typeUrl = typeUrl;
      this.rawConfig = rawConfig;
    }
  }

  /**
   * Unwraps a {@code udpa.type.v1.TypedStruct} or {@code xds.type.v3.TypedStruct} {@link Any} into
   * its inner type URL and {@link com.google.protobuf.Struct} value; returns {@code any} as-is
   * otherwise.
   */
  static UnpackedFilterConfig unpackTypedStruct(Any any) throws InvalidProtocolBufferException {
    String typeUrl = any.getTypeUrl();
    if ("type.googleapis.com/udpa.type.v1.TypedStruct".equals(typeUrl)) {
      TypedStruct typedStruct = any.unpack(TypedStruct.class);
      return new UnpackedFilterConfig(typedStruct.getTypeUrl(), typedStruct.getValue());
    }
    if ("type.googleapis.com/xds.type.v3.TypedStruct".equals(typeUrl)) {
      com.github.xds.type.v3.TypedStruct typedStruct =
          any.unpack(com.github.xds.type.v3.TypedStruct.class);
      return new UnpackedFilterConfig(typedStruct.getTypeUrl(), typedStruct.getValue());
    }
    return new UnpackedFilterConfig(typeUrl, any);
  }

  /**
   * Removes and closes all filters in {@code activeFilters} whose key is not in {@code usedKeys}.
   */
  static void closeUnused(Map<String, Filter> activeFilters, Set<String> usedKeys) {
    Map<String, Filter> unused = new HashMap<>(activeFilters);
    unused.keySet().removeAll(usedKeys);
    activeFilters.keySet().retainAll(usedKeys);
    for (Filter filter : unused.values()) {
      try {
        filter.close();
      } catch (RuntimeException e) {
        Logger.getLogger(Filter.class.getName()).log(Level.WARNING, "Failed to close filter", e);
      }
    }
  }

  /**
   * Common interface for filter providers.
   */
  interface Provider {
    /**
     * The proto message types supported by this filter. A filter will be registered by each of its
     * supported message types.
     */
    String[] typeUrls();

    /**
     * Whether the filter can be installed on the client side.
     *
     * <p>Returns true if the filter implements {@link Filter#buildClientInterceptor}.
     */
    default boolean isClientFilter() {
      return false;
    }

    /**
     * Whether the filter can be installed into xDS-enabled servers.
     *
     * <p>Returns true if the filter implements {@link Filter#buildServerInterceptor}.
     */
    default boolean isServerFilter() {
      return false;
    }

    /**
     * Creates a new instance of the filter.
     *
     * <p>Returns a filter instance registered with the same typeUrls as the provider,
     * capable of working with the same FilterConfig type returned by provider's parse functions.
     *
     * <p>For xDS gRPC clients, new filter instances are created per combination of:
     * <ol>
     *   <li><code>XdsNameResolver</code> instance,</li>
     *   <li>Filter name+typeUrl in HttpConnectionManager (HCM) http_filters. Nested filters (e.g.,
     *       inside {@link CompositeFilter}) share the {@link NamedFilterConfig#filterStateKey()}
     *       namespace with top-level filters.</li>
     * </ol>
     *
     * <p>For xDS-enabled gRPC servers, new filter instances are created per combination of:
     * <ol>
     *   <li>Server instance,</li>
     *   <li>FilterChain name,</li>
     *   <li>Filter name+typeUrl in FilterChain's HCM.http_filters. Nested filters (e.g., inside
     *       {@link CompositeFilter}) share the {@link NamedFilterConfig#filterStateKey()} namespace
     *       with top-level filters.</li>
     * </ol>
     */
    Filter newInstance(FilterContext context);

    /**
     * Parses the top-level filter config from raw proto message. The message may be either a {@link
     * com.google.protobuf.Any} or a {@link com.google.protobuf.Struct}.
     */
    ConfigOrError<? extends FilterConfig> parseFilterConfig(
        Message rawProtoMessage, FilterConfigParseContext context);

    /**
     * Parses the per-filter override filter config from raw proto message. The message may be
     * either a {@link com.google.protobuf.Any} or a {@link com.google.protobuf.Struct}.
     */
    ConfigOrError<? extends FilterConfig> parseFilterConfigOverride(
        Message rawProtoMessage, FilterConfigParseContext context);
  }

  ClientInterceptor NOOP_CLIENT_INTERCEPTOR = new ClientInterceptor() {
    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
        MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
      return next.newCall(method, callOptions);
    }
  };

  ServerInterceptor NOOP_SERVER_INTERCEPTOR = new ServerInterceptor() {
    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
      return next.startCall(call, headers);
    }
  };

  /** Combines client interceptors into a single interceptor executing them in list order. */
  static ClientInterceptor combineClientInterceptors(List<ClientInterceptor> interceptors) {
    if (interceptors.isEmpty()) {
      return NOOP_CLIENT_INTERCEPTOR;
    }
    if (interceptors.size() == 1) {
      return interceptors.get(0);
    }
    final ImmutableList<ClientInterceptor> chain = ImmutableList.copyOf(interceptors);
    return new ClientInterceptor() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
          MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
        return ClientInterceptors.interceptForward(next, chain).newCall(method, callOptions);
      }
    };
  }

  /** Combines server interceptors into a single interceptor executing them in list order. */
  static ServerInterceptor combineServerInterceptors(List<ServerInterceptor> interceptors) {
    if (interceptors.isEmpty()) {
      return NOOP_SERVER_INTERCEPTOR;
    }
    if (interceptors.size() == 1) {
      return interceptors.get(0);
    }
    final ImmutableList<ServerInterceptor> chain = ImmutableList.copyOf(interceptors);
    return new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
          ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        for (int i = chain.size() - 1; i >= 0; i--) {
          next = InternalServerInterceptors.interceptCallHandlerCreate(chain.get(i), next);
        }
        return next.startCall(call, headers);
      }
    };
  }

  /**
   * Per-build context passed to {@link Filter#buildClientInterceptor}. Filters must only call
   * {@link #requireRequestPayloadAccess()} or {@link #requireResponsePayloadAccess()} when
   * returning a non-null interceptor, and must not retain a reference to this context after the
   * build call returns.
   */
  final class ClientBuildContext {
    private final ScheduledExecutorService scheduler;
    private final Function<NamedFilterConfig, Filter> filterLookup;
    private boolean requiresRequestPayload;
    private boolean requiresResponsePayload;

    ClientBuildContext(
        ScheduledExecutorService scheduler, Function<NamedFilterConfig, Filter> filterLookup) {
      this.scheduler = checkNotNull(scheduler, "scheduler");
      this.filterLookup = checkNotNull(filterLookup, "filterLookup");
    }

    @VisibleForTesting
    static ClientBuildContext forTesting(ScheduledExecutorService scheduler) {
      return new ClientBuildContext(scheduler, cfg -> {
        throw new IllegalStateException("No filter lookup configured for " + cfg.filterStateKey());
      });
    }

    ScheduledExecutorService scheduler() {
      return scheduler;
    }

    void requireRequestPayloadAccess() {
      requiresRequestPayload = true;
    }

    void requireResponsePayloadAccess() {
      requiresResponsePayload = true;
    }

    boolean requiresRequestPayloadAccess() {
      return requiresRequestPayload;
    }

    boolean requiresResponsePayloadAccess() {
      return requiresResponsePayload;
    }

    ClientInterceptor buildNestedInterceptorChain(List<NamedFilterConfig> nested) {
      checkNotNull(nested, "nested");
      List<ClientInterceptor> interceptors = new ArrayList<>(nested.size());
      for (NamedFilterConfig cfg : nested) {
        checkNotNull(cfg, "nested element");
        Filter filter = checkNotNull(
            filterLookup.apply(cfg), "No filter for %s", cfg.filterStateKey());
        ClientBuildContext childContext = new ClientBuildContext(scheduler, filterLookup);
        ClientInterceptor interceptor =
            filter.buildClientInterceptor(cfg.filterConfig, null, childContext);
        if (interceptor != null) {
          interceptors.add(interceptor);
          requiresRequestPayload |= childContext.requiresRequestPayload;
          requiresResponsePayload |= childContext.requiresResponsePayload;
        }
      }
      return combineClientInterceptors(interceptors);
    }
  }

  /**
   * Per-build context passed to {@link Filter#buildServerInterceptor}. Filters must not retain a
   * reference to this context after the build call returns.
   */
  final class ServerBuildContext {
    private static final ServerBuildContext EMPTY = new ServerBuildContext(cfg -> {
      throw new IllegalStateException("No filter lookup configured for " + cfg.filterStateKey());
    });

    private final Function<NamedFilterConfig, Filter> filterLookup;

    ServerBuildContext(Function<NamedFilterConfig, Filter> filterLookup) {
      this.filterLookup = checkNotNull(filterLookup, "filterLookup");
    }

    static ServerBuildContext empty() {
      return EMPTY;
    }

    ServerInterceptor buildNestedInterceptorChain(List<NamedFilterConfig> nested) {
      checkNotNull(nested, "nested");
      List<ServerInterceptor> interceptors = new ArrayList<>(nested.size());
      for (NamedFilterConfig cfg : nested) {
        checkNotNull(cfg, "nested element");
        Filter filter = checkNotNull(
            filterLookup.apply(cfg), "No filter for %s", cfg.filterStateKey());
        ServerInterceptor interceptor = filter.buildServerInterceptor(cfg.filterConfig, null, this);
        if (interceptor != null) {
          interceptors.add(interceptor);
        }
      }
      return combineServerInterceptors(interceptors);
    }
  }

  /** Uses the FilterConfigs produced above to produce an HTTP filter interceptor for clients. */
  @Nullable
  default ClientInterceptor buildClientInterceptor(
      FilterConfig config, @Nullable FilterConfig overrideConfig, ClientBuildContext context) {
    return null;
  }

  /** Uses the FilterConfigs produced above to produce an HTTP filter interceptor for the server. */
  @Nullable
  default ServerInterceptor buildServerInterceptor(
      FilterConfig config, @Nullable FilterConfig overrideConfig, ServerBuildContext context) {
    return null;
  }

  /**
   * Releases filter resources like shared resources and remote connections.
   *
   * <p>See {@link Provider#newInstance()} for details on filter instance creation.
   */
  @Override
  default void close() {}

  /** Context carrying dynamic metadata for a filter. */
  @AutoValue
  abstract static class FilterConfigParseContext {
    /**
     * Maximum recursion depth permitted when parsing nested HTTP filter configs, per gRFC A103.
     */
    static final int MAX_RECURSION_DEPTH = 8;

    abstract BootstrapInfo bootstrapInfo();

    abstract ServerInfo serverInfo();

    /**
     * Number of enclosing filter configs surrounding the config currently being parsed (0 at top
     * level).
     */
    abstract int recursionDepth();

    abstract FilterRegistry filterRegistry();

    abstract Builder toBuilder();

    static Builder builder() {
      return new AutoValue_Filter_FilterConfigParseContext.Builder().recursionDepth(0);
    }

    @AutoValue.Builder
    abstract static class Builder {
      abstract Builder bootstrapInfo(BootstrapInfo info);

      abstract Builder serverInfo(ServerInfo info);

      abstract Builder recursionDepth(int depth);

      abstract Builder filterRegistry(FilterRegistry filterRegistry);

      abstract FilterConfigParseContext build();
    }
  }

  /** Context containing naming and metrics reporting objects for a filter instance. */
  @AutoValue
  abstract static class FilterContext {
    abstract String filterName();

    abstract MetricRecorder metricsRecorder();

    static FilterContext create(String filterName, MetricRecorder metricsRecorder) {
      return new AutoValue_Filter_FilterContext(filterName, metricsRecorder);
    }
  }

  /** Filter config with instance name. */
  final class NamedFilterConfig {
    // filter instance name
    final String name;
    final FilterConfig filterConfig;

    NamedFilterConfig(String name, FilterConfig filterConfig) {
      this.name = name;
      this.filterConfig = filterConfig;
    }

    String filterStateKey() {
      return name + "_" + filterConfig.typeUrl();
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      NamedFilterConfig that = (NamedFilterConfig) o;
      return Objects.equals(name, that.name)
          && Objects.equals(filterConfig, that.filterConfig);
    }

    @Override
    public int hashCode() {
      return Objects.hash(name, filterConfig);
    }

    @Override
    public String toString() {
      return MoreObjects.toStringHelper(this)
          .add("name", name)
          .add("filterConfig", filterConfig)
          .toString();
    }
  }
}
