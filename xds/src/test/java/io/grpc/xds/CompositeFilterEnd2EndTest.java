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
import static io.grpc.xds.CompositeFilterTestHelpers.bidiEcho;
import static io.grpc.xds.CompositeFilterTestHelpers.celMatcher;
import static io.grpc.xds.CompositeFilterTestHelpers.child;
import static io.grpc.xds.CompositeFilterTestHelpers.compositeAny;
import static io.grpc.xds.CompositeFilterTestHelpers.denyAllRbac;
import static io.grpc.xds.CompositeFilterTestHelpers.execute;
import static io.grpc.xds.CompositeFilterTestHelpers.executeChain;
import static io.grpc.xds.CompositeFilterTestHelpers.executeSampled;
import static io.grpc.xds.CompositeFilterTestHelpers.faultAbort;
import static io.grpc.xds.CompositeFilterTestHelpers.faultDelay;
import static io.grpc.xds.CompositeFilterTestHelpers.headerMatcher;
import static io.grpc.xds.CompositeFilterTestHelpers.headerTree;
import static io.grpc.xds.CompositeFilterTestHelpers.headers;
import static io.grpc.xds.CompositeFilterTestHelpers.matcherList;
import static io.grpc.xds.CompositeFilterTestHelpers.nested;
import static io.grpc.xds.CompositeFilterTestHelpers.perRouteAny;
import static io.grpc.xds.CompositeFilterTestHelpers.perRouteAnyRunning;
import static io.grpc.xds.CompositeFilterTestHelpers.percent;
import static io.grpc.xds.CompositeFilterTestHelpers.skip;
import static io.grpc.xds.CompositeFilterTestHelpers.unaryStatus;
import static io.grpc.xds.CompositeFilterTestHelpers.withSystemProperty;
import static org.junit.Assert.assertThrows;

import com.github.xds.type.matcher.v3.Matcher;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.SettableFuture;
import com.google.protobuf.Any;
import com.google.protobuf.UInt32Value;
import io.envoyproxy.envoy.config.core.v3.Address;
import io.envoyproxy.envoy.config.core.v3.AggregatedConfigSource;
import io.envoyproxy.envoy.config.core.v3.ConfigSource;
import io.envoyproxy.envoy.config.core.v3.SocketAddress;
import io.envoyproxy.envoy.config.core.v3.TrafficDirection;
import io.envoyproxy.envoy.config.listener.v3.ApiListener;
import io.envoyproxy.envoy.config.listener.v3.FilterChain;
import io.envoyproxy.envoy.config.listener.v3.FilterChainMatch;
import io.envoyproxy.envoy.config.listener.v3.Listener;
import io.envoyproxy.envoy.config.rbac.v3.Permission;
import io.envoyproxy.envoy.config.rbac.v3.Policy;
import io.envoyproxy.envoy.config.rbac.v3.Principal;
import io.envoyproxy.envoy.config.route.v3.NonForwardingAction;
import io.envoyproxy.envoy.config.route.v3.Route;
import io.envoyproxy.envoy.config.route.v3.RouteAction;
import io.envoyproxy.envoy.config.route.v3.RouteConfiguration;
import io.envoyproxy.envoy.config.route.v3.RouteMatch;
import io.envoyproxy.envoy.config.route.v3.VirtualHost;
import io.envoyproxy.envoy.config.route.v3.WeightedCluster;
import io.envoyproxy.envoy.extensions.filters.http.fault.v3.FaultAbort;
import io.envoyproxy.envoy.extensions.filters.http.fault.v3.HTTPFault;
import io.envoyproxy.envoy.extensions.filters.http.rbac.v3.RBAC;
import io.envoyproxy.envoy.extensions.filters.http.rbac.v3.RBACPerRoute;
import io.envoyproxy.envoy.extensions.filters.http.router.v3.Router;
import io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.HttpConnectionManager;
import io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.HttpFilter;
import io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.Rds;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.InsecureServerCredentials;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.MetadataUtils;
import io.grpc.testing.GrpcCleanupRule;
import io.grpc.testing.protobuf.SimpleRequest;
import io.grpc.testing.protobuf.SimpleResponse;
import io.grpc.testing.protobuf.SimpleServiceGrpc;
import io.grpc.xds.CompositeFilterTestHelpers.CompositeFlagRule;
import io.grpc.xds.CompositeFilterTestHelpers.EchoService;
import io.grpc.xds.CompositeFilterTestHelpers.PropertyScope;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import javax.annotation.Nullable;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * End-to-end tests of the composite filter (gRFC A103) through a real xDS control plane, real
 * {@code XdsNameResolver} and {@code XdsServerWrapper}, and real nested {@link FaultFilter} and
 * {@link RbacFilter} filters.
 */
@RunWith(JUnit4.class)
public class CompositeFilterEnd2EndTest {
  private static final String SERVER_HOST = "test-server";
  private static final String CLIENT_RDS = "route-config.googleapis.com";
  private static final String SERVER_RDS = "server-route-config";
  private static final String SERVER_LISTENER_NAME =
      "grpc/server?udpa.resource.listening_address=";
  private static final String CLUSTER = "cluster0";
  private static final String COMPOSITE = "composite";
  private static final String UNARY_PATH = "/grpc.testing.SimpleService/UnaryRpc";
  private static final String SERVER_STREAMING_PATH =
      "/grpc.testing.SimpleService/ServerStreamingRpc";
  private static final String ROUTE = "x-route";
  private static final String INNER = "x-inner";
  private static final String TREE = "x-tree";
  private static final String NO_MATCH = "no match found in composite filter";
  private static final String FAULT = "RPC terminated due to fault injection";
  private static final String DENIED = "Access Denied";

  @Rule(order = 0) public final ControlPlaneRule controlPlane = new ControlPlaneRule();
  @Rule(order = 1) public final CompositeFlagRule compositeFlag = new CompositeFlagRule();
  @Rule(order = 2) public final GrpcCleanupRule cleanup = new GrpcCleanupRule();

  private final EchoService backend = new EchoService();
  private Server backendServer;

  // -----------------------------------------------------------------------------------------------
  // Client E2E
  // -----------------------------------------------------------------------------------------------

  @Test
  public void client_multiBranch_andStreaming() throws Exception {
    Any innerComposite = compositeAny(matcherList(headerMatcher(
        INNER, "run", execute("inner-abort", faultAbort(Status.Code.RESOURCE_EXHAUSTED)))));
    Matcher exactTree = headerTree(TREE, false,
        ImmutableMap.of("exact-hit", execute("tree-exact", faultAbort(Status.Code.OUT_OF_RANGE))),
        execute("tree-exact-fallback", faultAbort(Status.Code.DATA_LOSS)));
    Matcher prefixTree = headerTree(TREE, true,
        ImmutableMap.of(
            "/api/v1", execute("tree-prefix-long", faultAbort(Status.Code.UNIMPLEMENTED)),
            "/api", skip()),
        execute("tree-prefix-fallback", faultAbort(Status.Code.FAILED_PRECONDITION)));
    Matcher rootMatcher = matcherList(
        headerMatcher(ROUTE, "skip", skip()),
        headerMatcher(ROUTE, "abort", execute("abort", faultAbort(Status.Code.ABORTED))),
        headerMatcher(ROUTE, "chain-order", executeChain(
            child("first-noop", neverAbort()),
            child("second-abort", faultAbort(Status.Code.ALREADY_EXISTS)),
            child("third-abort", faultAbort(Status.Code.INTERNAL)))),
        headerMatcher(ROUTE, "nested-composite", execute("inner", innerComposite)),
        headerMatcher(ROUTE, "exact-tree", nested(exactTree)),
        headerMatcher(ROUTE, "prefix-tree", nested(prefixTree)),
        headerMatcher(ROUTE, "sample-0", executeSampled("s0", 0, faultAbort(Status.Code.INTERNAL))),
        headerMatcher(ROUTE, "sample-100",
            executeSampled("s100", 100, faultAbort(Status.Code.DEADLINE_EXCEEDED))),
        headerMatcher(ROUTE, "wrong-side-rbac", execute("rbac-on-client", denyAllRbac())),
        celMatcher(
            "request.url_path == '" + UNARY_PATH + "' && request.method == 'POST'"
                + " && request.host == '" + SERVER_HOST + "' && request.headers['x-cel'] == 'hit'",
            execute("cel-abort", faultAbort(Status.Code.PERMISSION_DENIED))),
        celMatcher("request.url_path == '" + SERVER_STREAMING_PATH + "'", skip()));

    pushClientConfig(clientRoutes(catchAllRoute()), compositeHttpFilter(rootMatcher, false));
    ManagedChannel channel = xdsChannel();

    assertCases(channel, backend, new Object[][] {
        {"skip", headers(ROUTE, "skip"), Status.Code.OK, null},
        {"single fault abort", headers(ROUTE, "abort"), Status.Code.ABORTED, FAULT},
        {"filter_chain order", headers(ROUTE, "chain-order"), Status.Code.ALREADY_EXISTS, FAULT},
        {"nested hit", headers(ROUTE, "nested-composite", INNER, "run"),
            Status.Code.RESOURCE_EXHAUSTED, FAULT},
        {"nested miss", headers(ROUTE, "nested-composite", INNER, "miss"),
            Status.Code.UNAVAILABLE, NO_MATCH},
        {"exact tree hit", headers(ROUTE, "exact-tree", TREE, "exact-hit"),
            Status.Code.OUT_OF_RANGE, FAULT},
        {"exact tree fallback", headers(ROUTE, "exact-tree", TREE, "other"),
            Status.Code.DATA_LOSS, FAULT},
        {"exact tree absent", headers(ROUTE, "exact-tree"),
            Status.Code.DATA_LOSS, FAULT},
        {"prefix tree longest", headers(ROUTE, "prefix-tree", TREE, "/api/v1/users"),
            Status.Code.UNIMPLEMENTED, FAULT},
        {"prefix tree shorter", headers(ROUTE, "prefix-tree", TREE, "/api/v2"),
            Status.Code.OK, null},
        {"prefix tree fallback", headers(ROUTE, "prefix-tree", TREE, "/other"),
            Status.Code.FAILED_PRECONDITION, FAULT},
        {"prefix tree absent", headers(ROUTE, "prefix-tree"),
            Status.Code.FAILED_PRECONDITION, FAULT},
        {"sample 0", headers(ROUTE, "sample-0"), Status.Code.OK, null},
        {"sample 100", headers(ROUTE, "sample-100"), Status.Code.DEADLINE_EXCEEDED, FAULT},
        {"wrong-side RBAC", headers(ROUTE, "wrong-side-rbac"),
            Status.Code.UNAVAILABLE, "Filter rbac-on-client is not supported on client side"},
        {"CEL matcher", headers("x-cel", "hit"), Status.Code.PERMISSION_DENIED, FAULT},
        {"unmatched", new Metadata(), Status.Code.UNAVAILABLE, NO_MATCH},
    });
    assertThat(serverStreamingStatus(channel)).isEqualTo(Status.OK);
    assertThat(bidiEcho(ClientInterceptors.intercept(
        channel, MetadataUtils.newAttachHeadersInterceptor(headers(ROUTE, "skip"))), null, ""))
        .isEqualTo(Status.OK);
  }

  @Test
  public void client_overridePrecedence_andNestedFiltersIgnoreOverrides() throws Exception {
    // Top-level composite has unset xds_matcher. Route 1 inherits vhost override (ABORTED);
    // Route 2 overrides with FAILED_PRECONDITION and adds an HTTPFault override under the nested
    // child's name (must be ignored); Route 3 adds a weighted-cluster override (DATA_LOSS) beating
    // the route override; Route 4 skips via per-route override. Afterwards, all overrides are
    // removed to verify the unset top-level matcher passes through OK.
    Route weightOverride = headerRoute("weight", false)
        .setRoute(RouteAction.newBuilder()
            .setWeightedClusters(WeightedCluster.newBuilder()
                .addClusters(WeightedCluster.ClusterWeight.newBuilder()
                    .setName(CLUSTER).setWeight(UInt32Value.of(100))
                    .putTypedPerFilterConfig(COMPOSITE, perRouteAnyRunning(
                        execute("wt-fault", faultAbort(Status.Code.DATA_LOSS)))))))
        .putTypedPerFilterConfig(COMPOSITE, perRouteAnyRunning(skip()))
        .build();
    VirtualHost vhost = VirtualHost.newBuilder()
        .setName("vhost").addDomains(SERVER_HOST)
        .putTypedPerFilterConfig(COMPOSITE,
            perRouteAnyRunning(execute("vh-fault", faultAbort(Status.Code.ABORTED))))
        .addRoutes(headerRoute("vhost", false))
        .addRoutes(headerRoute("route", false)
            .putTypedPerFilterConfig(COMPOSITE, perRouteAnyRunning(
                execute("nested-fault", faultAbort(Status.Code.FAILED_PRECONDITION))))
            .putTypedPerFilterConfig("nested-fault", neverAbort()))
        .addRoutes(weightOverride)
        .addRoutes(headerRoute("top-passthrough", false)
            .putTypedPerFilterConfig(COMPOSITE, perRouteAnyRunning(skip())))
        .addRoutes(headerRoute("wrong-side", false)
            .putTypedPerFilterConfig(COMPOSITE,
                perRouteAnyRunning(execute("rds-rbac", denyAllRbac()))))
        .build();

    pushClientConfig(
        RouteConfiguration.newBuilder().setName(CLIENT_RDS).addVirtualHosts(vhost).build(),
        compositeHttpFilter(/* matcher= */ null, false));
    ManagedChannel channel = xdsChannel();

    assertCases(channel, backend, new Object[][] {
        {"vhost override", headers(ROUTE, "vhost"), Status.Code.ABORTED, FAULT},
        {"route override beats vhost; nested ignores HTTPFault override",
            headers(ROUTE, "route"), Status.Code.FAILED_PRECONDITION, FAULT},
        {"weighted-cluster beats route", headers(ROUTE, "weight"), Status.Code.DATA_LOSS, FAULT},
        {"route skip override", headers(ROUTE, "top-passthrough"), Status.Code.OK, null},
        {"rds override wrong-side RBAC", headers(ROUTE, "wrong-side"),
            Status.Code.UNAVAILABLE, "is not supported on client side"},
    });
    int callsBefore = backend.calls.get();
    pushClientConfig(clientRoutes(catchAllRoute()),
        compositeHttpFilter(/* matcher= */ null, false));
    awaitStatus(() -> unaryStatus(channel, new Metadata()), Status.Code.OK, null);
    assertThat(backend.calls.get() - callsBefore).isEqualTo(1);
  }

  @Test
  public void client_liveUpdate_andTeardown() throws Exception {
    pushClientConfig(clientRoutes(catchAllRoute()),
        compositeHttpFilter(matcherList(
            headerMatcher(ROUTE, "live", execute("f", faultAbort(Status.Code.ABORTED)))), false));
    ManagedChannel channel = xdsChannel();
    assertThat(unaryStatus(channel, headers(ROUTE, "live")).getCode())
        .isEqualTo(Status.Code.ABORTED);

    Route updated = catchAllRoute().toBuilder()
        .putTypedPerFilterConfig(COMPOSITE, perRouteAny(matcherList(
            headerMatcher(ROUTE, "live", execute("delay", faultDelay(50))),
            headerMatcher(ROUTE, "alt", skip()))))
        .build();
    controlPlane.setRdsConfig(CLIENT_RDS, clientRoutes(updated));
    awaitStatus(() -> unaryStatus(channel, headers(ROUTE, "live")), Status.Code.OK, null);
    int before = backend.calls.get();
    assertThat(unaryStatus(channel, headers(ROUTE, "alt"))).isEqualTo(Status.OK);
    assertThat(backend.calls.get() - before).isEqualTo(1);

    channel.shutdownNow();
    assertThat(channel.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  public void client_siblingFilterAfterComposite() throws Exception {
    HttpFilter sibling = HttpFilter.newBuilder()
        .setName("sibling-fault").setTypedConfig(faultAbort(Status.Code.INTERNAL)).build();
    Matcher matcher = matcherList(
        headerMatcher(ROUTE, "skip", skip()),
        headerMatcher(ROUTE, "abort", execute("inner-abort", faultAbort(Status.Code.ABORTED))));
    pushClientConfig(clientRoutes(catchAllRoute()), compositeHttpFilter(matcher, false), sibling);
    assertCases(xdsChannel(), backend, new Object[][] {
        {"skip runs sibling", headers(ROUTE, "skip"), Status.Code.INTERNAL, FAULT},
        {"abort short-circuits", headers(ROUTE, "abort"), Status.Code.ABORTED, FAULT},
    });
  }

  @Test
  public void client_flagUnset_optionalSkipped() throws Exception {
    assertThat(FilterRegistry.getDefaultRegistry().get(
        CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER))
        .isInstanceOf(CompositeFilter.Provider.class);
    try (PropertyScope unused = withSystemProperty(COMPOSITE_FLAG, null)) {
      assertThat(FilterRegistry.getDefaultRegistry().get(
          CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER)).isNull();
      pushClientConfig(clientRoutes(catchAllRoute()), compositeHttpFilter(
          matcherList(headerMatcher(ROUTE, "x", execute("f", faultAbort(Status.Code.ABORTED)))),
          /* isOptional= */ true));
      assertThat(unaryStatus(xdsChannel(), headers(ROUTE, "x"))).isEqualTo(Status.OK);
      assertThat(backend.calls.get()).isEqualTo(1);
    }
    assertThat(FilterRegistry.getDefaultRegistry().get(
        CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER))
        .isInstanceOf(CompositeFilter.Provider.class);
  }

  @Test
  public void client_flagUnset_requiredNacked() throws Exception {
    try (PropertyScope unused = withSystemProperty(COMPOSITE_FLAG, null)) {
      pushClientConfig(clientRoutes(catchAllRoute()), compositeHttpFilter(
          matcherList(headerMatcher(ROUTE, "x", skip())), /* isOptional= */ false));
      Status status = unaryStatus(xdsChannel(), headers(ROUTE, "x"));
      assertThat(status.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(status.getDescription()).contains("HttpFilter [" + COMPOSITE + "]");
      assertThat(status.getDescription()).contains("is required but unsupported for client");
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Server E2E
  // -----------------------------------------------------------------------------------------------

  @Test
  public void server_multiBranch_andStreaming() throws Exception {
    Any innerComposite = compositeAny(matcherList(
        headerMatcher(INNER, "deny", execute("inner-deny", denyAllRbac())),
        headerMatcher(INNER, "allow", skip())));
    Matcher exactTree = headerTree(TREE, false,
        ImmutableMap.of("ok", skip()), execute("tree-deny", denyAllRbac()));
    Matcher prefixTree = headerTree(TREE, true,
        ImmutableMap.of("/admin", execute("admin-deny", denyAllRbac()), "/", skip()),
        execute("prefix-fallback", denyAllRbac()));
    Matcher rootMatcher = matcherList(
        headerMatcher(ROUTE, "skip", skip()),
        headerMatcher(ROUTE, "deny", execute("deny", denyAllRbac())),
        headerMatcher(ROUTE, "chain-deny", executeChain(
            child("allow-all", allowAllRbac()), child("deny-all", denyAllRbac()))),
        headerMatcher(ROUTE, "nested", execute("inner", innerComposite)),
        headerMatcher(ROUTE, "exact-tree", nested(exactTree)),
        headerMatcher(ROUTE, "prefix-tree", nested(prefixTree)),
        headerMatcher(ROUTE, "sample-0", executeSampled("s0", 0, denyAllRbac())),
        headerMatcher(ROUTE, "wrong-side-fault",
            execute("fault-on-server", faultAbort(Status.Code.ABORTED))),
        headerMatcher(ROUTE, "rbac-admin",
            execute("admin-rbac", allowHeaderRbac("x-role", "admin"))),
        headerMatcher(ROUTE, "rbac-ops",
            execute("ops-rbac", allowHeaderRbac("x-role", "ops"))),
        celMatcher("request.url_path == '" + UNARY_PATH + "' && request.method == 'POST'"
            + " && request.headers['x-cel'] == 'deny'", execute("cel-deny", denyAllRbac())),
        celMatcher("request.url_path == '" + SERVER_STREAMING_PATH + "'", skip()));

    EchoService service = new EchoService();
    ManagedChannel channel = directChannel(startXdsServer(
        service, serverRoutes(serverCatchAllRoute()), compositeHttpFilter(rootMatcher, false)));

    assertCases(channel, service, new Object[][] {
        {"skip", headers(ROUTE, "skip"), Status.Code.OK, null},
        {"RBAC deny", headers(ROUTE, "deny"), Status.Code.PERMISSION_DENIED, DENIED},
        {"chain allow-then-deny", headers(ROUTE, "chain-deny"),
            Status.Code.PERMISSION_DENIED, DENIED},
        {"nested deny", headers(ROUTE, "nested", INNER, "deny"),
            Status.Code.PERMISSION_DENIED, DENIED},
        {"nested allow", headers(ROUTE, "nested", INNER, "allow"), Status.Code.OK, null},
        {"exact tree hit", headers(ROUTE, "exact-tree", TREE, "ok"), Status.Code.OK, null},
        {"exact tree fallback", headers(ROUTE, "exact-tree", TREE, "nope"),
            Status.Code.PERMISSION_DENIED, DENIED},
        {"exact tree absent", headers(ROUTE, "exact-tree"),
            Status.Code.PERMISSION_DENIED, DENIED},
        {"prefix tree longest", headers(ROUTE, "prefix-tree", TREE, "/admin/x"),
            Status.Code.PERMISSION_DENIED, DENIED},
        {"prefix tree shorter", headers(ROUTE, "prefix-tree", TREE, "/public"),
            Status.Code.OK, null},
        {"prefix tree absent", headers(ROUTE, "prefix-tree"),
            Status.Code.PERMISSION_DENIED, DENIED},
        {"sample 0", headers(ROUTE, "sample-0"), Status.Code.OK, null},
        {"wrong-side FaultFilter", headers(ROUTE, "wrong-side-fault"),
            Status.Code.UNAVAILABLE, "Filter fault-on-server is not supported on server side"},
        {"distinct RBAC branch A allows admin",
            headers(ROUTE, "rbac-admin", "x-role", "admin"), Status.Code.OK, null},
        {"distinct RBAC branch A denies ops",
            headers(ROUTE, "rbac-admin", "x-role", "ops"), Status.Code.PERMISSION_DENIED, DENIED},
        {"distinct RBAC branch B allows ops",
            headers(ROUTE, "rbac-ops", "x-role", "ops"), Status.Code.OK, null},
        {"distinct RBAC branch B denies admin",
            headers(ROUTE, "rbac-ops", "x-role", "admin"), Status.Code.PERMISSION_DENIED, DENIED},
        {"CEL matcher", headers("x-cel", "deny"), Status.Code.PERMISSION_DENIED, DENIED},
        {"unmatched", new Metadata(), Status.Code.UNAVAILABLE, NO_MATCH},
    });
    assertThat(serverStreamingStatus(channel)).isEqualTo(Status.OK);
    assertThat(bidiEcho(ClientInterceptors.intercept(
        channel, MetadataUtils.newAttachHeadersInterceptor(headers(ROUTE, "skip"))), null, ""))
        .isEqualTo(Status.OK);
  }

  @Test
  public void server_overridePrecedence_andNestedFiltersIgnoreOverrides() throws Exception {
    VirtualHost vhost = VirtualHost.newBuilder()
        .setName("vhost").addDomains("*")
        .putTypedPerFilterConfig(COMPOSITE, perRouteAnyRunning(execute("vh-deny", denyAllRbac())))
        .addRoutes(headerRoute("vhost", true))
        .addRoutes(headerRoute("route", true)
            .putTypedPerFilterConfig(COMPOSITE,
                perRouteAnyRunning(execute("nested-rbac", denyAllRbac())))
            .putTypedPerFilterConfig("nested-rbac", allowAllRbacPerRoute()))
        .addRoutes(headerRoute("skip", true)
            .putTypedPerFilterConfig(COMPOSITE, perRouteAnyRunning(skip())))
        .addRoutes(headerRoute("wrong-side", true)
            .putTypedPerFilterConfig(COMPOSITE,
                perRouteAnyRunning(execute("rds-fault", faultAbort(Status.Code.ABORTED)))))
        .build();

    EchoService service = new EchoService();
    ManagedChannel channel = directChannel(startXdsServer(service,
        RouteConfiguration.newBuilder().setName(SERVER_RDS).addVirtualHosts(vhost).build(),
        compositeHttpFilter(/* matcher= */ null, false)));
    assertCases(channel, service, new Object[][] {
        {"vhost override denies", headers(ROUTE, "vhost"), Status.Code.PERMISSION_DENIED, DENIED},
        {"nested RBAC ignores RBACPerRoute", headers(ROUTE, "route"),
            Status.Code.PERMISSION_DENIED, DENIED},
        {"route skip beats vhost", headers(ROUTE, "skip"), Status.Code.OK, null},
        {"rds override wrong-side fault", headers(ROUTE, "wrong-side"),
            Status.Code.UNAVAILABLE, "is not supported on server side"},
    });
    int callsBefore = service.calls.get();
    controlPlane.setRdsConfig(SERVER_RDS, serverRoutes(serverCatchAllRoute()));
    awaitStatus(() -> unaryStatus(channel, new Metadata()), Status.Code.OK, null);
    assertThat(service.calls.get() - callsBefore).isEqualTo(1);
  }

  @Test
  public void server_siblingFilterAfterComposite_andLiveRdsUpdate() throws Exception {
    HttpFilter sibling = HttpFilter.newBuilder()
        .setName("sibling-rbac").setTypedConfig(denyAllRbac()).build();
    ManagedChannel channel = directChannel(startXdsServer(new EchoService(),
        serverRoutes(serverCatchAllRoute()),
        compositeHttpFilter(matcherList(headerMatcher(ROUTE, "skip", skip())), false), sibling));
    assertThat(unaryStatus(channel, headers(ROUTE, "skip")).getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(unaryStatus(channel, new Metadata()).getCode()).isEqualTo(Status.Code.UNAVAILABLE);

    Route updated = serverCatchAllRoute().toBuilder()
        .putTypedPerFilterConfig(COMPOSITE, perRouteAnyRunning(skip()))
        .putTypedPerFilterConfig("sibling-rbac", allowAllRbacPerRoute())
        .build();
    controlPlane.setRdsConfig(SERVER_RDS, serverRoutes(updated));
    awaitStatus(() -> unaryStatus(channel, new Metadata()), Status.Code.OK, null);
  }

  @Test
  public void concurrentRpcs_duringLiveLdsAndRdsFilterSwaps_clientAndServer() throws Exception {
    // Pure 4-step cycle per side: 0-1 swap RDS only (set/clear override); 2-3 swap LDS only.
    Matcher skipGo = matcherList(headerMatcher(ROUTE, "go", skip()));
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      pushClientConfig(clientRoutes(catchAllRoute()), compositeHttpFilter(skipGo, false));
      ManagedChannel clientChannel = xdsChannel();
      assertThat(unaryStatus(clientChannel, headers(ROUTE, "go"))).isEqualTo(Status.OK);
      runConcurrentSwap(pool, clientChannel, Status.Code.ABORTED, i -> {
        switch (i % 4) {
          case 0:
            Matcher rdsAbort = matcherList(
                headerMatcher(ROUTE, "go", execute("r" + i, faultAbort(Status.Code.ABORTED))));
            controlPlane.setRdsConfig(CLIENT_RDS, clientRoutes(catchAllRoute().toBuilder()
                .putTypedPerFilterConfig(COMPOSITE, perRouteAny(rdsAbort)).build()));
            break;
          case 1:
            controlPlane.setRdsConfig(CLIENT_RDS, clientRoutes(catchAllRoute()));
            break;
          case 2:
            Matcher ldsAbort = matcherList(
                headerMatcher(ROUTE, "go", execute("l" + i, faultAbort(Status.Code.ABORTED))));
            controlPlane.setLdsConfig(ControlPlaneRule.buildServerListener(),
                clientListener(compositeHttpFilter(ldsAbort, false)));
            break;
          default:
            controlPlane.setLdsConfig(ControlPlaneRule.buildServerListener(),
                clientListener(compositeHttpFilter(skipGo, false)));
            break;
        }
      });

      ManagedChannel serverChannel = directChannel(startXdsServer(new EchoService(),
          serverRoutes(serverCatchAllRoute()), compositeHttpFilter(skipGo, false)));
      assertThat(unaryStatus(serverChannel, headers(ROUTE, "go"))).isEqualTo(Status.OK);
      runConcurrentSwap(pool, serverChannel, Status.Code.PERMISSION_DENIED, i -> {
        switch (i % 4) {
          case 0:
            Matcher rdsDeny = matcherList(
                headerMatcher(ROUTE, "go", execute("r" + i, denyAllRbac())));
            controlPlane.setRdsConfig(SERVER_RDS, serverRoutes(serverCatchAllRoute().toBuilder()
                .putTypedPerFilterConfig(COMPOSITE, perRouteAny(rdsDeny)).build()));
            break;
          case 1:
            controlPlane.setRdsConfig(SERVER_RDS, serverRoutes(serverCatchAllRoute()));
            break;
          case 2:
            Matcher ldsDeny = matcherList(
                headerMatcher(ROUTE, "go", execute("l" + i, denyAllRbac())));
            controlPlane.setLdsConfig(serverListenerProto(compositeHttpFilter(ldsDeny, false)),
                ControlPlaneRule.buildClientListener(SERVER_HOST));
            break;
          default:
            controlPlane.setLdsConfig(serverListenerProto(compositeHttpFilter(skipGo, false)),
                ControlPlaneRule.buildClientListener(SERVER_HOST));
            break;
        }
      });
    } finally {
      pool.shutdownNow();
      assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  private interface SwapStep {
    void run(int iteration) throws Exception;
  }

  private static void runConcurrentSwap(
      ExecutorService pool, Channel channel, Status.Code altCode, SwapStep swap) throws Exception {
    AtomicBoolean stop = new AtomicBoolean(false);
    CountDownLatch started = new CountDownLatch(4);
    List<Future<?>> workers = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      workers.add(pool.submit(() -> {
        started.countDown();
        while (!stop.get()) {
          Status s = unaryStatus(channel, headers(ROUTE, "go"));
          assertWithMessage("Unexpected status during live swap: %s", s)
              .that(s.getCode()).isAnyOf(Status.Code.OK, altCode);
        }
        return null;
      }));
    }
    try {
      assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
      for (int i = 0; i < 8; i++) {
        swap.run(i);
        awaitStatus(() -> unaryStatus(channel, headers(ROUTE, "go")),
            i % 2 == 0 ? altCode : Status.Code.OK, null);
      }
    } finally {
      stop.set(true);
    }
    for (Future<?> worker : workers) {
      worker.get(10, TimeUnit.SECONDS);
    }
  }

  @Test
  public void server_flagUnset_optionalSkipped() throws Exception {
    try (PropertyScope unused = withSystemProperty(COMPOSITE_FLAG, null)) {
      EchoService service = new EchoService();
      ManagedChannel channel = directChannel(startXdsServer(service,
          serverRoutes(serverCatchAllRoute()),
          compositeHttpFilter(matcherList(headerMatcher(ROUTE, "x",
              execute("deny", denyAllRbac()))), /* isOptional= */ true)));
      assertThat(unaryStatus(channel, headers(ROUTE, "x"))).isEqualTo(Status.OK);
      assertThat(service.calls.get()).isEqualTo(1);
    }
  }

  @Test
  public void server_flagUnset_requiredNotServing() throws Exception {
    try (PropertyScope unused = withSystemProperty(COMPOSITE_FLAG, null)) {

      SettableFuture<Void> serving = SettableFuture.create();
      SettableFuture<Throwable> notServing = SettableFuture.create();
      Server requiredServer = buildXdsServer(new EchoService(), serverListener(
          serverRoutes(serverCatchAllRoute()),
          compositeHttpFilter(matcherList(headerMatcher(ROUTE, "x", skip())), false)),
          serving, notServing);
      ExecutorService starter = Executors.newSingleThreadExecutor();
      try {
        Future<Server> start = starter.submit(requiredServer::start);
        Throwable cause = notServing.get(10, TimeUnit.SECONDS);
        assertThat(cause.getMessage()).contains("HttpFilter [" + COMPOSITE + "]");
        assertThat(cause.getMessage()).contains("is required but unsupported for server");
        assertThat(serving.isDone()).isFalse();
        requiredServer.shutdownNow();
        assertThat(requiredServer.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        assertThat(assertThrows(ExecutionException.class, () -> start.get(5, TimeUnit.SECONDS)))
            .hasCauseThat().isInstanceOf(IOException.class);
      } finally {
        starter.shutdownNow();
      }
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Harnesses
  // -----------------------------------------------------------------------------------------------

  private void pushClientConfig(RouteConfiguration routes, HttpFilter... filters)
      throws IOException {
    if (backendServer == null) {
      backendServer = cleanup.register(
          Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
              .addService(backend).build().start());
      InetSocketAddress address = (InetSocketAddress) backendServer.getListenSockets().get(0);
      controlPlane.setCdsConfig(ControlPlaneRule.buildCluster());
      controlPlane.setEdsConfig(ControlPlaneRule.buildClusterLoadAssignment(
          address.getHostName(), "endpoint-host", address.getPort()));
    }
    controlPlane.setRdsConfig(CLIENT_RDS, routes);
    controlPlane.setLdsConfig(ControlPlaneRule.buildServerListener(), clientListener(filters));
  }

  private static Listener clientListener(HttpFilter... filters) {
    return Listener.newBuilder()
        .setName(SERVER_HOST)
        .setApiListener(ApiListener.newBuilder()
            .setApiListener(Any.pack(hcm(CLIENT_RDS, filters))))
        .build();
  }

  private ManagedChannel xdsChannel() {
    return cleanup.register(Grpc.newChannelBuilder(
        "test-xds:///" + SERVER_HOST, InsecureChannelCredentials.create()).build());
  }

  private ManagedChannel directChannel(Server server) {
    return cleanup.register(
        ManagedChannelBuilder.forAddress("localhost", server.getPort()).usePlaintext().build());
  }

  private Server startXdsServer(EchoService service, RouteConfiguration routes,
      HttpFilter... filters) throws Exception {
    SettableFuture<Void> serving = SettableFuture.create();
    Server server = buildXdsServer(service, serverListener(routes, filters), serving, null);
    ExecutorService starter = Executors.newSingleThreadExecutor();
    try {
      Future<Server> start = starter.submit(() -> {
        try {
          return server.start();
        } catch (Exception e) {
          serving.setException(e);
          throw e;
        }
      });
      serving.get(10, TimeUnit.SECONDS);
      start.get(10, TimeUnit.SECONDS);
    } finally {
      starter.shutdownNow();
    }
    return server;
  }

  private Server buildXdsServer(EchoService service, Listener listener,
      SettableFuture<Void> serving, @Nullable SettableFuture<Throwable> notServing) {
    controlPlane.setLdsConfig(listener, ControlPlaneRule.buildClientListener(SERVER_HOST));
    return cleanup.register(XdsServerBuilder.forPort(0, InsecureServerCredentials.create())
        .addService(service)
        .overrideBootstrapForTest(controlPlane.defaultBootstrapOverride())
        .xdsServingStatusListener(new XdsServerBuilder.XdsServingStatusListener() {
          @Override
          public void onServing() {
            serving.set(null);
          }

          @Override
          public void onNotServing(Throwable throwable) {
            if (notServing != null) {
              notServing.set(throwable);
            } else {
              serving.setException(throwable);
            }
          }
        })
        .build());
  }

  private Listener serverListener(RouteConfiguration routes, HttpFilter... filters) {
    controlPlane.setRdsConfig(SERVER_RDS, routes);
    return serverListenerProto(filters);
  }

  private static Listener serverListenerProto(HttpFilter... filters) {
    FilterChain filterChain = FilterChain.newBuilder()
        .setName("filter-chain-0")
        .setFilterChainMatch(FilterChainMatch.newBuilder()
            .setSourceType(FilterChainMatch.ConnectionSourceType.ANY))
        .addFilters(io.envoyproxy.envoy.config.listener.v3.Filter.newBuilder()
            .setName("network-filter-0")
            .setTypedConfig(Any.pack(hcm(SERVER_RDS, filters))))
        .build();
    return Listener.newBuilder()
        .setName(SERVER_LISTENER_NAME)
        .setTrafficDirection(TrafficDirection.INBOUND)
        .addFilterChains(filterChain)
        .setAddress(Address.newBuilder()
            .setSocketAddress(SocketAddress.newBuilder().setAddress("0.0.0.0").setPortValue(0)))
        .build();
  }

  private static HttpConnectionManager hcm(String rdsName, HttpFilter... filters) {
    HttpConnectionManager.Builder builder = HttpConnectionManager.newBuilder()
        .setRds(Rds.newBuilder().setRouteConfigName(rdsName)
            .setConfigSource(ConfigSource.newBuilder()
                .setAds(AggregatedConfigSource.getDefaultInstance())));
    for (HttpFilter filter : filters) {
      builder.addHttpFilters(filter);
    }
    return builder.addHttpFilters(HttpFilter.newBuilder()
        .setName("terminal-filter").setTypedConfig(Any.pack(Router.getDefaultInstance()))).build();
  }

  private static HttpFilter compositeHttpFilter(@Nullable Matcher matcher, boolean isOptional) {
    return HttpFilter.newBuilder()
        .setName(COMPOSITE).setIsOptional(isOptional).setTypedConfig(compositeAny(matcher)).build();
  }

  private static RouteConfiguration clientRoutes(Route... routes) {
    return routeConfig(CLIENT_RDS, SERVER_HOST, routes);
  }

  private static RouteConfiguration serverRoutes(Route... routes) {
    return routeConfig(SERVER_RDS, "*", routes);
  }

  private static RouteConfiguration routeConfig(String rdsName, String domain, Route... routes) {
    VirtualHost.Builder vhost = VirtualHost.newBuilder().setName("vhost").addDomains(domain);
    for (Route route : routes) {
      vhost.addRoutes(route);
    }
    return RouteConfiguration.newBuilder().setName(rdsName).addVirtualHosts(vhost).build();
  }

  private static Route catchAllRoute() {
    return Route.newBuilder()
        .setMatch(RouteMatch.newBuilder().setPrefix("/"))
        .setRoute(RouteAction.newBuilder().setCluster(CLUSTER))
        .build();
  }

  private static Route serverCatchAllRoute() {
    return Route.newBuilder()
        .setMatch(RouteMatch.newBuilder().setPrefix("/"))
        .setNonForwardingAction(NonForwardingAction.getDefaultInstance())
        .build();
  }

  private static Route.Builder headerRoute(String headerValue, boolean isServer) {
    Route.Builder builder = Route.newBuilder().setMatch(RouteMatch.newBuilder()
        .setPath(UNARY_PATH)
        .addHeaders(io.envoyproxy.envoy.config.route.v3.HeaderMatcher.newBuilder()
            .setName(ROUTE)
            .setStringMatch(io.envoyproxy.envoy.type.matcher.v3.StringMatcher.newBuilder()
                .setExact(headerValue))));
    return isServer
        ? builder.setNonForwardingAction(NonForwardingAction.getDefaultInstance())
        : builder.setRoute(RouteAction.newBuilder().setCluster(CLUSTER));
  }

  private static Any neverAbort() {
    return Any.pack(HTTPFault.newBuilder().setAbort(FaultAbort.newBuilder()
        .setGrpcStatus(Status.Code.INTERNAL.value()).setPercentage(percent(0))).build());
  }

  private static RBAC allowAllRbacProto() {
    return RBAC.newBuilder().setRules(io.envoyproxy.envoy.config.rbac.v3.RBAC.newBuilder()
        .setAction(io.envoyproxy.envoy.config.rbac.v3.RBAC.Action.ALLOW)
        .putPolicies("all", Policy.newBuilder()
            .addPermissions(Permission.newBuilder().setAny(true))
            .addPrincipals(Principal.newBuilder().setAny(true)).build())).build();
  }

  private static Any allowHeaderRbac(String header, String value) {
    return Any.pack(RBAC.newBuilder().setRules(io.envoyproxy.envoy.config.rbac.v3.RBAC.newBuilder()
        .setAction(io.envoyproxy.envoy.config.rbac.v3.RBAC.Action.ALLOW)
        .putPolicies("allow-header", Policy.newBuilder()
            .addPermissions(Permission.newBuilder().setAny(true))
            .addPrincipals(Principal.newBuilder().setHeader(
                io.envoyproxy.envoy.config.route.v3.HeaderMatcher.newBuilder()
                    .setName(header)
                    .setStringMatch(io.envoyproxy.envoy.type.matcher.v3.StringMatcher.newBuilder()
                        .setExact(value))))
            .build())).build());
  }

  private static Any allowAllRbac() {
    return Any.pack(allowAllRbacProto());
  }

  private static Any allowAllRbacPerRoute() {
    return Any.pack(RBACPerRoute.newBuilder().setRbac(allowAllRbacProto()).build());
  }

  private static Status serverStreamingStatus(Channel channel) {
    try {
      Iterator<SimpleResponse> responses = ClientCalls.blockingServerStreamingCall(channel,
          SimpleServiceGrpc.getServerStreamingRpcMethod(),
          CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS),
          SimpleRequest.getDefaultInstance());
      while (responses.hasNext()) {
        responses.next();
      }
      return Status.OK;
    } catch (StatusRuntimeException e) {
      return e.getStatus();
    }
  }

  private static void assertCases(Channel channel, EchoService service, Object[][] cases) {
    for (Object[] c : cases) {
      int callsBefore = service.calls.get();
      Status actual = unaryStatus(channel, (Metadata) c[1]);
      assertWithMessage("%s: %s", c[0], actual).that(actual.getCode()).isEqualTo(c[2]);
      if (c[3] != null) {
        assertWithMessage("%s", c[0]).that(actual.getDescription()).contains((String) c[3]);
      }
      assertWithMessage("%s: backend calls", c[0]).that(service.calls.get() - callsBefore)
          .isEqualTo(c[2] == Status.Code.OK ? 1 : 0);
    }
  }

  private static void awaitStatus(
      Supplier<Status> rpc, Status.Code expectedCode, @Nullable String expectedDescription) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    Status last;
    do {
      last = rpc.get();
      if (last.getCode() == expectedCode
          && (expectedDescription == null
              || (last.getDescription() != null
                  && last.getDescription().contains(expectedDescription)))) {
        return;
      }
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
    } while (deadline - System.nanoTime() > 0);
    throw new AssertionError("RPC status never became " + expectedCode + " ("
        + expectedDescription + "); last was " + last);
  }
}
