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
import static com.google.common.truth.Truth.assertWithMessage;
import static io.grpc.xds.CompositeFilterTestHelpers.COMPOSITE_FLAG;
import static io.grpc.xds.CompositeFilterTestHelpers.EXT_PROC_FLAG;
import static io.grpc.xds.CompositeFilterTestHelpers.action;
import static io.grpc.xds.CompositeFilterTestHelpers.bidiEcho;
import static io.grpc.xds.CompositeFilterTestHelpers.celMatcher;
import static io.grpc.xds.CompositeFilterTestHelpers.child;
import static io.grpc.xds.CompositeFilterTestHelpers.compositeAny;
import static io.grpc.xds.CompositeFilterTestHelpers.compositeAnyRunning;
import static io.grpc.xds.CompositeFilterTestHelpers.denyAllRbac;
import static io.grpc.xds.CompositeFilterTestHelpers.execute;
import static io.grpc.xds.CompositeFilterTestHelpers.executeAction;
import static io.grpc.xds.CompositeFilterTestHelpers.executeChain;
import static io.grpc.xds.CompositeFilterTestHelpers.executeSampled;
import static io.grpc.xds.CompositeFilterTestHelpers.executeSampledChain;
import static io.grpc.xds.CompositeFilterTestHelpers.extProcConfig;
import static io.grpc.xds.CompositeFilterTestHelpers.faultAbort;
import static io.grpc.xds.CompositeFilterTestHelpers.headerMatcher;
import static io.grpc.xds.CompositeFilterTestHelpers.headerTree;
import static io.grpc.xds.CompositeFilterTestHelpers.headers;
import static io.grpc.xds.CompositeFilterTestHelpers.matcherFallingThroughTo;
import static io.grpc.xds.CompositeFilterTestHelpers.matcherList;
import static io.grpc.xds.CompositeFilterTestHelpers.nested;
import static io.grpc.xds.CompositeFilterTestHelpers.nestedCompositeAny;
import static io.grpc.xds.CompositeFilterTestHelpers.nestedPerRouteAny;
import static io.grpc.xds.CompositeFilterTestHelpers.parseComposite;
import static io.grpc.xds.CompositeFilterTestHelpers.parseCompositeOverride;
import static io.grpc.xds.CompositeFilterTestHelpers.parseContext;
import static io.grpc.xds.CompositeFilterTestHelpers.perRouteAny;
import static io.grpc.xds.CompositeFilterTestHelpers.perRouteAnyRunning;
import static io.grpc.xds.CompositeFilterTestHelpers.percent;
import static io.grpc.xds.CompositeFilterTestHelpers.skip;
import static io.grpc.xds.CompositeFilterTestHelpers.stubbedChannelExtProcProvider;
import static io.grpc.xds.CompositeFilterTestHelpers.supportedDelegateKeys;
import static io.grpc.xds.CompositeFilterTestHelpers.typeOnlyAny;
import static io.grpc.xds.CompositeFilterTestHelpers.unaryStatus;
import static io.grpc.xds.CompositeFilterTestHelpers.withSystemProperty;
import static io.grpc.xds.XdsNameResolver.CLUSTER_SELECTION_KEY;
import static io.grpc.xds.XdsNameResolver.XDS_CONFIG_CALL_OPTION_KEY;
import static org.junit.Assert.assertThrows;

import com.github.udpa.udpa.type.v1.TypedStruct;
import com.github.xds.type.matcher.v3.Matcher;
import com.github.xds.type.matcher.v3.RegexMatcher;
import com.github.xds.type.matcher.v3.StringMatcher;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.SettableFuture;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import com.google.protobuf.StringValue;
import com.google.protobuf.Struct;
import com.google.protobuf.UInt64Value;
import com.google.protobuf.Value;
import io.envoyproxy.envoy.config.core.v3.RuntimeFractionalPercent;
import io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig;
import io.envoyproxy.envoy.extensions.common.matching.v3.ExtensionWithMatcher;
import io.envoyproxy.envoy.extensions.common.matching.v3.ExtensionWithMatcherPerRoute;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.DynamicConfig;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.ExecuteFilterAction;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.FilterChainConfiguration;
import io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ProcessingMode.BodySendMode;
import io.envoyproxy.envoy.extensions.filters.http.fault.v3.FaultAbort;
import io.envoyproxy.envoy.extensions.filters.http.fault.v3.HTTPFault;
import io.envoyproxy.envoy.extensions.filters.http.gcp_authn.v3.GcpAuthnFilterConfig;
import io.envoyproxy.envoy.extensions.filters.http.gcp_authn.v3.TokenCacheConfig;
import io.envoyproxy.envoy.extensions.filters.http.router.v3.Router;
import io.envoyproxy.envoy.type.v3.FractionalPercent;
import io.envoyproxy.envoy.type.v3.FractionalPercent.DenominatorType;
import io.grpc.BindableService;
import io.grpc.CallCredentials;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientInterceptors;
import io.grpc.Context;
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.MetricRecorder;
import io.grpc.NoopClientCall;
import io.grpc.NoopClientCall.NoopClientCallListener;
import io.grpc.NoopServerCall;
import io.grpc.ServerCall;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusOr;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.internal.FakeClock;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.MetadataUtils;
import io.grpc.testing.GrpcCleanupRule;
import io.grpc.testing.protobuf.SimpleRequest;
import io.grpc.testing.protobuf.SimpleResponse;
import io.grpc.testing.protobuf.SimpleServiceGrpc;
import io.grpc.xds.CompositeFilter.CompositeFilterConfig;
import io.grpc.xds.CompositeFilter.FilterDelegate;
import io.grpc.xds.CompositeFilterTestHelpers.CompositeFlagRule;
import io.grpc.xds.CompositeFilterTestHelpers.EchoService;
import io.grpc.xds.CompositeFilterTestHelpers.PropertyScope;
import io.grpc.xds.CompositeFilterTestHelpers.TestFilterConfig;
import io.grpc.xds.CompositeFilterTestHelpers.TestFilterProvider;
import io.grpc.xds.Filter.ClientBuildContext;
import io.grpc.xds.Filter.FilterConfigParseContext;
import io.grpc.xds.Filter.FilterContext;
import io.grpc.xds.Filter.NamedFilterConfig;
import io.grpc.xds.Filter.ServerBuildContext;
import io.grpc.xds.FilterRegistry.FilterLookup;
import io.grpc.xds.GcpAuthenticationFilter.AudienceMetadataParser.AudienceWrapper;
import io.grpc.xds.XdsClusterResource.CdsUpdate;
import io.grpc.xds.XdsConfig.XdsClusterConfig;
import io.grpc.xds.XdsConfig.XdsClusterConfig.EndpointConfig;
import io.grpc.xds.XdsEndpointResource.EdsUpdate;
import io.grpc.xds.XdsListenerResource.LdsUpdate;
import io.grpc.xds.XdsRouteConfigureResource.RdsUpdate;
import io.grpc.xds.client.AllowedGrpcServices;
import io.grpc.xds.client.AllowedGrpcServices.AllowedGrpcService;
import io.grpc.xds.client.Bootstrapper;
import io.grpc.xds.client.ConfiguredChannelCredentials;
import io.grpc.xds.client.EnvoyProtoData;
import io.grpc.xds.internal.matcher.UnifiedMatcher;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit and component tests for {@link CompositeFilter} (gRFC A103). */
@RunWith(JUnit4.class)
public class CompositeFilterTest {
  private static final String TYPE_URL_EXT_WITH_MATCHER =
      CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER;
  private static final String TYPE_URL_EXT_WITH_MATCHER_PER_ROUTE =
      CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER_PER_ROUTE;
  private static final String TYPE_URL_COMPOSITE =
      "type.googleapis.com/envoy.extensions.filters.http.composite.v3.Composite";
  private static final MetricRecorder NOOP_METRICS = new MetricRecorder() {};

  @Rule public final CompositeFlagRule compositeFlag = new CompositeFlagRule();
  @Rule public final GrpcCleanupRule cleanup = new GrpcCleanupRule();

  private final FakeClock fakeClock = new FakeClock();
  private final CompositeFilter.Provider provider = new CompositeFilter.Provider();
  private final List<Map<String, Filter>> activeFilterMaps = new ArrayList<>();

  @After
  public void tearDown() {
    for (Map<String, Filter> activeFilters : activeFilterMaps) {
      FilterRegistry.closeAll(activeFilters);
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Provider registration and flag gating
  // -----------------------------------------------------------------------------------------------

  @Test
  public void providerRegistration_andDynamicFlagGating() {
    FilterRegistry defaultRegistry = FilterRegistry.getDefaultRegistry();
    Filter.Provider topProvider = defaultRegistry.get(TYPE_URL_EXT_WITH_MATCHER);
    assertThat(topProvider).isInstanceOf(CompositeFilter.Provider.class);
    assertThat(defaultRegistry.get(TYPE_URL_EXT_WITH_MATCHER_PER_ROUTE))
        .isSameInstanceAs(topProvider);
    assertThat(topProvider.typeUrls()).asList().containsExactly(
        TYPE_URL_EXT_WITH_MATCHER, TYPE_URL_EXT_WITH_MATCHER_PER_ROUTE);
    assertThat(topProvider.isClientFilter()).isTrue();
    assertThat(topProvider.isServerFilter()).isTrue();

    for (String off : Arrays.asList(null, "false")) {
      try (PropertyScope unused = withSystemProperty(COMPOSITE_FLAG, off)) {
        FilterRegistry offRegistry = FilterRegistry.getDefaultRegistry();
        assertThat(offRegistry.get(TYPE_URL_EXT_WITH_MATCHER)).isNull();
        assertThat(offRegistry.get(TYPE_URL_EXT_WITH_MATCHER_PER_ROUTE)).isNull();
        assertThat(topProvider.isClientFilter()).isTrue();
        assertThat(topProvider.isServerFilter()).isTrue();
      }
    }
    FilterRegistry restored = FilterRegistry.getDefaultRegistry();
    assertThat(restored.get(TYPE_URL_EXT_WITH_MATCHER))
        .isInstanceOf(CompositeFilter.Provider.class);
    assertThat(restored.get(TYPE_URL_EXT_WITH_MATCHER_PER_ROUTE))
        .isSameInstanceAs(restored.get(TYPE_URL_EXT_WITH_MATCHER));
    assertThat(topProvider.newInstance(FilterContext.create("c1", NOOP_METRICS)))
        .isSameInstanceAs(CompositeFilter.INSTANCE);
    assertThat(topProvider.newInstance(FilterContext.create("c2", NOOP_METRICS)))
        .isSameInstanceAs(CompositeFilter.INSTANCE);
  }

  // -----------------------------------------------------------------------------------------------
  // Config parsing: accepted cases, rejected cases, recursion limits, value semantics
  // -----------------------------------------------------------------------------------------------

  @Test
  public void parseAccepted_exactDelegates() {
    FilterRegistry reg = registryWith();
    Any fault = faultAbort(Status.Code.INTERNAL);
    Any rbac = denyAllRbac();
    Any stateful = typeOnlyAny(StatefulFilter.DEFAULT_TYPE_URL);

    // Unset xds_matcher -> passthrough (deprecated matcher field ignored).
    @SuppressWarnings("deprecation")
    ExtensionWithMatcher unsetWithDeprecated = ExtensionWithMatcher.newBuilder()
        .setExtensionConfig(child("composite", typeOnlyAny(TYPE_URL_COMPOSITE)))
        .setMatcher(io.envoyproxy.envoy.config.common.matcher.v3.Matcher.getDefaultInstance())
        .build();
    CompositeFilterConfig passthrough = parseComposite(reg, Any.pack(unsetWithDeprecated));
    assertThat(passthrough.matcher).isNull();
    assertThat(passthrough.delegates).isEmpty();
    assertThat(CompositeFilter.INSTANCE.buildClientInterceptor(
        passthrough, null, ClientBuildContext.forTesting(fakeClock.getScheduledExecutorService())))
        .isNull();
    assertThat(CompositeFilter.INSTANCE.buildServerInterceptor(
        passthrough, null, ServerBuildContext.empty())).isNull();

    // URL-only Composite Any (non-empty bytes ignored) and UDPA/xDS TypedStruct unwrapping.
    Any urlOnly = Any.newBuilder().setTypeUrl(TYPE_URL_COMPOSITE)
        .setValue(ByteString.copyFromUtf8("ignored")).build();
    Any udpaComp = Any.pack(TypedStruct.newBuilder().setTypeUrl(TYPE_URL_COMPOSITE).build());
    Any xdsComp = Any.pack(
        com.github.xds.type.v3.TypedStruct.newBuilder().setTypeUrl(TYPE_URL_COMPOSITE).build());
    for (Any extCfg : Arrays.asList(urlOnly, udpaComp, xdsComp)) {
      CompositeFilterConfig parsed = parseComposite(reg, Any.pack(ExtensionWithMatcher.newBuilder()
          .setExtensionConfig(child("c", extCfg))
          .setXdsMatcher(matcherFallingThroughTo(skip()))
          .build()));
      assertThat(parsed.matcher).isNotNull();
      assertThat(parsed.delegates).isEmpty();
    }

    Any udpaChild = Any.pack(TypedStruct.newBuilder().setTypeUrl(StatefulFilter.DEFAULT_TYPE_URL)
        .setValue(Struct.newBuilder()
            .putFields("k", Value.newBuilder().setStringValue("v").build()))
        .build());
    Any xdsChild = Any.pack(com.github.xds.type.v3.TypedStruct.newBuilder()
        .setTypeUrl(StatefulFilter.DEFAULT_TYPE_URL).build());
    ExecuteFilterAction chainOverridesTyped = ExecuteFilterAction.newBuilder()
        .setTypedConfig(child("ignored-fault", fault))
        .setFilterChain(FilterChainConfiguration.newBuilder()
            .addTypedConfig(child("in-chain", stateful)))
        .setDynamicConfig(DynamicConfig.newBuilder().setName("ignored-dynamic"))
        .setFilterChainName("ignored-name")
        .setSamplePercent(RuntimeFractionalPercent.newBuilder().setRuntimeKey("ignored.key")
            .setDefaultValue(FractionalPercent.newBuilder()
                .setNumerator(50).setDenominator(DenominatorType.TEN_THOUSAND)))
        .build();
    ExecuteFilterAction emptyChainOverInvalid = ExecuteFilterAction.newBuilder()
        .setTypedConfig(child("ignored-invalid", Any.pack(StringValue.of("not-a-filter"))))
        .setFilterChain(FilterChainConfiguration.getDefaultInstance())
        .build();
    Matcher mixedMatcher = matcherList(
        execute("only-rbac", rbac),
        headerMatcher("x-a", "1", execute("only-fault", fault)),
        headerMatcher("x-b", "2", executeChain(
            child("sf-client-drop", stateful), child("rbac-drop", rbac))),
        headerMatcher("x-c", "3", executeChain(
            child("sf-server-drop", stateful), child("fault-drop", fault))),
        headerMatcher("x-d", "4", execute("both-sf", stateful)),
        headerMatcher("x-e", "5", skip()));

    String sfUrl = StatefulFilter.DEFAULT_TYPE_URL;
    Object[][] cases = new Object[][] {
        {"chain overrides typed_config",
            compositeAnyRunning(executeAction(chainOverridesTyped)), false,
            ImmutableList.of("in-chain_" + sfUrl), ImmutableList.of("in-chain_" + sfUrl)},
        {"empty filter_chain ignores invalid typed_config",
            compositeAnyRunning(executeAction(emptyChainOverInvalid)), false,
            ImmutableList.of(), ImmutableList.of()},
        {"UDPA and xDS TypedStruct child unwrapping",
            compositeAnyRunning(executeChain(child("u", udpaChild), child("x", xdsChild))), false,
            ImmutableList.of("u_" + sfUrl, "x_" + sfUrl),
            ImmutableList.of("u_" + sfUrl, "x_" + sfUrl)},
        {"side filtering omits wrong-side singletons and mixed chains",
            compositeAny(mixedMatcher), false,
            ImmutableList.of("only-fault_" + FaultFilter.TYPE_URL, "sf-server-drop_" + sfUrl,
                "fault-drop_" + FaultFilter.TYPE_URL, "both-sf_" + sfUrl),
            ImmutableList.of("sf-client-drop_" + sfUrl, "rbac-drop_" + RbacFilter.TYPE_URL,
                "both-sf_" + sfUrl, "only-rbac_" + RbacFilter.TYPE_URL)},
        {"per-route override with matcher_tree exact + on_no_match",
            perRouteAny(headerTree("x-k", false,
                ImmutableMap.of("v", execute("fault-ov", fault)), execute("rbac-ov", rbac))),
            true,
            ImmutableList.of("fault-ov_" + FaultFilter.TYPE_URL),
            ImmutableList.of("rbac-ov_" + RbacFilter.TYPE_URL)},
        {"empty child name uses _typeUrl state key",
            compositeAnyRunning(execute("", rbac)), false,
            ImmutableList.of(), ImmutableList.of("_" + RbacFilter.TYPE_URL)},
    };
    for (Object[] tc : cases) {
      String label = (String) tc[0];
      CompositeFilterConfig parsed = (Boolean) tc[2]
          ? parseCompositeOverride(reg, (Any) tc[1]) : parseComposite(reg, (Any) tc[1]);
      @SuppressWarnings("unchecked")
      List<String> expectedClient = (List<String>) tc[3];
      @SuppressWarnings("unchecked")
      List<String> expectedServer = (List<String>) tc[4];
      assertWithMessage("%s (client)", label)
          .that(supportedDelegateKeys(parsed, false)).containsExactlyElementsIn(expectedClient);
      assertWithMessage("%s (server)", label)
          .that(supportedDelegateKeys(parsed, true)).containsExactlyElementsIn(expectedServer);
    }
    CompositeFilterConfig emptyName = parseComposite(reg, compositeAnyRunning(execute("", rbac)));
    assertThat(emptyName.delegates).hasSize(1);
    assertThat(emptyName.delegates.get(0).configs.get(0).name).isEmpty();
  }

  @Test
  public void parseRejected_errorMessages() {
    FilterRegistry reg = registryWith();
    FilterConfigParseContext ctx = parseContext(reg);
    ByteString corrupt = ByteString.copyFrom(new byte[] {(byte) 0x80});

    String disabledType = "type.googleapis.com/grpc.test.DisabledChild";
    TestFilterProvider disabled = new TestFilterProvider(disabledType, false, false);
    disabled.failOnNewInstance = true;
    FilterConfigParseContext ctxWithDisabled = parseContext(registryWith(disabled));

    Matcher keepMatching = matcherList(Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(headerMatcher("x-h", "v", skip()).getPredicate())
        .setOnMatch(skip().toBuilder().setKeepMatching(true))
        .build());
    Any corruptSkip = Any.newBuilder().setTypeUrl(
        "type.googleapis.com/envoy.extensions.filters.common.matcher.action.v3.SkipFilter")
        .setValue(corrupt).build();
    String executeUrl =
        "type.googleapis.com/envoy.extensions.filters.http.composite.v3.ExecuteFilterAction";
    Any typedStructExecute = Any.pack(TypedStruct.newBuilder().setTypeUrl(executeUrl).build());
    Any xdsTypedStructExecute = Any.pack(
        com.github.xds.type.v3.TypedStruct.newBuilder().setTypeUrl(executeUrl).build());
    Any corruptExecute = Any.newBuilder().setTypeUrl(executeUrl).setValue(corrupt).build();
    Any corruptTypedStruct = Any.newBuilder()
        .setTypeUrl("type.googleapis.com/xds.type.v3.TypedStruct").setValue(corrupt).build();
    Any badFault = Any.pack(HTTPFault.newBuilder()
        .setAbort(FaultAbort.getDefaultInstance()).build());
    Matcher invalidRegex = matcherList(Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
            .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                .setInput(headerMatcher("x-re", "v", skip())
                    .getPredicate().getSinglePredicate().getInput())
                .setValueMatch(StringMatcher.newBuilder().setSafeRegex(RegexMatcher.newBuilder()
                    .setGoogleRe2(RegexMatcher.GoogleRE2.getDefaultInstance())
                    .setRegex("[unclosed")))))
        .setOnMatch(skip())
        .build());

    Object[][] cases = new Object[][] {
        {"non-Any top-level", Struct.getDefaultInstance(), false, ctx, "Invalid message type:"},
        {"non-Any override", Struct.getDefaultInstance(), true, ctx, "Invalid message type:"},
        {"swapped override in parseFilterConfig",
            perRouteAnyRunning(skip()), false, ctx, "Expected ExtensionWithMatcher"},
        {"swapped top-level in parseFilterConfigOverride",
            compositeAnyRunning(skip()), true, ctx, "Expected ExtensionWithMatcherPerRoute"},
        {"invalid safe_regex", compositeAny(invalidRegex), false, ctx, "Failed to create matcher:"},
        {"corrupt ExtensionWithMatcher",
            Any.newBuilder().setTypeUrl(TYPE_URL_EXT_WITH_MATCHER).setValue(corrupt).build(),
            false, ctx, "Invalid proto:"},
        {"corrupt ExtensionWithMatcherPerRoute",
            Any.newBuilder().setTypeUrl(TYPE_URL_EXT_WITH_MATCHER_PER_ROUTE)
                .setValue(corrupt).build(),
            true, ctx, "Invalid proto:"},
        {"missing extension_config", Any.pack(ExtensionWithMatcher.getDefaultInstance()), false,
            ctx, "extension_config must contain a Composite proto"},
        {"missing extension_config.typed_config",
            Any.pack(ExtensionWithMatcher.newBuilder()
                .setExtensionConfig(TypedExtensionConfig.newBuilder().setName("c")).build()),
            false, ctx, "extension_config must contain a Composite proto"},
        {"wrong extension_config type URL",
            Any.pack(ExtensionWithMatcher.newBuilder()
                .setExtensionConfig(child("c", Any.pack(StringValue.of("bad")))).build()),
            false, ctx, "extension_config must contain a Composite proto"},
        {"corrupt TypedStruct in extension_config",
            Any.pack(ExtensionWithMatcher.newBuilder()
                .setExtensionConfig(child("c", corruptTypedStruct)).build()),
            false, ctx, "Invalid ExtensionWithMatcher.extension_config proto:"},
        {"unset ExtensionWithMatcherPerRoute.xds_matcher",
            Any.pack(ExtensionWithMatcherPerRoute.getDefaultInstance()), true, ctx,
            "ExtensionWithMatcherPerRoute.xds_matcher must be set"},
        {"empty Matcher", compositeAny(Matcher.getDefaultInstance()), false, ctx,
            "no matcher_list or matcher_tree"},
        {"keep_matching=true", compositeAny(keepMatching), false, ctx, "keep_matching"},
        {"corrupt SkipFilter", compositeAnyRunning(action("skip", corruptSkip)), false, ctx,
            "Could not parse SkipFilter action"},
        {"ExecuteFilterAction wrapped in TypedStruct",
            compositeAnyRunning(action("exec", typedStructExecute)), false, ctx,
            "Expected ExecuteFilterAction or SkipFilter"},
        {"ExecuteFilterAction wrapped in xDS TypedStruct",
            compositeAnyRunning(action("exec", xdsTypedStructExecute)), false, ctx,
            "Expected ExecuteFilterAction or SkipFilter"},
        {"unknown non-TypedStruct action",
            compositeAnyRunning(action("unknown", Any.pack(StringValue.of("bad")))), false, ctx,
            "Expected ExecuteFilterAction or SkipFilter"},
        {"empty OnMatch.action",
            compositeAnyRunning(Matcher.OnMatch.newBuilder()
                .setAction(com.github.xds.core.v3.TypedExtensionConfig.getDefaultInstance())
                .build()),
            false, ctx, "Expected ExecuteFilterAction or SkipFilter"},
        {"corrupt ExecuteFilterAction",
            compositeAnyRunning(action("exec", corruptExecute)), false, ctx,
            "Could not parse ExecuteFilterAction"},
        {"only dynamic_config",
            compositeAnyRunning(executeAction(ExecuteFilterAction.newBuilder()
                .setDynamicConfig(DynamicConfig.newBuilder().setName("dyn")).build())),
            false, ctx, "must specify either typed_config or filter_chain"},
        {"child missing typed_config",
            compositeAnyRunning(executeAction(ExecuteFilterAction.newBuilder()
                .setTypedConfig(TypedExtensionConfig.newBuilder().setName("empty")).build())),
            false, ctx, "Nested filter [empty] has no typed_config"},
        {"child corrupt TypedStruct",
            compositeAnyRunning(execute("bad-ts", corruptTypedStruct)), false, ctx,
            "Failed to unpack TypedStruct"},
        {"unregistered child",
            compositeAnyRunning(execute("unknown", Any.pack(StringValue.of("u")))), false, ctx,
            "Action filter not found:"},
        {"disabled child",
            compositeAnyRunning(execute("dis", typeOnlyAny(disabledType))), false, ctxWithDisabled,
            "Action filter not found: " + disabledType},
        {"invalid child config",
            compositeAnyRunning(execute("bad-fault", badFault)), false, ctx,
            "Failed to parse child filter [bad-fault]:"},
        {"invalid child config with empty name",
            compositeAnyRunning(execute("", badFault)), false, ctx,
            "Failed to parse child filter [" + FaultFilter.TYPE_URL + "]:"},
        {"terminal RouterFilter",
            compositeAnyRunning(execute("router", Any.pack(Router.getDefaultInstance()))), false,
            ctx, "Nested filter cannot be a terminal filter"},
        {"sample_percent missing default_value",
            compositeAnyRunning(executeAction(ExecuteFilterAction.newBuilder()
                .setTypedConfig(child("f", faultAbort(Status.Code.INTERNAL)))
                .setSamplePercent(RuntimeFractionalPercent.newBuilder().setRuntimeKey("k"))
                .build())),
            false, ctx, "sample_percent.default_value: field not set"},
        {"sample_percent UNRECOGNIZED denominator",
            compositeAnyRunning(executeAction(ExecuteFilterAction.newBuilder()
                .setTypedConfig(child("f", faultAbort(Status.Code.INTERNAL)))
                .setSamplePercent(RuntimeFractionalPercent.newBuilder()
                    .setDefaultValue(FractionalPercent.newBuilder()
                        .setNumerator(50).setDenominatorValue(999)))
                .build())),
            false, ctx, "Unknown denominator type:"},
    };
    for (Object[] tc : cases) {
      String label = (String) tc[0];
      FilterConfigParseContext parseCtx = (FilterConfigParseContext) tc[3];
      ConfigOrError<CompositeFilterConfig> result = (Boolean) tc[2]
          ? provider.parseFilterConfigOverride((Message) tc[1], parseCtx)
          : provider.parseFilterConfig((Message) tc[1], parseCtx);
      assertWithMessage("%s", label).that(result.config).isNull();
      assertWithMessage("%s", label).that(result.errorDetail).contains((String) tc[4]);
    }
  }

  @Test
  public void recursionDepthLimits_compositeDepth8Accepted_depth9Rejected_andMatcherDepth16() {
    FilterConfigParseContext ctx = parseContext(registryWith());
    Matcher.OnMatch leaf = execute("leaf-fault", faultAbort(Status.Code.RESOURCE_EXHAUSTED));
    assertThat(provider.parseFilterConfig(nestedCompositeAny(8, leaf), ctx).errorDetail).isNull();
    assertThat(provider.parseFilterConfigOverride(nestedPerRouteAny(8, leaf), ctx).errorDetail)
        .isNull();
    assertThat(provider.parseFilterConfig(nestedCompositeAny(9, leaf), ctx).errorDetail)
        .contains("Maximum recursion depth of 8 exceeded");
    assertThat(provider.parseFilterConfigOverride(nestedPerRouteAny(9, leaf), ctx).errorDetail)
        .contains("Maximum recursion depth of 8 exceeded");

    Matcher m16 = matcherFallingThroughTo(skip());
    for (int i = 0; i < 15; i++) {
      m16 = matcherFallingThroughTo(nested(m16));
    }
    assertThat(provider.parseFilterConfig(compositeAny(m16), ctx).errorDetail).isNull();
    assertThat(provider.parseFilterConfig(
        compositeAny(matcherFallingThroughTo(nested(m16))), ctx).errorDetail)
        .contains("Matcher tree depth exceeds limit of 16");
  }

  @Test
  public void compositeFilterConfig_equalityHashCode() {
    FilterRegistry reg = registryWith();
    CompositeFilterConfig nullA = parseComposite(reg, compositeAny(null));
    CompositeFilterConfig nullB = parseComposite(reg, compositeAny(null));
    CompositeFilterConfig skipA = parseComposite(reg, compositeAnyRunning(skip()));
    CompositeFilterConfig skipB = parseComposite(reg, compositeAnyRunning(skip()));
    CompositeFilterConfig faultCfg =
        parseComposite(reg, compositeAnyRunning(execute("f", faultAbort(Status.Code.INTERNAL))));
    assertThat(nullA).isEqualTo(nullB);
    assertThat(nullA.hashCode()).isEqualTo(nullB.hashCode());
    assertThat(skipA).isEqualTo(skipB);
    assertThat(skipA.hashCode()).isEqualTo(skipB.hashCode());
    assertThat(nullA).isNotEqualTo(skipA);
    assertThat(skipA).isNotEqualTo(faultCfg);
    assertThat(nullA.toString()).contains("matcher=none");
    assertThat(skipA.toString()).contains("matcher=set");

    try (PropertyScope unused = withSystemProperty(EXT_PROC_FLAG, "true")) {
      String insecureUrl = "type.googleapis.com/envoy.extensions.grpc_service."
          + "channel_credentials.insecure.v3.InsecureCredentials";
      ConfiguredChannelCredentials creds = ConfiguredChannelCredentials.create(
          InsecureChannelCredentials.create(),
          new GrpcServiceConfigParser.ProtoChannelCredsConfig(
              insecureUrl, Any.newBuilder().setTypeUrl(insecureUrl).build()));
      AllowedGrpcServices allowed = AllowedGrpcServices.create(ImmutableMap.of(
          "dns:///localhost:8080",
          AllowedGrpcService.builder().configuredChannelCredentials(creds).build()));
      Bootstrapper.BootstrapInfo bootstrap = Bootstrapper.BootstrapInfo.builder()
          .servers(Collections.singletonList(
              Bootstrapper.ServerInfo.create("test_target", Collections.emptyMap())))
          .node(EnvoyProtoData.Node.newBuilder().build())
          .implSpecificObject(Optional.of(GrpcBootstrapImplConfig.create(allowed)))
          .build();
      FilterRegistry epReg = registryWith(stubbedChannelExtProcProvider(cleanup));
      FilterConfigParseContext trustedCtx = FilterConfigParseContext.builder()
          .bootstrapInfo(bootstrap)
          .serverInfo(Bootstrapper.ServerInfo.create(
              "test_target", Collections.emptyMap(), false, true, false, false))
          .filterRegistry(epReg)
          .build();
      FilterConfigParseContext untrustedCtx = trustedCtx.toBuilder()
          .serverInfo(Bootstrapper.ServerInfo.create(
              "test_target", Collections.emptyMap(), false, false, false, false))
          .build();

      Any epAny = compositeAnyRunning(
          execute("ep", extProcConfig(BodySendMode.NONE, BodySendMode.NONE)));
      CompositeFilterConfig trustedEp = provider.parseFilterConfig(epAny, trustedCtx).config;
      CompositeFilterConfig untrustedEp = provider.parseFilterConfig(epAny, untrustedCtx).config;
      assertThat(trustedEp).isNotNull();
      assertThat(untrustedEp).isNotNull();
      assertThat(trustedEp).isNotEqualTo(untrustedEp);
      CompositeFilterConfig trustedEp2 = provider.parseFilterConfig(epAny, trustedCtx).config;
      assertThat(trustedEp).isEqualTo(trustedEp2);
      assertThat(trustedEp.hashCode()).isEqualTo(trustedEp2.hashCode());

      // Passthrough and SkipFilter-only configs canonicalize trustedXdsServer to false.
      for (Any emptyDelegates : Arrays.asList(compositeAny(null), compositeAnyRunning(skip()))) {
        CompositeFilterConfig t = provider.parseFilterConfig(emptyDelegates, trustedCtx).config;
        CompositeFilterConfig u = provider.parseFilterConfig(emptyDelegates, untrustedCtx).config;
        assertThat(t).isEqualTo(u);
        assertThat(t.hashCode()).isEqualTo(u.hashCode());
      }
    }
  }

  @Test
  public void samplePercent_rateCalculationAndUnsignedHighNumeratorCappedAt100Percent() {
    AtomicInteger randomRoll = new AtomicInteger();
    AtomicInteger randomCalls = new AtomicInteger();
    ThreadSafeRandom fakeRandom = new ThreadSafeRandom() {
      @Override
      public int nextInt(int bound) {
        assertThat(bound).isEqualTo(1_000_000);
        randomCalls.incrementAndGet();
        return randomRoll.get();
      }

      @Override
      public long nextLong() {
        throw new AssertionError("unexpected");
      }

      @Override
      public long nextLong(long bound) {
        throw new AssertionError("unexpected");
      }
    };
    assertThat(new FilterDelegate(ImmutableList.of(), null, null, null, fakeRandom).shouldExecute())
        .isTrue();
    assertThat(new FilterDelegate(ImmutableList.of(), null, null, percent(100), fakeRandom)
        .shouldExecute()).isTrue();
    assertThat(new FilterDelegate(ImmutableList.of(), null, null, percent(0), fakeRandom)
        .shouldExecute()).isFalse();
    assertThat(randomCalls.get()).isEqualTo(0);

    Object[][] thresholds = {
        {25, DenominatorType.HUNDRED, 250_000},
        {123, DenominatorType.TEN_THOUSAND, 12_300},
        {7, DenominatorType.MILLION, 7},
    };
    for (Object[] tc : thresholds) {
      FilterDelegate d = new FilterDelegate(ImmutableList.of(), null, null,
          FractionalPercent.newBuilder()
              .setNumerator((Integer) tc[0]).setDenominator((DenominatorType) tc[1]).build(),
          fakeRandom);
      int threshold = (Integer) tc[2];
      randomRoll.set(threshold - 1);
      assertThat(d.shouldExecute()).isTrue();
      randomRoll.set(threshold);
      assertThat(d.shouldExecute()).isFalse();
    }

    int callsBefore = randomCalls.get();
    for (int high : Arrays.asList(Integer.MIN_VALUE, -1, 1_000_001)) {
      for (DenominatorType denom : Arrays.asList(
          DenominatorType.HUNDRED, DenominatorType.TEN_THOUSAND, DenominatorType.MILLION)) {
        FilterDelegate capped = new FilterDelegate(ImmutableList.of(), null, null,
            FractionalPercent.newBuilder().setNumerator(high).setDenominator(denom).build(),
            fakeRandom);
        assertWithMessage("num=%s denom=%s", high, denom).that(capped.shouldExecute()).isTrue();
      }
    }
    assertThat(randomCalls.get()).isEqualTo(callsBefore);

    // Verify parseFilterConfig computes exact ratePerMillion values from proto sample_percent.
    FilterRegistry reg = registryWith();
    Object[][] parsedRates = {
        {null, 1_000_000},
        {FractionalPercent.newBuilder().setNumerator(25).build(), 250_000},
        {FractionalPercent.newBuilder()
            .setNumerator(50).setDenominator(DenominatorType.TEN_THOUSAND).build(), 5_000},
        {FractionalPercent.newBuilder()
            .setNumerator(7).setDenominator(DenominatorType.MILLION).build(), 7},
        {FractionalPercent.newBuilder()
            .setNumerator(105).setDenominator(DenominatorType.HUNDRED).build(), 1_000_000},
    };
    for (Object[] tc : parsedRates) {
      ExecuteFilterAction.Builder exec = ExecuteFilterAction.newBuilder()
          .setTypedConfig(child("f", faultAbort(Status.Code.INTERNAL)));
      if (tc[0] != null) {
        exec.setSamplePercent(
            RuntimeFractionalPercent.newBuilder().setDefaultValue((FractionalPercent) tc[0]));
      }
      CompositeFilterConfig parsed =
          parseComposite(reg, compositeAnyRunning(executeAction(exec.build())));
      assertThat(parsed.delegates).hasSize(1);
      assertWithMessage("sample=%s", tc[0])
          .that(parsed.delegates.get(0).ratePerMillion).isEqualTo((Integer) tc[1]);
    }
  }

  @Test
  public void nestedGcpAuthenticationFilter_reusesInstanceAndResizesCacheOnRebuild() {
    String instanceName = "gcp_authn_instance";
    FilterRegistry reg = registryWith(new GcpAuthenticationFilter.Provider());
    Map<String, Filter> activeFilters = new HashMap<>();
    FilterLookup lookup = filterLookup(reg, activeFilters);

    CompositeFilterConfig cfgSize2 = parseComposite(reg, compositeAnyRunning(
        execute(instanceName, gcpAuthnConfig(2))));
    CompositeFilterConfig cfgSize1 = parseComposite(reg, compositeAnyRunning(
        execute(instanceName, gcpAuthnConfig(1))));
    ClientInterceptor interceptor1 = CompositeFilter.INSTANCE.buildClientInterceptor(
        cfgSize2, null, new ClientBuildContext(fakeClock.getScheduledExecutorService(), lookup));
    assertThat(activeFilters).hasSize(1);
    Filter gcpFilter = activeFilters.values().iterator().next();
    assertThat(gcpFilter).isInstanceOf(GcpAuthenticationFilter.class);

    CallOptions aud1Opts = gcpAuthnCallOptions(instanceName, "TEST_AUDIENCE_1");
    CallOptions aud2Opts = gcpAuthnCallOptions(instanceName, "TEST_AUDIENCE_2");
    CallCredentials creds1a = captureCredentials(interceptor1, aud1Opts);
    CallCredentials creds1b = captureCredentials(interceptor1, aud1Opts);
    assertThat(creds1a).isNotNull();
    assertThat(creds1b).isSameInstanceAs(creds1a);

    // Rebuild with cache_size=1 reuses the exact GcpAuthenticationFilter instance and keeps entry.
    ClientInterceptor interceptor2 = CompositeFilter.INSTANCE.buildClientInterceptor(
        cfgSize1, null, new ClientBuildContext(fakeClock.getScheduledExecutorService(), lookup));
    assertThat(activeFilters).hasSize(1);
    assertThat(activeFilters.values().iterator().next()).isSameInstanceAs(gcpFilter);
    assertThat(captureCredentials(interceptor2, aud1Opts)).isSameInstanceAs(creds1a);

    // Calling a second audience evicts audience 1 from the size-1 cache.
    CallCredentials creds2 = captureCredentials(interceptor2, aud2Opts);
    assertThat(creds2).isNotNull();
    assertThat(creds2).isNotSameInstanceAs(creds1a);
    CallCredentials creds1AfterEvict = captureCredentials(interceptor2, aud1Opts);
    assertThat(creds1AfterEvict).isNotNull();
    assertThat(creds1AfterEvict).isNotSameInstanceAs(creds1a);
  }

  private static Any gcpAuthnConfig(long cacheSize) {
    return Any.pack(GcpAuthnFilterConfig.newBuilder()
        .setCacheConfig(TokenCacheConfig.newBuilder().setCacheSize(UInt64Value.of(cacheSize)))
        .build());
  }

  private static CallOptions gcpAuthnCallOptions(String instanceName, String audience) {
    String clusterName = "cluster0";
    VirtualHost vhost = VirtualHost.create(
        "vh", ImmutableList.of("example.com"), ImmutableList.of(), ImmutableMap.of());
    LdsUpdate lds = LdsUpdate.forApiListener(HttpConnectionManager.forVirtualHosts(
        0L, ImmutableList.of(vhost),
        ImmutableList.of(new NamedFilterConfig("router", RouterFilter.ROUTER_CONFIG))));
    RdsUpdate rds = new RdsUpdate(ImmutableList.of(vhost));
    EdsUpdate eds = new EdsUpdate("eds0", ImmutableMap.of(), Collections.emptyList());
    CdsUpdate cds = CdsUpdate.forEds(
            clusterName, "eds0", null, null, null, null, false, null)
        .lbPolicyConfigJsonForTesting(XdsTestUtils.getWrrLbConfigAsMap())
        .parsedMetadata(ImmutableMap.of(instanceName, new AudienceWrapper(audience)))
        .build();
    XdsConfig xdsConfig = new XdsConfig.XdsConfigBuilder()
        .setListener(lds)
        .setRoute(rds)
        .setVirtualHost(vhost)
        .addCluster(clusterName, StatusOr.fromValue(
            new XdsClusterConfig(clusterName, cds, new EndpointConfig(StatusOr.fromValue(eds)))))
        .build();
    return CallOptions.DEFAULT
        .withOption(CLUSTER_SELECTION_KEY, "cluster:" + clusterName)
        .withOption(XDS_CONFIG_CALL_OPTION_KEY, xdsConfig);
  }

  private static CallCredentials captureCredentials(
      ClientInterceptor interceptor, CallOptions callOptions) {
    AtomicReference<CallCredentials> captured = new AtomicReference<>();
    Channel recording = channelWithCall("example.com", new CallFactory() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> newCall(
          MethodDescriptor<ReqT, RespT> method, CallOptions opts) {
        captured.set(opts.getCredentials());
        return new NoopClientCall<>();
      }
    });
    ClientCall<SimpleRequest, SimpleResponse> call = interceptor.interceptCall(
        SimpleServiceGrpc.getUnaryRpcMethod(), callOptions, recording);
    call.start(new NoopClientCallListener<>(), new Metadata());
    return captured.get();
  }

  // -----------------------------------------------------------------------------------------------
  // Wrong-side short-circuit, payload access, and MatchContext host
  // -----------------------------------------------------------------------------------------------

  @Test
  public void wrongSideAndSamplePercentZero_earlierFilterNeverBuilt_matchedFailsUnavailable()
      throws Exception {
    FilterRegistry reg = registryWith();
    EchoService service = new EchoService();

    // Build with throwing default lookups: proves neither earlier nor wrong-side filter is looked
    // up when a delegate is unsupported on that side.
    CompositeFilterConfig clientCfg = parseComposite(reg, compositeAny(matcherList(
        headerMatcher("x-case", "single-zero", executeSampled("wrong-rbac", 0, denyAllRbac())),
        headerMatcher("x-case", "chain-zero", executeSampledChain(0,
            child("earlier-fault", faultAbort(Status.Code.INTERNAL)),
            child("wrong-rbac", denyAllRbac()))),
        headerMatcher("x-case", "chain-100", executeChain(
            child("earlier-fault", faultAbort(Status.Code.ABORTED)),
            child("wrong-rbac", denyAllRbac()))),
        headerMatcher("x-case", "empty-name", execute("", denyAllRbac())))));
    assertThat(supportedDelegateKeys(clientCfg, false)).isEmpty();
    ClientInterceptor clientInt = CompositeFilter.INSTANCE.buildClientInterceptor(
        clientCfg, null, ClientBuildContext.forTesting(fakeClock.getScheduledExecutorService()));
    Channel clientChan = ClientInterceptors.intercept(startInProcess(service), clientInt);
    assertThat(unaryStatus(clientChan, headers("x-case", "single-zero"))).isEqualTo(Status.OK);
    assertThat(unaryStatus(clientChan, headers("x-case", "chain-zero"))).isEqualTo(Status.OK);
    Status clientFail = unaryStatus(clientChan, headers("x-case", "chain-100"));
    assertThat(clientFail.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(clientFail.getDescription())
        .isEqualTo("Filter wrong-rbac is not supported on client side");
    Status clientEmptyNameFail = unaryStatus(clientChan, headers("x-case", "empty-name"));
    assertThat(clientEmptyNameFail.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(clientEmptyNameFail.getDescription())
        .isEqualTo("Filter " + RbacFilter.TYPE_URL + " is not supported on client side");

    CompositeFilterConfig serverCfg = parseComposite(reg, compositeAny(matcherList(
        headerMatcher("x-case", "single-zero",
            executeSampled("wrong-fault", 0, faultAbort(Status.Code.INTERNAL))),
        headerMatcher("x-case", "chain-zero", executeSampledChain(0,
            child("earlier-rbac", denyAllRbac()),
            child("wrong-fault", faultAbort(Status.Code.INTERNAL)))),
        headerMatcher("x-case", "chain-100", executeChain(
            child("earlier-rbac", denyAllRbac()),
            child("wrong-fault", faultAbort(Status.Code.ABORTED)))),
        headerMatcher("x-case", "empty-name",
            execute("", faultAbort(Status.Code.ABORTED))))));
    assertThat(supportedDelegateKeys(serverCfg, true)).isEmpty();
    ServerInterceptor serverInt = CompositeFilter.INSTANCE.buildServerInterceptor(
        serverCfg, null, ServerBuildContext.empty());
    ManagedChannel serverChan = startInProcess(service, serverInt);
    assertThat(unaryStatus(serverChan, headers("x-case", "single-zero"))).isEqualTo(Status.OK);
    assertThat(unaryStatus(serverChan, headers("x-case", "chain-zero"))).isEqualTo(Status.OK);
    Status serverFail = unaryStatus(serverChan, headers("x-case", "chain-100"));
    assertThat(serverFail.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(serverFail.getDescription())
        .isEqualTo("Filter wrong-fault is not supported on server side");
    Status serverEmptyNameFail = unaryStatus(serverChan, headers("x-case", "empty-name"));
    assertThat(serverEmptyNameFail.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(serverEmptyNameFail.getDescription())
        .isEqualTo("Filter " + FaultFilter.TYPE_URL + " is not supported on server side");
    assertThat(service.calls.get()).isEqualTo(4);
  }

  @Test
  public void payloadAccess_nestedRealExternalProcessorAndNullChildOmission() throws Exception {
    try (PropertyScope unused = withSystemProperty(EXT_PROC_FLAG, "true")) {
      String nullChildType = "type.googleapis.com/grpc.test.NullChild";
      TestFilterProvider nullChild = new TestFilterProvider(nullChildType, true, false);
      FilterRegistry reg = registryWith(stubbedChannelExtProcProvider(cleanup), nullChild);

      Any epNone = extProcConfig(BodySendMode.NONE, BodySendMode.NONE);
      Any epReq = extProcConfig(BodySendMode.GRPC, BodySendMode.NONE);
      Any epResp = extProcConfig(BodySendMode.NONE, BodySendMode.GRPC);
      Any epBoth = extProcConfig(BodySendMode.GRPC, BodySendMode.GRPC);

      CompositeFilterConfig noneCfg =
          parseComposite(reg, compositeAnyRunning(execute("ep-none", epNone)));
      CompositeFilterConfig reqCfg =
          parseComposite(reg, compositeAnyRunning(execute("ep-req", epReq)));
      assertPayloadFlags(reg, noneCfg, null, false, false);
      assertPayloadFlags(reg, reqCfg, null, true, false);
      assertPayloadFlags(reg, parseComposite(reg, compositeAnyRunning(execute("ep-resp", epResp))),
          null, false, true);
      assertPayloadFlags(reg, parseComposite(reg, compositeAnyRunning(
          execute("inner", compositeAnyRunning(execute("ep", epBoth))))), null, true, true);

      CompositeFilterConfig faultOv = parseCompositeOverride(
          reg, perRouteAnyRunning(execute("fault", faultAbort(Status.Code.INTERNAL))));
      CompositeFilterConfig epOv =
          parseCompositeOverride(reg, perRouteAnyRunning(execute("ep-ov", epBoth)));
      assertPayloadFlags(reg, reqCfg, faultOv, false, false);
      assertPayloadFlags(reg, noneCfg, epOv, true, true);

      // Wrong-side chain does not build ext_proc or set payload flags.
      assertPayloadFlags(reg, parseComposite(reg, compositeAnyRunning(executeChain(
          child("ep-wrong", epBoth), child("rbac-wrong", denyAllRbac())))), null, false, false);

      // Default contexts reject unexpected nested filter lookups.
      NamedFilterConfig missing =
          new NamedFilterConfig("null-child", new TestFilterConfig(nullChildType, "x"));
      assertThrows(IllegalStateException.class, () -> ClientBuildContext
          .forTesting(fakeClock.getScheduledExecutorService())
          .buildNestedInterceptorChain(ImmutableList.of(missing)));
      assertThrows(IllegalStateException.class, () -> ServerBuildContext.empty()
          .buildNestedInterceptorChain(ImmutableList.of(missing)));

      // Null-returning nested child is omitted cleanly and leaves payload flags unset, even if it
      // requests payload access before returning null.
      nullChild.onClientBuild = (f, ctx) -> {
        ctx.requireRequestPayloadAccess();
        ctx.requireResponsePayloadAccess();
        return null;
      };
      CompositeFilterConfig nullOnlyCfg = parseComposite(reg, compositeAnyRunning(
          execute("null-child", typeOnlyAny(nullChildType))));
      CompositeFilterConfig nullThenFaultCfg = parseComposite(reg, compositeAnyRunning(executeChain(
          child("null-child", typeOnlyAny(nullChildType)),
          child("fault", faultAbort(Status.Code.ABORTED)))));
      assertPayloadFlags(reg, nullOnlyCfg, null, false, false);
      assertThat(nullChild.buildCalls.get()).isEqualTo(1);
      assertThat(new ClientBuildContext(
          fakeClock.getScheduledExecutorService(), filterLookup(reg, new HashMap<>()))
          .buildNestedInterceptorChain(ImmutableList.of(missing)))
          .isSameInstanceAs(FilterUtils.NOOP_CLIENT_INTERCEPTOR);
      assertThat(ServerBuildContext.empty().buildNestedInterceptorChain(ImmutableList.of()))
          .isSameInstanceAs(FilterUtils.NOOP_SERVER_INTERCEPTOR);
      ManagedChannel base = startInProcess(new EchoService());
      assertThat(unaryStatus(ClientInterceptors.intercept(base, buildClient(reg, nullOnlyCfg)),
          new Metadata())).isEqualTo(Status.OK);
      assertThat(unaryStatus(
          ClientInterceptors.intercept(base, buildClient(reg, nullThenFaultCfg)),
          new Metadata()).getCode()).isEqualTo(Status.Code.ABORTED);
    }
  }

  private void assertPayloadFlags(FilterRegistry reg, CompositeFilterConfig base,
      @Nullable CompositeFilterConfig override, boolean expectedReq, boolean expectedResp) {
    ClientBuildContext ctx = new ClientBuildContext(
        fakeClock.getScheduledExecutorService(), filterLookup(reg, new HashMap<>()));
    assertThat(CompositeFilter.INSTANCE.buildClientInterceptor(base, override, ctx)).isNotNull();
    assertThat(ctx.requiresRequestPayloadAccess()).isEqualTo(expectedReq);
    assertThat(ctx.requiresResponsePayloadAccess()).isEqualTo(expectedResp);
  }

  @Test
  public void matchContext_clientIgnoresCallOptionsAuthority_andServerObservesIt()
      throws Exception {
    FilterRegistry reg = registryWith();
    EchoService service = new EchoService();
    String pathAndMethod = " && request.url_path == '/grpc.testing.SimpleService/UnaryRpc'"
        + " && request.method == 'POST'";
    CompositeFilterConfig serverCfg = parseComposite(reg, compositeAny(matcherList(
        celMatcher("request.host == 'call-host.test'" + pathAndMethod,
            execute("deny-call-host", denyAllRbac())),
        celMatcher("request.host == 'channel-host.test'" + pathAndMethod, skip()))));
    CompositeFilterConfig clientCfg = parseComposite(reg, compositeAny(matcherList(
        celMatcher("request.host == 'call-host.test'",
            execute("wrong-host", faultAbort(Status.Code.DATA_LOSS))),
        celMatcher("request.host == 'channel-host.test'" + pathAndMethod, skip()))));

    String serverName = InProcessServerBuilder.generateName();
    cleanup.register(InProcessServerBuilder.forName(serverName).directExecutor()
        .addService(ServerInterceptors.intercept(service, buildServer(reg, serverCfg)))
        .build().start());
    ManagedChannel rawChannel = cleanup.register(InProcessChannelBuilder.forName(serverName)
        .overrideAuthority("channel-host.test").directExecutor().build());
    Channel channel = ClientInterceptors.intercept(rawChannel, buildClient(reg, clientCfg));

    ClientCalls.blockingUnaryCall(channel, SimpleServiceGrpc.getUnaryRpcMethod(),
        CallOptions.DEFAULT, SimpleRequest.getDefaultInstance());
    assertThat(service.calls.get()).isEqualTo(1);

    StatusRuntimeException ex = assertThrows(StatusRuntimeException.class,
        () -> ClientCalls.blockingUnaryCall(channel, SimpleServiceGrpc.getUnaryRpcMethod(),
            CallOptions.DEFAULT.withAuthority("call-host.test"),
            SimpleRequest.getDefaultInstance()));
    assertThat(ex.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(service.calls.get()).isEqualTo(1);
  }

  @Test
  public void defensiveMatcherFailure_returnsInternalWithCause_clientAndServer()
      throws Exception {
    EchoService service = new EchoService();
    RuntimeException boom = new RuntimeException("matcher exploded");
    Metadata.Key<byte[]> boomKey = Metadata.Key.of(
        "boom-bin", new Metadata.BinaryStreamMarshaller<byte[]>() {
          @Override
          public InputStream toStream(byte[] value) {
            throw boom;
          }

          @Override
          public byte[] parseStream(InputStream stream) {
            throw new AssertionError("unexpected");
          }
        });
    Metadata badHeaders = new Metadata();
    badHeaders.put(boomKey, new byte[] {1});
    CompositeFilterConfig cfg = parseComposite(
        registryWith(), compositeAny(matcherList(headerMatcher("boom-bin", "anything", skip()))));

    ClientInterceptor clientInt = CompositeFilter.INSTANCE.buildClientInterceptor(
        cfg, null, ClientBuildContext.forTesting(fakeClock.getScheduledExecutorService()));
    AtomicReference<Status> clientClosed = new AtomicReference<>();
    ClientCall<SimpleRequest, SimpleResponse> call = clientInt.interceptCall(
        SimpleServiceGrpc.getUnaryRpcMethod(), CallOptions.DEFAULT, startInProcess(service));
    call.start(new NoopClientCallListener<SimpleResponse>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        clientClosed.set(status);
      }
    }, badHeaders);
    assertThat(clientClosed.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(clientClosed.get().getDescription())
        .isEqualTo("Failed to evaluate composite filter matcher");
    assertThat(clientClosed.get().getCause()).isSameInstanceAs(boom);

    ServerInterceptor serverInt = CompositeFilter.INSTANCE.buildServerInterceptor(
        cfg, null, ServerBuildContext.empty());
    AtomicReference<Status> serverClosed = new AtomicReference<>();
    AtomicBoolean nextCalled = new AtomicBoolean();
    ServerCall<SimpleRequest, SimpleResponse> serverCall =
        new NoopServerCall<SimpleRequest, SimpleResponse>() {
          @Override
          public void close(Status status, Metadata trailers) {
            serverClosed.set(status);
          }

          @Override
          public MethodDescriptor<SimpleRequest, SimpleResponse> getMethodDescriptor() {
            return SimpleServiceGrpc.getUnaryRpcMethod();
          }

          @Override
          public String getAuthority() {
            return "example.com";
          }
        };
    serverInt.interceptCall(serverCall, badHeaders, (c, h) -> {
      nextCalled.set(true);
      return new ServerCall.Listener<SimpleRequest>() {};
    });
    assertThat(nextCalled.get()).isFalse();
    assertThat(serverClosed.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(serverClosed.get().getDescription())
        .isEqualTo("Failed to evaluate composite filter matcher");
    assertThat(serverClosed.get().getCause()).isSameInstanceAs(boom);
    assertThat(service.calls.get()).isEqualTo(0);
  }

  // -----------------------------------------------------------------------------------------------
  // CompositeClientCall lifecycle contract, re-entrancy, and cancellation
  // -----------------------------------------------------------------------------------------------

  @Test
  public void compositeClientCall_preStartContract_failNoop_andReentrantStart() throws Exception {
    EchoService service = new EchoService();
    ManagedChannel channel = startInProcess(service);
    ClientInterceptor interceptor = buildClient(registryWith(), parseComposite(registryWith(),
        compositeAny(matcherList(headerMatcher("x-ok", "yes", skip())))));

    // 1. Pre-start calls throw IllegalStateException("Not started"); cancel before start blocks
    //    start() without dispatching to backend (even on duplicate cancel).
    ClientCall<SimpleRequest, SimpleResponse> unstarted = interceptor.interceptCall(
        SimpleServiceGrpc.getUnaryRpcMethod(), CallOptions.DEFAULT, channel);
    assertThat(unstarted.toString()).contains("delegate=null");
    for (Runnable op : Arrays.<Runnable>asList(
        () -> unstarted.request(1),
        unstarted::halfClose,
        () -> unstarted.sendMessage(SimpleRequest.getDefaultInstance()),
        () -> unstarted.setMessageCompression(true),
        unstarted::isReady,
        unstarted::getAttributes)) {
      assertThat(assertThrows(IllegalStateException.class, op::run))
          .hasMessageThat().isEqualTo("Not started");
    }
    unstarted.cancel("first", null);
    unstarted.cancel("second", null);
    assertThat(assertThrows(IllegalStateException.class,
        () -> unstarted.start(new NoopClientCallListener<>(), headers("x-ok", "yes"))))
        .hasMessageThat().isEqualTo("Call was cancelled");
    assertThat(service.calls.get()).isEqualTo(0);

    // 2. Unmatched start installs NOOP_CALL before onClose; double start throws; post-close safe.
    ClientCall<SimpleRequest, SimpleResponse> failedCall = interceptor.interceptCall(
        SimpleServiceGrpc.getUnaryRpcMethod(), CallOptions.DEFAULT, channel);
    AtomicReference<Status> closedStatus = new AtomicReference<>();
    AtomicBoolean readyDuringOnClose = new AtomicBoolean(true);
    failedCall.start(new NoopClientCallListener<SimpleResponse>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        closedStatus.set(status);
        readyDuringOnClose.set(failedCall.isReady());
        failedCall.request(1);
        failedCall.cancel("from onClose", null);
      }
    }, new Metadata());
    assertThat(closedStatus.get().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(readyDuringOnClose.get()).isFalse();
    assertThat(assertThrows(IllegalStateException.class,
        () -> failedCall.start(new NoopClientCallListener<>(), new Metadata())))
        .hasMessageThat().isEqualTo("Already started");
    failedCall.request(1);
    failedCall.sendMessage(SimpleRequest.getDefaultInstance());
    failedCall.halfClose();
    failedCall.cancel("after close", null);
    assertThat(failedCall.isReady()).isFalse();

    // 3. Re-entrant listener callback during realCall.start() sees already-published delegate.
    Channel reentrantNext = channelWithCall(channel.authority(), new CallFactory() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> newCall(
          MethodDescriptor<ReqT, RespT> method, CallOptions callOptions) {
        return new SimpleForwardingClientCall<ReqT, RespT>(channel.newCall(method, callOptions)) {
          @Override
          public void start(Listener<RespT> responseListener, Metadata headers) {
            super.start(responseListener, headers);
            responseListener.onReady();
          }
        };
      }
    });
    SettableFuture<Status> reentrantStatus = SettableFuture.create();
    AtomicBoolean onReadyInvoked = new AtomicBoolean();
    ClientCall<SimpleRequest, SimpleResponse> reentrantCall = interceptor.interceptCall(
        SimpleServiceGrpc.getUnaryRpcMethod(), CallOptions.DEFAULT, reentrantNext);
    reentrantCall.start(new NoopClientCallListener<SimpleResponse>() {
      @Override
      public void onReady() {
        onReadyInvoked.set(true);
        boolean unused = reentrantCall.isReady();
        reentrantCall.request(1);
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        reentrantStatus.set(status);
      }
    }, headers("x-ok", "yes"));
    reentrantCall.sendMessage(SimpleRequest.getDefaultInstance());
    reentrantCall.halfClose();
    assertThat(onReadyInvoked.get()).isTrue();
    assertThat(reentrantStatus.get(5, TimeUnit.SECONDS)).isEqualTo(Status.OK);

    // 4. Bidi ClientResponseObserver sets onReadyHandler before start.
    SettableFuture<Status> streamDone = SettableFuture.create();
    AtomicBoolean readyHandlerRan = new AtomicBoolean();
    Channel intercepted = ClientInterceptors.intercept(channel, interceptor,
        MetadataUtils.newAttachHeadersInterceptor(headers("x-ok", "yes")));
    SimpleServiceGrpc.newStub(intercepted).bidiStreamingRpc(
        new ClientResponseObserver<SimpleRequest, SimpleResponse>() {
          @Override
          public void beforeStart(ClientCallStreamObserver<SimpleRequest> requestStream) {
            requestStream.setOnReadyHandler(() -> {
              if (readyHandlerRan.compareAndSet(false, true)) {
                requestStream.setMessageCompression(true);
                requestStream.onNext(SimpleRequest.getDefaultInstance());
                requestStream.onCompleted();
              }
            });
          }

          @Override
          public void onNext(SimpleResponse value) {}

          @Override
          public void onError(Throwable t) {
            streamDone.set(Status.fromThrowable(t));
          }

          @Override
          public void onCompleted() {
            streamDone.set(Status.OK);
          }
        });
    assertThat(streamDone.get(5, TimeUnit.SECONDS)).isEqualTo(Status.OK);
    assertThat(readyHandlerRan.get()).isTrue();
  }

  @Test
  public void compositeClientCall_failureDispatchesOnCallExecutorInStartContext() throws Exception {
    ClientInterceptor interceptor = buildClient(registryWith(), parseComposite(registryWith(),
        compositeAny(matcherList(headerMatcher("x-ok", "yes", skip())))));
    List<Runnable> queued = new ArrayList<>();
    Executor queueingExecutor = queued::add;
    Context.Key<String> ctxKey = Context.key("composite-ctx");
    ManagedChannel channel = startInProcess(new EchoService());

    Context interceptCtx = Context.ROOT.withValue(ctxKey, "intercept-ctx");
    Context prevIntercept = interceptCtx.attach();
    ClientCall<SimpleRequest, SimpleResponse> call;
    try {
      call = interceptor.interceptCall(
          SimpleServiceGrpc.getUnaryRpcMethod(),
          CallOptions.DEFAULT.withExecutor(queueingExecutor),
          channel);
    } finally {
      interceptCtx.detach(prevIntercept);
    }
    assertThat(call.toString()).contains("delegate=null");

    AtomicReference<Status> closedStatus = new AtomicReference<>();
    AtomicReference<String> observedCtx = new AtomicReference<>();
    AtomicReference<Thread> closedThread = new AtomicReference<>();
    Context startCtx = Context.ROOT.withValue(ctxKey, "start-ctx");
    Context prevStart = startCtx.attach();
    try {
      call.start(new NoopClientCallListener<SimpleResponse>() {
        @Override
        public void onClose(Status status, Metadata trailers) {
          closedStatus.set(status);
          observedCtx.set(ctxKey.get());
          closedThread.set(Thread.currentThread());
        }
      }, new Metadata());
    } finally {
      startCtx.detach(prevStart);
    }
    assertThat(queued).hasSize(1);
    assertThat(closedStatus.get()).isNull();
    assertThat(call.isReady()).isFalse();

    Thread runner = new Thread(queued.get(0));
    runner.start();
    runner.join(5000);
    assertThat(runner.isAlive()).isFalse();
    assertThat(closedStatus.get().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(observedCtx.get()).isEqualTo("start-ctx");
    assertThat(closedThread.get()).isSameInstanceAs(runner);
  }

  @Test
  public void compositeClientCall_reentrantCancelInListenerCallbacks_forwardedOnceImmediately() {
    ClientInterceptor interceptor = alwaysSkipInterceptor();
    for (boolean inOnHeaders : Arrays.asList(true, false)) {
      List<String> events = new ArrayList<>();
      AtomicReference<String> msg = new AtomicReference<>();
      AtomicReference<Throwable> cause = new AtomicReference<>();
      Throwable firstCause = new RuntimeException("first");
      Channel next = channelWithCall("example.com", new CallFactory() {
        @Override
        public <ReqT, RespT> ClientCall<ReqT, RespT> newCall(
            MethodDescriptor<ReqT, RespT> m, CallOptions o) {
          return new NoopClientCall<ReqT, RespT>() {
            @Override
            public void start(Listener<RespT> listener, Metadata headers) {
              events.add("start-enter");
              if (inOnHeaders) {
                listener.onHeaders(new Metadata());
              } else {
                listener.onClose(Status.OK, new Metadata());
              }
              events.add("start-exit");
            }

            @Override
            public void cancel(@Nullable String message, @Nullable Throwable t) {
              events.add("cancel");
              msg.set(message);
              cause.set(t);
            }
          };
        }
      });
      ClientCall<SimpleRequest, SimpleResponse> call = interceptor.interceptCall(
          SimpleServiceGrpc.getUnaryRpcMethod(), CallOptions.DEFAULT, next);
      Runnable cancelTwice = () -> {
        call.cancel("first-reentrant", firstCause);
        call.cancel("second-reentrant", new RuntimeException("second"));
      };
      call.start(new NoopClientCallListener<SimpleResponse>() {
        @Override
        public void onHeaders(Metadata headers) {
          if (inOnHeaders) {
            cancelTwice.run();
          }
        }

        @Override
        public void onClose(Status status, Metadata trailers) {
          if (!inOnHeaders) {
            cancelTwice.run();
          }
        }
      }, new Metadata());
      assertWithMessage("inOnHeaders=%s", inOnHeaders).that(events)
          .containsExactly("start-enter", "cancel", "start-exit").inOrder();
      assertThat(msg.get()).isEqualTo("first-reentrant");
      assertThat(cause.get()).isSameInstanceAs(firstCause);
    }
  }

  @Test
  public void compositeClientCall_newCallOrStartThrows_subsequentCancelSafe() {
    ClientInterceptor interceptor = alwaysSkipInterceptor();
    RuntimeException newCallBoom = new RuntimeException("newCall boom");
    Channel throwingNewCall = channelWithCall("example.com", new CallFactory() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> newCall(
          MethodDescriptor<ReqT, RespT> m, CallOptions o) {
        throw newCallBoom;
      }
    });
    ClientCall<SimpleRequest, SimpleResponse> call1 = interceptor.interceptCall(
        SimpleServiceGrpc.getUnaryRpcMethod(), CallOptions.DEFAULT, throwingNewCall);
    assertThat(assertThrows(RuntimeException.class,
        () -> call1.start(new NoopClientCallListener<>(), new Metadata())))
        .isSameInstanceAs(newCallBoom);
    call1.cancel("after newCall boom", null);

    RuntimeException startBoom = new RuntimeException("start boom");
    AtomicReference<String> forwarded = new AtomicReference<>();
    Channel throwingStart = channelWithCall("example.com", new CallFactory() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> newCall(
          MethodDescriptor<ReqT, RespT> m, CallOptions o) {
        return new NoopClientCall<ReqT, RespT>() {
          @Override
          public void start(Listener<RespT> listener, Metadata headers) {
            throw startBoom;
          }

          @Override
          public void cancel(@Nullable String message, @Nullable Throwable cause) {
            forwarded.set(message);
          }
        };
      }
    });
    ClientCall<SimpleRequest, SimpleResponse> call2 = interceptor.interceptCall(
        SimpleServiceGrpc.getUnaryRpcMethod(), CallOptions.DEFAULT, throwingStart);
    assertThat(assertThrows(RuntimeException.class,
        () -> call2.start(new NoopClientCallListener<>(), new Metadata())))
        .isSameInstanceAs(startBoom);
    call2.cancel("after start boom", null);
    assertThat(forwarded.get()).isEqualTo("after start boom");
  }

  // -----------------------------------------------------------------------------------------------
  // Nesting, RawMessageClientInterceptor, and multiple composites
  // -----------------------------------------------------------------------------------------------

  @Test
  public void nestedCompositeWithUnsetMatcher_passthroughAndZeroNpe_clientAndServer()
      throws Exception {
    FilterRegistry reg = registryWith();
    EchoService service = new EchoService();
    CompositeFilterConfig outer =
        parseComposite(reg, compositeAnyRunning(execute("inner-unset", compositeAny(null))));
    Channel channel = ClientInterceptors.intercept(
        startInProcess(service, buildServer(reg, outer)), buildClient(reg, outer));
    assertThat(unaryStatus(channel, new Metadata())).isEqualTo(Status.OK);
    assertThat(service.calls.get()).isEqualTo(1);
  }

  @Test
  public void innerCompositeSkipFilter_skipsOnlyInnerComposite_outerSiblingStillExecutes()
      throws Exception {
    FilterRegistry reg = registryWith();
    EchoService service = new EchoService();
    Any inner = compositeAny(matcherList(headerMatcher("x-skip", "yes", skip())));
    CompositeFilterConfig clientOuter = parseComposite(reg, compositeAnyRunning(
        executeChain(child("inner", inner), child("sibling", faultAbort(Status.Code.ABORTED)))));
    CompositeFilterConfig serverOuter = parseComposite(reg, compositeAnyRunning(
        executeChain(child("inner", inner), child("sibling", denyAllRbac()))));
    ManagedChannel serverChan = startInProcess(service, buildServer(reg, serverOuter));
    Channel clientChan = ClientInterceptors.intercept(serverChan, buildClient(reg, clientOuter));
    assertThat(unaryStatus(clientChan, headers("x-skip", "yes")).getCode())
        .isEqualTo(Status.Code.ABORTED);
    assertThat(unaryStatus(serverChan, headers("x-skip", "yes")).getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(service.calls.get()).isEqualTo(0);
  }

  @Test
  public void rawMessageClientInterceptor_nestedExtProc_passesThroughUnaryAndBidiOnOtherBranches()
      throws Exception {
    try (PropertyScope unused = withSystemProperty(EXT_PROC_FLAG, "true")) {
      FilterRegistry reg = registryWith(stubbedChannelExtProcProvider(cleanup));
      Any epBoth = extProcConfig(BodySendMode.GRPC, BodySendMode.GRPC);
      CompositeFilterConfig cfg = parseComposite(reg, compositeAny(matcherList(
          headerMatcher("x-branch", "skip", skip()),
          headerMatcher("x-branch", "sampled-zero", executeSampled("ep-zero", 0, epBoth)),
          headerMatcher("x-branch", "stateful",
              execute("sf", typeOnlyAny(StatefulFilter.DEFAULT_TYPE_URL))),
          headerMatcher("x-branch", "ext-proc", execute("ep", epBoth)))));
      ClientBuildContext ctx = new ClientBuildContext(
          fakeClock.getScheduledExecutorService(), filterLookup(reg, new HashMap<>()));
      ClientInterceptor compInt = CompositeFilter.INSTANCE.buildClientInterceptor(cfg, null, ctx);
      assertThat(ctx.requiresRequestPayloadAccess()).isTrue();
      assertThat(ctx.requiresResponsePayloadAccess()).isTrue();

      ClientInterceptor chain = FilterUtils.combineClientInterceptors(ImmutableList.of(
          new XdsNameResolver.RawMessageClientInterceptor(true, true), compInt));
      Channel intercepted = ClientInterceptors.intercept(startInProcess(new EchoService()), chain);
      for (String branch : Arrays.asList("skip", "sampled-zero", "stateful")) {
        Channel branchChan = ClientInterceptors.intercept(
            intercepted, MetadataUtils.newAttachHeadersInterceptor(headers("x-branch", branch)));
        assertThat(unaryStatus(branchChan, new Metadata())).isEqualTo(Status.OK);
        List<String> received = new ArrayList<>();
        assertThat(bidiEcho(branchChan, received, "m1-" + branch, "m2-" + branch))
            .isEqualTo(Status.OK);
        assertThat(received).containsExactly("m1-" + branch, "m2-" + branch).inOrder();
      }
      Status unmatched = unaryStatus(intercepted, headers("x-branch", "unmatched"));
      assertThat(unmatched.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(unmatched.getDescription()).contains("no match");
    }
  }

  @Test
  public void multipleCompositeFiltersInSameChain_orderAndIndependentPayloadFlags()
      throws Exception {
    try (PropertyScope unused = withSystemProperty(EXT_PROC_FLAG, "true")) {
      List<String> order = new ArrayList<>();
      String tagType = "type.googleapis.com/grpc.test.TaggingFilter";
      TestFilterProvider tagProvider = new TestFilterProvider(tagType, true, false);
      tagProvider.onClientBuild = (f, ctx) -> new ClientInterceptor() {
        @Override
        public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
            MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
          order.add(f.name);
          return next.newCall(method, callOptions);
        }
      };
      FilterRegistry reg = registryWith(tagProvider, stubbedChannelExtProcProvider(cleanup));
      Any tagAny = typeOnlyAny(tagType);
      CompositeFilterConfig comp1 = parseComposite(reg, compositeAny(matcherList(
          headerMatcher("x-run", "tag", execute("first", tagAny)),
          headerMatcher("x-run", "ep",
              execute("ep", extProcConfig(BodySendMode.GRPC, BodySendMode.NONE))))));
      CompositeFilterConfig comp2 = parseComposite(reg, compositeAnyRunning(
          execute("second", tagAny)));

      FilterLookup lookup = filterLookup(reg, new HashMap<>());
      ClientBuildContext ctx1 = new ClientBuildContext(fakeClock.getScheduledExecutorService(),
          lookup);
      ClientBuildContext ctx2 = new ClientBuildContext(fakeClock.getScheduledExecutorService(),
          lookup);
      ClientInterceptor c1 = CompositeFilter.INSTANCE.buildClientInterceptor(comp1, null, ctx1);
      ClientInterceptor c2 = CompositeFilter.INSTANCE.buildClientInterceptor(comp2, null, ctx2);
      assertThat(ctx1.requiresRequestPayloadAccess()).isTrue();
      assertThat(ctx1.requiresResponsePayloadAccess()).isFalse();
      assertThat(ctx2.requiresRequestPayloadAccess()).isFalse();
      assertThat(ctx2.requiresResponsePayloadAccess()).isFalse();

      Channel intercepted = ClientInterceptors.intercept(startInProcess(new EchoService()),
          FilterUtils.combineClientInterceptors(ImmutableList.of(c1, c2)));
      assertThat(unaryStatus(intercepted, headers("x-run", "tag"))).isEqualTo(Status.OK);
      assertThat(order).containsExactly("first", "second").inOrder();
    }
  }

  @Test
  public void contentTypeMatching_clientIgnoresCallerOverride_serverPreservesInbound()
      throws Exception {
    FilterRegistry reg = registryWith();
    CompositeFilterConfig clientHeaderCfg = parseComposite(reg, compositeAny(matcherList(
        headerMatcher("content-type", "application/grpc", skip()))));
    CompositeFilterConfig clientCelCfg = parseComposite(reg, compositeAny(matcherList(
        celMatcher("request.headers['content-type'] == 'application/grpc'", skip()))));
    CompositeFilterConfig serverCfg = parseComposite(reg, compositeAny(matcherList(
        headerMatcher("content-type", "application/grpc+proto", skip()))));

    Channel clientChan = ClientInterceptors.intercept(
        startInProcess(new EchoService()),
        buildClient(reg, clientHeaderCfg),
        buildClient(reg, clientCelCfg));
    assertThat(unaryStatus(clientChan, new Metadata())).isEqualTo(Status.OK);
    // Even if the app sets content-type in client Metadata, Netty/OkHttp replace it with
    // "application/grpc" on the wire, so client matching must still see "application/grpc".
    assertThat(unaryStatus(clientChan, headers("content-type", "text/plain")))
        .isEqualTo(Status.OK);

    // Server matching preserves the inbound content-type (e.g. application/grpc+proto).
    Channel serverChan = startInProcess(new EchoService(), buildServer(reg, serverCfg));
    assertThat(unaryStatus(serverChan, headers("content-type", "application/grpc+proto")))
        .isEqualTo(Status.OK);
    assertThat(unaryStatus(serverChan, new Metadata()).getCode())
        .isEqualTo(Status.Code.UNAVAILABLE);
  }

  // -----------------------------------------------------------------------------------------------
  // Helpers
  // -----------------------------------------------------------------------------------------------

  private static FilterRegistry registryWith(Filter.Provider... extra) {
    FilterRegistry reg = FilterRegistry.newRegistry().register(
        new CompositeFilter.Provider(),
        new FaultFilter.Provider(),
        new RbacFilter.Provider(),
        new RouterFilter.Provider(),
        new StatefulFilter.Provider());
    for (Filter.Provider p : extra) {
      reg.register(p);
    }
    return reg;
  }

  private FilterLookup filterLookup(FilterRegistry reg, Map<String, Filter> active) {
    activeFilterMaps.add(active);
    return reg.newFilterLookup(active, NOOP_METRICS);
  }

  private ClientInterceptor buildClient(FilterRegistry reg, CompositeFilterConfig cfg) {
    return CompositeFilter.INSTANCE.buildClientInterceptor(cfg, null,
        new ClientBuildContext(
            fakeClock.getScheduledExecutorService(), filterLookup(reg, new HashMap<>())));
  }

  private ServerInterceptor buildServer(FilterRegistry reg, CompositeFilterConfig cfg) {
    return CompositeFilter.INSTANCE.buildServerInterceptor(
        cfg, null, new ServerBuildContext(filterLookup(reg, new HashMap<>())));
  }

  private ManagedChannel startInProcess(
      BindableService service, ServerInterceptor... serverInterceptors) throws IOException {
    String name = InProcessServerBuilder.generateName();
    cleanup.register(InProcessServerBuilder.forName(name).directExecutor()
        .addService(ServerInterceptors.intercept(service, serverInterceptors))
        .build().start());
    return cleanup.register(InProcessChannelBuilder.forName(name).directExecutor().build());
  }

  private ClientInterceptor alwaysSkipInterceptor() {
    UnifiedMatcher<FilterDelegate> matcher = UnifiedMatcher.fromProto(
        matcherFallingThroughTo(skip()), /* allowKeepMatching= */ false, a -> FilterDelegate.SKIP);
    return CompositeFilter.INSTANCE.buildClientInterceptor(
        new CompositeFilterConfig(matcher, Matcher.getDefaultInstance(), ImmutableList.of(), false),
        null, ClientBuildContext.forTesting(fakeClock.getScheduledExecutorService()));
  }

  private interface CallFactory {
    <ReqT, RespT> ClientCall<ReqT, RespT> newCall(
        MethodDescriptor<ReqT, RespT> method, CallOptions callOptions);
  }

  private static Channel channelWithCall(String authority, CallFactory factory) {
    return new Channel() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> newCall(
          MethodDescriptor<ReqT, RespT> method, CallOptions callOptions) {
        return factory.newCall(method, callOptions);
      }

      @Override
      public String authority() {
        return authority;
      }
    };
  }
}
