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
import static io.grpc.xds.CompositeFilterTestHelpers.action;
import static io.grpc.xds.CompositeFilterTestHelpers.celMatcher;
import static io.grpc.xds.CompositeFilterTestHelpers.child;
import static io.grpc.xds.CompositeFilterTestHelpers.compositeAny;
import static io.grpc.xds.CompositeFilterTestHelpers.compositeAnyRunning;
import static io.grpc.xds.CompositeFilterTestHelpers.denyAllRbac;
import static io.grpc.xds.CompositeFilterTestHelpers.execute;
import static io.grpc.xds.CompositeFilterTestHelpers.executeAction;
import static io.grpc.xds.CompositeFilterTestHelpers.executeChain;
import static io.grpc.xds.CompositeFilterTestHelpers.extensionWithMatcher;
import static io.grpc.xds.CompositeFilterTestHelpers.faultAbort;
import static io.grpc.xds.CompositeFilterTestHelpers.headerMatcher;
import static io.grpc.xds.CompositeFilterTestHelpers.headerTree;
import static io.grpc.xds.CompositeFilterTestHelpers.headers;
import static io.grpc.xds.CompositeFilterTestHelpers.matcherFallingThroughTo;
import static io.grpc.xds.CompositeFilterTestHelpers.matcherList;
import static io.grpc.xds.CompositeFilterTestHelpers.nested;
import static io.grpc.xds.CompositeFilterTestHelpers.parseComposite;
import static io.grpc.xds.CompositeFilterTestHelpers.parseCompositeOverride;
import static io.grpc.xds.CompositeFilterTestHelpers.parseContext;
import static io.grpc.xds.CompositeFilterTestHelpers.perRouteAny;
import static io.grpc.xds.CompositeFilterTestHelpers.perRouteAnyRunning;
import static io.grpc.xds.CompositeFilterTestHelpers.percent;
import static io.grpc.xds.CompositeFilterTestHelpers.skip;
import static io.grpc.xds.CompositeFilterTestHelpers.unaryStatus;
import static io.grpc.xds.CompositeFilterTestHelpers.withSystemProperty;
import static org.junit.Assert.assertThrows;

import com.github.udpa.udpa.type.v1.TypedStruct;
import com.github.xds.type.matcher.v3.Matcher;
import com.github.xds.type.matcher.v3.RegexMatcher;
import com.github.xds.type.matcher.v3.StringMatcher;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.common.util.concurrent.SettableFuture;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import io.envoyproxy.envoy.config.core.v3.GrpcService;
import io.envoyproxy.envoy.config.core.v3.RuntimeFractionalPercent;
import io.envoyproxy.envoy.extensions.common.matching.v3.ExtensionWithMatcherPerRoute;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.Composite;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.CompositePerRoute;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.DynamicConfig;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.ExecuteFilterAction;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.FilterChainConfiguration;
import io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ExternalProcessor;
import io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ProcessingMode;
import io.envoyproxy.envoy.extensions.filters.http.fault.v3.FaultAbort;
import io.envoyproxy.envoy.extensions.filters.http.fault.v3.HTTPFault;
import io.envoyproxy.envoy.extensions.filters.http.router.v3.Router;
import io.envoyproxy.envoy.type.v3.FractionalPercent;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.MetricRecorder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.internal.FakeClock;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import io.grpc.testing.GrpcCleanupRule;
import io.grpc.testing.protobuf.SimpleRequest;
import io.grpc.testing.protobuf.SimpleResponse;
import io.grpc.testing.protobuf.SimpleServiceGrpc;
import io.grpc.xds.CompositeFilter.CompositeFilterConfig;
import io.grpc.xds.CompositeFilter.FilterDelegate;
import io.grpc.xds.CompositeFilterTestHelpers.CompositeFlagRule;
import io.grpc.xds.CompositeFilterTestHelpers.EchoService;
import io.grpc.xds.CompositeFilterTestHelpers.PropertyScope;
import io.grpc.xds.Filter.FilterConfig;
import io.grpc.xds.Filter.FilterConfigParseContext;
import io.grpc.xds.Filter.FilterContext;
import io.grpc.xds.Filter.NamedFilterConfig;
import io.grpc.xds.internal.grpcservice.CachedChannelManager;
import io.grpc.xds.internal.matcher.MatchContext;
import io.grpc.xds.internal.matcher.MatchResult;
import io.grpc.xds.internal.matcher.UnifiedMatcher;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.annotation.Nullable;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Unit and component tests for {@link CompositeFilter} (gRFC A103) on real code only: the real
 * provider and registry, real nested filters, and real in-process RPCs. Behaviour that needs a
 * control plane lives in {@link CompositeFilterEnd2EndTest}.
 */
@RunWith(JUnit4.class)
public class CompositeFilterTest {
  private static final String EWM_URL = CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER;
  private static final String PER_ROUTE_URL =
      CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER_PER_ROUTE;
  private static final String COMPOSITE_URL =
      "type.googleapis.com/envoy.extensions.filters.http.composite.v3.Composite";
  private static final String COMPOSITE_PER_ROUTE_URL =
      "type.googleapis.com/envoy.extensions.filters.http.composite.v3.CompositePerRoute";
  private static final String EXECUTE_URL =
      "type.googleapis.com/envoy.extensions.filters.http.composite.v3.ExecuteFilterAction";
  private static final String SKIP_URL =
      "type.googleapis.com/envoy.extensions.filters.common.matcher.action.v3.SkipFilter";
  private static final String UDPA_TYPED_STRUCT_URL =
      "type.googleapis.com/udpa.type.v1.TypedStruct";
  private static final String XDS_TYPED_STRUCT_URL = "type.googleapis.com/xds.type.v3.TypedStruct";
  private static final String EXT_AUTHZ_URL =
      "type.googleapis.com/envoy.extensions.filters.http.ext_authz.v3.ExtAuthz";
  private static final Metadata.Key<String> ROUTE_KEY =
      Metadata.Key.of("x-route", Metadata.ASCII_STRING_MARSHALLER);
  private static final ByteString CORRUPT = ByteString.copyFrom(new byte[] {(byte) 0x80});

  @Rule public final CompositeFlagRule compositeFlag = new CompositeFlagRule();
  @Rule public final GrpcCleanupRule cleanup = new GrpcCleanupRule();

  private final RecordingFilter.Provider recording = new RecordingFilter.Provider();
  private final FilterRegistry registry = FilterRegistry.newRegistry();
  private final CompositeFilter.Provider provider = new CompositeFilter.Provider();
  private final FilterInstances instances = new FilterInstances(registry::get);
  private final ScheduledExecutorService scheduler = new FakeClock().getScheduledExecutorService();
  private final EchoService echoService = new EchoService();

  {
    registry.register(provider, recording, new FaultFilter.Provider(), new RbacFilter.Provider(),
        new RouterFilter.Provider(), new ExternalProcessorFilter.Provider(),
        new ExtAuthzFilter.Provider());
  }

  // ---------------------------------------------------------------------------------------------
  // Registration and config parsing (R1-R26, R69, R70)
  // ---------------------------------------------------------------------------------------------

  @Test
  public void providerRegistration() {
    FilterRegistry defaults = FilterRegistry.getDefaultRegistry();
    assertThat(defaults.get(EWM_URL)).isInstanceOf(CompositeFilter.Provider.class);
    assertThat(defaults.get(PER_ROUTE_URL)).isSameInstanceAs(defaults.get(EWM_URL));
    // R70: the bare Composite and CompositePerRoute types are not filters of their own, so LDS and
    // RDS treat them as unsupported (optional skipped, required NACKed).
    assertThat(defaults.get(COMPOSITE_URL)).isNull();
    assertThat(defaults.get(COMPOSITE_PER_ROUTE_URL)).isNull();
    assertThat(provider.typeUrls()).asList().containsExactly(EWM_URL, PER_ROUTE_URL);
    assertThat(provider.isClientFilter()).isTrue();
    assertThat(provider.isServerFilter()).isTrue();
    assertThat(XdsListenerResource.isTerminalFilter(
        parseComposite(registry, compositeAnyRunning(skip())))).isFalse();
  }

  @Test
  @SuppressWarnings("deprecation") // ExtensionWithMatcher.matcher, which A103 says to ignore
  public void parseAccepted_exactNestedFilterKeys() {
    Any udpaComposite = Any.pack(TypedStruct.newBuilder()
        .setTypeUrl("type.googleapis.com/envoy.extensions.filters.http.composite.v3.Composite")
        .build());
    Any xdsComposite = Any.pack(com.github.xds.type.v3.TypedStruct.newBuilder()
        .setTypeUrl("type.googleapis.com/envoy.extensions.filters.http.composite.v3.Composite")
        .build());
    Struct struct = Struct.newBuilder()
        .putFields("k", Value.newBuilder().setStringValue("v").build())
        .build();
    Any udpaChild = Any.pack(
        TypedStruct.newBuilder().setTypeUrl(RecordingFilter.TYPE_URL).setValue(struct).build());
    Any xdsChild = Any.pack(com.github.xds.type.v3.TypedStruct.newBuilder()
        .setTypeUrl(RecordingFilter.TYPE_URL).setValue(struct).build());
    Any udpaTypedStructCase = Any.pack(
        extensionWithMatcher(matcherFallingThroughTo(execute("ts", udpaChild))).toBuilder()
            .setExtensionConfig(child("composite", udpaComposite))
            .build());
    Any xdsTypedStructCase = Any.pack(
        extensionWithMatcher(matcherFallingThroughTo(execute("ts", xdsChild))).toBuilder()
            .setExtensionConfig(child("composite", xdsComposite))
            .build());

    Object[][] cases = {
        {"typed_config", compositeAny(matcherList(
            headerMatcher("h", "v", execute("child", recordingAny("cfg"))))), false,
            keys("child")},
        {"action names are ignored, even duplicate or empty", compositeAny(matcherList(
            headerMatcher("h", "1", namedAction("dup", "a")),
            headerMatcher("h", "2", namedAction("dup", "b")),
            headerMatcher("h", "3", namedAction("", "c")),
            headerMatcher("h", "4", namedAction("", "d")))), false,
            keys("a", "b", "c", "d")},
        {"nested names may be empty or repeated", compositeAnyRunning(executeChain(
            recordingChild(""), recordingChild("dup"), recordingChild("dup"))), false,
            keys("", "dup", "dup")},
        {"same nested name with different configs", compositeAny(matcherList(
            headerMatcher("h", "1", execute("shared", recordingAny("A"))),
            headerMatcher("h", "2", execute("shared", recordingAny("B"))))), false,
            keys("shared", "shared")},
        {"filter_chain wins over (invalid) typed_config", compositeAnyRunning(executeAction(
            ExecuteFilterAction.newBuilder()
                .setTypedConfig(child("ignored", Any.pack(HTTPFault.newBuilder()
                    .setAbort(FaultAbort.newBuilder().setPercentage(percent(100)))
                    .build())))
                .setFilterChain(FilterChainConfiguration.newBuilder()
                    .addTypedConfig(recordingChild("chained")))
                .build())), false,
            keys("chained")},
        {"dynamic_config is ignored", compositeAnyRunning(executeAction(
            ExecuteFilterAction.newBuilder()
                .setTypedConfig(recordingChild("typed"))
                .setDynamicConfig(DynamicConfig.newBuilder().setName("dynamic"))
                .build())), false,
            keys("typed")},
        {"empty filter_chain still wins over (invalid) typed_config", compositeAnyRunning(
            executeAction(ExecuteFilterAction.newBuilder()
                .setTypedConfig(child("ignored", Any.pack(HTTPFault.newBuilder()
                    .setAbort(FaultAbort.newBuilder().setPercentage(percent(100)))
                    .build())))
                .setFilterChain(FilterChainConfiguration.getDefaultInstance())
                .build())), false,
            keys()},
        {"sample_percent runtime_key is ignored", compositeAnyRunning(executeAction(
            ExecuteFilterAction.newBuilder()
                .setTypedConfig(recordingChild("sampled"))
                .setSamplePercent(RuntimeFractionalPercent.newBuilder()
                    .setRuntimeKey("ignored").setDefaultValue(percent(50)))
                .build())), false,
            keys("sampled")},
        {"missing xds_matcher is a passthrough", compositeAny(null), false, keys()},
        {"deprecated matcher is ignored", Any.pack(
            extensionWithMatcher(matcherFallingThroughTo(execute("x", recordingAny("x"))))
                .toBuilder()
                .setMatcher(io.envoyproxy.envoy.config.common.matcher.v3.Matcher.newBuilder()
                    .setOnNoMatch(io.envoyproxy.envoy.config.common.matcher.v3.Matcher.OnMatch
                        .newBuilder().setMatcher(
                            io.envoyproxy.envoy.config.common.matcher.v3.Matcher
                                .getDefaultInstance())))
                .build()), false,
            keys("x")},
        {"Composite body is ignored", Any.pack(
            extensionWithMatcher(matcherFallingThroughTo(execute("x", recordingAny("x"))))
                .toBuilder()
                .setExtensionConfig(child("composite", Any.pack(Composite.newBuilder()
                    .putNamedFilterChains("unused", FilterChainConfiguration.newBuilder()
                        .addTypedConfig(child("unused", Any.pack(Router.getDefaultInstance())))
                        .build())
                    .build())))
                .build()), false,
            keys("x")},
        {"udpa TypedStruct Composite and child", udpaTypedStructCase, false, keys("ts")},
        {"xds TypedStruct Composite and child", xdsTypedStructCase, false, keys("ts")},
        {"matcher_tree with nested matcher and on_no_match", compositeAny(headerTree("h", false,
            ImmutableMap.of(
                "exact", execute("e", recordingAny("e")),
                "nested", nested(matcherList(
                    headerMatcher("h2", "v", execute("n", recordingAny("n")))))),
            execute("fallback", recordingAny("f")))), false,
            keys("e", "n", "fallback")},
        {"prefix matcher_tree", compositeAny(headerTree("h", true,
            ImmutableMap.of("/a", execute("p", recordingAny("p"))), null)), false,
            keys("p")},
        {"nested composite is collected transitively", compositeAnyRunning(
            execute("inner", compositeAnyRunning(execute("leaf", recordingAny("leaf"))))), false,
            Arrays.asList("inner_" + EWM_URL, "leaf_" + RecordingFilter.TYPE_URL)},
        {"real nested filters", compositeAnyRunning(executeChain(
            child("fault", faultAbort(Status.Code.ABORTED)), child("rbac", denyAllRbac()))), false,
            Arrays.asList("fault_" + FaultFilter.TYPE_URL, "rbac_" + RbacFilter.TYPE_URL)},
        {"per-route override", perRouteAnyRunning(execute("o", recordingAny("o"))), true,
            keys("o")},
    };
    for (Object[] c : cases) {
      ConfigOrError<CompositeFilterConfig> result = parse((Message) c[1], (Boolean) c[2]);
      assertWithMessage("%s", c[0]).that(result.errorDetail).isNull();
      List<String> actual = new ArrayList<>();
      for (NamedFilterConfig nestedConfig : result.config.nestedFilterConfigs()) {
        actual.add(nestedConfig.filterStateKey());
      }
      @SuppressWarnings("unchecked")
      List<String> expected = (List<String>) c[3];
      assertWithMessage("%s", c[0]).that(actual).containsExactlyElementsIn(expected);
    }
    assertThat(parseComposite(registry, compositeAny(null)).matcher).isNull();
    // A TypedStruct child reaches its filter's parser as the unwrapped Struct.
    for (Any typedStructCase : Arrays.asList(udpaTypedStructCase, xdsTypedStructCase)) {
      NamedFilterConfig nestedConfig = Iterables.getOnlyElement(
          parseComposite(registry, typedStructCase).nestedFilterConfigs());
      assertThat(((RecordingFilter.Config) nestedConfig.filterConfig).label)
          .isEqualTo(struct.toString());
    }
  }

  @Test
  public void parseRejected_errorMessage() {
    Any valid = compositeAnyRunning(skip());
    Any udpaRouter = Any.pack(TypedStruct.newBuilder().setTypeUrl(RouterFilter.TYPE_URL).build());
    Any xdsRouter = Any.pack(
        com.github.xds.type.v3.TypedStruct.newBuilder().setTypeUrl(RouterFilter.TYPE_URL).build());
    Any invalidFault = Any.pack(HTTPFault.newBuilder()
        .setAbort(FaultAbort.newBuilder().setPercentage(percent(100)))
        .build());
    Matcher.OnMatch keepMatchingSkip = skip().toBuilder().setKeepMatching(true).build();
    Matcher badRegex = matcherList(Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
            .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                .setInput(headerMatcher("h", "v", skip()).getPredicate().getSinglePredicate()
                    .getInput())
                .setValueMatch(StringMatcher.newBuilder()
                    .setSafeRegex(RegexMatcher.newBuilder().setRegex("[unclosed")))))
        .setOnMatch(skip())
        .build());

    Object[][] cases = {
        // Envelope (R4, R6, R7, R10).
        {"not an Any", Composite.getDefaultInstance(), false, "Invalid message type:"},
        {"wrong type", Any.newBuilder().setTypeUrl(RouterFilter.TYPE_URL).build(), false,
            "Expected ExtensionWithMatcher but got: " + RouterFilter.TYPE_URL},
        {"per-route type at top level", perRouteAny(matcherFallingThroughTo(skip())), false,
            "Expected ExtensionWithMatcher but got: " + PER_ROUTE_URL},
        {"corrupt", Any.newBuilder().setTypeUrl(EWM_URL).setValue(CORRUPT).build(), false,
            "Invalid proto:"},
        {"no extension_config", Any.pack(
            extensionWithMatcher(null).toBuilder().clearExtensionConfig().build()), false,
            "ExtensionWithMatcher.extension_config must contain an empty Composite"},
        {"extension_config without typed_config", Any.pack(extensionWithMatcher(null).toBuilder()
            .setExtensionConfig(io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig
                .newBuilder().setName("composite"))
            .build()), false,
            "ExtensionWithMatcher.extension_config must contain an empty Composite"},
        {"extension_config not Composite", Any.pack(extensionWithMatcher(null).toBuilder()
            .setExtensionConfig(child("composite", Any.pack(Router.getDefaultInstance())))
            .build()), false,
            "ExtensionWithMatcher.extension_config must contain an empty Composite"},
        {"corrupt TypedStruct extension_config", Any.pack(extensionWithMatcher(null).toBuilder()
            .setExtensionConfig(child("composite",
                Any.newBuilder().setTypeUrl(UDPA_TYPED_STRUCT_URL).setValue(CORRUPT).build()))
            .build()), false,
            "Invalid ExtensionWithMatcher.extension_config proto:"},
        {"override not an Any", Composite.getDefaultInstance(), true, "Invalid message type:"},
        {"override with top-level type", valid, true,
            "Expected ExtensionWithMatcherPerRoute but got: " + EWM_URL},
        {"corrupt override", Any.newBuilder().setTypeUrl(PER_ROUTE_URL).setValue(CORRUPT).build(),
            true, "Invalid proto:"},
        {"override without xds_matcher",
            Any.pack(ExtensionWithMatcherPerRoute.getDefaultInstance()), true,
            "ExtensionWithMatcherPerRoute.xds_matcher must be set"},
        // Matcher (R11, R12).
        {"empty Matcher", compositeAny(Matcher.getDefaultInstance()), false,
            "xds_matcher: no matcher_list or matcher_tree specified"},
        {"empty override Matcher", perRouteAny(Matcher.getDefaultInstance()), true,
            "xds_matcher: no matcher_list or matcher_tree specified"},
        {"keep_matching", compositeAny(matcherList(headerMatcher("h", "v", keepMatchingSkip))),
            false, "keep_matching is not permitted"},
        {"keep_matching in override",
            perRouteAny(matcherList(headerMatcher("h", "v", keepMatchingSkip))), true,
            "keep_matching is not permitted"},
        {"invalid regex", compositeAny(badRegex), false,
            "Failed to create matcher: error parsing regexp: missing closing ]"},
        // Actions (R13, R15, R17, R69).
        {"unknown action", runningAction(Any.newBuilder()
            .setTypeUrl("type.googleapis.com/unknown.BogusAction").build()), false,
            "Expected ExecuteFilterAction or SkipFilter but got: "
                + "type.googleapis.com/unknown.BogusAction"},
        {"TypedStruct-wrapped action", runningAction(Any.pack(
            TypedStruct.newBuilder().setTypeUrl(EXECUTE_URL).build())), false,
            "Expected ExecuteFilterAction or SkipFilter but got: " + UDPA_TYPED_STRUCT_URL},
        {"corrupt SkipFilter", runningAction(
            Any.newBuilder().setTypeUrl(SKIP_URL).setValue(CORRUPT).build()), false,
            "Could not parse SkipFilter action"},
        {"corrupt ExecuteFilterAction", runningAction(
            Any.newBuilder().setTypeUrl(EXECUTE_URL).setValue(CORRUPT).build()), false,
            "Could not parse ExecuteFilterAction"},
        {"neither typed_config nor filter_chain",
            runningExecute(ExecuteFilterAction.getDefaultInstance()), false,
            "ExecuteFilterAction must specify either typed_config or filter_chain"},
        {"filter_chain_name only",
            runningExecute(ExecuteFilterAction.newBuilder().setFilterChainName("n").build()),
            false, "ExecuteFilterAction must specify either typed_config or filter_chain"},
        {"dynamic_config only", runningExecute(ExecuteFilterAction.newBuilder()
            .setDynamicConfig(DynamicConfig.newBuilder().setName("d")).build()), false,
            "ExecuteFilterAction must specify either typed_config or filter_chain"},
        {"sample_percent without default_value", runningExecute(ExecuteFilterAction.newBuilder()
            .setTypedConfig(recordingChild("c"))
            .setSamplePercent(RuntimeFractionalPercent.newBuilder().setRuntimeKey("k"))
            .build()), false,
            "ExecuteFilterAction.sample_percent.default_value: field not set"},
        {"unknown sample_percent denominator", runningExecute(ExecuteFilterAction.newBuilder()
            .setTypedConfig(recordingChild("c"))
            .setSamplePercent(RuntimeFractionalPercent.newBuilder().setDefaultValue(
                FractionalPercent.newBuilder().setNumerator(50).setDenominatorValue(9999)))
            .build()), false,
            "Unknown denominator type"},
        // Nested filters (R4, R18-R20, R70).
        {"unregistered nested type", runningChild(child("c",
            Any.newBuilder().setTypeUrl("type.googleapis.com/unregistered.Filter").build())),
            false, "Action filter not found: type.googleapis.com/unregistered.Filter"},
        {"nested filter without typed_config", runningChild(
            io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig.newBuilder()
                .setName("c").build()), false,
            "Action filter not found: "},
        {"bare Composite nested",
            runningChild(child("c", Any.pack(Composite.getDefaultInstance()))),
            false, "Action filter not found: "
                + "type.googleapis.com/envoy.extensions.filters.http.composite.v3.Composite"},
        {"CompositePerRoute nested",
            runningChild(child("c", Any.pack(CompositePerRoute.getDefaultInstance()))), false,
            "Action filter not found: type.googleapis.com/"
                + "envoy.extensions.filters.http.composite.v3.CompositePerRoute"},
        {"nested filter disabled on both sides (ext_authz flag off)",
            runningChild(child("authz", Any.newBuilder().setTypeUrl(EXT_AUTHZ_URL).build())),
            false, "Action filter not found: " + EXT_AUTHZ_URL},
        {"per-route envelope nested",
            runningChild(child("pr", perRouteAny(matcherFallingThroughTo(skip())))), false,
            "Failed to parse child filter [pr]: Expected ExtensionWithMatcher but got: "
                + PER_ROUTE_URL},
        {"invalid unnamed nested config is labelled by type",
            runningChild(child("", invalidFault)), false,
            "Failed to parse child filter [" + FaultFilter.TYPE_URL + "]:"},
        {"corrupt udpa TypedStruct child", runningChild(child("c",
            Any.newBuilder().setTypeUrl(UDPA_TYPED_STRUCT_URL).setValue(CORRUPT).build())), false,
            "Failed to unpack TypedStruct"},
        {"corrupt xds TypedStruct child", runningChild(child("c",
            Any.newBuilder().setTypeUrl(XDS_TYPED_STRUCT_URL).setValue(CORRUPT).build())), false,
            "Failed to unpack TypedStruct"},
        {"nested Router", runningChild(child("r", Any.pack(Router.getDefaultInstance()))), false,
            "Nested filter cannot be a terminal filter"},
        {"nested Router in udpa TypedStruct", runningChild(child("r", udpaRouter)), false,
            "Nested filter cannot be a terminal filter"},
        {"nested Router in xds TypedStruct", runningChild(child("r", xdsRouter)), false,
            "Nested filter cannot be a terminal filter"},
        {"Router later in a filter_chain", compositeAnyRunning(executeChain(
            recordingChild("ok"), child("r", udpaRouter))), false,
            "Nested filter cannot be a terminal filter"},
    };
    try (PropertyScope unused =
        withSystemProperty("GRPC_EXPERIMENTAL_XDS_EXT_AUTHZ_ON_CLIENT", null)) {
      for (Object[] c : cases) {
        ConfigOrError<CompositeFilterConfig> result = parse((Message) c[1], (Boolean) c[2]);
        assertWithMessage("%s", c[0]).that(result.config).isNull();
        assertWithMessage("%s", c[0]).that(result.errorDetail).contains((String) c[3]);
      }
    }
  }

  @Test
  public void recursionAndMatcherDepthLimits() {
    Any config = compositeAnyRunning(execute("c", recordingAny("c")));
    Any override = perRouteAnyRunning(execute("c", recordingAny("c")));
    FilterConfigParseContext context = parseContext(registry);
    FilterConfigParseContext depth7 = context.toBuilder().recursionDepth(7).build();
    FilterConfigParseContext depth8 = context.toBuilder().recursionDepth(8).build();
    assertThat(provider.parseFilterConfig(config, depth7).errorDetail).isNull();
    assertThat(provider.parseFilterConfigOverride(override, depth7).errorDetail).isNull();
    assertThat(provider.parseFilterConfig(config, depth8).errorDetail)
        .isEqualTo("Maximum recursion depth of 8 exceeded");
    assertThat(provider.parseFilterConfigOverride(override, depth8).errorDetail)
        .isEqualTo("Maximum recursion depth of 8 exceeded");

    // A103: eight composites nested in one another parse; a ninth exceeds the bound.
    assertThat(provider.parseFilterConfig(nestedComposites(8), context).errorDetail)
        .isNull();
    assertThat(provider.parseFilterConfig(nestedComposites(9), context).errorDetail)
        .contains("Maximum recursion depth of 8 exceeded");

    // A106: matcher nesting deeper than 16 is rejected before any nested filter is parsed; 16 is
    // accepted (Java counts one more level than C++, see A7).
    Matcher deep = matcherFallingThroughTo(execute("leaf", recordingAny("leaf")));
    for (int i = 0; i < 16; i++) {
      deep = matcherFallingThroughTo(nested(deep));
    }
    assertThat(provider.parseFilterConfig(compositeAny(deep), context).errorDetail)
        .isNull();
    Matcher siblingBeforeTooDeep = matcherList(
        headerMatcher("x-early", "v", execute("early", recordingAny("early"))),
        headerMatcher("x-deep", "v", nested(deep)));
    deep = matcherFallingThroughTo(nested(deep));
    int parsedBefore = recording.parseCount.get();
    ConfigOrError<CompositeFilterConfig> result =
        provider.parseFilterConfig(compositeAny(deep), context);
    assertThat(result.errorDetail).contains("Matcher tree depth exceeds limit of 16");
    assertThat(recording.parseCount.get()).isEqualTo(parsedBefore);
    ConfigOrError<CompositeFilterConfig> siblingResult =
        provider.parseFilterConfig(compositeAny(siblingBeforeTooDeep), context);
    assertThat(siblingResult.errorDetail).contains("Matcher tree depth exceeds limit of 16");
    assertThat(recording.parseCount.get()).isEqualTo(parsedBefore);
  }

  @Test
  public void parse_missingFilterRegistry_failsFastOnlyWhenResolvingChild() {
    FilterConfigParseContext noRegistry = parseContext();
    // FaultFilter is in FilterRegistry.getDefaultRegistry(); parsing must still fail fast instead
    // of falling back to the default registry or returning ConfigOrError.
    Matcher.OnMatch executeFault = execute("fault", faultAbort(Status.Code.ABORTED));
    NullPointerException topLevel = assertThrows(NullPointerException.class,
        () -> provider.parseFilterConfig(compositeAnyRunning(executeFault), noRegistry));
    assertThat(topLevel).hasMessageThat().contains("FilterConfigParseContext.filterRegistry()");
    NullPointerException override = assertThrows(NullPointerException.class,
        () -> provider.parseFilterConfigOverride(perRouteAnyRunning(executeFault), noRegistry));
    assertThat(override).hasMessageThat().contains("FilterConfigParseContext.filterRegistry()");

    // Configs that never resolve a child filter succeed without a filterRegistry.
    assertThat(provider.parseFilterConfig(compositeAny(null), noRegistry).errorDetail).isNull();
    assertThat(provider.parseFilterConfig(compositeAnyRunning(skip()), noRegistry).errorDetail)
        .isNull();
    assertThat(
        provider.parseFilterConfigOverride(perRouteAnyRunning(skip()), noRegistry).errorDetail)
        .isNull();
    assertThat(
        provider.parseFilterConfig(compositeAnyRunning(executeChain()), noRegistry).errorDetail)
        .isNull();
  }

  @Test
  public void configEqualityIsByValue() {
    Any a = compositeAnyRunning(execute("a", recordingAny("a")));
    CompositeFilterConfig a1 = parseComposite(registry, a);
    CompositeFilterConfig a2 = parseComposite(registry, a);
    CompositeFilterConfig b = parseComposite(registry,
        compositeAnyRunning(execute("b", recordingAny("b"))));
    CompositeFilterConfig passthrough = parseComposite(registry, compositeAny(null));

    assertThat(a1).isNotSameInstanceAs(a2);
    assertThat(a1).isEqualTo(a2);
    assertThat(a1.hashCode()).isEqualTo(a2.hashCode());
    assertThat(a1).isNotEqualTo(b);
    assertThat(a1).isNotEqualTo(passthrough);
    assertThat(passthrough).isEqualTo(parseComposite(registry, compositeAny(null)));
  }

  @Test
  public void samplePercent_ratePerMillion() {
    FixedRandom random = new FixedRandom();
    for (FractionalPercent.DenominatorType denominator : Arrays.asList(
        FractionalPercent.DenominatorType.HUNDRED,
        FractionalPercent.DenominatorType.TEN_THOUSAND,
        FractionalPercent.DenominatorType.MILLION)) {
      int half = denominator == FractionalPercent.DenominatorType.HUNDRED ? 50
          : denominator == FractionalPercent.DenominatorType.TEN_THOUSAND ? 5_000 : 500_000;
      FilterDelegate halfDelegate = delegate(half, denominator, random);
      random.value = 499_999;
      assertWithMessage("%s 499_999", denominator).that(halfDelegate.shouldExecute()).isTrue();
      random.value = 500_000;
      assertWithMessage("%s 500_000", denominator).that(halfDelegate.shouldExecute()).isFalse();

      // 0% never runs and over-100% (including uint32 values above Integer.MAX_VALUE) always
      // runs, both without drawing a random number.
      int calls = random.calls;
      assertWithMessage("%s 0", denominator)
          .that(delegate(0, denominator, random).shouldExecute()).isFalse();
      assertWithMessage("%s -1", denominator)
          .that(delegate(-1, denominator, random).shouldExecute()).isTrue();
      assertWithMessage("%s calls", denominator).that(random.calls).isEqualTo(calls);
    }
    int calls = random.calls;
    assertThat(delegate(200, FractionalPercent.DenominatorType.HUNDRED, random).shouldExecute())
        .isTrue();
    assertThat(new FilterDelegate(Collections.emptyList(), null, null, null, random)
        .shouldExecute()).isTrue();
    assertThat(random.calls).isEqualTo(calls);
  }

  // ---------------------------------------------------------------------------------------------
  // Nested filter instances (R38, R45, R46, R50, R55, R59)
  // ---------------------------------------------------------------------------------------------

  @Test
  public void nestedFilters_lookedUpByNameAndType_builtPerConfigWithoutOverride() {
    CompositeFilter composite = instances.newComposite("composite");
    CompositeFilterConfig topLevel =
        parseComposite(registry, compositeAnyRunning(execute("a", recordingAny("top"))));
    CompositeFilterConfig routeOverride = parseCompositeOverride(registry, perRouteAnyRunning(
        executeChain(child("a", recordingAny("o1")), child("b", recordingAny("o2")))));
    FilterConfig foreignOverride = () -> "type.googleapis.com/some.other.Filter";
    instances.createNested(topLevel);
    instances.createNested(routeOverride);

    assertThat(composite.buildClientInterceptor(topLevel, null, scheduler)).isNotNull();
    assertThat(composite.buildClientInterceptor(topLevel, routeOverride, scheduler)).isNotNull();
    assertThat(composite.buildServerInterceptor(topLevel, foreignOverride)).isNotNull();

    // Every build gets the nested config (never the route override) and the channel's scheduler; a
    // foreign-type override is ignored, so the top-level config applies.
    RecordingFilter a = recording.instances.get(0);
    RecordingFilter b = recording.instances.get(1);
    assertThat(a.builds).containsExactly(
        "client top override=null", "client o1 override=null", "server top override=null")
        .inOrder();
    assertThat(b.builds).containsExactly("client o2 override=null");
    assertThat(a.schedulers).containsExactly(scheduler, scheduler);

    // The composite never retires nested instances, not even when closed itself.
    composite.close();
    assertThat(a.closed).isFalse();
    assertThat(b.closed).isFalse();

    // Instances not created by the xDS resolver/server have no lookup and fail fast.
    NullPointerException noLookup = assertThrows(NullPointerException.class, () ->
        new CompositeFilter(null).buildClientInterceptor(topLevel, null, scheduler));
    assertThat(noLookup).hasMessageThat().contains("FilterContext.filterLookup()");
    NullPointerException noInstance = assertThrows(NullPointerException.class, () ->
        new CompositeFilter(config -> null).buildServerInterceptor(topLevel, null));
    assertThat(noInstance).hasMessageThat()
        .contains("No filter instance for nested filter a_" + RecordingFilter.TYPE_URL);
  }

  @Test
  public void payloadAccess_onlyClientSupportedNestedFiltersOfEffectiveConfig() {
    try (PropertyScope unused =
        withSystemProperty("GRPC_EXPERIMENTAL_XDS_EXT_PROC_ON_CLIENT", "true")) {
      CompositeFilter composite = instances.newComposite("composite");
      CompositeFilterConfig topLevel = parseComposite(registry, compositeAny(matcherList(
          headerMatcher("x", "read", execute("request_reader", extProc(true, false))),
          headerMatcher("x", "skip", skip()))));
      FilterConfig foreignOverride = () -> "type.googleapis.com/some.other.Filter";
      CompositeFilterConfig nestedComposite = parseComposite(registry, compositeAnyRunning(
          execute("inner", compositeAnyRunning(execute("nested_reader", extProc(false, true))))));
      CompositeFilterConfig clientUnsupported = parseComposite(registry, compositeAnyRunning(
          executeChain(child("reader", extProc(true, true)), child("rbac", denyAllRbac()))));
      CompositeFilterConfig passthrough = parseComposite(registry, compositeAny(null));
      instances.createNested(topLevel);
      instances.createNested(nestedComposite);
      instances.createNested(clientUnsupported);

      assertThat(composite.requiresRequestPayloadAccess(topLevel, null)).isTrue();
      assertThat(composite.requiresResponsePayloadAccess(topLevel, null)).isFalse();
      // An override of another type is ignored, so the top-level matcher's nested filters count.
      assertThat(composite.requiresRequestPayloadAccess(topLevel, foreignOverride)).isTrue();
      assertThat(composite.requiresResponsePayloadAccess(topLevel, foreignOverride)).isFalse();
      // Filters nested in a nested composite count too.
      assertThat(composite.requiresRequestPayloadAccess(nestedComposite, null)).isFalse();
      assertThat(composite.requiresResponsePayloadAccess(nestedComposite, null)).isTrue();
      // A chain that cannot run on the client never reads payloads there.
      assertThat(composite.requiresRequestPayloadAccess(clientUnsupported, null)).isFalse();
      assertThat(composite.requiresResponsePayloadAccess(clientUnsupported, null)).isFalse();
      assertThat(composite.requiresRequestPayloadAccess(passthrough, null)).isFalse();
      assertThat(composite.requiresResponsePayloadAccess(passthrough, null)).isFalse();
    }
  }

  @Test
  public void unsupportedSecondFilter_earlierFiltersNeverBuilt() throws Exception {
    // Client: [ext_proc, rbac]. RBAC is server-only, so ext_proc must not build an interceptor
    // (which would open its side channel).
    AtomicInteger createdChannels = new AtomicInteger();
    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      createdChannels.incrementAndGet();
      return cleanup.register(InProcessChannelBuilder.forName("unused").directExecutor().build());
    });
    ExternalProcessorFilter.Provider realExtProc = new ExternalProcessorFilter.Provider();
    registry.register(new Filter.Provider() {
      @Override
      public String[] typeUrls() {
        return realExtProc.typeUrls();
      }

      @Override
      public boolean isClientFilter() {
        return realExtProc.isClientFilter();
      }

      @Override
      public Filter newInstance(FilterContext context) {
        return new ExternalProcessorFilter(context, channelManager);
      }

      @Override
      public ConfigOrError<? extends FilterConfig> parseFilterConfig(
          Message rawProtoMessage, FilterConfigParseContext context) {
        return realExtProc.parseFilterConfig(rawProtoMessage, context);
      }

      @Override
      public ConfigOrError<? extends FilterConfig> parseFilterConfigOverride(
          Message rawProtoMessage, FilterConfigParseContext context) {
        return realExtProc.parseFilterConfigOverride(rawProtoMessage, context);
      }
    });
    try (PropertyScope unused =
        withSystemProperty("GRPC_EXPERIMENTAL_XDS_EXT_PROC_ON_CLIENT", "true")) {
      CompositeFilterConfig brokenClientChain = parseComposite(registry, compositeAnyRunning(
          executeChain(child("ext_proc", extProc(true, false)), child("rbac", denyAllRbac()))));
      instances.createNested(brokenClientChain);
      ClientInterceptor client = instances.newComposite("composite")
          .buildClientInterceptor(brokenClientChain, null, scheduler);
      Status status = unaryStatus(inProcessChannel(null, client), new Metadata());
      assertThat(status.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(status.getDescription()).isEqualTo("Filter rbac is not supported on client side");
      assertThat(createdChannels.get()).isEqualTo(0);
    }

    // Server: [recording, fault]. Fault is client-only, so the shared recording instance must
    // not be built with this chain's config.
    CompositeFilterConfig brokenServerChain = parseComposite(registry, compositeAnyRunning(
        executeChain(child("shared", recordingAny("broken-chain")),
            child("fault", faultAbort(Status.Code.ABORTED)))));
    instances.createNested(brokenServerChain);
    ServerInterceptor server =
        instances.newComposite("composite").buildServerInterceptor(brokenServerChain, null);
    Status status = unaryStatus(inProcessChannel(server), new Metadata());
    assertThat(status.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(status.getDescription()).isEqualTo("Filter fault is not supported on server side");
    assertThat(recording.instances.get(0).builds).isEmpty();
    assertThat(echoService.calls.get()).isEqualTo(0);
  }

  // ---------------------------------------------------------------------------------------------
  // Runtime on a real in-process transport (R34, R37, R51, R57, R60-R62)
  // ---------------------------------------------------------------------------------------------

  @Test
  public void streamingRpc_matchedOnceAtStart_bothSides_nullChildPassesThrough() throws Exception {
    // A composite without a matcher builds no interceptor on either side.
    CompositeFilterConfig passthrough = parseComposite(registry, compositeAny(null));
    assertThat(instances.newComposite("composite").buildClientInterceptor(
        passthrough, null, scheduler)).isNull();
    assertThat(instances.newComposite("composite").buildServerInterceptor(passthrough, null))
        .isNull();

    Any config = compositeAny(matcherList(
        headerMatcher(ROUTE_KEY.name(), "run", execute("rec", recordingAny("run"))),
        headerMatcher(ROUTE_KEY.name(), "null", execute("null", recordingAny("null"))),
        headerMatcher(ROUTE_KEY.name(), "mixed", executeChain(
            child("null", recordingAny("null")), child("rec2", recordingAny("mixed"))))));
    CompositeFilter composite = instances.newComposite("composite");
    CompositeFilterConfig parsed = parseComposite(registry, config);
    instances.createNested(parsed);
    ManagedChannel channel = inProcessChannel(
        composite.buildServerInterceptor(parsed, null),
        composite.buildClientInterceptor(parsed, null, scheduler));

    assertThat(bidiEcho(channel, "run", 3)).containsExactly("m0", "m1", "m2").inOrder();
    assertThat(bidiEcho(channel, "run", 1)).containsExactly("m0");
    RecordingFilter rec = recording.instances.get(0);
    assertThat(rec.clientRpcs.get()).isEqualTo(2);
    assertThat(rec.serverRpcs.get()).isEqualTo(2);
    // Interceptors are built with the config, not per RPC.
    assertThat(rec.builds).containsExactly("server run override=null", "client run override=null")
        .inOrder();

    // Nested filters that build no interceptor leave the RPC untouched on both sides, alone or
    // next to one that does.
    assertThat(bidiEcho(channel, "null", 2)).containsExactly("m0", "m1").inOrder();
    assertThat(recording.instances.get(1).builds).containsExactly(
        "server null override=null", "server null override=null",
        "client null override=null", "client null override=null").inOrder();
    assertThat(rec.clientRpcs.get()).isEqualTo(2);
    assertThat(rec.serverRpcs.get()).isEqualTo(2);
    assertThat(bidiEcho(channel, "mixed", 2)).containsExactly("m0", "m1").inOrder();
    RecordingFilter rec2 = recording.instances.get(2);
    assertThat(rec2.clientRpcs.get()).isEqualTo(1);
    assertThat(rec2.serverRpcs.get()).isEqualTo(1);
    assertThat(echoService.calls.get()).isEqualTo(4);
  }

  @Test
  public void exactMatchTree_nestedMatcherMisses_executesOnNoMatch_clientAndServer() {
    Any config = compositeAny(headerTree(
        ROUTE_KEY.name(),
        false,
        ImmutableMap.of(
            "nested", nested(matcherList(
                headerMatcher("x-sub", "hit", execute("nested", recordingAny("nested")))))),
        execute("fallback", recordingAny("fallback"))));
    CompositeFilter composite = instances.newComposite("composite");
    CompositeFilterConfig parsed = parseComposite(registry, config);
    instances.createNested(parsed);

    ManagedChannel clientOnly =
        inProcessChannel(null, composite.buildClientInterceptor(parsed, null, scheduler));
    ManagedChannel serverOnly =
        inProcessChannel(composite.buildServerInterceptor(parsed, null));

    RecordingFilter nestedFilter = findRecordingFilter("nested");
    RecordingFilter fallbackFilter = findRecordingFilter("fallback");

    // Client and server: key matches "nested", nested matcher misses -> runs on_no_match.
    Metadata missNested = headers(ROUTE_KEY.name(), "nested", "x-sub", "miss");
    assertThat(unaryStatus(clientOnly, missNested).getCode()).isEqualTo(Status.Code.OK);
    assertThat(unaryStatus(serverOnly, missNested).getCode()).isEqualTo(Status.Code.OK);
    assertThat(echoService.calls.get()).isEqualTo(2);
    assertThat(nestedFilter.clientRpcs.get()).isEqualTo(0);
    assertThat(nestedFilter.serverRpcs.get()).isEqualTo(0);
    assertThat(fallbackFilter.clientRpcs.get()).isEqualTo(1);
    assertThat(fallbackFilter.serverRpcs.get()).isEqualTo(1);

    // Sanity check: when nested matcher hits, nested filter runs on both sides.
    Metadata hitNested = headers(ROUTE_KEY.name(), "nested", "x-sub", "hit");
    assertThat(unaryStatus(clientOnly, hitNested).getCode()).isEqualTo(Status.Code.OK);
    assertThat(unaryStatus(serverOnly, hitNested).getCode()).isEqualTo(Status.Code.OK);
    assertThat(echoService.calls.get()).isEqualTo(4);
    assertThat(nestedFilter.clientRpcs.get()).isEqualTo(1);
    assertThat(nestedFilter.serverRpcs.get()).isEqualTo(1);
    assertThat(fallbackFilter.clientRpcs.get()).isEqualTo(1);
    assertThat(fallbackFilter.serverRpcs.get()).isEqualTo(1);
  }

  @Test
  public void prefixMatchTree_nestedMatcherMisses_fallsBackToShorterOrOnNoMatch_clientAndServer() {
    Any config = compositeAny(headerTree(
        ROUTE_KEY.name(),
        true,
        ImmutableMap.of(
            "/api/v1", nested(matcherList(
                headerMatcher("x-v1", "hit", execute("v1", recordingAny("v1"))))),
            "/api", nested(matcherList(
                headerMatcher("x-api", "hit", execute("api", recordingAny("api")))))),
        execute("fallback", recordingAny("fallback"))));
    CompositeFilter composite = instances.newComposite("composite");
    CompositeFilterConfig parsed = parseComposite(registry, config);
    instances.createNested(parsed);

    ManagedChannel clientOnly =
        inProcessChannel(null, composite.buildClientInterceptor(parsed, null, scheduler));
    ManagedChannel serverOnly =
        inProcessChannel(composite.buildServerInterceptor(parsed, null));

    RecordingFilter v1Filter = findRecordingFilter("v1");
    RecordingFilter apiFilter = findRecordingFilter("api");
    RecordingFilter fallbackFilter = findRecordingFilter("fallback");

    // 1. Longest prefix (/api/v1) nested matcher misses -> falls back to shorter prefix (/api).
    Metadata toShorter = headers(ROUTE_KEY.name(), "/api/v1/users", "x-v1", "miss", "x-api", "hit");
    assertThat(unaryStatus(clientOnly, toShorter).getCode()).isEqualTo(Status.Code.OK);
    assertThat(unaryStatus(serverOnly, toShorter).getCode()).isEqualTo(Status.Code.OK);
    assertThat(echoService.calls.get()).isEqualTo(2);
    assertThat(v1Filter.clientRpcs.get()).isEqualTo(0);
    assertThat(v1Filter.serverRpcs.get()).isEqualTo(0);
    assertThat(apiFilter.clientRpcs.get()).isEqualTo(1);
    assertThat(apiFilter.serverRpcs.get()).isEqualTo(1);
    assertThat(fallbackFilter.clientRpcs.get()).isEqualTo(0);
    assertThat(fallbackFilter.serverRpcs.get()).isEqualTo(0);

    // 2. All matching prefixes' nested matchers miss -> falls back to outer on_no_match.
    Metadata toFallback =
        headers(ROUTE_KEY.name(), "/api/v1/users", "x-v1", "miss", "x-api", "miss");
    assertThat(unaryStatus(clientOnly, toFallback).getCode()).isEqualTo(Status.Code.OK);
    assertThat(unaryStatus(serverOnly, toFallback).getCode()).isEqualTo(Status.Code.OK);
    assertThat(echoService.calls.get()).isEqualTo(4);
    assertThat(v1Filter.clientRpcs.get()).isEqualTo(0);
    assertThat(v1Filter.serverRpcs.get()).isEqualTo(0);
    assertThat(apiFilter.clientRpcs.get()).isEqualTo(1);
    assertThat(apiFilter.serverRpcs.get()).isEqualTo(1);
    assertThat(fallbackFilter.clientRpcs.get()).isEqualTo(1);
    assertThat(fallbackFilter.serverRpcs.get()).isEqualTo(1);

    // 3. Sanity check: when longest prefix (/api/v1) nested matcher hits, v1 filter runs.
    Metadata toLongest = headers(ROUTE_KEY.name(), "/api/v1/users", "x-v1", "hit", "x-api", "hit");
    assertThat(unaryStatus(clientOnly, toLongest).getCode()).isEqualTo(Status.Code.OK);
    assertThat(unaryStatus(serverOnly, toLongest).getCode()).isEqualTo(Status.Code.OK);
    assertThat(echoService.calls.get()).isEqualTo(6);
    assertThat(v1Filter.clientRpcs.get()).isEqualTo(1);
    assertThat(v1Filter.serverRpcs.get()).isEqualTo(1);
    assertThat(apiFilter.clientRpcs.get()).isEqualTo(1);
    assertThat(apiFilter.serverRpcs.get()).isEqualTo(1);
    assertThat(fallbackFilter.clientRpcs.get()).isEqualTo(1);
    assertThat(fallbackFilter.serverRpcs.get()).isEqualTo(1);
  }

  private RecordingFilter findRecordingFilter(String label) {
    for (RecordingFilter filter : recording.instances) {
      for (String build : filter.builds) {
        if (build.startsWith("client " + label + " ")
            || build.startsWith("server " + label + " ")) {
          return filter;
        }
      }
    }
    throw new AssertionError("RecordingFilter not found for label: " + label);
  }

  @Test
  public void matchContext_hostPathAndMethod() {
    // Client: CallOptions authority takes precedence over the channel's.
    ClientInterceptor callHost = clientInterceptor(compositeAny(matcherList(
        celMatcher("request.host == 'call-host'", skip()))));
    ManagedChannel channel = inProcessChannel(null, callHost);
    assertThat(callStatus(channel.newCall(unaryMethod(), CallOptions.DEFAULT
        .withAuthority("call-host").withDeadlineAfter(5, TimeUnit.SECONDS)))).isEqualTo(
        Status.Code.OK);
    Status channelAuthority = unaryStatus(channel, new Metadata());
    assertThat(channelAuthority.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(channelAuthority.getDescription()).isEqualTo("no match found in composite filter");
    assertThat(echoService.calls.get()).isEqualTo(1);

    // Server: host is the call's authority; path is "/" + full method name; method is POST.
    ServerInterceptor server = instances.newComposite("composite").buildServerInterceptor(
        parseComposite(registry, compositeAny(matcherList(celMatcher(
            "request.host == 'channel-host' && request.method == 'POST'"
                + " && request.path == '/" + unaryMethod().getFullMethodName() + "'",
            skip())))), null);
    ManagedChannel serverChannel = inProcessChannel(server);
    assertThat(unaryStatus(serverChannel, new Metadata()).getCode()).isEqualTo(Status.Code.OK);
    assertThat(echoService.calls.get()).isEqualTo(2);
    StatusRuntimeException otherPath = assertThrows(StatusRuntimeException.class, () ->
        ClientCalls.blockingServerStreamingCall(serverChannel,
            SimpleServiceGrpc.getServerStreamingRpcMethod(), CallOptions.DEFAULT,
            SimpleRequest.getDefaultInstance()).hasNext());
    assertThat(otherPath.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(otherPath.getStatus().getDescription())
        .isEqualTo("no match found in composite filter");
    ServerInterceptor otherHost = instances.newComposite("composite").buildServerInterceptor(
        parseComposite(registry, compositeAny(matcherList(
            celMatcher("request.host == 'other-host'", skip())))), null);
    Status otherHostStatus = unaryStatus(inProcessChannel(otherHost), new Metadata());
    assertThat(otherHostStatus.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(otherHostStatus.getDescription()).isEqualTo("no match found in composite filter");
    assertThat(echoService.calls.get()).isEqualTo(2);
  }

  @Test
  public void defensiveMatcherFailures_failRpc() {
    // A matcher that throws fails the RPC with UNAVAILABLE on either side (Mark's ruling).
    IllegalStateException boom = new IllegalStateException("boom");
    UnifiedMatcher<FilterDelegate> throwing = new UnifiedMatcher<FilterDelegate>() {
      @Override
      public MatchResult<FilterDelegate> match(MatchContext context) {
        throw boom;
      }

      @Override
      public void forEachAction(Consumer<FilterDelegate> actionConsumer) {}
    };
    CompositeFilterConfig throwingConfig = new CompositeFilterConfig(throwing, null);
    CompositeFilter composite = instances.newComposite("composite");
    StatusRuntimeException client = assertThrows(StatusRuntimeException.class, () ->
        SimpleServiceGrpc.newBlockingStub(inProcessChannel(null,
            composite.buildClientInterceptor(throwingConfig, null, scheduler)))
            .unaryRpc(SimpleRequest.getDefaultInstance()));
    assertThat(client.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(client.getStatus().getDescription())
        .isEqualTo("composite filter matcher evaluation failed");
    assertThat(client.getStatus().getCause()).isSameInstanceAs(boom);
    Status server = unaryStatus(
        inProcessChannel(composite.buildServerInterceptor(throwingConfig, null)), new Metadata());
    assertThat(server.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(server.getDescription()).isEqualTo("composite filter matcher evaluation failed");

    // Unreachable with configs the parser accepts, so built directly: more than one action, and
    // an action the interceptor map does not know.
    Matcher.OnMatch keepMatchingSkip = skip().toBuilder().setKeepMatching(true).build();
    UnifiedMatcher<FilterDelegate> twoActions = UnifiedMatcher.fromProto(
        matcherList(headerMatcher(ROUTE_KEY.name(), "x", keepMatchingSkip),
            headerMatcher(ROUTE_KEY.name(), "x", skip())),
        /* allowKeepMatching= */ true, /* allowEmptyMatcher= */ false,
        unused -> FilterDelegate.SKIP);
    UnifiedMatcher<FilterDelegate> real = UnifiedMatcher.fromProto(
        matcherList(headerMatcher(ROUTE_KEY.name(), "x", skip())), false, false,
        unused -> new FilterDelegate(Collections.emptyList(), null, null, null));
    UnifiedMatcher<FilterDelegate> unknownDelegate = new UnifiedMatcher<FilterDelegate>() {
      @Override
      public MatchResult<FilterDelegate> match(MatchContext context) {
        return real.match(context);
      }

      @Override
      public void forEachAction(Consumer<FilterDelegate> actionConsumer) {}
    };
    Metadata headers = headers(ROUTE_KEY.name(), "x");
    Status multiple = unaryStatus(inProcessChannel(null, composite.buildClientInterceptor(
        new CompositeFilterConfig(twoActions, null), null, scheduler)), headers);
    assertThat(multiple.getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(multiple.getDescription())
        .isEqualTo("composite filter: matcher succeeded but did not return actions");
    Status unknown = unaryStatus(inProcessChannel(null, composite.buildClientInterceptor(
        new CompositeFilterConfig(unknownDelegate, null), null, scheduler)), headers);
    assertThat(unknown.getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(unknown.getDescription())
        .isEqualTo("no filter chain found for matched composite filter action");
    assertThat(echoService.calls.get()).isEqualTo(0);
  }

  @Test
  public void clientCallContract() throws Exception {
    ManagedChannel channel = inProcessChannel(null);
    ClientInterceptor skipAll = clientInterceptor(compositeAnyRunning(skip()));
    ClientInterceptor noMatch = clientInterceptor(
        compositeAny(matcherList(headerMatcher("x-never-sent", "never", skip()))));

    // Before start(): every method but cancel() throws; toString() does not.
    ClientCall<SimpleRequest, SimpleResponse> unstarted = newCall(skipAll, channel, unaryMethod());
    List<Runnable> preStart = Arrays.asList(
        () -> unstarted.request(1),
        unstarted::halfClose,
        () -> unstarted.sendMessage(SimpleRequest.getDefaultInstance()),
        () -> unstarted.setMessageCompression(true),
        unstarted::isReady,
        unstarted::getAttributes);
    for (Runnable method : preStart) {
      IllegalStateException e = assertThrows(IllegalStateException.class, method::run);
      assertThat(e).hasMessageThat().isEqualTo("Not started");
    }
    assertThat(unstarted.toString()).isNotNull();
    unstarted.cancel("cancelled before start", null);

    // start() may be called once.
    ClientCall<SimpleRequest, SimpleResponse> started = newCall(skipAll, channel, unaryMethod());
    RecordingListener startedListener = new RecordingListener();
    started.start(startedListener, new Metadata());
    assertThat(assertThrows(IllegalStateException.class,
        () -> started.start(new RecordingListener(), new Metadata())))
        .hasMessageThat().isEqualTo("Already started");
    started.cancel("done", null);
    assertThat(startedListener.status.get(5, TimeUnit.SECONDS).getCode())
        .isEqualTo(Status.Code.CANCELLED);

    // A failed start() closes the listener and cannot be repeated (see also
    // reentrantCallsFromListenerDuringStart for the inert call it leaves behind).
    ClientCall<SimpleRequest, SimpleResponse> failed = newCall(noMatch, channel, unaryMethod());
    RecordingListener failedListener = new RecordingListener();
    failed.start(failedListener, new Metadata());
    Status failure = failedListener.status.get(5, TimeUnit.SECONDS);
    assertThat(failure.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(failure.getDescription()).isEqualTo("no match found in composite filter");
    assertThat(assertThrows(IllegalStateException.class,
        () -> failed.start(new RecordingListener(), new Metadata())))
        .hasMessageThat().isEqualTo("Already started");
    // No unary call above ever reached the server.
    assertThat(echoService.calls.get()).isEqualTo(0);

    // cancel() after start() reaches the real call and the server.
    ClientCall<SimpleRequest, SimpleResponse> bidi =
        newCall(skipAll, channel, SimpleServiceGrpc.getBidiStreamingRpcMethod());
    RecordingListener bidiListener = new RecordingListener();
    bidi.start(bidiListener, new Metadata());
    bidi.request(1);
    bidi.sendMessage(SimpleRequest.getDefaultInstance());
    assertThat(echoService.bidiStarted.await(5, TimeUnit.SECONDS)).isTrue();
    RuntimeException cause = new RuntimeException("why");
    bidi.cancel("bye", cause);
    Status cancelled = bidiListener.status.get(5, TimeUnit.SECONDS);
    assertThat(cancelled.getCode()).isEqualTo(Status.Code.CANCELLED);
    assertThat(cancelled.getDescription()).isEqualTo("bye");
    assertThat(cancelled.getCause()).isSameInstanceAs(cause);
    assertThat(echoService.bidiCancelled.await(5, TimeUnit.SECONDS)).isTrue();
  }

  /**
   * With the in-process transport and direct executors, the whole of start() runs on the caller's
   * stack, including the listener callbacks. Whatever the listener does re-entrantly must reach
   * the right call: the real one after a match, the inert one after a failure.
   */
  @Test
  public void reentrantCallsFromListenerDuringStart() throws Exception {
    // Marks the composite call's start(); the composite interceptor runs inside this one.
    AtomicBoolean inStart = new AtomicBoolean();
    ClientInterceptor startTracker = new ClientInterceptor() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
          MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
        return new ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
            next.newCall(method, callOptions)) {
          @Override
          public void start(Listener<RespT> listener, Metadata headers) {
            inStart.set(true);
            try {
              super.start(listener, headers);
            } finally {
              inStart.set(false);
            }
          }
        };
      }
    };
    ManagedChannel channel = inProcessChannel(
        null, clientInterceptor(compositeAnyRunning(skip())), startTracker);
    AtomicBoolean sentInsideStart = new AtomicBoolean();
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
                sentInsideStart.set(inStart.get());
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
    assertThat(response.get(5, TimeUnit.SECONDS).getResponseMessage()).isEqualTo("streamed 1");
    // The message really was sent from inside the composite call's start().
    assertThat(sentInsideStart.get()).isTrue();

    ClientCall<SimpleRequest, SimpleResponse> failed = newCall(
        clientInterceptor(compositeAny(matcherList(headerMatcher("x-never-sent", "n", skip())))),
        channel, unaryMethod());
    List<Throwable> errors = new CopyOnWriteArrayList<>();
    SettableFuture<Status> closed = SettableFuture.create();
    failed.start(new ClientCall.Listener<SimpleResponse>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        try {
          assertThat(failed.isReady()).isFalse();
          failed.request(1);
          failed.sendMessage(SimpleRequest.getDefaultInstance());
          failed.setMessageCompression(true);
          failed.halfClose();
          failed.cancel("from onClose", null);
        } catch (Throwable t) {
          errors.add(t);
        }
        closed.set(status);
      }
    }, new Metadata());
    Status closedStatus = closed.get(5, TimeUnit.SECONDS);
    assertThat(closedStatus.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(closedStatus.getDescription()).isEqualTo("no match found in composite filter");
    assertThat(errors).isEmpty();
    assertThat(echoService.calls.get()).isEqualTo(1);
  }

  // ---------------------------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------------------------

  private ConfigOrError<CompositeFilterConfig> parse(Message input, boolean override) {
    return override
        ? provider.parseFilterConfigOverride(input, parseContext(registry))
        : provider.parseFilterConfig(input, parseContext(registry));
  }

  private static List<String> keys(String... recordingNames) {
    List<String> keys = new ArrayList<>();
    for (String name : recordingNames) {
      keys.add(name + "_" + RecordingFilter.TYPE_URL);
    }
    return keys;
  }

  private static Any recordingAny(String label) {
    return Any.newBuilder()
        .setTypeUrl(RecordingFilter.TYPE_URL)
        .setValue(ByteString.copyFromUtf8(label))
        .build();
  }

  private static io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig recordingChild(
      String name) {
    return child(name, recordingAny(name));
  }

  private static Matcher.OnMatch namedAction(String actionName, String childName) {
    return action(actionName, Any.pack(ExecuteFilterAction.newBuilder()
        .setTypedConfig(recordingChild(childName))
        .build()));
  }

  private static Any runningAction(Any actionConfig) {
    return compositeAnyRunning(action("act", actionConfig));
  }

  private static Any runningExecute(ExecuteFilterAction executeFilterAction) {
    return compositeAnyRunning(executeAction(executeFilterAction));
  }

  private static Any runningChild(io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig child) {
    return runningExecute(ExecuteFilterAction.newBuilder().setTypedConfig(child).build());
  }

  /** {@code levels} composites, each running the next; the innermost runs a real FaultFilter. */
  private static Any nestedComposites(int levels) {
    Any current = faultAbort(Status.Code.ABORTED);
    for (int i = levels - 1; i >= 0; i--) {
      current = compositeAnyRunning(execute("level_" + i, current));
    }
    return current;
  }

  private static Any extProc(boolean readsRequest, boolean readsResponse) {
    ProcessingMode.Builder mode = ProcessingMode.newBuilder();
    if (readsRequest) {
      mode.setRequestBodyMode(ProcessingMode.BodySendMode.GRPC);
    }
    if (readsResponse) {
      mode.setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
          .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND);
    }
    return Any.pack(ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("dns:///localhost:12345")
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials"))))
        .setProcessingMode(mode)
        .build());
  }

  private static FilterDelegate delegate(
      int numerator, FractionalPercent.DenominatorType denominator, ThreadSafeRandom random) {
    return new FilterDelegate(Collections.emptyList(), null, null,
        FractionalPercent.newBuilder().setNumerator(numerator).setDenominator(denominator).build(),
        random);
  }

  private ClientInterceptor clientInterceptor(Any compositeConfig) {
    CompositeFilterConfig config = parseComposite(registry, compositeConfig);
    instances.createNested(config);
    return instances.newComposite("composite").buildClientInterceptor(config, null, scheduler);
  }

  private static MethodDescriptor<SimpleRequest, SimpleResponse> unaryMethod() {
    return SimpleServiceGrpc.getUnaryRpcMethod();
  }

  private static ClientCall<SimpleRequest, SimpleResponse> newCall(ClientInterceptor interceptor,
      Channel channel, MethodDescriptor<SimpleRequest, SimpleResponse> method) {
    return interceptor.interceptCall(
        method, CallOptions.DEFAULT.withDeadlineAfter(5, TimeUnit.SECONDS), channel);
  }

  /**
   * An in-process server running {@link EchoService} behind {@code serverInterceptor} (if any),
   * and a channel to it with authority {@code channel-host} behind {@code clientInterceptors}.
   */
  private ManagedChannel inProcessChannel(
      @Nullable ServerInterceptor serverInterceptor, ClientInterceptor... clientInterceptors) {
    String name = InProcessServerBuilder.generateName();
    try {
      cleanup.register(InProcessServerBuilder.forName(name)
          .directExecutor()
          .addService(serverInterceptor == null
              ? echoService.bindService()
              : ServerInterceptors.intercept(echoService, serverInterceptor))
          .build()
          .start());
    } catch (java.io.IOException e) {
      throw new AssertionError(e);
    }
    return cleanup.register(InProcessChannelBuilder.forName(name)
        .directExecutor()
        .overrideAuthority("channel-host")
        .intercept(clientInterceptors)
        .build());
  }

  private static Status.Code callStatus(ClientCall<SimpleRequest, SimpleResponse> call) {
    try {
      ClientCalls.blockingUnaryCall(call, SimpleRequest.getDefaultInstance());
      return Status.Code.OK;
    } catch (StatusRuntimeException e) {
      return e.getStatus().getCode();
    }
  }

  /** Runs a bidi RPC selecting the {@code route} branch, sending {@code count} messages. */
  private static List<String> bidiEcho(Channel channel, String route, int count) throws Exception {
    List<String> received = new CopyOnWriteArrayList<>();
    SettableFuture<Void> done = SettableFuture.create();
    StreamObserver<SimpleRequest> requests = SimpleServiceGrpc.newStub(channel)
        .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(
            headers(ROUTE_KEY.name(), route)))
        .withDeadlineAfter(5, TimeUnit.SECONDS)
        .bidiStreamingRpc(new StreamObserver<SimpleResponse>() {
          @Override
          public void onNext(SimpleResponse value) {
            received.add(value.getResponseMessage());
          }

          @Override
          public void onError(Throwable t) {
            done.setException(t);
          }

          @Override
          public void onCompleted() {
            done.set(null);
          }
        });
    for (int i = 0; i < count; i++) {
      requests.onNext(SimpleRequest.newBuilder().setRequestMessage("m" + i).build());
    }
    requests.onCompleted();
    done.get(5, TimeUnit.SECONDS);
    return received;
  }

  /**
   * Owns filter instances the way {@code XdsNameResolver} and {@code XdsServerWrapper} do: one per
   * {@link NamedFilterConfig#filterStateKey()}, created up front by {@link #createNested} and
   * handed, read-only, to filters that run other filters through
   * {@link FilterContext#filterLookup()}. A nested config the composite failed to declare thus has
   * no instance, as in production. Instance lifecycle itself is tested in
   * {@code XdsNameResolverTest} and {@code XdsServerWrapperTest}; here it only lets the composite
   * reach its nested filters.
   */
  private static final class FilterInstances {
    private final Function<String, Filter.Provider> registry;
    private final Map<String, Filter> instances = new HashMap<>();

    FilterInstances(Function<String, Filter.Provider> registry) {
      this.registry = registry;
    }

    private synchronized Filter get(NamedFilterConfig config) {
      return instances.computeIfAbsent(config.filterStateKey(), key ->
          registry.apply(config.filterConfig.typeUrl()).newInstance(
              FilterContext.create(config.name, new MetricRecorder() {}, this::lookup)));
    }

    @Nullable
    private synchronized Filter lookup(NamedFilterConfig config) {
      return instances.get(config.filterStateKey());
    }

    /** Creates a top-level composite filter instance backed by this registry. */
    CompositeFilter newComposite(String name) {
      return (CompositeFilter) registry.apply(CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER)
          .newInstance(FilterContext.create(name, new MetricRecorder() {}, this::lookup));
    }

    /**
     * Creates an instance for every config {@code config} nests, as the resolver and server do for
     * {@link Filter#collectAllFilterConfigs} before building interceptors.
     */
    void createNested(FilterConfig config) {
      for (NamedFilterConfig nested : config.nestedFilterConfigs()) {
        get(nested);
      }
    }
  }

  private static final class RecordingListener extends ClientCall.Listener<SimpleResponse> {
    final SettableFuture<Status> status = SettableFuture.create();

    @Override
    public void onClose(Status status, Metadata trailers) {
      this.status.set(status);
    }
  }

  private static final class FixedRandom implements ThreadSafeRandom {
    int value;
    int calls;

    @Override
    public int nextInt(int bound) {
      assertThat(bound).isEqualTo(1_000_000);
      calls++;
      return value;
    }

    @Override
    public long nextLong() {
      throw new UnsupportedOperationException();
    }

    @Override
    public long nextLong(long bound) {
      throw new UnsupportedOperationException();
    }
  }

  /**
   * A nested filter that records how the composite uses it. Its config is the label carried in
   * the {@code Any} value; its interceptors count RPCs and pass them through, except for the label
   * "null", for which it builds none.
   */
  private static final class RecordingFilter implements Filter {
    static final String TYPE_URL = "type.googleapis.com/grpc.test.RecordingFilter";

    final List<String> builds = new CopyOnWriteArrayList<>();
    final List<ScheduledExecutorService> schedulers = new CopyOnWriteArrayList<>();
    final AtomicInteger clientRpcs = new AtomicInteger();
    final AtomicInteger serverRpcs = new AtomicInteger();
    volatile boolean closed;

    @Nullable
    @Override
    public ClientInterceptor buildClientInterceptor(FilterConfig config,
        @Nullable FilterConfig overrideConfig, ScheduledExecutorService scheduler) {
      String label = ((Config) config).label;
      builds.add("client " + label + " override=" + overrideConfig);
      schedulers.add(scheduler);
      if (label.equals("null")) {
        return null;
      }
      return new ClientInterceptor() {
        @Override
        public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
            MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
          clientRpcs.incrementAndGet();
          return next.newCall(method, callOptions);
        }
      };
    }

    @Nullable
    @Override
    public ServerInterceptor buildServerInterceptor(
        FilterConfig config, @Nullable FilterConfig overrideConfig) {
      String label = ((Config) config).label;
      builds.add("server " + label + " override=" + overrideConfig);
      if (label.equals("null")) {
        return null;
      }
      return new ServerInterceptor() {
        @Override
        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
            ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
          serverRpcs.incrementAndGet();
          return next.startCall(call, headers);
        }
      };
    }

    @Override
    public void close() {
      closed = true;
    }

    static final class Config implements FilterConfig {
      final String label;

      Config(String label) {
        this.label = label;
      }

      @Override
      public String typeUrl() {
        return TYPE_URL;
      }
    }

    static final class Provider implements Filter.Provider {
      final List<RecordingFilter> instances = new CopyOnWriteArrayList<>();
      final AtomicInteger parseCount = new AtomicInteger();

      @Override
      public String[] typeUrls() {
        return new String[] {TYPE_URL};
      }

      @Override
      public boolean isClientFilter() {
        return true;
      }

      @Override
      public boolean isServerFilter() {
        return true;
      }

      @Override
      public Filter newInstance(FilterContext context) {
        RecordingFilter filter = new RecordingFilter();
        instances.add(filter);
        return filter;
      }

      @Override
      public ConfigOrError<Config> parseFilterConfig(
          Message rawProtoMessage, FilterConfigParseContext context) {
        parseCount.incrementAndGet();
        return ConfigOrError.fromConfig(new Config(rawProtoMessage instanceof Any
            ? ((Any) rawProtoMessage).getValue().toStringUtf8()
            : rawProtoMessage.toString()));
      }

      @Override
      public ConfigOrError<Config> parseFilterConfigOverride(
          Message rawProtoMessage, FilterConfigParseContext context) {
        throw new AssertionError("nested filter configs are never parsed as overrides");
      }
    }
  }
}
