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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.truth.Truth.assertWithMessage;

import com.github.xds.type.matcher.v3.CelMatcher;
import com.github.xds.type.matcher.v3.HttpAttributesCelMatchInput;
import com.github.xds.type.matcher.v3.Matcher;
import com.github.xds.type.matcher.v3.StringMatcher;
import com.github.xds.type.v3.CelExpression;
import com.google.common.util.concurrent.SettableFuture;
import com.google.protobuf.Any;
import com.google.protobuf.Message;
import com.google.protobuf.util.Durations;
import dev.cel.common.CelProtoAbstractSyntaxTree;
import dev.cel.common.types.SimpleType;
import dev.cel.compiler.CelCompiler;
import dev.cel.compiler.CelCompilerFactory;
import io.envoyproxy.envoy.config.core.v3.GrpcService;
import io.envoyproxy.envoy.config.core.v3.RuntimeFractionalPercent;
import io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig;
import io.envoyproxy.envoy.extensions.common.matching.v3.ExtensionWithMatcher;
import io.envoyproxy.envoy.extensions.common.matching.v3.ExtensionWithMatcherPerRoute;
import io.envoyproxy.envoy.extensions.filters.common.fault.v3.FaultDelay;
import io.envoyproxy.envoy.extensions.filters.common.matcher.action.v3.SkipFilter;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.Composite;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.ExecuteFilterAction;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.FilterChainConfiguration;
import io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ExternalProcessor;
import io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ProcessingMode;
import io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ProcessingMode.BodySendMode;
import io.envoyproxy.envoy.extensions.filters.http.fault.v3.FaultAbort;
import io.envoyproxy.envoy.extensions.filters.http.fault.v3.HTTPFault;
import io.envoyproxy.envoy.extensions.filters.http.rbac.v3.RBAC;
import io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput;
import io.envoyproxy.envoy.type.v3.FractionalPercent;
import io.grpc.Channel;
import io.grpc.ClientInterceptor;
import io.grpc.Metadata;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import io.grpc.testing.GrpcCleanupRule;
import io.grpc.testing.protobuf.SimpleRequest;
import io.grpc.testing.protobuf.SimpleResponse;
import io.grpc.testing.protobuf.SimpleServiceGrpc;
import io.grpc.xds.CompositeFilter.CompositeFilterConfig;
import io.grpc.xds.CompositeFilter.FilterDelegate;
import io.grpc.xds.Filter.ClientBuildContext;
import io.grpc.xds.Filter.FilterConfig;
import io.grpc.xds.Filter.FilterConfigParseContext;
import io.grpc.xds.Filter.FilterContext;
import io.grpc.xds.Filter.NamedFilterConfig;
import io.grpc.xds.Filter.ServerBuildContext;
import io.grpc.xds.client.Bootstrapper;
import io.grpc.xds.client.EnvoyProtoData;
import io.grpc.xds.internal.grpcservice.CachedChannelManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.annotation.Nullable;
import org.junit.rules.ExternalResource;

/**
 * Shared builders and fixtures for composite filter (gRFC A103) tests: real xDS protos for
 * matchers, actions, and nested filter configs, a counting backend, and parsing helpers.
 */
final class CompositeFilterTestHelpers {
  static final String COMPOSITE_FLAG = "GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER";
  static final String EXT_PROC_FLAG = "GRPC_EXPERIMENTAL_XDS_EXT_PROC_ON_CLIENT";
  private static final CompositeFilter.Provider COMPOSITE_PROVIDER =
      new CompositeFilter.Provider();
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
    FilterRegistry.reset();
    return () -> {
      if (previous == null) {
        System.clearProperty(key);
      } else {
        System.setProperty(key, previous);
      }
      FilterRegistry.reset();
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

  static FilterConfigParseContext parseContext(FilterRegistry filterRegistry) {
    return FilterConfigParseContext.builder()
        .bootstrapInfo(Bootstrapper.BootstrapInfo.builder()
            .servers(Collections.singletonList(
                Bootstrapper.ServerInfo.create("test_target", Collections.emptyMap())))
            .node(EnvoyProtoData.Node.newBuilder().build())
            .build())
        .serverInfo(Bootstrapper.ServerInfo.create(
            "test_target", Collections.emptyMap(), false, true, false, false))
        .filterRegistry(filterRegistry)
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

  /** A non-empty Matcher whose sole rule never matches, so {@code onNoMatch} always runs. */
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

  // --- Actions & composite envelopes (A103) ---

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

  static Matcher.OnMatch execute(String childName, Any childConfig) {
    return executeAction(ExecuteFilterAction.newBuilder()
        .setTypedConfig(child(childName, childConfig))
        .build());
  }

  static Matcher.OnMatch executeSampled(String childName, int percent, Any childConfig) {
    return executeAction(ExecuteFilterAction.newBuilder()
        .setTypedConfig(child(childName, childConfig))
        .setSamplePercent(RuntimeFractionalPercent.newBuilder().setDefaultValue(percent(percent)))
        .build());
  }

  static Matcher.OnMatch executeSampledChain(int percent, TypedExtensionConfig... children) {
    return executeChain(percent(percent), children);
  }

  static Matcher.OnMatch executeChain(TypedExtensionConfig... children) {
    return executeChain(null, children);
  }

  private static Matcher.OnMatch executeChain(
      @Nullable FractionalPercent sample, TypedExtensionConfig... children) {
    FilterChainConfiguration.Builder chain = FilterChainConfiguration.newBuilder();
    for (TypedExtensionConfig child : children) {
      chain.addTypedConfig(child);
    }
    ExecuteFilterAction.Builder builder = ExecuteFilterAction.newBuilder().setFilterChain(chain);
    if (sample != null) {
      builder.setSamplePercent(RuntimeFractionalPercent.newBuilder().setDefaultValue(sample));
    }
    return executeAction(builder.build());
  }

  static Matcher.OnMatch executeAction(ExecuteFilterAction executeFilterAction) {
    return action("execute", Any.pack(executeFilterAction));
  }

  static TypedExtensionConfig child(String name, Any config) {
    return TypedExtensionConfig.newBuilder().setName(name).setTypedConfig(config).build();
  }

  static Any typeOnlyAny(String typeUrl) {
    return Any.newBuilder().setTypeUrl(typeUrl).build();
  }

  static Any compositeAny(@Nullable Matcher matcher) {
    ExtensionWithMatcher.Builder builder = ExtensionWithMatcher.newBuilder()
        .setExtensionConfig(child("composite", Any.pack(Composite.getDefaultInstance())));
    if (matcher != null) {
      builder.setXdsMatcher(matcher);
    }
    return Any.pack(builder.build());
  }

  static Any compositeAnyRunning(Matcher.OnMatch onMatch) {
    return compositeAny(matcherFallingThroughTo(onMatch));
  }

  static Any perRouteAny(Matcher matcher) {
    return Any.pack(ExtensionWithMatcherPerRoute.newBuilder().setXdsMatcher(matcher).build());
  }

  static Any perRouteAnyRunning(Matcher.OnMatch onMatch) {
    return perRouteAny(matcherFallingThroughTo(onMatch));
  }

  static Any nestedCompositeAny(int depth, Matcher.OnMatch innermostAction) {
    return compositeAnyRunning(wrapNested(depth, innermostAction));
  }

  static Any nestedPerRouteAny(int depth, Matcher.OnMatch innermostAction) {
    return perRouteAnyRunning(wrapNested(depth, innermostAction));
  }

  private static Matcher.OnMatch wrapNested(int depth, Matcher.OnMatch current) {
    for (int i = depth - 1; i >= 1; i--) {
      current = execute("nested-" + i, compositeAnyRunning(current));
    }
    return current;
  }

  // --- Nested filter configs & providers ---

  static FractionalPercent percent(int percent) {
    return FractionalPercent.newBuilder()
        .setNumerator(percent)
        .setDenominator(FractionalPercent.DenominatorType.HUNDRED)
        .build();
  }

  static Any faultAbort(Status.Code code) {
    return Any.pack(HTTPFault.newBuilder()
        .setAbort(FaultAbort.newBuilder()
            .setGrpcStatus(code.value())
            .setPercentage(percent(100)))
        .build());
  }

  static Any faultDelay(long millis) {
    return Any.pack(HTTPFault.newBuilder()
        .setDelay(FaultDelay.newBuilder()
            .setFixedDelay(Durations.fromMillis(millis))
            .setPercentage(percent(100)))
        .build());
  }

  static Any denyAllRbac() {
    return Any.pack(RBAC.newBuilder()
        .setRules(io.envoyproxy.envoy.config.rbac.v3.RBAC.newBuilder()
            .setAction(io.envoyproxy.envoy.config.rbac.v3.RBAC.Action.ALLOW))
        .build());
  }

  static Any extProcConfig(BodySendMode requestMode, BodySendMode responseMode) {
    ProcessingMode.Builder mode = ProcessingMode.newBuilder()
        .setRequestBodyMode(requestMode)
        .setResponseBodyMode(responseMode);
    if (responseMode != BodySendMode.NONE) {
      mode.setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND);
    }
    return Any.pack(ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("dns:///localhost:8080")
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials"))))
        .setProcessingMode(mode)
        .build());
  }

  /** Real {@link ExternalProcessorFilter.Provider} backed by tracked in-process channels. */
  static Filter.Provider stubbedChannelExtProcProvider(GrpcCleanupRule cleanup) {
    ExternalProcessorFilter.Provider delegate = new ExternalProcessorFilter.Provider();
    return new Filter.Provider() {
      @Override
      public String[] typeUrls() {
        return delegate.typeUrls();
      }

      @Override
      public boolean isClientFilter() {
        return delegate.isClientFilter();
      }

      @Override
      public boolean isServerFilter() {
        return delegate.isServerFilter();
      }

      @Override
      public ExternalProcessorFilter newInstance(FilterContext context) {
        return new ExternalProcessorFilter(context, new CachedChannelManager(cfg ->
            cleanup.register(InProcessChannelBuilder.forName("unused").directExecutor().build())));
      }

      @Override
      public ConfigOrError<? extends FilterConfig> parseFilterConfig(
          Message rawProtoMessage, FilterConfigParseContext context) {
        return delegate.parseFilterConfig(rawProtoMessage, context);
      }

      @Override
      public ConfigOrError<? extends FilterConfig> parseFilterConfigOverride(
          Message rawProtoMessage, FilterConfigParseContext context) {
        return delegate.parseFilterConfigOverride(rawProtoMessage, context);
      }
    };
  }

  static TypedExtensionConfig statefulChild(String name, String typeUrl) {
    return child(name, typeOnlyAny(typeUrl));
  }

  static Matcher.OnMatch executeStatefulChain(String... names) {
    TypedExtensionConfig[] children = new TypedExtensionConfig[names.length];
    for (int i = 0; i < names.length; i++) {
      children[i] = statefulChild(names[i], StatefulFilter.DEFAULT_TYPE_URL);
    }
    return executeChain(children);
  }

  static final class TestFilterConfig implements FilterConfig {
    final String typeUrl;
    final String label;

    TestFilterConfig(String typeUrl, String label) {
      this.typeUrl = typeUrl;
      this.label = label;
    }

    @Override
    public String typeUrl() {
      return typeUrl;
    }
  }

  static final class TestFilter implements Filter {
    final String name;
    final AtomicInteger closedCount = new AtomicInteger();
    final List<FilterConfig> seenOverrides = new ArrayList<>();
    private final TestFilterProvider provider;

    TestFilter(String name, TestFilterProvider provider) {
      this.name = name;
      this.provider = provider;
    }

    @Nullable
    @Override
    public ClientInterceptor buildClientInterceptor(
        FilterConfig config, @Nullable FilterConfig overrideConfig, ClientBuildContext context) {
      provider.buildCalls.incrementAndGet();
      seenOverrides.add(overrideConfig);
      return provider.onClientBuild != null ? provider.onClientBuild.apply(this, context) : null;
    }

    @Nullable
    @Override
    public ServerInterceptor buildServerInterceptor(
        FilterConfig config, @Nullable FilterConfig overrideConfig, ServerBuildContext context) {
      provider.buildCalls.incrementAndGet();
      seenOverrides.add(overrideConfig);
      return provider.onServerBuild != null ? provider.onServerBuild.apply(this) : null;
    }

    @Override
    public void close() {
      closedCount.incrementAndGet();
      if (provider.onClose != null) {
        provider.onClose.accept(this);
      }
    }
  }

  static final class TestFilterProvider implements Filter.Provider {
    final String typeUrl;
    private final boolean client;
    private final boolean server;
    final List<TestFilter> instances = new ArrayList<>();
    final AtomicInteger buildCalls = new AtomicInteger();
    boolean failOnNewInstance;
    @Nullable BiFunction<TestFilter, ClientBuildContext, ClientInterceptor> onClientBuild;
    @Nullable Function<TestFilter, ServerInterceptor> onServerBuild;
    @Nullable Consumer<TestFilter> onClose;

    TestFilterProvider(String typeUrl, boolean client, boolean server) {
      this.typeUrl = typeUrl;
      this.client = client;
      this.server = server;
    }

    @Override
    public String[] typeUrls() {
      return new String[] {typeUrl};
    }

    @Override
    public boolean isClientFilter() {
      return client;
    }

    @Override
    public boolean isServerFilter() {
      return server;
    }

    @Override
    public Filter newInstance(FilterContext context) {
      if (failOnNewInstance) {
        throw new AssertionError("Unexpected newInstance for " + typeUrl);
      }
      TestFilter filter = new TestFilter(context.filterName(), this);
      instances.add(filter);
      return filter;
    }

    @Override
    public ConfigOrError<TestFilterConfig> parseFilterConfig(
        Message rawProtoMessage, FilterConfigParseContext context) {
      return ConfigOrError.fromConfig(new TestFilterConfig(typeUrl, "parsed"));
    }

    @Override
    public ConfigOrError<TestFilterConfig> parseFilterConfigOverride(
        Message rawProtoMessage, FilterConfigParseContext context) {
      return ConfigOrError.fromConfig(new TestFilterConfig(typeUrl, "override"));
    }
  }

  // --- RPCs ---

  static Metadata headers(String... keyValues) {
    checkArgument(
        keyValues.length % 2 == 0, "Expected even number of key/value args, got %s",
        keyValues.length);
    Metadata headers = new Metadata();
    for (int i = 0; i < keyValues.length; i += 2) {
      headers.put(
          Metadata.Key.of(keyValues[i], Metadata.ASCII_STRING_MARSHALLER), keyValues[i + 1]);
    }
    return headers;
  }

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

  static Status bidiEcho(Channel channel, @Nullable List<String> received, String... messages)
      throws Exception {
    SettableFuture<Status> done = SettableFuture.create();
    StreamObserver<SimpleRequest> reqs = SimpleServiceGrpc.newStub(channel)
        .withDeadlineAfter(10, TimeUnit.SECONDS)
        .bidiStreamingRpc(new StreamObserver<SimpleResponse>() {
          @Override
          public void onNext(SimpleResponse value) {
            if (received != null) {
              received.add(value.getResponseMessage());
            }
          }

          @Override
          public void onError(Throwable t) {
            done.set(Status.fromThrowable(t));
          }

          @Override
          public void onCompleted() {
            done.set(Status.OK);
          }
        });
    for (String msg : messages) {
      reqs.onNext(SimpleRequest.newBuilder().setRequestMessage(msg).build());
    }
    reqs.onCompleted();
    return done.get(10, TimeUnit.SECONDS);
  }

  /** Backend that counts every call it receives and echoes request messages. */
  static final class EchoService extends SimpleServiceGrpc.SimpleServiceImplBase {
    final AtomicInteger calls = new AtomicInteger();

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
    public StreamObserver<SimpleRequest> bidiStreamingRpc(
        StreamObserver<SimpleResponse> responseObserver) {
      calls.incrementAndGet();
      return new StreamObserver<SimpleRequest>() {
        @Override
        public void onNext(SimpleRequest value) {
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

  static CompositeFilterConfig parseComposite(FilterRegistry filterRegistry, Any config) {
    ConfigOrError<CompositeFilterConfig> result =
        COMPOSITE_PROVIDER.parseFilterConfig(config, parseContext(filterRegistry));
    assertWithMessage("parse error").that(result.errorDetail).isNull();
    return result.config;
  }

  static CompositeFilterConfig parseCompositeOverride(FilterRegistry filterRegistry, Any config) {
    ConfigOrError<CompositeFilterConfig> result =
        COMPOSITE_PROVIDER.parseFilterConfigOverride(config, parseContext(filterRegistry));
    assertWithMessage("parse error").that(result.errorDetail).isNull();
    return result.config;
  }

  static List<String> supportedDelegateKeys(CompositeFilterConfig config, boolean isServer) {
    List<String> keys = new ArrayList<>();
    for (FilterDelegate delegate : config.delegates) {
      if ((isServer ? delegate.serverUnsupportedError : delegate.clientUnsupportedError) == null) {
        for (NamedFilterConfig named : delegate.configs) {
          keys.add(named.filterStateKey());
        }
      }
    }
    return keys;
  }
}
