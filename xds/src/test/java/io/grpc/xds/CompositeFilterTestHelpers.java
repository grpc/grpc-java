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

import static com.google.common.truth.Truth.assertWithMessage;

import com.github.xds.type.matcher.v3.CelMatcher;
import com.github.xds.type.matcher.v3.HttpAttributesCelMatchInput;
import com.github.xds.type.matcher.v3.Matcher;
import com.github.xds.type.matcher.v3.StringMatcher;
import com.github.xds.type.v3.CelExpression;
import com.google.common.collect.ImmutableList;
import com.google.protobuf.Any;
import com.google.protobuf.util.Durations;
import dev.cel.common.CelProtoAbstractSyntaxTree;
import dev.cel.common.types.SimpleType;
import dev.cel.compiler.CelCompiler;
import dev.cel.compiler.CelCompilerFactory;
import io.envoyproxy.envoy.config.core.v3.RuntimeFractionalPercent;
import io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig;
import io.envoyproxy.envoy.config.rbac.v3.Permission;
import io.envoyproxy.envoy.config.rbac.v3.Policy;
import io.envoyproxy.envoy.config.rbac.v3.Principal;
import io.envoyproxy.envoy.extensions.common.matching.v3.ExtensionWithMatcher;
import io.envoyproxy.envoy.extensions.common.matching.v3.ExtensionWithMatcherPerRoute;
import io.envoyproxy.envoy.extensions.filters.common.fault.v3.FaultDelay;
import io.envoyproxy.envoy.extensions.filters.common.matcher.action.v3.SkipFilter;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.Composite;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.ExecuteFilterAction;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.FilterChainConfiguration;
import io.envoyproxy.envoy.extensions.filters.http.fault.v3.FaultAbort;
import io.envoyproxy.envoy.extensions.filters.http.fault.v3.HTTPFault;
import io.envoyproxy.envoy.extensions.filters.http.rbac.v3.RBAC;
import io.envoyproxy.envoy.extensions.filters.http.rbac.v3.RBACPerRoute;
import io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput;
import io.envoyproxy.envoy.type.v3.FractionalPercent;
import io.grpc.Channel;
import io.grpc.Metadata;
import io.grpc.MetricRecorder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import io.grpc.testing.protobuf.SimpleRequest;
import io.grpc.testing.protobuf.SimpleResponse;
import io.grpc.testing.protobuf.SimpleServiceGrpc;
import io.grpc.xds.Filter.FilterConfigParseContext;
import io.grpc.xds.Filter.FilterContext;
import io.grpc.xds.Filter.NamedFilterConfig;
import io.grpc.xds.client.Bootstrapper;
import io.grpc.xds.client.EnvoyProtoData;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import javax.annotation.Nullable;
import org.junit.rules.ExternalResource;

/**
 * Shared builders and fixtures for composite filter (gRFC A103) tests: plain xDS protos for
 * matchers, actions and nested filter configs; parsing helpers; and an instance registry that
 * mirrors how the resolver and server own filter instances.
 */
final class CompositeFilterTestHelpers {
  static final String COMPOSITE_FLAG = "GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER";
  private static final CelCompiler CEL_COMPILER = CelCompilerFactory.standardCelCompilerBuilder()
      .addVar("request", SimpleType.DYN)
      .build();

  private CompositeFilterTestHelpers() {}

  /** Restores a system property to the value it had before {@link #withSystemProperty}. */
  interface PropertyScope extends AutoCloseable {
    @Override
    void close();
  }

  /** Sets ({@code value != null}) or clears a system property until the scope is closed. */
  static PropertyScope withSystemProperty(String key, @Nullable String value) {
    String previous = value == null ? System.clearProperty(key) : System.setProperty(key, value);
    return () -> {
      if (previous == null) {
        System.clearProperty(key);
      } else {
        System.setProperty(key, previous);
      }
    };
  }

  /** Enables the composite filter (A103 env flag) for each test, restoring the prior value. */
  static final class CompositeFlagRule extends ExternalResource {
    private PropertyScope scope;

    @Override
    protected void before() {
      scope = withSystemProperty(COMPOSITE_FLAG, "true");
    }

    @Override
    protected void after() {
      scope.close();
    }
  }

  static FilterConfigParseContext parseContext() {
    return FilterConfigParseContext.builder()
        .bootstrapInfo(Bootstrapper.BootstrapInfo.builder()
            .servers(Collections.singletonList(
                Bootstrapper.ServerInfo.create("test_target", Collections.emptyMap())))
            .node(EnvoyProtoData.Node.newBuilder().build())
            .build())
        .serverInfo(Bootstrapper.ServerInfo.create(
            "test_target", Collections.emptyMap(), false, true, false, false))
        .build();
  }

  // --- Matchers (A106) ---

  static Matcher.MatcherList.FieldMatcher headerMatcher(
      String header, String value, Matcher.OnMatch onMatch) {
    return Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
            .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                .setInput(headerInput(header))
                .setValueMatch(StringMatcher.newBuilder().setExact(value))))
        .setOnMatch(onMatch)
        .build();
  }

  /** A field matcher whose predicate is the given (checked) CEL expression over {@code request}. */
  static Matcher.MatcherList.FieldMatcher celMatcher(String expression, Matcher.OnMatch onMatch) {
    CelExpression checked;
    try {
      checked = CelExpression.newBuilder()
          .setCelExprChecked(CelProtoAbstractSyntaxTree.fromCelAst(
              CEL_COMPILER.compile(expression).getAst()).toCheckedExpr())
          .build();
    } catch (Exception e) {
      throw new AssertionError("bad CEL expression: " + expression, e);
    }
    return Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
            .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                .setInput(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                    .setName("cel")
                    .setTypedConfig(Any.pack(HttpAttributesCelMatchInput.getDefaultInstance())))
                .setCustomMatch(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                    .setName("cel")
                    .setTypedConfig(Any.pack(
                        CelMatcher.newBuilder().setExprMatch(checked).build())))))
        .setOnMatch(onMatch)
        .build();
  }

  /** A matcher_list with the given field matchers and no on_no_match. */
  static Matcher matcherList(Matcher.MatcherList.FieldMatcher... fieldMatchers) {
    return matcherList(null, fieldMatchers);
  }

  static Matcher matcherList(
      @Nullable Matcher.OnMatch onNoMatch, Matcher.MatcherList.FieldMatcher... fieldMatchers) {
    Matcher.MatcherList.Builder list = Matcher.MatcherList.newBuilder();
    for (Matcher.MatcherList.FieldMatcher fieldMatcher : fieldMatchers) {
      list.addMatchers(fieldMatcher);
    }
    Matcher.Builder matcher = Matcher.newBuilder().setMatcherList(list);
    if (onNoMatch != null) {
      matcher.setOnNoMatch(onNoMatch);
    }
    return matcher.build();
  }

  /**
   * A Matcher needs a matcher_list or matcher_tree (A106); this one's only field matcher keys on a
   * header no RPC sends, so {@code onNoMatch} always runs.
   */
  static Matcher matcherFallingThroughTo(Matcher.OnMatch onNoMatch) {
    return matcherList(onNoMatch, headerMatcher("x-never-sent", "never", skip()));
  }

  /** A matcher_tree over a request header with exact ({@code prefix == false}) or prefix keys. */
  static Matcher headerTree(
      String header, boolean prefix, Map<String, Matcher.OnMatch> map,
      @Nullable Matcher.OnMatch onNoMatch) {
    Matcher.MatcherTree.MatchMap matchMap =
        Matcher.MatcherTree.MatchMap.newBuilder().putAllMap(map).build();
    Matcher.MatcherTree.Builder tree =
        Matcher.MatcherTree.newBuilder().setInput(headerInput(header));
    if (prefix) {
      tree.setPrefixMatchMap(matchMap);
    } else {
      tree.setExactMatchMap(matchMap);
    }
    Matcher.Builder matcher = Matcher.newBuilder().setMatcherTree(tree);
    if (onNoMatch != null) {
      matcher.setOnNoMatch(onNoMatch);
    }
    return matcher.build();
  }

  static Matcher.OnMatch nested(Matcher matcher) {
    return Matcher.OnMatch.newBuilder().setMatcher(matcher).build();
  }

  private static com.github.xds.core.v3.TypedExtensionConfig headerInput(String header) {
    return com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
        .setName("request-headers")
        .setTypedConfig(Any.pack(
            HttpRequestHeaderMatchInput.newBuilder().setHeaderName(header).build()))
        .build();
  }

  // --- Actions (A103) ---

  static Matcher.OnMatch action(String actionName, Any actionConfig) {
    return Matcher.OnMatch.newBuilder()
        .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
            .setName(actionName)
            .setTypedConfig(actionConfig))
        .build();
  }

  static Matcher.OnMatch skip() {
    return action("skip", Any.pack(SkipFilter.getDefaultInstance()));
  }

  /** An ExecuteFilterAction running one nested filter via typed_config. */
  static Matcher.OnMatch execute(String childName, Any childConfig) {
    return executeAction(ExecuteFilterAction.newBuilder()
        .setTypedConfig(child(childName, childConfig))
        .build());
  }

  /** The same, with sample_percent.default_value = {@code percent}%. */
  static Matcher.OnMatch executeSampled(String childName, int percent, Any childConfig) {
    return executeAction(ExecuteFilterAction.newBuilder()
        .setTypedConfig(child(childName, childConfig))
        .setSamplePercent(RuntimeFractionalPercent.newBuilder().setDefaultValue(percent(percent)))
        .build());
  }

  /** An ExecuteFilterAction running {@code children} in order via filter_chain. */
  static Matcher.OnMatch executeChain(TypedExtensionConfig... children) {
    FilterChainConfiguration.Builder chain = FilterChainConfiguration.newBuilder();
    for (TypedExtensionConfig child : children) {
      chain.addTypedConfig(child);
    }
    return executeAction(ExecuteFilterAction.newBuilder().setFilterChain(chain).build());
  }

  static Matcher.OnMatch executeAction(ExecuteFilterAction executeFilterAction) {
    return action("execute", Any.pack(executeFilterAction));
  }

  static TypedExtensionConfig child(String name, Any config) {
    return TypedExtensionConfig.newBuilder().setName(name).setTypedConfig(config).build();
  }

  // --- Composite envelopes ---

  static ExtensionWithMatcher extensionWithMatcher(@Nullable Matcher matcher) {
    ExtensionWithMatcher.Builder builder = ExtensionWithMatcher.newBuilder()
        .setExtensionConfig(child("composite", Any.pack(Composite.getDefaultInstance())));
    if (matcher != null) {
      builder.setXdsMatcher(matcher);
    }
    return builder.build();
  }

  /** A top-level composite config; a null matcher makes it a passthrough. */
  static Any compositeAny(@Nullable Matcher matcher) {
    return Any.pack(extensionWithMatcher(matcher));
  }

  /** A top-level composite config whose matcher always selects {@code onMatch}. */
  static Any compositeAnyRunning(Matcher.OnMatch onMatch) {
    return compositeAny(matcherFallingThroughTo(onMatch));
  }

  static Any perRouteAny(Matcher matcher) {
    return Any.pack(ExtensionWithMatcherPerRoute.newBuilder().setXdsMatcher(matcher).build());
  }

  /** A per-route composite override whose matcher always selects {@code onMatch}. */
  static Any perRouteAnyRunning(Matcher.OnMatch onMatch) {
    return perRouteAny(matcherFallingThroughTo(onMatch));
  }

  // --- Nested filter configs ---

  static FractionalPercent percent(int percent) {
    return FractionalPercent.newBuilder()
        .setNumerator(percent)
        .setDenominator(FractionalPercent.DenominatorType.HUNDRED)
        .build();
  }

  /** FaultFilter config aborting every RPC with {@code code}. */
  static Any faultAbort(Status.Code code) {
    return Any.pack(HTTPFault.newBuilder()
        .setAbort(FaultAbort.newBuilder()
            .setGrpcStatus(code.value())
            .setPercentage(percent(100)))
        .build());
  }

  /** FaultFilter config delaying every RPC by {@code millis}. */
  static Any faultDelay(long millis) {
    return Any.pack(HTTPFault.newBuilder()
        .setDelay(FaultDelay.newBuilder()
            .setFixedDelay(Durations.fromMillis(millis))
            .setPercentage(percent(100)))
        .build());
  }

  /** RBAC ALLOW policy set with no policies: nothing matches, so every RPC is denied. */
  static Any denyAllRbac() {
    return Any.pack(denyAllRbacProto());
  }

  /** RBAC that allows every RPC. */
  static Any allowAllRbac() {
    return Any.pack(allowAllRbacProto());
  }

  /** RBACPerRoute that allows every RPC. */
  static Any allowAllRbacPerRoute() {
    return Any.pack(RBACPerRoute.newBuilder().setRbac(allowAllRbacProto()).build());
  }

  private static RBAC allowAllRbacProto() {
    return RBAC.newBuilder()
        .setRules(io.envoyproxy.envoy.config.rbac.v3.RBAC.newBuilder()
            .setAction(io.envoyproxy.envoy.config.rbac.v3.RBAC.Action.ALLOW)
            .putPolicies("all", Policy.newBuilder()
                .addPermissions(Permission.newBuilder().setAny(true))
                .addPrincipals(Principal.newBuilder().setAny(true))
                .build()))
        .build();
  }

  private static RBAC denyAllRbacProto() {
    return RBAC.newBuilder()
        .setRules(io.envoyproxy.envoy.config.rbac.v3.RBAC.newBuilder()
            .setAction(io.envoyproxy.envoy.config.rbac.v3.RBAC.Action.ALLOW))
        .build();
  }

  /** A StatefulFilter child config (only the type URL is set). */
  static TypedExtensionConfig statefulChild(String name) {
    return statefulChild(name, StatefulFilter.DEFAULT_TYPE_URL);
  }

  static TypedExtensionConfig statefulChild(String name, String typeUrl) {
    return child(name, Any.newBuilder().setTypeUrl(typeUrl).build());
  }

  /** An ExecuteFilterAction running the named StatefulFilters as a filter_chain, in order. */
  static Matcher.OnMatch executeStatefulChain(String... names) {
    TypedExtensionConfig[] children = new TypedExtensionConfig[names.length];
    for (int i = 0; i < names.length; i++) {
      children[i] = statefulChild(names[i]);
    }
    return executeChain(children);
  }

  static ImmutableList<String> statefulFilterNames(StatefulFilter.Provider provider) {
    ImmutableList.Builder<String> names = ImmutableList.builder();
    for (StatefulFilter filter : provider.getAllInstances()) {
      names.add(filter.name);
    }
    return names.build();
  }

  // --- RPCs ---

  static Metadata headers(String... keyValues) {
    Metadata headers = new Metadata();
    for (int i = 0; i < keyValues.length; i += 2) {
      headers.put(
          Metadata.Key.of(keyValues[i], Metadata.ASCII_STRING_MARSHALLER), keyValues[i + 1]);
    }
    return headers;
  }

  /** Status of a unary RPC sent with {@code headers}. */
  static Status unaryStatus(Channel channel, Metadata headers) {
    try {
      SimpleServiceGrpc.newBlockingStub(channel)
          .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
          .withDeadlineAfter(10, TimeUnit.SECONDS)
          .unaryRpc(SimpleRequest.getDefaultInstance());
      return Status.OK;
    } catch (StatusRuntimeException e) {
      return e.getStatus();
    }
  }

  /** Backend that counts every call it receives and echoes request messages. */
  static final class EchoService extends SimpleServiceGrpc.SimpleServiceImplBase {
    final AtomicInteger calls = new AtomicInteger();
    final CountDownLatch bidiStarted = new CountDownLatch(1);
    final CountDownLatch bidiCancelled = new CountDownLatch(1);

    @Override
    public void unaryRpc(SimpleRequest request, StreamObserver<SimpleResponse> responseObserver) {
      calls.incrementAndGet();
      responseObserver.onNext(SimpleResponse.newBuilder().setResponseMessage("ok").build());
      responseObserver.onCompleted();
    }

    @Override
    public void serverStreamingRpc(
        SimpleRequest request, StreamObserver<SimpleResponse> responseObserver) {
      calls.incrementAndGet();
      responseObserver.onNext(SimpleResponse.getDefaultInstance());
      responseObserver.onCompleted();
    }

    @Override
    public StreamObserver<SimpleRequest> clientStreamingRpc(
        StreamObserver<SimpleResponse> responseObserver) {
      calls.incrementAndGet();
      AtomicInteger received = new AtomicInteger();
      return new StreamObserver<SimpleRequest>() {
        @Override
        public void onNext(SimpleRequest value) {
          received.incrementAndGet();
        }

        @Override
        public void onError(Throwable t) {}

        @Override
        public void onCompleted() {
          responseObserver.onNext(SimpleResponse.newBuilder()
              .setResponseMessage("streamed " + received.get()).build());
          responseObserver.onCompleted();
        }
      };
    }

    @Override
    public StreamObserver<SimpleRequest> bidiStreamingRpc(
        StreamObserver<SimpleResponse> responseObserver) {
      calls.incrementAndGet();
      ((ServerCallStreamObserver<SimpleResponse>) responseObserver)
          .setOnCancelHandler(bidiCancelled::countDown);
      return new StreamObserver<SimpleRequest>() {
        @Override
        public void onNext(SimpleRequest value) {
          bidiStarted.countDown();
          responseObserver.onNext(
              SimpleResponse.newBuilder().setResponseMessage(value.getRequestMessage()).build());
        }

        @Override
        public void onError(Throwable t) {}

        @Override
        public void onCompleted() {
          responseObserver.onCompleted();
        }
      };
    }
  }

  // --- Parsing ---

  static CompositeFilter.CompositeFilterConfig parseComposite(
      CompositeFilter.Provider provider, Any config) {
    ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
        provider.parseFilterConfig(config, parseContext());
    assertWithMessage("parse error").that(result.errorDetail).isNull();
    return result.config;
  }

  static CompositeFilter.CompositeFilterConfig parseCompositeOverride(
      CompositeFilter.Provider provider, Any config) {
    ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
        provider.parseFilterConfigOverride(config, parseContext());
    assertWithMessage("parse error").that(result.errorDetail).isNull();
    return result.config;
  }

  /**
   * Owns filter instances the way {@code XdsNameResolver} and {@code XdsServerWrapper} do: one per
   * {@link NamedFilterConfig#filterStateKey()}, created up front by {@link #createNested} and
   * handed, read-only, to filters that run other filters through
   * {@link FilterContext#filterLookup()}. A nested config the composite failed to declare thus has
   * no instance, as in production.
   */
  static final class FilterInstances {
    final MetricRecorder metricRecorder = new MetricRecorder() {};
    private final Function<String, Filter.Provider> registry;
    private final Map<String, Filter> instances = new HashMap<>();

    FilterInstances(Function<String, Filter.Provider> registry) {
      this.registry = registry;
    }

    /** Returns the instance for {@code config}, creating it if needed. */
    synchronized Filter get(NamedFilterConfig config) {
      return instances.computeIfAbsent(config.filterStateKey(), key ->
          registry.apply(config.filterConfig.typeUrl())
              .newInstance(FilterContext.create(config.name, metricRecorder, this::lookup)));
    }

    @Nullable
    private synchronized Filter lookup(NamedFilterConfig config) {
      return instances.get(config.filterStateKey());
    }

    /** Creates a top-level composite filter instance backed by this registry. */
    CompositeFilter newComposite(String name) {
      return (CompositeFilter) registry.apply(CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER)
          .newInstance(FilterContext.create(name, metricRecorder, this::lookup));
    }

    /**
     * Creates an instance for every config {@code config} nests, as the resolver and server do for
     * {@link Filter#collectAllFilterConfigs} before building interceptors.
     */
    void createNested(Filter.FilterConfig config) {
      for (NamedFilterConfig nested : config.nestedFilterConfigs()) {
        get(nested);
      }
    }

    synchronized ImmutableList<String> keys() {
      return ImmutableList.copyOf(instances.keySet());
    }
  }
}
