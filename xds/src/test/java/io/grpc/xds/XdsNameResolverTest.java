/*
 * Copyright 2020 The gRPC Authors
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
import static io.grpc.xds.FaultFilter.HEADER_ABORT_GRPC_STATUS_KEY;
import static io.grpc.xds.FaultFilter.HEADER_ABORT_HTTP_STATUS_KEY;
import static io.grpc.xds.FaultFilter.HEADER_ABORT_PERCENTAGE_KEY;
import static io.grpc.xds.FaultFilter.HEADER_DELAY_KEY;
import static io.grpc.xds.FaultFilter.HEADER_DELAY_PERCENTAGE_KEY;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.google.common.base.MoreObjects;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.protobuf.Any;
import com.google.protobuf.util.Durations;
import com.google.re2j.Pattern;
import io.envoyproxy.envoy.extensions.common.matching.v3.ExtensionWithMatcher;
import io.envoyproxy.envoy.extensions.common.matching.v3.ExtensionWithMatcherPerRoute;
import io.envoyproxy.envoy.extensions.filters.common.matcher.action.v3.SkipFilter;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.Composite;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.ExecuteFilterAction;
import io.envoyproxy.envoy.extensions.filters.http.composite.v3.FilterChainConfiguration;
import io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ChannelConfigurator;
import io.grpc.ChannelLogger;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientInterceptors;
import io.grpc.Deadline;
import io.grpc.InsecureChannelCredentials;
import io.grpc.InternalConfigSelector;
import io.grpc.InternalConfigSelector.Result;
import io.grpc.LoadBalancer.PickDetailsConsumer;
import io.grpc.LoadBalancer.PickSubchannelArgs;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.MetricRecorder;
import io.grpc.NameResolver;
import io.grpc.NameResolver.ConfigOrError;
import io.grpc.NameResolver.ResolutionResult;
import io.grpc.NameResolver.ServiceConfigParser;
import io.grpc.NoopClientCall;
import io.grpc.NoopClientCall.NoopClientCallListener;
import io.grpc.ProxyDetector;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.Status.Code;
import io.grpc.StatusOr;
import io.grpc.SynchronizationContext;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.internal.AutoConfiguredLoadBalancerFactory;
import io.grpc.internal.FakeClock;
import io.grpc.internal.GrpcUtil;
import io.grpc.internal.JsonParser;
import io.grpc.internal.JsonUtil;
import io.grpc.internal.ObjectPool;
import io.grpc.internal.PickSubchannelArgsImpl;
import io.grpc.internal.ScParser;
import io.grpc.stub.ClientCalls;
import io.grpc.testing.GrpcCleanupRule;
import io.grpc.testing.TestMethodDescriptors;
import io.grpc.xds.ClusterSpecifierPlugin.NamedPluginConfig;
import io.grpc.xds.FaultConfig.FaultAbort;
import io.grpc.xds.FaultConfig.FaultDelay;
import io.grpc.xds.Filter.FilterConfig;
import io.grpc.xds.Filter.FilterContext;
import io.grpc.xds.Filter.NamedFilterConfig;
import io.grpc.xds.RouteLookupServiceClusterSpecifierPlugin.RlsPluginConfig;
import io.grpc.xds.VirtualHost.Route;
import io.grpc.xds.VirtualHost.Route.RouteAction;
import io.grpc.xds.VirtualHost.Route.RouteAction.ClusterWeight;
import io.grpc.xds.VirtualHost.Route.RouteAction.HashPolicy;
import io.grpc.xds.VirtualHost.Route.RouteAction.RetryPolicy;
import io.grpc.xds.VirtualHost.Route.RouteMatch;
import io.grpc.xds.VirtualHost.Route.RouteMatch.PathMatcher;
import io.grpc.xds.XdsClusterResource.CdsUpdate;
import io.grpc.xds.XdsEndpointResource.EdsUpdate;
import io.grpc.xds.XdsListenerResource.LdsUpdate;
import io.grpc.xds.XdsRouteConfigureResource.RdsUpdate;
import io.grpc.xds.client.Bootstrapper.AuthorityInfo;
import io.grpc.xds.client.Bootstrapper.BootstrapInfo;
import io.grpc.xds.client.Bootstrapper.ServerInfo;
import io.grpc.xds.client.EnvoyProtoData.Node;
import io.grpc.xds.client.XdsClient;
import io.grpc.xds.client.XdsResourceType;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.annotation.Nullable;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

/** Unit tests for {@link XdsNameResolver}. */
// TODO(chengyuanzhang): should do tests with ManagedChannelImpl.
@RunWith(JUnit4.class)
public class XdsNameResolverTest {
  private static final String AUTHORITY = "foo.googleapis.com:80";
  private static final String RDS_RESOURCE_NAME = "route-configuration.googleapis.com";
  private static final String FAULT_FILTER_INSTANCE_NAME = "envoy.fault";
  private static final String ROUTER_FILTER_INSTANCE_NAME = "envoy.router";
  private static final FaultFilter.Provider FAULT_FILTER_PROVIDER = new FaultFilter.Provider();
  private static final RouterFilter.Provider ROUTER_FILTER_PROVIDER = new RouterFilter.Provider();

  // Readability: makes it simpler to distinguish resource parameters.
  private static final ImmutableMap<String, FilterConfig> NO_FILTER_OVERRIDES = ImmutableMap.of();
  private static final ImmutableList<HashPolicy> NO_HASH_POLICIES = ImmutableList.of();

  // Stateful instance filter names.
  private static final String STATEFUL_1 = "test.stateful.filter.1";
  private static final String STATEFUL_2 = "test.stateful.filter.2";

  @Rule
  public final GrpcCleanupRule grpcCleanup = new GrpcCleanupRule();
  @Rule
  public final MockitoRule mocks = MockitoJUnit.rule();
  private final SynchronizationContext syncContext = new SynchronizationContext(
      new Thread.UncaughtExceptionHandler() {
        @Override
        public void uncaughtException(Thread t, Throwable e) {
          throw new AssertionError(e);
        }
      });
  private final FakeClock fakeClock = new FakeClock();
  private final ScheduledExecutorService scheduler = fakeClock.getScheduledExecutorService();
  private final ServiceConfigParser serviceConfigParser = new ServiceConfigParser() {
    @Override
    public ConfigOrError parseServiceConfig(Map<String, ?> rawServiceConfig) {
      return ConfigOrError.fromConfig(rawServiceConfig);
    }
  };
  private final FakeXdsClientPoolFactory xdsClientPoolFactory = new FakeXdsClientPoolFactory();
  private final String cluster1 = "cluster-foo.googleapis.com";
  private final String cluster2 = "cluster-bar.googleapis.com";
  private final CallInfo call1 = new CallInfo("HelloService", "hi");
  private final CallInfo call2 = new CallInfo("GreetService", "bye");
  private final TestChannel channel = new TestChannel();
  private final MetricRecorder metricRecorder = new MetricRecorder() {};
  private final Map<String, ?> rawBootstrap = ImmutableMap.of(
      "xds_servers", ImmutableList.of(
          ImmutableMap.of(
              "server_uri", "td.googleapis.com",
              "channel_creds", ImmutableList.of(
                  ImmutableMap.of(
                      "type", "insecure")))
      ));

  private BootstrapInfo bootstrapInfo = BootstrapInfo.builder()
      .servers(ImmutableList.of(ServerInfo.create(
          "td.googleapis.com", InsecureChannelCredentials.create())))
      .node(Node.newBuilder().build())
      .build();
  private String expectedLdsResourceName = AUTHORITY;

  @Mock
  private ThreadSafeRandom mockRandom;
  @Mock
  private NameResolver.Listener2 mockListener;
  @Captor
  private ArgumentCaptor<ResolutionResult> resolutionResultCaptor;
  @Captor
  ArgumentCaptor<Status> errorCaptor;
  private XdsNameResolver resolver;
  private CompositeFilter.Provider compositeProvider;
  private TestCall<?, ?> testCall;
  private boolean originalEnableTimeout;
  private String targetUri = AUTHORITY;
  private final NameResolver.Args nameResolverArgs = NameResolver.Args.newBuilder()
      .setDefaultPort(8080)
      .setProxyDetector(GrpcUtil.DEFAULT_PROXY_DETECTOR)
      .setSynchronizationContext(syncContext)
      .setServiceConfigParser(mock(NameResolver.ServiceConfigParser.class))
      .setChannelLogger(mock(ChannelLogger.class))
      .setScheduledExecutorService(fakeClock.getScheduledExecutorService())
      .build();


  @Before
  public void setUp() {
    lenient().doReturn(Status.OK).when(mockListener).onResult2(any());

    originalEnableTimeout = XdsNameResolver.enableTimeout;
    XdsNameResolver.enableTimeout = true;

    // Replace FaultFilter.Provider with the one returning FaultFilter injected with mockRandom.
    Filter.Provider faultFilterProvider =
        mock(Filter.Provider.class, delegatesTo(FAULT_FILTER_PROVIDER));
    // Lenient: suppress [MockitoHint] Unused warning, only used in resolved_fault* tests.
    lenient()
        .doReturn(new FaultFilter(mockRandom, new AtomicLong()))
        .when(faultFilterProvider).newInstance(any(FilterContext.class));

    FilterRegistry filterRegistry = FilterRegistry.newRegistry().register(
        ROUTER_FILTER_PROVIDER,
        faultFilterProvider);

    resolver = new XdsNameResolver(targetUri, null, AUTHORITY, null,
        serviceConfigParser, syncContext, scheduler,
        xdsClientPoolFactory, mockRandom, filterRegistry, rawBootstrap, metricRecorder,
        nameResolverArgs);
  }

  @After
  public void tearDown() {
    XdsNameResolver.enableTimeout = originalEnableTimeout;
    if (resolver == null) {
      // Allow tests to test shutdown.
      return;
    }
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    resolver.shutdown();
    if (xdsClient != null) {
      assertThat(xdsClient.ldsWatcher).isNull();
      assertThat(xdsClient.rdsWatchers).isEmpty();
    }
  }

  @Test
  public void resolving_failToCreateXdsClientPool() {
    resolver = new XdsNameResolver(targetUri, null, AUTHORITY, null,
        serviceConfigParser, syncContext, scheduler,
        xdsClientPoolFactory, mockRandom, FilterRegistry.getDefaultRegistry(),
        Collections.emptyMap(), metricRecorder, nameResolverArgs);
    resolver.start(mockListener);
    verify(mockListener).onError(errorCaptor.capture());
    Status error = errorCaptor.getValue();
    assertThat(error.getCode()).isEqualTo(Code.UNAVAILABLE);
    assertThat(error.getDescription()).isEqualTo("Failed to initialize xDS");
    assertThat(error.getCause()).hasMessageThat().contains("Invalid bootstrap");
  }

  @Test
  public void resolving_withTargetAuthorityNotFound() {
    resolver = new XdsNameResolver(targetUri,
        "notfound.google.com", AUTHORITY, null, serviceConfigParser, syncContext, scheduler,
        xdsClientPoolFactory, mockRandom, FilterRegistry.getDefaultRegistry(), rawBootstrap,
        metricRecorder, nameResolverArgs);
    resolver.start(mockListener);
    verify(mockListener).onError(errorCaptor.capture());
    Status error = errorCaptor.getValue();
    assertThat(error.getCode()).isEqualTo(Code.INVALID_ARGUMENT);
    assertThat(error.getDescription()).isEqualTo(
        "invalid target URI: target authority not found in the bootstrap");
  }

  @Test
  public void resolving_noTargetAuthority_templateWithoutXdstp() {
    bootstrapInfo = BootstrapInfo.builder()
        .servers(ImmutableList.of(ServerInfo.create(
            "td.googleapis.com", InsecureChannelCredentials.create())))
        .node(Node.newBuilder().build())
        .clientDefaultListenerResourceNameTemplate("%s/id=1")
        .build();
    String serviceAuthority = "[::FFFF:129.144.52.38]:80";
    expectedLdsResourceName = "[::FFFF:129.144.52.38]:80/id=1";
    resolver = new XdsNameResolver(
        targetUri, null, serviceAuthority, null, serviceConfigParser, syncContext,
        scheduler, xdsClientPoolFactory,
        mockRandom, FilterRegistry.getDefaultRegistry(), rawBootstrap, metricRecorder,
        nameResolverArgs);
    resolver.start(mockListener);
    verify(mockListener, never()).onError(any(Status.class));
  }

  @Test
  public void resolving_emptyTargetAuthority_templateWithXdstp() {
    bootstrapInfo =
        BootstrapInfo.builder()
            .servers(
                ImmutableList.of(
                    ServerInfo.create("td.googleapis.com", InsecureChannelCredentials.create())))
            .node(Node.newBuilder().build())
            .clientDefaultListenerResourceNameTemplate(
                "xdstp://xds.authority.com/envoy.config.listener.v3.Listener/%s?id=1")
            .build();
    String serviceAuthority = "[::FFFF:129.144.52.38]:80";
    expectedLdsResourceName =
        "xdstp://xds.authority.com/envoy.config.listener.v3.Listener/"
            + "%5B::FFFF:129.144.52.38%5D:80?id=1";
    resolver =
        new XdsNameResolver(
            "xds:///foo.googleapis.com",
            "",
            serviceAuthority,
            null,
            serviceConfigParser,
            syncContext,
            scheduler,
            xdsClientPoolFactory,
            mockRandom,
            FilterRegistry.getDefaultRegistry(),
            rawBootstrap,
            metricRecorder,
            nameResolverArgs);
    resolver.start(mockListener);
    verify(mockListener, never()).onError(any(Status.class));
  }

  @Test
  public void resolving_noTargetAuthority_templateWithXdstp() {
    bootstrapInfo = BootstrapInfo.builder()
        .servers(ImmutableList.of(ServerInfo.create(
            "td.googleapis.com", InsecureChannelCredentials.create())))
        .node(Node.newBuilder().build())
        .clientDefaultListenerResourceNameTemplate(
            "xdstp://xds.authority.com/envoy.config.listener.v3.Listener/%s?id=1")
        .build();
    String serviceAuthority = "[::FFFF:129.144.52.38]:80";
    expectedLdsResourceName =
        "xdstp://xds.authority.com/envoy.config.listener.v3.Listener/"
            + "%5B::FFFF:129.144.52.38%5D:80?id=1";
    resolver = new XdsNameResolver(
        targetUri, null, serviceAuthority, null, serviceConfigParser, syncContext, scheduler,
        xdsClientPoolFactory, mockRandom, FilterRegistry.getDefaultRegistry(), rawBootstrap,
        metricRecorder, nameResolverArgs);
    resolver.start(mockListener);
    verify(mockListener, never()).onError(any(Status.class));
  }

  @Test
  public void resolving_noTargetAuthority_xdstpWithMultipleSlashes() {
    bootstrapInfo = BootstrapInfo.builder()
        .servers(ImmutableList.of(ServerInfo.create(
            "td.googleapis.com", InsecureChannelCredentials.create())))
        .node(Node.newBuilder().build())
        .clientDefaultListenerResourceNameTemplate(
            "xdstp://xds.authority.com/envoy.config.listener.v3.Listener/%s?id=1")
        .build();
    String serviceAuthority = "path/to/service";
    expectedLdsResourceName =
        "xdstp://xds.authority.com/envoy.config.listener.v3.Listener/"
            + "path/to/service?id=1";
    resolver = new XdsNameResolver(
        targetUri, null, serviceAuthority, null, serviceConfigParser, syncContext, scheduler,
        xdsClientPoolFactory, mockRandom, FilterRegistry.getDefaultRegistry(), rawBootstrap,
        metricRecorder, nameResolverArgs);


    // The Service Authority must be URL encoded, but unlike the LDS resource name.
    assertThat(resolver.getServiceAuthority()).isEqualTo("path%2Fto%2Fservice");

    resolver.start(mockListener);
    verify(mockListener, never()).onError(any(Status.class));
  }

  @Test
  public void resolving_targetAuthorityInAuthoritiesMap() {
    String targetAuthority = "xds.authority.com";
    String serviceAuthority = "[::FFFF:129.144.52.38]:80";
    bootstrapInfo = BootstrapInfo.builder()
        .servers(ImmutableList.of(ServerInfo.create(
            "td.googleapis.com", InsecureChannelCredentials.create(), true, true, false, false)))
        .node(Node.newBuilder().build())
        .authorities(
            ImmutableMap.of(targetAuthority, AuthorityInfo.create(
                "xdstp://" + targetAuthority + "/envoy.config.listener.v3.Listener/%s?foo=1&bar=2",
                ImmutableList.of(ServerInfo.create(
                    "td.googleapis.com", InsecureChannelCredentials.create(),
                    true, true, false, false)))))
        .build();
    expectedLdsResourceName = "xdstp://xds.authority.com/envoy.config.listener.v3.Listener/"
        + "%5B::FFFF:129.144.52.38%5D:80?bar=2&foo=1"; // query param canonified
    resolver = new XdsNameResolver(targetUri,
        "xds.authority.com", serviceAuthority, null, serviceConfigParser, syncContext, scheduler,
        xdsClientPoolFactory, mockRandom, FilterRegistry.getDefaultRegistry(), rawBootstrap,
        metricRecorder, nameResolverArgs);
    resolver.start(mockListener);
    verify(mockListener, never()).onError(any(Status.class));
  }

  @Test
  public void resolving_ldsResourceNotFound() { // hi
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsResourceNotFound();
    assertEmptyResolutionResult(expectedLdsResourceName);
  }

  @SuppressWarnings("unchecked")
  @Test
  public void resolving_ldsResourceUpdateRdsName() {
    Route route1 = Route.forAction(RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
        RouteAction.forCluster(
            cluster1, Collections.emptyList(), TimeUnit.SECONDS.toNanos(15L), null, false),
        ImmutableMap.of());
    Route route2 = Route.forAction(RouteMatch.withPathExactOnly(call2.getFullMethodNameForPath()),
        RouteAction.forCluster(
            cluster2, Collections.emptyList(), TimeUnit.SECONDS.toNanos(20L), null, false),
        ImmutableMap.of());
    bootstrapInfo = BootstrapInfo.builder()
        .servers(ImmutableList.of(ServerInfo.create(
            "td.googleapis.com", InsecureChannelCredentials.create())))
        .clientDefaultListenerResourceNameTemplate("test-%s")
        .node(Node.newBuilder().build())
        .build();
    resolver = new XdsNameResolver(targetUri, null, AUTHORITY, null,
        serviceConfigParser, syncContext, scheduler,
        xdsClientPoolFactory, mockRandom, FilterRegistry.getDefaultRegistry(), rawBootstrap,
        metricRecorder, nameResolverArgs);
    // use different ldsResourceName and service authority. The virtualhost lookup should use
    // service authority.
    expectedLdsResourceName = "test-" + expectedLdsResourceName;

    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdateForRdsName(RDS_RESOURCE_NAME);
    assertThat(xdsClient.rdsWatchers.keySet()).containsExactly(RDS_RESOURCE_NAME);
    VirtualHost virtualHost =
        VirtualHost.create("virtualhost", Collections.singletonList(AUTHORITY),
            Collections.singletonList(route1),
            ImmutableMap.of());
    xdsClient.deliverRdsUpdate(RDS_RESOURCE_NAME, Collections.singletonList(virtualHost));
    createAndDeliverClusterUpdates(xdsClient, cluster1);
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    assertServiceConfigForLoadBalancingConfig(
        Collections.singletonList(cluster1),
        (Map<String, ?>) resolutionResultCaptor.getValue().getServiceConfig().getConfig());

    reset(mockListener);
    when(mockListener.onResult2(any())).thenReturn(Status.OK);
    ArgumentCaptor<ResolutionResult> resultCaptor =
        ArgumentCaptor.forClass(ResolutionResult.class);
    String alternativeRdsResource = "route-configuration-alter.googleapis.com";
    xdsClient.deliverLdsUpdateForRdsName(alternativeRdsResource);
    assertThat(xdsClient.rdsWatchers.keySet()).contains(alternativeRdsResource);
    virtualHost =
        VirtualHost.create("virtualhost-alter", Collections.singletonList(AUTHORITY),
            Collections.singletonList(route2),
            ImmutableMap.of());
    xdsClient.deliverRdsUpdate(alternativeRdsResource, Collections.singletonList(virtualHost));
    createAndDeliverClusterUpdates(xdsClient, cluster2);
    assertThat(xdsClient.rdsWatchers.keySet()).containsExactly(alternativeRdsResource);
    // Two new service config updates triggered:
    //  - with load balancing config being able to select cluster1 and cluster2
    //  - with load balancing config being able to select cluster2 only
    verify(mockListener, times(3)).onResult2(resultCaptor.capture());
    assertServiceConfigForLoadBalancingConfig(
        Arrays.asList(cluster1, cluster2),
        (Map<String, ?>) resultCaptor.getAllValues().get(0).getServiceConfig().getConfig());
    assertServiceConfigForLoadBalancingConfig(
        Collections.singletonList(cluster2),
        (Map<String, ?>) resultCaptor.getValue().getServiceConfig().getConfig());
  }

  @Test
  public void resolving_rdsResourceNotFound() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdateForRdsName(RDS_RESOURCE_NAME);
    xdsClient.deliverRdsResourceNotFound(RDS_RESOURCE_NAME);
    assertEmptyResolutionResult(RDS_RESOURCE_NAME);
  }

  @SuppressWarnings("unchecked")
  @Test
  public void resolving_ldsResourceRevokedAndAddedBack() {
    Route route = Route.forAction(RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
        RouteAction.forCluster(
            cluster1, Collections.emptyList(), TimeUnit.SECONDS.toNanos(15L), null, false),
        ImmutableMap.of());

    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdateForRdsName(RDS_RESOURCE_NAME);
    assertThat(xdsClient.rdsWatchers.keySet()).containsExactly(RDS_RESOURCE_NAME);
    VirtualHost virtualHost =
        VirtualHost.create("virtualhost", Collections.singletonList(AUTHORITY),
            Collections.singletonList(route),
            ImmutableMap.of());
    xdsClient.deliverRdsUpdate(RDS_RESOURCE_NAME, Collections.singletonList(virtualHost));
    createAndDeliverClusterUpdates(xdsClient, cluster1);
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    assertServiceConfigForLoadBalancingConfig(
        Collections.singletonList(cluster1),
        (Map<String, ?>) resolutionResultCaptor.getValue().getServiceConfig().getConfig());

    reset(mockListener);
    when(mockListener.onResult2(any())).thenReturn(Status.OK);
    xdsClient.deliverLdsResourceNotFound();  // revoke LDS resource
    assertThat(xdsClient.rdsWatchers.keySet()).isEmpty();  // stop subscribing to stale RDS resource
    assertEmptyResolutionResult(expectedLdsResourceName);

    reset(mockListener);
    when(mockListener.onResult2(any())).thenReturn(Status.OK);
    xdsClient.deliverLdsUpdateForRdsName(RDS_RESOURCE_NAME);
    // No name resolution result until new RDS resource update is received. Do not use stale config
    verifyNoInteractions(mockListener);
    assertThat(xdsClient.rdsWatchers.keySet()).containsExactly(RDS_RESOURCE_NAME);
    xdsClient.deliverRdsUpdate(RDS_RESOURCE_NAME, Collections.singletonList(virtualHost));
    createAndDeliverClusterUpdates(xdsClient, cluster1);
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    assertServiceConfigForLoadBalancingConfig(
        Collections.singletonList(cluster1),
        (Map<String, ?>) resolutionResultCaptor.getValue().getServiceConfig().getConfig());
  }

  @SuppressWarnings("unchecked")
  @Test
  public void resolving_rdsResourceRevokedAndAddedBack() {
    Route route = Route.forAction(RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
        RouteAction.forCluster(
            cluster1, Collections.emptyList(), TimeUnit.SECONDS.toNanos(15L), null, false),
        ImmutableMap.of());

    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdateForRdsName(RDS_RESOURCE_NAME);
    assertThat(xdsClient.rdsWatchers.keySet()).containsExactly(RDS_RESOURCE_NAME);
    VirtualHost virtualHost =
        VirtualHost.create("virtualhost", Collections.singletonList(AUTHORITY),
            Collections.singletonList(route),
            ImmutableMap.of());
    xdsClient.deliverRdsUpdate(RDS_RESOURCE_NAME, Collections.singletonList(virtualHost));
    createAndDeliverClusterUpdates(xdsClient, cluster1);
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    assertServiceConfigForLoadBalancingConfig(
        Collections.singletonList(cluster1),
        (Map<String, ?>) resolutionResultCaptor.getValue().getServiceConfig().getConfig());

    reset(mockListener);
    when(mockListener.onResult2(any())).thenReturn(Status.OK);
    xdsClient.deliverRdsResourceNotFound(RDS_RESOURCE_NAME);  // revoke RDS resource
    assertEmptyResolutionResult(RDS_RESOURCE_NAME);

    // Simulate management server adds back the previously used RDS resource.
    reset(mockListener);
    when(mockListener.onResult2(any())).thenReturn(Status.OK);
    xdsClient.deliverRdsUpdate(RDS_RESOURCE_NAME, Collections.singletonList(virtualHost));
    createAndDeliverClusterUpdates(xdsClient, cluster1);
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    assertServiceConfigForLoadBalancingConfig(
        Collections.singletonList(cluster1),
        (Map<String, ?>) resolutionResultCaptor.getValue().getServiceConfig().getConfig());
  }

  @Test
  public void resolving_encounterErrorLdsWatcherOnly() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverError(Status.UNAVAILABLE.withDescription("server unreachable"));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    InternalConfigSelector configSelector = resolutionResultCaptor.getValue()
        .getAttributes().get(InternalConfigSelector.KEY);
    Result selectResult = configSelector.selectConfig(
        newPickSubchannelArgs(call1.methodDescriptor, new Metadata(), CallOptions.DEFAULT));
    Status error = selectResult.getStatus();
    assertThat(error.getCode()).isEqualTo(Code.UNAVAILABLE);
    assertThat(error.getDescription()).contains(AUTHORITY);
    assertThat(error.getDescription()).contains("server unreachable");
  }

  @Test
  public void resolving_translateErrorLds() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverError(Status.NOT_FOUND.withDescription("server unreachable"));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    InternalConfigSelector configSelector = resolutionResultCaptor.getValue()
        .getAttributes().get(InternalConfigSelector.KEY);
    Result selectResult = configSelector.selectConfig(
        newPickSubchannelArgs(call1.methodDescriptor, new Metadata(), CallOptions.DEFAULT));
    Status error = selectResult.getStatus();
    assertThat(error.getCode()).isEqualTo(Code.UNAVAILABLE);
    assertThat(error.getDescription()).contains(AUTHORITY);
    assertThat(error.getDescription()).contains("server unreachable");
    assertThat(error.getCause()).isNull();
  }

  @Test
  public void resolving_encounterErrorLdsAndRdsWatchers() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdateForRdsName(RDS_RESOURCE_NAME);
    xdsClient.deliverError(Status.UNAVAILABLE.withDescription("server unreachable"));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    InternalConfigSelector configSelector = resolutionResultCaptor.getValue()
        .getAttributes().get(InternalConfigSelector.KEY);
    Result selectResult = configSelector.selectConfig(
        newPickSubchannelArgs(call1.methodDescriptor, new Metadata(), CallOptions.DEFAULT));
    Status error = selectResult.getStatus();
    assertThat(error.getCode()).isEqualTo(Code.UNAVAILABLE);
    // XdsDepManager.buildUpdate doesn't allow this
    // assertThat(error.getDescription()).contains(RDS_RESOURCE_NAME);
    assertThat(error.getDescription()).contains(expectedLdsResourceName);
    assertThat(error.getDescription()).contains("server unreachable");
  }

  @SuppressWarnings("unchecked")
  @Test
  public void resolving_matchingVirtualHostNotFound_matchingOverrideAuthority() {
    Route route = Route.forAction(RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
        RouteAction.forCluster(
            cluster1, Collections.emptyList(), TimeUnit.SECONDS.toNanos(15L), null, false),
        ImmutableMap.of());
    VirtualHost virtualHost =
        VirtualHost.create("virtualhost", Collections.singletonList("random"),
            Collections.singletonList(route),
            ImmutableMap.of());

    resolver = new XdsNameResolver(targetUri, null, AUTHORITY, "random",
        serviceConfigParser, syncContext, scheduler,
        xdsClientPoolFactory, mockRandom, FilterRegistry.getDefaultRegistry(), rawBootstrap,
        metricRecorder, nameResolverArgs);
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(0L, Arrays.asList(virtualHost));
    createAndDeliverClusterUpdates(xdsClient, cluster1);
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    assertServiceConfigForLoadBalancingConfig(
        Collections.singletonList(cluster1),
        (Map<String, ?>) resolutionResultCaptor.getValue().getServiceConfig().getConfig());
  }

  @Test
  public void resolving_matchingVirtualHostNotFound_notMatchingOverrideAuthority() {
    Route route = Route.forAction(RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
        RouteAction.forCluster(
            cluster1, Collections.emptyList(), TimeUnit.SECONDS.toNanos(15L), null, false),
        ImmutableMap.of());
    VirtualHost virtualHost =
        VirtualHost.create("virtualhost", Collections.singletonList(AUTHORITY),
            Collections.singletonList(route),
            ImmutableMap.of());

    resolver = new XdsNameResolver(targetUri, null, AUTHORITY, "random",
        serviceConfigParser, syncContext, scheduler,
        xdsClientPoolFactory, mockRandom, FilterRegistry.getDefaultRegistry(), rawBootstrap,
        metricRecorder, nameResolverArgs);
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdateOnly(0L, Arrays.asList(virtualHost));
    fakeClock.forwardTime(15, TimeUnit.SECONDS);
    assertEmptyResolutionResult("random");
  }

  @Test
  public void resolving_matchingVirtualHostNotFoundForOverrideAuthority() {
    resolver = new XdsNameResolver(targetUri, null, AUTHORITY, AUTHORITY,
        serviceConfigParser, syncContext, scheduler,
        xdsClientPoolFactory, mockRandom, FilterRegistry.getDefaultRegistry(), rawBootstrap,
        metricRecorder, nameResolverArgs);
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(0L, buildUnmatchedVirtualHosts());
    assertEmptyResolutionResult(expectedLdsResourceName);
  }

  @Test
  public void resolving_matchingVirtualHostNotFoundInLdsResource() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(0L, buildUnmatchedVirtualHosts());
    assertEmptyResolutionResult(expectedLdsResourceName);
  }

  @Test
  public void resolving_matchingVirtualHostNotFoundInRdsResource() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdateForRdsName(RDS_RESOURCE_NAME);
    xdsClient.deliverRdsUpdate(RDS_RESOURCE_NAME, buildUnmatchedVirtualHosts());
    assertEmptyResolutionResult(expectedLdsResourceName);
  }

  private List<VirtualHost> buildUnmatchedVirtualHosts() {
    Route route1 = Route.forAction(RouteMatch.withPathExactOnly(call2.getFullMethodNameForPath()),
        RouteAction.forCluster(
            cluster2, Collections.emptyList(), TimeUnit.SECONDS.toNanos(15L), null, false),
        ImmutableMap.of());
    Route route2 = Route.forAction(RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
        RouteAction.forCluster(
            cluster1, Collections.emptyList(), TimeUnit.SECONDS.toNanos(15L), null, false),
        ImmutableMap.of());
    return Arrays.asList(
        VirtualHost.create("virtualhost-foo", Collections.singletonList("hello.googleapis.com"),
            Collections.singletonList(route1),
            ImmutableMap.of()),
        VirtualHost.create("virtualhost-bar", Collections.singletonList("hi.googleapis.com"),
            Collections.singletonList(route2),
            ImmutableMap.of()));
  }

  @Test
  public void resolved_noTimeout() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    Route route = Route.forAction(RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
        RouteAction.forCluster(
            cluster1, Collections.emptyList(), null, null, false), // per-route timeout unset
        ImmutableMap.of());
    VirtualHost virtualHost = VirtualHost.create("does not matter",
        Collections.singletonList(AUTHORITY), Collections.singletonList(route),
        ImmutableMap.of());
    xdsClient.deliverLdsUpdate(0L, Collections.singletonList(virtualHost));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    InternalConfigSelector configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    assertCallSelectClusterResult(call1, configSelector, cluster1, null);
  }

  @Test
  public void resolved_fallbackToHttpMaxStreamDurationAsTimeout() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    Route route = Route.forAction(RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
        RouteAction.forCluster(
            cluster1, Collections.emptyList(), null, null, false), // per-route timeout unset
        ImmutableMap.of());
    VirtualHost virtualHost = VirtualHost.create("does not matter",
        Collections.singletonList(AUTHORITY), Collections.singletonList(route),
        ImmutableMap.of());
    xdsClient.deliverLdsUpdate(TimeUnit.SECONDS.toNanos(5L),
        Collections.singletonList(virtualHost));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    InternalConfigSelector configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    assertCallSelectClusterResult(call1, configSelector, cluster1, 5.0);
  }

  @Test
  public void retryPolicyInPerMethodConfigGeneratedByResolverIsValid() {
    ServiceConfigParser realParser = new ScParser(
        true, 5, 5, new AutoConfiguredLoadBalancerFactory("pick-first"));
    resolver = new XdsNameResolver(targetUri, null, AUTHORITY, null, realParser, syncContext,
        scheduler, xdsClientPoolFactory, mockRandom, FilterRegistry.getDefaultRegistry(),
        rawBootstrap, metricRecorder, nameResolverArgs);
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    RetryPolicy retryPolicy = RetryPolicy.create(
        4, ImmutableList.of(Code.UNAVAILABLE), Durations.fromMillis(100),
        Durations.fromMillis(200), null);
    xdsClient.deliverLdsUpdate(
        Collections.singletonList(
            Route.forAction(
                RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
                RouteAction.forCluster(
                    cluster1,
                    Collections.emptyList(),
                    null,
                    retryPolicy,
                    false),
                ImmutableMap.of())));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    InternalConfigSelector configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    Result selectResult = configSelector.selectConfig(
        newPickSubchannelArgs(call1.methodDescriptor, new Metadata(), CallOptions.DEFAULT));
    Object config = selectResult.getConfig();

    // Purely validating the data (io.grpc.internal.RetryPolicy).
    // However, there's no public accessor methods the data object.
    assertThat(config.getClass().getName())
        .isEqualTo("io.grpc.internal.ManagedChannelServiceConfig");
    assertThat(config.toString()).contains(
        MoreObjects.toStringHelper("RetryPolicy")
            .add("maxAttempts", 4)
            .add("initialBackoffNanos", TimeUnit.MILLISECONDS.toNanos(100))
            .add("maxBackoffNanos", TimeUnit.MILLISECONDS.toNanos(200))
            .add("backoffMultiplier", 2D)
            .add("perAttemptRecvTimeoutNanos", null)
            .add("retryableStatusCodes", ImmutableList.of(Code.UNAVAILABLE))
            .toString());
  }

  @Test
  public void resolved_simpleCallSucceeds() {
    InternalConfigSelector configSelector = resolveToClusters();
    assertCallSelectClusterResult(call1, configSelector, cluster1, 15.0);
    testCall.deliverResponseHeaders();
    verifyNoMoreInteractions(mockListener);
  }

  @Test
  public void resolved_configReused() {
    InternalConfigSelector selector = resolveToClusters();
    Result first = selector.selectConfig(
        newPickSubchannelArgs(call1.methodDescriptor, new Metadata(), CallOptions.DEFAULT));
    Result second = selector.selectConfig(
        newPickSubchannelArgs(call1.methodDescriptor, new Metadata(), CallOptions.DEFAULT));
    assertThat(first.getStatus().isOk()).isTrue();
    assertThat(second.getStatus().isOk()).isTrue();
    assertThat(second.getConfig()).isSameInstanceAs(first.getConfig());
  }

  @Test
  public void resolved_simpleCallFailedToRoute_noMatchingRoute() {
    InternalConfigSelector configSelector = resolveToClusters();
    CallInfo call = new CallInfo("FooService", "barMethod");
    Result selectResult = configSelector.selectConfig(
        newPickSubchannelArgs(call.methodDescriptor, new Metadata(), CallOptions.DEFAULT));
    Status status = selectResult.getStatus();
    assertThat(status.isOk()).isFalse();
    assertThat(status.getCode()).isEqualTo(Code.UNAVAILABLE);
    assertThat(status.getDescription()).isEqualTo("Could not find xDS route matching RPC");
    verifyNoMoreInteractions(mockListener);
  }

  @SuppressWarnings("unchecked")
  @Test
  public void resolved_simpleCallFailedToRoute_routeWithNonForwardingAction() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(
        Arrays.asList(
            Route.forNonForwardingAction(
                RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
                ImmutableMap.of()),
            Route.forAction(
                RouteMatch.withPathExactOnly(call2.getFullMethodNameForPath()),
                RouteAction.forCluster(cluster2, Collections.emptyList(),
                    TimeUnit.SECONDS.toNanos(15L), null, false),
                ImmutableMap.of())));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    assertThat(result.getAddressesOrError().getValue()).isEmpty();
    assertServiceConfigForLoadBalancingConfig(
        Collections.singletonList(cluster2),
        (Map<String, ?>) result.getServiceConfig().getConfig());
    assertThat(result.getAttributes().get(XdsAttributes.XDS_CLIENT)).isNotNull();
    assertThat(result.getAttributes().get(XdsAttributes.CALL_COUNTER_PROVIDER)).isNotNull();
    InternalConfigSelector configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    // Simulates making a call1 RPC.
    Result selectResult = configSelector.selectConfig(
        newPickSubchannelArgs(call1.methodDescriptor, new Metadata(), CallOptions.DEFAULT));
    Status status = selectResult.getStatus();
    assertThat(status.isOk()).isFalse();
    assertThat(status.getCode()).isEqualTo(Code.UNAVAILABLE);
    assertThat(status.getDescription())
        .isEqualTo("Could not route RPC to Route with non-forwarding action");
    verifyNoMoreInteractions(mockListener);
  }

  @Test
  public void resolved_rpcHashingByHeader_withoutSubstitution() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(
        Collections.singletonList(
            Route.forAction(
                RouteMatch.withPathExactOnly(
                    "/" + TestMethodDescriptors.voidMethod().getFullMethodName()),
                RouteAction.forCluster(
                    cluster1,
                    Collections.singletonList(
                        HashPolicy.forHeader(false, "custom-key", null, null)),
                    null,
                    null,
                    false),
                ImmutableMap.of())));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    InternalConfigSelector configSelector =
        resolutionResultCaptor.getValue().getAttributes().get(InternalConfigSelector.KEY);

    // First call, with header "custom-key": "custom-value".
    startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        ImmutableMap.of("custom-key", "custom-value"), CallOptions.DEFAULT);
    long hash1 = testCall.callOptions.getOption(XdsNameResolver.RPC_HASH_KEY);

    // Second call, with header "custom-key": "custom-val".
    startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        ImmutableMap.of("custom-key", "custom-val"),
        CallOptions.DEFAULT);
    long hash2 = testCall.callOptions.getOption(XdsNameResolver.RPC_HASH_KEY);

    assertThat(hash2).isNotEqualTo(hash1);
  }

  @Test
  public void resolved_rpcHashingByHeader_withSubstitution() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(
        Collections.singletonList(
            Route.forAction(
                RouteMatch.withPathExactOnly(
                    "/" + TestMethodDescriptors.voidMethod().getFullMethodName()),
                RouteAction.forCluster(
                    cluster1,
                    Collections.singletonList(
                        HashPolicy.forHeader(false, "custom-key", Pattern.compile("value"),
                            "val")),
                    null,
                    null,
                    false),
                ImmutableMap.of())));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    InternalConfigSelector configSelector =
        resolutionResultCaptor.getValue().getAttributes().get(InternalConfigSelector.KEY);

    // First call, with header "custom-key": "custom-value".
    startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        ImmutableMap.of("custom-key", "custom-value"), CallOptions.DEFAULT);
    long hash1 = testCall.callOptions.getOption(XdsNameResolver.RPC_HASH_KEY);

    // Second call, with header "custom-key": "custom-val", "another-key": "another-value".
    startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        ImmutableMap.of("custom-key", "custom-val", "another-key", "another-value"),
        CallOptions.DEFAULT);
    long hash2 = testCall.callOptions.getOption(XdsNameResolver.RPC_HASH_KEY);

    // Third call, with header "custom-key": "value".
    startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        ImmutableMap.of("custom-key", "value"), CallOptions.DEFAULT);
    long hash3 = testCall.callOptions.getOption(XdsNameResolver.RPC_HASH_KEY);

    assertThat(hash2).isEqualTo(hash1);
    assertThat(hash3).isNotEqualTo(hash1);
  }

  @Test
  public void resolved_rpcHashingByChannelId() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(
        Collections.singletonList(
            Route.forAction(
                RouteMatch.withPathExactOnly(
                    "/" + TestMethodDescriptors.voidMethod().getFullMethodName()),
                RouteAction.forCluster(
                    cluster1,
                    Collections.singletonList(HashPolicy.forChannelId(false)),
                    null,
                    null,
                    false),
                ImmutableMap.of())));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    InternalConfigSelector configSelector =
        resolutionResultCaptor.getValue().getAttributes().get(InternalConfigSelector.KEY);

    // First call, with header "custom-key": "value1".
    startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        ImmutableMap.of("custom-key", "value1"),
        CallOptions.DEFAULT);
    long hash1 = testCall.callOptions.getOption(XdsNameResolver.RPC_HASH_KEY);

    // Second call, with no custom header.
    startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        Collections.emptyMap(),
        CallOptions.DEFAULT);
    long hash2 = testCall.callOptions.getOption(XdsNameResolver.RPC_HASH_KEY);

    // A different resolver/Channel.
    resolver.shutdown();
    reset(mockListener);
    when(mockListener.onResult2(any())).thenReturn(Status.OK);
    when(mockRandom.nextLong()).thenReturn(123L);
    resolver = new XdsNameResolver(targetUri, null, AUTHORITY, null, serviceConfigParser,
        syncContext, scheduler,
        xdsClientPoolFactory, mockRandom, FilterRegistry.getDefaultRegistry(), rawBootstrap,
        metricRecorder, nameResolverArgs);
    resolver.start(mockListener);
    xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(
        Collections.singletonList(
            Route.forAction(
                RouteMatch.withPathExactOnly(
                    "/" + TestMethodDescriptors.voidMethod().getFullMethodName()),
                RouteAction.forCluster(
                    cluster1,
                    Collections.singletonList(HashPolicy.forChannelId(false)),
                    null,
                    null,
                    false),
                ImmutableMap.of())));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    configSelector = resolutionResultCaptor.getValue().getAttributes().get(
        InternalConfigSelector.KEY);

    // Third call, with no custom header.
    startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        Collections.emptyMap(),
        CallOptions.DEFAULT);
    long hash3 = testCall.callOptions.getOption(XdsNameResolver.RPC_HASH_KEY);

    assertThat(hash2).isEqualTo(hash1);
    assertThat(hash3).isNotEqualTo(hash1);
  }

  @Test
  public void resolved_routeActionHasAutoHostRewrite_emitsCallOptionForTheSame() {
    resolver = new XdsNameResolver(targetUri, null, AUTHORITY, null, serviceConfigParser,
        syncContext, scheduler, xdsClientPoolFactory, mockRandom,
        FilterRegistry.getDefaultRegistry(), rawBootstrap, metricRecorder, nameResolverArgs);
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(
        Collections.singletonList(
            Route.forAction(
                RouteMatch.withPathExactOnly(
                    "/" + TestMethodDescriptors.voidMethod().getFullMethodName()),
                RouteAction.forCluster(
                    cluster1,
                    Collections.singletonList(
                        HashPolicy.forHeader(false, "custom-key", null, null)),
                    null,
                    null,
                    true),
                ImmutableMap.of())));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    InternalConfigSelector configSelector =
        resolutionResultCaptor.getValue().getAttributes().get(InternalConfigSelector.KEY);

    // First call, with header "custom-key": "custom-value".
    startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        ImmutableMap.of("custom-key", "custom-value"), CallOptions.DEFAULT);

    assertThat(testCall.callOptions.getOption(XdsNameResolver.AUTO_HOST_REWRITE_KEY)).isTrue();
  }

  @Test
  public void resolved_routeActionNoAutoHostRewrite_doesntEmitCallOptionForTheSame() {
    resolver = new XdsNameResolver(targetUri, null, AUTHORITY, null, serviceConfigParser,
        syncContext, scheduler, xdsClientPoolFactory, mockRandom,
        FilterRegistry.getDefaultRegistry(), rawBootstrap, metricRecorder, nameResolverArgs);
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(
        Collections.singletonList(
            Route.forAction(
                RouteMatch.withPathExactOnly(
                    "/" + TestMethodDescriptors.voidMethod().getFullMethodName()),
                RouteAction.forCluster(
                    cluster1,
                    Collections.singletonList(
                        HashPolicy.forHeader(false, "custom-key", null, null)),
                    null,
                    null,
                    false),
                ImmutableMap.of())));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    InternalConfigSelector configSelector =
        resolutionResultCaptor.getValue().getAttributes().get(InternalConfigSelector.KEY);

    // First call, with header "custom-key": "custom-value".
    startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        ImmutableMap.of("custom-key", "custom-value"), CallOptions.DEFAULT);

    assertThat(testCall.callOptions.getOption(XdsNameResolver.AUTO_HOST_REWRITE_KEY)).isNull();
  }

  @SuppressWarnings("unchecked")
  @Test
  public void resolved_resourceUpdateAfterCallStarted() {
    InternalConfigSelector configSelector = resolveToClusters();
    assertCallSelectClusterResult(call1, configSelector, cluster1, 15.0);
    TestCall<?, ?> firstCall = testCall;

    reset(mockListener);
    when(mockListener.onResult2(any())).thenReturn(Status.OK);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(
        Arrays.asList(
            Route.forAction(
                RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
                RouteAction.forCluster(
                    "another-cluster", Collections.emptyList(),
                    TimeUnit.SECONDS.toNanos(20L), null, false),
                ImmutableMap.of()),
            Route.forAction(
                RouteMatch.withPathExactOnly(call2.getFullMethodNameForPath()),
                RouteAction.forCluster(
                    cluster2, Collections.emptyList(), TimeUnit.SECONDS.toNanos(15L),
                    null, false),
                ImmutableMap.of())));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    // Updated service config still contains cluster1 while it is removed resource. New calls no
    // longer routed to cluster1.
    assertServiceConfigForLoadBalancingConfig(
        Arrays.asList(cluster1, cluster2, "another-cluster"),
        (Map<String, ?>) result.getServiceConfig().getConfig());
    assertThat(result.getAttributes().get(InternalConfigSelector.KEY))
        .isSameInstanceAs(configSelector);
    assertCallSelectClusterResult(call1, configSelector, "another-cluster", 20.0);

    firstCall.deliverErrorStatus();  // completes previous call
    // Two updates: one for XdsNameResolver releasing the cluster, and another for
    // XdsDependencyManager updating the XdsConfig
    verify(mockListener, times(3)).onResult2(resolutionResultCaptor.capture());
    result = resolutionResultCaptor.getValue();
    assertServiceConfigForLoadBalancingConfig(
        Arrays.asList(cluster2, "another-cluster"),
        (Map<String, ?>) result.getServiceConfig().getConfig());
    verifyNoMoreInteractions(mockListener);
  }

  @SuppressWarnings("unchecked")
  @Test
  public void resolved_resourceUpdatedBeforeCallStarted() {
    InternalConfigSelector configSelector = resolveToClusters();
    reset(mockListener);
    when(mockListener.onResult2(any())).thenReturn(Status.OK);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(
        Arrays.asList(
            Route.forAction(
                RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
                RouteAction.forCluster(
                    "another-cluster", Collections.emptyList(),
                    TimeUnit.SECONDS.toNanos(20L), null, false),
                ImmutableMap.of()),
            Route.forAction(
                RouteMatch.withPathExactOnly(call2.getFullMethodNameForPath()),
                RouteAction.forCluster(
                    cluster2, Collections.emptyList(), TimeUnit.SECONDS.toNanos(15L),
                    null, false),
                ImmutableMap.of())));
    // Two consecutive service config updates: one for removing clcuster1,
    // one for adding "another=cluster".
    verify(mockListener, times(3)).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    assertServiceConfigForLoadBalancingConfig(
        Arrays.asList(cluster2, "another-cluster"),
        (Map<String, ?>) result.getServiceConfig().getConfig());
    assertThat(result.getAttributes().get(InternalConfigSelector.KEY))
        .isSameInstanceAs(configSelector);
    assertCallSelectClusterResult(call1, configSelector, "another-cluster", 20.0);

    verifyNoMoreInteractions(mockListener);
  }

  @SuppressWarnings("unchecked")
  @Test
  public void resolved_raceBetweenCallAndRepeatedResourceUpdate() {
    InternalConfigSelector configSelector = resolveToClusters();
    assertCallSelectClusterResult(call1, configSelector, cluster1, 15.0);

    reset(mockListener);
    when(mockListener.onResult2(any())).thenReturn(Status.OK);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(
        Arrays.asList(
            Route.forAction(
                RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
                RouteAction.forCluster(
                    "another-cluster", Collections.emptyList(),
                    TimeUnit.SECONDS.toNanos(20L), null, false),
                ImmutableMap.of()),
            Route.forAction(
                RouteMatch.withPathExactOnly(call2.getFullMethodNameForPath()),
                RouteAction.forCluster(
                    cluster2, Collections.emptyList(),
                    TimeUnit.SECONDS.toNanos(15L), null, false),
                ImmutableMap.of())));

    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    assertServiceConfigForLoadBalancingConfig(
        Arrays.asList(cluster1, cluster2, "another-cluster"),
        (Map<String, ?>) result.getServiceConfig().getConfig());

    xdsClient.deliverLdsUpdate(
        Arrays.asList(
            Route.forAction(
                RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
                RouteAction.forCluster(
                    "another-cluster", Collections.emptyList(),
                    TimeUnit.SECONDS.toNanos(15L), null, false),
                ImmutableMap.of()),
            Route.forAction(
                RouteMatch.withPathExactOnly(call2.getFullMethodNameForPath()),
                RouteAction.forCluster(
                    cluster2, Collections.emptyList(),
                    TimeUnit.SECONDS.toNanos(15L), null, false),
                ImmutableMap.of())));
    verify(mockListener, times(2)).onResult2(resolutionResultCaptor.capture());
    assertCallSelectClusterResult(call1, configSelector, "another-cluster", 15.0);
  }

  @Test
  public void resolved_raceBetweenClusterReleasedAndResourceUpdateAddBackAgain() {
    InternalConfigSelector configSelector = resolveToClusters();
    assertCallSelectClusterResult(call1, configSelector, cluster1, 15.0);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(
        Collections.singletonList(
            Route.forAction(
                RouteMatch.withPathExactOnly(call2.getFullMethodNameForPath()),
                RouteAction.forCluster(
                    cluster2, Collections.emptyList(), TimeUnit.SECONDS.toNanos(15L),
                    null, false),
                ImmutableMap.of())));
    xdsClient.deliverLdsUpdate(
        Arrays.asList(
            Route.forAction(
                RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
                RouteAction.forCluster(
                    cluster1, Collections.emptyList(), TimeUnit.SECONDS.toNanos(15L),
                    null, false),
                ImmutableMap.of()),
            Route.forAction(
                RouteMatch.withPathExactOnly(call2.getFullMethodNameForPath()),
                RouteAction.forCluster(
                    cluster2, Collections.emptyList(), TimeUnit.SECONDS.toNanos(15L),
                    null, false),
                ImmutableMap.of())));
    testCall.deliverErrorStatus();
    verify(mockListener, times(3)).onResult2(resolutionResultCaptor.capture());
    assertServiceConfigForLoadBalancingConfig(
        Arrays.asList(cluster1, cluster2), resolutionResultCaptor.getAllValues().get(1));
    assertServiceConfigForLoadBalancingConfig(
        Arrays.asList(cluster1, cluster2), resolutionResultCaptor.getAllValues().get(2));
    assertServiceConfigForLoadBalancingConfig(
        Arrays.asList(cluster1, cluster2), resolutionResultCaptor.getAllValues().get(3));
  }

  @SuppressWarnings("unchecked")
  @Test
  public void resolved_simpleCallSucceeds_routeToWeightedCluster() {
    when(mockRandom.nextInt(anyInt())).thenReturn(90, 10);
    when(mockRandom.nextLong(anyLong())).thenReturn(90L, 10L);
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(
        Collections.singletonList(
            Route.forAction(
                RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
                RouteAction.forWeightedClusters(
                    Arrays.asList(
                        ClusterWeight.create(cluster1, 20, ImmutableMap.of()),
                        ClusterWeight.create(
                            cluster2, 80, ImmutableMap.of())),
                    Collections.emptyList(),
                    TimeUnit.SECONDS.toNanos(20L),
                    null, false),
                ImmutableMap.of())));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    assertThat(result.getAddressesOrError().getValue()).isEmpty();
    assertServiceConfigForLoadBalancingConfig(
        Arrays.asList(cluster1, cluster2), (Map<String, ?>) result.getServiceConfig().getConfig());
    assertThat(result.getAttributes().get(XdsAttributes.XDS_CLIENT)).isNotNull();
    InternalConfigSelector configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    assertCallSelectClusterResult(call1, configSelector, cluster2, 20.0);
    assertCallSelectClusterResult(call1, configSelector, cluster1, 20.0);
  }

  /** Creates and delivers both CDS and EDS updates for the given clusters. */
  private static void createAndDeliverClusterUpdates(
      FakeXdsClient xdsClient, String... clusterNames) {
    for (String clusterName : clusterNames) {
      CdsUpdate.Builder forEds = CdsUpdate
          .forEds(clusterName, clusterName, null, null, null, null, false, null)
              .lbPolicyConfigJsonForTesting(ImmutableMap.of("round_robin", ImmutableMap.of()));
      xdsClient.deliverCdsUpdate(clusterName, forEds.build());
      EdsUpdate edsUpdate = new EdsUpdate(clusterName,
          XdsTestUtils.createMinimalLbEndpointsMap("127.0.0.3"), Collections.emptyList());
      xdsClient.deliverEdsUpdate(clusterName, edsUpdate);
    }
  }

  @Test
  public void resolved_simpleCallSucceeds_routeToRls() {
    when(mockRandom.nextInt(anyInt())).thenReturn(90, 10);
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(
        Collections.singletonList(
            Route.forAction(
                RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
                RouteAction.forClusterSpecifierPlugin(
                    NamedPluginConfig.create(
                        "rls-plugin-foo",
                        RlsPluginConfig.create(
                            ImmutableMap.of("lookupService", "rls-cbt.googleapis.com"))),
                    Collections.emptyList(),
                    TimeUnit.SECONDS.toNanos(20L),
                    null, false),
                ImmutableMap.of())));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    assertThat(result.getAddressesOrError().getValue()).isEmpty();
    @SuppressWarnings("unchecked")
    Map<String, ?> resultServiceConfig = (Map<String, ?>) result.getServiceConfig().getConfig();
    List<Map<String, ?>> rawLbConfigs =
        JsonUtil.getListOfObjects(resultServiceConfig, "loadBalancingConfig");
    Map<String, ?> lbConfig = Iterables.getOnlyElement(rawLbConfigs);
    assertThat(lbConfig.keySet()).containsExactly("cluster_manager_experimental");
    Map<String, ?> clusterManagerLbConfig =
        JsonUtil.getObject(lbConfig, "cluster_manager_experimental");
    Map<String, ?> expectedRlsLbConfig = ImmutableMap.of(
        "routeLookupConfig",
        ImmutableMap.of("lookupService", "rls-cbt.googleapis.com"),
        "childPolicy",
        ImmutableList.of(ImmutableMap.of("cds_experimental", ImmutableMap.of("is_dynamic", true))),
        "childPolicyConfigTargetFieldName",
        "cluster");
    Map<String, ?> expectedClusterManagerLbConfig = ImmutableMap.of(
        "childPolicy",
        ImmutableMap.of(
            "cluster_specifier_plugin:rls-plugin-foo",
            ImmutableMap.of(
                "lbPolicy",
                ImmutableList.of(ImmutableMap.of("rls_experimental", expectedRlsLbConfig)))));
    assertThat(clusterManagerLbConfig).isEqualTo(expectedClusterManagerLbConfig);

    assertThat(result.getAttributes().get(XdsAttributes.XDS_CLIENT)).isNotNull();
    InternalConfigSelector configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    assertCallSelectRlsPluginResult(
        call1, configSelector, "rls-plugin-foo", 20.0);

    // config changed
    xdsClient.deliverLdsUpdate(
        Collections.singletonList(
            Route.forAction(
                RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
                RouteAction.forClusterSpecifierPlugin(
                    NamedPluginConfig.create(
                        "rls-plugin-foo",
                        RlsPluginConfig.create(
                            // changed
                            ImmutableMap.of("lookupService", "rls-cbt-2.googleapis.com"))),
                    Collections.emptyList(),
                    // changed
                    TimeUnit.SECONDS.toNanos(30L),
                    null, false),
                ImmutableMap.of())));
    verify(mockListener, times(2)).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result2 = resolutionResultCaptor.getValue();
    @SuppressWarnings("unchecked")
    Map<String, ?> resultServiceConfig2 = (Map<String, ?>) result2.getServiceConfig().getConfig();
    List<Map<String, ?>> rawLbConfigs2 =
        JsonUtil.getListOfObjects(resultServiceConfig2, "loadBalancingConfig");
    Map<String, ?> lbConfig2 = Iterables.getOnlyElement(rawLbConfigs2);
    assertThat(lbConfig2.keySet()).containsExactly("cluster_manager_experimental");
    Map<String, ?> clusterManagerLbConfig2 =
        JsonUtil.getObject(lbConfig2, "cluster_manager_experimental");
    Map<String, ?> expectedRlsLbConfig2 = ImmutableMap.of(
        "routeLookupConfig",
        ImmutableMap.of("lookupService", "rls-cbt-2.googleapis.com"),
        "childPolicy",
        ImmutableList.of(ImmutableMap.of("cds_experimental", ImmutableMap.of("is_dynamic", true))),
        "childPolicyConfigTargetFieldName",
        "cluster");
    Map<String, ?> expectedClusterManagerLbConfig2 = ImmutableMap.of(
        "childPolicy",
        ImmutableMap.of(
            "cluster_specifier_plugin:rls-plugin-foo",
            ImmutableMap.of(
                "lbPolicy",
                ImmutableList.of(ImmutableMap.of("rls_experimental", expectedRlsLbConfig2)))));
    assertThat(clusterManagerLbConfig2).isEqualTo(expectedClusterManagerLbConfig2);

    InternalConfigSelector configSelector2 = result.getAttributes().get(InternalConfigSelector.KEY);
    assertCallSelectRlsPluginResult(
        call1, configSelector2, "rls-plugin-foo", 30.0);
  }

  // Begin filter state tests.

  /**
   * Verifies the lifecycle of HCM filter instances across LDS updates.
   *
   * <p>Filter instances:
   *   1. Must have one unique instance per HCM filter name.
   *   2. Must be reused when an LDS update with HCM contains a filter with the same name.
   *   3. Must be shutdown (closed) when an HCM in a LDS update doesn't a filter with the same name.
   */
  @Test
  public void filterState_survivesLds() {
    StatefulFilter.Provider statefulFilterProvider = filterStateTestSetupResolver();
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    VirtualHost vhost = filterStateTestVhost();

    // LDS 1.
    xdsClient.deliverLdsUpdateWithFilters(vhost, filterStateTestConfigs(STATEFUL_1, STATEFUL_2));
    createAndDeliverClusterUpdates(xdsClient, cluster1);
    assertClusterResolutionResult(call1, cluster1);
    ImmutableList<StatefulFilter> lds1Snapshot = statefulFilterProvider.getAllInstances();
    // Verify that StatefulFilter with different filter names result in different Filter instances.
    assertWithMessage("LDS 1: expected to create filter instances").that(lds1Snapshot).hasSize(2);
    // Naming: lds<LDS#>Filter<name#>
    StatefulFilter lds1Filter1 = lds1Snapshot.get(0);
    StatefulFilter lds1Filter2 = lds1Snapshot.get(1);
    assertThat(lds1Filter1).isNotSameInstanceAs(lds1Filter2);
    // Redundant check just in case StatefulFilter synchronization is broken.
    assertThat(lds1Filter1.idx).isEqualTo(0);
    assertThat(lds1Filter2.idx).isEqualTo(1);

    // LDS 2: filter configs with the same names.
    xdsClient.deliverLdsUpdateWithFilters(vhost, filterStateTestConfigs(STATEFUL_1, STATEFUL_2));
    assertClusterResolutionResult(call1, cluster1);
    ImmutableList<StatefulFilter> lds2Snapshot = statefulFilterProvider.getAllInstances();
    // Filter names hasn't changed, so expecting no new StatefulFilter instances.
    assertWithMessage("LDS 2: Expected Filter instances to be reused across LDS updates")
        .that(lds2Snapshot).isEqualTo(lds1Snapshot);

    // LDS 3: Filter "STATEFUL_2" removed.
    xdsClient.deliverLdsUpdateWithFilters(vhost, filterStateTestConfigs(STATEFUL_1));
    assertClusterResolutionResult(call1, cluster1);
    ImmutableList<StatefulFilter> lds3Snapshot = statefulFilterProvider.getAllInstances();
    // Again, no new StatefulFilter instances should be created.
    assertWithMessage("LDS 3: Expected Filter instances to be reused across LDS updates")
        .that(lds3Snapshot).isEqualTo(lds1Snapshot);
    // Verify the shutdown state.
    assertThat(lds1Filter1.isShutdown()).isFalse();
    assertWithMessage("LDS 3: Expected %s to be shut down", lds1Filter2)
        .that(lds1Filter2.isShutdown()).isTrue();

    // LDS 4: Filter "STATEFUL_2" added back.
    xdsClient.deliverLdsUpdateWithFilters(vhost, filterStateTestConfigs(STATEFUL_1, STATEFUL_2));
    assertClusterResolutionResult(call1, cluster1);
    ImmutableList<StatefulFilter> lds4Snapshot = statefulFilterProvider.getAllInstances();
    // Filter "STATEFUL_2" should be treated as any other new filter name in an LDS update:
    // a new instance should be created.
    assertWithMessage("LDS 4: Expected a new filter instance for %s", STATEFUL_2)
        .that(lds4Snapshot).hasSize(3);
    StatefulFilter lds4Filter2 = lds4Snapshot.get(2);
    assertThat(lds4Filter2.idx).isEqualTo(2);
    assertThat(lds4Filter2).isNotSameInstanceAs(lds1Filter2);
    assertThat(lds4Snapshot).containsAtLeastElementsIn(lds1Snapshot);
    // Verify the shutdown state.
    assertThat(lds1Filter1.isShutdown()).isFalse();
    assertThat(lds1Filter2.isShutdown()).isTrue();
    assertThat(lds4Filter2.isShutdown()).isFalse();
  }

  /**
   * Verifies the lifecycle of HCM filter instances across RDS updates.
   *
   * <p>Filter instances:
   *   1. Must have instantiated by the initial LDS/RDS.
   *   2. Must be reused by all subsequent RDS updates.
   *   3. Must be not shutdown (closed) by valid RDS updates.
   */
  @Test
  public void filterState_survivesRds() {
    StatefulFilter.Provider statefulFilterProvider = filterStateTestSetupResolver();
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();

    // LDS 1.
    xdsClient.deliverLdsUpdateForRdsNameWithFilters(RDS_RESOURCE_NAME,
        filterStateTestConfigs(STATEFUL_1, STATEFUL_2));
    // RDS 1.
    VirtualHost vhost1 = filterStateTestVhost();
    xdsClient.deliverRdsUpdate(RDS_RESOURCE_NAME, vhost1);
    createAndDeliverClusterUpdates(xdsClient, cluster1);
    assertClusterResolutionResult(call1, cluster1);
    // Initial RDS update should not generate Filter instances.
    ImmutableList<StatefulFilter> rds1Snapshot = statefulFilterProvider.getAllInstances();
    // Verify that StatefulFilter with different filter names result in different Filter instances.
    assertWithMessage("RDS 1: expected to create filter instances").that(rds1Snapshot).hasSize(2);
    // Naming: lds<LDS#>Filter<name#>
    StatefulFilter lds1Filter1 = rds1Snapshot.get(0);
    StatefulFilter lds1Filter2 = rds1Snapshot.get(1);
    assertThat(lds1Filter1).isNotSameInstanceAs(lds1Filter2);

    // RDS 2: exactly the same as RDS 1.
    xdsClient.deliverRdsUpdate(RDS_RESOURCE_NAME, vhost1);
    assertClusterResolutionResult(call1, cluster1);
    ImmutableList<StatefulFilter> rds2Snapshot = statefulFilterProvider.getAllInstances();
    // Neither should any subsequent RDS updates.
    assertWithMessage("RDS 2: Expected Filter instances to be reused across RDS route updates")
        .that(rds2Snapshot).isEqualTo(rds1Snapshot);

    // RDS 3: Contains a per-route override for STATEFUL_1.
    VirtualHost vhost3 = filterStateTestVhost(ImmutableMap.of(
        STATEFUL_1, new StatefulFilter.Config("RDS3")
    ));
    xdsClient.deliverRdsUpdate(RDS_RESOURCE_NAME, vhost3);
    assertClusterResolutionResult(call1, cluster1);
    ImmutableList<StatefulFilter> rds3Snapshot = statefulFilterProvider.getAllInstances();
    // As with any other Route update, typed_per_filter_config overrides should not result in
    // creating new filter instances.
    assertWithMessage("RDS 3: Expected Filter instances to be reused on per-route filter overrides")
        .that(rds3Snapshot).isEqualTo(rds1Snapshot);
  }

  /**
   * Verifies a special case where an existing filter is has a different typeUrl in a subsequent
   * LDS update.
   *
   * <p>Expectations:
   *   1. The old filter instance must be shutdown.
   *   2. A new filter instance must be created for the new filter with different typeUrl.
   */
  @Test
  public void filterState_specialCase_sameNameDifferentTypeUrl() {
    // Prepare filter registry with StatefulFilter of different typeUrl.
    StatefulFilter.Provider statefulFilterProvider = new StatefulFilter.Provider();
    String altTypeUrl = "type.googleapis.com/grpc.test.AltStatefulFilter";
    StatefulFilter.Provider altStatefulFilterProvider = new StatefulFilter.Provider(altTypeUrl);
    FilterRegistry filterRegistry = FilterRegistry.newRegistry()
        .register(statefulFilterProvider, altStatefulFilterProvider, ROUTER_FILTER_PROVIDER);
    resolver = new XdsNameResolver(targetUri, null, AUTHORITY, null, serviceConfigParser,
        syncContext, scheduler, xdsClientPoolFactory, mockRandom, filterRegistry, rawBootstrap,
        metricRecorder, nameResolverArgs);
    resolver.start(mockListener);

    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    VirtualHost vhost = filterStateTestVhost();

    // LDS 1.
    xdsClient.deliverLdsUpdateWithFilters(vhost, filterStateTestConfigs(STATEFUL_1, STATEFUL_2));
    createAndDeliverClusterUpdates(xdsClient, cluster1);
    assertClusterResolutionResult(call1, cluster1);
    ImmutableList<StatefulFilter> lds1Snapshot = statefulFilterProvider.getAllInstances();
    ImmutableList<StatefulFilter> lds1SnapshotAlt = altStatefulFilterProvider.getAllInstances();
    // Verify that StatefulFilter with different filter names result in different Filter instances.
    assertWithMessage("LDS 1: expected to create filter instances").that(lds1Snapshot).hasSize(2);
    // Naming: lds<LDS#>Filter<name#>
    StatefulFilter lds1Filter1 = lds1Snapshot.get(0);
    StatefulFilter lds1Filter2 = lds1Snapshot.get(1);
    assertThat(lds1Filter1).isNotSameInstanceAs(lds1Filter2);
    // Nothing in the alternative provider.
    assertThat(lds1SnapshotAlt).isEmpty();

    // LDS 2: Filter STATEFUL_2 present, but with a different typeUrl: altTypeUrl.
    ImmutableList<NamedFilterConfig> filterConfigs = ImmutableList.of(
        new NamedFilterConfig(STATEFUL_1, new StatefulFilter.Config(STATEFUL_1)),
        new NamedFilterConfig(STATEFUL_2, new StatefulFilter.Config(STATEFUL_2, altTypeUrl)),
        new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG)
    );
    xdsClient.deliverLdsUpdateWithFilters(vhost, filterConfigs);
    assertClusterResolutionResult(call1, cluster1);
    ImmutableList<StatefulFilter> lds2Snapshot = statefulFilterProvider.getAllInstances();
    ImmutableList<StatefulFilter> lds2SnapshotAlt = altStatefulFilterProvider.getAllInstances();
    // Filter "STATEFUL_2" has different typeUrl, and should be treated as a new filter.
    // No changes in the snapshot of normal stateful filters.
    assertWithMessage("LDS 2: expected a new filter instance of different type")
        .that(lds2Snapshot).isEqualTo(lds1Snapshot);
    // A new filter instance is created by altStatefulFilterProvider.
    assertWithMessage("LDS 2: expected a new filter instance for type %s", altTypeUrl)
        .that(lds2SnapshotAlt).hasSize(1);
    StatefulFilter lds2Filter2Alt = lds2SnapshotAlt.get(0);
    assertThat(lds2Filter2Alt).isNotSameInstanceAs(lds1Filter2);
    // Verify the shutdown state.
    assertThat(lds1Filter1.isShutdown()).isFalse();
    assertThat(lds1Filter2.isShutdown()).isTrue();
    assertThat(lds2Filter2Alt.isShutdown()).isFalse();
  }

  /**
   * Verifies that all filter instances are shutdown (closed) on LDS resource not found.
   */
  @Test
  public void filterState_shutdown_onLdsNotFound() {
    StatefulFilter.Provider statefulFilterProvider = filterStateTestSetupResolver();
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    VirtualHost vhost = filterStateTestVhost();

    // LDS 1.
    xdsClient.deliverLdsUpdateWithFilters(vhost, filterStateTestConfigs(STATEFUL_1, STATEFUL_2));
    createAndDeliverClusterUpdates(xdsClient, cluster1);
    assertClusterResolutionResult(call1, cluster1);
    ImmutableList<StatefulFilter> lds1Snapshot = statefulFilterProvider.getAllInstances();
    assertWithMessage("LDS 1: expected to create filter instances").that(lds1Snapshot).hasSize(2);
    // Naming: lds<LDS#>Filter<name#>
    StatefulFilter lds1Filter1 = lds1Snapshot.get(0);
    StatefulFilter lds1Filter2 = lds1Snapshot.get(1);

    // LDS 2: resource not found.
    reset(mockListener);
    when(mockListener.onResult2(any())).thenReturn(Status.OK);
    xdsClient.deliverLdsResourceNotFound();
    assertEmptyResolutionResult(expectedLdsResourceName);
    // Verify shutdown.
    assertThat(lds1Filter1.isShutdown()).isTrue();
    assertThat(lds1Filter2.isShutdown()).isTrue();
  }

  @Test
  public void filterState_noShutdown_onLdsDeletion() {
    StatefulFilter.Provider statefulFilterProvider = filterStateTestSetupResolver();
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    VirtualHost vhost = filterStateTestVhost();

    xdsClient.deliverLdsUpdateWithFilters(vhost, filterStateTestConfigs(STATEFUL_1, STATEFUL_2));
    createAndDeliverClusterUpdates(xdsClient, cluster1);
    assertClusterResolutionResult(call1, cluster1);
    ImmutableList<StatefulFilter> lds1Snapshot = statefulFilterProvider.getAllInstances();
    assertWithMessage("LDS 1: expected to create filter instances").that(lds1Snapshot).hasSize(2);
    StatefulFilter lds1Filter1 = lds1Snapshot.get(0);
    StatefulFilter lds1Filter2 = lds1Snapshot.get(1);

    // LDS 2: Deliver a resource deletion, which is now an ambient error.
    reset(mockListener);
    when(mockListener.onResult2(any())).thenReturn(Status.OK);
    xdsClient.deliverLdsResourceDeletion();

    // With an ambient error, no new resolution should happen.
    verify(mockListener, never()).onResult2(any());

    // Verify that the filters are NOT shut down.
    assertThat(lds1Filter1.isShutdown()).isFalse();
    assertThat(lds1Filter2.isShutdown()).isFalse();
  }

  /**
   * Verifies that all filter instances are shutdown (closed) on LDS ResourceWatcher shutdown.
   */
  @Test
  public void filterState_shutdown_onResolverShutdown() {
    StatefulFilter.Provider statefulFilterProvider = filterStateTestSetupResolver();
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    VirtualHost vhost = filterStateTestVhost();

    // LDS 1.
    xdsClient.deliverLdsUpdateWithFilters(vhost, filterStateTestConfigs(STATEFUL_1, STATEFUL_2));
    createAndDeliverClusterUpdates(xdsClient, cluster1);
    assertClusterResolutionResult(call1, cluster1);
    ImmutableList<StatefulFilter> lds1Snapshot = statefulFilterProvider.getAllInstances();
    assertWithMessage("LDS 1: expected to create filter instances").that(lds1Snapshot).hasSize(2);
    // Naming: lds<LDS#>Filter<name#>
    StatefulFilter lds1Filter1 = lds1Snapshot.get(0);
    StatefulFilter lds1Filter2 = lds1Snapshot.get(1);

    // Shutdown.
    resolver.shutdown();
    resolver = null;  // no need to shutdown again in the teardown.
    // Verify shutdown.
    assertThat(lds1Filter1.isShutdown()).isTrue();
    assertThat(lds1Filter2.isShutdown()).isTrue();
  }

  /**
   * Verifies that all filter instances are shutdown (closed) on RDS resource not found.
   */
  @Test
  public void filterState_shutdown_onRdsNotFound() {
    StatefulFilter.Provider statefulFilterProvider = filterStateTestSetupResolver();
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdateForRdsNameWithFilters(
        RDS_RESOURCE_NAME,
        filterStateTestConfigs(STATEFUL_1, STATEFUL_2));
    xdsClient.deliverRdsUpdate(
        RDS_RESOURCE_NAME,
        Collections.singletonList(filterStateTestVhost()));
    createAndDeliverClusterUpdates(xdsClient, cluster1);
    assertClusterResolutionResult(call1, cluster1);

    ImmutableList<StatefulFilter> rds1Snapshot = statefulFilterProvider.getAllInstances();
    assertWithMessage("RDS 1: Expected to create filter instances").that(rds1Snapshot).hasSize(2);
    StatefulFilter rds1Filter1 = rds1Snapshot.get(0);
    StatefulFilter rds1Filter2 = rds1Snapshot.get(1);
    assertThat(rds1Filter1.isShutdown()).isFalse();
    assertThat(rds1Filter2.isShutdown()).isFalse();

    reset(mockListener);
    when(mockListener.onResult2(any())).thenReturn(Status.OK);
    xdsClient.deliverRdsResourceNotFound(RDS_RESOURCE_NAME);

    assertEmptyResolutionResult(RDS_RESOURCE_NAME);
    assertThat(rds1Filter1.isShutdown()).isTrue();
    assertThat(rds1Filter2.isShutdown()).isTrue();
  }

  @Test
  public void filterState_noShutdown_onRdsAmbientError() {
    StatefulFilter.Provider statefulFilterProvider = filterStateTestSetupResolver();
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();

    // LDS 1.
    xdsClient.deliverLdsUpdateForRdsNameWithFilters(RDS_RESOURCE_NAME,
        filterStateTestConfigs(STATEFUL_1, STATEFUL_2));
    // RDS 1: Standard vhost with a route.
    xdsClient.deliverRdsUpdate(RDS_RESOURCE_NAME, filterStateTestVhost());
    createAndDeliverClusterUpdates(xdsClient, cluster1);
    assertClusterResolutionResult(call1, cluster1);
    ImmutableList<StatefulFilter> rds1Snapshot = statefulFilterProvider.getAllInstances();
    assertWithMessage("RDS 1: expected to create filter instances").that(rds1Snapshot).hasSize(2);
    // Naming: lds<LDS#>Filter<name#>
    StatefulFilter lds1Filter1 = rds1Snapshot.get(0);
    StatefulFilter lds1Filter2 = rds1Snapshot.get(1);

    // RDS 2: RDS_RESOURCE_NAME not found.
    reset(mockListener);
    when(mockListener.onResult2(any())).thenReturn(Status.OK);
    xdsClient.deliverRdsAmbientError(RDS_RESOURCE_NAME, Status.NOT_FOUND);
    verify(mockListener, never()).onResult2(any());
    assertThat(lds1Filter1.isShutdown()).isFalse();
    assertThat(lds1Filter2.isShutdown()).isFalse();
  }

  @Test
  public void filterState_siblingCompositesNestingSameNamedChild() {
    System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");
    try {
      StatefulFilter.Provider statefulProvider = filterStateTestSetupResolverWithComposite();
      FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();

      // Two top-level composites each nest a composite called "dup" that selects a different
      // grandchild.
      Any p1Proto = compositeAnyWrapping(executeOnMatch("dup",
          compositeAnyWrapping(executeStatefulChain("childA"))));
      Any p2Proto = compositeAnyWrapping(executeOnMatch("dup",
          compositeAnyWrapping(executeStatefulChain("childB"))));

      // The two "dup"s share one filter state key and so resolve to one instance. The composite
      // keeps no per-instance state, so each parent still builds its own matcher tree and both
      // grandchildren get created.
      xdsClient.deliverLdsUpdateWithFilters(filterStateTestVhost(), ImmutableList.of(
          new NamedFilterConfig("p1", parseComposite(p1Proto)),
          new NamedFilterConfig("p2", parseComposite(p2Proto)),
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG)));
      createAndDeliverClusterUpdates(xdsClient, cluster1);
      assertClusterResolutionResult(call1, cluster1);

      assertThat(statefulFilterNames(statefulProvider)).containsExactly("childA", "childB");
    } finally {
      System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
    }
  }

  /** Empty-named nested filters of one type share one instance, like C-core's gcp_authn. */
  @Test
  public void filterState_emptyNamedNestedFiltersShareInstance() {
    System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");
    try {
      StatefulFilter.Provider statefulProvider = filterStateTestSetupResolverWithComposite();
      FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();

      xdsClient.deliverLdsUpdateWithFilters(filterStateTestVhost(), ImmutableList.of(
          new NamedFilterConfig("p1", parseComposite(
              compositeAnyWrapping(executeStatefulChain("")))),
          new NamedFilterConfig("p2", parseComposite(
              compositeAnyWrapping(executeStatefulChain("")))),
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG)));
      createAndDeliverClusterUpdates(xdsClient, cluster1);
      assertClusterResolutionResult(call1, cluster1);

      assertThat(statefulFilterNames(statefulProvider)).containsExactly("");
    } finally {
      System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
    }
  }

  /**
   * A nested filter reachable only through an RDS override is created when the override arrives
   * and closed, once, when a later RDS drops it; nothing else is touched.
   */
  @Test
  public void filterState_nestedFilterOfRdsOverride_createdAndClosedWithIt() {
    System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");
    try {
      StatefulFilter.Provider statefulProvider = filterStateTestSetupResolverWithComposite();
      FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
      xdsClient.deliverLdsUpdateForRdsNameWithFilters(RDS_RESOURCE_NAME, ImmutableList.of(
          new NamedFilterConfig(STATEFUL_1, new StatefulFilter.Config(STATEFUL_1)),
          new NamedFilterConfig("c", parseComposite(
              compositeAnyWrapping(executeStatefulChain("a")))),
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG)));

      // RDS 1: two routes, no overrides.
      xdsClient.deliverRdsUpdate(
          RDS_RESOURCE_NAME, filterStateTestTwoRouteVhost(NO_FILTER_OVERRIDES));
      createAndDeliverClusterUpdates(xdsClient, cluster1);
      assertClusterResolutionResult(call1, cluster1);
      ImmutableList<StatefulFilter> rds1Snapshot = statefulProvider.getAllInstances();
      assertThat(statefulFilterNames(statefulProvider)).containsExactly(STATEFUL_1, "a");
      StatefulFilter topLevel = rds1Snapshot.get(0);
      StatefulFilter nestedA = rds1Snapshot.get(1);

      // RDS 2: the second route overrides "c" with a matcher that runs "x" instead.
      xdsClient.deliverRdsUpdate(RDS_RESOURCE_NAME, filterStateTestTwoRouteVhost(
          ImmutableMap.of("c", parseCompositeOverride(executeStatefulChain("x")))));
      assertClusterResolutionResult(call1, cluster1);
      assertThat(statefulFilterNames(statefulProvider)).containsExactly(STATEFUL_1, "a", "x");
      StatefulFilter nestedX = statefulProvider.getAllInstances().get(2);
      assertThat(topLevel.isShutdown()).isFalse();
      assertThat(nestedA.isShutdown()).isFalse();
      assertThat(nestedX.isShutdown()).isFalse();

      // RDS 3: the override is gone, so "x" is unreachable and must be closed. StatefulFilter
      // throws on a second close, so a double close would fail the update.
      xdsClient.deliverRdsUpdate(
          RDS_RESOURCE_NAME, filterStateTestTwoRouteVhost(NO_FILTER_OVERRIDES));
      assertClusterResolutionResult(call1, cluster1);
      assertThat(statefulProvider.getAllInstances()).hasSize(3);
      assertThat(topLevel.isShutdown()).isFalse();
      assertThat(nestedA.isShutdown()).isFalse();
      assertThat(nestedX.isShutdown()).isTrue();
    } finally {
      System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
    }
  }

  /**
   * Nested filters from matching vhost/route composite overrides are created and closed as those
   * overrides come and go, while a composite override attached to a non-composite top-level filter
   * is ignored.
   */
  @Test
  public void filterState_compositeOverrides_reconciledAndMismatchedTypeIgnored() {
    System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");
    try {
      StatefulFilter.Provider statefulProvider = filterStateTestSetupResolverWithComposite();
      FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
      xdsClient.deliverLdsUpdateForRdsNameWithFilters(RDS_RESOURCE_NAME, ImmutableList.of(
          new NamedFilterConfig(STATEFUL_1, new StatefulFilter.Config(STATEFUL_1)),
          new NamedFilterConfig("c", parseComposite(
              compositeAnyWrapping(executeStatefulChain("a")))),
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG)));

      Route baseRoute = Route.forAction(
          RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
          RouteAction.forCluster(cluster1, NO_HASH_POLICIES, null, null, false),
          ImmutableMap.of(
              STATEFUL_1, parseCompositeOverride(executeStatefulChain("ignored-type")),
              "not-in-hcm", parseCompositeOverride(executeStatefulChain("ignored-absent"))));

      // RDS 1: overrides under non-composite STATEFUL_1 or an absent top-level name are ignored.
      xdsClient.deliverRdsUpdate(RDS_RESOURCE_NAME, VirtualHost.create(
          "stateful-vhost", ImmutableList.of(expectedLdsResourceName),
          ImmutableList.of(baseRoute), NO_FILTER_OVERRIDES));
      createAndDeliverClusterUpdates(xdsClient, cluster1);
      assertClusterResolutionResult(call1, cluster1);
      assertThat(statefulFilterNames(statefulProvider)).containsExactly(STATEFUL_1, "a").inOrder();
      StatefulFilter nestedA = statefulProvider.getAllInstances().get(1);

      // RDS 2: vhost overrides "c" with "v", route overrides "c" with "r".
      Route routeOverridingC = Route.forAction(
          RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
          RouteAction.forCluster(cluster1, NO_HASH_POLICIES, null, null, false),
          ImmutableMap.of("c", parseCompositeOverride(executeStatefulChain("r"))));
      xdsClient.deliverRdsUpdate(RDS_RESOURCE_NAME, VirtualHost.create(
          "stateful-vhost", ImmutableList.of(expectedLdsResourceName),
          ImmutableList.of(routeOverridingC),
          ImmutableMap.of("c", parseCompositeOverride(executeStatefulChain("v")))));
      assertClusterResolutionResult(call1, cluster1);
      assertThat(statefulFilterNames(statefulProvider))
          .containsExactly(STATEFUL_1, "a", "v", "r").inOrder();
      StatefulFilter nestedV = statefulProvider.getAllInstances().get(2);
      StatefulFilter nestedR = statefulProvider.getAllInstances().get(3);
      assertThat(nestedA.isShutdown()).isFalse();
      assertThat(nestedV.isShutdown()).isFalse();
      assertThat(nestedR.isShutdown()).isFalse();

      // RDS 3: route override removed; "r" closes while "a" and "v" stay alive.
      xdsClient.deliverRdsUpdate(RDS_RESOURCE_NAME, VirtualHost.create(
          "stateful-vhost", ImmutableList.of(expectedLdsResourceName),
          ImmutableList.of(baseRoute),
          ImmutableMap.of("c", parseCompositeOverride(executeStatefulChain("v")))));
      assertClusterResolutionResult(call1, cluster1);
      assertThat(statefulFilterNames(statefulProvider))
          .containsExactly(STATEFUL_1, "a", "v", "r").inOrder();
      assertThat(nestedA.isShutdown()).isFalse();
      assertThat(nestedV.isShutdown()).isFalse();
      assertThat(nestedR.isShutdown()).isTrue();
    } finally {
      System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
    }
  }

  /**
   * A nested filter reachable only through a weighted cluster's override is created with it and
   * closed when the override is dropped.
   */
  @Test
  public void filterState_nestedFilterOfWeightedClusterOverride_createdAndClosedWithIt() {
    System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");
    try {
      StatefulFilter.Provider statefulProvider = filterStateTestSetupResolverWithComposite();
      FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
      ImmutableList<NamedFilterConfig> filterConfigs = ImmutableList.of(
          new NamedFilterConfig("c", parseComposite(
              compositeAnyWrapping(executeStatefulChain("a")))),
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG));

      // LDS 1: weighted cluster overrides "c" with a matcher that runs "x".
      xdsClient.deliverLdsUpdateWithFilters(filterStateTestWeightedClusterVhost(
          ImmutableMap.of("c", parseCompositeOverride(executeStatefulChain("x")))), filterConfigs);
      createAndDeliverClusterUpdates(xdsClient, cluster1);
      assertClusterResolutionResult(call1, cluster1);
      assertThat(statefulFilterNames(statefulProvider)).containsExactly("a", "x").inOrder();
      StatefulFilter nestedA = statefulProvider.getAllInstances().get(0);
      StatefulFilter nestedX = statefulProvider.getAllInstances().get(1);

      // LDS 2: the override is gone, so "x" is closed while "a" stays alive.
      xdsClient.deliverLdsUpdateWithFilters(
          filterStateTestWeightedClusterVhost(NO_FILTER_OVERRIDES), filterConfigs);
      assertClusterResolutionResult(call1, cluster1);
      assertThat(statefulFilterNames(statefulProvider)).containsExactly("a", "x").inOrder();
      assertThat(nestedA.isShutdown()).isFalse();
      assertThat(nestedX.isShutdown()).isTrue();
    } finally {
      System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
    }
  }

  /**
   * "g" is both a top-level filter and nested in "c": one instance, alive as long as either
   * reaches it. Here the top-level one goes first.
   */
  @Test
  public void filterState_nestedAndTopLevelSameName_topLevelRemovedFirst() {
    System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");
    try {
      StatefulFilter.Provider statefulProvider = filterStateTestSetupResolverWithComposite();
      FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
      NamedFilterConfig topLevelG = new NamedFilterConfig("g", new StatefulFilter.Config("g"));
      NamedFilterConfig nestingG = new NamedFilterConfig("c", parseComposite(
          compositeAnyWrapping(executeStatefulChain("g"))));
      NamedFilterConfig router =
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG);

      xdsClient.deliverLdsUpdateWithFilters(
          filterStateTestVhost(), ImmutableList.of(topLevelG, nestingG, router));
      createAndDeliverClusterUpdates(xdsClient, cluster1);
      assertClusterResolutionResult(call1, cluster1);
      assertThat(statefulFilterNames(statefulProvider)).containsExactly("g");
      StatefulFilter g = statefulProvider.getAllInstances().get(0);

      // LDS 2: the top-level "g" is gone, but "c" still reaches it.
      xdsClient.deliverLdsUpdateWithFilters(
          filterStateTestVhost(), ImmutableList.of(nestingG, router));
      assertClusterResolutionResult(call1, cluster1);
      assertThat(statefulFilterNames(statefulProvider)).containsExactly("g");
      assertThat(g.isShutdown()).isFalse();

      // LDS 3: nothing reaches "g" any more.
      xdsClient.deliverLdsUpdateWithFilters(filterStateTestVhost(), ImmutableList.of(router));
      assertClusterResolutionResult(call1, cluster1);
      assertThat(statefulFilterNames(statefulProvider)).containsExactly("g");
      assertThat(g.isShutdown()).isTrue();
    } finally {
      System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
    }
  }

  /** As above, with the nested "g" going first. */
  @Test
  public void filterState_nestedAndTopLevelSameName_nestedRemovedFirst() {
    System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");
    try {
      StatefulFilter.Provider statefulProvider = filterStateTestSetupResolverWithComposite();
      FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
      NamedFilterConfig topLevelG = new NamedFilterConfig("g", new StatefulFilter.Config("g"));
      NamedFilterConfig nestingG = new NamedFilterConfig("c", parseComposite(
          compositeAnyWrapping(executeStatefulChain("g"))));
      NamedFilterConfig router =
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG);

      xdsClient.deliverLdsUpdateWithFilters(
          filterStateTestVhost(), ImmutableList.of(topLevelG, nestingG, router));
      createAndDeliverClusterUpdates(xdsClient, cluster1);
      assertClusterResolutionResult(call1, cluster1);
      assertThat(statefulFilterNames(statefulProvider)).containsExactly("g");
      StatefulFilter g = statefulProvider.getAllInstances().get(0);

      // LDS 2: "c" is gone, but the top-level "g" remains.
      xdsClient.deliverLdsUpdateWithFilters(
          filterStateTestVhost(), ImmutableList.of(topLevelG, router));
      assertClusterResolutionResult(call1, cluster1);
      assertThat(statefulFilterNames(statefulProvider)).containsExactly("g");
      assertThat(g.isShutdown()).isFalse();

      // LDS 3: nothing reaches "g" any more.
      xdsClient.deliverLdsUpdateWithFilters(filterStateTestVhost(), ImmutableList.of(router));
      assertClusterResolutionResult(call1, cluster1);
      assertThat(statefulFilterNames(statefulProvider)).containsExactly("g");
      assertThat(g.isShutdown()).isTrue();
    } finally {
      System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
    }
  }

  /** Two nested filters with the same name but different types are two instances. */
  @Test
  public void filterState_nestedSameNameDifferentTypeUrl_twoInstances() {
    System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");
    try {
      String altTypeUrl = "type.googleapis.com/grpc.test.AltStatefulFilter";
      StatefulFilter.Provider altStatefulProvider = new StatefulFilter.Provider(altTypeUrl);
      StatefulFilter.Provider statefulProvider =
          filterStateTestSetupResolverWithComposite(altStatefulProvider);
      FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();

      xdsClient.deliverLdsUpdateWithFilters(filterStateTestVhost(), ImmutableList.of(
          new NamedFilterConfig("c", parseComposite(compositeAnyWrapping(executeChain(
              statefulTypedConfig("n", StatefulFilter.DEFAULT_TYPE_URL),
              statefulTypedConfig("n", altTypeUrl))))),
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG)));
      createAndDeliverClusterUpdates(xdsClient, cluster1);
      assertClusterResolutionResult(call1, cluster1);

      assertThat(statefulFilterNames(statefulProvider)).containsExactly("n");
      assertThat(statefulFilterNames(altStatefulProvider)).containsExactly("n");
    } finally {
      System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
    }
  }

  /** Renaming the composite does not disturb the nested instances it reaches. */
  @Test
  public void filterState_renamedComposite_keepsNestedInstances() {
    System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");
    try {
      StatefulFilter.Provider statefulProvider = filterStateTestSetupResolverWithComposite();
      FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
      CompositeFilter.CompositeFilterConfig nestingA =
          parseComposite(compositeAnyWrapping(executeStatefulChain("a")));

      xdsClient.deliverLdsUpdateWithFilters(filterStateTestVhost(), ImmutableList.of(
          new NamedFilterConfig("c", nestingA),
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG)));
      createAndDeliverClusterUpdates(xdsClient, cluster1);
      assertClusterResolutionResult(call1, cluster1);
      ImmutableList<StatefulFilter> lds1Snapshot = statefulProvider.getAllInstances();
      assertThat(statefulFilterNames(statefulProvider)).containsExactly("a");

      xdsClient.deliverLdsUpdateWithFilters(filterStateTestVhost(), ImmutableList.of(
          new NamedFilterConfig("c2", nestingA),
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG)));
      assertClusterResolutionResult(call1, cluster1);
      assertThat(statefulProvider.getAllInstances()).isEqualTo(lds1Snapshot);
      assertThat(lds1Snapshot.get(0).isShutdown()).isFalse();
    } finally {
      System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
    }
  }

  /** outer{inner{a,b}} -> outer{inner{a}}: b is closed, a is reused. */
  @Test
  public void filterState_nestedComposite_dropsOnlyUnreachedGrandchild() {
    System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");
    try {
      StatefulFilter.Provider statefulProvider = filterStateTestSetupResolverWithComposite();
      FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();

      xdsClient.deliverLdsUpdateWithFilters(filterStateTestVhost(), ImmutableList.of(
          new NamedFilterConfig("outer", parseComposite(compositeAnyWrapping(executeOnMatch(
              "inner", compositeAnyWrapping(executeStatefulChain("a", "b")))))),
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG)));
      createAndDeliverClusterUpdates(xdsClient, cluster1);
      assertClusterResolutionResult(call1, cluster1);
      ImmutableList<StatefulFilter> lds1Snapshot = statefulProvider.getAllInstances();
      assertThat(statefulFilterNames(statefulProvider)).containsExactly("a", "b");
      StatefulFilter nestedA = lds1Snapshot.get(0);
      StatefulFilter nestedB = lds1Snapshot.get(1);

      xdsClient.deliverLdsUpdateWithFilters(filterStateTestVhost(), ImmutableList.of(
          new NamedFilterConfig("outer", parseComposite(compositeAnyWrapping(executeOnMatch(
              "inner", compositeAnyWrapping(executeStatefulChain("a")))))),
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG)));
      assertClusterResolutionResult(call1, cluster1);
      assertThat(statefulProvider.getAllInstances()).isEqualTo(lds1Snapshot);
      assertThat(nestedA.isShutdown()).isFalse();
      assertThat(nestedB.isShutdown()).isTrue();
    } finally {
      System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
    }
  }

  /** An error update closes every instance, nested included; the next valid one recreates them. */
  @Test
  public void filterState_nestedFilters_shutdownOnLdsNotFoundAndRecreated() {
    System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");
    try {
      StatefulFilter.Provider statefulProvider = filterStateTestSetupResolverWithComposite();
      FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
      ImmutableList<NamedFilterConfig> filterConfigs = ImmutableList.of(
          new NamedFilterConfig(STATEFUL_1, new StatefulFilter.Config(STATEFUL_1)),
          new NamedFilterConfig("c", parseComposite(
              compositeAnyWrapping(executeStatefulChain("a")))),
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG));

      xdsClient.deliverLdsUpdateWithFilters(filterStateTestVhost(), filterConfigs);
      createAndDeliverClusterUpdates(xdsClient, cluster1);
      assertClusterResolutionResult(call1, cluster1);
      ImmutableList<StatefulFilter> lds1Snapshot = statefulProvider.getAllInstances();
      assertThat(statefulFilterNames(statefulProvider)).containsExactly(STATEFUL_1, "a");

      reset(mockListener);
      when(mockListener.onResult2(any())).thenReturn(Status.OK);
      xdsClient.deliverLdsResourceNotFound();
      assertEmptyResolutionResult(expectedLdsResourceName);
      assertThat(lds1Snapshot.get(0).isShutdown()).isTrue();
      assertThat(lds1Snapshot.get(1).isShutdown()).isTrue();

      xdsClient.deliverLdsUpdateWithFilters(filterStateTestVhost(), filterConfigs);
      createAndDeliverClusterUpdates(xdsClient, cluster1);
      assertClusterResolutionResult(call1, cluster1);
      ImmutableList<StatefulFilter> lds2Snapshot = statefulProvider.getAllInstances();
      assertThat(statefulFilterNames(statefulProvider))
          .containsExactly(STATEFUL_1, "a", STATEFUL_1, "a").inOrder();
      assertThat(lds2Snapshot.get(2).isShutdown()).isFalse();
      assertThat(lds2Snapshot.get(3).isShutdown()).isFalse();
    } finally {
      System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
    }
  }

  private StatefulFilter.Provider filterStateTestSetupResolverWithComposite(
      Filter.Provider... extraProviders) {
    StatefulFilter.Provider statefulProvider = new StatefulFilter.Provider();
    FilterRegistry filterRegistry = FilterRegistry.newRegistry();
    compositeProvider = new CompositeFilter.Provider(filterRegistry::get);
    filterRegistry.register(statefulProvider, compositeProvider, ROUTER_FILTER_PROVIDER)
        .register(extraProviders);
    resolver = new XdsNameResolver(targetUri, null, AUTHORITY, null, serviceConfigParser,
        syncContext, scheduler, xdsClientPoolFactory, mockRandom, filterRegistry, rawBootstrap,
        metricRecorder, nameResolverArgs);
    resolver.start(mockListener);
    return statefulProvider;
  }

  private static ImmutableList<String> statefulFilterNames(StatefulFilter.Provider provider) {
    ImmutableList.Builder<String> names = ImmutableList.builder();
    for (StatefulFilter f : provider.getAllInstances()) {
      names.add(f.name);
    }
    return names.build();
  }

  private CompositeFilter.CompositeFilterConfig parseComposite(Any compositeAny) {
    io.grpc.xds.ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
        compositeProvider.parseFilterConfig(compositeAny, compositeParseContext());
    assertThat(result.errorDetail).isNull();
    return result.config;
  }

  /** Parses an ExtensionWithMatcherPerRoute override whose matcher always runs {@code onMatch}. */
  private CompositeFilter.CompositeFilterConfig parseCompositeOverride(
      com.github.xds.type.matcher.v3.Matcher.OnMatch onMatch) {
    io.grpc.xds.ConfigOrError<CompositeFilter.CompositeFilterConfig> result =
        compositeProvider.parseFilterConfigOverride(
            Any.pack(ExtensionWithMatcherPerRoute.newBuilder()
                .setXdsMatcher(matcherFallingThroughTo(onMatch))
                .build()),
            compositeParseContext());
    assertThat(result.errorDetail).isNull();
    return result.config;
  }

  /** An ExecuteFilterAction running the named StatefulFilters as a filter_chain, in order. */
  private static com.github.xds.type.matcher.v3.Matcher.OnMatch executeStatefulChain(
      String... nestedNames) {
    io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig[] typedConfigs =
        new io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig[nestedNames.length];
    for (int i = 0; i < nestedNames.length; i++) {
      typedConfigs[i] = statefulTypedConfig(nestedNames[i], StatefulFilter.DEFAULT_TYPE_URL);
    }
    return executeChain(typedConfigs);
  }

  private static io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig statefulTypedConfig(
      String name, String typeUrl) {
    return io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig.newBuilder()
        .setName(name)
        .setTypedConfig(Any.newBuilder().setTypeUrl(typeUrl).build())
        .build();
  }

  /** An ExecuteFilterAction running {@code typedConfigs} as a filter_chain, in order. */
  private static com.github.xds.type.matcher.v3.Matcher.OnMatch executeChain(
      io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig... typedConfigs) {
    FilterChainConfiguration.Builder chain = FilterChainConfiguration.newBuilder();
    List<String> names = new ArrayList<>();
    for (io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig typedConfig : typedConfigs) {
      chain.addTypedConfig(typedConfig);
      names.add(typedConfig.getName());
    }
    return com.github.xds.type.matcher.v3.Matcher.OnMatch.newBuilder()
        .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
            .setName("action_" + String.join("_", names))
            .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                .setFilterChain(chain)
                .build()))
            .build())
        .build();
  }

  /** Wraps {@code childAny} in an ExecuteFilterAction reached through a matcher's on_no_match. */
  private static com.github.xds.type.matcher.v3.Matcher.OnMatch executeOnMatch(
      String childName, Any childAny) {
    return com.github.xds.type.matcher.v3.Matcher.OnMatch.newBuilder()
        .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
            .setName("action_" + childName)
            .setTypedConfig(Any.pack(ExecuteFilterAction.newBuilder()
                .setTypedConfig(io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig.newBuilder()
                    .setName(childName)
                    .setTypedConfig(childAny)
                    .build())
                .build()))
            .build())
        .build();
  }

  private static Any compositeAnyWrapping(
      com.github.xds.type.matcher.v3.Matcher.OnMatch onMatch) {
    return Any.pack(ExtensionWithMatcher.newBuilder()
        .setExtensionConfig(io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig.newBuilder()
            .setName("composite")
            .setTypedConfig(Any.pack(Composite.getDefaultInstance()))
            .build())
        .setXdsMatcher(matcherFallingThroughTo(onMatch))
        .build());
  }

  /**
   * A Matcher must have a matcher_list or matcher_tree (A106). This one's single field matcher
   * keys on a header no test sends, so {@code onNoMatch} is what always runs.
   */
  private static com.github.xds.type.matcher.v3.Matcher matcherFallingThroughTo(
      com.github.xds.type.matcher.v3.Matcher.OnMatch onNoMatch) {
    return com.github.xds.type.matcher.v3.Matcher.newBuilder()
        .setMatcherList(com.github.xds.type.matcher.v3.Matcher.MatcherList.newBuilder()
            .addMatchers(com.github.xds.type.matcher.v3.Matcher.MatcherList.FieldMatcher
                .newBuilder()
                .setPredicate(com.github.xds.type.matcher.v3.Matcher.MatcherList.Predicate
                    .newBuilder()
                    .setSinglePredicate(com.github.xds.type.matcher.v3.Matcher.MatcherList
                        .Predicate.SinglePredicate.newBuilder()
                        .setInput(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                            .setName("request_headers")
                            .setTypedConfig(Any.pack(HttpRequestHeaderMatchInput.newBuilder()
                                .setHeaderName("x-never-sent")
                                .build())))
                        .setValueMatch(com.github.xds.type.matcher.v3.StringMatcher.newBuilder()
                            .setExact("never"))))
                .setOnMatch(com.github.xds.type.matcher.v3.Matcher.OnMatch.newBuilder()
                    .setAction(com.github.xds.core.v3.TypedExtensionConfig.newBuilder()
                        .setName("skip_unused")
                        .setTypedConfig(Any.pack(SkipFilter.getDefaultInstance()))))))
        .setOnNoMatch(onNoMatch)
        .build();
  }

  private static Filter.FilterConfigParseContext compositeParseContext() {
    return Filter.FilterConfigParseContext.builder()
        .bootstrapInfo(BootstrapInfo.builder()
            .servers(Collections.singletonList(
                ServerInfo.create("test_target", Collections.emptyMap())))
            .node(Node.newBuilder().build())
            .build())
        .serverInfo(ServerInfo.create(
            "test_target", Collections.emptyMap(), false, true, false, false))
        .build();
  }

  private StatefulFilter.Provider filterStateTestSetupResolver() {
    return filterStateTestSetupResolver(false, false);
  }

  private StatefulFilter.Provider filterStateTestSetupResolver(
      boolean requiresRequestPayloadAccess, boolean requiresResponsePayloadAccess) {
    StatefulFilter.Provider statefulFilterProvider =
        new StatefulFilter.Provider(requiresRequestPayloadAccess, requiresResponsePayloadAccess);
    FilterRegistry filterRegistry = FilterRegistry.newRegistry()
        .register(statefulFilterProvider, ROUTER_FILTER_PROVIDER);
    resolver = new XdsNameResolver(targetUri, null, AUTHORITY, null, serviceConfigParser,
        syncContext, scheduler, xdsClientPoolFactory, mockRandom, filterRegistry, rawBootstrap,
        metricRecorder, nameResolverArgs);
    resolver.start(mockListener);
    return statefulFilterProvider;
  }

  private ImmutableList<NamedFilterConfig> filterStateTestConfigs(String... names) {
    ImmutableList.Builder<NamedFilterConfig> result = ImmutableList.builder();
    for (String name : names) {
      result.add(new NamedFilterConfig(name, new StatefulFilter.Config(name)));
    }
    result.add(new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG));
    return result.build();
  }

  private Route filterStateTestRoute(ImmutableMap<String, FilterConfig> perRouteOverrides) {
    // Standard basic route for filterState tests.
    return Route.forAction(
        RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
        RouteAction.forCluster(cluster1, NO_HASH_POLICIES, null, null, true),
        perRouteOverrides);
  }

  private VirtualHost filterStateTestVhost() {
    return filterStateTestVhost(NO_FILTER_OVERRIDES);
  }

  private VirtualHost filterStateTestVhost(ImmutableMap<String, FilterConfig> perRouteOverrides) {
    return VirtualHost.create(
        "stateful-vhost",
        ImmutableList.of(expectedLdsResourceName),
        ImmutableList.of(filterStateTestRoute(perRouteOverrides)),
        NO_FILTER_OVERRIDES);
  }

  /** A vhost routing call1 to cluster1 through a single weighted cluster carrying overrides. */
  private VirtualHost filterStateTestWeightedClusterVhost(
      ImmutableMap<String, FilterConfig> weightedClusterOverrides) {
    return VirtualHost.create(
        "stateful-vhost",
        ImmutableList.of(expectedLdsResourceName),
        ImmutableList.of(Route.forAction(
            RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
            RouteAction.forWeightedClusters(
                ImmutableList.of(ClusterWeight.create(cluster1, 100, weightedClusterOverrides)),
                NO_HASH_POLICIES, null, null, true),
            NO_FILTER_OVERRIDES)),
        NO_FILTER_OVERRIDES);
  }

  /** A vhost routing call1 with no overrides and call2 with {@code route2Overrides}. */
  private VirtualHost filterStateTestTwoRouteVhost(
      ImmutableMap<String, FilterConfig> route2Overrides) {
    return VirtualHost.create(
        "stateful-vhost",
        ImmutableList.of(expectedLdsResourceName),
        ImmutableList.of(
            filterStateTestRoute(NO_FILTER_OVERRIDES),
            Route.forAction(
                RouteMatch.withPathExactOnly(call2.getFullMethodNameForPath()),
                RouteAction.forCluster(cluster1, NO_HASH_POLICIES, null, null, true),
                route2Overrides)),
        NO_FILTER_OVERRIDES);
  }

  // End filter state tests.

  @SuppressWarnings("unchecked")
  private void assertEmptyResolutionResult(String resource) {
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    assertThat(result.getAddressesOrError().getValue()).isEmpty();
    assertThat((Map<String, ?>) result.getServiceConfig().getConfig()).isEmpty();
    InternalConfigSelector configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    Result configResult = configSelector.selectConfig(
        newPickSubchannelArgs(call1.methodDescriptor, new Metadata(), CallOptions.DEFAULT));
    assertThat(configResult.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(configResult.getStatus().getDescription()).contains(resource);
  }

  private void assertClusterResolutionResult(CallInfo call, String expectedCluster) {
    verify(mockListener, atLeast(1)).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    InternalConfigSelector configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    assertCallSelectClusterResult(call, configSelector, expectedCluster, null);
  }

  private void assertCallSelectClusterResult(
      CallInfo call, InternalConfigSelector configSelector, String expectedCluster,
      @Nullable Double expectedTimeoutSec) {
    Result result = configSelector.selectConfig(
        newPickSubchannelArgs(call.methodDescriptor, new Metadata(), CallOptions.DEFAULT));
    assertThat(result.getStatus().isOk()).isTrue();
    ClientInterceptor interceptor = result.getInterceptor();
    ClientCall<Void, Void> clientCall = interceptor.interceptCall(
        call.methodDescriptor, CallOptions.DEFAULT, channel);
    clientCall.start(new NoopClientCallListener<>(), new Metadata());
    assertThat(testCall.callOptions.getOption(XdsNameResolver.CLUSTER_SELECTION_KEY))
        .isEqualTo("cluster:" + expectedCluster);
    XdsConfig xdsConfig =
        testCall.callOptions.getOption(XdsNameResolver.XDS_CONFIG_CALL_OPTION_KEY);
    assertThat(xdsConfig).isNotNull();
    assertThat(xdsConfig.getClusters()).containsKey(expectedCluster); // Without "cluster:" prefix
    @SuppressWarnings("unchecked")
    Map<String, ?> config = (Map<String, ?>) result.getConfig();
    if (expectedTimeoutSec != null) {
      // Verify the raw service config contains a single method config for method with the
      // specified timeout.
      List<Map<String, ?>> rawMethodConfigs =
          JsonUtil.getListOfObjects(config, "methodConfig");
      Map<String, ?> methodConfig = Iterables.getOnlyElement(rawMethodConfigs);
      List<Map<String, ?>> methods = JsonUtil.getListOfObjects(methodConfig, "name");
      assertThat(Iterables.getOnlyElement(methods)).isEmpty();
      assertThat(JsonUtil.getString(methodConfig, "timeout")).isEqualTo(expectedTimeoutSec + "s");
    } else {
      assertThat(config).isEmpty();
    }
  }

  private void assertCallSelectRlsPluginResult(
      CallInfo call, InternalConfigSelector configSelector, String expectedPluginName,
      Double expectedTimeoutSec) {
    Result result = configSelector.selectConfig(
        newPickSubchannelArgs(call.methodDescriptor, new Metadata(), CallOptions.DEFAULT));
    assertThat(result.getStatus().isOk()).isTrue();
    ClientInterceptor interceptor = result.getInterceptor();
    ClientCall<Void, Void> clientCall = interceptor.interceptCall(
        call.methodDescriptor, CallOptions.DEFAULT, channel);
    clientCall.start(new NoopClientCallListener<>(), new Metadata());
    assertThat(testCall.callOptions.getOption(XdsNameResolver.CLUSTER_SELECTION_KEY))
        .isEqualTo("cluster_specifier_plugin:" + expectedPluginName);
    @SuppressWarnings("unchecked")
    Map<String, ?> config = (Map<String, ?>) result.getConfig();
    List<Map<String, ?>> rawMethodConfigs =
        JsonUtil.getListOfObjects(config, "methodConfig");
    Map<String, ?> methodConfig = Iterables.getOnlyElement(rawMethodConfigs);
    List<Map<String, ?>> methods = JsonUtil.getListOfObjects(methodConfig, "name");
    assertThat(Iterables.getOnlyElement(methods)).isEmpty();
    assertThat(JsonUtil.getString(methodConfig, "timeout")).isEqualTo(expectedTimeoutSec + "s");
  }

  @SuppressWarnings("unchecked")
  private InternalConfigSelector resolveToClusters() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdate(
        Arrays.asList(
            Route.forAction(
                RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
                RouteAction.forCluster(
                    cluster1, Collections.emptyList(), TimeUnit.SECONDS.toNanos(15L),
                    null, false),
                ImmutableMap.of()),
            Route.forAction(
                RouteMatch.withPathExactOnly(call2.getFullMethodNameForPath()),
                RouteAction.forCluster(
                    cluster2, Collections.emptyList(), TimeUnit.SECONDS.toNanos(15L),
                    null, false),
                ImmutableMap.of())));
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    assertThat(result.getAddressesOrError().getValue()).isEmpty();
    assertServiceConfigForLoadBalancingConfig(
        Arrays.asList(cluster1, cluster2), (Map<String, ?>) result.getServiceConfig().getConfig());
    assertThat(result.getAttributes().get(XdsAttributes.XDS_CLIENT)).isNotNull();
    assertThat(result.getAttributes().get(XdsAttributes.CALL_COUNTER_PROVIDER)).isNotNull();
    return result.getAttributes().get(InternalConfigSelector.KEY);
  }

  private static void assertServiceConfigForLoadBalancingConfig(
      List<String> clusters, ResolutionResult result) {
    @SuppressWarnings("unchecked")
    Map<String, ?> config = (Map<String, ?>) result.getServiceConfig().getConfig();
    assertServiceConfigForLoadBalancingConfig(clusters, config);
  }

  /**
   * Verifies the raw service config contains an xDS load balancing config for the given clusters.
   */
  private static void assertServiceConfigForLoadBalancingConfig(
      List<String> clusters, Map<String, ?> actualServiceConfig) {
    List<Map<String, ?>> rawLbConfigs =
        JsonUtil.getListOfObjects(actualServiceConfig, "loadBalancingConfig");
    Map<String, ?> lbConfig = Iterables.getOnlyElement(rawLbConfigs);
    assertThat(lbConfig.keySet()).containsExactly("cluster_manager_experimental");
    Map<String, ?> clusterManagerLbConfig =
        JsonUtil.getObject(lbConfig, "cluster_manager_experimental");
    Map<String, ?> clusterManagerChildLbPolicies =
        JsonUtil.getObject(clusterManagerLbConfig, "childPolicy");
    List<String> expectedChildLbClusterNames = new ArrayList<>(clusters.size());
    for (String cluster : clusters) {
      expectedChildLbClusterNames.add("cluster:" + cluster);
    }
    assertThat(clusterManagerChildLbPolicies.keySet())
        .containsExactlyElementsIn(expectedChildLbClusterNames);
    for (int i = 0; i < clusters.size(); i++) {
      Map<String, ?> childLbConfig =
          JsonUtil.getObject(clusterManagerChildLbPolicies, expectedChildLbClusterNames.get(i));
      assertThat(childLbConfig.keySet()).containsExactly("lbPolicy");
      List<Map<String, ?>> childLbConfigValues =
          JsonUtil.getListOfObjects(childLbConfig, "lbPolicy");
      Map<String, ?> cdsLbPolicy = Iterables.getOnlyElement(childLbConfigValues);
      assertThat(cdsLbPolicy.keySet()).containsExactly("cds_experimental");
      assertThat(JsonUtil.getObject(cdsLbPolicy, "cds_experimental"))
          .containsExactly("cluster", clusters.get(i));
    }
  }

  @Test
  public void generateServiceConfig_forClusterManagerLoadBalancingConfig() throws IOException {
    Route route1 = Route.forAction(
        RouteMatch.withPathExactOnly("HelloService/hi"),
        RouteAction.forCluster(
            "cluster-foo", Collections.emptyList(), TimeUnit.SECONDS.toNanos(15L), null, false),
        ImmutableMap.of());
    Route route2 = Route.forAction(
        RouteMatch.withPathExactOnly("HelloService/hello"),
        RouteAction.forWeightedClusters(
            ImmutableList.of(
                ClusterWeight.create("cluster-bar", 50, ImmutableMap.of()),
                ClusterWeight.create("cluster-baz", 50, ImmutableMap.of())),
            ImmutableList.of(),
            TimeUnit.SECONDS.toNanos(15L),
            null, false),
        ImmutableMap.of());
    Map<String, ?> rlsConfig = ImmutableMap.of("lookupService", "rls.bigtable.google.com");
    Route route3 = Route.forAction(
        RouteMatch.withPathExactOnly("HelloService/greetings"),
        RouteAction.forClusterSpecifierPlugin(
            NamedPluginConfig.create("plugin-foo", RlsPluginConfig.create(rlsConfig)),
            Collections.emptyList(),
            TimeUnit.SECONDS.toNanos(20L),
            null, false),
        ImmutableMap.of());

    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    xdsClient.deliverLdsUpdateForRdsName(RDS_RESOURCE_NAME);
    VirtualHost virtualHost =
        VirtualHost.create("virtualhost", Collections.singletonList(AUTHORITY),
            ImmutableList.of(route1, route2, route3),
            ImmutableMap.of());
    xdsClient.deliverRdsUpdate(RDS_RESOURCE_NAME, Collections.singletonList(virtualHost));
    createAndDeliverClusterUpdates(xdsClient, "cluster-foo", "cluster-bar", "cluster-baz");

    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    String expectedServiceConfigJson =
        "{\n"
            + "  \"loadBalancingConfig\": [{\n"
            + "    \"cluster_manager_experimental\": {\n"
            + "      \"childPolicy\": {\n"
            + "        \"cluster:cluster-foo\": {\n"
            + "          \"lbPolicy\": [{\n"
            + "            \"cds_experimental\": {\n"
            + "              \"cluster\": \"cluster-foo\"\n"
            + "            }\n"
            + "          }]\n"
            + "        },\n"
            + "        \"cluster:cluster-bar\": {\n"
            + "          \"lbPolicy\": [{\n"
            + "            \"cds_experimental\": {\n"
            + "              \"cluster\": \"cluster-bar\"\n"
            + "            }\n"
            + "          }]\n"
            + "        },\n"
            + "        \"cluster:cluster-baz\": {\n"
            + "          \"lbPolicy\": [{\n"
            + "            \"cds_experimental\": {\n"
            + "              \"cluster\": \"cluster-baz\"\n"
            + "            }\n"
            + "          }]\n"
            + "        },\n"
            + "        \"cluster_specifier_plugin:plugin-foo\": {\n"
            + "          \"lbPolicy\": [{\n"
            + "            \"rls_experimental\": {\n"
            + "              \"routeLookupConfig\": {\n"
            + "                \"lookupService\": \"rls.bigtable.google.com\"\n"
            + "              },\n"
            + "              \"childPolicy\": [\n"
            + "                {\"cds_experimental\": {\n"
            + "                  \"is_dynamic\": true\n"
            + "                }}\n"
            + "              ],\n"
            + "              \"childPolicyConfigTargetFieldName\": \"cluster\"\n"
            + "            }\n"
            + "          }]\n"
            + "        }\n"
            + "      }\n"
            + "    }\n"
            + "  }]\n"
            + "}";
    assertThat(resolutionResultCaptor.getValue().getServiceConfig().getConfig())
        .isEqualTo(JsonParser.parse(expectedServiceConfigJson));
  }

  @SuppressWarnings("unchecked")
  @Test
  public void generateServiceConfig_forPerMethodConfig() throws IOException {
    long timeoutNano = TimeUnit.SECONDS.toNanos(1L) + 1L; // 1.0000000001s
    RetryPolicy retryPolicy = RetryPolicy.create(
        4, ImmutableList.of(Code.UNAVAILABLE, Code.CANCELLED), Durations.fromMillis(100),
        Durations.fromMillis(200), null);
    RetryPolicy retryPolicyWithEmptyStatusCodes = RetryPolicy.create(
        4, ImmutableList.of(), Durations.fromMillis(100), Durations.fromMillis(200), null);

    // timeout only
    String expectedServiceConfigJson = "{\n"
        + "  \"methodConfig\": [{\n"
        + "    \"name\": [ {} ],\n"
        + "    \"timeout\": \"1.000000001s\"\n"
        + "  }]\n"
        + "}";
    Map<String, ?> expectedServiceConfig =
        (Map<String, ?>) JsonParser.parse(expectedServiceConfigJson);
    assertThat(XdsNameResolver.generateServiceConfigWithMethodConfig(timeoutNano, null))
        .isEqualTo(expectedServiceConfig);

    // timeout and retry with empty retriable status codes
    assertThat(XdsNameResolver.generateServiceConfigWithMethodConfig(
        timeoutNano, retryPolicyWithEmptyStatusCodes))
        .isEqualTo(expectedServiceConfig);

    // retry only
    expectedServiceConfigJson = "{\n"
        + "  \"methodConfig\": [{\n"
        + "    \"name\": [ {} ],\n"
        + "    \"retryPolicy\": {\n"
        + "      \"maxAttempts\" : 4,\n"
        + "      \"initialBackoff\": \"0.100s\",\n"
        + "      \"maxBackoff\": \"0.200s\",\n"
        + "      \"backoffMultiplier\": 2,\n"
        + "      \"retryableStatusCodes\": [\n"
        + "        \"UNAVAILABLE\", \"CANCELLED\"\n"
        + "      ]\n"
        + "    }\n"
        + "  }]\n"
        + "}";
    expectedServiceConfig =
        (Map<String, ?>) JsonParser.parse(expectedServiceConfigJson);
    assertThat(XdsNameResolver.generateServiceConfigWithMethodConfig(null, retryPolicy))
        .isEqualTo(expectedServiceConfig);

    // timeout and retry
    expectedServiceConfigJson = "{\n"
        + "  \"methodConfig\": [{\n"
        + "    \"name\": [ {} ],\n"
        + "    \"retryPolicy\": {\n"
        + "      \"maxAttempts\" : 4,\n"
        + "      \"initialBackoff\": \"0.100s\",\n"
        + "      \"maxBackoff\": \"0.200s\",\n"
        + "      \"backoffMultiplier\": 2,\n"
        + "      \"retryableStatusCodes\": [\n"
        + "        \"UNAVAILABLE\", \"CANCELLED\"\n"
        + "      ]\n"
        + "    },\n"
        + "    \"timeout\": \"1.000000001s\"\n"
        + "  }]\n"
        + "}";
    expectedServiceConfig =
        (Map<String, ?>) JsonParser.parse(expectedServiceConfigJson);
    assertThat(XdsNameResolver.generateServiceConfigWithMethodConfig(timeoutNano, retryPolicy))
        .isEqualTo(expectedServiceConfig);

    // no timeout and no retry
    expectedServiceConfigJson = "{}";
    expectedServiceConfig =
        (Map<String, ?>) JsonParser.parse(expectedServiceConfigJson);
    assertThat(XdsNameResolver.generateServiceConfigWithMethodConfig(null, null))
        .isEqualTo(expectedServiceConfig);

    // retry with emtry retriable status codes only
    assertThat(XdsNameResolver.generateServiceConfigWithMethodConfig(
        null, retryPolicyWithEmptyStatusCodes))
        .isEqualTo(expectedServiceConfig);
  }

  @Test
  public void matchHostName_exactlyMatch() {
    String pattern = "foo.googleapis.com";
    assertThat(XdsNameResolver.matchHostName("bar.googleapis.com", pattern)).isFalse();
    assertThat(XdsNameResolver.matchHostName("fo.googleapis.com", pattern)).isFalse();
    assertThat(XdsNameResolver.matchHostName("oo.googleapis.com", pattern)).isFalse();
    assertThat(XdsNameResolver.matchHostName("googleapis.com", pattern)).isFalse();
    assertThat(XdsNameResolver.matchHostName("foo.googleapis", pattern)).isFalse();
    assertThat(XdsNameResolver.matchHostName("foo.googleapis.com", pattern)).isTrue();
  }

  @Test
  public void matchHostName_prefixWildcard() {
    String pattern = "*.foo.googleapis.com";
    assertThat(XdsNameResolver.matchHostName("foo.googleapis.com", pattern)).isFalse();
    assertThat(XdsNameResolver.matchHostName("bar-baz.foo.googleapis", pattern)).isFalse();
    assertThat(XdsNameResolver.matchHostName("bar.foo.googleapis.com", pattern)).isTrue();
    pattern = "*-bar.foo.googleapis.com";
    assertThat(XdsNameResolver.matchHostName("bar.foo.googleapis.com", pattern)).isFalse();
    assertThat(XdsNameResolver.matchHostName("baz-bar.foo.googleapis", pattern)).isFalse();
    assertThat(XdsNameResolver.matchHostName("-bar.foo.googleapis.com", pattern)).isFalse();
    assertThat(XdsNameResolver.matchHostName("baz-bar.foo.googleapis.com", pattern))
        .isTrue();
  }

  @Test
  public void matchHostName_postfixWildCard() {
    String pattern = "foo.*";
    assertThat(XdsNameResolver.matchHostName("bar.googleapis.com", pattern)).isFalse();
    assertThat(XdsNameResolver.matchHostName("bar.foo.googleapis.com", pattern)).isFalse();
    assertThat(XdsNameResolver.matchHostName("foo.googleapis.com", pattern)).isTrue();
    assertThat(XdsNameResolver.matchHostName("foo.com", pattern)).isTrue();
    pattern = "foo-*";
    assertThat(XdsNameResolver.matchHostName("bar-.googleapis.com", pattern)).isFalse();
    assertThat(XdsNameResolver.matchHostName("foo.googleapis.com", pattern)).isFalse();
    assertThat(XdsNameResolver.matchHostName("foo.googleapis.com", pattern)).isFalse();
    assertThat(XdsNameResolver.matchHostName("foo-", pattern)).isFalse();
    assertThat(XdsNameResolver.matchHostName("foo-bar.com", pattern)).isTrue();
    assertThat(XdsNameResolver.matchHostName("foo-.com", pattern)).isTrue();
    assertThat(XdsNameResolver.matchHostName("foo-bar", pattern)).isTrue();
  }

  @Test
  public void resolved_faultAbortInLdsUpdate() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    when(mockRandom.nextInt(1000_000)).thenReturn(500_000); // 50%

    // header abort, header abort rate = 60 %
    FaultConfig httpFilterFaultConfig = FaultConfig.create(
        null,
        FaultAbort.forHeader(FaultConfig.FractionalPercent.perHundred(70)),
        null);
    xdsClient.deliverLdsUpdateWithFaultInjection(cluster1, httpFilterFaultConfig, null, null, null);
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    InternalConfigSelector configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    // no header abort key provided in metadata, rpc should succeed
    ClientCall.Listener<Void> observer = startNewCall(TestMethodDescriptors.voidMethod(),
        configSelector, Collections.emptyMap(), CallOptions.DEFAULT);
    verifyRpcSucceeded(observer);
    // header abort http status key provided, rpc should fail
    observer = startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        ImmutableMap.of(HEADER_ABORT_HTTP_STATUS_KEY.name(), "404",
            HEADER_ABORT_PERCENTAGE_KEY.name(), "60"), CallOptions.DEFAULT);
    verifyRpcFailed(
        observer,
        Status.UNIMPLEMENTED.withDescription(
            "RPC terminated due to fault injection: HTTP status code 404"));
    // header abort grpc status key provided, rpc should fail
    observer = startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        ImmutableMap.of(HEADER_ABORT_GRPC_STATUS_KEY.name(),
            String.valueOf(Status.UNAUTHENTICATED.getCode().value()),
            HEADER_ABORT_PERCENTAGE_KEY.name(), "60"), CallOptions.DEFAULT);
    verifyRpcFailed(
        observer, Status.UNAUTHENTICATED.withDescription("RPC terminated due to fault injection"));
    // header abort, both http and grpc code keys provided, rpc should fail with http code
    observer = startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        ImmutableMap.of(HEADER_ABORT_HTTP_STATUS_KEY.name(), "404",
            HEADER_ABORT_GRPC_STATUS_KEY.name(),
            String.valueOf(Status.UNAUTHENTICATED.getCode().value()),
            HEADER_ABORT_PERCENTAGE_KEY.name(), "60"), CallOptions.DEFAULT);
    verifyRpcFailed(
        observer,
        Status.UNIMPLEMENTED.withDescription(
            "RPC terminated due to fault injection: HTTP status code 404"));

    // header abort, no header rate, fix rate = 60 %
    httpFilterFaultConfig = FaultConfig.create(
        null,
        FaultAbort.forHeader(FaultConfig.FractionalPercent.perMillion(600_000)),
        null);
    xdsClient.deliverLdsUpdateWithFaultInjection(cluster1, httpFilterFaultConfig, null, null, null);
    verify(mockListener, times(2)).onResult2(resolutionResultCaptor.capture());
    result = resolutionResultCaptor.getValue();
    configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    observer = startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        ImmutableMap.of(HEADER_ABORT_HTTP_STATUS_KEY.name(), "404"), CallOptions.DEFAULT);
    verifyRpcFailed(
        observer,
        Status.UNIMPLEMENTED.withDescription(
            "RPC terminated due to fault injection: HTTP status code 404"));

    // header abort, no header rate, fix rate = 0
    httpFilterFaultConfig = FaultConfig.create(
        null,
        FaultAbort.forHeader(FaultConfig.FractionalPercent.perMillion(0)),
        null);
    xdsClient.deliverLdsUpdateWithFaultInjection(cluster1, httpFilterFaultConfig, null, null, null);
    verify(mockListener, times(3)).onResult2(resolutionResultCaptor.capture());
    result = resolutionResultCaptor.getValue();
    configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    observer = startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        ImmutableMap.of(HEADER_ABORT_HTTP_STATUS_KEY.name(), "404"), CallOptions.DEFAULT);
    verifyRpcSucceeded(observer);

    // fixed abort, fix rate = 60%
    httpFilterFaultConfig = FaultConfig.create(
        null,
        FaultAbort.forStatus(
            Status.UNAUTHENTICATED.withDescription("unauthenticated"),
            FaultConfig.FractionalPercent.perMillion(600_000)),
        null);
    xdsClient.deliverLdsUpdateWithFaultInjection(cluster1, httpFilterFaultConfig, null, null, null);
    verify(mockListener, times(4)).onResult2(resolutionResultCaptor.capture());
    result = resolutionResultCaptor.getValue();
    configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    observer = startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        Collections.emptyMap(), CallOptions.DEFAULT);
    verifyRpcFailed(
        observer,
        Status.UNAUTHENTICATED.withDescription(
            "RPC terminated due to fault injection: unauthenticated"));

    // fixed abort, fix rate = 40%
    httpFilterFaultConfig = FaultConfig.create(
        null,
        FaultAbort.forStatus(
            Status.UNAUTHENTICATED.withDescription("unauthenticated"),
            FaultConfig.FractionalPercent.perMillion(400_000)),
        null);
    xdsClient.deliverLdsUpdateWithFaultInjection(cluster1, httpFilterFaultConfig, null, null, null);
    verify(mockListener, times(5)).onResult2(resolutionResultCaptor.capture());
    result = resolutionResultCaptor.getValue();
    configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    observer = startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        Collections.emptyMap(), CallOptions.DEFAULT);
    verifyRpcSucceeded(observer);
  }

  @Test
  public void resolved_faultDelayInLdsUpdate() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    when(mockRandom.nextInt(1000_000)).thenReturn(500_000); // 50%

    // header delay, header delay rate = 60 %
    FaultConfig httpFilterFaultConfig = FaultConfig.create(
        FaultDelay.forHeader(FaultConfig.FractionalPercent.perHundred(70)), null, null);
    xdsClient.deliverLdsUpdateWithFaultInjection(cluster1, httpFilterFaultConfig, null, null, null);
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    InternalConfigSelector configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    // no header delay key provided in metadata, rpc should succeed immediately
    ClientCall.Listener<Void> observer = startNewCall(TestMethodDescriptors.voidMethod(),
        configSelector, Collections.emptyMap(), CallOptions.DEFAULT);
    verifyRpcSucceeded(observer);
    // header delay key provided, rpc should be delayed
    observer = startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        ImmutableMap.of(HEADER_DELAY_KEY.name(), "1000", HEADER_DELAY_PERCENTAGE_KEY.name(), "60"),
        CallOptions.DEFAULT);
    verifyRpcDelayed(observer, TimeUnit.MILLISECONDS.toNanos(1000));

    // header delay, no header rate, fix rate = 60 %
    httpFilterFaultConfig = FaultConfig.create(
        FaultDelay.forHeader(FaultConfig.FractionalPercent.perMillion(600_000)), null, null);
    xdsClient.deliverLdsUpdateWithFaultInjection(cluster1, httpFilterFaultConfig, null, null, null);
    verify(mockListener, times(2)).onResult2(resolutionResultCaptor.capture());
    result = resolutionResultCaptor.getValue();
    configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    observer = startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        ImmutableMap.of(HEADER_DELAY_KEY.name(), "1000"), CallOptions.DEFAULT);
    verifyRpcDelayed(observer, TimeUnit.MILLISECONDS.toNanos(1000));

    // header delay, no header rate, fix rate = 0
    httpFilterFaultConfig = FaultConfig.create(
        FaultDelay.forHeader(FaultConfig.FractionalPercent.perMillion(0)), null, null);
    xdsClient.deliverLdsUpdateWithFaultInjection(cluster1, httpFilterFaultConfig, null, null, null);
    verify(mockListener, times(3)).onResult2(resolutionResultCaptor.capture());
    result = resolutionResultCaptor.getValue();
    configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    observer = startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        ImmutableMap.of(HEADER_DELAY_KEY.name(), "1000"), CallOptions.DEFAULT);
    verifyRpcSucceeded(observer);

    // fixed delay, fix rate = 60%
    httpFilterFaultConfig = FaultConfig.create(
        FaultDelay.forFixedDelay(5000L, FaultConfig.FractionalPercent.perMillion(600_000)),
        null,
        null);
    xdsClient.deliverLdsUpdateWithFaultInjection(cluster1, httpFilterFaultConfig, null, null, null);
    verify(mockListener, times(4)).onResult2(resolutionResultCaptor.capture());
    result = resolutionResultCaptor.getValue();
    configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    observer = startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        Collections.emptyMap(), CallOptions.DEFAULT);
    verifyRpcDelayed(observer, 5000L);

    // fixed delay, fix rate = 40%
    httpFilterFaultConfig = FaultConfig.create(
        FaultDelay.forFixedDelay(5000L, FaultConfig.FractionalPercent.perMillion(400_000)),
        null,
        null);
    xdsClient.deliverLdsUpdateWithFaultInjection(cluster1, httpFilterFaultConfig, null, null, null);
    verify(mockListener, times(5)).onResult2(resolutionResultCaptor.capture());
    result = resolutionResultCaptor.getValue();
    configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    observer = startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        Collections.emptyMap(), CallOptions.DEFAULT);
    verifyRpcSucceeded(observer);
  }

  @Test
  public void resolved_faultDelayWithMaxActiveStreamsInLdsUpdate() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    when(mockRandom.nextInt(1000_000)).thenReturn(500_000); // 50%

    FaultConfig httpFilterFaultConfig = FaultConfig.create(
        FaultDelay.forFixedDelay(5000L, FaultConfig.FractionalPercent.perMillion(1000_000)),
        null,
        /* maxActiveFaults= */ 1);
    xdsClient.deliverLdsUpdateWithFaultInjection(cluster1, httpFilterFaultConfig, null, null, null);
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    InternalConfigSelector configSelector = result.getAttributes().get(InternalConfigSelector.KEY);

    // Send two calls, then the first call should delayed and the second call should not be delayed
    // because maxActiveFaults is exceeded.
    ClientCall.Listener<Void> observer1 = startNewCall(TestMethodDescriptors.voidMethod(),
        configSelector, Collections.emptyMap(), CallOptions.DEFAULT);
    assertThat(testCall).isNull();
    ClientCall.Listener<Void> observer2 = startNewCall(TestMethodDescriptors.voidMethod(),
        configSelector, Collections.emptyMap(), CallOptions.DEFAULT);
    verifyRpcSucceeded(observer2);
    verifyRpcDelayed(observer1, 5000L);
    // Once all calls are finished, new call should be delayed.
    ClientCall.Listener<Void> observer3 = startNewCall(TestMethodDescriptors.voidMethod(),
        configSelector, Collections.emptyMap(), CallOptions.DEFAULT);
    verifyRpcDelayed(observer3, 5000L);
  }

  @Test
  public void resolved_faultDelayInLdsUpdate_callWithEarlyDeadline() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    when(mockRandom.nextInt(1000_000)).thenReturn(500_000); // 50%

    FaultConfig httpFilterFaultConfig = FaultConfig.create(
        FaultDelay.forFixedDelay(5000L, FaultConfig.FractionalPercent.perMillion(1000_000)),
        null,
        null);
    xdsClient.deliverLdsUpdateWithFaultInjection(cluster1, httpFilterFaultConfig, null, null, null);
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    InternalConfigSelector configSelector = result.getAttributes().get(InternalConfigSelector.KEY);

    Deadline.Ticker fakeTicker = new Deadline.Ticker() {
      @Override
      public long nanoTime() {
        return fakeClock.getTicker().read();
      }
    };
    ClientCall.Listener<Void> observer = startNewCall(TestMethodDescriptors.voidMethod(),
        configSelector, Collections.emptyMap(), CallOptions.DEFAULT.withDeadline(
            Deadline.after(4000, TimeUnit.NANOSECONDS, fakeTicker)));
    assertThat(testCall).isNull();
    verifyRpcDelayedThenAborted(observer, 4000L, Status.DEADLINE_EXCEEDED.withDescription(
        "Deadline exceeded after up to 5000 ns of fault-injected delay:"
        + " Deadline CallOptions was exceeded after 0.000004000s waiting for httpfault_filter"));
  }

  @Test
  public void resolved_faultAbortAndDelayInLdsUpdateInLdsUpdate() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    when(mockRandom.nextInt(1000_000)).thenReturn(500_000); // 50%

    FaultConfig httpFilterFaultConfig = FaultConfig.create(
        FaultDelay.forFixedDelay(5000L, FaultConfig.FractionalPercent.perMillion(1000_000)),
        FaultAbort.forStatus(
            Status.UNAUTHENTICATED.withDescription("unauthenticated"),
            FaultConfig.FractionalPercent.perMillion(1000_000)),
        null);
    xdsClient.deliverLdsUpdateWithFaultInjection(cluster1, httpFilterFaultConfig, null, null, null);
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    InternalConfigSelector configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    ClientCall.Listener<Void> observer = startNewCall(TestMethodDescriptors.voidMethod(),
        configSelector, Collections.emptyMap(), CallOptions.DEFAULT);
    verifyRpcDelayedThenAborted(
        observer, 5000L,
        Status.UNAUTHENTICATED.withDescription(
            "RPC terminated due to fault injection: unauthenticated"));
  }

  @Test
  public void resolved_faultConfigOverrideInLdsUpdate() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    when(mockRandom.nextInt(1000_000)).thenReturn(500_000); // 50%

    FaultConfig httpFilterFaultConfig = FaultConfig.create(
        null,
        FaultAbort.forStatus(
            Status.UNAUTHENTICATED, FaultConfig.FractionalPercent.perMillion(1000_000)),
        null);
    // VirtualHost fault config override
    FaultConfig virtualHostFaultConfig = FaultConfig.create(
        null,
        FaultAbort.forStatus(Status.INTERNAL, FaultConfig.FractionalPercent.perMillion(1000_000)),
        null);
    xdsClient.deliverLdsUpdateWithFaultInjection(
        cluster1, httpFilterFaultConfig, virtualHostFaultConfig, null, null);
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    InternalConfigSelector configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    ClientCall.Listener<Void> observer = startNewCall(TestMethodDescriptors.voidMethod(),
        configSelector, Collections.emptyMap(), CallOptions.DEFAULT);
    verifyRpcFailed(
        observer, Status.INTERNAL.withDescription("RPC terminated due to fault injection"));

    // Route fault config override
    FaultConfig routeFaultConfig = FaultConfig.create(
        null,
        FaultAbort.forStatus(Status.UNKNOWN, FaultConfig.FractionalPercent.perMillion(1000_000)),
        null);
    xdsClient.deliverLdsUpdateWithFaultInjection(
        cluster1, httpFilterFaultConfig, virtualHostFaultConfig, routeFaultConfig, null);
    verify(mockListener, times(2)).onResult2(resolutionResultCaptor.capture());
    result = resolutionResultCaptor.getValue();
    configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    observer = startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        Collections.emptyMap(), CallOptions.DEFAULT);
    verifyRpcFailed(
        observer, Status.UNKNOWN.withDescription("RPC terminated due to fault injection"));

    // WeightedCluster fault config override
    FaultConfig weightedClusterFaultConfig = FaultConfig.create(
        null,
        FaultAbort.forStatus(
            Status.UNAVAILABLE, FaultConfig.FractionalPercent.perMillion(1000_000)),
        null);
    xdsClient.deliverLdsUpdateWithFaultInjection(
        cluster1, httpFilterFaultConfig, virtualHostFaultConfig, routeFaultConfig,
        weightedClusterFaultConfig);
    verify(mockListener, times(3)).onResult2(resolutionResultCaptor.capture());
    result = resolutionResultCaptor.getValue();
    configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    observer = startNewCall(TestMethodDescriptors.voidMethod(), configSelector,
        Collections.emptyMap(), CallOptions.DEFAULT);
    verifyRpcFailed(
        observer, Status.UNAVAILABLE.withDescription("RPC terminated due to fault injection"));
  }

  @Test
  public void resolved_faultConfigOverrideInLdsAndInRdsUpdate() {
    resolver.start(mockListener);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    when(mockRandom.nextInt(1000_000)).thenReturn(500_000); // 50%

    FaultConfig httpFilterFaultConfig = FaultConfig.create(
        null,
        FaultAbort.forStatus(
            Status.UNAUTHENTICATED, FaultConfig.FractionalPercent.perMillion(1000_000)),
        null);
    xdsClient.deliverLdsUpdateForRdsNameWithFaultInjection(
        RDS_RESOURCE_NAME, httpFilterFaultConfig);

    // Route fault config override
    FaultConfig routeFaultConfig = FaultConfig.create(
        null,
        FaultAbort.forStatus(Status.UNKNOWN, FaultConfig.FractionalPercent.perMillion(1000_000)),
        null);
    xdsClient.deliverRdsUpdateWithFaultInjection(RDS_RESOURCE_NAME, null, routeFaultConfig, null);
    verify(mockListener).onResult2(resolutionResultCaptor.capture());
    ResolutionResult result = resolutionResultCaptor.getValue();
    InternalConfigSelector configSelector = result.getAttributes().get(InternalConfigSelector.KEY);
    ClientCall.Listener<Void> observer = startNewCall(TestMethodDescriptors.voidMethod(),
        configSelector, Collections.emptyMap(), CallOptions.DEFAULT);
    verifyRpcFailed(
        observer, Status.UNKNOWN.withDescription("RPC terminated due to fault injection"));
  }

  private <ReqT, RespT> ClientCall.Listener<RespT> startNewCall(
      MethodDescriptor<ReqT, RespT> method, InternalConfigSelector selector,
      Map<String, String> headers, CallOptions callOptions) {
    Metadata metadata = new Metadata();
    for (String key : headers.keySet()) {
      metadata.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER), headers.get(key));
    }
    @SuppressWarnings("unchecked")
    ClientCall.Listener<RespT> listener = mock(ClientCall.Listener.class);
    Result result = selector.selectConfig(newPickSubchannelArgs(method, metadata, callOptions));
    ClientCall<ReqT, RespT> call = ClientInterceptors.intercept(channel,
        result.getInterceptor()).newCall(method, callOptions);
    call.start(listener, metadata);
    return listener;
  }

  private void verifyRpcSucceeded(ClientCall.Listener<Void> observer) {
    assertThat(testCall).isNotNull();
    testCall.deliverResponseHeaders();
    testCall.deliverCompleted();
    verify(observer).onClose(eq(Status.OK), any(Metadata.class));
    testCall = null;
  }

  private void verifyRpcFailed(
      ClientCall.Listener<Void> listener, Status expectedStatus) {
    verify(listener).onClose(errorCaptor.capture(), any(Metadata.class));
    assertThat(errorCaptor.getValue().getCode()).isEqualTo(expectedStatus.getCode());
    assertThat(errorCaptor.getValue().getDescription())
        .isEqualTo(expectedStatus.getDescription());
    assertThat(testCall).isNull();
  }

  private void verifyRpcDelayed(ClientCall.Listener<Void> observer, long expectedDelayNanos) {
    assertThat(testCall).isNull();
    verifyNoInteractions(observer);
    fakeClock.forwardNanos(expectedDelayNanos);
    verifyRpcSucceeded(observer);
  }

  private void verifyRpcDelayedThenAborted(
      ClientCall.Listener<Void> listener, long expectedDelayNanos, Status expectedStatus) {
    verifyNoInteractions(listener);
    fakeClock.forwardNanos(expectedDelayNanos);
    verifyRpcFailed(listener, expectedStatus);
  }

  private PickSubchannelArgs newPickSubchannelArgs(
      MethodDescriptor<?, ?> method, Metadata headers, CallOptions callOptions) {
    return new PickSubchannelArgsImpl(method, headers, callOptions, new PickDetailsConsumer() {});
  }

  private final class FakeXdsClientPoolFactory implements XdsClientPoolFactory {
    Set<String> targets = new HashSet<>();
    XdsClient xdsClient = new FakeXdsClient();
    ChannelConfigurator savedChannelConfigurator;

    @Override
    @Nullable
    public ObjectPool<XdsClient> get(String target) {
      throw new UnsupportedOperationException("Should not be called");
    }

    @Override
    public ObjectPool<XdsClient> getOrCreate(
        String target, BootstrapInfo bootstrapInfo, MetricRecorder metricRecorder) {
      targets.add(target);
      return new ObjectPool<XdsClient>() {
        @Override
        public XdsClient getObject() {
          return xdsClient;
        }

        @Override
        public XdsClient returnObject(Object object) {
          return null;
        }
      };
    }

    @Override
    public ObjectPool<XdsClient> getOrCreate(
        String target, BootstrapInfo bootstrapInfo, MetricRecorder metricRecorder,
        ChannelConfigurator channelConfigurator) {
      targets.add(target);
      this.savedChannelConfigurator = channelConfigurator;
      return new ObjectPool<XdsClient>() {
        @Override
        public XdsClient getObject() {
          return xdsClient;
        }

        @Override
        public XdsClient returnObject(Object object) {
          return null;
        }
      };
    }

    @Override
    public List<String> getTargets() {
      if (targets.isEmpty()) {
        List<String> targetList = new ArrayList<>();
        targetList.add(targetUri.toString());
        return targetList;
      }
      return new ArrayList<>(targets);
    }
  }

  private class FakeXdsClient extends XdsClient {
    // Should never be subscribing to more than one LDS and RDS resource at any point of time.
    private String ldsResource;  // should always be AUTHORITY
    private ResourceWatcher<LdsUpdate> ldsWatcher;
    private final Map<String, List<ResourceWatcher<RdsUpdate>>> rdsWatchers = new HashMap<>();
    private final Map<String, List<ResourceWatcher<CdsUpdate>>> cdsWatchers = new HashMap<>();
    private final Map<String, List<ResourceWatcher<EdsUpdate>>> edsWatchers = new HashMap<>();

    @Override
    public BootstrapInfo getBootstrapInfo() {
      return bootstrapInfo;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T extends ResourceUpdate> void watchXdsResource(XdsResourceType<T> resourceType,
        String resourceName,
        ResourceWatcher<T> watcher,
        Executor syncContext) {

      switch (resourceType.typeName()) {
        case "LDS":
          assertThat(ldsResource).isNull();
          assertThat(ldsWatcher).isNull();
          assertThat(resourceName).isEqualTo(expectedLdsResourceName);
          ldsResource = resourceName;
          ldsWatcher = (ResourceWatcher<LdsUpdate>) watcher;
          break;
        case "RDS":
          rdsWatchers.computeIfAbsent(resourceName, k -> new ArrayList<>())
              .add((ResourceWatcher<RdsUpdate>) watcher);
          break;
        case "CDS":
          cdsWatchers.computeIfAbsent(resourceName, k -> new ArrayList<>())
              .add((ResourceWatcher<CdsUpdate>) watcher);
          break;
        case "EDS":
          edsWatchers.computeIfAbsent(resourceName, k -> new ArrayList<>())
              .add((ResourceWatcher<EdsUpdate>) watcher);
          break;
        default:
      }
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T extends ResourceUpdate> void cancelXdsResourceWatch(XdsResourceType<T> type,
        String resourceName,
        ResourceWatcher<T> watcher) {
      switch (type.typeName()) {
        case "LDS":
          assertThat(ldsResource).isNotNull();
          assertThat(ldsWatcher).isNotNull();
          assertThat(resourceName).isEqualTo(expectedLdsResourceName);
          ldsResource = null;
          ldsWatcher = null;
          break;
        case "RDS":
          assertThat(rdsWatchers).containsKey(resourceName);
          assertThat(rdsWatchers.get(resourceName)).contains(watcher);
          rdsWatchers.get(resourceName).remove((ResourceWatcher<RdsUpdate>) watcher);
          if (rdsWatchers.get(resourceName).isEmpty()) {
            rdsWatchers.remove(resourceName);
          }
          break;
        case "CDS":
          assertThat(cdsWatchers).containsKey(resourceName);
          assertThat(cdsWatchers.get(resourceName)).contains(watcher);
          cdsWatchers.get(resourceName).remove((ResourceWatcher<CdsUpdate>) watcher);
          break;
        case "EDS":
          assertThat(edsWatchers).containsKey(resourceName);
          assertThat(edsWatchers.get(resourceName)).contains(watcher);
          edsWatchers.get(resourceName).remove((ResourceWatcher<EdsUpdate>) watcher);
          break;
        default:
      }
    }

    void deliverRdsAmbientError(String resourceName, Status status) {
      if (!rdsWatchers.containsKey(resourceName)) {
        return;
      }
      syncContext.execute(() -> {
        List<ResourceWatcher<RdsUpdate>> resourceWatchers =
            ImmutableList.copyOf(rdsWatchers.get(resourceName));
        resourceWatchers.forEach(w -> w.onAmbientError(status));
      });
    }

    void deliverLdsUpdateOnly(long httpMaxStreamDurationNano, List<VirtualHost> virtualHosts) {
      syncContext.execute(() -> {
        LdsUpdate ldsUpdate = LdsUpdate.forApiListener(HttpConnectionManager.forVirtualHosts(
            httpMaxStreamDurationNano, virtualHosts, null));
        ldsWatcher.onResourceChanged(StatusOr.fromValue(ldsUpdate));
      });
    }

    void deliverLdsUpdate(long httpMaxStreamDurationNano, List<VirtualHost> virtualHosts) {
      List<String> clusterNames = new ArrayList<>();
      for (VirtualHost vh : virtualHosts) {
        clusterNames.addAll(getClusterNames(vh.routes()));
      }

      syncContext.execute(() -> {
        LdsUpdate ldsUpdate = LdsUpdate.forApiListener(HttpConnectionManager.forVirtualHosts(
            httpMaxStreamDurationNano, virtualHosts, null));
        ldsWatcher.onResourceChanged(StatusOr.fromValue(ldsUpdate));
        createAndDeliverClusterUpdates(this, clusterNames.toArray(new String[0]));
      });
    }

    void deliverLdsUpdate(final List<Route> routes) {
      VirtualHost virtualHost =
          VirtualHost.create(
              "virtual-host", Collections.singletonList(expectedLdsResourceName), routes,
              ImmutableMap.of());
      List<String> clusterNames = getClusterNames(routes);

      syncContext.execute(() -> {
        LdsUpdate ldsUpdate = LdsUpdate.forApiListener(HttpConnectionManager.forVirtualHosts(
            0L, Collections.singletonList(virtualHost), null));
        ldsWatcher.onResourceChanged(StatusOr.fromValue(ldsUpdate));
        if (!clusterNames.isEmpty()) {
          createAndDeliverClusterUpdates(this, clusterNames.toArray(new String[0]));
        }
      });
    }

    void deliverLdsUpdateWithFilters(VirtualHost vhost, List<NamedFilterConfig> filterConfigs) {
      syncContext.execute(() -> {
        LdsUpdate ldsUpdate = LdsUpdate.forApiListener(HttpConnectionManager.forVirtualHosts(
            0L, Collections.singletonList(vhost), filterConfigs));
        ldsWatcher.onResourceChanged(StatusOr.fromValue(ldsUpdate));
      });
    }

    void deliverLdsUpdateWithFaultInjection(
        final String cluster,
        FaultConfig httpFilterFaultConfig,
        final FaultConfig virtualHostFaultConfig,
        final FaultConfig routeFaultConfig,
        final FaultConfig weightedClusterFaultConfig) {
      if (httpFilterFaultConfig == null) {
        httpFilterFaultConfig = FaultConfig.create(null, null, null);
      }
      List<NamedFilterConfig> filterChain = ImmutableList.of(
          new NamedFilterConfig(FAULT_FILTER_INSTANCE_NAME, httpFilterFaultConfig),
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG));
      ImmutableMap<String, FilterConfig> overrideConfig = weightedClusterFaultConfig == null
          ? ImmutableMap.of()
          : ImmutableMap.of(
              FAULT_FILTER_INSTANCE_NAME, weightedClusterFaultConfig);
      ClusterWeight clusterWeight =
          ClusterWeight.create(
              cluster, 100,
              overrideConfig);
      overrideConfig = routeFaultConfig == null
          ? ImmutableMap.of()
          : ImmutableMap.of(FAULT_FILTER_INSTANCE_NAME, routeFaultConfig);
      Route route = Route.forAction(
          RouteMatch.create(
              PathMatcher.fromPrefix("/", false), Collections.emptyList(), null),
          RouteAction.forWeightedClusters(
              Collections.singletonList(clusterWeight),
              Collections.emptyList(),
              null,
              null,
              false),
          overrideConfig);
      overrideConfig = virtualHostFaultConfig == null
          ? ImmutableMap.of()
          : ImmutableMap.of(
              FAULT_FILTER_INSTANCE_NAME, virtualHostFaultConfig);
      VirtualHost virtualHost = VirtualHost.create(
          "virtual-host",
          Collections.singletonList(expectedLdsResourceName),
          Collections.singletonList(route),
          overrideConfig);
      syncContext.execute(() -> {
        LdsUpdate ldsUpdate = LdsUpdate.forApiListener(HttpConnectionManager.forVirtualHosts(
            0L, Collections.singletonList(virtualHost), filterChain));
        ldsWatcher.onResourceChanged(StatusOr.fromValue(ldsUpdate));
        createAndDeliverClusterUpdates(this, cluster);
      });
    }

    void deliverLdsUpdateForRdsNameWithFaultInjection(
        final String rdsName, @Nullable FaultConfig httpFilterFaultConfig) {
      if (httpFilterFaultConfig == null) {
        httpFilterFaultConfig = FaultConfig.create(
            null, null, null);
      }
      ImmutableList<NamedFilterConfig> filterChain = ImmutableList.of(
          new NamedFilterConfig(FAULT_FILTER_INSTANCE_NAME, httpFilterFaultConfig),
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG));
      syncContext.execute(() -> {
        LdsUpdate ldsUpdate = LdsUpdate.forApiListener(HttpConnectionManager.forRdsName(
            0L, rdsName, filterChain));
        ldsWatcher.onResourceChanged(StatusOr.fromValue(ldsUpdate));
      });
    }

    void deliverLdsUpdateForRdsName(String rdsName) {
      deliverLdsUpdateForRdsNameWithFilters(rdsName, null);
    }

    void deliverLdsUpdateForRdsNameWithFilters(
        String rdsName,
        @Nullable List<NamedFilterConfig> filterConfigs) {
      syncContext.execute(() -> {
        LdsUpdate ldsUpdate = LdsUpdate.forApiListener(HttpConnectionManager.forRdsName(
            0, rdsName, filterConfigs));
        ldsWatcher.onResourceChanged(StatusOr.fromValue(ldsUpdate));
      });
    }

    void deliverLdsResourceDeletion() {
      Status status = Status.NOT_FOUND.withDescription(
          "Resource not found: " + expectedLdsResourceName);
      syncContext.execute(() -> {
        ldsWatcher.onAmbientError(status);
      });
    }

    void deliverLdsResourceNotFound() {
      Status notFoundStatus = Status.UNAVAILABLE.withDescription(
          "Resource not found: " + expectedLdsResourceName);
      syncContext.execute(() -> {
        if (ldsWatcher != null) {
          ldsWatcher.onResourceChanged(StatusOr.fromStatus(notFoundStatus));
        }
      });
    }

    private List<String> getClusterNames(List<Route> routes) {
      List<String> clusterNames = new ArrayList<>();
      for (Route r : routes) {
        if (r.routeAction() == null) {
          continue;
        }
        String cluster = r.routeAction().cluster();
        if (cluster != null) {
          clusterNames.add(cluster);
        } else {
          List<ClusterWeight> weightedClusters = r.routeAction().weightedClusters();
          if (weightedClusters == null) {
            continue;
          }
          for (ClusterWeight wc : weightedClusters) {
            clusterNames.add(wc.name());
          }
        }
      }

      return clusterNames;
    }

    void deliverRdsUpdateWithFaultInjection(
        String resourceName, @Nullable FaultConfig virtualHostFaultConfig,
        @Nullable FaultConfig routFaultConfig, @Nullable FaultConfig weightedClusterFaultConfig) {
      ImmutableMap<String, FilterConfig> overrideConfig = weightedClusterFaultConfig == null
          ? ImmutableMap.of()
          : ImmutableMap.of(
              FAULT_FILTER_INSTANCE_NAME, weightedClusterFaultConfig);
      ClusterWeight clusterWeight =
          ClusterWeight.create(cluster1, 100, overrideConfig);
      overrideConfig = routFaultConfig == null
          ? ImmutableMap.of()
          : ImmutableMap.of(FAULT_FILTER_INSTANCE_NAME, routFaultConfig);
      Route route = Route.forAction(
          RouteMatch.create(
              PathMatcher.fromPrefix("/", false), Collections.emptyList(), null),
          RouteAction.forWeightedClusters(
              Collections.singletonList(clusterWeight),
              Collections.emptyList(),
              null,
              null,
              false),
          overrideConfig);
      overrideConfig = virtualHostFaultConfig == null
          ? ImmutableMap.of()
          : ImmutableMap.of(
              FAULT_FILTER_INSTANCE_NAME, virtualHostFaultConfig);
      VirtualHost virtualHost = VirtualHost.create(
          "virtual-host",
          Collections.singletonList(expectedLdsResourceName),
          Collections.singletonList(route),
          overrideConfig);
      deliverRdsUpdate(resourceName, virtualHost);
      createAndDeliverClusterUpdates(this, cluster1);
    }

    void deliverRdsUpdate(String resourceName, List<VirtualHost> virtualHosts) {
      if (!rdsWatchers.containsKey(resourceName)) {
        return;
      }
      syncContext.execute(() -> {
        RdsUpdate update = new RdsUpdate(virtualHosts);
        List<ResourceWatcher<RdsUpdate>> resourceWatchers =
            ImmutableList.copyOf(rdsWatchers.get(resourceName));
        resourceWatchers.forEach(w -> w.onResourceChanged(StatusOr.fromValue(update)));
      });
    }

    void deliverRdsUpdate(String resourceName, VirtualHost virtualHost) {
      deliverRdsUpdate(resourceName, ImmutableList.of(virtualHost));
    }

    void deliverRdsResourceNotFound(String resourceName) {
      if (!rdsWatchers.containsKey(resourceName)) {
        return;
      }
      syncContext.execute(() -> {
        List<ResourceWatcher<RdsUpdate>> resourceWatchers =
            ImmutableList.copyOf(rdsWatchers.get(resourceName));
        Status status = Status.UNAVAILABLE.withDescription("Resource not found: " + resourceName);
        resourceWatchers.forEach(w -> w.onResourceChanged(StatusOr.fromStatus(status)));
      });
    }

    private void deliverCdsUpdate(String clusterName, CdsUpdate update) {
      if (!cdsWatchers.containsKey(clusterName)) {
        return;
      }
      syncContext.execute(() -> {
        List<ResourceWatcher<CdsUpdate>> resourceWatchers =
            ImmutableList.copyOf(cdsWatchers.get(clusterName));
        resourceWatchers.forEach(w -> w.onResourceChanged(StatusOr.fromValue(update)));
      });
    }

    private void deliverEdsUpdate(String name, EdsUpdate update) {
      syncContext.execute(() -> {
        if (!edsWatchers.containsKey(name)) {
          return;
        }
        List<ResourceWatcher<EdsUpdate>> resourceWatchers =
            ImmutableList.copyOf(edsWatchers.get(name));
        resourceWatchers.forEach(w -> w.onResourceChanged(StatusOr.fromValue(update)));
      });
    }


    void deliverError(final Status error) {
      if (ldsWatcher != null) {
        syncContext.execute(() -> {
          ldsWatcher.onResourceChanged(StatusOr.fromStatus(error));
        });
      }
      syncContext.execute(() -> {
        List<ResourceWatcher<RdsUpdate>> rdsCopy = rdsWatchers.values().stream()
            .flatMap(List::stream).collect(java.util.stream.Collectors.toList());
        List<ResourceWatcher<CdsUpdate>> cdsCopy = cdsWatchers.values().stream()
            .flatMap(List::stream).collect(java.util.stream.Collectors.toList());
        List<ResourceWatcher<EdsUpdate>> edsCopy = edsWatchers.values().stream()
            .flatMap(List::stream).collect(java.util.stream.Collectors.toList());
        rdsCopy.forEach(w -> w.onResourceChanged(StatusOr.fromStatus(error)));
        cdsCopy.forEach(w -> w.onResourceChanged(StatusOr.fromStatus(error)));
        edsCopy.forEach(w -> w.onResourceChanged(StatusOr.fromStatus(error)));
      });
    }
  }

  private static final class CallInfo {
    private final String service;
    private final String method;
    private final MethodDescriptor<Void, Void> methodDescriptor;

    private CallInfo(String service, String method) {
      this.service = service;
      this.method = method;
      methodDescriptor =
          MethodDescriptor.<Void, Void>newBuilder()
              .setType(MethodType.UNARY).setFullMethodName(service + "/" + method)
              .setRequestMarshaller(TestMethodDescriptors.voidMarshaller())
              .setResponseMarshaller(TestMethodDescriptors.voidMarshaller())
              .build();
    }

    private String getFullMethodNameForPath() {
      return "/" + service + "/" + method;
    }
  }

  private final class TestChannel extends Channel {

    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> newCall(
        MethodDescriptor<ReqT, RespT> methodDescriptor, CallOptions callOptions) {
      TestCall<ReqT, RespT> call = new TestCall<>(methodDescriptor, callOptions);
      testCall = call;
      return call;
    }

    @Override
    public String authority() {
      return "foo.authority";
    }
  }

  private static final class TestCall<ReqT, RespT> extends NoopClientCall<ReqT, RespT> {
    final MethodDescriptor<ReqT, RespT> methodDescriptor;
    // CallOptions actually received from the channel when the call is created.
    final CallOptions callOptions;
    ClientCall.Listener<RespT> listener;

    TestCall(MethodDescriptor<ReqT, RespT> methodDescriptor, CallOptions callOptions) {
      this.methodDescriptor = methodDescriptor;
      this.callOptions = callOptions;
    }

    @Override
    public void start(ClientCall.Listener<RespT> listener, Metadata headers) {
      this.listener = listener;
    }

    void deliverResponseHeaders() {
      listener.onHeaders(new Metadata());
    }

    void deliverCompleted() {
      listener.onClose(Status.OK, new Metadata());
    }

    void deliverErrorStatus() {
      listener.onClose(Status.UNAVAILABLE, new Metadata());
    }
  }

  @Test
  public void start_passesChannelConfiguratorToClientPoolFactory() {
    ChannelConfigurator channelConfigurator = builder -> { };

    // Build NameResolver.Args containing the channel configurator
    NameResolver.Args args = NameResolver.Args.newBuilder()
        .setDefaultPort(8080)
        .setProxyDetector(mock(ProxyDetector.class))
        .setSynchronizationContext(syncContext)
        .setServiceConfigParser(serviceConfigParser)
        .setChannelLogger(mock(ChannelLogger.class))
        .setChildChannelConfigurator(channelConfigurator)
        .build();

    XdsNameResolver resolver = new XdsNameResolver(
        targetUri,
        null, // targetAuthority (nullable)
        AUTHORITY, // name
        null, // overrideAuthority (nullable)
        serviceConfigParser,
        syncContext,
        scheduler,
        xdsClientPoolFactory,
        mockRandom,
        FilterRegistry.getDefaultRegistry(),
        rawBootstrap,
        metricRecorder,
        args);

    // Start the resolver
    resolver.start(mockListener);

    assertThat(xdsClientPoolFactory.savedChannelConfigurator).isSameInstanceAs(channelConfigurator);

    resolver.shutdown();
  }

  private static class StringMarshaller implements MethodDescriptor.Marshaller<String> {
    @Override
    public InputStream stream(String value) {
      return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public String parse(InputStream stream) {
      try {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int nRead;
        byte[] data = new byte[1024];
        while ((nRead = stream.read(data, 0, data.length)) != -1) {
          buffer.write(data, 0, nRead);
        }
        buffer.flush();
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    }
  }

  private static final MethodDescriptor<String, String> METHOD_SAY_HELLO =
      MethodDescriptor.<String, String>newBuilder()
          .setType(MethodDescriptor.MethodType.UNARY)
          .setFullMethodName("test.TestService/SayHello")
          .setRequestMarshaller(new StringMarshaller())
          .setResponseMarshaller(new StringMarshaller())
          .build();

  @Test
  public void rawMessageClientInterceptor_unaryRpc() throws Exception {
    String serverName = InProcessServerBuilder.generateName();
    ServerServiceDefinition serviceDef = ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, new ServerCallHandler<String, String>() {
          @Override
          public ServerCall.Listener<String> startCall(
              ServerCall<String, String> call, Metadata headers) {
            call.request(1);
            return new ServerCall.Listener<String>() {
              @Override
              public void onMessage(String message) {
                call.sendHeaders(new Metadata());
                call.sendMessage("Hello " + message);
                call.close(Status.OK, new Metadata());
              }
            };
          }
        }).build();

    grpcCleanup.register(InProcessServerBuilder.forName(serverName)
        .directExecutor()
        .addService(serviceDef)
        .build()
        .start());

    for (boolean interceptReq : new boolean[] {true, false}) {
      for (boolean interceptResp : new boolean[] {true, false}) {
        Channel channel = grpcCleanup.register(InProcessChannelBuilder.forName(serverName)
            .directExecutor()
            .intercept(new XdsNameResolver.RawMessageClientInterceptor(interceptReq, interceptResp))
            .build());

        String response = ClientCalls.blockingUnaryCall(
            channel, METHOD_SAY_HELLO, CallOptions.DEFAULT, "World");
        assertThat(response).isEqualTo("Hello World");
      }
    }
  }

  @Test
  public void rawMessageClientInterceptor_retriesPreservePayload() throws Exception {
    String serverName = InProcessServerBuilder.generateName();
    AtomicInteger attempts = new AtomicInteger();
    List<String> receivedMessages = new ArrayList<>();
    ServerServiceDefinition serviceDef = ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, new ServerCallHandler<String, String>() {
          @Override
          public ServerCall.Listener<String> startCall(
              ServerCall<String, String> call, Metadata headers) {
            call.request(1);
            return new ServerCall.Listener<String>() {
              @Override
              public void onMessage(String message) {
                receivedMessages.add(message);
                if (attempts.incrementAndGet() == 1) {
                  call.close(Status.UNAVAILABLE.withDescription("transient error"), new Metadata());
                } else {
                  call.sendHeaders(new Metadata());
                  call.sendMessage("Hello " + message);
                  call.close(Status.OK, new Metadata());
                }
              }
            };
          }
        }).build();

    grpcCleanup.register(InProcessServerBuilder.forName(serverName)
        .directExecutor()
        .addService(serviceDef)
        .build()
        .start());

    Map<String, Object> retryPolicy = new HashMap<>();
    retryPolicy.put("maxAttempts", 2D);
    retryPolicy.put("initialBackoff", "0.01s");
    retryPolicy.put("maxBackoff", "0.1s");
    retryPolicy.put("backoffMultiplier", 1D);
    retryPolicy.put("retryableStatusCodes", ImmutableList.of("UNAVAILABLE"));

    Map<String, Object> methodConfig = new HashMap<>();
    Map<String, Object> name = new HashMap<>();
    name.put("service", "test.TestService");
    methodConfig.put("name", ImmutableList.of(name));
    methodConfig.put("retryPolicy", retryPolicy);

    Map<String, Object> serviceConfig = new HashMap<>();
    serviceConfig.put("methodConfig", ImmutableList.of(methodConfig));

    Channel channel = grpcCleanup.register(InProcessChannelBuilder.forName(serverName)
        .directExecutor()
        .enableRetry()
        .defaultServiceConfig(serviceConfig)
        .intercept(new XdsNameResolver.RawMessageClientInterceptor())
        .build());

    String response = ClientCalls.blockingUnaryCall(
        channel, METHOD_SAY_HELLO, CallOptions.DEFAULT, "World");
    assertThat(response).isEqualTo("Hello World");
    assertThat(attempts.get()).isEqualTo(2);
    assertThat(receivedMessages).containsExactly("World", "World");
  }

  @Test
  public void rawMessageClientInterceptor_sendMessageIoException_cancelsCall() throws Exception {
    String serverName = InProcessServerBuilder.generateName();
    ServerServiceDefinition serviceDef = ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, new ServerCallHandler<String, String>() {
          @Override
          public ServerCall.Listener<String> startCall(
              ServerCall<String, String> call, Metadata headers) {
            call.request(1);
            return new ServerCall.Listener<String>() {};
          }
        }).build();

    grpcCleanup.register(InProcessServerBuilder.forName(serverName)
        .directExecutor()
        .addService(serviceDef)
        .build()
        .start());

    IOException ioException = new IOException("Simulated stream read error");
    MethodDescriptor<String, String> failingRequestMethod =
        METHOD_SAY_HELLO.toBuilder(
            new MethodDescriptor.Marshaller<String>() {
              @Override
              public InputStream stream(String value) {
                return new InputStream() {
                  @Override
                  public int read() throws IOException {
                    throw ioException;
                  }
                };
              }

              @Override
              public String parse(InputStream stream) {
                return new StringMarshaller().parse(stream);
              }
            },
            new StringMarshaller())
        .build();

    for (boolean interceptResp : new boolean[] {true, false}) {
      Channel interceptedChannel = grpcCleanup.register(InProcessChannelBuilder.forName(serverName)
          .directExecutor()
          .intercept(new XdsNameResolver.RawMessageClientInterceptor(true, interceptResp))
          .build());

      ClientCall<String, String> call =
          interceptedChannel.newCall(failingRequestMethod, CallOptions.DEFAULT);
      @SuppressWarnings("unchecked")
      ClientCall.Listener<String> listener = mock(ClientCall.Listener.class);
      call.start(listener, new Metadata());
      call.sendMessage("World");

      ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
      verify(listener).onClose(statusCaptor.capture(), any(Metadata.class));
      Status status = statusCaptor.getValue();
      assertThat(status.getCode()).isEqualTo(Status.Code.CANCELLED);
      assertThat(status.getDescription())
          .isEqualTo("Failed to read message for raw message interceptor");
      assertThat(status.getCause()).isSameInstanceAs(ioException);
    }
  }

  @Test
  public void rawMessageClientInterceptor_filterDoesNotRequirePayloadAccess() {
    filterStateTestSetupResolver(false, false);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    VirtualHost vhost = filterStateTestVhost();

    xdsClient.deliverLdsUpdateWithFilters(vhost, filterStateTestConfigs(STATEFUL_1));
    createAndDeliverClusterUpdates(xdsClient, cluster1);

    // When filter does not require payload access, RawMessageClientInterceptor is not added.
    assertClusterResolutionResult(call1, cluster1);
    assertThat(testCall.methodDescriptor).isSameInstanceAs(call1.methodDescriptor);
  }

  @Test
  public void rawMessageClientInterceptor_filterRequiresRequestPayloadAccessOnly() {
    filterStateTestSetupResolver(true, false);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    VirtualHost vhost = filterStateTestVhost();

    xdsClient.deliverLdsUpdateWithFilters(vhost, filterStateTestConfigs(STATEFUL_1));
    createAndDeliverClusterUpdates(xdsClient, cluster1);

    assertClusterResolutionResult(call1, cluster1);
    assertThat(testCall.methodDescriptor.getRequestMarshaller())
        .isNotSameInstanceAs(call1.methodDescriptor.getRequestMarshaller());
    assertThat(testCall.methodDescriptor.getResponseMarshaller())
        .isSameInstanceAs(call1.methodDescriptor.getResponseMarshaller());
  }

  @Test
  public void rawMessageClientInterceptor_filterRequiresResponsePayloadAccessOnly() {
    filterStateTestSetupResolver(false, true);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    VirtualHost vhost = filterStateTestVhost();

    xdsClient.deliverLdsUpdateWithFilters(vhost, filterStateTestConfigs(STATEFUL_1));
    createAndDeliverClusterUpdates(xdsClient, cluster1);

    assertClusterResolutionResult(call1, cluster1);
    assertThat(testCall.methodDescriptor.getRequestMarshaller())
        .isSameInstanceAs(call1.methodDescriptor.getRequestMarshaller());
    assertThat(testCall.methodDescriptor.getResponseMarshaller())
        .isNotSameInstanceAs(call1.methodDescriptor.getResponseMarshaller());
  }

  @Test
  public void rawMessageClientInterceptor_filterRequiresBothPayloadAccess() {
    filterStateTestSetupResolver(true, true);
    FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();
    VirtualHost vhost = filterStateTestVhost();

    xdsClient.deliverLdsUpdateWithFilters(vhost, filterStateTestConfigs(STATEFUL_1));
    createAndDeliverClusterUpdates(xdsClient, cluster1);

    assertClusterResolutionResult(call1, cluster1);
    assertThat(testCall.methodDescriptor.getRequestMarshaller())
        .isNotSameInstanceAs(call1.methodDescriptor.getRequestMarshaller());
    assertThat(testCall.methodDescriptor.getResponseMarshaller())
        .isNotSameInstanceAs(call1.methodDescriptor.getResponseMarshaller());
  }

  /**
   * A filter nested in a composite reads payloads through the same raw-message interceptor as a
   * top-level one, so the composite has to report what its nested filters need (including via
   * per-route overrides and for response payloads).
   */
  @Test
  public void rawMessageClientInterceptor_nestedFilterRequiresPayloadAccess() {
    System.setProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", "true");
    try {
      String reqTypeUrl = "type.googleapis.com/grpc.test.RequestPayloadStatefulFilter";
      String respTypeUrl = "type.googleapis.com/grpc.test.ResponsePayloadStatefulFilter";
      filterStateTestSetupResolverWithComposite(
          new StatefulFilter.Provider(reqTypeUrl, true, false),
          new StatefulFilter.Provider(respTypeUrl, false, true));
      FakeXdsClient xdsClient = (FakeXdsClient) resolver.getXdsClient();

      // Top-level composite requests request-payload access.
      xdsClient.deliverLdsUpdateWithFilters(filterStateTestVhost(), ImmutableList.of(
          new NamedFilterConfig("composite", parseComposite(compositeAnyWrapping(
              executeChain(statefulTypedConfig("req-reader", reqTypeUrl))))),
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG)));
      createAndDeliverClusterUpdates(xdsClient, cluster1);

      assertClusterResolutionResult(call1, cluster1);
      assertThat(testCall.methodDescriptor.getRequestMarshaller())
          .isNotSameInstanceAs(call1.methodDescriptor.getRequestMarshaller());
      assertThat(testCall.methodDescriptor.getResponseMarshaller())
          .isSameInstanceAs(call1.methodDescriptor.getResponseMarshaller());

      // Per-route override swaps to response-payload access only.
      VirtualHost respOverrideVhost = VirtualHost.create(
          "stateful-vhost", ImmutableList.of(expectedLdsResourceName),
          ImmutableList.of(Route.forAction(
              RouteMatch.withPathExactOnly(call1.getFullMethodNameForPath()),
              RouteAction.forCluster(cluster1, NO_HASH_POLICIES, null, null, false),
              ImmutableMap.of("composite", parseCompositeOverride(
                  executeChain(statefulTypedConfig("resp-reader", respTypeUrl)))))),
          NO_FILTER_OVERRIDES);
      xdsClient.deliverLdsUpdateWithFilters(respOverrideVhost, ImmutableList.of(
          new NamedFilterConfig("composite", parseComposite(compositeAnyWrapping(
              executeChain(statefulTypedConfig("req-reader", reqTypeUrl))))),
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG)));

      assertClusterResolutionResult(call1, cluster1);
      assertThat(testCall.methodDescriptor.getRequestMarshaller())
          .isSameInstanceAs(call1.methodDescriptor.getRequestMarshaller());
      assertThat(testCall.methodDescriptor.getResponseMarshaller())
          .isNotSameInstanceAs(call1.methodDescriptor.getResponseMarshaller());
    } finally {
      System.clearProperty("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER");
    }
  }
}
