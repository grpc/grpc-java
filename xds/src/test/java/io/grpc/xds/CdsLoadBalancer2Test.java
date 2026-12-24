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
import static io.grpc.xds.XdsLbPolicies.CLUSTER_IMPL_POLICY_NAME;
import static io.grpc.xds.XdsLbPolicies.PRIORITY_POLICY_NAME;
import static io.grpc.xds.XdsTestControlPlaneService.ADS_TYPE_URL_CDS;
import static io.grpc.xds.XdsTestControlPlaneService.ADS_TYPE_URL_EDS;
import static io.grpc.xds.XdsTestControlPlaneService.ADS_TYPE_URL_LDS;
import static io.grpc.xds.XdsTestControlPlaneService.ADS_TYPE_URL_LEDS;
import static io.grpc.xds.XdsTestControlPlaneService.ADS_TYPE_URL_RDS;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.xds.core.v3.CollectionEntry;
import com.github.xds.type.v3.TypedStruct;
import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.Struct;
import com.google.protobuf.UInt32Value;
import com.google.protobuf.Value;
import io.envoyproxy.envoy.config.cluster.v3.CircuitBreakers;
import io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.envoyproxy.envoy.config.cluster.v3.LoadBalancingPolicy;
import io.envoyproxy.envoy.config.cluster.v3.LoadBalancingPolicy.Policy;
import io.envoyproxy.envoy.config.cluster.v3.OutlierDetection;
import io.envoyproxy.envoy.config.core.v3.Address;
import io.envoyproxy.envoy.config.core.v3.AggregatedConfigSource;
import io.envoyproxy.envoy.config.core.v3.ConfigSource;
import io.envoyproxy.envoy.config.core.v3.GrpcService;
import io.envoyproxy.envoy.config.core.v3.HeaderValue;
import io.envoyproxy.envoy.config.core.v3.RoutingPriority;
import io.envoyproxy.envoy.config.core.v3.SelfConfigSource;
import io.envoyproxy.envoy.config.core.v3.SocketAddress;
import io.envoyproxy.envoy.config.core.v3.TransportSocket;
import io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig;
import io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.envoyproxy.envoy.config.endpoint.v3.Endpoint;
import io.envoyproxy.envoy.config.endpoint.v3.LbEndpoint;
import io.envoyproxy.envoy.config.endpoint.v3.LbEndpointCollection;
import io.envoyproxy.envoy.config.endpoint.v3.LedsClusterLocalityConfig;
import io.envoyproxy.envoy.config.endpoint.v3.LocalityLbEndpoints;
import io.envoyproxy.envoy.extensions.clusters.aggregate.v3.ClusterConfig;
import io.envoyproxy.envoy.extensions.grpc_service.call_credentials.access_token.v3.AccessTokenCredentials;
import io.envoyproxy.envoy.extensions.grpc_service.channel_credentials.insecure.v3.InsecureCredentials;
import io.envoyproxy.envoy.extensions.load_balancing_policies.autosharding.v3.Autosharding;
import io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.UpstreamTlsContext;
import io.grpc.Attributes;
import io.grpc.BindableService;
import io.grpc.ChannelCredentials;
import io.grpc.ChannelLogger;
import io.grpc.CompositeChannelCredentials;
import io.grpc.ConnectivityState;
import io.grpc.EquivalentAddressGroup;
import io.grpc.LoadBalancer;
import io.grpc.LoadBalancer.Helper;
import io.grpc.LoadBalancer.PickDetailsConsumer;
import io.grpc.LoadBalancer.PickResult;
import io.grpc.LoadBalancer.PickSubchannelArgs;
import io.grpc.LoadBalancer.ResolvedAddresses;
import io.grpc.LoadBalancer.SubchannelPicker;
import io.grpc.LoadBalancerProvider;
import io.grpc.LoadBalancerRegistry;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.NameResolver;
import io.grpc.NameResolverRegistry;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.Status.Code;
import io.grpc.StatusOr;
import io.grpc.SynchronizationContext;
import io.grpc.autosharding.AutoShardingAttributes;
import io.grpc.autosharding.ChannelFactory;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.internal.FakeClock;
import io.grpc.stub.StreamObserver;
import io.grpc.testing.GrpcCleanupRule;
import io.grpc.testing.protobuf.SimpleRequest;
import io.grpc.testing.protobuf.SimpleResponse;
import io.grpc.testing.protobuf.SimpleServiceGrpc;
import io.grpc.util.GracefulSwitchLoadBalancerAccessor;
import io.grpc.xds.CdsLoadBalancerProvider.CdsConfig;
import io.grpc.xds.ClusterImplLoadBalancerProvider.ClusterImplConfig;
import io.grpc.xds.client.BootstrapperImpl;
import io.grpc.xds.client.XdsClient;
import io.grpc.xds.internal.grpcservice.GrpcServiceConfig;
import io.grpc.xds.internal.security.CommonTlsContextTestsUtil;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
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

/**
 * Tests for {@link CdsLoadBalancer2}.
 */
@RunWith(JUnit4.class)
public class CdsLoadBalancer2Test {
  @Rule public final MockitoRule mocks = MockitoJUnit.rule();
  @Rule
  public final GrpcCleanupRule cleanupRule = new GrpcCleanupRule();

  private static final String SERVER_NAME = "example.com";
  private static final String CLUSTER = "cluster-foo.googleapis.com";
  private static final String EDS_SERVICE_NAME = "backend-service-1.googleapis.com";
  private static final String NODE_ID = "node-id";
  private static final String LEDS_NAME = "leds-collection-1";
  private static final String SHARDING_SERVICE_TARGET = "dns:///sharding.example.com";
  private final io.grpc.xds.EnvoyServerProtoData.UpstreamTlsContext upstreamTlsContext =
      CommonTlsContextTestsUtil.buildUpstreamTlsContext("cert-instance-name", true);
  private static final Cluster EDS_CLUSTER = Cluster.newBuilder()
      .setName(CLUSTER)
      .setType(Cluster.DiscoveryType.EDS)
      .setEdsClusterConfig(Cluster.EdsClusterConfig.newBuilder()
          .setServiceName(EDS_SERVICE_NAME)
          .setEdsConfig(ConfigSource.newBuilder()
            .setAds(AggregatedConfigSource.newBuilder())))
      .build();

  private final FakeClock fakeClock = new FakeClock();
  private final SynchronizationContext syncContext = new SynchronizationContext((t, e) -> {
    Throwables.throwIfUnchecked(e);
    throw new AssertionError(e);
  });
  private final LoadBalancerRegistry lbRegistry = new LoadBalancerRegistry();
  private final List<FakeLoadBalancer> childBalancers = new ArrayList<>();
  private final XdsTestControlPlaneService controlPlaneService = new XdsTestControlPlaneService();
  private final XdsClient xdsClient = XdsTestUtils.createXdsClient(
      Arrays.asList("control-plane.example.com"),
      serverInfo -> new GrpcXdsTransportFactory.GrpcXdsTransport(
          InProcessChannelBuilder
            .forName(serverInfo.target())
            .directExecutor()
            .build()),
      fakeClock);
  private XdsDependencyManager xdsDepManager;

  @Mock
  private Helper helper;
  @Captor
  private ArgumentCaptor<SubchannelPicker> pickerCaptor;
  private CdsLoadBalancer2 loadBalancer;
  private XdsConfig lastXdsConfig;
  private boolean savedEnableEndpointFallback;
  private boolean savedEnableAutosharding;
  private Function<GrpcServiceConfig, String> savedChannelFactoryKeyFunction;

  @Before
  public void setUp() throws Exception {
    lbRegistry.register(new FakeLoadBalancerProvider(PRIORITY_POLICY_NAME));
    lbRegistry.register(new FakeLoadBalancerProvider(CLUSTER_IMPL_POLICY_NAME));
    lbRegistry.register(new FakeLoadBalancerProvider("round_robin"));
    lbRegistry.register(new FakeLoadBalancerProvider("outlier_detection_experimental"));
    lbRegistry.register(
        new FakeLoadBalancerProvider("ring_hash_experimental", new RingHashLoadBalancerProvider()));
    lbRegistry.register(new FakeLoadBalancerProvider("least_request_experimental",
        new LeastRequestLoadBalancerProvider()));
    lbRegistry.register(new FakeLoadBalancerProvider("wrr_locality_experimental",
          new WrrLocalityLoadBalancerProvider()));
    when(helper.getSynchronizationContext()).thenReturn(syncContext);
    when(helper.getScheduledExecutorService()).thenReturn(fakeClock.getScheduledExecutorService());
    CdsLoadBalancerProvider cdsLoadBalancerProvider = new CdsLoadBalancerProvider(lbRegistry);
    lbRegistry.register(cdsLoadBalancerProvider);
    loadBalancer = (CdsLoadBalancer2) cdsLoadBalancerProvider.newLoadBalancer(helper);

    cleanupRule.register(InProcessServerBuilder
        .forName("control-plane.example.com")
        .addService(controlPlaneService)
        .directExecutor()
        .build()
        .start());

    NameResolver.Args nameResolverArgs = NameResolver.Args.newBuilder()
        .setDefaultPort(8080)
        .setProxyDetector((address) -> null)
        .setSynchronizationContext(syncContext)
        .setServiceConfigParser(mock(NameResolver.ServiceConfigParser.class))
        .setChannelLogger(mock(ChannelLogger.class))
        .setScheduledExecutorService(fakeClock.getScheduledExecutorService())
        .setNameResolverRegistry(new NameResolverRegistry())
        .build();

    xdsDepManager = new XdsDependencyManager(
        xdsClient,
        syncContext,
        SERVER_NAME,
        SERVER_NAME,
        nameResolverArgs);

    controlPlaneService.setXdsConfig(ADS_TYPE_URL_LDS, ImmutableMap.of(
        SERVER_NAME, ControlPlaneRule.buildClientListener(SERVER_NAME, "my-route")));
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_RDS, ImmutableMap.of(
        "my-route", XdsTestUtils.buildRouteConfiguration(SERVER_NAME, "my-route", CLUSTER)));
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_EDS, ImmutableMap.of(
        EDS_SERVICE_NAME, ControlPlaneRule.buildClusterLoadAssignment(
            "127.0.0.1", "", 1234, EDS_SERVICE_NAME)));

    savedEnableEndpointFallback = BootstrapperImpl.enableEndpointFallback;
    savedEnableAutosharding = XdsClusterResource.enableAutosharding;
    savedChannelFactoryKeyFunction = LoadBalancerConfigFactory.channelFactoryKeyFunction;
  }

  @After
  public void tearDown() {
    BootstrapperImpl.enableEndpointFallback = savedEnableEndpointFallback;
    XdsClusterResource.enableAutosharding = savedEnableAutosharding;
    LoadBalancerConfigFactory.channelFactoryKeyFunction = savedChannelFactoryKeyFunction;
    if (loadBalancer != null) {
      shutdownLoadBalancer();
    }
    assertThat(childBalancers).isEmpty();

    if (xdsDepManager != null) {
      xdsDepManager.shutdown();
    }
    xdsClient.shutdown();
  }

  private void shutdownLoadBalancer() {
    LoadBalancer lb = this.loadBalancer;
    this.loadBalancer = null; // Must avoid calling acceptResolvedAddresses after shutdown
    syncContext.execute(lb::shutdown);
  }

  @Test
  public void discoverTopLevelCluster() {
    Cluster cluster = Cluster.newBuilder()
        .setName(CLUSTER)
        .setType(Cluster.DiscoveryType.EDS)
        .setEdsClusterConfig(Cluster.EdsClusterConfig.newBuilder()
          .setServiceName(EDS_SERVICE_NAME)
          .setEdsConfig(ConfigSource.newBuilder()
            .setAds(AggregatedConfigSource.newBuilder())))
        .setLbPolicy(Cluster.LbPolicy.ROUND_ROBIN)
        .setLrsServer(ConfigSource.newBuilder()
          .setSelf(SelfConfigSource.getDefaultInstance()))
        .setCircuitBreakers(CircuitBreakers.newBuilder()
            .addThresholds(CircuitBreakers.Thresholds.newBuilder()
              .setPriority(RoutingPriority.DEFAULT)
              .setMaxRequests(UInt32Value.newBuilder().setValue(100))))
        .setTransportSocket(TransportSocket.newBuilder()
            .setName("envoy.transport_sockets.tls")
            .setTypedConfig(Any.pack(UpstreamTlsContext.newBuilder()
                .setCommonTlsContext(upstreamTlsContext.getCommonTlsContext())
                .build())))
        .setOutlierDetection(OutlierDetection.getDefaultInstance())
        .build();
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(CLUSTER, cluster));
    startXdsDepManager();

    verify(helper, never()).updateBalancingState(eq(ConnectivityState.TRANSIENT_FAILURE), any());
    assertThat(childBalancers).hasSize(1);
    FakeLoadBalancer childBalancer = Iterables.getOnlyElement(childBalancers);
    assertThat(childBalancer.name).isEqualTo(PRIORITY_POLICY_NAME);
  }

  @Test
  public void edsCluster_ledsCollection_resolvesEndpoints() {
    BootstrapperImpl.enableEndpointFallback = true;
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(CLUSTER, EDS_CLUSTER));
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_EDS,
        ImmutableMap.of(EDS_SERVICE_NAME, edsWithLeds(LEDS_NAME)));
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_LEDS, ImmutableMap.of(
        LEDS_NAME, LbEndpointCollection.newBuilder()
            .addEntries(inlineLbEndpoint("127.0.0.5", 1234))
            .build()));

    startXdsDepManager();

    verify(helper, never()).updateBalancingState(eq(ConnectivityState.TRANSIENT_FAILURE), any());
    FakeLoadBalancer childBalancer = Iterables.getOnlyElement(childBalancers);
    assertThat(childBalancer.addresses).hasSize(1);
    assertThat(Iterables.getOnlyElement(childBalancer.addresses).getAddresses())
        .containsExactly(new InetSocketAddress("127.0.0.5", 1234));
  }

  @Test
  public void edsCluster_ledsCollectionEmpty_localityUnreachable() {
    BootstrapperImpl.enableEndpointFallback = true;
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(CLUSTER, EDS_CLUSTER));
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_EDS,
        ImmutableMap.of(EDS_SERVICE_NAME, edsWithLeds(LEDS_NAME)));
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_LEDS,
        ImmutableMap.of(LEDS_NAME, LbEndpointCollection.getDefaultInstance()));

    startXdsDepManager();

    verify(helper).updateBalancingState(
        eq(ConnectivityState.TRANSIENT_FAILURE), pickerCaptor.capture());
    assertPickerStatus(pickerCaptor.getValue(), Status.UNAVAILABLE
        .withDescription("No usable endpoint from cluster: " + CLUSTER));
    assertThat(childBalancers).isEmpty();
  }

  @Test
  public void edsCluster_ledsCollectionNotFound_localityUnreachable() {
    BootstrapperImpl.enableEndpointFallback = true;
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(CLUSTER, EDS_CLUSTER));
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_EDS,
        ImmutableMap.of(EDS_SERVICE_NAME, edsWithLeds(LEDS_NAME)));
    // The control plane never sends the referenced LbEndpointCollection resource.

    startXdsDepManager();

    verify(helper).updateBalancingState(
        eq(ConnectivityState.TRANSIENT_FAILURE), pickerCaptor.capture());
    assertPickerStatus(pickerCaptor.getValue(), Status.UNAVAILABLE
        .withDescription("No usable endpoint from cluster: " + CLUSTER));
    assertThat(childBalancers).isEmpty();
  }

  /**
   * XdsDependencyManager always puts an entry in the collection map for every collection a locality
   * refers to, but the locality must still be treated as unreachable if that ever stops holding.
   */
  @Test
  public void edsCluster_ledsCollectionAbsentFromConfig_localityUnreachable() {
    BootstrapperImpl.enableEndpointFallback = true;
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(CLUSTER, EDS_CLUSTER));
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_EDS,
        ImmutableMap.of(EDS_SERVICE_NAME, edsWithLeds(LEDS_NAME)));
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_LEDS, ImmutableMap.of(
        LEDS_NAME, LbEndpointCollection.newBuilder()
            .addEntries(inlineLbEndpoint("127.0.0.5", 1234))
            .build()));
    startXdsDepManager();

    // Re-deliver the published config with the collection dropped from the endpoint config.
    XdsConfig.XdsClusterConfig clusterConfig = lastXdsConfig.getClusters().get(CLUSTER).getValue();
    XdsConfig.XdsClusterConfig.EndpointConfig endpointConfig =
        (XdsConfig.XdsClusterConfig.EndpointConfig) clusterConfig.getChildren();
    XdsConfig strippedConfig = new XdsConfig.XdsConfigBuilder()
        .setListener(lastXdsConfig.getListener())
        .setRoute(lastXdsConfig.getRoute())
        .setVirtualHost(lastXdsConfig.getVirtualHost())
        .addCluster(CLUSTER, StatusOr.fromValue(new XdsConfig.XdsClusterConfig(
            CLUSTER, clusterConfig.getClusterResource(),
            new XdsConfig.XdsClusterConfig.EndpointConfig(endpointConfig.getEndpoint()))))
        .build();

    // Delivered from the synchronization context, as the resolver does.
    syncContext.execute(() -> loadBalancer.acceptResolvedAddresses(ResolvedAddresses.newBuilder()
        .setAddresses(Collections.emptyList())
        .setAttributes(Attributes.newBuilder()
            .set(XdsAttributes.XDS_CONFIG, strippedConfig)
            .set(XdsAttributes.XDS_CLUSTER_SUBSCRIPT_REGISTRY, xdsDepManager)
            .build())
        .setLoadBalancingPolicyConfig(new CdsConfig(CLUSTER))
        .build()));

    // An empty address list fails the cluster via the picker (see CdsLoadBalancer2.fail()).
    verify(helper).updateBalancingState(
        eq(ConnectivityState.TRANSIENT_FAILURE), pickerCaptor.capture());
    assertPickerStatus(pickerCaptor.getValue(), Status.UNAVAILABLE
        .withDescription("No usable endpoint from cluster: " + CLUSTER));
    assertThat(childBalancers).isEmpty();
  }

  private static ClusterLoadAssignment edsWithLeds(String collectionName) {
    return ClusterLoadAssignment.newBuilder()
        .setClusterName(EDS_SERVICE_NAME)
        .addEndpoints(LocalityLbEndpoints.newBuilder()
            .setLoadBalancingWeight(UInt32Value.of(10))
            .setPriority(0)
            .setLedsClusterLocalityConfig(LedsClusterLocalityConfig.newBuilder()
                .setLedsConfig(ConfigSource.newBuilder()
                    .setSelf(SelfConfigSource.getDefaultInstance()))
                .setLedsCollectionName(collectionName)))
        .build();
  }

  private static CollectionEntry inlineLbEndpoint(String address, int port) {
    return CollectionEntry.newBuilder()
        .setInlineEntry(CollectionEntry.InlineEntry.newBuilder()
            .setResource(Any.pack(LbEndpoint.newBuilder()
                .setEndpoint(Endpoint.newBuilder()
                    .setAddress(Address.newBuilder()
                        .setSocketAddress(SocketAddress.newBuilder()
                            .setAddress(address)
                            .setPortValue(port))))
                .build())))
        .build();
  }

  @Test
  public void nonAggregateCluster_resourceNotExist_returnErrorPicker() {
    startXdsDepManager();
    verify(helper).updateBalancingState(
        eq(ConnectivityState.TRANSIENT_FAILURE), pickerCaptor.capture());
    String expectedDescription = "Error retrieving CDS resource " + CLUSTER
        + " nodeID: " + NODE_ID
        + ": NOT_FOUND: Timed out waiting for resource " + CLUSTER + " from xDS server";
    Status unavailable = Status.UNAVAILABLE.withDescription(expectedDescription);
    assertPickerStatus(pickerCaptor.getValue(), unavailable);
    assertThat(childBalancers).isEmpty();
  }

  @Test
  public void nonAggregateCluster_resourceUpdate() {
    lbRegistry.register(new PriorityLoadBalancerProvider());
    Cluster cluster = EDS_CLUSTER.toBuilder()
        .setCircuitBreakers(CircuitBreakers.newBuilder()
            .addThresholds(CircuitBreakers.Thresholds.newBuilder()
              .setPriority(RoutingPriority.DEFAULT)
              .setMaxRequests(UInt32Value.newBuilder().setValue(100))))
        .build();
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(CLUSTER, cluster));
    startXdsDepManager();

    verify(helper, never()).updateBalancingState(eq(ConnectivityState.TRANSIENT_FAILURE), any());
    assertThat(childBalancers).hasSize(1);
    FakeLoadBalancer childBalancer = Iterables.getOnlyElement(childBalancers);
    ClusterImplConfig childLbConfig = (ClusterImplConfig) childBalancer.config;
    assertThat(childLbConfig.cluster).isEqualTo(CLUSTER);
    assertThat(childLbConfig.maxConcurrentRequests).isEqualTo(100L);

    cluster = EDS_CLUSTER.toBuilder()
        .setCircuitBreakers(CircuitBreakers.newBuilder()
            .addThresholds(CircuitBreakers.Thresholds.newBuilder()
              .setPriority(RoutingPriority.DEFAULT)
              .setMaxRequests(UInt32Value.newBuilder().setValue(200))))
        .build();
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(CLUSTER, cluster));
    verify(helper, never()).updateBalancingState(eq(ConnectivityState.TRANSIENT_FAILURE), any());
    assertThat(childBalancers).hasSize(1);
    childBalancer = Iterables.getOnlyElement(childBalancers);
    childLbConfig = (ClusterImplConfig) childBalancer.config;
    assertThat(childLbConfig.maxConcurrentRequests).isEqualTo(200L);
  }

  @Test
  public void nonAggregateCluster_addsBackendServiceAttributeAndPickDetailsLabel() {
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(CLUSTER, EDS_CLUSTER));
    startXdsDepManager();

    FakeLoadBalancer childBalancer = Iterables.getOnlyElement(childBalancers);
    assertThat(childBalancer.attributes.get(NameResolver.ATTR_BACKEND_SERVICE)).isEqualTo(CLUSTER);
    childBalancer.deliverSubchannelState(PickResult.withNoResult(), ConnectivityState.READY);

    verify(helper).updateBalancingState(eq(ConnectivityState.READY), pickerCaptor.capture());
    PickDetailsConsumer detailsConsumer = mock(PickDetailsConsumer.class);
    PickResult result =
        pickerCaptor.getValue().pickSubchannel(newPickSubchannelArgs(detailsConsumer));

    assertThat(result.getStatus().isOk()).isTrue();
    verify(detailsConsumer).addOptionalLabel("grpc.lb.backend_service", CLUSTER);
  }

  @Test
  public void nonAggregateCluster_resourceRevoked() {
    lbRegistry.register(new PriorityLoadBalancerProvider());
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(CLUSTER, EDS_CLUSTER));
    startXdsDepManager();

    verify(helper, never()).updateBalancingState(eq(ConnectivityState.TRANSIENT_FAILURE), any());
    assertThat(childBalancers).hasSize(1);
    FakeLoadBalancer childBalancer = Iterables.getOnlyElement(childBalancers);
    ClusterImplConfig childLbConfig = (ClusterImplConfig) childBalancer.config;
    assertThat(childLbConfig.cluster).isEqualTo(CLUSTER);

    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of());

    assertThat(childBalancer.shutdown).isTrue();
    String expectedDescription = "Error retrieving CDS resource " + CLUSTER
        + " nodeID: " + NODE_ID
        + ": NOT_FOUND: Resource " + CLUSTER + " does not exist";
    Status unavailable = Status.UNAVAILABLE.withDescription(expectedDescription);
    verify(helper).updateBalancingState(
        eq(ConnectivityState.TRANSIENT_FAILURE), pickerCaptor.capture());
    assertPickerStatus(pickerCaptor.getValue(), unavailable);
    assertThat(childBalancer.shutdown).isTrue();
    assertThat(childBalancers).isEmpty();
  }

  @Test
  public void dynamicCluster() {
    String clusterName = "cluster2";
    Cluster cluster = EDS_CLUSTER.toBuilder()
        .setName(clusterName)
        .build();
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        clusterName, cluster,
        CLUSTER, Cluster.newBuilder().setName(CLUSTER).build()));
    startXdsDepManager(new CdsConfig(clusterName, /*dynamic=*/ true));

    verify(helper, never()).updateBalancingState(eq(ConnectivityState.TRANSIENT_FAILURE), any());
    assertThat(childBalancers).hasSize(1);
    FakeLoadBalancer childBalancer = Iterables.getOnlyElement(childBalancers);
    assertThat(childBalancer.name).isEqualTo(PRIORITY_POLICY_NAME);

    assertThat(this.lastXdsConfig.getClusters()).containsKey(clusterName);
    shutdownLoadBalancer();
    assertThat(this.lastXdsConfig.getClusters()).doesNotContainKey(clusterName);
  }

  @Test
  public void discoverDynamicCluster_pending_emitsToken() {
    String clusterName = "cluster2";
    CdsConfig cdsConfig = new CdsConfig(clusterName, /*dynamic=*/ true);
    
    XdsConfig xdsConfig = new XdsConfig(null, null, null, ImmutableMap.of());
    
    loadBalancer.acceptResolvedAddresses(ResolvedAddresses.newBuilder()
        .setAddresses(Collections.emptyList())
        .setAttributes(Attributes.newBuilder()
          .set(XdsAttributes.XDS_CONFIG, xdsConfig)
          .set(
              XdsAttributes.XDS_CLUSTER_SUBSCRIPT_REGISTRY,
              new XdsConfig.XdsClusterSubscriptionRegistry() {
                @Override
                public XdsConfig.Subscription subscribeToCluster(String clusterName) {
                  return mock(XdsConfig.Subscription.class);
                }
              })
          .build())
        .setLoadBalancingPolicyConfig(cdsConfig)
        .build());
        
    verify(helper).updateBalancingState(eq(ConnectivityState.CONNECTING), pickerCaptor.capture());
    PickResult result = pickerCaptor.getValue().pickSubchannel(mock(PickSubchannelArgs.class));
    assertThat(result.getDelayType()).isEqualTo("cds_dynamic_discovery");
    assertThat(result.getDelayReason())
        .isEqualTo("waiting for CDS resource definition for cluster cluster2");
  }

  @Test
  public void discoverAggregateCluster_createsPriorityLbPolicy() {
    CdsLoadBalancerProvider cdsLoadBalancerProvider = new CdsLoadBalancerProvider(lbRegistry);
    lbRegistry.register(cdsLoadBalancerProvider);
    loadBalancer = (CdsLoadBalancer2) cdsLoadBalancerProvider.newLoadBalancer(helper);

    String cluster1 = "cluster-01.googleapis.com";
    String cluster2 = "cluster-02.googleapis.com";
    String cluster3 = "cluster-03.googleapis.com";
    String cluster4 = "cluster-04.googleapis.com";
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        // CLUSTER (aggr.) -> [cluster1 (aggr.), cluster2 (logical DNS), cluster3 (EDS)]
        CLUSTER, Cluster.newBuilder()
          .setName(CLUSTER)
          .setClusterType(Cluster.CustomClusterType.newBuilder()
            .setName("envoy.clusters.aggregate")
            .setTypedConfig(Any.pack(ClusterConfig.newBuilder()
                .addClusters(cluster1)
                .addClusters(cluster2)
                .addClusters(cluster3)
                .build())))
          .setLbPolicy(Cluster.LbPolicy.RING_HASH)
          .build(),
        // cluster1 (aggr.) -> [cluster3 (EDS), cluster4 (EDS)]
        cluster1, Cluster.newBuilder()
          .setName(cluster1)
          .setClusterType(Cluster.CustomClusterType.newBuilder()
            .setName("envoy.clusters.aggregate")
            .setTypedConfig(Any.pack(ClusterConfig.newBuilder()
                .addClusters(cluster3)
                .addClusters(cluster4)
                .build())))
          .build(),
        cluster2, Cluster.newBuilder()
          .setName(cluster2)
          .setType(Cluster.DiscoveryType.LOGICAL_DNS)
          .setLoadAssignment(ClusterLoadAssignment.newBuilder()
            .addEndpoints(LocalityLbEndpoints.newBuilder()
              .addLbEndpoints(LbEndpoint.newBuilder()
                .setEndpoint(Endpoint.newBuilder()
                  .setAddress(Address.newBuilder()
                    .setSocketAddress(SocketAddress.newBuilder()
                      .setAddress("dns.example.com")
                      .setPortValue(1111)))))))
          .build(),
        cluster3, EDS_CLUSTER.toBuilder()
            .setName(cluster3)
            .setCircuitBreakers(CircuitBreakers.newBuilder()
                .addThresholds(CircuitBreakers.Thresholds.newBuilder()
                  .setPriority(RoutingPriority.DEFAULT)
                  .setMaxRequests(UInt32Value.newBuilder().setValue(100))))
            .build(),
        cluster4, EDS_CLUSTER.toBuilder().setName(cluster4).build()));
    startXdsDepManager();

    verify(helper, never()).updateBalancingState(eq(ConnectivityState.TRANSIENT_FAILURE), any());
    assertThat(childBalancers).hasSize(1);
    FakeLoadBalancer childBalancer = Iterables.getOnlyElement(childBalancers);
    assertThat(childBalancer.name).isEqualTo(PRIORITY_POLICY_NAME);
    PriorityLoadBalancerProvider.PriorityLbConfig childLbConfig =
            (PriorityLoadBalancerProvider.PriorityLbConfig) childBalancer.config;
    assertThat(childLbConfig.priorities).hasSize(3);
    assertThat(childLbConfig.priorities.get(0)).isEqualTo(cluster3);
    assertThat(childLbConfig.priorities.get(1)).isEqualTo(cluster4);
    assertThat(childLbConfig.priorities.get(2)).isEqualTo(cluster2);
    assertThat(childLbConfig.childConfigs).hasSize(3);
    PriorityLoadBalancerProvider.PriorityLbConfig.PriorityChildConfig childConfig3 =
            childLbConfig.childConfigs.get(cluster3);
    assertThat(
        GracefulSwitchLoadBalancerAccessor.getChildProvider(childConfig3.childConfig)
            .getPolicyName())
        .isEqualTo("cds_experimental");
    PriorityLoadBalancerProvider.PriorityLbConfig.PriorityChildConfig childConfig4 =
        childLbConfig.childConfigs.get(cluster4);
    assertThat(
        GracefulSwitchLoadBalancerAccessor.getChildProvider(childConfig4.childConfig)
            .getPolicyName())
        .isEqualTo("cds_experimental");
    PriorityLoadBalancerProvider.PriorityLbConfig.PriorityChildConfig childConfig2 =
            childLbConfig.childConfigs.get(cluster2);
    assertThat(
        GracefulSwitchLoadBalancerAccessor.getChildProvider(childConfig2.childConfig)
            .getPolicyName())
        .isEqualTo("cds_experimental");
  }

  @Test
  public void aggregateCluster_doesNotAddBackendServiceAttributeAndPickDetailsLabelFromRoot() {
    String cluster1 = "cluster-01.googleapis.com";
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        // CLUSTER (aggr.) -> [cluster1 (EDS)]
        CLUSTER, Cluster.newBuilder()
          .setName(CLUSTER)
          .setClusterType(Cluster.CustomClusterType.newBuilder()
            .setName("envoy.clusters.aggregate")
            .setTypedConfig(Any.pack(ClusterConfig.newBuilder()
                .addClusters(cluster1)
                .build())))
          .build(),
        cluster1, EDS_CLUSTER.toBuilder().setName(cluster1).build()));
    startXdsDepManager();

    FakeLoadBalancer childBalancer = Iterables.getOnlyElement(childBalancers);
    assertThat(childBalancer.attributes.get(NameResolver.ATTR_BACKEND_SERVICE)).isNull();
    childBalancer.deliverSubchannelState(PickResult.withNoResult(), ConnectivityState.READY);

    verify(helper).updateBalancingState(eq(ConnectivityState.READY), pickerCaptor.capture());
    PickDetailsConsumer detailsConsumer = mock(PickDetailsConsumer.class);
    PickResult result =
        pickerCaptor.getValue().pickSubchannel(newPickSubchannelArgs(detailsConsumer));

    assertThat(result.getStatus().isOk()).isTrue();
    verify(detailsConsumer, never()).addOptionalLabel(eq("grpc.lb.backend_service"), any());
  }

  @Test
  public void aggregateCluster_leafAddsBackendServicePickDetailsLabel() {
    lbRegistry.register(new PriorityLoadBalancerProvider());
    CdsLoadBalancerProvider cdsLoadBalancerProvider = new CdsLoadBalancerProvider(lbRegistry);
    lbRegistry.register(cdsLoadBalancerProvider);
    loadBalancer = (CdsLoadBalancer2) cdsLoadBalancerProvider.newLoadBalancer(helper);

    String cluster1 = "cluster-01.googleapis.com";
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        // CLUSTER (aggr.) -> [cluster1 (EDS)]
        CLUSTER, Cluster.newBuilder()
          .setName(CLUSTER)
          .setClusterType(Cluster.CustomClusterType.newBuilder()
            .setName("envoy.clusters.aggregate")
            .setTypedConfig(Any.pack(ClusterConfig.newBuilder()
                .addClusters(cluster1)
                .build())))
          .build(),
        cluster1, EDS_CLUSTER.toBuilder().setName(cluster1).build()));
    startXdsDepManager();

    FakeLoadBalancer childBalancer = Iterables.getOnlyElement(childBalancers);
    ClusterImplConfig clusterImplConfig = (ClusterImplConfig) childBalancer.config;
    assertThat(clusterImplConfig.cluster).isEqualTo(cluster1);
    assertThat(childBalancer.attributes.get(NameResolver.ATTR_BACKEND_SERVICE))
        .isEqualTo(cluster1);
    childBalancer.deliverSubchannelState(PickResult.withNoResult(), ConnectivityState.READY);

    verify(helper).updateBalancingState(eq(ConnectivityState.READY), pickerCaptor.capture());
    PickDetailsConsumer detailsConsumer = mock(PickDetailsConsumer.class);
    PickResult result =
        pickerCaptor.getValue().pickSubchannel(newPickSubchannelArgs(detailsConsumer));

    assertThat(result.getStatus().isOk()).isTrue();
    verify(detailsConsumer).addOptionalLabel("grpc.lb.backend_service", cluster1);
    verify(detailsConsumer, never()).addOptionalLabel("grpc.lb.backend_service", CLUSTER);
  }

  @Test
  // Both priorities will get tried using real priority LB policy.
  public void discoverAggregateCluster_testChildCdsLbPolicyParsing() {
    lbRegistry.register(new PriorityLoadBalancerProvider());
    CdsLoadBalancerProvider cdsLoadBalancerProvider = new CdsLoadBalancerProvider(lbRegistry);
    lbRegistry.register(cdsLoadBalancerProvider);
    loadBalancer = (CdsLoadBalancer2) cdsLoadBalancerProvider.newLoadBalancer(helper);

    String cluster1 = "cluster-01.googleapis.com";
    String cluster2 = "cluster-02.googleapis.com";
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        // CLUSTER (aggr.) -> [cluster1 (EDS), cluster2 (EDS)]
        CLUSTER, Cluster.newBuilder()
            .setName(CLUSTER)
            .setClusterType(Cluster.CustomClusterType.newBuilder()
                .setName("envoy.clusters.aggregate")
                .setTypedConfig(Any.pack(ClusterConfig.newBuilder()
                    .addClusters(cluster1)
                    .addClusters(cluster2)
                    .build())))
            .build(),
        cluster1, EDS_CLUSTER.toBuilder().setName(cluster1).build(),
        cluster2, EDS_CLUSTER.toBuilder().setName(cluster2).build()));
    startXdsDepManager();

    verify(helper, never()).updateBalancingState(eq(ConnectivityState.TRANSIENT_FAILURE), any());
    assertThat(childBalancers).hasSize(2);
    ClusterImplConfig cluster1ImplConfig =
        (ClusterImplConfig) childBalancers.get(0).config;
    assertThat(cluster1ImplConfig.cluster)
        .isEqualTo("cluster-01.googleapis.com");
    assertThat(cluster1ImplConfig.edsServiceName)
        .isEqualTo("backend-service-1.googleapis.com");
    assertThat(childBalancers.get(0).attributes.get(NameResolver.ATTR_BACKEND_SERVICE))
        .isEqualTo(cluster1);
    ClusterImplConfig cluster2ImplConfig =
        (ClusterImplConfig) childBalancers.get(1).config;
    assertThat(cluster2ImplConfig.cluster)
        .isEqualTo("cluster-02.googleapis.com");
    assertThat(cluster2ImplConfig.edsServiceName)
        .isEqualTo("backend-service-1.googleapis.com");
    assertThat(childBalancers.get(1).attributes.get(NameResolver.ATTR_BACKEND_SERVICE))
        .isEqualTo(cluster2);
  }

  @Test
  public void aggregateCluster_noChildren() {
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        // CLUSTER (aggr.) -> []
        CLUSTER, Cluster.newBuilder()
          .setName(CLUSTER)
          .setClusterType(Cluster.CustomClusterType.newBuilder()
            .setName("envoy.clusters.aggregate")
            .setTypedConfig(Any.pack(ClusterConfig.newBuilder()
                .build())))
          .build()));
    startXdsDepManager();

    verify(helper)
        .updateBalancingState(eq(ConnectivityState.TRANSIENT_FAILURE), pickerCaptor.capture());
    PickResult result = pickerCaptor.getValue().pickSubchannel(mock(PickSubchannelArgs.class));
    Status actualStatus = result.getStatus();
    assertThat(actualStatus.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(actualStatus.getDescription())
        .contains("aggregate ClusterConfig.clusters must not be empty");
    assertThat(childBalancers).isEmpty();
  }

  @Test
  public void aggregateCluster_noNonAggregateClusterExits_returnErrorPicker() {
    lbRegistry.register(new PriorityLoadBalancerProvider());
    CdsLoadBalancerProvider cdsLoadBalancerProvider = new CdsLoadBalancerProvider(lbRegistry);
    lbRegistry.register(cdsLoadBalancerProvider);
    loadBalancer = (CdsLoadBalancer2) cdsLoadBalancerProvider.newLoadBalancer(helper);

    String cluster1 = "cluster-01.googleapis.com";
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        // CLUSTER (aggr.) -> [cluster1 (missing)]
        CLUSTER, Cluster.newBuilder()
          .setName(CLUSTER)
          .setClusterType(Cluster.CustomClusterType.newBuilder()
            .setName("envoy.clusters.aggregate")
            .setTypedConfig(Any.pack(ClusterConfig.newBuilder()
                .addClusters(cluster1)
                .build())))
          .setLbPolicy(Cluster.LbPolicy.RING_HASH)
          .build()));
    startXdsDepManager();

    verify(helper).updateBalancingState(
        eq(ConnectivityState.TRANSIENT_FAILURE), pickerCaptor.capture());
    String expectedDescription = "Error retrieving CDS resource " + cluster1
        + " nodeID: " + NODE_ID
        + ": NOT_FOUND: Timed out waiting for resource " + cluster1 + " from xDS server";
    Status status = Status.UNAVAILABLE.withDescription(expectedDescription);
    assertPickerStatus(pickerCaptor.getValue(), status);
    assertThat(childBalancers).isEmpty();
  }

  @Test
  public void handleNameResolutionErrorFromUpstream_beforeChildLbCreated_failingPicker() {
    Status status = Status.UNAVAILABLE.withDescription("unreachable");
    loadBalancer.handleNameResolutionError(status);
    verify(helper).updateBalancingState(
        eq(ConnectivityState.TRANSIENT_FAILURE), pickerCaptor.capture());
    assertPickerStatus(pickerCaptor.getValue(), status);
  }

  @Test
  public void handleNameResolutionErrorFromUpstream_afterChildLbCreated_fallThrough() {
    Cluster cluster = Cluster.newBuilder()
        .setName(CLUSTER)
        .setType(Cluster.DiscoveryType.EDS)
        .setEdsClusterConfig(Cluster.EdsClusterConfig.newBuilder()
          .setServiceName(EDS_SERVICE_NAME)
          .setEdsConfig(ConfigSource.newBuilder()
            .setAds(AggregatedConfigSource.newBuilder())))
        .build();
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(CLUSTER, cluster));
    startXdsDepManager();
    verify(helper, never()).updateBalancingState(eq(ConnectivityState.TRANSIENT_FAILURE), any());
    FakeLoadBalancer childBalancer = Iterables.getOnlyElement(childBalancers);
    assertThat(childBalancer.shutdown).isFalse();

    loadBalancer.handleNameResolutionError(Status.UNAVAILABLE.withDescription("unreachable"));
    assertThat(childBalancer.upstreamError.getCode()).isEqualTo(Code.UNAVAILABLE);
    assertThat(childBalancer.upstreamError.getDescription()).isEqualTo("unreachable");
    verify(helper).updateBalancingState(
        eq(ConnectivityState.CONNECTING), any(SubchannelPicker.class));
  }

  @Test
  public void unknownLbProvider() {
    Cluster cluster = Cluster.newBuilder()
        .setName(CLUSTER)
        .setType(Cluster.DiscoveryType.EDS)
        .setEdsClusterConfig(Cluster.EdsClusterConfig.newBuilder()
          .setServiceName(EDS_SERVICE_NAME)
          .setEdsConfig(ConfigSource.newBuilder()
            .setAds(AggregatedConfigSource.newBuilder())))
        .setLoadBalancingPolicy(LoadBalancingPolicy.newBuilder()
            .addPolicies(Policy.newBuilder()
              .setTypedExtensionConfig(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(TypedStruct.newBuilder()
                    .setTypeUrl("type.googleapis.com/unknownLb")
                    .setValue(Struct.getDefaultInstance())
                    .build())))))
        .build();
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(CLUSTER, cluster));
    startXdsDepManager();
    verify(helper).updateBalancingState(
        eq(ConnectivityState.TRANSIENT_FAILURE), pickerCaptor.capture());
    PickResult result =
        pickerCaptor.getValue().pickSubchannel(
            newPickSubchannelArgs(mock(PickDetailsConsumer.class)));
    Status actualStatus = result.getStatus();
    assertThat(actualStatus.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(actualStatus.getDescription()).contains("Invalid LoadBalancingPolicy");
  }

  @Test
  public void invalidLbConfig() {
    Cluster cluster = Cluster.newBuilder()
        .setName(CLUSTER)
        .setType(Cluster.DiscoveryType.EDS)
        .setEdsClusterConfig(Cluster.EdsClusterConfig.newBuilder()
          .setServiceName(EDS_SERVICE_NAME)
          .setEdsConfig(ConfigSource.newBuilder()
            .setAds(AggregatedConfigSource.newBuilder())))
        .setLoadBalancingPolicy(LoadBalancingPolicy.newBuilder()
            .addPolicies(Policy.newBuilder()
              .setTypedExtensionConfig(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(TypedStruct.newBuilder()
                    .setTypeUrl("type.googleapis.com/ring_hash_experimental")
                    .setValue(Struct.newBuilder()
                      .putFields("minRingSize", Value.newBuilder().setNumberValue(-1).build()))
                    .build())))))
        .build();
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(CLUSTER, cluster));
    startXdsDepManager();
    verify(helper).updateBalancingState(
        eq(ConnectivityState.TRANSIENT_FAILURE), pickerCaptor.capture());
    PickResult result =
        pickerCaptor.getValue().pickSubchannel(
            newPickSubchannelArgs(mock(PickDetailsConsumer.class)));
    Status actualStatus = result.getStatus();
    assertThat(actualStatus.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(actualStatus.getDescription()).contains("Invalid 'minRingSize'");
  }

  @Test
  public void grpcServiceInLbPolicy_childGetsAChannelFactoryForIt() {
    XdsClusterResource.enableAutosharding = true;
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        CLUSTER, autoshardingCluster(shardingService())));
    startXdsDepManager();
    ManagedChannel channel = stubResolvingOobChannel();

    ChannelFactory.ChannelLease lease =
        createChannel(childChannelFactory(), clusterGrpcService().getKey());

    assertThat(lease.channel()).isSameInstanceAs(channel);
    ArgumentCaptor<ChannelCredentials> credsCaptor =
        ArgumentCaptor.forClass(ChannelCredentials.class);
    verify(helper).createResolvingOobChannelBuilder(
        eq(SHARDING_SERVICE_TARGET), credsCaptor.capture());
    assertThat(credsCaptor.getValue()).isSameInstanceAs(
        clusterGrpcService().getValue().googleGrpc().configuredChannelCredentials()
            .channelCredentials());
  }

  @Test
  public void grpcServiceWithCallCredentials_channelGetsCompositeCredentials() {
    XdsClusterResource.enableAutosharding = true;
    GrpcService.Builder grpcService = shardingService();
    grpcService.getGoogleGrpcBuilder().addCallCredentialsPlugin(
        Any.pack(AccessTokenCredentials.newBuilder().setToken("token").build()));
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        CLUSTER, autoshardingCluster(grpcService)));
    startXdsDepManager();
    stubResolvingOobChannel();

    createChannel(childChannelFactory(), clusterGrpcService().getKey());

    ArgumentCaptor<ChannelCredentials> credsCaptor =
        ArgumentCaptor.forClass(ChannelCredentials.class);
    verify(helper).createResolvingOobChannelBuilder(
        eq(SHARDING_SERVICE_TARGET), credsCaptor.capture());
    CompositeChannelCredentials creds = (CompositeChannelCredentials) credsCaptor.getValue();
    GrpcServiceConfig.GoogleGrpcConfig googleGrpc = clusterGrpcService().getValue().googleGrpc();
    assertThat(creds.getChannelCredentials())
        .isSameInstanceAs(googleGrpc.configuredChannelCredentials().channelCredentials());
    assertThat(creds.getCallCredentials()).isSameInstanceAs(googleGrpc.callCredentials().get());
  }

  @Test
  public void grpcServiceWithInitialMetadata_channelSendsIt() throws Exception {
    XdsClusterResource.enableAutosharding = true;
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        CLUSTER, autoshardingCluster(shardingService()
            .addInitialMetadata(HeaderValue.newBuilder().setKey("x-tenant").setValue("tenant-1"))
            .addInitialMetadata(HeaderValue.newBuilder()
                .setKey("x-token-bin").setRawValue(ByteString.copyFromUtf8("token"))))));
    startXdsDepManager();
    AtomicReference<Metadata> receivedHeaders = new AtomicReference<>();
    doReturn(InProcessChannelBuilder.forName(startHeaderRecordingServer(receivedHeaders))
            .directExecutor())
        .when(helper).createResolvingOobChannelBuilder(any(), any(ChannelCredentials.class));

    ChannelFactory.ChannelLease lease =
        createChannel(childChannelFactory(), clusterGrpcService().getKey());
    SimpleServiceGrpc.newBlockingStub(lease.channel()).unaryRpc(SimpleRequest.getDefaultInstance());

    assertThat(receivedHeaders.get().get(
        Metadata.Key.of("x-tenant", Metadata.ASCII_STRING_MARSHALLER))).isEqualTo("tenant-1");
    assertThat(receivedHeaders.get().get(
        Metadata.Key.of("x-token-bin", Metadata.BINARY_BYTE_MARSHALLER)))
        .isEqualTo("token".getBytes(UTF_8));
  }

  @Test
  public void toMetadata_keyDecidesBetweenAsciiAndBinary() {
    // An ASCII header's value may be in rawValue, the field that gRFC A102 reads first.
    Metadata metadata = CdsLoadBalancer2.toMetadata(Arrays.asList(
        io.grpc.xds.internal.grpcservice.HeaderValue.create(
            "x-tenant", ByteString.copyFromUtf8("tenant-1")),
        io.grpc.xds.internal.grpcservice.HeaderValue.create(
            "x-token-bin", ByteString.copyFromUtf8("token"))));

    assertThat(metadata.get(Metadata.Key.of("x-tenant", Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("tenant-1");
    assertThat(metadata.get(Metadata.Key.of("x-token-bin", Metadata.BINARY_BYTE_MARSHALLER)))
        .isEqualTo("token".getBytes(UTF_8));
  }

  @Test
  public void noGrpcServiceInLbPolicy_childGetsNoChannelFactory() {
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(CLUSTER, EDS_CLUSTER));
    startXdsDepManager();

    FakeLoadBalancer childBalancer = Iterables.getOnlyElement(childBalancers);
    assertThat(childBalancer.attributes.get(AutoShardingAttributes.ATTR_CHANNEL_FACTORY)).isNull();
  }

  @Test
  public void clusterUpdateWithoutTheGrpcService_removesItFromTheChannelFactory() {
    XdsClusterResource.enableAutosharding = true;
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        CLUSTER, autoshardingCluster(shardingService())));
    startXdsDepManager();
    ChannelFactory channelFactory = childChannelFactory();
    String channelFactoryKey = clusterGrpcService().getKey();

    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(CLUSTER, EDS_CLUSTER));

    FakeLoadBalancer childBalancer = Iterables.getOnlyElement(childBalancers);
    assertThat(childBalancer.attributes.get(AutoShardingAttributes.ATTR_CHANNEL_FACTORY)).isNull();
    assertThrows(
        IllegalArgumentException.class, () -> createChannel(channelFactory, channelFactoryKey));
  }

  @Test
  public void clusterUpdateKeepingTheGrpcService_keepsItsChannel() {
    XdsClusterResource.enableAutosharding = true;
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        CLUSTER, autoshardingCluster(shardingService())));
    startXdsDepManager();
    ManagedChannel channel = stubResolvingOobChannel();
    ChannelFactory channelFactory = childChannelFactory();
    createChannel(channelFactory, clusterGrpcService().getKey());

    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        CLUSTER, autoshardingCluster(shardingService()).toBuilder()
            .setCircuitBreakers(CircuitBreakers.newBuilder()
                .addThresholds(CircuitBreakers.Thresholds.newBuilder()
                    .setPriority(RoutingPriority.DEFAULT)
                    .setMaxRequests(UInt32Value.newBuilder().setValue(100))))
            .build()));
    assertThat(lastXdsConfig.getClusters().get(CLUSTER).getValue().getClusterResource()
        .maxConcurrentRequests()).isEqualTo(100L);
    ChannelFactory.ChannelLease lease =
        createChannel(childChannelFactory(), clusterGrpcService().getKey());

    // The same factory keeps the child's attributes equal.
    assertThat(childChannelFactory()).isSameInstanceAs(channelFactory);
    assertThat(lease.channel()).isSameInstanceAs(channel);
    verify(helper).createResolvingOobChannelBuilder(any(), any(ChannelCredentials.class));
  }

  @Test
  public void clusterUpdateChangingTheGrpcServiceTarget_usesANewChannel() {
    XdsClusterResource.enableAutosharding = true;
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        CLUSTER, autoshardingCluster(shardingService())));
    startXdsDepManager();
    ManagedChannel channel = stubResolvingOobChannel();
    ChannelFactory.ChannelLease lease =
        createChannel(childChannelFactory(), clusterGrpcService().getKey());

    GrpcService.Builder otherShardingService = shardingService();
    otherShardingService.getGoogleGrpcBuilder().setTargetUri("dns:///other-sharding.example.com");
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        CLUSTER, autoshardingCluster(otherShardingService)));
    createChannel(childChannelFactory(), clusterGrpcService().getKey());

    verify(helper).createResolvingOobChannelBuilder(
        eq("dns:///other-sharding.example.com"), any(ChannelCredentials.class));
    // The channel to the earlier target stays open until its lease is closed.
    verify(channel, never()).shutdown();
    syncContext.execute(lease::close);
    verify(channel).shutdown();
  }

  @Test
  public void endpointError_keepsTheGrpcServicesOfTheChildConfig() {
    XdsClusterResource.enableAutosharding = true;
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        CLUSTER, autoshardingCluster(shardingService())));
    startXdsDepManager();
    ChannelFactory channelFactory = childChannelFactory();
    String channelFactoryKey = clusterGrpcService().getKey();

    // The cluster drops its GrpcService, but its new endpoints don't exist, so the child keeps its
    // config.
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        CLUSTER, EDS_CLUSTER.toBuilder()
            .setEdsClusterConfig(EDS_CLUSTER.getEdsClusterConfig().toBuilder()
                .setServiceName("missing-backend-service"))
            .build()));
    fakeClock.forwardTime(10, TimeUnit.MINUTES);
    assertThat(Iterables.getOnlyElement(childBalancers).upstreamError).isNotNull();

    // A child created from that config, like one for another priority, can still lease.
    ManagedChannel channel = stubResolvingOobChannel();
    assertThat(createChannel(channelFactory, channelFactoryKey).channel())
        .isSameInstanceAs(channel);
  }

  @Test
  public void clusterRemovedAndAddedBack_usesItsNewGrpcService() {
    XdsClusterResource.enableAutosharding = true;
    // Both GrpcServices get one key, so the factory keeps the first unless removal clears it.
    LoadBalancerConfigFactory.channelFactoryKeyFunction = grpcService -> "sharding-service";
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        CLUSTER, autoshardingCluster(shardingService())));
    startXdsDepManager();
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of());
    assertThat(childBalancers).isEmpty();

    GrpcService.Builder otherShardingService = shardingService();
    otherShardingService.getGoogleGrpcBuilder().setTargetUri("dns:///other-sharding.example.com");
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        CLUSTER, autoshardingCluster(otherShardingService)));
    stubResolvingOobChannel();
    createChannel(childChannelFactory(), clusterGrpcService().getKey());

    verify(helper).createResolvingOobChannelBuilder(
        eq("dns:///other-sharding.example.com"), any(ChannelCredentials.class));
  }

  @Test
  public void aggregateCluster_childGetsNoChannelFactory() {
    XdsClusterResource.enableAutosharding = true;
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        CLUSTER, autoshardingCluster(shardingService())));
    startXdsDepManager();
    ChannelFactory channelFactory = childChannelFactory();
    String channelFactoryKey = clusterGrpcService().getKey();

    String cluster1 = "cluster-01.googleapis.com";
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        // CLUSTER (aggr.) -> [cluster1 (EDS)]
        CLUSTER, Cluster.newBuilder()
          .setName(CLUSTER)
          .setClusterType(Cluster.CustomClusterType.newBuilder()
            .setName("envoy.clusters.aggregate")
            .setTypedConfig(Any.pack(ClusterConfig.newBuilder()
                .addClusters(cluster1)
                .build())))
          .setLoadBalancingPolicy(autoshardingPolicy(shardingService()))
          .build(),
        cluster1, EDS_CLUSTER.toBuilder().setName(cluster1).build()));

    // An aggregate cluster's LB policy is not used, so neither is its GrpcService.
    assertThat(clusterGrpcService().getKey()).isEqualTo(channelFactoryKey);
    FakeLoadBalancer childBalancer = Iterables.getOnlyElement(childBalancers);
    PriorityLoadBalancerProvider.PriorityLbConfig childLbConfig =
        (PriorityLoadBalancerProvider.PriorityLbConfig) childBalancer.config;
    assertThat(childLbConfig.priorities).containsExactly(cluster1);
    assertThat(childBalancer.attributes.get(AutoShardingAttributes.ATTR_CHANNEL_FACTORY)).isNull();
    assertThrows(
        IllegalArgumentException.class, () -> createChannel(channelFactory, channelFactoryKey));
  }

  @Test
  public void shutdown_shutsDownTheChannelsToGrpcServices() {
    XdsClusterResource.enableAutosharding = true;
    controlPlaneService.setXdsConfig(ADS_TYPE_URL_CDS, ImmutableMap.of(
        CLUSTER, autoshardingCluster(shardingService())));
    startXdsDepManager();
    ManagedChannel channel = stubResolvingOobChannel();
    createChannel(childChannelFactory(), clusterGrpcService().getKey());

    shutdownLoadBalancer();

    verify(channel).shutdown();
  }

  private static GrpcService.Builder shardingService() {
    return GrpcService.newBuilder().setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
        .setTargetUri(SHARDING_SERVICE_TARGET)
        .addChannelCredentialsPlugin(Any.pack(InsecureCredentials.getDefaultInstance())));
  }

  private static LoadBalancingPolicy autoshardingPolicy(GrpcService.Builder grpcService) {
    return LoadBalancingPolicy.newBuilder()
        .addPolicies(Policy.newBuilder()
          .setTypedExtensionConfig(TypedExtensionConfig.newBuilder()
            .setTypedConfig(Any.pack(Autosharding.newBuilder()
                .setGrpcService(grpcService)
                .setAutoshardingTarget("my-service/%s")
                .setKeyHeaderName("x-shard-key")
                .build()))))
        .build();
  }

  /** {@link #EDS_CLUSTER} with the autosharding LB policy. */
  private static Cluster autoshardingCluster(GrpcService.Builder grpcService) {
    return EDS_CLUSTER.toBuilder().setLoadBalancingPolicy(autoshardingPolicy(grpcService)).build();
  }

  /**
   * Starts an in-process server for SimpleService that records the headers of each call, and
   * returns its name.
   */
  private String startHeaderRecordingServer(AtomicReference<Metadata> receivedHeaders)
      throws IOException {
    String serverName = InProcessServerBuilder.generateName();
    BindableService service = new SimpleServiceGrpc.SimpleServiceImplBase() {
      @Override
      public void unaryRpc(SimpleRequest request, StreamObserver<SimpleResponse> responseObserver) {
        responseObserver.onNext(SimpleResponse.getDefaultInstance());
        responseObserver.onCompleted();
      }
    };
    ServerInterceptor recordHeaders = new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
          ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        receivedHeaders.set(headers);
        return next.startCall(call, headers);
      }
    };
    cleanupRule.register(InProcessServerBuilder.forName(serverName)
        .directExecutor()
        .addService(ServerInterceptors.intercept(service, recordHeaders))
        .build()
        .start());
    return serverName;
  }

  /**
   * Makes the returned mock the first resolving OOB channel that the helper creates. Any later
   * one is a different mock.
   */
  private ManagedChannel stubResolvingOobChannel() {
    ManagedChannel channel = mock(ManagedChannel.class);
    ManagedChannelBuilder<?> channelBuilder = mock(ManagedChannelBuilder.class);
    doReturn(channel, mock(ManagedChannel.class)).when(channelBuilder).build();
    doReturn(channelBuilder)
        .when(helper).createResolvingOobChannelBuilder(any(), any(ChannelCredentials.class));
    return channel;
  }

  /** Leases a channel from the synchronization context, as the autosharding LB policy does. */
  private ChannelFactory.ChannelLease createChannel(ChannelFactory channelFactory, String key) {
    AtomicReference<ChannelFactory.ChannelLease> lease = new AtomicReference<>();
    syncContext.execute(() -> lease.set(channelFactory.createChannel(key)));
    return lease.get();
  }

  private ChannelFactory childChannelFactory() {
    ChannelFactory channelFactory = Iterables.getOnlyElement(childBalancers).attributes
        .get(AutoShardingAttributes.ATTR_CHANNEL_FACTORY);
    assertThat(channelFactory).isNotNull();
    return channelFactory;
  }

  /** The only GrpcService of {@link #CLUSTER} in the last xDS config, by its key. */
  private Map.Entry<String, GrpcServiceConfig> clusterGrpcService() {
    return Iterables.getOnlyElement(lastXdsConfig.getClusters().get(CLUSTER).getValue()
        .getClusterResource().grpcServices().entrySet());
  }

  private void startXdsDepManager() {
    startXdsDepManager(new CdsConfig(CLUSTER));
  }

  private void startXdsDepManager(final CdsConfig cdsConfig) {
    xdsDepManager.start(
        xdsConfig -> {
          if (!xdsConfig.hasValue()) {
            throw new AssertionError("" + xdsConfig.getStatus());
          }
          this.lastXdsConfig = xdsConfig.getValue();
          if (loadBalancer == null) {
            return;
          }
          loadBalancer.acceptResolvedAddresses(ResolvedAddresses.newBuilder()
              .setAddresses(Collections.emptyList())
              .setAttributes(Attributes.newBuilder()
                .set(XdsAttributes.XDS_CONFIG, xdsConfig.getValue())
                .set(XdsAttributes.XDS_CLUSTER_SUBSCRIPT_REGISTRY, xdsDepManager)
                .build())
              .setLoadBalancingPolicyConfig(cdsConfig)
              .build());
        });
    // trigger does not exist timer, so broken config is more obvious
    fakeClock.forwardTime(10, TimeUnit.MINUTES);
  }

  @Test
  public void cds_resolutionError_updatesAttemptDelay() {
    loadBalancer.handleNameResolutionError(
        Status.UNAVAILABLE.withDescription("cds lookup failed"));
    verify(helper, atLeastOnce()).updateBalancingState(
        eq(ConnectivityState.TRANSIENT_FAILURE), pickerCaptor.capture());
    PickResult pick = pickerCaptor.getValue().pickSubchannel(
        mock(PickSubchannelArgs.class));
    assertThat(pick.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(pick.getStatus().getDescription()).contains("cds lookup failed");
  }

  private static void assertPickerStatus(SubchannelPicker picker, Status expectedStatus)  {
    PickResult result = picker.pickSubchannel(
        newPickSubchannelArgs(mock(PickDetailsConsumer.class)));
    Status actualStatus = result.getStatus();
    assertThat(actualStatus.getCode()).isEqualTo(expectedStatus.getCode());
    assertThat(actualStatus.getDescription()).isEqualTo(expectedStatus.getDescription());
  }

  private static PickSubchannelArgs newPickSubchannelArgs(PickDetailsConsumer pickDetailsConsumer) {
    PickSubchannelArgs args = mock(PickSubchannelArgs.class);
    when(args.getPickDetailsConsumer()).thenReturn(pickDetailsConsumer);
    return args;
  }

  private final class FakeLoadBalancerProvider extends LoadBalancerProvider {
    private final String policyName;
    private final LoadBalancerProvider configParsingDelegate;

    FakeLoadBalancerProvider(String policyName) {
      this(policyName, null);
    }

    FakeLoadBalancerProvider(String policyName, LoadBalancerProvider configParsingDelegate) {
      this.policyName = policyName;
      this.configParsingDelegate = configParsingDelegate;
    }

    @Override
    public LoadBalancer newLoadBalancer(Helper helper) {
      FakeLoadBalancer balancer = new FakeLoadBalancer(policyName, helper);
      childBalancers.add(balancer);
      return balancer;
    }

    @Override
    public boolean isAvailable() {
      return true;
    }

    @Override
    public int getPriority() {
      return 0;  // doesn't matter
    }

    @Override
    public String getPolicyName() {
      return policyName;
    }

    @Override
    public NameResolver.ConfigOrError parseLoadBalancingPolicyConfig(
        Map<String, ?> rawLoadBalancingPolicyConfig) {
      if (configParsingDelegate != null) {
        return configParsingDelegate.parseLoadBalancingPolicyConfig(rawLoadBalancingPolicyConfig);
      }
      return super.parseLoadBalancingPolicyConfig(rawLoadBalancingPolicyConfig);
    }
  }

  private final class FakeLoadBalancer extends LoadBalancer {
    private final String name;
    private final Helper helper;
    private Object config;
    private Attributes attributes;
    private List<EquivalentAddressGroup> addresses;
    private Status upstreamError;
    private boolean shutdown;

    FakeLoadBalancer(String name, Helper helper) {
      this.name = name;
      this.helper = helper;
    }

    @Override
    public Status acceptResolvedAddresses(ResolvedAddresses resolvedAddresses) {
      config = resolvedAddresses.getLoadBalancingPolicyConfig();
      attributes = resolvedAddresses.getAttributes();
      addresses = resolvedAddresses.getAddresses();
      return Status.OK;
    }

    @Override
    public void handleNameResolutionError(Status error) {
      upstreamError = error;
    }

    @Override
    public void shutdown() {
      shutdown = true;
      childBalancers.remove(this);
    }

    void deliverSubchannelState(final PickResult result, ConnectivityState state) {
      SubchannelPicker picker = new SubchannelPicker() {
        @Override
        public PickResult pickSubchannel(PickSubchannelArgs args) {
          return result;
        }
      };
      helper.updateBalancingState(state, picker);
    }
  }
}
