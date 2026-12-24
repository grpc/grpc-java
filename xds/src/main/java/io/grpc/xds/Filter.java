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
import static com.google.common.base.Preconditions.checkState;

import com.google.auto.value.AutoValue;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.MoreObjects;
import com.google.protobuf.Message;
import io.grpc.ClientInterceptor;
import io.grpc.MetricRecorder;
import io.grpc.ServerInterceptor;
import io.grpc.xds.FilterRegistry.FilterLookup;
import io.grpc.xds.client.Bootstrapper.BootstrapInfo;
import io.grpc.xds.client.Bootstrapper.ServerInfo;
import java.io.Closeable;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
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

  /**
   * Per-build context passed to {@link Filter#buildClientInterceptor}. Filters must only call
   * {@link #requireRequestPayloadAccess()} or {@link #requireResponsePayloadAccess()} when
   * returning a non-null interceptor, and must not retain a reference to this context after the
   * build call returns.
   */
  final class ClientBuildContext {
    private final ScheduledExecutorService scheduler;
    @Nullable private final FilterLookup filterLookup;
    private boolean requiresRequestPayload;
    private boolean requiresResponsePayload;

    ClientBuildContext(ScheduledExecutorService scheduler, FilterLookup filterLookup) {
      this.scheduler = checkNotNull(scheduler, "scheduler");
      this.filterLookup = checkNotNull(filterLookup, "filterLookup");
    }

    private ClientBuildContext(ScheduledExecutorService scheduler) {
      this.scheduler = checkNotNull(scheduler, "scheduler");
      this.filterLookup = null;
    }

    @VisibleForTesting
    static ClientBuildContext forTesting(ScheduledExecutorService scheduler) {
      return new ClientBuildContext(scheduler);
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
        checkState(
            filterLookup != null, "No filter lookup configured for %s", cfg.filterStateKey());
        Filter filter = filterLookup.getOrCreate(cfg);
        ClientBuildContext childContext = new ClientBuildContext(scheduler, filterLookup);
        ClientInterceptor interceptor =
            filter.buildClientInterceptor(cfg.filterConfig, null, childContext);
        if (interceptor != null) {
          interceptors.add(interceptor);
          requiresRequestPayload |= childContext.requiresRequestPayload;
          requiresResponsePayload |= childContext.requiresResponsePayload;
        }
      }
      return FilterUtils.combineClientInterceptors(interceptors);
    }
  }

  /**
   * Per-build context passed to {@link Filter#buildServerInterceptor}. Filters must not retain a
   * reference to this context after the build call returns.
   */
  final class ServerBuildContext {
    private static final ServerBuildContext EMPTY = new ServerBuildContext();

    @Nullable private final FilterLookup filterLookup;

    private ServerBuildContext() {
      this.filterLookup = null;
    }

    ServerBuildContext(FilterLookup filterLookup) {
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
        checkState(
            filterLookup != null, "No filter lookup configured for %s", cfg.filterStateKey());
        Filter filter = filterLookup.getOrCreate(cfg);
        ServerInterceptor interceptor = filter.buildServerInterceptor(cfg.filterConfig, null, this);
        if (interceptor != null) {
          interceptors.add(interceptor);
        }
      }
      return FilterUtils.combineServerInterceptors(interceptors);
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
