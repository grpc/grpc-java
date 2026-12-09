/*
 * Copyright 2026 The gRPC Authors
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

import com.github.xds.core.v3.TypedExtensionConfig;
import com.github.xds.type.matcher.v3.Matcher;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.MoreObjects;
import com.google.common.base.Preconditions;
import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.re2j.PatternSyntaxException;
import io.envoyproxy.envoy.extensions.common.matching.v3.ExtensionWithMatcher;
import io.envoyproxy.envoy.extensions.common.matching.v3.ExtensionWithMatcherPerRoute;
import io.envoyproxy.envoy.extensions.filters.common.matcher.action.v3.SkipFilter;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.ExecuteFilterAction;
import io.envoyproxy.envoy.type.v3.FractionalPercent;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusOr;
import io.grpc.internal.GrpcUtil;
import io.grpc.xds.internal.matcher.MatchContext;
import io.grpc.xds.internal.matcher.MatchResult;
import io.grpc.xds.internal.matcher.UnifiedMatcher;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.annotation.Nullable;

/**
 * The composite filter of gRFC A103: a matcher tree that selects which nested filters to run for
 * each RPC.
 *
 * <p>The composite holds no per-config state of its own. Nested filter instances are owned by the
 * same registry in the resolver or server that owns the top-level filters, keyed by filter name
 * and type. Filters with the same name and type share one instance, whether nested or top-level.
 * The config declares them through {@link FilterConfig#nestedFilterConfigs()} and the composite
 * obtains them through {@link FilterContext#filterLookup()} when building interceptors.
 */
final class CompositeFilter implements Filter {

  static final String TYPE_URL_EXTENSION_WITH_MATCHER =
      "type.googleapis.com/envoy.extensions.common.matching.v3.ExtensionWithMatcher";
  static final String TYPE_URL_EXTENSION_WITH_MATCHER_PER_ROUTE =
      "type.googleapis.com/envoy.extensions.common.matching.v3.ExtensionWithMatcherPerRoute";
  private static final String TYPE_URL_COMPOSITE =
      "type.googleapis.com/envoy.extensions.filters.http.composite.v3.Composite";
  private static final Logger logger = Logger.getLogger(CompositeFilter.class.getName());

  @Nullable
  private final Function<NamedFilterConfig, Filter> filterLookup;

  CompositeFilter(@Nullable Function<NamedFilterConfig, Filter> filterLookup) {
    this.filterLookup = filterLookup;
  }

  static final class Provider implements Filter.Provider {

    private final Function<String, Filter.Provider> registryLookup;

    Provider() {
      this(typeUrl -> FilterRegistry.getDefaultRegistry().get(typeUrl));
    }

    @VisibleForTesting
    Provider(Function<String, Filter.Provider> registryLookup) {
      this.registryLookup = Preconditions.checkNotNull(registryLookup, "registryLookup");
    }

    @Override
    public String[] typeUrls() {
      return new String[] {
          TYPE_URL_EXTENSION_WITH_MATCHER,
          TYPE_URL_EXTENSION_WITH_MATCHER_PER_ROUTE
      };
    }

    @Override
    public boolean isClientFilter() {
      return isSupported();
    }

    @Override
    public boolean isServerFilter() {
      return isSupported();
    }

    @Override
    public Filter newInstance(FilterContext context) {
      return new CompositeFilter(context.filterLookup());
    }

    @Override
    public ConfigOrError<CompositeFilterConfig> parseFilterConfig(
        Message rawProtoMessage, FilterConfigParseContext context) {
      ConfigOrError<ExtensionWithMatcher> unpacked =
          unpackConfigProto(rawProtoMessage, context, ExtensionWithMatcher.class);
      if (unpacked.errorDetail != null) {
        return ConfigOrError.fromError(unpacked.errorDetail);
      }
      ExtensionWithMatcher proto = unpacked.config;
      if (!proto.hasExtensionConfig() || !proto.getExtensionConfig().hasTypedConfig()) {
        return ConfigOrError.fromError(
            "ExtensionWithMatcher.extension_config must contain an empty Composite proto");
      }
      Filter.UnpackedFilterConfig extensionConfig;
      try {
        extensionConfig = Filter.unpackTypedStruct(proto.getExtensionConfig().getTypedConfig());
      } catch (InvalidProtocolBufferException e) {
        return ConfigOrError.fromError(
            "Invalid ExtensionWithMatcher.extension_config proto: " + e);
      }
      if (!TYPE_URL_COMPOSITE.equals(extensionConfig.typeUrl)) {
        return ConfigOrError.fromError(
            "ExtensionWithMatcher.extension_config must contain an empty Composite proto");
      }
      // A missing xds_matcher is permitted here and makes the filter a no-op passthrough; a
      // per-route override may still supply one. A present one must carry a matcher_list or
      // matcher_tree (A106). The deprecated `matcher` field is ignored, per A103.
      return parseMatcherConfig(proto.hasXdsMatcher() ? proto.getXdsMatcher() : null, context);
    }

    @Override
    public ConfigOrError<CompositeFilterConfig> parseFilterConfigOverride(
        Message rawProtoMessage, FilterConfigParseContext context) {
      ConfigOrError<ExtensionWithMatcherPerRoute> unpacked =
          unpackConfigProto(rawProtoMessage, context, ExtensionWithMatcherPerRoute.class);
      if (unpacked.errorDetail != null) {
        return ConfigOrError.fromError(unpacked.errorDetail);
      }
      if (!unpacked.config.hasXdsMatcher()) {
        return ConfigOrError.fromError("ExtensionWithMatcherPerRoute.xds_matcher must be set");
      }
      return parseMatcherConfig(unpacked.config.getXdsMatcher(), context);
    }

    private static <T extends Message> ConfigOrError<T> unpackConfigProto(
        Message rawProtoMessage, FilterConfigParseContext context, Class<T> clazz) {
      if (!(rawProtoMessage instanceof Any)) {
        return ConfigOrError.fromError(
            "Invalid message type: " + rawProtoMessage.getClass().getName());
      }
      if (context.recursionDepth() >= FilterConfigParseContext.MAX_RECURSION_DEPTH) {
        return ConfigOrError.fromError("Maximum recursion depth of "
            + FilterConfigParseContext.MAX_RECURSION_DEPTH + " exceeded");
      }
      Any any = (Any) rawProtoMessage;
      if (!any.is(clazz)) {
        return ConfigOrError.fromError(
            "Expected " + clazz.getSimpleName() + " but got: " + any.getTypeUrl());
      }
      try {
        return ConfigOrError.fromConfig(any.unpack(clazz));
      } catch (InvalidProtocolBufferException e) {
        return ConfigOrError.fromError("Invalid proto: " + e);
      }
    }

    private ConfigOrError<CompositeFilterConfig> parseMatcherConfig(
        @Nullable Matcher matcherProto, FilterConfigParseContext context) {
      if (matcherProto == null) {
        return ConfigOrError.fromConfig(
            new CompositeFilterConfig(/* matcher= */ null, /* matcherProto= */ null));
      }
      try {
        UnifiedMatcher<FilterDelegate> matcher = UnifiedMatcher.fromProto(
            matcherProto,
            /* allowKeepMatching= */ false,
            /* allowEmptyMatcher= */ false,
            action -> createFilterDelegate(action, context));
        return ConfigOrError.fromConfig(new CompositeFilterConfig(matcher, matcherProto));
      } catch (IllegalArgumentException | PatternSyntaxException e) {
        String detail = e.getMessage() != null ? e.getMessage() : e.toString();
        return ConfigOrError.fromError("Failed to create matcher: " + detail);
      }
    }

    private boolean isSupported() {
      return GrpcUtil.getFlag("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", false);
    }

    private FilterDelegate createFilterDelegate(
        TypedExtensionConfig config, FilterConfigParseContext context) {
      Any actionAny = config.getTypedConfig();
      if (actionAny.is(SkipFilter.class)) {
        try {
          SkipFilter unused = actionAny.unpack(SkipFilter.class);
        } catch (InvalidProtocolBufferException e) {
          throw new IllegalArgumentException("Could not parse SkipFilter action", e);
        }
        return FilterDelegate.SKIP;
      }
      if (!actionAny.is(ExecuteFilterAction.class)) {
        throw new IllegalArgumentException(
            "Expected ExecuteFilterAction or SkipFilter but got: " + actionAny.getTypeUrl());
      }
      ExecuteFilterAction executeAction;
      try {
        executeAction = actionAny.unpack(ExecuteFilterAction.class);
      } catch (InvalidProtocolBufferException e) {
        throw new IllegalArgumentException("Could not parse ExecuteFilterAction", e);
      }
      FractionalPercent samplePercent = null;
      if (executeAction.hasSamplePercent()) {
        if (!executeAction.getSamplePercent().hasDefaultValue()) {
          throw new IllegalArgumentException(
              "ExecuteFilterAction.sample_percent.default_value: field not set");
        }
        samplePercent = executeAction.getSamplePercent().getDefaultValue();
      }
      List<io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig> childConfigs;
      if (executeAction.hasFilterChain()) {
        childConfigs = executeAction.getFilterChain().getTypedConfigList();
      } else if (executeAction.hasTypedConfig()) {
        childConfigs = Collections.singletonList(executeAction.getTypedConfig());
      } else {
        throw new IllegalArgumentException(
            "ExecuteFilterAction must specify either typed_config or filter_chain");
      }
      Filter.FilterConfigParseContext childContext =
          context.toBuilder().recursionDepth(context.recursionDepth() + 1).build();
      List<NamedFilterConfig> configs = new ArrayList<>(childConfigs.size());
      Status clientUnsupportedError = null;
      Status serverUnsupportedError = null;
      for (io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig childFilterConfig
          : childConfigs) {
        Filter.UnpackedFilterConfig unpacked;
        try {
          unpacked = Filter.unpackTypedStruct(childFilterConfig.getTypedConfig());
        } catch (InvalidProtocolBufferException e) {
          throw new IllegalArgumentException("Failed to unpack TypedStruct", e);
        }
        String typeUrl = unpacked.typeUrl;
        Filter.Provider provider = registryLookup.apply(typeUrl);
        if (provider == null || (!provider.isClientFilter() && !provider.isServerFilter())) {
          throw new IllegalArgumentException("Action filter not found: " + typeUrl);
        }

        String childName = childFilterConfig.getName();
        String label = childName.isEmpty() ? typeUrl : childName;
        ConfigOrError<? extends FilterConfig> parsed =
            provider.parseFilterConfig(unpacked.rawConfig, childContext);
        if (parsed.errorDetail != null) {
          throw new IllegalArgumentException(
              "Failed to parse child filter [" + label + "]: " + parsed.errorDetail);
        }
        if (XdsListenerResource.isTerminalFilter(parsed.config)) {
          throw new IllegalArgumentException(
              "Nested filter cannot be a terminal filter: " + typeUrl);
        }
        if (clientUnsupportedError == null && !provider.isClientFilter()) {
          clientUnsupportedError = Status.UNAVAILABLE.withDescription(
              "Filter " + label + " is not supported on client side");
        }
        if (serverUnsupportedError == null && !provider.isServerFilter()) {
          serverUnsupportedError = Status.UNAVAILABLE.withDescription(
              "Filter " + label + " is not supported on server side");
        }
        configs.add(new NamedFilterConfig(childName, parsed.config));
      }
      return new FilterDelegate(
          configs, clientUnsupportedError, serverUnsupportedError, samplePercent);
    }
  }

  static final class CompositeFilterConfig implements FilterConfig {
    @Nullable
    final UnifiedMatcher<FilterDelegate> matcher;
    @Nullable
    private final Matcher matcherProto;

    CompositeFilterConfig(
        @Nullable UnifiedMatcher<FilterDelegate> matcher, @Nullable Matcher matcherProto) {
      this.matcher = matcher;
      this.matcherProto = matcherProto;
    }

    @Override
    public String typeUrl() {
      return TYPE_URL_EXTENSION_WITH_MATCHER;
    }

    @Override
    public List<NamedFilterConfig> nestedFilterConfigs() {
      List<NamedFilterConfig> nested = new ArrayList<>();
      if (matcher != null) {
        matcher.forEachAction(delegate -> {
          for (NamedFilterConfig nestedConfig : delegate.configs) {
            nested.add(nestedConfig);
            nested.addAll(nestedConfig.filterConfig.nestedFilterConfigs());
          }
        });
      }
      return Collections.unmodifiableList(nested);
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof CompositeFilterConfig)) {
        return false;
      }
      return Objects.equals(matcherProto, ((CompositeFilterConfig) o).matcherProto);
    }

    @Override
    public int hashCode() {
      return Objects.hashCode(matcherProto);
    }

    @Override
    public String toString() {
      return "CompositeFilterConfig{matcher=" + (matcher == null ? "none" : "set") + "}";
    }
  }

  static final class FilterDelegate {
    static final FilterDelegate SKIP =
        new FilterDelegate(Collections.emptyList(), null, null, null);

    final List<NamedFilterConfig> configs;
    @Nullable
    final Status clientUnsupportedError;
    @Nullable
    final Status serverUnsupportedError;
    private final int ratePerMillion;
    private final ThreadSafeRandom random;

    FilterDelegate(
        List<NamedFilterConfig> configs,
        @Nullable Status clientUnsupportedError,
        @Nullable Status serverUnsupportedError,
        @Nullable FractionalPercent samplePercent) {
      this(configs, clientUnsupportedError, serverUnsupportedError, samplePercent,
          ThreadSafeRandom.ThreadSafeRandomImpl.instance);
    }

    @VisibleForTesting
    FilterDelegate(
        List<NamedFilterConfig> configs,
        @Nullable Status clientUnsupportedError,
        @Nullable Status serverUnsupportedError,
        @Nullable FractionalPercent samplePercent,
        ThreadSafeRandom random) {
      this.configs = Collections.unmodifiableList(configs);
      this.clientUnsupportedError = clientUnsupportedError;
      this.serverUnsupportedError = serverUnsupportedError;
      this.ratePerMillion = calculateRatePerMillion(samplePercent);
      this.random = random;
    }

    @Nullable
    Status unsupportedError(boolean isServer) {
      return isServer ? serverUnsupportedError : clientUnsupportedError;
    }

    private static int calculateRatePerMillion(@Nullable FractionalPercent samplePercent) {
      if (samplePercent == null) {
        return 1_000_000;
      }
      long numerator = Integer.toUnsignedLong(samplePercent.getNumerator());
      long rate;
      switch (samplePercent.getDenominator()) {
        case HUNDRED:
          rate = numerator * 10_000L;
          break;
        case TEN_THOUSAND:
          rate = numerator * 100L;
          break;
        case MILLION:
          rate = numerator;
          break;
        case UNRECOGNIZED:
        default:
          throw new IllegalArgumentException(
              "Unknown denominator type: " + samplePercent.getDenominator());
      }
      return (int) Math.min(rate, 1_000_000L);
    }

    boolean shouldExecute() {
      if (ratePerMillion >= 1_000_000) {
        return true;
      }
      if (ratePerMillion <= 0) {
        return false;
      }
      return random.nextInt(1_000_000) < ratePerMillion;
    }
  }

  private static CompositeFilterConfig effectiveConfig(
      FilterConfig config, @Nullable FilterConfig overrideConfig) {
    return overrideConfig instanceof CompositeFilterConfig
        ? (CompositeFilterConfig) overrideConfig : (CompositeFilterConfig) config;
  }

  @Override
  public ClientInterceptor buildClientInterceptor(FilterConfig config,
      @Nullable FilterConfig overrideConfig, ScheduledExecutorService scheduler) {
    Preconditions.checkNotNull(config, "config");
    CompositeFilterConfig effective = effectiveConfig(config, overrideConfig);
    if (effective.matcher == null) {
      return null;
    }

    final Map<FilterDelegate, StatusOr<ClientInterceptor>> resolvedInterceptors =
        buildResolvedInterceptors(
            effective,
            /* isServer= */ false,
            (filter, childCfg) ->
                filter.buildClientInterceptor(childCfg, /* overrideConfig= */ null, scheduler),
            XdsNameResolver::combineInterceptors);

    return new ClientInterceptor() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
          MethodDescriptor<ReqT, RespT> method, CallOptions callOptions,
          Channel next) {
        return new CompositeClientCall<>(
            method, callOptions, next, effective.matcher, resolvedInterceptors);
      }
    };
  }

  @Override
  public ServerInterceptor buildServerInterceptor(
      FilterConfig config, @Nullable FilterConfig overrideConfig) {
    Preconditions.checkNotNull(config, "config");
    CompositeFilterConfig effective = effectiveConfig(config, overrideConfig);
    if (effective.matcher == null) {
      return null;
    }

    final Map<FilterDelegate, StatusOr<ServerInterceptor>> resolvedInterceptors =
        buildResolvedInterceptors(
            effective,
            /* isServer= */ true,
            (filter, childCfg) ->
                filter.buildServerInterceptor(childCfg, /* overrideConfig= */ null),
            XdsServerWrapper::combineInterceptors);

    return new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
          ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        StatusOr<ServerInterceptor> selected = selectInterceptor(
            effective.matcher,
            resolvedInterceptors,
            headers,
            call.getMethodDescriptor().getFullMethodName(),
            call.getAuthority());
        if (!selected.hasValue()) {
          call.close(selected.getStatus(), new Metadata());
          return new ServerCall.Listener<ReqT>() {};
        }
        ServerInterceptor interceptor = selected.getValue();
        return interceptor == null
            ? next.startCall(call, headers)
            : interceptor.interceptCall(call, headers, next);
      }
    };
  }

  @Override
  public boolean requiresRequestPayloadAccess(
      FilterConfig config, @Nullable FilterConfig overrideConfig) {
    return anyNestedFilter(config, overrideConfig, (filter, nestedConfig) ->
        filter.requiresRequestPayloadAccess(nestedConfig, /* overrideConfig= */ null));
  }

  @Override
  public boolean requiresResponsePayloadAccess(
      FilterConfig config, @Nullable FilterConfig overrideConfig) {
    return anyNestedFilter(config, overrideConfig, (filter, nestedConfig) ->
        filter.requiresResponsePayloadAccess(nestedConfig, /* overrideConfig= */ null));
  }

  // Client-only: called from XdsNameResolver to decide whether to install
  // RawMessageClientInterceptor.
  private boolean anyNestedFilter(FilterConfig config, @Nullable FilterConfig overrideConfig,
      BiPredicate<Filter, FilterConfig> predicate) {
    CompositeFilterConfig effective = effectiveConfig(config, overrideConfig);
    if (effective.matcher == null) {
      return false;
    }
    boolean[] found = {false};
    effective.matcher.forEachAction(delegate -> {
      if (found[0] || delegate.clientUnsupportedError != null) {
        return;
      }
      for (NamedFilterConfig nested : delegate.configs) {
        if (predicate.test(nestedFilter(nested), nested.filterConfig)) {
          found[0] = true;
          return;
        }
      }
    });
    return found[0];
  }

  private <I> Map<FilterDelegate, StatusOr<I>> buildResolvedInterceptors(
      CompositeFilterConfig effective,
      boolean isServer,
      BiFunction<Filter, FilterConfig, I> buildInterceptor,
      Function<List<I>, I> combineInterceptors) {
    // Keyed by FilterDelegate instance identity (FilterDelegate does not override equals/hashCode).
    Map<FilterDelegate, StatusOr<I>> resolved = new HashMap<>();
    effective.matcher.forEachAction(delegate -> {
      if (delegate == FilterDelegate.SKIP) {
        return;
      }
      Status unsupportedError = delegate.unsupportedError(isServer);
      if (unsupportedError != null) {
        resolved.put(delegate, StatusOr.fromStatus(unsupportedError));
        return;
      }
      List<I> interceptors = new ArrayList<>(delegate.configs.size());
      for (NamedFilterConfig nested : delegate.configs) {
        I interceptor = buildInterceptor.apply(nestedFilter(nested), nested.filterConfig);
        if (interceptor != null) {
          interceptors.add(interceptor);
        }
      }
      I combined = interceptors.isEmpty() ? null : combineInterceptors.apply(interceptors);
      resolved.put(delegate, StatusOr.fromValue(combined));
    });
    return Collections.unmodifiableMap(resolved);
  }

  private Filter nestedFilter(NamedFilterConfig nested) {
    Function<NamedFilterConfig, Filter> lookup = Preconditions.checkNotNull(filterLookup,
        "CompositeFilter needs FilterContext.filterLookup() to build interceptors; instances "
            + "must be created by the xDS resolver/server (3-arg FilterContext.create)");
    return Preconditions.checkNotNull(lookup.apply(nested),
        "No filter instance for nested filter %s", nested.filterStateKey());
  }

  private static <I> StatusOr<I> selectInterceptor(
      UnifiedMatcher<FilterDelegate> matcher,
      Map<FilterDelegate, StatusOr<I>> interceptorsMap,
      Metadata headers,
      String fullMethodName,
      @Nullable String host) {
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(headers)
        .setMethod("POST")
        .setPath("/" + fullMethodName)
        .setHost(host)
        .build();

    MatchResult<FilterDelegate> matchResult;
    try {
      matchResult = matcher.match(context);
    } catch (RuntimeException e) {
      logger.log(Level.FINE, "Composite filter matcher evaluation failed for " + fullMethodName, e);
      return StatusOr.fromStatus(Status.UNAVAILABLE
          .withDescription("composite filter matcher evaluation failed")
          .withCause(e));
    }
    if (!matchResult.matched) {
      logger.log(Level.FINE, "No match in composite filter matcher tree for {0}", fullMethodName);
      return StatusOr.fromStatus(
          Status.UNAVAILABLE.withDescription("no match found in composite filter"));
    }
    if (matchResult.actions.size() != 1) {
      return StatusOr.fromStatus(Status.INTERNAL.withDescription(
          "composite filter: matcher succeeded but did not return actions"));
    }
    FilterDelegate delegate = matchResult.actions.get(0);
    if (delegate == FilterDelegate.SKIP) {
      return StatusOr.fromValue(null);
    }
    if (!delegate.shouldExecute()) {
      logger.log(Level.FINE, "Matched action not sampled, skipping nested filters for {0}",
          fullMethodName);
      return StatusOr.fromValue(null);
    }
    StatusOr<I> interceptor = interceptorsMap.get(delegate);
    if (interceptor == null) {
      return StatusOr.fromStatus(Status.INTERNAL.withDescription(
          "no filter chain found for matched composite filter action"));
    }
    return interceptor;
  }

  /**
   * Relies on the {@link ClientCall} contract: calls are not thread-safe except {@code request()},
   * and {@code start()} completes before other methods are invoked. The delegate is published
   * before it is started, so whatever the listener sends from inside {@code start()} already
   * reaches it.
   */
  private static final class CompositeClientCall<ReqT, RespT>
      extends ForwardingClientCall<ReqT, RespT> {
    private final MethodDescriptor<ReqT, RespT> method;
    private final CallOptions callOptions;
    private final Channel next;
    private final UnifiedMatcher<FilterDelegate> matcher;
    private final Map<FilterDelegate, StatusOr<ClientInterceptor>> interceptorsMap;
    // Null until start().
    private volatile ClientCall<ReqT, RespT> delegate;
    // Records a pre-start cancel() so a subsequent start() fails cleanly without opening a call.
    private volatile Status cancelledBeforeStart;

    CompositeClientCall(MethodDescriptor<ReqT, RespT> method, CallOptions callOptions,
        Channel next, UnifiedMatcher<FilterDelegate> matcher,
        Map<FilterDelegate, StatusOr<ClientInterceptor>> interceptorsMap) {
      this.method = method;
      this.callOptions = callOptions;
      this.next = next;
      this.matcher = matcher;
      this.interceptorsMap = interceptorsMap;
    }

    private static final ClientCall<Object, Object> NOOP_CALL =
        new ClientCall<Object, Object>() {
          @Override
          public void start(Listener<Object> responseListener, Metadata headers) {}

          @Override
          public void request(int numMessages) {}

          @Override
          public void cancel(@Nullable String message, @Nullable Throwable cause) {}

          @Override
          public void halfClose() {}

          @Override
          public void sendMessage(Object message) {}

          @Override
          public boolean isReady() {
            return false;
          }
        };

    @SuppressWarnings("unchecked")
    private static <ReqT, RespT> ClientCall<ReqT, RespT> noopCall() {
      return (ClientCall<ReqT, RespT>) NOOP_CALL;
    }

    @Override
    protected ClientCall<ReqT, RespT> delegate() {
      ClientCall<ReqT, RespT> call = delegate;
      Preconditions.checkState(call != null, "Not started");
      return call;
    }

    @Override
    public void cancel(@Nullable String message, @Nullable Throwable cause) {
      ClientCall<ReqT, RespT> call = delegate;
      if (call == null) {
        if (cancelledBeforeStart == null) {
          cancelledBeforeStart = Status.CANCELLED.withDescription(message).withCause(cause);
        }
        return;
      }
      call.cancel(message, cause);
    }

    @Override
    public void start(Listener<RespT> responseListener, Metadata headers) {
      Preconditions.checkState(delegate == null, "Already started");
      if (cancelledBeforeStart != null) {
        failCall(responseListener, cancelledBeforeStart);
        return;
      }

      String host = callOptions.getAuthority() != null
          ? callOptions.getAuthority() : next.authority();
      StatusOr<ClientInterceptor> selected =
          selectInterceptor(matcher, interceptorsMap, headers, method.getFullMethodName(), host);
      if (!selected.hasValue()) {
        failCall(responseListener, selected.getStatus());
        return;
      }
      ClientInterceptor interceptor = selected.getValue();
      ClientCall<ReqT, RespT> realCall = interceptor == null
          ? next.newCall(method, callOptions)
          : interceptor.interceptCall(method, callOptions, next);
      delegate = realCall;
      realCall.start(responseListener, headers);
    }

    private void failCall(Listener<RespT> responseListener, Status status) {
      delegate = noopCall();
      responseListener.onClose(status, new Metadata());
    }

    @Override
    public String toString() {
      return MoreObjects.toStringHelper(this).add("delegate", delegate).toString();
    }
  }
}
