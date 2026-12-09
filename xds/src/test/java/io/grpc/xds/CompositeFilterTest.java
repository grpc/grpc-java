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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.udpa.udpa.type.v1.TypedStruct;
import com.github.xds.type.matcher.v3.CelMatcher;
import com.github.xds.type.matcher.v3.HttpAttributesCelMatchInput;
import com.github.xds.type.matcher.v3.Matcher;
import com.github.xds.type.matcher.v3.RegexMatcher;
import com.github.xds.type.matcher.v3.StringMatcher;
import com.github.xds.type.v3.CelExpression;
import com.google.common.collect.Iterables;
import com.google.common.util.concurrent.SettableFuture;
import com.google.protobuf.Any;
import com.google.protobuf.BoolValue;
import com.google.protobuf.ByteString;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelProtoAbstractSyntaxTree;
import dev.cel.common.types.SimpleType;
import dev.cel.compiler.CelCompiler;
import dev.cel.compiler.CelCompilerFactory;
import io.envoyproxy.envoy.config.core.v3.Address;
import io.envoyproxy.envoy.config.core.v3.AggregatedConfigSource;
import io.envoyproxy.envoy.config.core.v3.ConfigSource;
import io.envoyproxy.envoy.config.core.v3.GrpcService;
import io.envoyproxy.envoy.config.core.v3.RuntimeFractionalPercent;
import io.envoyproxy.envoy.config.core.v3.SocketAddress;
import io.envoyproxy.envoy.config.core.v3.TrafficDirection;
import io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig;
import io.envoyproxy.envoy.config.listener.v3.ApiListener;
import io.envoyproxy.envoy.config.listener.v3.FilterChain;
import io.envoyproxy.envoy.config.listener.v3.FilterChainMatch;
import io.envoyproxy.envoy.config.listener.v3.Listener;
import io.envoyproxy.envoy.config.route.v3.NonForwardingAction;
import io.envoyproxy.envoy.config.route.v3.Route;
import io.envoyproxy.envoy.config.route.v3.RouteAction;
import io.envoyproxy.envoy.config.route.v3.RouteConfiguration;
import io.envoyproxy.envoy.config.route.v3.RouteMatch;
import io.envoyproxy.envoy.config.route.v3.VirtualHost;
import io.envoyproxy.envoy.extensions.common.matching.v3.ExtensionWithMatcher;
import io.envoyproxy.envoy.extensions.common.matching.v3.ExtensionWithMatcherPerRoute;
import io.envoyproxy.envoy.extensions.filters.common.matcher.action.v3.SkipFilter;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.Composite;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.ExecuteFilterAction;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.FilterChainConfiguration;
import io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ExternalProcessor;
import io.envoyproxy.envoy.extensions.filters.http.fault.v3.FaultAbort;
import io.envoyproxy.envoy.extensions.filters.http.fault.v3.HTTPFault;
import io.envoyproxy.envoy.extensions.filters.http.rbac.v3.RBAC;
import io.envoyproxy.envoy.extensions.filters.http.router.v3.Router;
import io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.HttpConnectionManager;
import io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.HttpFilter;
import io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.Rds;
import io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput;
import io.envoyproxy.envoy.type.v3.FractionalPercent;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.MetricRecorder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import io.grpc.testing.GrpcCleanupRule;
import io.grpc.testing.protobuf.SimpleRequest;
import io.grpc.testing.protobuf.SimpleResponse;
import io.grpc.testing.protobuf.SimpleServiceGrpc;
import io.grpc.xds.Filter.FilterConfig;
import io.grpc.xds.Filter.FilterConfigParseContext;
import io.grpc.xds.Filter.FilterContext;
import io.grpc.xds.Filter.NamedFilterConfig;
import io.grpc.xds.client.Bootstrapper;
import io.grpc.xds.client.EnvoyProtoData;
import io.grpc.xds.internal.grpcservice.CachedChannelManager;
import io.grpc.xds.internal.matcher.UnifiedMatcher;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.runners.Enclosed;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

@RunWith(Enclosed.class)
public class CompositeFilterTest {

  @RunWith(JUnit4.class)
  @SuppressWarnings({"rawtypes", "unchecked"})
  public static class UnitTest {

    private static final String FAKE_TYPE_URL = "type.googleapis.com/fake";
    private static final String FAKE_UNSUPPORTED_TYPE_URL = "type.googleapis.com/fake.unsupported";
    private static final String FAKE_FAILING_PARSE_TYPE_URL = "type.googleapis.com/fake.failing";
    private static final String EXECUTE_ACTION_TYPE_URL =
        "type.googleapis.com/envoy.extensions.filters.http.composite.v3.ExecuteFilterAction";

    private CompositeFilter.Provider provider;
    private Function<String, Filter.Provider> registryLookup;
    private final MetricRecorder metricRecorder = mock(MetricRecorder.class);
    private final Map<String, Filter> nestedFilters = new HashMap<>();

    @Mock
    private Filter.Provider fakeProvider;
    @Mock
    private Filter.Provider fakeUnsupportedProvider;
    @Mock
    private Filter.Provider fakeFailingProvider;
    @Mock
    private Filter fakeFilter;
    @Mock
    private ClientInterceptor fakeClientInterceptor;
    @Mock
    private ServerInterceptor fakeServerInterceptor;
    @Mock
    private FilterConfig fakeConfig;

    @Before
    @SuppressWarnings("deprecation")
    public void setUp() {
      MockitoAnnotations.initMocks(this);
      System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");

      when(fakeProvider.typeUrls()).thenReturn(new String[]{FAKE_TYPE_URL});
      when(fakeProvider.isClientFilter()).thenReturn(true);
      when(fakeProvider.isServerFilter()).thenReturn(true);
      when(fakeConfig.typeUrl()).thenReturn(FAKE_TYPE_URL);
      ConfigOrError<? extends FilterConfig> configRes = ConfigOrError.fromConfig(fakeConfig);
      when(fakeProvider.parseFilterConfig(any(com.google.protobuf.Message.class), any()))
          .thenReturn((ConfigOrError) configRes);
      when(fakeProvider.newInstance(any(FilterContext.class))).thenReturn(fakeFilter);
      when(fakeFilter.buildClientInterceptor(any(), any(), any()))
          .thenReturn(fakeClientInterceptor);
      when(fakeFilter.buildServerInterceptor(any(), any())).thenReturn(fakeServerInterceptor);

      when(fakeUnsupportedProvider.typeUrls()).thenReturn(new String[]{FAKE_UNSUPPORTED_TYPE_URL});
      when(fakeUnsupportedProvider.isClientFilter()).thenReturn(false);
      when(fakeUnsupportedProvider.isServerFilter()).thenReturn(true);
      FilterConfig fakeUnsupportedConfig = mock(FilterConfig.class);
      when(fakeUnsupportedConfig.typeUrl()).thenReturn(FAKE_UNSUPPORTED_TYPE_URL);
      when(fakeUnsupportedProvider.parseFilterConfig(
          any(com.google.protobuf.Message.class), any()))
          .thenReturn((ConfigOrError) ConfigOrError.fromConfig(fakeUnsupportedConfig));

      when(fakeFailingProvider.typeUrls()).thenReturn(new String[]{FAKE_FAILING_PARSE_TYPE_URL});
      when(fakeFailingProvider.isClientFilter()).thenReturn(true);
      when(fakeFailingProvider.isServerFilter()).thenReturn(true);
      when(fakeFailingProvider.parseFilterConfig(any(com.google.protobuf.Message.class), any()))
          .thenReturn(ConfigOrError.fromError("Child filter config parsing failed intentionally"));

      registryLookup = typeUrl -> {
        if (FAKE_TYPE_URL.equals(typeUrl)) {
          return fakeProvider;
        }
        if (FAKE_UNSUPPORTED_TYPE_URL.equals(typeUrl)) {
          return fakeUnsupportedProvider;
        }
        if (FAKE_FAILING_PARSE_TYPE_URL.equals(typeUrl)) {
          return fakeFailingProvider;
        }
        return FilterRegistry.getDefaultRegistry().get(typeUrl);
      };
      provider = new CompositeFilter.Provider(registryLookup);
    }

    @After
    public void tearDown() {
      System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
    }

    private FilterConfigParseContext getFilterContext() {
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

    /**
     * Stands in for the resolver's filter registry: one instance per nested name and type,
     * created on first use and handed to the composite through {@link FilterContext}.
     */
    private Filter lookupNestedFilter(NamedFilterConfig config) {
      String key = config.filterStateKey();
      Filter filter = nestedFilters.get(key);
      if (filter == null) {
        filter = registryLookup.apply(config.filterConfig.typeUrl()).newInstance(
            FilterContext.create(config.name, metricRecorder, this::lookupNestedFilter));
        nestedFilters.put(key, filter);
      }
      return filter;
    }

    private CompositeFilter newFilter(String name) {
      return (CompositeFilter) provider.newInstance(
          FilterContext.create(name, metricRecorder, this::lookupNestedFilter));
    }

    private static ExtensionWithMatcher createExtensionWithMatcher(Matcher matcher) {
      return ExtensionWithMatcher.newBuilder()
          .setExtensionConfig(TypedExtensionConfig.newBuilder()
              .setName("composite")
              .setTypedConfig(Any.pack(Composite.getDefaultInstance()))
              .build())
          .setXdsMatcher(matcher)
          .build();
    }

    private MethodDescriptor<Void, Void> createMockMethod() {
      MethodDescriptor.Marshaller<Void> marshaller = mock(MethodDescriptor.Marshaller.class);
      return MethodDescriptor.<Void, Void>newBuilder()
          .setType(MethodDescriptor.MethodType.UNARY)
          .setFullMethodName("service/method")
          .setRequestMarshaller(marshaller)
          .setResponseMarshaller(marshaller)
          .build();
    }

    private static Matcher.OnMatch createExecuteAction(String childName, String typeUrl) {
      return createExecuteActionNamed("action_" + childName, childName, typeUrl);
    }

    /**
     * Builds an ExecuteFilterAction whose action name is chosen independently of the child filter
     * name, so that tests can construct two distinct actions that share a name.
     */
    private static Matcher.OnMatch createExecuteActionNamed(
        String actionName, String childName, String typeUrl) {
      return Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName(actionName)
              .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                  .setTypedConfig(TypedExtensionConfig.newBuilder()
                      .setName(childName)
                      .setTypedConfig(Any.newBuilder().setTypeUrl(typeUrl)))
                  .build())))
          .build();
    }

    /**
     * A Matcher must have a matcher_list or matcher_tree (A106). This one's single field matcher
     * keys on a header no test sends, so {@code onNoMatch} is what always runs.
     */
    private static Matcher.Builder matcherFallingThroughTo(Matcher.OnMatch onNoMatch) {
      Matcher.OnMatch skip = Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("skip_unused")
              .setTypedConfig(Any.pack(SkipFilter.getDefaultInstance())))
          .build();
      return Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("x-never-sent", "never", skip)))
          .setOnNoMatch(onNoMatch);
    }

    private static Matcher.Builder matcherFallingThroughTo(Matcher.OnMatch.Builder onNoMatch) {
      return matcherFallingThroughTo(onNoMatch.build());
    }

    /** A matcher whose single field matcher never matches and that has no on_no_match. */
    private static Matcher matcherNeverMatching() {
      return Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher(
                  "x-never-sent", "never", createExecuteAction("child", FAKE_TYPE_URL))))
          .build();
    }

    private static Matcher.MatcherList.FieldMatcher createHeaderFieldMatcher(
        String headerName, String headerValue, Matcher.OnMatch onMatch) {
      return Matcher.MatcherList.FieldMatcher.newBuilder()
          .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
              .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                  .setInput(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                      .setName("request_headers")
                      .setTypedConfig(Any.pack(HttpRequestHeaderMatchInput.newBuilder()
                          .setHeaderName(headerName)
                          .build()))
                      .build())
                  .setValueMatch(StringMatcher.newBuilder().setExact(headerValue).build())
                  .build())
              .build())
          .setOnMatch(onMatch)
          .build();
    }

    @Test
    public void providerMethodsCovered() {
      assertThat(provider.typeUrls()).asList().containsExactly(
          CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER,
          CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER_PER_ROUTE
      );
      assertThat(provider.isClientFilter()).isTrue();
      assertThat(provider.isServerFilter()).isTrue();
    }

    @Test
    public void parseFilterConfig_success() {
      Matcher.OnMatch matchAction = createExecuteAction("child", FAKE_TYPE_URL);
      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("foo", "bar", matchAction))
              .build())
          .build();

      ExtensionWithMatcher proto = createExtensionWithMatcher(matcher);
      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(Any.pack(proto), getFilterContext());

      assertThat(result.errorDetail).isNull();
      assertThat(result.config).isNotNull();
      assertThat(result.config.matcher).isNotNull();
      assertThat(Iterables.getOnlyElement(result.config.nestedFilterConfigs()).name)
          .isEqualTo("child");
    }

    @Test
    public void parseFilterConfig_actionNamesNotRequiredOrUnique() {
      // An action's `name` is documentation only: duplicate names, empty names, and identical
      // action protos across branches are all preserved independently on their matcher leaves.
      Matcher.OnMatch dupA = createExecuteActionNamed("dup", "childA", FAKE_TYPE_URL);
      Matcher.OnMatch dupB = createExecuteActionNamed("dup", "childB", FAKE_TYPE_URL);
      Matcher.OnMatch emptyC = createExecuteActionNamed("", "childC", FAKE_TYPE_URL);
      Matcher.OnMatch emptyD = createExecuteActionNamed("", "childD", FAKE_TYPE_URL);
      Matcher.OnMatch same = createExecuteActionNamed("same", "childE", FAKE_TYPE_URL);
      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("foo", "a", dupA))
              .addMatchers(createHeaderFieldMatcher("foo", "b", dupB))
              .addMatchers(createHeaderFieldMatcher("foo", "c", emptyC))
              .addMatchers(createHeaderFieldMatcher("foo", "d", emptyD))
              .addMatchers(createHeaderFieldMatcher("foo", "e1", same))
              .addMatchers(createHeaderFieldMatcher("foo", "e2", same))
              .build())
          .build();

      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(
              Any.pack(createExtensionWithMatcher(matcher)), getFilterContext());

      assertThat(result.errorDetail).isNull();
      List<String> childNames = new ArrayList<>();
      for (NamedFilterConfig nested : result.config.nestedFilterConfigs()) {
        childNames.add(nested.name);
      }
      assertThat(childNames)
          .containsExactly("childA", "childB", "childC", "childD", "childE", "childE");
    }

    @Test
    public void compositeFilterConfig_equalityAndToString() {
      ExtensionWithMatcher protoA = createExtensionWithMatcher(
          matcherFallingThroughTo(createExecuteAction("child_a", FAKE_TYPE_URL)).build());
      ExtensionWithMatcher protoB = createExtensionWithMatcher(
          matcherFallingThroughTo(createExecuteAction("child_b", FAKE_TYPE_URL)).build());
      ExtensionWithMatcher noMatcherProto = ExtensionWithMatcher.newBuilder()
          .setExtensionConfig(TypedExtensionConfig.newBuilder()
              .setName("composite")
              .setTypedConfig(Any.pack(Composite.getDefaultInstance())))
          .build();

      CompositeFilter.CompositeFilterConfig a1 =
          provider.parseFilterConfig(Any.pack(protoA), getFilterContext()).config;
      CompositeFilter.CompositeFilterConfig a2 =
          provider.parseFilterConfig(Any.pack(protoA), getFilterContext()).config;
      CompositeFilter.CompositeFilterConfig b =
          provider.parseFilterConfig(Any.pack(protoB), getFilterContext()).config;
      CompositeFilter.CompositeFilterConfig passthrough1 =
          provider.parseFilterConfig(Any.pack(noMatcherProto), getFilterContext()).config;
      CompositeFilter.CompositeFilterConfig passthrough2 =
          provider.parseFilterConfig(Any.pack(noMatcherProto), getFilterContext()).config;

      assertThat(a1).isNotSameInstanceAs(a2);
      assertThat(a1.equals(a1)).isTrue();
      assertThat(a1).isEqualTo(a2);
      assertThat(a1.hashCode()).isEqualTo(a2.hashCode());
      assertThat(a1).isNotEqualTo(b);
      assertThat(a1).isNotEqualTo(passthrough1);
      assertThat(a1.equals(new Object())).isFalse();
      assertThat(a1.equals(null)).isFalse();
      assertThat(a1.toString()).isEqualTo("CompositeFilterConfig{matcher=set}");

      assertThat(passthrough1).isEqualTo(passthrough2);
      assertThat(passthrough1.hashCode()).isEqualTo(passthrough2.hashCode());
      assertThat(passthrough1.toString()).isEqualTo("CompositeFilterConfig{matcher=none}");
    }

    @Test
    public void whenDisabled_reportedAsUnsupportedRatherThanFailingToParse() {
      System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
      try {
        // The resource layer honours the http_filter's is_optional flag when a filter is
        // unsupported, but treats a config parse error as a fatal NACK. Reporting "disabled" as
        // unsupported therefore lets an optional composite filter be skipped instead of rejecting
        // the entire listener.
        assertThat(provider.isClientFilter()).isFalse();
        assertThat(provider.isServerFilter()).isFalse();
      } finally {
        System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");
      }
    }

    private static Any buildRealNestedCompositeConfig(int compositeLevels) {
      Any current = Any.pack(HTTPFault.newBuilder()
          .setAbort(FaultAbort.newBuilder()
              .setGrpcStatus(Status.Code.ABORTED.value())
              .setPercentage(FractionalPercent.newBuilder()
                  .setNumerator(100)
                  .setDenominator(FractionalPercent.DenominatorType.HUNDRED)))
          .build());
      for (int i = compositeLevels - 1; i >= 0; i--) {
        Matcher.OnMatch action = Matcher.OnMatch.newBuilder()
            .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                .setName("level_" + i)
                .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                    .setTypedConfig(TypedExtensionConfig.newBuilder()
                        .setName("child_" + i)
                        .setTypedConfig(current))
                    .build())))
            .build();
        Matcher matcher = Matcher.newBuilder()
            .setMatcherList(Matcher.MatcherList.newBuilder()
                .addMatchers(createHeaderFieldMatcher("x-depth", String.valueOf(i), action)))
            .build();
        current = Any.pack(createExtensionWithMatcher(matcher));
      }
      return current;
    }

    @Test
    public void parseFilterConfig_withTypedStruct_childAndExtensionConfig() {
      com.google.protobuf.Struct struct = com.google.protobuf.Struct.newBuilder()
          .putFields("foo", com.google.protobuf.Value.newBuilder().setStringValue("bar").build())
          .build();
      Any udpaChild = Any.pack(TypedStruct.newBuilder()
          .setTypeUrl(FAKE_TYPE_URL)
          .setValue(struct)
          .build());
      Any xdsChild = Any.pack(com.github.xds.type.v3.TypedStruct.newBuilder()
          .setTypeUrl(FAKE_TYPE_URL)
          .setValue(struct)
          .build());
      Any udpaCompositeExt = Any.pack(TypedStruct.newBuilder()
          .setTypeUrl("type.googleapis.com/envoy.extensions.filters.http.composite.v3.Composite")
          .build());
      Any xdsCompositeExt = Any.pack(com.github.xds.type.v3.TypedStruct.newBuilder()
          .setTypeUrl("type.googleapis.com/envoy.extensions.filters.http.composite.v3.Composite")
          .build());

      Any[][] cases = {
          {udpaCompositeExt, udpaChild},
          {xdsCompositeExt, xdsChild},
      };
      for (Any[] testCase : cases) {
        ExecuteFilterAction action = ExecuteFilterAction.newBuilder()
            .setTypedConfig(TypedExtensionConfig.newBuilder()
                .setName("child")
                .setTypedConfig(testCase[1]))
            .build();
        Matcher matcher = matcherFallingThroughTo(Matcher.OnMatch.newBuilder()
            .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                .setName("action")
                .setTypedConfig(Any.pack(action))))
            .build();
        ExtensionWithMatcher proto = ExtensionWithMatcher.newBuilder()
            .setExtensionConfig(TypedExtensionConfig.newBuilder()
                .setName("composite")
                .setTypedConfig(testCase[0]))
            .setXdsMatcher(matcher)
            .build();

        ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
            provider.parseFilterConfig(Any.pack(proto), getFilterContext());
        assertThat(result.errorDetail).isNull();
      }
      verify(fakeProvider, times(2)).parseFilterConfig(eq(struct), any());
    }

    @Test
    public void parseFilterConfig_matcherWithoutListOrTree_rejected() {
      Matcher onNoMatchOnly = Matcher.newBuilder()
          .setOnNoMatch(createExecuteAction("child", FAKE_TYPE_URL))
          .build();
      Matcher nestedWithoutListOrTree = matcherFallingThroughTo(
          Matcher.OnMatch.newBuilder().setMatcher(onNoMatchOnly).build()).build();
      for (Matcher invalid : Arrays.asList(
          Matcher.getDefaultInstance(), onNoMatchOnly, nestedWithoutListOrTree)) {
        assertThat(provider.parseFilterConfig(
            Any.pack(createExtensionWithMatcher(invalid)), getFilterContext()).errorDetail)
            .contains("xds_matcher: no matcher_list or matcher_tree specified");
      }
      assertThat(provider.parseFilterConfigOverride(
          Any.pack(ExtensionWithMatcherPerRoute.newBuilder()
              .setXdsMatcher(Matcher.getDefaultInstance()).build()),
          getFilterContext()).errorDetail)
          .contains("xds_matcher: no matcher_list or matcher_tree specified");
    }

    @Test
    @SuppressWarnings("deprecation")
    public void parseFilterConfig_missingXdsMatcherIsAllowedAndOverridable() {
      // Unlike in the override, an absent top-level matcher is valid (deprecated `matcher` is
      // ignored per A103); the filter acts as a passthrough unless a per-route override supplies a
      // matcher.
      ExtensionWithMatcher proto = ExtensionWithMatcher.newBuilder()
          .setExtensionConfig(TypedExtensionConfig.newBuilder()
              .setName("composite")
              .setTypedConfig(Any.pack(Composite.getDefaultInstance())))
          .setMatcher(io.envoyproxy.envoy.config.common.matcher.v3.Matcher.getDefaultInstance())
          .build();

      ConfigOrError<CompositeFilter.CompositeFilterConfig> base =
          provider.parseFilterConfig(Any.pack(proto), getFilterContext());
      assertThat(base.errorDetail).isNull();
      assertThat(base.config.matcher).isNull();

      CompositeFilter filter = newFilter("composite");
      assertThat(filter.buildClientInterceptor(
          base.config, null, mock(ScheduledExecutorService.class))).isNull();
      assertThat(filter.buildServerInterceptor(base.config, null)).isNull();
      assertThat(filter.requiresRequestPayloadAccess(base.config, null)).isFalse();

      // Per-route override supplies a matcher on top of a null top-level matcher.
      Matcher overrideMatcher = matcherFallingThroughTo(
          createExecuteAction("override_child", FAKE_TYPE_URL)).build();
      ConfigOrError<CompositeFilter.CompositeFilterConfig> override =
          provider.parseFilterConfigOverride(
              Any.pack(ExtensionWithMatcherPerRoute.newBuilder()
                  .setXdsMatcher(overrideMatcher).build()),
              getFilterContext());
      assertThat(override.errorDetail).isNull();

      when(fakeFilter.requiresRequestPayloadAccess(any(), any())).thenReturn(true);
      assertThat(filter.requiresRequestPayloadAccess(base.config, override.config)).isTrue();

      ClientInterceptor clientInterceptor = filter.buildClientInterceptor(
          base.config, override.config, mock(ScheduledExecutorService.class));
      ClientCall childCall = mock(ClientCall.class);
      when(fakeClientInterceptor.interceptCall(any(), any(), any())).thenReturn(childCall);
      ClientCall<Void, Void> call = clientInterceptor.interceptCall(
          createMockMethod(), CallOptions.DEFAULT, mock(Channel.class));
      call.start(mock(ClientCall.Listener.class), new Metadata());
      verify(childCall).start(any(), any());

      ServerInterceptor serverInterceptor =
          filter.buildServerInterceptor(base.config, override.config);
      ServerCall serverCall = mock(ServerCall.class);
      when(serverCall.getMethodDescriptor()).thenReturn(createMockMethod());
      serverInterceptor.interceptCall(serverCall, new Metadata(), mock(ServerCallHandler.class));
      verify(fakeServerInterceptor).interceptCall(eq(serverCall), any(), any());
    }

    @Test
    public void clientInterceptor_noMatchFailsWithUnavailable() {
      Matcher matcher = matcherNeverMatching();
      ExtensionWithMatcher proto = createExtensionWithMatcher(matcher);

      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(Any.pack(proto), getFilterContext());

      CompositeFilter filter = newFilter("composite");
      ClientInterceptor interceptor = filter.buildClientInterceptor(result.config, null,
          mock(ScheduledExecutorService.class));

      Channel next = mock(Channel.class);
      MethodDescriptor<Void, Void> method = createMockMethod();
      ClientCall<Void, Void> call = interceptor.interceptCall(method, CallOptions.DEFAULT, next);

      ClientCall.Listener<Void> listener = mock(ClientCall.Listener.class);
      Metadata headers = new Metadata();
      call.start(listener, headers);

      verify(fakeClientInterceptor, never()).interceptCall(any(), any(), any());
      verify(next, never()).newCall(any(), any());

      ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
      verify(listener).onClose(statusCaptor.capture(), any(Metadata.class));
      assertThat(statusCaptor.getValue().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(statusCaptor.getValue().getDescription())
          .contains("no match found in composite filter");

      // Post-failure NOOP_CALL methods must not throw IllegalStateException("Not started").
      assertThat(call.isReady()).isFalse();
      call.request(1);
      call.sendMessage(null);
      call.setMessageCompression(false);
      call.halfClose();
      call.cancel("cancel", null);
    }

    @Test
    public void clientInterceptor_delegatesChain() {
      TypedExtensionConfig child1 = TypedExtensionConfig.newBuilder()
          .setName("child1")
          .setTypedConfig(Any.newBuilder()
              .setTypeUrl(FAKE_TYPE_URL)
              .setValue(Composite.getDefaultInstance().toByteString())
              .build())
          .build();
      TypedExtensionConfig child2 = TypedExtensionConfig.newBuilder()
          .setName("child2")
          .setTypedConfig(Any.newBuilder()
              .setTypeUrl(FAKE_TYPE_URL)
              .setValue(Composite.getDefaultInstance().toByteString())
              .build())
          .build();

      FilterChainConfiguration filterChain = FilterChainConfiguration.newBuilder()
          .addTypedConfig(child1)
          .addTypedConfig(child2)
          .build();

      Matcher.OnMatch matchAction = Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("action_chain")
              .setTypedConfig(Any.newBuilder()
                  .setTypeUrl("type.googleapis.com/envoy.extensions.filters.http.composite.v3"
                      + ".ExecuteFilterAction")
                  .setValue(ExecuteFilterAction.newBuilder()
                      .setFilterChain(filterChain)
                      .build().toByteString())
                  .build())
              .build())
          .build();

      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("foo", "bar", matchAction))
              .build())
          .build();

      ExtensionWithMatcher proto = createExtensionWithMatcher(matcher);
      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(Any.pack(proto), getFilterContext());

      // Nested interceptors are built when the composite interceptor is built, so stub before that.
      fakeClientInterceptor = mock(ClientInterceptor.class);
      when(fakeFilter.buildClientInterceptor(any(), any(), any()))
          .thenReturn(fakeClientInterceptor);

      org.mockito.Mockito.doAnswer(invocation -> {
        Channel nextArg = (Channel) invocation.getArguments()[2];
        return nextArg.newCall(
            (MethodDescriptor<?, ?>) invocation.getArguments()[0],
            (CallOptions) invocation.getArguments()[1]);
      }).when(fakeClientInterceptor).interceptCall(any(), any(), any());

      CompositeFilter filter = newFilter("composite");
      ClientInterceptor interceptor = filter.buildClientInterceptor(result.config, null,
          mock(ScheduledExecutorService.class));

      Channel next = mock(Channel.class);
      ClientCall nextCall = mock(ClientCall.class);
      when(next.newCall(any(), any())).thenReturn(nextCall);

      MethodDescriptor<Void, Void> method = createMockMethod();
      ClientCall<Void, Void> call = interceptor.interceptCall(method, CallOptions.DEFAULT, next);

      Metadata headers = new Metadata();
      headers.put(Metadata.Key.of("foo", Metadata.ASCII_STRING_MARSHALLER), "bar");

      call.start(mock(ClientCall.Listener.class), headers);

      verify(fakeFilter, times(2)).buildClientInterceptor(any(), any(), any());
      verify(fakeClientInterceptor, times(2)).interceptCall(any(), any(), any());
    }

    @Test
    public void clientInterceptor_samplePercentAlwaysFalse_skipsFilter() {
      Matcher.OnMatch matchAction = Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("action_sampled")
              .setTypedConfig(Any.newBuilder()
                  .setTypeUrl("type.googleapis.com/envoy.extensions.filters.http.composite.v3"
                      + ".ExecuteFilterAction")
                  .setValue(ExecuteFilterAction.newBuilder()
                      .setTypedConfig(TypedExtensionConfig.newBuilder()
                          .setName("child")
                          .setTypedConfig(Any.newBuilder()
                              .setTypeUrl(FAKE_TYPE_URL)
                              .setValue(Composite.getDefaultInstance().toByteString())
                              .build())
                          .build())
                      .setSamplePercent(RuntimeFractionalPercent.newBuilder()
                          .setDefaultValue(FractionalPercent.newBuilder()
                              .setNumerator(0)
                              .setDenominator(FractionalPercent.DenominatorType.HUNDRED)
                              .build())
                          .build())
                      .build().toByteString())
                  .build())
              .build())
          .build();

      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("foo", "bar", matchAction))
              .build())
          .build();

      ExtensionWithMatcher proto = createExtensionWithMatcher(matcher);
      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(Any.pack(proto), getFilterContext());

      CompositeFilter filter = newFilter("composite");
      ClientInterceptor interceptor = filter.buildClientInterceptor(result.config, null,
          mock(ScheduledExecutorService.class));

      Channel next = mock(Channel.class);
      ClientCall nextCall = mock(ClientCall.class);
      when(next.newCall(any(), any())).thenReturn(nextCall);

      MethodDescriptor<Void, Void> method = createMockMethod();
      Metadata headers = new Metadata();
      headers.put(Metadata.Key.of("foo", Metadata.ASCII_STRING_MARSHALLER), "bar");

      ClientCall<Void, Void> call = interceptor.interceptCall(method, CallOptions.DEFAULT, next);
      call.start(mock(ClientCall.Listener.class), headers);

      verify(fakeClientInterceptor, never()).interceptCall(any(), any(), any());
      verify(next).newCall(any(), any());
      verify(nextCall).start(any(), eq(headers));
    }

    @Test
    public void clientInterceptor_skipsOnSkipFilter() {
      Any skipActionAny = Any.newBuilder()
          .setTypeUrl("type.googleapis.com/envoy.extensions.filters.common.matcher.action.v3"
              + ".SkipFilter")
          .setValue(com.google.protobuf.ByteString.EMPTY)
          .build();

      Matcher.OnMatch matchAction = Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("action_skip")
              .setTypedConfig(skipActionAny)
              .build())
          .build();

      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("foo", "bar", matchAction))
              .build())
          .build();

      ExtensionWithMatcher proto = createExtensionWithMatcher(matcher);
      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(Any.pack(proto), getFilterContext());

      CompositeFilter filter = newFilter("composite");
      ClientInterceptor interceptor = filter.buildClientInterceptor(result.config, null,
          mock(ScheduledExecutorService.class));

      Channel next = mock(Channel.class);
      ClientCall nextCall = mock(ClientCall.class);
      when(next.newCall(any(), any())).thenReturn(nextCall);

      MethodDescriptor<Void, Void> method = createMockMethod();
      ClientCall<Void, Void> call = interceptor.interceptCall(method, CallOptions.DEFAULT, next);

      Metadata headers = new Metadata();
      headers.put(Metadata.Key.of("foo", Metadata.ASCII_STRING_MARSHALLER), "bar");

      call.start(mock(ClientCall.Listener.class), headers);

      verify(fakeClientInterceptor, never()).interceptCall(any(), any(), any());
      verify(next).newCall(any(), any());
      verify(nextCall).start(any(), eq(headers));
    }

    @Test
    public void clientInterceptor_unsupportedSideChildFilterFailsWithUnavailable() {
      Matcher.OnMatch matchAction = createExecuteAction("unsupported", FAKE_UNSUPPORTED_TYPE_URL);
      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("foo", "bar", matchAction))
              .build())
          .build();

      ExtensionWithMatcher proto = createExtensionWithMatcher(matcher);
      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(Any.pack(proto), getFilterContext());

      CompositeFilter filter = newFilter("composite");
      ClientInterceptor interceptor = filter.buildClientInterceptor(result.config, null,
          mock(ScheduledExecutorService.class));

      Channel next = mock(Channel.class);
      MethodDescriptor<Void, Void> method = createMockMethod();
      ClientCall<Void, Void> call = interceptor.interceptCall(method, CallOptions.DEFAULT, next);

      ClientCall.Listener<Void> listener = mock(ClientCall.Listener.class);
      Metadata headers = new Metadata();
      headers.put(Metadata.Key.of("foo", Metadata.ASCII_STRING_MARSHALLER), "bar");

      call.start(listener, headers);

      ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
      verify(listener).onClose(statusCaptor.capture(), any(Metadata.class));
      assertThat(statusCaptor.getValue().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(statusCaptor.getValue().getDescription())
          .contains("not supported on client side");
    }

    @Test
    @SuppressWarnings("unchecked")
    public void clientInterceptor_matcherThrows_failsWithUnavailable() {
      CompositeFilter filter = newFilter("composite");
      UnifiedMatcher<CompositeFilter.FilterDelegate> mockMatcher = mock(UnifiedMatcher.class);
      RuntimeException boom = new IllegalStateException("boom");
      when(mockMatcher.match(any())).thenThrow(boom);
      ClientInterceptor interceptor = filter.buildClientInterceptor(
          new CompositeFilter.CompositeFilterConfig(mockMatcher, null),
          null, mock(ScheduledExecutorService.class));

      Channel next = mock(Channel.class);
      ClientCall<Void, Void> call =
          interceptor.interceptCall(createMockMethod(), CallOptions.DEFAULT, next);
      ClientCall.Listener<Void> listener = mock(ClientCall.Listener.class);
      call.start(listener, new Metadata());

      verify(next, never()).newCall(any(), any());
      ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
      verify(listener).onClose(statusCaptor.capture(), any(Metadata.class));
      assertThat(statusCaptor.getValue().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(statusCaptor.getValue().getDescription())
          .isEqualTo("composite filter matcher evaluation failed");
      assertThat(statusCaptor.getValue().getCause()).isSameInstanceAs(boom);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void serverInterceptor_matcherThrows_failsWithUnavailable() {
      CompositeFilter filter = newFilter("composite");
      UnifiedMatcher<CompositeFilter.FilterDelegate> mockMatcher = mock(UnifiedMatcher.class);
      RuntimeException boom = new IllegalStateException("boom");
      when(mockMatcher.match(any())).thenThrow(boom);
      ServerInterceptor interceptor = filter.buildServerInterceptor(
          new CompositeFilter.CompositeFilterConfig(mockMatcher, null),
          null);

      ServerCall call = mock(ServerCall.class);
      when(call.getMethodDescriptor()).thenReturn(createMockMethod());
      ServerCallHandler next = mock(ServerCallHandler.class);

      assertThat(interceptor.interceptCall(call, new Metadata(), next)).isNotNull();

      verify(next, never()).startCall(any(), any());
      ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
      verify(call).close(statusCaptor.capture(), any(Metadata.class));
      assertThat(statusCaptor.getValue().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(statusCaptor.getValue().getDescription())
          .isEqualTo("composite filter matcher evaluation failed");
      assertThat(statusCaptor.getValue().getCause()).isSameInstanceAs(boom);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void clientInterceptor_callMethodsThrowBeforeStart() {
      CompositeFilter filter = newFilter("composite");
      UnifiedMatcher<CompositeFilter.FilterDelegate> mockMatcher = mock(UnifiedMatcher.class);
      ClientInterceptor interceptor = filter.buildClientInterceptor(
          new CompositeFilter.CompositeFilterConfig(mockMatcher, null),
          null, mock(ScheduledExecutorService.class));

      Channel next = mock(Channel.class);
      MethodDescriptor<Void, Void> method = createMockMethod();
      ClientCall<Void, Void> call = interceptor.interceptCall(method, CallOptions.DEFAULT, next);

      try {
        call.request(1);
        fail("Expected IllegalStateException");
      } catch (IllegalStateException e) {
        assertThat(e.getMessage()).isEqualTo("Not started");
      }

      try {
        call.halfClose();
        fail("Expected IllegalStateException");
      } catch (IllegalStateException e) {
        assertThat(e.getMessage()).isEqualTo("Not started");
      }

      try {
        call.sendMessage(null);
        fail("Expected IllegalStateException");
      } catch (IllegalStateException e) {
        assertThat(e.getMessage()).isEqualTo("Not started");
      }

      try {
        call.setMessageCompression(true);
        fail("Expected IllegalStateException");
      } catch (IllegalStateException e) {
        assertThat(e.getMessage()).isEqualTo("Not started");
      }

      // Cancel before start is allowed; a second cancel preserves the first reason.
      call.cancel("cancelled before start", null);
      call.cancel("second cancel", null);

      ClientCall.Listener<Void> listener = mock(ClientCall.Listener.class);
      call.start(listener, new Metadata());

      ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
      verify(listener).onClose(statusCaptor.capture(), any(Metadata.class));
      assertThat(statusCaptor.getValue().getCode()).isEqualTo(Status.Code.CANCELLED);
      assertThat(statusCaptor.getValue().getDescription()).contains("cancelled before start");
    }

    /** An override parsed by another filter is ignored, as C-core's GetOverrideConfig does. */
    @Test
    public void buildInterceptor_overrideOfAnotherFilterType_ignored() {
      Matcher.OnMatch baseAction = createExecuteAction("child", FAKE_TYPE_URL);
      Matcher baseMatcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("foo", "bar", baseAction))
              .build())
          .build();
      ConfigOrError<CompositeFilter.CompositeFilterConfig> baseResult =
          provider.parseFilterConfig(
              Any.pack(createExtensionWithMatcher(baseMatcher)), getFilterContext());
      FilterConfig foreignOverride = mock(FilterConfig.class);
      when(foreignOverride.typeUrl()).thenReturn("type.googleapis.com/some.other.Filter");

      CompositeFilter filter = newFilter("composite");
      ClientInterceptor interceptor = filter.buildClientInterceptor(
          baseResult.config, foreignOverride, mock(ScheduledExecutorService.class));
      assertThat(filter.buildServerInterceptor(baseResult.config, foreignOverride)).isNotNull();

      ClientCall childCall = mock(ClientCall.class);
      when(fakeClientInterceptor.interceptCall(any(), any(), any())).thenReturn(childCall);
      ClientCall<Void, Void> call = interceptor.interceptCall(
          createMockMethod(), CallOptions.DEFAULT, mock(Channel.class));
      Metadata headers = new Metadata();
      headers.put(Metadata.Key.of("foo", Metadata.ASCII_STRING_MARSHALLER), "bar");
      call.start(mock(ClientCall.Listener.class), headers);

      // The top-level matcher ran and selected the child.
      verify(childCall).start(any(), eq(headers));
    }

    @Test
    public void clientInterceptor_usesOverrideMatcher_overrideMatches() {
      Matcher.OnMatch baseAction = createExecuteAction("child", FAKE_TYPE_URL);
      Matcher baseMatcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("foo", "bar", baseAction))
              .build())
          .build();
      ExtensionWithMatcher baseProto = createExtensionWithMatcher(baseMatcher);
      ConfigOrError<CompositeFilter.CompositeFilterConfig> baseResult =
          provider.parseFilterConfig(Any.pack(baseProto), getFilterContext());

      Any skipActionAny = Any.newBuilder()
          .setTypeUrl("type.googleapis.com/envoy.extensions.filters.common.matcher.action.v3"
              + ".SkipFilter")
          .setValue(com.google.protobuf.ByteString.EMPTY)
          .build();
      Matcher.OnMatch overrideAction = Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("override_skip")
              .setTypedConfig(skipActionAny)
              .build())
          .build();
      Matcher overrideMatcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("foo", "bar", overrideAction))
              .build())
          .build();
      ExtensionWithMatcherPerRoute overrideProto = ExtensionWithMatcherPerRoute.newBuilder()
          .setXdsMatcher(overrideMatcher)
          .build();
      ConfigOrError<CompositeFilter.CompositeFilterConfig> overrideResult =
          provider.parseFilterConfigOverride(Any.pack(overrideProto), getFilterContext());

      CompositeFilter filter = newFilter("composite");
      ClientInterceptor interceptor = filter.buildClientInterceptor(
          baseResult.config, overrideResult.config, mock(ScheduledExecutorService.class));

      Channel next = mock(Channel.class);
      ClientCall nextCall = mock(ClientCall.class);
      when(next.newCall(any(), any())).thenReturn(nextCall);

      MethodDescriptor<Void, Void> method = createMockMethod();
      ClientCall<Void, Void> call = interceptor.interceptCall(method, CallOptions.DEFAULT, next);

      Metadata headers = new Metadata();
      headers.put(Metadata.Key.of("foo", Metadata.ASCII_STRING_MARSHALLER), "bar");
      call.start(mock(ClientCall.Listener.class), headers);

      verify(fakeClientInterceptor, never()).interceptCall(any(), any(), any());
      verify(next).newCall(any(), any());
      verify(nextCall).start(any(), eq(headers));
    }

    @Test
    public void clientInterceptor_usesOverrideMatcher_overrideNoMatchFails() {
      Matcher.OnMatch baseAction = createExecuteAction("child", FAKE_TYPE_URL);
      Matcher baseMatcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("foo", "bar", baseAction))
              .build())
          .build();
      ExtensionWithMatcher baseProto = createExtensionWithMatcher(baseMatcher);
      ConfigOrError<CompositeFilter.CompositeFilterConfig> baseResult =
          provider.parseFilterConfig(Any.pack(baseProto), getFilterContext());

      // Override matcher matches nothing the RPC sends
      Matcher overrideMatcher = matcherNeverMatching();
      ExtensionWithMatcherPerRoute overrideProto = ExtensionWithMatcherPerRoute.newBuilder()
          .setXdsMatcher(overrideMatcher)
          .build();
      ConfigOrError<CompositeFilter.CompositeFilterConfig> overrideResult =
          provider.parseFilterConfigOverride(Any.pack(overrideProto), getFilterContext());

      CompositeFilter filter = newFilter("composite");
      ClientInterceptor interceptor = filter.buildClientInterceptor(
          baseResult.config, overrideResult.config, mock(ScheduledExecutorService.class));

      Channel next = mock(Channel.class);
      MethodDescriptor<Void, Void> method = createMockMethod();
      ClientCall<Void, Void> call = interceptor.interceptCall(method, CallOptions.DEFAULT, next);

      ClientCall.Listener<Void> listener = mock(ClientCall.Listener.class);
      Metadata headers = new Metadata();
      headers.put(Metadata.Key.of("foo", Metadata.ASCII_STRING_MARSHALLER), "bar");
      call.start(listener, headers);

      verify(fakeClientInterceptor, never()).interceptCall(any(), any(), any());
      verify(next, never()).newCall(any(), any());
      ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
      verify(listener).onClose(statusCaptor.capture(), any(Metadata.class));
      assertThat(statusCaptor.getValue().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    }

    @Test
    public void serverInterceptor_noMatchFailsWithUnavailable() {
      Matcher matcher = matcherNeverMatching();
      ExtensionWithMatcher proto = createExtensionWithMatcher(matcher);

      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(Any.pack(proto), getFilterContext());

      CompositeFilter filter = newFilter("composite");
      ServerInterceptor interceptor = filter.buildServerInterceptor(result.config, null);

      ServerCall call = mock(ServerCall.class);
      when(call.getMethodDescriptor()).thenReturn(createMockMethod());

      ServerCallHandler next = mock(ServerCallHandler.class);
      Metadata headers = new Metadata();

      interceptor.interceptCall(call, headers, next);

      verify(fakeServerInterceptor, never()).interceptCall(any(), any(), any());
      verify(next, never()).startCall(any(), any());

      ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
      verify(call).close(statusCaptor.capture(), any(Metadata.class));
      assertThat(statusCaptor.getValue().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(statusCaptor.getValue().getDescription())
          .contains("no match found in composite filter");
    }

    @Test
    public void serverInterceptor_unsupportedSideChildFilterFailsWithUnavailable() {
      when(fakeUnsupportedProvider.isClientFilter()).thenReturn(true);
      when(fakeUnsupportedProvider.isServerFilter()).thenReturn(false);
      Matcher.OnMatch matchAction = createExecuteAction("unsupported", FAKE_UNSUPPORTED_TYPE_URL);
      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("foo", "bar", matchAction))
              .build())
          .build();

      ExtensionWithMatcher proto = createExtensionWithMatcher(matcher);
      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(Any.pack(proto), getFilterContext());

      CompositeFilter filter = newFilter("composite");
      ServerInterceptor interceptor = filter.buildServerInterceptor(result.config, null);

      ServerCall call = mock(ServerCall.class);
      when(call.getMethodDescriptor()).thenReturn(createMockMethod());

      ServerCallHandler next = mock(ServerCallHandler.class);
      Metadata headers = new Metadata();
      headers.put(Metadata.Key.of("foo", Metadata.ASCII_STRING_MARSHALLER), "bar");

      interceptor.interceptCall(call, headers, next);

      verify(fakeServerInterceptor, never()).interceptCall(any(), any(), any());
      verify(next, never()).startCall(any(), any());

      ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
      verify(call).close(statusCaptor.capture(), any(Metadata.class));
      assertThat(statusCaptor.getValue().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(statusCaptor.getValue().getDescription())
          .contains("not supported on server side");
    }

    @Test
    public void serverInterceptor_nestedFilterOutlivesRpcs() {
      Matcher.OnMatch matchAction = createExecuteAction("child", FAKE_TYPE_URL);
      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("foo", "bar", matchAction))
              .build())
          .build();

      ExtensionWithMatcher proto = createExtensionWithMatcher(matcher);
      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(Any.pack(proto), getFilterContext());

      CompositeFilter filter = newFilter("composite");
      ServerInterceptor interceptor = filter.buildServerInterceptor(result.config, null);

      ServerCall call = mock(ServerCall.class);
      when(call.getMethodDescriptor()).thenReturn(createMockMethod());

      ServerCall.Listener innerListener = mock(ServerCall.Listener.class);
      when(fakeServerInterceptor.interceptCall(any(), any(), any())).thenAnswer(invocation -> {
        ServerCallHandler handler = invocation.getArgument(2);
        return handler.startCall((ServerCall) invocation.getArgument(0),
            (Metadata) invocation.getArgument(1));
      });

      ServerCallHandler next = mock(ServerCallHandler.class);
      when(next.startCall(any(), any())).thenReturn(innerListener);

      Metadata headers = new Metadata();
      headers.put(Metadata.Key.of("foo", Metadata.ASCII_STRING_MARSHALLER), "bar");

      ServerCall.Listener listener = interceptor.interceptCall(call, headers, next);

      listener.onComplete();
      verify(fakeFilter, never()).close();

      listener.onCancel();
      verify(fakeFilter, never()).close();

      // A second RPC reuses the same nested filter instance rather than creating a new one.
      ServerCall call2 = mock(ServerCall.class);
      when(call2.getMethodDescriptor()).thenReturn(createMockMethod());
      ServerCall.Listener listener2 = interceptor.interceptCall(call2, headers, next);
      listener2.onCancel();
      verify(fakeFilter, never()).close();
      verify(fakeProvider, times(1)).newInstance(any());
    }

    /** Parses a top-level composite config whose single action runs the named nested filter. */
    private CompositeFilter.CompositeFilterConfig configWithChild(String childName) {
      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("foo", "bar",
                  createExecuteAction(childName, FAKE_TYPE_URL)))
              .build())
          .build();
      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(
              Any.pack(createExtensionWithMatcher(matcher)), getFilterContext());
      assertThat(result.errorDetail).isNull();
      return result.config;
    }

    @Test
    public void nestedFilter_lookedUpThroughFilterContext_neverClosedByComposite() {
      @SuppressWarnings("unchecked")
      Function<NamedFilterConfig, Filter> lookup = mock(Function.class);
      when(lookup.apply(any())).thenReturn(fakeFilter);
      CompositeFilter filter = (CompositeFilter) provider.newInstance(
          FilterContext.create("composite", metricRecorder, lookup));
      ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);

      // The top-level config and an ExtensionWithMatcherPerRoute override selecting another child.
      CompositeFilter.CompositeFilterConfig topLevel = configWithChild("child_a");
      CompositeFilter.CompositeFilterConfig routeOverride = configWithChild("child_b");
      filter.buildClientInterceptor(topLevel, null, scheduler);
      filter.buildClientInterceptor(topLevel, routeOverride, scheduler);
      filter.buildServerInterceptor(topLevel, routeOverride);

      // Every nested config is resolved through the lookup...
      for (NamedFilterConfig nested
          : Iterables.concat(topLevel.nestedFilterConfigs(), routeOverride.nestedFilterConfigs())) {
        verify(lookup, atLeastOnce()).apply(nested);
      }
      // ...and only through it: the composite neither creates nor retires nested instances, not
      // even when it is closed itself.
      filter.close();
      verify(fakeProvider, never()).newInstance(any());
      verify(fakeFilter, never()).close();
    }

    @Test
    public void samplePercent_evaluatesAllDenominators() {
      ThreadSafeRandom mockRandom = mock(ThreadSafeRandom.class);
      for (FractionalPercent percent : Arrays.asList(
          FractionalPercent.newBuilder()
              .setNumerator(50).setDenominator(FractionalPercent.DenominatorType.HUNDRED).build(),
          FractionalPercent.newBuilder()
              .setNumerator(5000)
              .setDenominator(FractionalPercent.DenominatorType.TEN_THOUSAND).build(),
          FractionalPercent.newBuilder()
              .setNumerator(500000)
              .setDenominator(FractionalPercent.DenominatorType.MILLION).build())) {
        CompositeFilter.FilterDelegate delegate = new CompositeFilter.FilterDelegate(
            Collections.emptyList(), null, null, percent, mockRandom);
        when(mockRandom.nextInt(1_000_000)).thenReturn(400_000);
        assertThat(delegate.shouldExecute()).isTrue();
        when(mockRandom.nextInt(1_000_000)).thenReturn(600_000);
        assertThat(delegate.shouldExecute()).isFalse();
      }
      // Numerator > denominator and unsigned uint32 values > Integer.MAX_VALUE clamp to 100%.
      for (FractionalPercent clamped : Arrays.asList(
          FractionalPercent.newBuilder()
              .setNumerator(200).setDenominator(FractionalPercent.DenominatorType.HUNDRED).build(),
          FractionalPercent.newBuilder()
              .setNumerator(-1)
              .setDenominator(FractionalPercent.DenominatorType.HUNDRED)
              .build())) {
        CompositeFilter.FilterDelegate delegate = new CompositeFilter.FilterDelegate(
            Collections.emptyList(), null, null, clamped, mockRandom);
        assertThat(delegate.shouldExecute()).isTrue();
      }
      verify(mockRandom, times(6)).nextInt(1_000_000);
    }

    @Test
    public void parseFilterConfig_invalidSamplePercent_nacks() {
      TypedExtensionConfig child = TypedExtensionConfig.newBuilder()
          .setName("child")
          .setTypedConfig(Any.newBuilder()
              .setTypeUrl(FAKE_TYPE_URL)
              .setValue(Composite.getDefaultInstance().toByteString()))
          .build();

      Matcher unknownDenom = matcherFallingThroughTo(Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("action_sampled")
              .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                  .setSamplePercent(RuntimeFractionalPercent.newBuilder()
                      .setDefaultValue(FractionalPercent.newBuilder()
                          .setNumerator(50)
                          .setDenominatorValue(9999)))
                  .setTypedConfig(child)
                  .build()))))
          .build();
      assertThat(provider.parseFilterConfig(
          Any.pack(createExtensionWithMatcher(unknownDenom)), getFilterContext()).errorDetail)
          .contains("Unknown denominator type");

      Matcher missingDefault = matcherFallingThroughTo(Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("action_sampled")
              .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                  .setSamplePercent(RuntimeFractionalPercent.newBuilder()
                      .setRuntimeKey("ignored_by_grpc"))
                  .setTypedConfig(child)
                  .build()))))
          .build();
      assertThat(provider.parseFilterConfig(
          Any.pack(createExtensionWithMatcher(missingDefault)), getFilterContext()).errorDetail)
          .contains("ExecuteFilterAction.sample_percent.default_value: field not set");
    }

    @Test
    public void filterRegistry_compositeFilterRegistered() {
      FilterRegistry registry = FilterRegistry.getDefaultRegistry();
      Filter.Provider provider1 = registry.get(CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER);
      assertThat(provider1).isInstanceOf(CompositeFilter.Provider.class);
      Filter.Provider provider2 =
          registry.get(CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER_PER_ROUTE);
      assertThat(provider2).isInstanceOf(CompositeFilter.Provider.class);
    }

    @Test
    public void clientInterceptor_streamingCall_delegatesAllMethods() {
      Matcher.OnMatch matchAction = createExecuteAction("child", FAKE_TYPE_URL);
      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("foo", "bar", matchAction))
              .build())
          .build();

      ExtensionWithMatcher proto = createExtensionWithMatcher(matcher);
      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(Any.pack(proto), getFilterContext());

      CompositeFilter filter = newFilter("composite");
      ClientInterceptor interceptor = filter.buildClientInterceptor(result.config, null,
          mock(ScheduledExecutorService.class));

      Channel next = mock(Channel.class);
      ClientCall childCall = mock(ClientCall.class);
      when(fakeClientInterceptor.interceptCall(any(), any(), any())).thenReturn(childCall);

      MethodDescriptor<Void, Void> method = createMockMethod();
      ClientCall<Void, Void> call = interceptor.interceptCall(method, CallOptions.DEFAULT, next);

      Metadata headers = new Metadata();
      headers.put(Metadata.Key.of("foo", Metadata.ASCII_STRING_MARSHALLER), "bar");

      ClientCall.Listener responseListener = mock(ClientCall.Listener.class);
      call.start(responseListener, headers);

      ArgumentCaptor<ClientCall.Listener> listenerCaptor =
          ArgumentCaptor.forClass(ClientCall.Listener.class);
      verify(childCall).start(listenerCaptor.capture(), eq(headers));

      // Test streaming call methods delegation
      when(childCall.isReady()).thenReturn(true);
      assertThat(call.isReady()).isTrue();

      call.request(5);
      verify(childCall).request(5);

      call.sendMessage(null);
      verify(childCall).sendMessage(null);

      call.setMessageCompression(true);
      verify(childCall).setMessageCompression(true);

      call.halfClose();
      verify(childCall).halfClose();

      call.cancel("abort", null);
      verify(childCall).cancel("abort", null);

      // Test response listener delegation
      ClientCall.Listener capturedListener = listenerCaptor.getValue();
      Metadata respHeaders = new Metadata();
      capturedListener.onHeaders(respHeaders);
      verify(responseListener).onHeaders(respHeaders);

      capturedListener.onMessage(null);
      verify(responseListener).onMessage(null);

      Metadata trailers = new Metadata();
      capturedListener.onClose(Status.OK, trailers);
      verify(responseListener).onClose(Status.OK, trailers);

      // The nested filter must survive the RPC; it is shared across RPCs.
      verify(fakeFilter, never()).close();
    }

    @Test
    public void filterContext_passesFilterNameAndMetricsRecorderToChild() {
      Matcher.OnMatch matchAction = createExecuteAction("my_child_filter", FAKE_TYPE_URL);
      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("foo", "bar", matchAction))
              .build())
          .build();

      ExtensionWithMatcher proto = createExtensionWithMatcher(matcher);
      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(Any.pack(proto), getFilterContext());

      CompositeFilter filter = newFilter("composite");
      ClientInterceptor interceptor = filter.buildClientInterceptor(result.config, null,
          mock(ScheduledExecutorService.class));

      // The child is instantiated while the interceptor is being built, not per RPC, and by the
      // registry the composite was given, so it gets the registry's context.
      ArgumentCaptor<FilterContext> contextCaptor = ArgumentCaptor.forClass(FilterContext.class);
      verify(fakeProvider).newInstance(contextCaptor.capture());
      // The child is told its own name, not the composite's.
      assertThat(contextCaptor.getValue().filterName()).isEqualTo("my_child_filter");
      assertThat(contextCaptor.getValue().metricsRecorder()).isSameInstanceAs(metricRecorder);

      Channel next = mock(Channel.class);
      when(fakeClientInterceptor.interceptCall(any(), any(), any()))
          .thenReturn(mock(ClientCall.class));

      MethodDescriptor<Void, Void> method = createMockMethod();
      ClientCall<Void, Void> call = interceptor.interceptCall(method, CallOptions.DEFAULT, next);

      Metadata headers = new Metadata();
      headers.put(Metadata.Key.of("foo", Metadata.ASCII_STRING_MARSHALLER), "bar");
      call.start(mock(ClientCall.Listener.class), headers);

      // Serving an RPC must not create another instance.
      verify(fakeProvider).newInstance(any(FilterContext.class));
    }

    @Test
    public void serverInterceptor_streamingCall_delegatesAllMethods() {
      Matcher.OnMatch matchAction = createExecuteAction("child", FAKE_TYPE_URL);
      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("foo", "bar", matchAction))
              .build())
          .build();

      ExtensionWithMatcher proto = createExtensionWithMatcher(matcher);
      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(Any.pack(proto), getFilterContext());

      CompositeFilter filter = newFilter("composite");
      ServerInterceptor interceptor = filter.buildServerInterceptor(result.config, null);

      ServerCall call = mock(ServerCall.class);
      when(call.getMethodDescriptor()).thenReturn(createMockMethod());

      ServerCall.Listener childListener = mock(ServerCall.Listener.class);
      when(fakeServerInterceptor.interceptCall(any(), any(), any())).thenReturn(childListener);

      Metadata headers = new Metadata();
      headers.put(Metadata.Key.of("foo", Metadata.ASCII_STRING_MARSHALLER), "bar");

      ServerCallHandler next = mock(ServerCallHandler.class);
      ServerCall.Listener listener = interceptor.interceptCall(call, headers, next);
      verify(fakeServerInterceptor).interceptCall(eq(call), eq(headers), eq(next));

      // Verify streaming message delegation
      listener.onMessage(null);
      verify(childListener).onMessage(null);

      listener.onHalfClose();
      verify(childListener).onHalfClose();

      listener.onReady();
      verify(childListener).onReady();

      // Completing the RPC must NOT tear down the nested filter: nested filters are long-lived
      // and shared across RPCs, just like top-level filters.
      listener.onComplete();
      verify(childListener).onComplete();
      verify(fakeFilter, never()).close();
    }

    @Test
    public void recursionDepth_enforcesEightLevelBound() {
      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher(
                  "h", "v", createExecuteAction("c", FAKE_TYPE_URL)))
              .build())
          .build();
      Any configAny = Any.pack(createExtensionWithMatcher(matcher));
      Any overrideAny = Any.pack(
          ExtensionWithMatcherPerRoute.newBuilder().setXdsMatcher(matcher).build());

      FilterConfigParseContext ctxDepth7 = getFilterContext().toBuilder().recursionDepth(7).build();
      FilterConfigParseContext ctxDepth8 = getFilterContext().toBuilder().recursionDepth(8).build();

      assertThat(provider.parseFilterConfig(configAny, ctxDepth7).errorDetail).isNull();
      assertThat(provider.parseFilterConfigOverride(overrideAny, ctxDepth7).errorDetail).isNull();
      assertThat(provider.parseFilterConfig(configAny, ctxDepth8).errorDetail)
          .contains("Maximum recursion depth of 8 exceeded");
      assertThat(provider.parseFilterConfigOverride(overrideAny, ctxDepth8).errorDetail)
          .contains("Maximum recursion depth of 8 exceeded");

      CompositeFilter.Provider realProvider = new CompositeFilter.Provider();
      assertThat(realProvider.parseFilterConfig(
          buildRealNestedCompositeConfig(8), getFilterContext()).errorDetail).isNull();
      assertThat(realProvider.parseFilterConfig(
          buildRealNestedCompositeConfig(9), getFilterContext()).errorDetail)
          .contains("Maximum recursion depth of 8 exceeded");
    }

    @Test
    public void keepMatching_rejectedEverywhereInMatcherTree() {
      com.github.xds.core.v3.TypedExtensionConfig headerInput =
          com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("request_headers")
              .setTypedConfig(Any.pack(
                  HttpRequestHeaderMatchInput.newBuilder().setHeaderName("h1").build()))
              .build();
      Matcher.OnMatch badAction = Matcher.OnMatch.newBuilder()
          .setKeepMatching(true)
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("act")
              .setTypedConfig(Any.newBuilder().setTypeUrl(EXECUTE_ACTION_TYPE_URL).build()))
          .build();

      Matcher exactTree = Matcher.newBuilder()
          .setMatcherTree(Matcher.MatcherTree.newBuilder()
              .setInput(headerInput)
              .setExactMatchMap(
                  Matcher.MatcherTree.MatchMap.newBuilder().putMap("key", badAction)))
          .build();
      Matcher prefixTree = Matcher.newBuilder()
          .setMatcherTree(Matcher.MatcherTree.newBuilder()
              .setInput(headerInput)
              .setPrefixMatchMap(
                  Matcher.MatcherTree.MatchMap.newBuilder().putMap("prefix/", badAction)))
          .build();
      Matcher onNoMatch = matcherFallingThroughTo(badAction).build();
      Matcher deeplyNested = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher(
                  "h", "v",
                  Matcher.OnMatch.newBuilder()
                      .setMatcher(Matcher.newBuilder()
                          .setMatcherTree(Matcher.MatcherTree.newBuilder()
                              .setInput(headerInput)
                              .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                                  .putMap("l1", Matcher.OnMatch.newBuilder()
                                      .setMatcher(matcherFallingThroughTo(
                                          Matcher.OnMatch.newBuilder()
                                              .setMatcher(prefixTree).build()).build())
                                      .build()))))
                      .build())))
          .build();

      for (Matcher badMatcher : Arrays.asList(exactTree, prefixTree, onNoMatch, deeplyNested)) {
        assertThat(provider.parseFilterConfig(
            Any.pack(createExtensionWithMatcher(badMatcher)), getFilterContext()).errorDetail)
            .contains("keep_matching is not permitted");
      }
    }

    @Test
    public void actionValidation_rejectsInvalidActionsAndChildFilters() {
      Object[][] cases = {
        {
          Any.newBuilder().setTypeUrl("type.googleapis.com/unknown.BogusAction").build(),
          "Expected ExecuteFilterAction or SkipFilter but got"
        },
        {
          Any.newBuilder().setTypeUrl(FAKE_TYPE_URL).build(),
          "Expected ExecuteFilterAction or SkipFilter but got: " + FAKE_TYPE_URL
        },
        {
          Any.pack(ExecuteFilterAction.getDefaultInstance()),
          "ExecuteFilterAction must specify either typed_config or filter_chain"
        },
        {
          Any.newBuilder()
              .setTypeUrl("type.googleapis.com/"
                  + "envoy.extensions.filters.common.matcher.action.v3.SkipFilter")
              .setValue(ByteString.copyFrom(new byte[]{(byte) 0xff, (byte) 0xff}))
              .build(),
          "Could not parse SkipFilter action"
        },
        {
          Any.newBuilder()
              .setTypeUrl(EXECUTE_ACTION_TYPE_URL)
              .setValue(ByteString.copyFrom(new byte[]{(byte) 0xff, (byte) 0xff}))
              .build(),
          "Could not parse ExecuteFilterAction"
        },
        {
          Any.pack(ExecuteFilterAction.newBuilder()
              .setTypedConfig(TypedExtensionConfig.newBuilder()
                  .setName("child")
                  .setTypedConfig(Any.newBuilder()
                      .setTypeUrl("type.googleapis.com/unregistered.Filter")))
              .build()),
          "Action filter not found: type.googleapis.com/unregistered.Filter"
        },
        {
          Any.pack(ExecuteFilterAction.newBuilder()
              .setTypedConfig(TypedExtensionConfig.newBuilder()
                  .setName("child")
                  .setTypedConfig(Any.newBuilder().setTypeUrl(FAKE_FAILING_PARSE_TYPE_URL)))
              .build()),
          "Failed to parse child filter [child]: Child filter config parsing failed intentionally"
        },
      };
      for (Object[] c : cases) {
        Matcher matcher = matcherFallingThroughTo(Matcher.OnMatch.newBuilder()
            .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                .setName("act")
                .setTypedConfig((Any) c[0])))
            .build();
        ConfigOrError<CompositeFilter.CompositeFilterConfig> res =
            provider.parseFilterConfig(
                Any.pack(createExtensionWithMatcher(matcher)), getFilterContext());
        assertThat(res.config).isNull();
        assertThat(res.errorDetail).contains((String) c[1]);
      }
    }

    @Test
    public void actionValidation_emptyFilterChain_acceptedAsNoOp() {
      Matcher matcher = matcherFallingThroughTo(Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("empty_chain_action")
              .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                  .setFilterChain(FilterChainConfiguration.getDefaultInstance())
                  .build()))))
          .build();
      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(
              Any.pack(createExtensionWithMatcher(matcher)), getFilterContext());
      assertThat(result.errorDetail).isNull();
      assertThat(result.config.nestedFilterConfigs()).isEmpty();

      CompositeFilter filter = newFilter("composite");
      ClientInterceptor clientInterceptor = filter.buildClientInterceptor(
          result.config, null, mock(ScheduledExecutorService.class));
      Channel nextChannel = mock(Channel.class);
      ClientCall nextCall = mock(ClientCall.class);
      when(nextChannel.newCall(any(), any())).thenReturn(nextCall);
      clientInterceptor.interceptCall(createMockMethod(), CallOptions.DEFAULT, nextChannel)
          .start(mock(ClientCall.Listener.class), new Metadata());
      verify(nextCall).start(any(), any());

      ServerInterceptor serverInterceptor = filter.buildServerInterceptor(result.config, null);
      ServerCall serverCall = mock(ServerCall.class);
      when(serverCall.getMethodDescriptor()).thenReturn(createMockMethod());
      ServerCallHandler nextHandler = mock(ServerCallHandler.class);
      serverInterceptor.interceptCall(serverCall, new Metadata(), nextHandler);
      verify(nextHandler).startCall(eq(serverCall), any(Metadata.class));
    }

    @Test
    public void terminalFilter_rejectedDirectlyInTypedStructOrCustomProvider() {
      Any directRouter = Any.pack(Router.getDefaultInstance());
      Any udpaRouter = Any.pack(TypedStruct.newBuilder()
          .setTypeUrl(RouterFilter.TYPE_URL).build());
      Any xdsRouter = Any.pack(com.github.xds.type.v3.TypedStruct.newBuilder()
          .setTypeUrl(RouterFilter.TYPE_URL).build());

      for (Any routerConfig : Arrays.asList(directRouter, udpaRouter, xdsRouter)) {
        Matcher single = matcherFallingThroughTo(Matcher.OnMatch.newBuilder()
            .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                .setName("act")
                .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                    .setTypedConfig(TypedExtensionConfig.newBuilder()
                        .setName("router").setTypedConfig(routerConfig))
                    .build()))))
            .build();
        assertThat(provider.parseFilterConfig(
            Any.pack(createExtensionWithMatcher(single)), getFilterContext()).errorDetail)
            .contains("Nested filter cannot be a terminal filter");
      }

      Matcher inChain = matcherFallingThroughTo(Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("act")
              .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                  .setFilterChain(FilterChainConfiguration.newBuilder()
                      .addTypedConfig(TypedExtensionConfig.newBuilder()
                          .setName("valid").setTypedConfig(Any.newBuilder()
                              .setTypeUrl(FAKE_TYPE_URL)))
                      .addTypedConfig(TypedExtensionConfig.newBuilder()
                          .setName("hidden_router").setTypedConfig(udpaRouter)))
                  .build()))))
          .build();
      assertThat(provider.parseFilterConfig(
          Any.pack(createExtensionWithMatcher(inChain)), getFilterContext()).errorDetail)
          .contains("Nested filter cannot be a terminal filter");

      when(fakeProvider.parseFilterConfig(any(com.google.protobuf.Message.class), any()))
          .thenReturn((ConfigOrError) ConfigOrError.fromConfig(RouterFilter.ROUTER_CONFIG));
      assertThat(provider.parseFilterConfig(
          Any.pack(createExtensionWithMatcher(
              matcherFallingThroughTo(createExecuteAction("child", FAKE_TYPE_URL)).build())),
          getFilterContext()).errorDetail)
          .contains("Nested filter cannot be a terminal filter");
    }

    @Test
    public void parseFilterConfig_corruptedTypedStructBytes_rejected() {
      for (String tsTypeUrl : Arrays.asList(
          "type.googleapis.com/udpa.type.v1.TypedStruct",
          "type.googleapis.com/xds.type.v3.TypedStruct")) {
        Matcher matcher = matcherFallingThroughTo(Matcher.OnMatch.newBuilder()
            .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                .setName("act")
                .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                    .setTypedConfig(TypedExtensionConfig.newBuilder()
                        .setName("bad_ts")
                        .setTypedConfig(Any.newBuilder()
                            .setTypeUrl(tsTypeUrl)
                            .setValue(ByteString.copyFrom(new byte[]{(byte) 0x80}))))
                    .build()))))
            .build();
        assertThat(provider.parseFilterConfig(
            Any.pack(createExtensionWithMatcher(matcher)), getFilterContext()).errorDetail)
            .contains("Failed to unpack TypedStruct");
      }
    }

    @Test
    public void envelopeValidation_rejectsMalformedInputs() {
      assertThat(provider.parseFilterConfig(
          Composite.getDefaultInstance(), getFilterContext()).errorDetail)
          .contains("Invalid message type:");
      assertThat(provider.parseFilterConfig(
          Any.newBuilder().setTypeUrl(RouterFilter.TYPE_URL).build(),
          getFilterContext()).errorDetail)
          .contains("Expected ExtensionWithMatcher but got: " + RouterFilter.TYPE_URL);
      assertThat(provider.parseFilterConfig(
          Any.newBuilder()
              .setTypeUrl(CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER)
              .setValue(ByteString.copyFrom(new byte[]{(byte) 0x80})).build(),
          getFilterContext()).errorDetail)
          .contains("Invalid proto:");
      for (ExtensionWithMatcher badExt : Arrays.asList(
          ExtensionWithMatcher.getDefaultInstance(),
          ExtensionWithMatcher.newBuilder()
              .setExtensionConfig(TypedExtensionConfig.newBuilder().setName("composite")).build(),
          ExtensionWithMatcher.newBuilder()
              .setExtensionConfig(TypedExtensionConfig.newBuilder()
                  .setName("composite")
                  .setTypedConfig(Any.newBuilder().setTypeUrl(RouterFilter.TYPE_URL))).build())) {
        assertThat(provider.parseFilterConfig(Any.pack(badExt), getFilterContext()).errorDetail)
            .contains("ExtensionWithMatcher.extension_config must contain an empty Composite");
      }

      assertThat(provider.parseFilterConfigOverride(
          Composite.getDefaultInstance(), getFilterContext()).errorDetail)
          .contains("Invalid message type:");
      assertThat(provider.parseFilterConfigOverride(
          Any.newBuilder().setTypeUrl(CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER).build(),
          getFilterContext()).errorDetail)
          .contains("Expected ExtensionWithMatcherPerRoute but got");
      assertThat(provider.parseFilterConfigOverride(
          Any.newBuilder()
              .setTypeUrl(CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER_PER_ROUTE)
              .setValue(ByteString.copyFrom(new byte[]{(byte) 0x80})).build(),
          getFilterContext()).errorDetail)
          .contains("Invalid proto:");
      assertThat(provider.parseFilterConfigOverride(
          Any.pack(ExtensionWithMatcherPerRoute.getDefaultInstance()),
          getFilterContext()).errorDetail)
          .contains("ExtensionWithMatcherPerRoute.xds_matcher must be set");
    }

    @Test
    public void collectDelegates_matcherTreeExactAndPrefixMapsAndNestedMatcher() {
      Matcher.OnMatch exactAction = createExecuteAction("exact_child", FAKE_TYPE_URL);
      Matcher.OnMatch nestedLeafAction = createExecuteAction("nested_child", FAKE_TYPE_URL);
      Matcher nestedMatcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("h2", "v2", nestedLeafAction)))
          .build();
      Matcher.OnMatch nestedOnMatch = Matcher.OnMatch.newBuilder()
          .setMatcher(nestedMatcher)
          .build();
      Matcher.OnMatch fallbackAction = createExecuteAction("fallback_child", FAKE_TYPE_URL);

      com.github.xds.core.v3.TypedExtensionConfig headerInput =
          com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("request_headers")
              .setTypedConfig(Any.pack(HttpRequestHeaderMatchInput.newBuilder()
                  .setHeaderName("h1")
                  .build()))
              .build();

      Matcher exactTreeMatcher = Matcher.newBuilder()
          .setMatcherTree(Matcher.MatcherTree.newBuilder()
              .setInput(headerInput)
              .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                  .putMap("exact_val", exactAction)
                  .putMap("nested_val", nestedOnMatch)))
          .setOnNoMatch(fallbackAction)
          .build();

      ConfigOrError<CompositeFilter.CompositeFilterConfig> exactRes =
          provider.parseFilterConfig(
              Any.pack(createExtensionWithMatcher(exactTreeMatcher)), getFilterContext());
      assertThat(exactRes.errorDetail).isNull();
      assertThat(exactRes.config.nestedFilterConfigs()).hasSize(3);

      Matcher.OnMatch prefixAction = createExecuteAction("prefix_child", FAKE_TYPE_URL);
      Matcher prefixTreeMatcher = Matcher.newBuilder()
          .setMatcherTree(Matcher.MatcherTree.newBuilder()
              .setInput(headerInput)
              .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                  .putMap("pre_", prefixAction)))
          .build();

      ConfigOrError<CompositeFilter.CompositeFilterConfig> prefixRes =
          provider.parseFilterConfig(
              Any.pack(createExtensionWithMatcher(prefixTreeMatcher)), getFilterContext());
      assertThat(prefixRes.errorDetail).isNull();
      assertThat(prefixRes.config.nestedFilterConfigs()).hasSize(1);
    }

    @Test
    public void startTwice_throwsIllegalState() {
      ClientInterceptor clientInterceptor = newFilter("composite").buildClientInterceptor(
          passthroughCompositeConfig(), null, mock(ScheduledExecutorService.class));
      ClientCall<Void, Void> call = clientInterceptor.interceptCall(
          createMockMethod(), CallOptions.DEFAULT, passthroughChannel());
      ClientCall.Listener<Void> listener = mock(ClientCall.Listener.class);
      call.start(listener, new Metadata());

      assertThrows(IllegalStateException.class, () -> call.start(listener, new Metadata()));
    }

    @Test
    public void nullChildInterceptor_passesThroughOnBothSides() {
      CompositeFilter.CompositeFilterConfig config = passthroughCompositeConfig();
      CompositeFilter filter = newFilter("composite");

      ServerInterceptor serverInterceptor = filter.buildServerInterceptor(config, null);
      ServerCall<Void, Void> serverCall = mock(ServerCall.class);
      when(serverCall.getMethodDescriptor()).thenReturn(createMockMethod());
      ServerCallHandler<Void, Void> nextHandler = mock(ServerCallHandler.class);
      serverInterceptor.interceptCall(serverCall, new Metadata(), nextHandler);
      verify(nextHandler).startCall(eq(serverCall), any(Metadata.class));

      ClientInterceptor clientInterceptor = filter.buildClientInterceptor(
          config, null, mock(ScheduledExecutorService.class));
      Channel nextChannel = mock(Channel.class);
      when(nextChannel.newCall(any(), any())).thenReturn(mock(ClientCall.class));
      ClientCall<Void, Void> call = clientInterceptor.interceptCall(
          createMockMethod(), CallOptions.DEFAULT, nextChannel);
      call.start(mock(ClientCall.Listener.class), new Metadata());
      verify(nextChannel).newCall(any(), any());
    }

    /**
     * A composite config whose matcher always runs a child filter that builds no interceptor on
     * either side, so the composite passes RPCs straight through.
     */
    private CompositeFilter.CompositeFilterConfig passthroughCompositeConfig() {
      when(fakeFilter.buildClientInterceptor(any(), any(), any())).thenReturn(null);
      when(fakeFilter.buildServerInterceptor(any(), any())).thenReturn(null);
      Matcher matcher = matcherFallingThroughTo(createExecuteAction("c1", FAKE_TYPE_URL))
          .build();
      ConfigOrError<CompositeFilter.CompositeFilterConfig> res = provider.parseFilterConfig(
          Any.pack(createExtensionWithMatcher(matcher)), getFilterContext());
      assertThat(res.errorDetail).isNull();
      return res.config;
    }

    private static Channel passthroughChannel() {
      return new Channel() {
        @Override
        public <ReqT, RespT> ClientCall<ReqT, RespT> newCall(
            MethodDescriptor<ReqT, RespT> m, CallOptions co) {
          return mock(ClientCall.class);
        }

        @Override
        public String authority() {
          return "default-auth";
        }
      };
    }

    /** C-core accepts an empty nested name; the instance is then keyed by its type alone. */
    @Test
    public void parseFilterConfig_nestedFilterEmptyName_accepted() {
      Matcher.OnMatch emptyNameAction = Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("execute_action")
              .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                  .setTypedConfig(TypedExtensionConfig.newBuilder()
                      .setName("")
                      .setTypedConfig(Any.newBuilder().setTypeUrl(FAKE_TYPE_URL)))
                  .build())))
          .build();
      Matcher matcher = matcherFallingThroughTo(emptyNameAction).build();

      ConfigOrError<CompositeFilter.CompositeFilterConfig> res =
          provider.parseFilterConfig(
              Any.pack(createExtensionWithMatcher(matcher)), getFilterContext());
      assertThat(res.errorDetail).isNull();
      NamedFilterConfig nested = Iterables.getOnlyElement(res.config.nestedFilterConfigs());
      assertThat(nested.name).isEmpty();
      assertThat(nested.filterStateKey()).isEqualTo("_" + FAKE_TYPE_URL);
    }

    /**
     * A repeated nested name is not an error: nested instances are keyed HCM-wide by name and
     * type, so a repeat simply selects the same instance. C-core accepts this too.
     */
    @Test
    public void parseFilterConfig_duplicateNameWithinFilterChain_accepted() {
      TypedExtensionConfig child = TypedExtensionConfig.newBuilder()
          .setName("dup_child")
          .setTypedConfig(Any.newBuilder().setTypeUrl(FAKE_TYPE_URL))
          .build();
      Matcher.OnMatch chainAction = Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("execute_chain")
              .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                  .setFilterChain(FilterChainConfiguration.newBuilder()
                      .addTypedConfig(child)
                      .addTypedConfig(child))
                  .build())))
          .build();
      Matcher matcher = matcherFallingThroughTo(chainAction).build();

      ConfigOrError<CompositeFilter.CompositeFilterConfig> res =
          provider.parseFilterConfig(
              Any.pack(createExtensionWithMatcher(matcher)), getFilterContext());
      assertThat(res.errorDetail).isNull();
      assertThat(res.config.nestedFilterConfigs()).hasSize(2);
    }

    /**
     * Sibling actions nesting the same name with different configs share one instance, and each
     * action builds it with its own config. A check here could not see a same-named top-level
     * filter, a sibling composite or an RDS override anyway, and C-core accepts this.
     */
    @Test
    public void parseFilterConfig_sameNameDifferentConfigAcrossActions_accepted() {
      Matcher.OnMatch action1 = Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("action_1")
              .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                  .setTypedConfig(TypedExtensionConfig.newBuilder()
                      .setName("shared_name")
                      .setTypedConfig(Any.newBuilder()
                          .setTypeUrl(FAKE_TYPE_URL)
                          .setValue(ByteString.copyFromUtf8("cfg-A"))))
                  .build())))
          .build();
      Matcher.OnMatch action2 = Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("action_2")
              .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                  .setTypedConfig(TypedExtensionConfig.newBuilder()
                      .setName("shared_name")
                      .setTypedConfig(Any.newBuilder()
                          .setTypeUrl(FAKE_TYPE_URL)
                          .setValue(ByteString.copyFromUtf8("cfg-B"))))
                  .build())))
          .build();
      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("h", "1", action1))
              .addMatchers(createHeaderFieldMatcher("h", "2", action2)))
          .build();

      ConfigOrError<CompositeFilter.CompositeFilterConfig> res =
          provider.parseFilterConfig(
              Any.pack(createExtensionWithMatcher(matcher)), getFilterContext());
      assertThat(res.errorDetail).isNull();
      assertThat(res.config.nestedFilterConfigs()).hasSize(2);

      CompositeFilter filter = newFilter("composite");
      filter.buildClientInterceptor(res.config, null, mock(ScheduledExecutorService.class));
      verify(fakeProvider, times(1)).newInstance(any(FilterContext.class));
      verify(fakeFilter, times(2)).buildClientInterceptor(any(), any(), any());
    }

    @Test
    public void clientDelegate_unsupportedSecondFilter_doesNotBuildOrLeakFirstFilterChannel() {
      System.setProperty("GRPC_EXPERIMENTAL_XDS_EXT_PROC_ON_CLIENT", "true");
      try {
        AtomicInteger createdChannels = new AtomicInteger();
        CachedChannelManager channelManager = new CachedChannelManager(cfg -> {
          createdChannels.incrementAndGet();
          ManagedChannel ch =
              InProcessChannelBuilder.forName("leaked-ext-proc").directExecutor().build();
          ch.shutdownNow();
          return ch;
        });

        ExternalProcessor extProcProto = ExternalProcessor.newBuilder()
            .setGrpcService(GrpcService.newBuilder()
                .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                    .setTargetUri("dns:///localhost:12345")
                    .addChannelCredentialsPlugin(Any.newBuilder()
                        .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                            + "channel_credentials.insecure.v3.InsecureCredentials")
                        .build())))
            .build();
        Matcher.OnMatch chainWithRbac = Matcher.OnMatch.newBuilder()
            .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                .setName("ext_proc_then_rbac")
                .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                    .setFilterChain(FilterChainConfiguration.newBuilder()
                        .addTypedConfig(TypedExtensionConfig.newBuilder()
                            .setName("ext_proc")
                            .setTypedConfig(Any.pack(extProcProto)))
                        .addTypedConfig(TypedExtensionConfig.newBuilder()
                            .setName("rbac")
                            .setTypedConfig(Any.pack(RBAC.getDefaultInstance()))))
                    .build())))
            .build();
        Matcher matcher = matcherFallingThroughTo(chainWithRbac).build();

        CompositeFilter.Provider realProvider = new CompositeFilter.Provider();
        ConfigOrError<CompositeFilter.CompositeFilterConfig> parsed =
            realProvider.parseFilterConfig(
                Any.pack(createExtensionWithMatcher(matcher)), getFilterContext());
        assertThat(parsed.errorDetail).isNull();

        Map<String, Filter> instances = new HashMap<>();
        Function<NamedFilterConfig, Filter> lookup = new Function<NamedFilterConfig, Filter>() {
          @Override
          public Filter apply(NamedFilterConfig cfg) {
            return instances.computeIfAbsent(cfg.filterStateKey(), key -> {
              FilterContext ctx = FilterContext.create(cfg.name, metricRecorder, this);
              if (ExternalProcessorFilter.TYPE_URL.equals(cfg.filterConfig.typeUrl())) {
                return new ExternalProcessorFilter(ctx, channelManager);
              }
              return FilterRegistry.getDefaultRegistry()
                  .get(cfg.filterConfig.typeUrl())
                  .newInstance(ctx);
            });
          }
        };
        // Pre-populate instances just like XdsNameResolver's activeFilters registry does.
        for (NamedFilterConfig nestedCfg : parsed.config.nestedFilterConfigs()) {
          Filter unused = lookup.apply(nestedCfg);
        }

        CompositeFilter composite = (CompositeFilter) realProvider.newInstance(
            FilterContext.create("composite", metricRecorder, lookup));
        ClientInterceptor interceptor = composite.buildClientInterceptor(
            parsed.config, null, mock(ScheduledExecutorService.class));

        // RBAC is unsupported on the client side, so ExternalProcessorFilter.buildClientInterceptor
        // must never be called for this chain and must not allocate a side-channel.
        assertThat(createdChannels.get()).isEqualTo(0);

        ClientCall<Void, Void> call = interceptor.interceptCall(
            createMockMethod(), CallOptions.DEFAULT, passthroughChannel());
        ClientCall.Listener<Void> listener = mock(ClientCall.Listener.class);
        call.start(listener, new Metadata());
        ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
        verify(listener).onClose(statusCaptor.capture(), any(Metadata.class));
        assertThat(statusCaptor.getValue().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(statusCaptor.getValue().getDescription())
            .isEqualTo("Filter rbac is not supported on client side");
      } finally {
        System.clearProperty("GRPC_EXPERIMENTAL_XDS_EXT_PROC_ON_CLIENT");
      }
    }

    @Test
    public void serverDelegate_unsupportedSecondFilter_doesNotClobberSharedFirstFilterState() {
      StatefulFilter.Provider statefulProvider = new StatefulFilter.Provider();
      Function<String, Filter.Provider> realPlusStateful = typeUrl -> {
        if (StatefulFilter.DEFAULT_TYPE_URL.equals(typeUrl)) {
          return statefulProvider;
        }
        return FilterRegistry.getDefaultRegistry().get(typeUrl);
      };
      CompositeFilter.Provider compositeProvider = new CompositeFilter.Provider(realPlusStateful);

      Any validServerCfg = Any.newBuilder()
          .setTypeUrl(StatefulFilter.DEFAULT_TYPE_URL)
          .setValue(ByteString.copyFromUtf8("valid-server-cfg"))
          .build();
      Any brokenChainCfg = Any.newBuilder()
          .setTypeUrl(StatefulFilter.DEFAULT_TYPE_URL)
          .setValue(ByteString.copyFromUtf8("broken-chain-cfg"))
          .build();
      Any clientOnlyFaultCfg = Any.pack(HTTPFault.getDefaultInstance());

      Matcher.OnMatch validAction = Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("valid_server_action")
              .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                  .setTypedConfig(TypedExtensionConfig.newBuilder()
                      .setName("shared_stateful")
                      .setTypedConfig(validServerCfg))
                  .build())))
          .build();
      Matcher.OnMatch brokenServerChain = Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("broken_server_action")
              .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                  .setFilterChain(FilterChainConfiguration.newBuilder()
                      .addTypedConfig(TypedExtensionConfig.newBuilder()
                          .setName("shared_stateful")
                          .setTypedConfig(brokenChainCfg))
                      .addTypedConfig(TypedExtensionConfig.newBuilder()
                          .setName("fault")
                          .setTypedConfig(clientOnlyFaultCfg)))
                  .build())))
          .build();
      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("x-branch", "valid", validAction))
              .addMatchers(createHeaderFieldMatcher("x-branch", "broken", brokenServerChain)))
          .build();

      ConfigOrError<CompositeFilter.CompositeFilterConfig> parsed =
          compositeProvider.parseFilterConfig(
              Any.pack(createExtensionWithMatcher(matcher)), getFilterContext());
      assertThat(parsed.errorDetail).isNull();

      Map<String, Filter> instances = new HashMap<>();
      Function<NamedFilterConfig, Filter> lookup = new Function<NamedFilterConfig, Filter>() {
        @Override
        public Filter apply(NamedFilterConfig cfg) {
          return instances.computeIfAbsent(cfg.filterStateKey(), key ->
              realPlusStateful.apply(cfg.filterConfig.typeUrl())
                  .newInstance(FilterContext.create(cfg.name, metricRecorder, this)));
        }
      };
      for (NamedFilterConfig nestedCfg : parsed.config.nestedFilterConfigs()) {
        Filter unused = lookup.apply(nestedCfg);
      }

      CompositeFilter composite = (CompositeFilter) compositeProvider.newInstance(
          FilterContext.create("composite", metricRecorder, lookup));
      ServerInterceptor unused = composite.buildServerInterceptor(parsed.config, null);

      StatefulFilter sharedInstance = statefulProvider.getInstance(0);
      assertThat(sharedInstance).isNotNull();
      assertThat(sharedInstance.lastCfg).contains("valid-server-cfg");
      assertThat(sharedInstance.lastCfg).doesNotContain("broken-chain-cfg");
    }

    @Test
    public void unstartedCompositeClientCall_toString_doesNotThrowNotStarted() {
      Matcher skipAll = matcherFallingThroughTo(
          Matcher.OnMatch.newBuilder()
              .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                  .setName("skip")
                  .setTypedConfig(Any.pack(SkipFilter.getDefaultInstance())))
              .build())
          .build();
      CompositeFilter.Provider realProvider = new CompositeFilter.Provider();
      ConfigOrError<CompositeFilter.CompositeFilterConfig> parsed =
          realProvider.parseFilterConfig(
              Any.pack(createExtensionWithMatcher(skipAll)), getFilterContext());
      assertThat(parsed.errorDetail).isNull();

      ClientInterceptor interceptor = new CompositeFilter(/* filterLookup= */ null)
          .buildClientInterceptor(parsed.config, null, mock(ScheduledExecutorService.class));
      ClientCall<Void, Void> call = interceptor.interceptCall(
          createMockMethod(), CallOptions.DEFAULT, passthroughChannel());

      assertThat(call.toString()).contains("delegate=null");

      call.start(mock(ClientCall.Listener.class), new Metadata());
      assertThat(call.toString()).doesNotContain("delegate=null");
    }

    @Test
    public void payloadAccess_reportsNestedFiltersOfEffectiveConfigOnly() {
      String requestTypeUrl = "type.googleapis.com/grpc.test.RequestPayloadFilter";
      String responseTypeUrl = "type.googleapis.com/grpc.test.ResponsePayloadFilter";
      StatefulFilter.Provider requestReader =
          new StatefulFilter.Provider(requestTypeUrl, true, false);
      StatefulFilter.Provider responseReader =
          new StatefulFilter.Provider(responseTypeUrl, false, true);
      Function<String, Filter.Provider> registry = typeUrl -> {
        if (requestTypeUrl.equals(typeUrl)) {
          return requestReader;
        }
        if (responseTypeUrl.equals(typeUrl)) {
          return responseReader;
        }
        return FilterRegistry.getDefaultRegistry().get(typeUrl);
      };
      CompositeFilter.Provider compositeProvider = new CompositeFilter.Provider(registry);
      Map<String, Filter> instances = new HashMap<>();
      Function<NamedFilterConfig, Filter> lookup = new Function<NamedFilterConfig, Filter>() {
        @Override
        public Filter apply(NamedFilterConfig cfg) {
          return instances.computeIfAbsent(cfg.filterStateKey(), key ->
              registry.apply(cfg.filterConfig.typeUrl())
                  .newInstance(FilterContext.create(cfg.name, metricRecorder, this)));
        }
      };
      CompositeFilter composite = (CompositeFilter) compositeProvider.newInstance(
          FilterContext.create("composite", metricRecorder, lookup));

      // Only the "read" branch needs the request payload; the other branch skips.
      Matcher topLevel = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(createHeaderFieldMatcher("x-branch", "read",
                  createExecuteAction("request_reader", requestTypeUrl)))
              .addMatchers(createHeaderFieldMatcher("x-branch", "skip",
                  Matcher.OnMatch.newBuilder()
                      .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                          .setName("skip")
                          .setTypedConfig(Any.pack(SkipFilter.getDefaultInstance())))
                      .build())))
          .build();
      ConfigOrError<CompositeFilter.CompositeFilterConfig> parsed =
          compositeProvider.parseFilterConfig(
              Any.pack(createExtensionWithMatcher(topLevel)), getFilterContext());
      assertThat(parsed.errorDetail).isNull();
      assertThat(composite.requiresRequestPayloadAccess(parsed.config, null)).isTrue();
      assertThat(composite.requiresResponsePayloadAccess(parsed.config, null)).isFalse();

      // A per-route override replaces the whole matcher tree, so only its nested filters count.
      ConfigOrError<CompositeFilter.CompositeFilterConfig> override =
          compositeProvider.parseFilterConfigOverride(
              Any.pack(ExtensionWithMatcherPerRoute.newBuilder()
                  .setXdsMatcher(matcherFallingThroughTo(
                      createExecuteAction("response_reader", responseTypeUrl)))
                  .build()),
              getFilterContext());
      assertThat(override.errorDetail).isNull();
      assertThat(composite.requiresRequestPayloadAccess(parsed.config, override.config)).isFalse();
      assertThat(composite.requiresResponsePayloadAccess(parsed.config, override.config)).isTrue();

      // With no matcher the composite builds no interceptor, so it needs no payload either.
      ConfigOrError<CompositeFilter.CompositeFilterConfig> noMatcher =
          compositeProvider.parseFilterConfig(
              Any.pack(ExtensionWithMatcher.newBuilder()
                  .setExtensionConfig(TypedExtensionConfig.newBuilder()
                      .setName("composite")
                      .setTypedConfig(Any.pack(Composite.getDefaultInstance())))
                  .build()),
              getFilterContext());
      assertThat(noMatcher.errorDetail).isNull();
      assertThat(composite.requiresRequestPayloadAccess(noMatcher.config, null)).isFalse();
      assertThat(composite.requiresResponsePayloadAccess(noMatcher.config, null)).isFalse();
    }

    @Test
    public void parseFilterConfig_matcherDepthExceeding16_rejectsBeforeParsingLeafChildFilters() {
      Matcher current = matcherFallingThroughTo(
          createExecuteAction("leaf", FAKE_TYPE_URL)).build();
      for (int i = 0; i < 17; i++) {
        current = matcherFallingThroughTo(
            Matcher.OnMatch.newBuilder().setMatcher(current).build()).build();
      }
      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(
              Any.pack(createExtensionWithMatcher(current)), getFilterContext());
      assertThat(result.config).isNull();
      assertThat(result.errorDetail).contains("Matcher tree depth exceeds limit of 16");
      verify(fakeProvider, never()).parseFilterConfig(any(), any());
    }

    @Test
    public void emptyNameUnsupportedSideAndPayloadAccess_usesTypeUrlAndSkipsUnsupportedDelegate() {
      Matcher matcher = matcherFallingThroughTo(
          createExecuteAction("", FAKE_UNSUPPORTED_TYPE_URL)).build();
      ConfigOrError<CompositeFilter.CompositeFilterConfig> parsed =
          provider.parseFilterConfig(
              Any.pack(createExtensionWithMatcher(matcher)), getFilterContext());
      assertThat(parsed.errorDetail).isNull();

      CompositeFilter filter = newFilter("composite");
      assertThat(filter.requiresRequestPayloadAccess(parsed.config, null)).isFalse();
      assertThat(filter.requiresResponsePayloadAccess(parsed.config, null)).isFalse();
      verify(fakeUnsupportedProvider, never()).newInstance(any(FilterContext.class));

      ClientInterceptor interceptor = filter.buildClientInterceptor(
          parsed.config, null, mock(ScheduledExecutorService.class));
      ClientCall<Void, Void> call =
          interceptor.interceptCall(createMockMethod(), CallOptions.DEFAULT, mock(Channel.class));
      ClientCall.Listener<Void> listener = mock(ClientCall.Listener.class);
      call.start(listener, new Metadata());

      ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
      verify(listener).onClose(statusCaptor.capture(), any(Metadata.class));
      assertThat(statusCaptor.getValue().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(statusCaptor.getValue().getDescription())
          .isEqualTo("Filter " + FAKE_UNSUPPORTED_TYPE_URL + " is not supported on client side");
    }

    @Test
    public void parseFilterConfig_flagDisabledNestedFilter_rejectedAtParseTime() {
      String previous = System.clearProperty("GRPC_EXPERIMENTAL_XDS_EXT_AUTHZ_ON_CLIENT");
      try {
        String extAuthzTypeUrl =
            "type.googleapis.com/envoy.extensions.filters.http.ext_authz.v3.ExtAuthz";
        Matcher matcher = matcherFallingThroughTo(
            createExecuteAction("disabled_authz", extAuthzTypeUrl)).build();
        ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
            provider.parseFilterConfig(
                Any.pack(createExtensionWithMatcher(matcher)), getFilterContext());
        assertThat(result.config).isNull();
        assertThat(result.errorDetail).contains("Action filter not found: " + extAuthzTypeUrl);
      } finally {
        if (previous != null) {
          System.setProperty("GRPC_EXPERIMENTAL_XDS_EXT_AUTHZ_ON_CLIENT", previous);
        }
      }
    }

    @Test
    public void parseFilterConfig_invalidSafeRegex_returnsError() {
      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                  .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                      .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                          .setInput(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                              .setName("request_headers")
                              .setTypedConfig(Any.pack(HttpRequestHeaderMatchInput.newBuilder()
                                  .setHeaderName("foo").build())))
                          .setValueMatch(StringMatcher.newBuilder()
                              .setSafeRegex(RegexMatcher.newBuilder().setRegex("[unclosed")))))
                  .setOnMatch(createExecuteAction("child", FAKE_TYPE_URL))))
          .build();
      ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
          provider.parseFilterConfig(
              Any.pack(createExtensionWithMatcher(matcher)), getFilterContext());
      assertThat(result.config).isNull();
      assertThat(result.errorDetail).contains("Failed to create matcher:");
    }

    @Test
    public void buildInterceptor_nullFilterLookupWithNestedFilter_throwsNpe() {
      CompositeFilter.CompositeFilterConfig config = configWithChild("child");
      CompositeFilter noLookup = new CompositeFilter(/* filterLookup= */ null);
      NullPointerException e = assertThrows(NullPointerException.class, () ->
          noLookup.buildClientInterceptor(config, null, mock(ScheduledExecutorService.class)));
      assertThat(e).hasMessageThat().contains("FilterContext.filterLookup()");
    }

    @Test
    public void celMatchContext_matchesPathMethodCallOptionsAndChannelAuthority() throws Exception {
      CelCompiler compiler = CelCompilerFactory.standardCelCompilerBuilder()
          .addVar("request", SimpleType.DYN)
          .build();
      CelAbstractSyntaxTree ast = compiler.compile(
          "request.method == 'POST' && request.path == '/service/method'"
              + " && request.host == 'expected-host'").getAst();
      CelMatcher celMatcher = CelMatcher.newBuilder()
          .setExprMatch(CelExpression.newBuilder()
              .setCelExprChecked(CelProtoAbstractSyntaxTree.fromCelAst(ast).toCheckedExpr()))
          .build();
      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                  .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                      .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                          .setInput(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                              .setTypedConfig(Any.pack(
                                  HttpAttributesCelMatchInput.getDefaultInstance())))
                          .setCustomMatch(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                              .setTypedConfig(Any.pack(celMatcher)))))
                  .setOnMatch(createExecuteAction("child", FAKE_TYPE_URL))))
          .build();
      CompositeFilter.CompositeFilterConfig config = provider.parseFilterConfig(
          Any.pack(createExtensionWithMatcher(matcher)), getFilterContext()).config;
      CompositeFilter filter = newFilter("composite");

      // Client: CallOptions authority takes precedence over channel authority.
      ClientInterceptor clientInterceptor = filter.buildClientInterceptor(
          config, null, mock(ScheduledExecutorService.class));
      ClientCall childCall = mock(ClientCall.class);
      when(fakeClientInterceptor.interceptCall(any(), any(), any())).thenReturn(childCall);
      Channel next = mock(Channel.class);
      when(next.authority()).thenReturn("wrong-channel-host");
      clientInterceptor.interceptCall(
              createMockMethod(), CallOptions.DEFAULT.withAuthority("expected-host"), next)
          .start(mock(ClientCall.Listener.class), new Metadata());
      verify(childCall, times(1)).start(any(), any());

      // Client: falls back to channel authority when CallOptions has none.
      when(next.authority()).thenReturn("expected-host");
      clientInterceptor.interceptCall(createMockMethod(), CallOptions.DEFAULT, next)
          .start(mock(ClientCall.Listener.class), new Metadata());
      verify(childCall, times(2)).start(any(), any());

      // Server: matches call.getAuthority().
      ServerInterceptor serverInterceptor = filter.buildServerInterceptor(config, null);
      ServerCall serverCall = mock(ServerCall.class);
      when(serverCall.getMethodDescriptor()).thenReturn(createMockMethod());
      when(serverCall.getAuthority()).thenReturn("expected-host");
      serverInterceptor.interceptCall(serverCall, new Metadata(), mock(ServerCallHandler.class));
      verify(fakeServerInterceptor).interceptCall(eq(serverCall), any(), any());
    }

    @Test
    public void matcherTree_exactAndPrefixMatch_routesRpcsToSelectedBranch() {
      com.github.xds.core.v3.TypedExtensionConfig headerInput =
          com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("request_headers")
              .setTypedConfig(Any.pack(
                  HttpRequestHeaderMatchInput.newBuilder().setHeaderName("x-route").build()))
              .build();
      Matcher.OnMatch skip = Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName("skip")
              .setTypedConfig(Any.pack(SkipFilter.getDefaultInstance())))
          .build();
      Matcher.OnMatch runChild = createExecuteAction("child", FAKE_TYPE_URL);

      Matcher exactTree = Matcher.newBuilder()
          .setMatcherTree(Matcher.MatcherTree.newBuilder()
              .setInput(headerInput)
              .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                  .putMap("run", runChild)
                  .putMap("bypass", skip)))
          .build();
      Matcher prefixTree = Matcher.newBuilder()
          .setMatcherTree(Matcher.MatcherTree.newBuilder()
              .setInput(headerInput)
              .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                  .putMap("/admin", runChild)
                  .putMap("/public", skip)))
          .build();

      CompositeFilter filter = newFilter("composite");
      Metadata.Key<String> key = Metadata.Key.of("x-route", Metadata.ASCII_STRING_MARSHALLER);
      for (Object[] tc : new Object[][] {{exactTree, "run", "bypass"},
          {prefixTree, "/admin/users", "/public/home"}}) {
        CompositeFilter.CompositeFilterConfig cfg = provider.parseFilterConfig(
            Any.pack(createExtensionWithMatcher((Matcher) tc[0])), getFilterContext()).config;
        ServerInterceptor interceptor = filter.buildServerInterceptor(cfg, null);

        ServerCall matchCall = mock(ServerCall.class);
        when(matchCall.getMethodDescriptor()).thenReturn(createMockMethod());
        Metadata runHeaders = new Metadata();
        runHeaders.put(key, (String) tc[1]);
        interceptor.interceptCall(matchCall, runHeaders, mock(ServerCallHandler.class));
        verify(fakeServerInterceptor).interceptCall(eq(matchCall), eq(runHeaders), any());

        ServerCall skipCall = mock(ServerCall.class);
        when(skipCall.getMethodDescriptor()).thenReturn(createMockMethod());
        Metadata skipHeaders = new Metadata();
        skipHeaders.put(key, (String) tc[2]);
        ServerCallHandler next = mock(ServerCallHandler.class);
        interceptor.interceptCall(skipCall, skipHeaders, next);
        verify(next).startCall(eq(skipCall), eq(skipHeaders));
      }
    }
  }

  @RunWith(JUnit4.class)
  public static class ClientE2eTest {

    private static final String SERVER_HOST_NAME = "test-server";
    private static final String RDS_NAME = "route-config.googleapis.com";
    private static final String CLUSTER_NAME = "cluster0";
    private static final String COMPOSITE_FILTER_NAME = "composite-filter";
    private static final String HTTP_CONNECTION_MANAGER_TYPE_URL =
        "type.googleapis.com/envoy.extensions.filters.network.http_connection_manager.v3"
            + ".HttpConnectionManager";

    private static final Metadata.Key<String> MATCH_HEADER =
        Metadata.Key.of("x-composite-match", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> OTHER_HEADER =
        Metadata.Key.of("x-composite-other", Metadata.ASCII_STRING_MARSHALLER);

    /** The response {@link DataPlaneRule}'s echo server sends when an RPC gets through. */
    private static final SimpleResponse EXPECTED_RESPONSE = SimpleResponse.newBuilder()
        .setResponseMessage("Hi, xDS! Authority= " + SERVER_HOST_NAME)
        .build();

    @Rule(order = 0)
    public ControlPlaneRule controlPlane = new ControlPlaneRule();

    @Rule(order = 1)
    public DataPlaneRule dataPlane = new DataPlaneRule(controlPlane);

    /** Created on first use by {@link #stub()}; {@link DataPlaneRule} shuts it down. */
    private ManagedChannel channel;

    /**
     * A103: "Support for the composite filter will be guarded by the
     * GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER environment variable."
     *
     * <p>This must be set before the JUnit rules run, because {@link DataPlaneRule} starts the xDS
     * server and parses its LDS during {@code starting()}.
     */
    @BeforeClass
    public static void enableCompositeFilter() {
      System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");
    }

    @AfterClass
    public static void disableCompositeFilter() {
      System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
    }

    // ---------------------------------------------------------------------------------------------
    // A103: "If the matcher tree does not find a match, the RPC will be failed with UNAVAILABLE
    // status."
    // ---------------------------------------------------------------------------------------------

    @Test
    public void noMatch_rpcFailsWithUnavailable() {
      pushCompositeConfig(matcherOnHeader("run", executeAction("fault", faultAbort(Status.Code
          .PERMISSION_DENIED))));

      // The matcher keys off MATCH_HEADER; this RPC does not carry it, so nothing matches.
      StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
          () -> callWithoutHeaders());

      assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(e.getStatus().getDescription()).contains("no match found in composite filter");
    }

    // ---------------------------------------------------------------------------------------------
    // A103: "If the matcher tree finds a SkipFilter match, the filter will simply pass the RPC
    // through to the next filter (the one after the composite filter), without delegating to any
    // nested filters."
    // ---------------------------------------------------------------------------------------------

    @Test
    public void skipFilterAction_rpcPassesThrough() {
      pushCompositeConfig(matcherOnHeader("run", skipAction()));

      assertThat(callWithMatchHeader()).isEqualTo(EXPECTED_RESPONSE);
    }

    // ---------------------------------------------------------------------------------------------
    // A103: "if the RPC *is* sampled, the RPC will be passed to the nested filter chain before
    // sent to the next filter".  sample_percent is unset here, and A103 says of it: "Optional; if
    // unset, the specified filter(s) are always executed."
    // ---------------------------------------------------------------------------------------------

    @Test
    public void executeFilterAction_matched_nestedFilterRuns() {
      pushCompositeConfig(matcherOnHeader("run",
          executeAction("fault", faultAbort(Status.Code.PERMISSION_DENIED))));

      StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
          () -> callWithMatchHeader());

      assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    }

    // ---------------------------------------------------------------------------------------------
    // A103: "for each RPC, a random number will be generated between 0 and 100, and if that number
    // is less than the specified threshold, the specified filter(s) will be executed."  At 0% no
    // random number can be below the threshold, so the filter must never run; A103: "If the RPC is
    // not sampled, then the filter will pass the RPC through to the next filter ... without
    // delegating to any nested filters."
    // ---------------------------------------------------------------------------------------------

    @Test
    public void samplePercentZero_nestedFilterNeverRuns() {
      pushCompositeConfig(matcherOnHeader("run",
          executeActionSampled("fault", 0, faultAbort(Status.Code.PERMISSION_DENIED))));

      assertThat(callWithMatchHeader()).isEqualTo(EXPECTED_RESPONSE);
    }

    @Test
    public void samplePercentHundred_nestedFilterAlwaysRuns() {
      pushCompositeConfig(matcherOnHeader("run",
          executeActionSampled("fault", 100, faultAbort(Status.Code.PERMISSION_DENIED))));

      StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
          () -> callWithMatchHeader());

      assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    }

    // ---------------------------------------------------------------------------------------------
    // A103 on filter_chain: "This specifies a chain of filters to call, in order."
    //
    // Both filters in the chain abort, with different status codes. Whichever runs first terminates
    // the RPC, so the resulting status code names the filter that ran first. "In order" means that
    // must be the one listed first.
    // ---------------------------------------------------------------------------------------------

    @Test
    public void filterChain_callsFiltersInConfiguredOrder() {
      pushCompositeConfig(matcherOnHeader("run", executeActionChain("chain",
          faultAbort(Status.Code.PERMISSION_DENIED),   // listed first -> must run first
          faultAbort(Status.Code.RESOURCE_EXHAUSTED))));

      StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
          () -> callWithMatchHeader());

      assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    }

    // ---------------------------------------------------------------------------------------------
    // A103 on ExtensionWithMatcherPerRoute: "The value of this field will replace the value of the
    // field in the top-level config."
    //
    // Replacement, not merge: after the override is applied the top-level matcher must have no
    // effect at all, so an RPC that the top-level matcher would have matched now finds no match.
    // ---------------------------------------------------------------------------------------------

    @Test
    public void perRouteOverride_replacesTopLevelMatcher() {
      // Top level matches MATCH_HEADER; the override matches OTHER_HEADER instead.
      Matcher topLevel = matcherOnHeader("run",
          executeAction("fault", faultAbort(Status.Code.PERMISSION_DENIED)));
      Matcher override = matcherOnOtherHeader("run",
          executeAction("fault", faultAbort(Status.Code.RESOURCE_EXHAUSTED)));

      pushCompositeConfig(topLevel);
      pushRouteOverride(override);

      // The override's matcher is in force, so the override's nested filter runs.
      StatusRuntimeException overridden = assertThrows(StatusRuntimeException.class,
          () -> callWithHeader(OTHER_HEADER, "run"));
      assertThat(overridden.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);

      // The top-level matcher was replaced, not merged, so its header no longer matches anything.
      StatusRuntimeException replaced = assertThrows(StatusRuntimeException.class,
          () -> callWithMatchHeader());
      assertThat(replaced.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    }

    // ---------------------------------------------------------------------------------------------
    // A103: "if a nested filter chain includes a filter that is not supported on the side that
    // running on, we will fail the RPC with status UNAVAILABLE."
    //
    // RBAC is a server-side-only filter, nested here inside a client-side composite filter.
    // ---------------------------------------------------------------------------------------------

    @Test
    public void multiBranchSideMismatchAndSampling_isolatesBranches() {
      Matcher multiBranch = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(fieldMatcherOnHeader(MATCH_HEADER.name(), "healthy",
                  executeAction("fault", faultAbort(Status.Code.ABORTED))))
              .addMatchers(fieldMatcherOnHeader(MATCH_HEADER.name(), "unsampled-rbac",
                  executeActionSampled("rbac-zero", 0, Any.pack(RBAC.getDefaultInstance()))))
              .addMatchers(fieldMatcherOnHeader(MATCH_HEADER.name(), "sampled-rbac",
                  executeActionSampled("rbac-hundred", 100, Any.pack(RBAC.getDefaultInstance()))))
              .addMatchers(fieldMatcherOnHeader(MATCH_HEADER.name(), "fault-then-rbac",
                  executeActionChain("mixed",
                      faultAbort(Status.Code.PERMISSION_DENIED),
                      Any.pack(RBAC.getDefaultInstance())))))
          .build();
      pushCompositeConfig(multiBranch);

      // 1. Healthy sibling branch executes normally.
      StatusRuntimeException healthyErr = assertThrows(StatusRuntimeException.class,
          () -> callWithHeader(MATCH_HEADER, "healthy"));
      assertThat(healthyErr.getStatus().getCode()).isEqualTo(Status.Code.ABORTED);

      // 2. 0%-sampled unsupported-side filter passes through without failing.
      assertThat(callWithHeader(MATCH_HEADER, "unsampled-rbac")).isEqualTo(EXPECTED_RESPONSE);

      // 3. 100%-sampled unsupported-side filter fails with UNAVAILABLE.
      StatusRuntimeException sampledErr = assertThrows(StatusRuntimeException.class,
          () -> callWithHeader(MATCH_HEADER, "sampled-rbac"));
      assertThat(sampledErr.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(sampledErr.getStatus().getDescription())
          .contains("Filter rbac-hundred is not supported on client side");

      // 4. [supported FaultFilter, unsupported RBAC] fails with UNAVAILABLE for RBAC rather than
      // running FaultFilter's PERMISSION_DENIED abort.
      StatusRuntimeException mixedErr = assertThrows(StatusRuntimeException.class,
          () -> callWithHeader(MATCH_HEADER, "fault-then-rbac"));
      assertThat(mixedErr.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(mixedErr.getStatus().getDescription())
          .contains("Filter mixed-1 is not supported on client side");
    }

    @Test
    public void nestedCompositeFilter_executesTwoLevelMatcherOnRealRpc() {
      ExtensionWithMatcher innerComposite = ExtensionWithMatcher.newBuilder()
          .setExtensionConfig(TypedExtensionConfig.newBuilder()
              .setName("inner-composite")
              .setTypedConfig(Any.pack(Composite.getDefaultInstance())))
          .setXdsMatcher(matcherOnOtherHeader("inner-run",
              executeAction("inner-fault", faultAbort(Status.Code.RESOURCE_EXHAUSTED))))
          .build();

      pushCompositeConfig(matcherOnHeader("outer-run",
          executeAction("inner-composite", Any.pack(innerComposite))));

      // Outer matches, inner matches -> inner FaultFilter aborts with RESOURCE_EXHAUSTED.
      Metadata bothHeaders = new Metadata();
      bothHeaders.put(MATCH_HEADER, "outer-run");
      bothHeaders.put(OTHER_HEADER, "inner-run");
      StatusRuntimeException matchedErr = assertThrows(StatusRuntimeException.class,
          () -> stub().withInterceptors(MetadataUtils.newAttachHeadersInterceptor(bothHeaders))
              .unaryRpc(SimpleRequest.getDefaultInstance()));
      assertThat(matchedErr.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);

      // Outer matches, inner has no match -> inner composite fails RPC with UNAVAILABLE.
      StatusRuntimeException innerNoMatch = assertThrows(StatusRuntimeException.class,
          () -> callWithHeader(MATCH_HEADER, "outer-run"));
      assertThat(innerNoMatch.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(innerNoMatch.getStatus().getDescription())
          .contains("no match found in composite filter");
    }

    @Test
    public void duplicateAndEmptyActionNamesAndFilterChainPrecedence_dispatchCorrectly() {
      Matcher.OnMatch dupFirst = action("dup", Any.pack(ExecuteFilterAction.newBuilder()
          .setTypedConfig(TypedExtensionConfig.newBuilder()
              .setName("fault-a")
              .setTypedConfig(faultAbort(Status.Code.PERMISSION_DENIED)))
          .build()));
      Matcher.OnMatch dupSecond = action("dup", Any.pack(ExecuteFilterAction.newBuilder()
          .setTypedConfig(TypedExtensionConfig.newBuilder()
              .setName("fault-b")
              .setTypedConfig(faultAbort(Status.Code.RESOURCE_EXHAUSTED)))
          .build()));
      Matcher.OnMatch emptyNameAbort = action("", Any.pack(ExecuteFilterAction.newBuilder()
          .setTypedConfig(TypedExtensionConfig.newBuilder()
              .setName("")
              .setTypedConfig(faultAbort(Status.Code.ABORTED)))
          .build()));
      Matcher.OnMatch emptyNameSkip = action("", Any.pack(SkipFilter.getDefaultInstance()));
      Matcher.OnMatch bothChainAndTypedConfig = action("precedence", Any.pack(
          ExecuteFilterAction.newBuilder()
              .setTypedConfig(TypedExtensionConfig.newBuilder()
                  .setName("ignored-single")
                  .setTypedConfig(faultAbort(Status.Code.INTERNAL)))
              .setFilterChain(FilterChainConfiguration.newBuilder()
                  .addTypedConfig(TypedExtensionConfig.newBuilder()
                      .setName("winning-chain")
                      .setTypedConfig(faultAbort(Status.Code.UNAUTHENTICATED))))
              .build()));

      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(fieldMatcherOnHeader(MATCH_HEADER.name(), "dup-1", dupFirst))
              .addMatchers(fieldMatcherOnHeader(MATCH_HEADER.name(), "dup-2", dupSecond))
              .addMatchers(fieldMatcherOnHeader(MATCH_HEADER.name(), "empty-abort", emptyNameAbort))
              .addMatchers(fieldMatcherOnHeader(MATCH_HEADER.name(), "empty-skip", emptyNameSkip))
              .addMatchers(
                  fieldMatcherOnHeader(MATCH_HEADER.name(), "both", bothChainAndTypedConfig)))
          .build();
      pushCompositeConfig(matcher);

      StatusRuntimeException e1 = assertThrows(StatusRuntimeException.class,
          () -> callWithHeader(MATCH_HEADER, "dup-1"));
      assertThat(e1.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);

      StatusRuntimeException e2 = assertThrows(StatusRuntimeException.class,
          () -> callWithHeader(MATCH_HEADER, "dup-2"));
      assertThat(e2.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);

      StatusRuntimeException e3 = assertThrows(StatusRuntimeException.class,
          () -> callWithHeader(MATCH_HEADER, "empty-abort"));
      assertThat(e3.getStatus().getCode()).isEqualTo(Status.Code.ABORTED);

      assertThat(callWithHeader(MATCH_HEADER, "empty-skip")).isEqualTo(EXPECTED_RESPONSE);

      // A103: when filter_chain is set, typed_config is ignored.
      StatusRuntimeException e5 = assertThrows(StatusRuntimeException.class,
          () -> callWithHeader(MATCH_HEADER, "both"));
      assertThat(e5.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
    }

    // ---------------------------------------------------------------------------------------------
    // RPC helpers
    // ---------------------------------------------------------------------------------------------

    private SimpleResponse callWithMatchHeader() {
      return callWithHeader(MATCH_HEADER, "run");
    }

    private SimpleResponse callWithHeader(Metadata.Key<String> key, String value) {
      Metadata headers = new Metadata();
      headers.put(key, value);
      return stub().withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
          .unaryRpc(SimpleRequest.getDefaultInstance());
    }

    private SimpleResponse callWithoutHeaders() {
      return stub().unaryRpc(SimpleRequest.getDefaultInstance());
    }

    private SimpleServiceGrpc.SimpleServiceBlockingStub stub() {
      if (channel == null) {
        channel = dataPlane.getManagedChannel();
      }
      return SimpleServiceGrpc.newBlockingStub(channel)
          .withDeadlineAfter(10, TimeUnit.SECONDS);
    }

    // ---------------------------------------------------------------------------------------------
    // Config plumbing
    // ---------------------------------------------------------------------------------------------

    /** Replaces the client listener with one whose filter chain is [composite, router]. */
    private void pushCompositeConfig(Matcher matcher) {
      ExtensionWithMatcher compositeConfig = ExtensionWithMatcher.newBuilder()
          .setExtensionConfig(TypedExtensionConfig.newBuilder()
              .setName(COMPOSITE_FILTER_NAME)
              .setTypedConfig(Any.pack(Composite.getDefaultInstance())))
          .setXdsMatcher(matcher)
          .build();

      HttpFilter composite = HttpFilter.newBuilder()
          .setName(COMPOSITE_FILTER_NAME)
          .setTypedConfig(Any.pack(compositeConfig))
          .build();
      HttpFilter router = HttpFilter.newBuilder()
          .setName("terminal-filter")
          .setTypedConfig(Any.pack(Router.newBuilder().build()))
          .setIsOptional(true)
          .build();

      ApiListener apiListener = ApiListener.newBuilder()
          .setApiListener(Any.pack(HttpConnectionManager.newBuilder()
              .setRds(Rds.newBuilder()
                  .setRouteConfigName(RDS_NAME)
                  .setConfigSource(ConfigSource.newBuilder()
                      .setAds(AggregatedConfigSource.getDefaultInstance())))
              .addHttpFilters(composite)
              .addHttpFilters(router)
              .build(), HTTP_CONNECTION_MANAGER_TYPE_URL))
          .build();

      controlPlane.setLdsConfig(
          ControlPlaneRule.buildServerListener(),
          Listener.newBuilder().setName(SERVER_HOST_NAME).setApiListener(apiListener).build());
    }

    /** Attaches an ExtensionWithMatcherPerRoute override to the one and only route. */
    private void pushRouteOverride(Matcher matcher) {
      ExtensionWithMatcherPerRoute perRoute = ExtensionWithMatcherPerRoute.newBuilder()
          .setXdsMatcher(matcher)
          .build();

      controlPlane.setRdsConfig(RouteConfiguration.newBuilder()
          .setName(RDS_NAME)
          .addVirtualHosts(VirtualHost.newBuilder()
              .setName(RDS_NAME)
              .addDomains(SERVER_HOST_NAME)
              .addRoutes(Route.newBuilder()
                  .setMatch(RouteMatch.newBuilder().setPrefix("/"))
                  .setRoute(RouteAction.newBuilder()
                      .setCluster(CLUSTER_NAME)
                      .setAutoHostRewrite(BoolValue.of(true)))
                  .putTypedPerFilterConfig(COMPOSITE_FILTER_NAME, Any.pack(perRoute))))
          .build());
    }

    // ---------------------------------------------------------------------------------------------
    // Proto builders (plain xDS API usage, per A103 / A106)
    // ---------------------------------------------------------------------------------------------

    private static Matcher matcherOnHeader(String value, Matcher.OnMatch onMatch) {
      return matcherOnNamedHeader(MATCH_HEADER.name(), value, onMatch);
    }

    private static Matcher matcherOnOtherHeader(String value, Matcher.OnMatch onMatch) {
      return matcherOnNamedHeader(OTHER_HEADER.name(), value, onMatch);
    }

    private static Matcher.MatcherList.FieldMatcher fieldMatcherOnHeader(
        String headerName, String headerValue, Matcher.OnMatch onMatch) {
      return Matcher.MatcherList.FieldMatcher.newBuilder()
          .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
              .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                  .setInput(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                      .setName("request-headers")
                      .setTypedConfig(Any.pack(HttpRequestHeaderMatchInput.newBuilder()
                          .setHeaderName(headerName)
                          .build())))
                  .setValueMatch(StringMatcher.newBuilder().setExact(headerValue))))
          .setOnMatch(onMatch)
          .build();
    }

    /** A single-predicate matcher list, with no on_no_match, keyed on one request header. */
    private static Matcher matcherOnNamedHeader(
        String headerName, String headerValue, Matcher.OnMatch onMatch) {
      return Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(fieldMatcherOnHeader(headerName, headerValue, onMatch)))
          .build();
    }

    /** A103: a SkipFilter action "indicates that no filter will be executed". */
    private static Matcher.OnMatch skipAction() {
      return action("skip", Any.pack(SkipFilter.getDefaultInstance()));
    }

    /** An ExecuteFilterAction naming a single nested filter via typed_config. */
    private static Matcher.OnMatch executeAction(String name, Any childConfig) {
      return action("execute-" + name, Any.pack(ExecuteFilterAction.newBuilder()
          .setTypedConfig(TypedExtensionConfig.newBuilder()
              .setName(name)
              .setTypedConfig(childConfig))
          .build()));
    }

    /** The same, but with sample_percent.default_value set to {@code percent}%. */
    private static Matcher.OnMatch executeActionSampled(String name, int percent, Any childConfig) {
      return action("execute-" + name, Any.pack(ExecuteFilterAction.newBuilder()
          .setTypedConfig(TypedExtensionConfig.newBuilder()
              .setName(name)
              .setTypedConfig(childConfig))
          .setSamplePercent(io.envoyproxy.envoy.config.core.v3.RuntimeFractionalPercent.newBuilder()
              .setDefaultValue(percentage(percent)))
          .build()));
    }

    /** An ExecuteFilterAction naming several nested filters via filter_chain, in order. */
    private static Matcher.OnMatch executeActionChain(String name, Any... childConfigs) {
      FilterChainConfiguration.Builder chain = FilterChainConfiguration.newBuilder();
      for (int i = 0; i < childConfigs.length; i++) {
        chain.addTypedConfig(TypedExtensionConfig.newBuilder()
            .setName(name + "-" + i)
            .setTypedConfig(childConfigs[i]));
      }
      return action("execute-" + name, Any.pack(ExecuteFilterAction.newBuilder()
          .setFilterChain(chain)
          .build()));
    }

    private static Matcher.OnMatch action(String actionName, Any actionConfig) {
      return Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName(actionName)
              .setTypedConfig(actionConfig))
          .build();
    }

    /** A fault filter config that aborts 100% of RPCs with {@code code}. */
    private static Any faultAbort(Status.Code code) {
      return Any.pack(HTTPFault.newBuilder()
          .setAbort(FaultAbort.newBuilder()
              .setGrpcStatus(code.value())
              .setPercentage(percentage(100)))
          .build());
    }

    private static FractionalPercent percentage(int percent) {
      return FractionalPercent.newBuilder()
          .setNumerator(percent)
          .setDenominator(FractionalPercent.DenominatorType.HUNDRED)
          .build();
    }
  }

  @RunWith(JUnit4.class)
  public static class ServerE2eTest {

    private static final String SERVER_HOST_NAME = "test-server";
    private static final String SERVER_LISTENER_TEMPLATE_NO_REPLACEMENT =
        "grpc/server?udpa.resource.listening_address=";
    private static final String COMPOSITE_FILTER_NAME = "composite-filter";

    private static final Metadata.Key<String> MATCH_HEADER =
        Metadata.Key.of("x-composite-match", Metadata.ASCII_STRING_MARSHALLER);

    private static final SimpleResponse EXPECTED_RESPONSE = SimpleResponse.newBuilder()
        .setResponseMessage("Hi, xDS! Authority= " + SERVER_HOST_NAME)
        .build();

    /** How long to wait for a pushed server listener to reach the already-running xDS server. */
    private static final long CONFIG_PROPAGATION_TIMEOUT_SECONDS = 15;

    @Rule(order = 0)
    public ControlPlaneRule controlPlane = new ControlPlaneRule();

    @Rule(order = 1)
    public DataPlaneRule dataPlane = new DataPlaneRule(controlPlane);

    /** Created on first use by {@link #stub()}; {@link DataPlaneRule} shuts it down. */
    private ManagedChannel channel;

    @BeforeClass
    public static void enableCompositeFilter() {
      System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");
    }

    @AfterClass
    public static void disableCompositeFilter() {
      System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
    }

    // ---------------------------------------------------------------------------------------------
    // A103: "If the matcher tree does not find a match, the RPC will be failed with UNAVAILABLE
    // status."
    // ---------------------------------------------------------------------------------------------

    @Test
    public void noMatch_rpcFailsWithUnavailable() {
      pushServerCompositeConfig(executeRbacAction());
      awaitCompositeFilterActive();

      StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
          () -> stub().unaryRpc(SimpleRequest.getDefaultInstance()));

      assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(e.getStatus().getDescription()).contains("no match found in composite filter");
    }

    // ---------------------------------------------------------------------------------------------
    // A103: "If the matcher tree finds a SkipFilter match, the filter will simply pass the RPC
    // through to the next filter ... without delegating to any nested filters."
    // ---------------------------------------------------------------------------------------------

    @Test
    public void skipFilterAction_rpcPassesThrough() {
      pushServerCompositeConfig(skipAction());
      awaitCompositeFilterActive();

      assertThat(callWithMatchHeader()).isEqualTo(EXPECTED_RESPONSE);
    }

    // ---------------------------------------------------------------------------------------------
    // A103: "the RPC will be passed to the nested filter chain before being sent to the next
    // filter".
    // ---------------------------------------------------------------------------------------------

    @Test
    public void executeFilterAction_matched_nestedFilterRuns() {
      pushServerCompositeConfig(executeRbacAction());
      awaitCompositeFilterActive();

      StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
          () -> callWithMatchHeader());

      assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    }

    // ---------------------------------------------------------------------------------------------
    // A103: "If the RPC is not sampled, then the filter will pass the RPC through to the next
    // ... without delegating to any nested filters."
    // ---------------------------------------------------------------------------------------------

    @Test
    public void samplePercentZero_nestedFilterNeverRuns() {
      pushServerCompositeConfig(executeRbacActionSampled(0));
      awaitCompositeFilterActive();

      assertThat(callWithMatchHeader()).isEqualTo(EXPECTED_RESPONSE);
    }

    @Test
    public void samplePercentHundred_nestedFilterAlwaysRuns() {
      pushServerCompositeConfig(executeRbacActionSampled(100));
      awaitCompositeFilterActive();

      StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
          () -> callWithMatchHeader());

      assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    }

    @Test
    public void multiBranchSideMismatchAndSampling_isolatesBranchesOnServer() {
      Any clientOnlyFault = Any.pack(HTTPFault.newBuilder()
          .setAbort(FaultAbort.newBuilder()
              .setGrpcStatus(Status.Code.ABORTED.value())
              .setPercentage(FractionalPercent.newBuilder()
                  .setNumerator(100)
                  .setDenominator(FractionalPercent.DenominatorType.HUNDRED)))
          .build());
      Matcher.OnMatch unsampledFault = action("fault-0", Any.pack(ExecuteFilterAction.newBuilder()
          .setTypedConfig(TypedExtensionConfig.newBuilder()
              .setName("fault-zero")
              .setTypedConfig(clientOnlyFault))
          .setSamplePercent(RuntimeFractionalPercent.newBuilder()
              .setDefaultValue(FractionalPercent.newBuilder()
                  .setNumerator(0)
                  .setDenominator(FractionalPercent.DenominatorType.HUNDRED)))
          .build()));
      Matcher.OnMatch sampledFault = action("fault-100", Any.pack(ExecuteFilterAction.newBuilder()
          .setTypedConfig(TypedExtensionConfig.newBuilder()
              .setName("fault-hundred")
              .setTypedConfig(clientOnlyFault))
          .build()));
      Matcher.OnMatch rbacThenFault = action("rbac-then-fault", Any.pack(
          ExecuteFilterAction.newBuilder()
              .setFilterChain(FilterChainConfiguration.newBuilder()
                  .addTypedConfig(TypedExtensionConfig.newBuilder()
                      .setName("rbac-first")
                      .setTypedConfig(denyAllRbac()))
                  .addTypedConfig(TypedExtensionConfig.newBuilder()
                      .setName("fault-second")
                      .setTypedConfig(clientOnlyFault)))
              .build()));

      Matcher multiBranch = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(serverFieldMatcher("healthy", executeRbacAction()))
              .addMatchers(serverFieldMatcher("unsampled-fault", unsampledFault))
              .addMatchers(serverFieldMatcher("sampled-fault", sampledFault))
              .addMatchers(serverFieldMatcher("rbac-then-fault", rbacThenFault)))
          .build();
      pushServerCompositeMatcher(multiBranch);
      awaitCompositeFilterActive();

      StatusRuntimeException healthyErr = assertThrows(StatusRuntimeException.class,
          () -> callWithMatchHeaderValue("healthy"));
      assertThat(healthyErr.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);

      assertThat(callWithMatchHeaderValue("unsampled-fault")).isEqualTo(EXPECTED_RESPONSE);

      StatusRuntimeException sampledErr = assertThrows(StatusRuntimeException.class,
          () -> callWithMatchHeaderValue("sampled-fault"));
      assertThat(sampledErr.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(sampledErr.getStatus().getDescription())
          .contains("Filter fault-hundred is not supported on server side");

      // [supported RBAC, unsupported FaultFilter] must fail with UNAVAILABLE for fault-second
      // rather than running RBAC's PERMISSION_DENIED.
      StatusRuntimeException mixedErr = assertThrows(StatusRuntimeException.class,
          () -> callWithMatchHeaderValue("rbac-then-fault"));
      assertThat(mixedErr.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(mixedErr.getStatus().getDescription())
          .contains("Filter fault-second is not supported on server side");
    }

    @Test
    public void filterChainAndNestedComposite_executesInConfiguredOrderOnServer() {
      Any innerCompositeOnlyMatchesNested = Any.pack(ExtensionWithMatcher.newBuilder()
          .setExtensionConfig(TypedExtensionConfig.newBuilder()
              .setName("inner-server-composite")
              .setTypedConfig(Any.pack(Composite.getDefaultInstance())))
          .setXdsMatcher(Matcher.newBuilder()
              .setMatcherList(Matcher.MatcherList.newBuilder()
                  .addMatchers(serverFieldMatcher("nested-match", executeRbacAction()))))
          .build());

      Matcher.OnMatch rbacThenInner = action("rbac-then-inner", Any.pack(
          ExecuteFilterAction.newBuilder()
              .setFilterChain(FilterChainConfiguration.newBuilder()
                  .addTypedConfig(TypedExtensionConfig.newBuilder()
                      .setName("rbac")
                      .setTypedConfig(denyAllRbac()))
                  .addTypedConfig(TypedExtensionConfig.newBuilder()
                      .setName("inner")
                      .setTypedConfig(innerCompositeOnlyMatchesNested)))
              .build()));
      Matcher.OnMatch innerThenRbac = action("inner-then-rbac", Any.pack(
          ExecuteFilterAction.newBuilder()
              .setFilterChain(FilterChainConfiguration.newBuilder()
                  .addTypedConfig(TypedExtensionConfig.newBuilder()
                      .setName("inner")
                      .setTypedConfig(innerCompositeOnlyMatchesNested))
                  .addTypedConfig(TypedExtensionConfig.newBuilder()
                      .setName("rbac")
                      .setTypedConfig(denyAllRbac())))
              .build()));
      Matcher.OnMatch delegateToInner = action("delegate-inner", Any.pack(
          ExecuteFilterAction.newBuilder()
              .setTypedConfig(TypedExtensionConfig.newBuilder()
                  .setName("inner")
                  .setTypedConfig(innerCompositeOnlyMatchesNested))
              .build()));

      Matcher matcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(serverFieldMatcher("rbac-first", rbacThenInner))
              .addMatchers(serverFieldMatcher("inner-first", innerThenRbac))
              .addMatchers(serverFieldMatcher("nested-match", delegateToInner)))
          .build();
      pushServerCompositeMatcher(matcher);
      awaitCompositeFilterActive();

      // RBAC runs before the unmatched inner composite -> PERMISSION_DENIED wins.
      StatusRuntimeException e1 = assertThrows(StatusRuntimeException.class,
          () -> callWithMatchHeaderValue("rbac-first"));
      assertThat(e1.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);

      // Unmatched inner composite runs before RBAC -> UNAVAILABLE ("no match") wins.
      StatusRuntimeException e2 = assertThrows(StatusRuntimeException.class,
          () -> callWithMatchHeaderValue("inner-first"));
      assertThat(e2.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(e2.getStatus().getDescription())
          .contains("no match found in composite filter");

      // Outer composite delegates to inner composite, which matches "nested-match" and runs RBAC.
      StatusRuntimeException e3 = assertThrows(StatusRuntimeException.class,
          () -> callWithMatchHeaderValue("nested-match"));
      assertThat(e3.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    }

    @Test
    public void perRouteOverride_replacesTopLevelMatcherOnServer() {
      Matcher topLevelMatcher = matcherOnMatchHeader(skipAction());
      Matcher routeOverrideMatcher = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(serverFieldMatcher("override-allow", skipAction()))
              .addMatchers(serverFieldMatcher("override-deny", executeRbacAction())))
          .build();
      pushServerCompositeMatcher(topLevelMatcher, routeOverrideMatcher);
      awaitCompositeFilterActive();

      // Top-level matcher ("run" -> SkipFilter) was replaced wholesale by the route override.
      StatusRuntimeException replaced = assertThrows(StatusRuntimeException.class,
          () -> callWithMatchHeaderValue("run"));
      assertThat(replaced.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(replaced.getStatus().getDescription())
          .contains("no match found in composite filter");

      assertThat(callWithMatchHeaderValue("override-allow")).isEqualTo(EXPECTED_RESPONSE);

      // Nested RBAC filter declared only in the route override is instantiated and enforced.
      StatusRuntimeException denied = assertThrows(StatusRuntimeException.class,
          () -> callWithMatchHeaderValue("override-deny"));
      assertThat(denied.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    /**
     * Blocks until the pushed server listener is actually in force.
     *
     * <p>Unlike the client tests, the xDS server is already running and serving the default
     * by the time a test body starts, so an assertion made too early can pass against the *old*
     * config. Every matcher in this class keys off {@link #MATCH_HEADER} and declares no
     * {@code on_no_match}, so a header-less RPC fails with the composite's no-match status exactly
     * when the composite filter is live. That makes it a reliable barrier.
     */
    private void awaitCompositeFilterActive() {
      long deadline = System.nanoTime()
          + TimeUnit.SECONDS.toNanos(CONFIG_PROPAGATION_TIMEOUT_SECONDS);
      Status lastStatus = null;
      while (System.nanoTime() < deadline) {
        try {
          stub().unaryRpc(SimpleRequest.getDefaultInstance());
          lastStatus = Status.OK;
        } catch (StatusRuntimeException e) {
          lastStatus = e.getStatus();
          if (lastStatus.getCode() == Status.Code.UNAVAILABLE
              && lastStatus.getDescription() != null
              && lastStatus.getDescription().contains("no match found in composite filter")) {
            return;
          }
        }
        try {
          Thread.sleep(100);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError("interrupted waiting for config propagation", e);
        }
      }
      throw new AssertionError(
          "composite filter never became active; last RPC status was " + lastStatus);
    }

    private SimpleResponse callWithMatchHeader() {
      return callWithMatchHeaderValue("run");
    }

    private SimpleResponse callWithMatchHeaderValue(String value) {
      Metadata headers = new Metadata();
      headers.put(MATCH_HEADER, value);
      return stub().withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
          .unaryRpc(SimpleRequest.getDefaultInstance());
    }

    /** One channel per test: {@link #awaitCompositeFilterActive()} calls this in a loop. */
    private SimpleServiceGrpc.SimpleServiceBlockingStub stub() {
      if (channel == null) {
        channel = dataPlane.getManagedChannel();
      }
      return SimpleServiceGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
    }

    /**
     * Replaces the server listener with one whose HTTP filter chain is [composite, router]. The
     * client listener is left at its default, so only the server side is under test.
     */
    private void pushServerCompositeConfig(Matcher.OnMatch onMatch) {
      pushServerCompositeMatcher(matcherOnMatchHeader(onMatch));
    }

    private void pushServerCompositeMatcher(Matcher matcher) {
      pushServerCompositeMatcher(matcher, null);
    }

    private void pushServerCompositeMatcher(Matcher matcher, Matcher routeOverrideMatcher) {
      ExtensionWithMatcher compositeConfig = ExtensionWithMatcher.newBuilder()
          .setExtensionConfig(TypedExtensionConfig.newBuilder()
              .setName(COMPOSITE_FILTER_NAME)
              .setTypedConfig(Any.pack(Composite.getDefaultInstance())))
          .setXdsMatcher(matcher)
          .build();

      HttpFilter composite = HttpFilter.newBuilder()
          .setName(COMPOSITE_FILTER_NAME)
          .setTypedConfig(Any.pack(compositeConfig))
          .build();
      HttpFilter router = HttpFilter.newBuilder()
          .setName("terminal-filter")
          .setTypedConfig(Any.pack(Router.newBuilder().build()))
          .setIsOptional(true)
          .build();

      Route.Builder routeBuilder = Route.newBuilder()
          .setMatch(RouteMatch.newBuilder().setPrefix("/"))
          .setNonForwardingAction(NonForwardingAction.getDefaultInstance());
      if (routeOverrideMatcher != null) {
        routeBuilder.putTypedPerFilterConfig(
            COMPOSITE_FILTER_NAME,
            Any.pack(ExtensionWithMatcherPerRoute.newBuilder()
                .setXdsMatcher(routeOverrideMatcher)
                .build()));
      }
      RouteConfiguration routeConfig = RouteConfiguration.newBuilder()
          .addVirtualHosts(VirtualHost.newBuilder()
              .setName("virtual-host-0")
              .addDomains("*")
              .addRoutes(routeBuilder))
          .build();

      io.envoyproxy.envoy.config.listener.v3.Filter networkFilter =
          io.envoyproxy.envoy.config.listener.v3.Filter.newBuilder()
          .setName("network-filter-0")
          .setTypedConfig(Any.pack(HttpConnectionManager.newBuilder()
              .setRouteConfig(routeConfig)
              .addHttpFilters(composite)
              .addHttpFilters(router)
              .build()))
          .build();

      Listener serverListener = Listener.newBuilder()
          .setName(SERVER_LISTENER_TEMPLATE_NO_REPLACEMENT)
          .setTrafficDirection(TrafficDirection.INBOUND)
          .addFilterChains(FilterChain.newBuilder()
              .setName("filter-chain-0")
              .setFilterChainMatch(FilterChainMatch.newBuilder()
                  .setSourceType(FilterChainMatch.ConnectionSourceType.ANY))
              .addFilters(networkFilter))
          .setAddress(Address.newBuilder()
              .setSocketAddress(SocketAddress.newBuilder().setAddress("0.0.0.0").setPortValue(0)))
          .build();

      controlPlane.setLdsConfig(
          serverListener, ControlPlaneRule.buildClientListener(SERVER_HOST_NAME));
    }

    // ---------------------------------------------------------------------------------------------
    // Proto builders
    // ---------------------------------------------------------------------------------------------

    private static Matcher.MatcherList.FieldMatcher serverFieldMatcher(
        String headerValue, Matcher.OnMatch onMatch) {
      return Matcher.MatcherList.FieldMatcher.newBuilder()
          .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
              .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                  .setInput(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                      .setName("request-headers")
                      .setTypedConfig(Any.pack(HttpRequestHeaderMatchInput.newBuilder()
                          .setHeaderName(MATCH_HEADER.name())
                          .build())))
                  .setValueMatch(StringMatcher.newBuilder().setExact(headerValue))))
          .setOnMatch(onMatch)
          .build();
    }

    private static Matcher matcherOnMatchHeader(Matcher.OnMatch onMatch) {
      return Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(serverFieldMatcher("run", onMatch)))
          .build();
    }

    private static Matcher.OnMatch skipAction() {
      return action("skip", Any.pack(SkipFilter.getDefaultInstance()));
    }

    private static Matcher.OnMatch executeRbacAction() {
      return action("execute-rbac", Any.pack(ExecuteFilterAction.newBuilder()
          .setTypedConfig(TypedExtensionConfig.newBuilder()
              .setName("rbac")
              .setTypedConfig(denyAllRbac()))
          .build()));
    }

    private static Matcher.OnMatch executeRbacActionSampled(int percent) {
      return action("execute-rbac", Any.pack(ExecuteFilterAction.newBuilder()
          .setTypedConfig(TypedExtensionConfig.newBuilder()
              .setName("rbac")
              .setTypedConfig(denyAllRbac()))
          .setSamplePercent(io.envoyproxy.envoy.config.core.v3.RuntimeFractionalPercent.newBuilder()
              .setDefaultValue(FractionalPercent.newBuilder()
                  .setNumerator(percent)
                  .setDenominator(FractionalPercent.DenominatorType.HUNDRED)))
          .build()));
    }

    private static Matcher.OnMatch action(String actionName, Any actionConfig) {
      return Matcher.OnMatch.newBuilder()
          .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
              .setName(actionName)
              .setTypedConfig(actionConfig))
          .build();
    }

    /** An ALLOW policy set with no policies in it: nothing can match, so everything is denied. */
    private static Any denyAllRbac() {
      return Any.pack(RBAC.newBuilder()
          .setRules(io.envoyproxy.envoy.config.rbac.v3.RBAC.newBuilder()
              .setAction(io.envoyproxy.envoy.config.rbac.v3.RBAC.Action.ALLOW))
          .build());
    }
  }

  /**
   * With the in-process transport and direct executors on both sides, the whole RPC start runs on
   * the caller's stack, including the response listener's onReady, which is where streaming stubs
   * send from. Whatever the stub sends re-entrantly must reach the real call.
   */
  @RunWith(JUnit4.class)
  public static class ReentrantStartTest {
    @Rule
    public final GrpcCleanupRule grpcCleanup = new GrpcCleanupRule();

    @Test
    public void sendFromOnReadyDuringStart_reachesRealCall() throws Exception {
      String serverName = InProcessServerBuilder.generateName();
      grpcCleanup.register(InProcessServerBuilder.forName(serverName)
          .directExecutor()
          .addService(new SimpleServiceGrpc.SimpleServiceImplBase() {
            @Override
            public StreamObserver<SimpleRequest> clientStreamingRpc(
                StreamObserver<SimpleResponse> responseObserver) {
              return new StreamObserver<SimpleRequest>() {
                @Override
                public void onNext(SimpleRequest value) {}

                @Override
                public void onError(Throwable t) {}

                @Override
                public void onCompleted() {
                  responseObserver.onNext(SimpleResponse.getDefaultInstance());
                  responseObserver.onCompleted();
                }
              };
            }
          })
          .build().start());

      // Matches every RPC via a real parsed SkipFilter config, so only CompositeClientCall runs.
      System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");
      ClientInterceptor interceptor;
      try {
        Matcher.OnMatch skip = Matcher.OnMatch.newBuilder()
            .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                .setName("skip")
                .setTypedConfig(Any.pack(SkipFilter.getDefaultInstance())))
            .build();
        Matcher matchAll = Matcher.newBuilder()
            .setMatcherList(Matcher.MatcherList.newBuilder()
                .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                    .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                        .setSinglePredicate(
                            Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                                .setInput(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                                    .setName("request-headers")
                                    .setTypedConfig(Any.pack(
                                        HttpRequestHeaderMatchInput.newBuilder()
                                            .setHeaderName("x-never-set")
                                            .build())))
                                .setValueMatch(StringMatcher.newBuilder().setExact("never"))))
                    .setOnMatch(skip)))
            .setOnNoMatch(skip)
            .build();
        ExtensionWithMatcher proto = ExtensionWithMatcher.newBuilder()
            .setExtensionConfig(TypedExtensionConfig.newBuilder()
                .setName("composite")
                .setTypedConfig(Any.pack(Composite.getDefaultInstance())))
            .setXdsMatcher(matchAll)
            .build();
        FilterConfigParseContext parseContext = FilterConfigParseContext.builder()
            .bootstrapInfo(Bootstrapper.BootstrapInfo.builder()
                .servers(Collections.singletonList(
                    Bootstrapper.ServerInfo.create("test_target", Collections.emptyMap())))
                .node(EnvoyProtoData.Node.newBuilder().build())
                .build())
            .serverInfo(Bootstrapper.ServerInfo.create(
                "test_target", Collections.emptyMap(), false, true, false, false))
            .build();
        ConfigOrError<CompositeFilter.CompositeFilterConfig> parsed =
            new CompositeFilter.Provider().parseFilterConfig(Any.pack(proto), parseContext);
        assertThat(parsed.errorDetail).isNull();
        interceptor = new CompositeFilter(/* filterLookup= */ null)
            .buildClientInterceptor(parsed.config, null, null);
      } finally {
        System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
      }
      ManagedChannel channel = grpcCleanup.register(InProcessChannelBuilder.forName(serverName)
          .directExecutor()
          .intercept(interceptor)
          .build());

      SettableFuture<SimpleResponse> response = SettableFuture.create();
      ClientCalls.asyncClientStreamingCall(
          channel.newCall(SimpleServiceGrpc.getClientStreamingRpcMethod(),
              CallOptions.DEFAULT.withDeadlineAfter(5, TimeUnit.SECONDS)),
          new ClientResponseObserver<SimpleRequest, SimpleResponse>() {
            private boolean sent;

            @Override
            public void beforeStart(ClientCallStreamObserver<SimpleRequest> requestStream) {
              requestStream.setOnReadyHandler(() -> {
                if (!sent) {
                  sent = true;
                  requestStream.onNext(SimpleRequest.getDefaultInstance());
                  requestStream.onCompleted();
                }
              });
            }

            @Override
            public void onNext(SimpleResponse value) {
              response.set(value);
            }

            @Override
            public void onError(Throwable t) {
              response.setException(t);
            }

            @Override
            public void onCompleted() {}
          });

      assertThat(response.get(10, TimeUnit.SECONDS)).isEqualTo(SimpleResponse.getDefaultInstance());
    }
  }
}
