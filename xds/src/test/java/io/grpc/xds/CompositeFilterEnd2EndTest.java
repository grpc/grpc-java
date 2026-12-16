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
import static io.grpc.xds.CompositeFilterTestHelpers.celMatcher;
import static io.grpc.xds.CompositeFilterTestHelpers.child;
import static io.grpc.xds.CompositeFilterTestHelpers.compositeAny;
import static io.grpc.xds.CompositeFilterTestHelpers.denyAllRbac;
import static io.grpc.xds.CompositeFilterTestHelpers.execute;
import static io.grpc.xds.CompositeFilterTestHelpers.executeAction;
import static io.grpc.xds.CompositeFilterTestHelpers.executeChain;
import static io.grpc.xds.CompositeFilterTestHelpers.faultAbort;
import static io.grpc.xds.CompositeFilterTestHelpers.headerMatcher;
import static io.grpc.xds.CompositeFilterTestHelpers.headerTree;
import static io.grpc.xds.CompositeFilterTestHelpers.headers;
import static io.grpc.xds.CompositeFilterTestHelpers.matcherFallingThroughTo;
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
import com.google.protobuf.util.Durations;
import io.envoyproxy.envoy.config.core.v3.Address;
import io.envoyproxy.envoy.config.core.v3.AggregatedConfigSource;
import io.envoyproxy.envoy.config.core.v3.ConfigSource;
import io.envoyproxy.envoy.config.core.v3.RuntimeFractionalPercent;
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
import io.envoyproxy.envoy.extensions.filters.common.fault.v3.FaultDelay;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.ExecuteFilterAction;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.FilterChainConfiguration;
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
import io.grpc.Context;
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
import io.grpc.stub.StreamObserver;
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
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import javax.annotation.Nullable;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * End-to-end tests of the composite filter (gRFC A103) through a real xDS control plane: real
 * LDS/RDS parsing, the real {@code XdsNameResolver} and {@code XdsServerWrapper}, and real nested
 * {@link FaultFilter} (client) and {@link RbacFilter} (server) filters on real RPCs. Every RPC
 * checks the status code, its description when it fails, and whether the backend was reached.
 *
 * <p>Every test pushes its whole config before the first RPC (client) or before the server starts
 * (server), so no RPC can observe an older config; only {@link #client_liveUpdate_faultDelay} and
 * {@link #client_siblingFilterAfterComposite} wait for an update to arrive.
 */
@RunWith(JUnit4.class)
public class CompositeFilterEnd2EndTest {
  private static final String SERVER_HOST = "test-server";
  private static final String CLIENT_RDS = "route-config.googleapis.com";
  private static final String SERVER_RDS = "server-route-config";
  private static final String CLUSTER = "cluster0";
  private static final String COMPOSITE = "composite";
  private static final String UNARY_PATH = "/grpc.testing.SimpleService/UnaryRpc";
  private static final String SERVER_STREAMING_PATH =
      "/grpc.testing.SimpleService/ServerStreamingRpc";
  private static final String VHOST_OVERRIDE_AUTHORITY = "vhost-override.test";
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

  // ---------------------------------------------------------------------------------------------
  // Client (XdsNameResolver)
  // ---------------------------------------------------------------------------------------------

  @Test
  public void client_multiBranch() throws Exception {
    Any innerComposite = compositeAny(matcherList(headerMatcher(
        INNER, "run", execute("inner-abort", faultAbort(Status.Code.RESOURCE_EXHAUSTED)))));
    pushClientConfig(routeConfig(catchAllRoute()), compositeFilter(matcherList(
        headerMatcher(ROUTE, "skip", skip()),
        headerMatcher(ROUTE, "execute",
            execute("abort", faultAbort(Status.Code.PERMISSION_DENIED))),
        headerMatcher(ROUTE, "sampled-0",
            executeSampled("abort-0", 0, faultAbort(Status.Code.PERMISSION_DENIED))),
        headerMatcher(ROUTE, "sampled-100",
            executeSampled("abort-100", 100, faultAbort(Status.Code.PERMISSION_DENIED))),
        headerMatcher(ROUTE, "chain-order", executeChain(
            child("first", faultAbort(Status.Code.PERMISSION_DENIED)),
            child("second", faultAbort(Status.Code.RESOURCE_EXHAUSTED)))),
        headerMatcher(ROUTE, "chain-pass-then-abort", executeChain(
            child("pass", neverAbort()), child("then", faultAbort(Status.Code.UNAUTHENTICATED)))),
        headerMatcher(ROUTE, "empty-chain", executeAction(ExecuteFilterAction.newBuilder()
            .setTypedConfig(child("ignored-by-empty-chain", faultAbort(Status.Code.INTERNAL)))
            .setFilterChain(FilterChainConfiguration.getDefaultInstance()).build())),
        headerMatcher(ROUTE, "chain-wins", executeAction(ExecuteFilterAction.newBuilder()
            .setTypedConfig(child("ignored", faultAbort(Status.Code.INTERNAL)))
            .setFilterChain(FilterChainConfiguration.newBuilder()
                .addTypedConfig(child("chained", faultAbort(Status.Code.UNAUTHENTICATED))))
            .build())),
        headerMatcher(ROUTE, "shared-a", execute("shared", faultAbort(Status.Code.ABORTED))),
        headerMatcher(ROUTE, "shared-b", execute("shared", faultAbort(Status.Code.OUT_OF_RANGE))),
        headerMatcher(ROUTE, "unsupported", execute("rbac", denyAllRbac())),
        headerMatcher(ROUTE, "unsupported-unsampled", executeSampled("rbac-0", 0, denyAllRbac())),
        headerMatcher(ROUTE, "fault-then-unsupported", executeChain(
            child("fault", faultAbort(Status.Code.PERMISSION_DENIED)),
            child("rbac", denyAllRbac()))),
        headerMatcher(ROUTE, "unnamed-unsupported", execute("", denyAllRbac())),
        headerMatcher(ROUTE, "nested-composite", execute("inner", innerComposite)),
        headerMatcher(ROUTE, "nested-matcher", nested(matcherList(
            execute("fallback", faultAbort(Status.Code.DATA_LOSS)),
            headerMatcher(INNER, "skip", skip())))),
        headerMatcher(ROUTE, "tree", nested(headerTree(TREE, true, ImmutableMap.of(
            "/admin", execute("admin", faultAbort(Status.Code.PERMISSION_DENIED)),
            "/admin/public", skip()), null))),
        celMatcher("request.headers['x-route'] == 'cel' && request.method == 'POST'"
            + " && request.host == '" + SERVER_HOST + "' && request.path == '" + UNARY_PATH + "'",
            execute("cel", faultAbort(Status.Code.FAILED_PRECONDITION))),
        celMatcher("request.headers['x-route'] == 'cel-other-host'"
            + " && request.host == 'other-host'", skip()))));
    ManagedChannel channel = xdsChannel();

    Object[][] cases = {
        {"no match", headers(), Status.Code.UNAVAILABLE, NO_MATCH},
        {"SkipFilter", headers(ROUTE, "skip"), Status.Code.OK, null},
        {"execute (sample_percent unset)", headers(ROUTE, "execute"),
            Status.Code.PERMISSION_DENIED, FAULT},
        {"0% sampled", headers(ROUTE, "sampled-0"), Status.Code.OK, null},
        {"100% sampled", headers(ROUTE, "sampled-100"), Status.Code.PERMISSION_DENIED, FAULT},
        {"server-only nested filter", headers(ROUTE, "unsupported"), Status.Code.UNAVAILABLE,
            "Filter rbac is not supported on client side"},
        {"filter_chain runs in order", headers(ROUTE, "chain-order"),
            Status.Code.PERMISSION_DENIED, FAULT},
        {"filter_chain reaches its second filter", headers(ROUTE, "chain-pass-then-abort"),
            Status.Code.UNAUTHENTICATED, FAULT},
        {"empty filter_chain (wins over typed_config)", headers(ROUTE, "empty-chain"),
            Status.Code.OK, null},
        {"filter_chain wins over typed_config", headers(ROUTE, "chain-wins"),
            Status.Code.UNAUTHENTICATED, FAULT},
        {"shared nested name, first config", headers(ROUTE, "shared-a"), Status.Code.ABORTED,
            FAULT},
        {"shared nested name, second config", headers(ROUTE, "shared-b"),
            Status.Code.OUT_OF_RANGE, FAULT},
        {"unsampled server-only nested filter", headers(ROUTE, "unsupported-unsampled"),
            Status.Code.OK, null},
        {"supported then server-only", headers(ROUTE, "fault-then-unsupported"),
            Status.Code.UNAVAILABLE, "Filter rbac is not supported on client side"},
        {"unnamed server-only nested filter", headers(ROUTE, "unnamed-unsupported"),
            Status.Code.UNAVAILABLE,
            "Filter " + RbacFilter.TYPE_URL + " is not supported on client side"},
        {"nested composite, inner match", headers(ROUTE, "nested-composite", INNER, "run"),
            Status.Code.RESOURCE_EXHAUSTED, FAULT},
        {"nested composite, inner no match", headers(ROUTE, "nested-composite"),
            Status.Code.UNAVAILABLE, NO_MATCH},
        {"nested matcher, match", headers(ROUTE, "nested-matcher", INNER, "skip"),
            Status.Code.OK, null},
        {"nested matcher, on_no_match", headers(ROUTE, "nested-matcher"),
            Status.Code.DATA_LOSS, FAULT},
        {"prefix tree, longest prefix wins", headers(ROUTE, "tree", TREE, "/admin/public/x"),
            Status.Code.OK, null},
        {"prefix tree, shorter prefix", headers(ROUTE, "tree", TREE, "/admin/users"),
            Status.Code.PERMISSION_DENIED, FAULT},
        {"prefix tree, no key", headers(ROUTE, "tree", TREE, "/other"),
            Status.Code.UNAVAILABLE, NO_MATCH},
        {"CEL over headers, method, host and path", headers(ROUTE, "cel"),
            Status.Code.FAILED_PRECONDITION, FAULT},
        {"CEL host mismatch", headers(ROUTE, "cel-other-host"), Status.Code.UNAVAILABLE,
            NO_MATCH},
    };
    assertCases(channel, backend, cases);

    // The selected branch depends only on each RPC's own headers, even when RPCs on every branch
    // (and RPCs cancelled up front) race through the same interceptors.
    ExecutorService executor = Executors.newFixedThreadPool(16);
    try {
      CountDownLatch go = new CountDownLatch(1);
      List<Object[]> expected = new ArrayList<>();
      List<Future<Status>> statuses = new ArrayList<>();
      int backendCallsBefore = backend.calls.get();
      int expectedBackendCalls = 0;
      for (int round = 0; round < 2; round++) {
        for (Object[] c : cases) {
          expected.add(c);
          statuses.add(executor.submit(awaiting(go, () -> unaryStatus(channel, (Metadata) c[1]))));
          if (c[2] == Status.Code.OK) {
            expectedBackendCalls++;
          }
        }
        Object[] cancelled = {"cancelled", headers(ROUTE, "skip"), Status.Code.CANCELLED, null};
        expected.add(cancelled);
        statuses.add(executor.submit(awaiting(go, () -> {
          Context.CancellableContext context = Context.current().withCancellation();
          context.cancel(null);
          return context.call(() -> unaryStatus(channel, (Metadata) cancelled[1]));
        })));
      }
      go.countDown();
      for (int i = 0; i < statuses.size(); i++) {
        assertStatus("concurrent " + expected.get(i)[0],
            statuses.get(i).get(10, TimeUnit.SECONDS), expected.get(i));
      }
      assertThat(backend.calls.get() - backendCallsBefore).isEqualTo(expectedBackendCalls);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void client_overridePrecedence_nestedFiltersIgnoreOverrides() throws Exception {
    // The top-level matcher only matches x-route=top. Every route here has an override, which
    // replaces that matcher instead of merging with it.
    Route unary = pathRoute(UNARY_PATH)
        .putTypedPerFilterConfig(COMPOSITE, perRouteAny(matcherList(
            execute("fault", faultAbort(Status.Code.PERMISSION_DENIED)),
            headerMatcher(ROUTE, "skip", skip()),
            headerMatcher(ROUTE, "rbac-via-rds", execute("rbac", denyAllRbac())))))
        // Keyed by the nested filter's name: nested filters never receive overrides.
        .putTypedPerFilterConfig("fault", faultAbort(Status.Code.INTERNAL))
        .build();
    Route weighted = Route.newBuilder()
        .setMatch(RouteMatch.newBuilder().setPath(SERVER_STREAMING_PATH))
        .setRoute(RouteAction.newBuilder().setWeightedClusters(WeightedCluster.newBuilder()
            .addClusters(WeightedCluster.ClusterWeight.newBuilder()
                .setName(CLUSTER)
                .setWeight(UInt32Value.of(100))
                .putTypedPerFilterConfig(COMPOSITE, perRouteAnyRunning(
                    execute("cw", faultAbort(Status.Code.OUT_OF_RANGE)))))))
        .putTypedPerFilterConfig(COMPOSITE, perRouteAnyRunning(
            execute("route", faultAbort(Status.Code.ABORTED))))
        .build();
    RouteConfiguration routes = RouteConfiguration.newBuilder()
        .setName(CLIENT_RDS)
        .addVirtualHosts(VirtualHost.newBuilder()
            .setName("vhost")
            .addDomains(SERVER_HOST)
            .addRoutes(unary)
            .addRoutes(weighted)
            .addRoutes(catchAllRoute())
            .putTypedPerFilterConfig(COMPOSITE, perRouteAnyRunning(
                execute("vhost", faultAbort(Status.Code.RESOURCE_EXHAUSTED)))))
        .build();
    pushClientConfig(routes, compositeFilter(matcherList(
        headerMatcher(ROUTE, "top", execute("top", faultAbort(Status.Code.DATA_LOSS))))));
    ManagedChannel channel = xdsChannel();

    assertCases(channel, backend, new Object[][] {
        {"route override replaces the matcher", headers(ROUTE, "skip"), Status.Code.OK, null},
        {"route override on_no_match", headers(), Status.Code.PERMISSION_DENIED, FAULT},
        {"top-level branch is not merged into the override", headers(ROUTE, "top"),
            Status.Code.PERMISSION_DENIED, FAULT},
        {"server-only filter delivered by RDS", headers(ROUTE, "rbac-via-rds"),
            Status.Code.UNAVAILABLE, "Filter rbac is not supported on client side"},
    });
    int backendCalls = backend.calls.get();
    // Route without an override: the virtual host's applies.
    assertStatus("vhost override", bidiStatus(channel),
        new Object[] {null, null, Status.Code.RESOURCE_EXHAUSTED, FAULT});
    // A cluster weight's override beats its route's.
    assertStatus("cluster weight override", serverStreamingStatus(channel),
        new Object[] {null, null, Status.Code.OUT_OF_RANGE, FAULT});
    assertThat(backend.calls.get()).isEqualTo(backendCalls);
  }

  @Test
  public void client_liveUpdate_faultDelay() throws Exception {
    // No top-level matcher and no override: the composite is a passthrough.
    pushClientConfig(routeConfig(catchAllRoute()), compositeFilter(null));
    ManagedChannel channel = xdsChannel();
    assertCases(channel, backend, new Object[][] {
        {"passthrough", headers(), Status.Code.OK, null}});

    // The update reaches the live channel; a nested FaultFilter delay runs on the channel's
    // scheduler, so a deadline shorter than the delay expires before the backend is reached.
    pushClientConfig(routeConfig(catchAllRoute()), compositeFilter(matcherList(
        headerMatcher(ROUTE, "delay", execute("delay", faultDelay(TimeUnit.MINUTES.toMillis(1)))),
        headerMatcher(ROUTE, "skip", skip()))));
    awaitStatus(() -> unaryStatus(channel, headers()), Status.Code.UNAVAILABLE, NO_MATCH);
    assertCases(channel, backend, new Object[][] {
        {"SkipFilter after update", headers(ROUTE, "skip"), Status.Code.OK, null}});
    int backendCalls = backend.calls.get();
    StatusRuntimeException delayed = assertThrows(StatusRuntimeException.class, () ->
        SimpleServiceGrpc.newBlockingStub(channel)
            .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers(ROUTE, "delay")))
            .withDeadlineAfter(200, TimeUnit.MILLISECONDS)
            .unaryRpc(SimpleRequest.getDefaultInstance()));
    assertThat(delayed.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
    assertThat(delayed.getStatus().getDescription()).contains("fault-injected delay");
    assertThat(backend.calls.get()).isEqualTo(backendCalls);
  }

  @Test
  public void client_siblingFilterAfterComposite() throws Exception {
    // [composite, fault, router]: whenever the composite lets an RPC through, the next top-level
    // filter still runs; when a nested filter acts, it runs before that sibling.
    HttpFilter siblingFault = HttpFilter.newBuilder()
        .setName("sibling-fault").setTypedConfig(faultAbort(Status.Code.UNAUTHENTICATED)).build();
    pushClientConfig(routeConfig(catchAllRoute()), compositeFilter(matcherList(
        headerMatcher(ROUTE, "skip", skip()),
        headerMatcher(ROUTE, "sampled-0",
            executeSampled("abort-0", 0, faultAbort(Status.Code.PERMISSION_DENIED))),
        headerMatcher(ROUTE, "empty-chain", executeAction(ExecuteFilterAction.newBuilder()
            .setFilterChain(FilterChainConfiguration.getDefaultInstance()).build())),
        headerMatcher(ROUTE, "execute",
            execute("abort", faultAbort(Status.Code.PERMISSION_DENIED))))), siblingFault);
    ManagedChannel channel = xdsChannel();
    assertCases(channel, backend, new Object[][] {
        {"SkipFilter reaches the sibling", headers(ROUTE, "skip"),
            Status.Code.UNAUTHENTICATED, FAULT},
        {"unsampled action reaches the sibling", headers(ROUTE, "sampled-0"),
            Status.Code.UNAUTHENTICATED, FAULT},
        {"empty filter_chain reaches the sibling", headers(ROUTE, "empty-chain"),
            Status.Code.UNAUTHENTICATED, FAULT},
        {"nested filter runs before the sibling", headers(ROUTE, "execute"),
            Status.Code.PERMISSION_DENIED, FAULT},
        {"no match stops before the sibling", headers(), Status.Code.UNAVAILABLE, NO_MATCH},
    });

    // A composite without a matcher passes RPCs through to the sibling too.
    pushClientConfig(routeConfig(catchAllRoute()), compositeFilter(null), siblingFault);
    awaitStatus(() -> unaryStatus(channel, headers()), Status.Code.UNAUTHENTICATED, FAULT);
    assertCases(channel, backend, new Object[][] {
        {"passthrough reaches the sibling", headers(ROUTE, "execute"),
            Status.Code.UNAUTHENTICATED, FAULT}});
  }

  @Test
  public void client_flagOff_optionalCompositeIsSkipped() throws Exception {
    try (PropertyScope unused = withSystemProperty(COMPOSITE_FLAG, null)) {
      pushClientConfig(routeConfig(catchAllRoute()), compositeFilter(
          matcherFallingThroughTo(execute("abort", faultAbort(Status.Code.PERMISSION_DENIED))))
          .toBuilder().setIsOptional(true).build());
      assertCases(xdsChannel(), backend, new Object[][] {
          {"optional composite skipped", headers(), Status.Code.OK, null}});
    }
  }

  @Test
  public void client_flagOff_requiredCompositeIsNacked() throws Exception {
    try (PropertyScope unused = withSystemProperty(COMPOSITE_FLAG, null)) {
      pushClientConfig(routeConfig(catchAllRoute()), compositeFilter(
          matcherFallingThroughTo(execute("abort", faultAbort(Status.Code.PERMISSION_DENIED)))));
      assertCases(xdsChannel(), backend, new Object[][] {
          {"required composite NACKed", headers(), Status.Code.UNAVAILABLE,
              "HttpFilter [" + COMPOSITE + "](" + CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER
                  + ") is required but unsupported"}});
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Server (XdsServerWrapper)
  // ---------------------------------------------------------------------------------------------

  @Test
  public void server_multiBranch() throws Exception {
    Any innerComposite = compositeAny(matcherList(
        headerMatcher(INNER, "run", execute("inner-rbac", denyAllRbac()))));
    Any innerNoMatch = compositeAny(matcherList(headerMatcher(INNER, "never", skip())));
    EchoService service = new EchoService();
    Server server = startXdsServer(service, serverRoutes(nonForwardingRoute("/").build()),
        compositeFilter(matcherList(
            headerMatcher(ROUTE, "skip", skip()),
            headerMatcher(ROUTE, "execute", execute("rbac", denyAllRbac())),
            headerMatcher(ROUTE, "sampled-0", executeSampled("rbac-0", 0, denyAllRbac())),
            headerMatcher(ROUTE, "sampled-100", executeSampled("rbac-100", 100, denyAllRbac())),
            headerMatcher(ROUTE, "rbac-first", executeChain(
                child("rbac", denyAllRbac()), child("inner", innerNoMatch))),
            headerMatcher(ROUTE, "inner-first", executeChain(
                child("inner", innerNoMatch), child("rbac", denyAllRbac()))),
            headerMatcher(ROUTE, "empty-chain", executeAction(ExecuteFilterAction.newBuilder()
                .setTypedConfig(child("ignored-by-empty-chain", denyAllRbac()))
                .setFilterChain(FilterChainConfiguration.getDefaultInstance()).build())),
            headerMatcher(ROUTE, "unsupported",
                execute("fault", faultAbort(Status.Code.ABORTED))),
            headerMatcher(ROUTE, "unsupported-unsampled",
                executeSampled("fault-0", 0, faultAbort(Status.Code.ABORTED))),
            headerMatcher(ROUTE, "rbac-then-unsupported", executeChain(
                child("rbac", denyAllRbac()), child("fault", faultAbort(Status.Code.ABORTED)))),
            headerMatcher(ROUTE, "nested-composite", execute("inner", innerComposite)),
            headerMatcher(ROUTE, "nested-matcher", nested(matcherList(
                execute("fallback-rbac", denyAllRbac()), headerMatcher(INNER, "skip", skip())))),
            headerMatcher(ROUTE, "tree", nested(headerTree(TREE, false, ImmutableMap.of(
                "deny", execute("tree-rbac", denyAllRbac()), "allow", skip()), null))),
            celMatcher("request.headers['x-route'] == 'cel' && request.method == 'POST'"
                + " && request.path == '" + UNARY_PATH + "'",
                execute("cel-rbac", denyAllRbac())),
            celMatcher("request.headers['x-route'] == 'cel-get' && request.method == 'GET'",
                skip()))));

    assertCases(serverChannel(server, null), service, new Object[][] {
        {"no match", headers(), Status.Code.UNAVAILABLE, NO_MATCH},
        {"SkipFilter", headers(ROUTE, "skip"), Status.Code.OK, null},
        {"execute", headers(ROUTE, "execute"), Status.Code.PERMISSION_DENIED, DENIED},
        {"0% sampled", headers(ROUTE, "sampled-0"), Status.Code.OK, null},
        {"100% sampled", headers(ROUTE, "sampled-100"), Status.Code.PERMISSION_DENIED, DENIED},
        {"filter_chain order, RBAC first", headers(ROUTE, "rbac-first"),
            Status.Code.PERMISSION_DENIED, DENIED},
        {"filter_chain order, inner composite first", headers(ROUTE, "inner-first"),
            Status.Code.UNAVAILABLE, NO_MATCH},
        {"empty filter_chain (wins over typed_config)", headers(ROUTE, "empty-chain"),
            Status.Code.OK, null},
        {"client-only nested filter", headers(ROUTE, "unsupported"), Status.Code.UNAVAILABLE,
            "Filter fault is not supported on server side"},
        {"unsampled client-only nested filter", headers(ROUTE, "unsupported-unsampled"),
            Status.Code.OK, null},
        {"supported then client-only", headers(ROUTE, "rbac-then-unsupported"),
            Status.Code.UNAVAILABLE, "Filter fault is not supported on server side"},
        {"nested composite, inner match", headers(ROUTE, "nested-composite", INNER, "run"),
            Status.Code.PERMISSION_DENIED, DENIED},
        {"nested composite, inner no match", headers(ROUTE, "nested-composite"),
            Status.Code.UNAVAILABLE, NO_MATCH},
        {"nested matcher, match", headers(ROUTE, "nested-matcher", INNER, "skip"),
            Status.Code.OK, null},
        {"nested matcher, on_no_match", headers(ROUTE, "nested-matcher"),
            Status.Code.PERMISSION_DENIED, DENIED},
        {"exact tree, deny", headers(ROUTE, "tree", TREE, "deny"),
            Status.Code.PERMISSION_DENIED, DENIED},
        {"exact tree, allow", headers(ROUTE, "tree", TREE, "allow"), Status.Code.OK, null},
        {"exact tree, no key", headers(ROUTE, "tree", TREE, "allow-not"),
            Status.Code.UNAVAILABLE, NO_MATCH},
        {"CEL over headers, method and path", headers(ROUTE, "cel"),
            Status.Code.PERMISSION_DENIED, DENIED},
        {"CEL method mismatch", headers(ROUTE, "cel-get"), Status.Code.UNAVAILABLE, NO_MATCH},
    });
  }

  @Test
  public void server_overridePrecedence_nestedFiltersIgnoreOverrides() throws Exception {
    // The top-level RBAC denies everything unless an RBACPerRoute keyed by its name allows the
    // RPC. The composite's nested deny-all RBAC has the same name but never receives that override.
    Route unary = nonForwardingRoute(UNARY_PATH)
        .putTypedPerFilterConfig(COMPOSITE, perRouteAny(matcherList(
            execute("rbac", denyAllRbac()),
            headerMatcher(ROUTE, "skip", skip()),
            headerMatcher(ROUTE, "fault-via-rds",
                execute("fault", faultAbort(Status.Code.ABORTED))))))
        .putTypedPerFilterConfig("rbac", allowAllRbacPerRoute())
        .build();
    RouteConfiguration routes = RouteConfiguration.newBuilder()
        .setName(SERVER_RDS)
        // Picked by authority: overrides at virtual-host level.
        .addVirtualHosts(VirtualHost.newBuilder()
            .setName("vhost-with-override")
            .addDomains(VHOST_OVERRIDE_AUTHORITY)
            .addRoutes(nonForwardingRoute(UNARY_PATH).putTypedPerFilterConfig(
                COMPOSITE, perRouteAnyRunning(skip())))
            // Not "/": XdsServerWrapper keys route interceptors by Route value across all virtual
            // hosts, so an identical route in two virtual hosts fails the update (pre-existing).
            .addRoutes(Route.newBuilder()
                .setMatch(RouteMatch.newBuilder().setPrefix("/grpc.testing."))
                .setNonForwardingAction(NonForwardingAction.getDefaultInstance()))
            .putTypedPerFilterConfig(COMPOSITE,
                perRouteAnyRunning(execute("rbac", denyAllRbac())))
            .putTypedPerFilterConfig("rbac", allowAllRbacPerRoute()))
        .addVirtualHosts(VirtualHost.newBuilder()
            .setName("vhost")
            .addDomains("*")
            .addRoutes(unary)
            .addRoutes(nonForwardingRoute("/")
                .putTypedPerFilterConfig("rbac", allowAllRbacPerRoute())))
        .build();
    HttpFilter topLevelRbac =
        HttpFilter.newBuilder().setName("rbac").setTypedConfig(denyAllRbac()).build();
    EchoService service = new EchoService();
    Server server = startXdsServer(service, routes, topLevelRbac, compositeFilter(null));

    ManagedChannel channel = serverChannel(server, null);
    assertCases(channel, service, new Object[][] {
        {"route override replaces the (absent) matcher; top-level RBAC got its override",
            headers(ROUTE, "skip"), Status.Code.OK, null},
        {"route override on_no_match runs the nested RBAC, which got no override", headers(),
            Status.Code.PERMISSION_DENIED, DENIED},
        {"client-only filter delivered by RDS", headers(ROUTE, "fault-via-rds"),
            Status.Code.UNAVAILABLE, "Filter fault is not supported on server side"},
    });
    // Without any override the composite has no matcher and passes the RPC through.
    int calls = service.calls.get();
    assertThat(bidiStatus(channel).getCode()).isEqualTo(Status.Code.OK);
    assertThat(service.calls.get()).isEqualTo(calls + 1);

    ManagedChannel vhostChannel = serverChannel(server, VHOST_OVERRIDE_AUTHORITY);
    // A route override beats the virtual host's ...
    assertCases(vhostChannel, service, new Object[][] {
        {"route override beats vhost override", headers(), Status.Code.OK, null}});
    // ... and the virtual host's beats the (absent) top-level matcher.
    calls = service.calls.get();
    assertStatus("vhost override", bidiStatus(vhostChannel),
        new Object[] {null, null, Status.Code.PERMISSION_DENIED, DENIED});
    assertThat(service.calls.get()).isEqualTo(calls);
  }

  @Test
  public void server_siblingFilterAfterComposite() throws Exception {
    // [composite, rbac, router]: whenever the composite lets an RPC through, the next top-level
    // filter still runs; the composite itself runs first.
    HttpFilter siblingRbac = HttpFilter.newBuilder()
        .setName("sibling-rbac").setTypedConfig(denyAllRbac()).build();
    EchoService service = new EchoService();
    Server server = startXdsServer(service, serverRoutes(nonForwardingRoute("/").build()),
        compositeFilter(matcherList(
            headerMatcher(ROUTE, "skip", skip()),
            headerMatcher(ROUTE, "sampled-0",
                executeSampled("fault-0", 0, faultAbort(Status.Code.ABORTED))),
            headerMatcher(ROUTE, "empty-chain", executeAction(ExecuteFilterAction.newBuilder()
                .setFilterChain(FilterChainConfiguration.getDefaultInstance()).build())),
            headerMatcher(ROUTE, "unsupported",
                execute("fault", faultAbort(Status.Code.ABORTED))))),
        siblingRbac);
    assertCases(serverChannel(server, null), service, new Object[][] {
        {"SkipFilter reaches the sibling", headers(ROUTE, "skip"),
            Status.Code.PERMISSION_DENIED, DENIED},
        {"unsampled action reaches the sibling", headers(ROUTE, "sampled-0"),
            Status.Code.PERMISSION_DENIED, DENIED},
        {"empty filter_chain reaches the sibling", headers(ROUTE, "empty-chain"),
            Status.Code.PERMISSION_DENIED, DENIED},
        {"composite runs before the sibling", headers(ROUTE, "unsupported"),
            Status.Code.UNAVAILABLE, "Filter fault is not supported on server side"},
        {"no match stops before the sibling", headers(), Status.Code.UNAVAILABLE, NO_MATCH},
    });

    // A composite without a matcher passes RPCs through to the sibling too.
    EchoService passthroughService = new EchoService();
    Server passthroughServer = startXdsServer(passthroughService,
        serverRoutes(nonForwardingRoute("/").build()), compositeFilter(null), siblingRbac);
    assertCases(serverChannel(passthroughServer, null), passthroughService, new Object[][] {
        {"passthrough reaches the sibling", headers(), Status.Code.PERMISSION_DENIED, DENIED}});
  }

  @Test
  public void server_flagOff_optionalCompositeIsSkipped() throws Exception {
    try (PropertyScope unused = withSystemProperty(COMPOSITE_FLAG, null)) {
      EchoService service = new EchoService();
      Server server = startXdsServer(service, serverRoutes(nonForwardingRoute("/").build()),
          compositeFilter(matcherFallingThroughTo(execute("rbac", denyAllRbac())))
              .toBuilder().setIsOptional(true).build());
      assertCases(serverChannel(server, null), service, new Object[][] {
          {"optional composite skipped", headers(), Status.Code.OK, null}});
    }
  }

  @Test
  public void server_flagOff_requiredCompositeIsNotServing() throws Exception {
    try (PropertyScope unused = withSystemProperty(COMPOSITE_FLAG, null)) {
      Listener listener = serverListener(serverRoutes(nonForwardingRoute("/").build()),
          compositeFilter(matcherFallingThroughTo(execute("rbac", denyAllRbac()))));
      SettableFuture<Throwable> notServing = SettableFuture.create();
      Server server =
          buildXdsServer(new EchoService(), listener, SettableFuture.create(), notServing);
      ExecutorService starter = Executors.newSingleThreadExecutor();
      try {
        // start() returns only once serving; with the LDS NACKed it waits until shut down.
        Future<Void> start = starter.submit(() -> {
          server.start();
          return null;
        });
        assertThat(notServing.get(10, TimeUnit.SECONDS)).hasMessageThat().contains(
            "HttpFilter [" + COMPOSITE + "](" + CompositeFilter.TYPE_URL_EXTENSION_WITH_MATCHER
                + ") is required but unsupported");
        server.shutdownNow();
        assertThat(server.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        ExecutionException startFailure =
            assertThrows(ExecutionException.class, () -> start.get(5, TimeUnit.SECONDS));
        assertThat(startFailure).hasCauseThat().isInstanceOf(IOException.class);
      } finally {
        starter.shutdownNow();
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Client harness
  // ---------------------------------------------------------------------------------------------

  /** Pushes a client listener with [filters..., router] and its RDS, plus CDS/EDS to a backend. */
  private void pushClientConfig(RouteConfiguration routes, HttpFilter... filters)
      throws IOException {
    if (backendServer == null) {
      backendServer = cleanup.register(
          Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
              .addService(backend)
              .build()
              .start());
      InetSocketAddress address = (InetSocketAddress) backendServer.getListenSockets().get(0);
      controlPlane.setCdsConfig(ControlPlaneRule.buildCluster());
      controlPlane.setEdsConfig(ControlPlaneRule.buildClusterLoadAssignment(
          address.getHostName(), "endpoint-host", address.getPort()));
    }
    controlPlane.setRdsConfig(CLIENT_RDS, routes);
    controlPlane.setLdsConfig(ControlPlaneRule.buildServerListener(), Listener.newBuilder()
        .setName(SERVER_HOST)
        .setApiListener(ApiListener.newBuilder()
            .setApiListener(Any.pack(hcm(CLIENT_RDS, filters))))
        .build());
  }

  private ManagedChannel xdsChannel() {
    return cleanup.register(Grpc.newChannelBuilder(
        "test-xds:///" + SERVER_HOST, InsecureChannelCredentials.create()).build());
  }

  private static RouteConfiguration routeConfig(Route... routes) {
    VirtualHost.Builder vhost = VirtualHost.newBuilder().setName("vhost").addDomains(SERVER_HOST);
    for (Route route : routes) {
      vhost.addRoutes(route);
    }
    return RouteConfiguration.newBuilder().setName(CLIENT_RDS).addVirtualHosts(vhost).build();
  }

  private static Route catchAllRoute() {
    return pathRoute("/").build();
  }

  private static Route.Builder pathRoute(String pathOrPrefix) {
    return Route.newBuilder()
        .setMatch(routeMatch(pathOrPrefix))
        .setRoute(RouteAction.newBuilder().setCluster(CLUSTER));
  }

  // ---------------------------------------------------------------------------------------------
  // Server harness
  // ---------------------------------------------------------------------------------------------

  /**
   * Pushes a server listener with [filters..., router] and dynamic RDS {@code routes}, then starts
   * an xDS server running {@code service}, which serves only once that config is in force.
   */
  private Server startXdsServer(EchoService service, RouteConfiguration routes,
      HttpFilter... filters) throws Exception {
    SettableFuture<Void> serving = SettableFuture.create();
    Server server = buildXdsServer(service, serverListener(routes, filters), serving, null);
    // start() blocks until serving, and forever if the config is rejected; wait on the listener,
    // which fails fast with the reason instead.
    ExecutorService starter = Executors.newSingleThreadExecutor();
    try {
      Future<Server> start = starter.submit(() -> {
        try {
          return server.start();
        } catch (Exception e) {
          // Fails fast with the cause if start() throws before any serving callback.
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

  /**
   * Builds an xDS server for {@code listener}. A not-serving callback completes
   * {@code notServing} if given, and otherwise fails {@code serving}.
   */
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

  private ManagedChannel serverChannel(Server server, @Nullable String authority) {
    ManagedChannelBuilder<?> builder = Grpc.newChannelBuilderForAddress(
        "localhost", server.getPort(), InsecureChannelCredentials.create());
    if (authority != null) {
      builder.overrideAuthority(authority);
    }
    return cleanup.register(builder.build());
  }

  /** Server listener whose filter chain's HCM is [filters..., router] with dynamic RDS. */
  private Listener serverListener(RouteConfiguration routes, HttpFilter... filters) {
    controlPlane.setRdsConfig(SERVER_RDS, routes);
    return Listener.newBuilder()
        .setName("grpc/server?udpa.resource.listening_address=")
        .setTrafficDirection(TrafficDirection.INBOUND)
        .setAddress(Address.newBuilder()
            .setSocketAddress(SocketAddress.newBuilder().setAddress("0.0.0.0").setPortValue(0)))
        .addFilterChains(FilterChain.newBuilder()
            .setName("filter-chain-0")
            .setFilterChainMatch(FilterChainMatch.newBuilder()
                .setSourceType(FilterChainMatch.ConnectionSourceType.ANY))
            .addFilters(io.envoyproxy.envoy.config.listener.v3.Filter.newBuilder()
                .setName("hcm")
                .setTypedConfig(Any.pack(hcm(SERVER_RDS, filters)))))
        .build();
  }

  private static RouteConfiguration serverRoutes(Route... routes) {
    VirtualHost.Builder vhost = VirtualHost.newBuilder().setName("vhost").addDomains("*");
    for (Route route : routes) {
      vhost.addRoutes(route);
    }
    return RouteConfiguration.newBuilder().setName(SERVER_RDS).addVirtualHosts(vhost).build();
  }

  private static Route.Builder nonForwardingRoute(String pathOrPrefix) {
    return Route.newBuilder()
        .setMatch(routeMatch(pathOrPrefix))
        .setNonForwardingAction(NonForwardingAction.getDefaultInstance());
  }

  // ---------------------------------------------------------------------------------------------
  // Shared helpers
  // ---------------------------------------------------------------------------------------------

  /** HCM with [filters..., router] and routes from RDS resource {@code rdsName}. */
  private static HttpConnectionManager hcm(String rdsName, HttpFilter... filters) {
    HttpConnectionManager.Builder hcm = HttpConnectionManager.newBuilder()
        .setRds(Rds.newBuilder()
            .setRouteConfigName(rdsName)
            .setConfigSource(ConfigSource.newBuilder()
                .setAds(AggregatedConfigSource.getDefaultInstance())));
    for (HttpFilter filter : filters) {
      hcm.addHttpFilters(filter);
    }
    return hcm.addHttpFilters(HttpFilter.newBuilder()
            .setName("router")
            .setTypedConfig(Any.pack(Router.getDefaultInstance())))
        .build();
  }

  /** "/" is a catch-all prefix; anything else an exact path. */
  private static RouteMatch routeMatch(String pathOrPrefix) {
    return pathOrPrefix.equals("/")
        ? RouteMatch.newBuilder().setPrefix("/").build()
        : RouteMatch.newBuilder().setPath(pathOrPrefix).build();
  }

  /** The composite HTTP filter; a null matcher makes it a passthrough unless overridden. */
  private static HttpFilter compositeFilter(@Nullable Matcher matcher) {
    return HttpFilter.newBuilder().setName(COMPOSITE).setTypedConfig(compositeAny(matcher)).build();
  }

  /** A FaultFilter that builds a real interceptor but never aborts. */
  private static Any neverAbort() {
    return Any.pack(HTTPFault.newBuilder()
        .setAbort(FaultAbort.newBuilder()
            .setGrpcStatus(Status.Code.INTERNAL.value())
            .setPercentage(percent(0)))
        .build());
  }

  /** FaultFilter config delaying every RPC by {@code millis}. */
  private static Any faultDelay(long millis) {
    return Any.pack(HTTPFault.newBuilder()
        .setDelay(FaultDelay.newBuilder()
            .setFixedDelay(Durations.fromMillis(millis))
            .setPercentage(percent(100)))
        .build());
  }

  /** An ExecuteFilterAction running one nested filter with sample_percent {@code percent}%. */
  private static Matcher.OnMatch executeSampled(String childName, int percent, Any childConfig) {
    return executeAction(ExecuteFilterAction.newBuilder()
        .setTypedConfig(child(childName, childConfig))
        .setSamplePercent(RuntimeFractionalPercent.newBuilder().setDefaultValue(percent(percent)))
        .build());
  }

  /** RBACPerRoute that allows every RPC. */
  private static Any allowAllRbacPerRoute() {
    return Any.pack(RBACPerRoute.newBuilder()
        .setRbac(RBAC.newBuilder()
            .setRules(io.envoyproxy.envoy.config.rbac.v3.RBAC.newBuilder()
                .setAction(io.envoyproxy.envoy.config.rbac.v3.RBAC.Action.ALLOW)
                .putPolicies("all", Policy.newBuilder()
                    .addPermissions(Permission.newBuilder().setAny(true))
                    .addPrincipals(Principal.newBuilder().setAny(true))
                    .build())))
        .build());
  }

  private static Status bidiStatus(Channel channel) throws Exception {
    SettableFuture<Status> status = SettableFuture.create();
    StreamObserver<SimpleRequest> requests = SimpleServiceGrpc.newStub(channel)
        .withDeadlineAfter(10, TimeUnit.SECONDS)
        .bidiStreamingRpc(new StreamObserver<SimpleResponse>() {
          @Override
          public void onNext(SimpleResponse value) {}

          @Override
          public void onError(Throwable t) {
            status.set(Status.fromThrowable(t));
          }

          @Override
          public void onCompleted() {
            status.set(Status.OK);
          }
        });
    requests.onNext(SimpleRequest.getDefaultInstance());
    requests.onCompleted();
    return status.get(10, TimeUnit.SECONDS);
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

  /**
   * Each case: {name, request headers, expected code, expected description substring or null}.
   * Only RPCs expected to succeed may reach {@code service}.
   */
  private static void assertCases(Channel channel, EchoService service, Object[][] cases) {
    for (Object[] c : cases) {
      int callsBefore = service.calls.get();
      assertStatus((String) c[0], unaryStatus(channel, (Metadata) c[1]), c);
      assertWithMessage("%s: backend calls", c[0]).that(service.calls.get() - callsBefore)
          .isEqualTo(c[2] == Status.Code.OK ? 1 : 0);
    }
  }

  private static void assertStatus(String name, Status status, Object[] expected) {
    assertWithMessage("%s: %s", name, status).that(status.getCode()).isEqualTo(expected[2]);
    if (expected[3] != null) {
      assertWithMessage("%s", name).that(status.getDescription()).contains((String) expected[3]);
    }
  }

  /** A task that waits for {@code go} before running {@code rpc}, so that RPCs overlap. */
  private static Callable<Status> awaiting(CountDownLatch go, Callable<Status> rpc) {
    return () -> {
      go.await();
      return rpc.call();
    };
  }

  /** Waits (bounded) for a pushed update to reach a live channel, observed as an RPC status. */
  private static void awaitStatus(
      Supplier<Status> rpc, Status.Code expectedCode, String expectedDescription) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    Status last;
    do {
      last = rpc.get();
      if (last.getCode() == expectedCode && last.getDescription() != null
          && last.getDescription().contains(expectedDescription)) {
        return;
      }
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
    } while (System.nanoTime() < deadline);
    throw new AssertionError("RPC status never became " + expectedCode + " ("
        + expectedDescription + "); last was " + last);
  }
}
