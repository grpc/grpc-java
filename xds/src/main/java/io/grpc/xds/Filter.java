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


import com.github.udpa.udpa.type.v1.TypedStruct;
import com.google.auto.value.AutoValue;
import com.google.common.base.MoreObjects;
import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import io.grpc.ClientInterceptor;
import io.grpc.MetricRecorder;
import io.grpc.ServerInterceptor;
import io.grpc.xds.client.Bootstrapper.BootstrapInfo;
import io.grpc.xds.client.Bootstrapper.ServerInfo;
import java.io.Closeable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;
import java.util.function.Function;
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

    /**
     * Transitive filter configs this config runs as nested filters (including configs nested inside
     * child composite filters). Each needs an instance, shared by
     * {@link NamedFilterConfig#filterStateKey()} with every other config that declares the same
     * name and type.
     */
    default List<NamedFilterConfig> nestedFilterConfigs() {
      return Collections.emptyList();
    }
  }

  @Nullable
  static FilterConfig lookupOverride(
      String name,
      @Nullable VirtualHost vhost,
      @Nullable VirtualHost.Route route,
      @Nullable VirtualHost.Route.RouteAction.ClusterWeight weight) {
    FilterConfig override = weight != null ? weight.filterConfigOverrides().get(name) : null;
    if (override == null && route != null) {
      override = route.filterConfigOverrides().get(name);
    }
    return override != null || vhost == null ? override : vhost.filterConfigOverrides().get(name);
  }

  /** Result of unwrapping a UDPA or xDS {@code TypedStruct} envelope, if present. */
  static final class UnpackedFilterConfig {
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
   * Collects every filter config that needs an instance: the HCM's top-level configs, their nested
   * configs, and the nested configs of any matching per-vhost, per-route, or per-cluster-weight
   * override.
   *
   * @param includeWeightedClusters whether per-cluster-weight overrides can apply. False on the
   *     server, which does not route to clusters and so never applies them.
   */
  static List<NamedFilterConfig> collectAllFilterConfigs(
      @Nullable List<NamedFilterConfig> hcmConfigs, @Nullable List<VirtualHost> vhosts,
      boolean includeWeightedClusters) {
    List<NamedFilterConfig> result = new ArrayList<>();
    if (hcmConfigs == null) {
      return result;
    }
    Map<String, Class<? extends FilterConfig>> hcmConfigTypes = new HashMap<>();
    for (NamedFilterConfig top : hcmConfigs) {
      result.add(top);
      result.addAll(top.filterConfig.nestedFilterConfigs());
      hcmConfigTypes.put(top.name, top.filterConfig.getClass());
    }
    if (vhosts != null) {
      Consumer<Map<String, FilterConfig>> collectOverrides = overrides -> {
        for (Map.Entry<String, FilterConfig> entry : overrides.entrySet()) {
          FilterConfig override = entry.getValue();
          if (hcmConfigTypes.get(entry.getKey()) == override.getClass()) {
            result.addAll(override.nestedFilterConfigs());
          }
        }
      };
      for (VirtualHost vhost : vhosts) {
        collectOverrides.accept(vhost.filterConfigOverrides());
        for (VirtualHost.Route route : vhost.routes()) {
          collectOverrides.accept(route.filterConfigOverrides());
          if (includeWeightedClusters
              && route.routeAction() != null && route.routeAction().weightedClusters() != null) {
            for (VirtualHost.Route.RouteAction.ClusterWeight weight
                : route.routeAction().weightedClusters()) {
              collectOverrides.accept(weight.filterConfigOverrides());
            }
          }
        }
      }
    }
    return result;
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
     *   <li>Filter name+typeUrl anywhere in the HttpConnectionManager (HCM) filter configs.</li>
     * </ol>
     *
     * <p>For xDS-enabled gRPC servers, new filter instances are created per combination of:
     * <ol>
     *   <li>Server instance,</li>
     *   <li>FilterChain name,</li>
     *   <li>Filter name+typeUrl anywhere in the FilterChain's HCM filter configs.</li>
     * </ol>
     *
     * <p>"Anywhere" covers the HCM's http_filters as well as the filters nested in them (see
     * {@link FilterConfig#nestedFilterConfigs()}), including ones declared only by per-route
     * typed_per_filter_config overrides delivered via RDS.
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

  /** Uses the FilterConfigs produced above to produce an HTTP filter interceptor for clients. */
  @Nullable
  default ClientInterceptor buildClientInterceptor(
      FilterConfig config, @Nullable FilterConfig overrideConfig,
      ScheduledExecutorService scheduler) {
    return null;
  }

  /** Uses the FilterConfigs produced above to produce an HTTP filter interceptor for the server. */
  @Nullable
  default ServerInterceptor buildServerInterceptor(
      FilterConfig config, @Nullable FilterConfig overrideConfig) {
    return null;
  }

  /**
   * Returns true if this filter requires access to the request message payloads for the given
   * configuration.
   */
  default boolean requiresRequestPayloadAccess(
      FilterConfig config, @Nullable FilterConfig overrideConfig) {
    return false;
  }

  /**
   * Returns true if this filter requires access to the response message payloads for the given
   * configuration.
   */
  default boolean requiresResponsePayloadAccess(
      FilterConfig config, @Nullable FilterConfig overrideConfig) {
    return false;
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
     * The maximum value {@link #recursionDepth} may reach, imposed by gRFC A103 to avoid stack
     * overflows while parsing HTTP filter configs.
     *
     * <p>The depth is a single budget shared by every filter that nests other filters' configs,
     * so the bound on it lives here rather than in any one filter. A filter that parses another
     * filter's config must reject a context that has already reached this depth, and must pass
     * its child a context with the depth incremented.
     */
    static final int MAX_RECURSION_DEPTH = 8;

    abstract BootstrapInfo bootstrapInfo();

    abstract ServerInfo serverInfo();

    /**
     * How many enclosing filter configs this config is nested inside. Zero for a filter config
     * parsed directly from a listener or a route; incremented by filters that parse other filters'
     * configs, so that they can bound recursion at {@link #MAX_RECURSION_DEPTH}.
     */
    abstract int recursionDepth();

    /**
     * Registry used by filters that parse nested filter configs (such as {@link CompositeFilter})
     * to resolve child {@link Provider}s. Populated by {@link XdsListenerResource} and
     * {@link XdsRouteConfigureResource}; {@code null} when not supplied by the caller.
     */
    @Nullable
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

      abstract Builder filterRegistry(@Nullable FilterRegistry filterRegistry);

      abstract FilterConfigParseContext build();
    }
  }

  /** Context containing naming and metrics reporting objects for a filter instance. */
  @AutoValue
  abstract static class FilterContext {
    abstract String filterName();

    abstract MetricRecorder metricsRecorder();

    /**
     * Looks up the shared instance of a config from {@link FilterConfig#nestedFilterConfigs}.
     * Only for filters that run other filters; only valid inside {@code build*Interceptor} and
     * {@code requires*PayloadAccess}; null when the instance was not created by the xDS
     * resolver/server.
     */
    @Nullable
    abstract Function<NamedFilterConfig, Filter> filterLookup();

    static FilterContext create(String filterName, MetricRecorder metricsRecorder) {
      return create(filterName, metricsRecorder, null);
    }

    static FilterContext create(String filterName, MetricRecorder metricsRecorder,
        @Nullable Function<NamedFilterConfig, Filter> filterLookup) {
      return new AutoValue_Filter_FilterContext(filterName, metricsRecorder, filterLookup);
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
