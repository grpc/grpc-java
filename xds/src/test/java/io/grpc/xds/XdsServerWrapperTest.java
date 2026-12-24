/*
 * Copyright 2021 The gRPC Authors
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
import static io.grpc.xds.CompositeFilterTestHelpers.child;
import static io.grpc.xds.CompositeFilterTestHelpers.compositeAny;
import static io.grpc.xds.CompositeFilterTestHelpers.compositeAnyRunning;
import static io.grpc.xds.CompositeFilterTestHelpers.execute;
import static io.grpc.xds.CompositeFilterTestHelpers.executeChain;
import static io.grpc.xds.CompositeFilterTestHelpers.executeSampled;
import static io.grpc.xds.CompositeFilterTestHelpers.headerMatcher;
import static io.grpc.xds.CompositeFilterTestHelpers.headers;
import static io.grpc.xds.CompositeFilterTestHelpers.matcherList;
import static io.grpc.xds.CompositeFilterTestHelpers.parseComposite;
import static io.grpc.xds.CompositeFilterTestHelpers.parseCompositeOverride;
import static io.grpc.xds.CompositeFilterTestHelpers.perRouteAnyRunning;
import static io.grpc.xds.CompositeFilterTestHelpers.skip;
import static io.grpc.xds.CompositeFilterTestHelpers.statefulChild;
import static io.grpc.xds.CompositeFilterTestHelpers.typeOnlyAny;
import static io.grpc.xds.CompositeFilterTestHelpers.withSystemProperty;
import static io.grpc.xds.XdsServerWrapper.ATTR_SERVER_ROUTING_CONFIG;
import static io.grpc.xds.XdsServerWrapper.RETRY_DELAY_NANOS;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.net.InetAddresses;
import com.google.common.util.concurrent.SettableFuture;
import com.google.protobuf.Any;
import io.envoyproxy.envoy.config.core.v3.SocketAddress.Protocol;
import io.grpc.Attributes;
import io.grpc.ChannelConfigurator;
import io.grpc.InsecureChannelCredentials;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.MetricRecorder;
import io.grpc.NoopServerCall;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.StatusOr;
import io.grpc.SynchronizationContext;
import io.grpc.internal.FakeClock;
import io.grpc.internal.FixedObjectPool;
import io.grpc.internal.ObjectPool;
import io.grpc.testing.TestMethodDescriptors;
import io.grpc.xds.CompositeFilter.CompositeFilterConfig;
import io.grpc.xds.CompositeFilterTestHelpers.PropertyScope;
import io.grpc.xds.CompositeFilterTestHelpers.TestFilter;
import io.grpc.xds.CompositeFilterTestHelpers.TestFilterConfig;
import io.grpc.xds.CompositeFilterTestHelpers.TestFilterProvider;
import io.grpc.xds.EnvoyServerProtoData.CidrRange;
import io.grpc.xds.EnvoyServerProtoData.FilterChain;
import io.grpc.xds.EnvoyServerProtoData.FilterChainMatch;
import io.grpc.xds.EnvoyServerProtoData.Listener;
import io.grpc.xds.Filter.FilterConfig;
import io.grpc.xds.Filter.FilterContext;
import io.grpc.xds.Filter.NamedFilterConfig;
import io.grpc.xds.Filter.ServerBuildContext;
import io.grpc.xds.FilterChainMatchingProtocolNegotiators.FilterChainMatchingHandler.FilterChainSelector;
import io.grpc.xds.StatefulFilter.Config;
import io.grpc.xds.VirtualHost.Route;
import io.grpc.xds.VirtualHost.Route.RouteMatch;
import io.grpc.xds.VirtualHost.Route.RouteMatch.PathMatcher;
import io.grpc.xds.XdsListenerResource.LdsUpdate;
import io.grpc.xds.XdsRouteConfigureResource.RdsUpdate;
import io.grpc.xds.XdsServerBuilder.XdsServingStatusListener;
import io.grpc.xds.XdsServerTestHelper.FakeXdsClient;
import io.grpc.xds.XdsServerTestHelper.FakeXdsClientPoolFactory;
import io.grpc.xds.XdsServerWrapper.ConfigApplyingInterceptor;
import io.grpc.xds.XdsServerWrapper.ServerRoutingConfig;
import io.grpc.xds.client.Bootstrapper;
import io.grpc.xds.client.EnvoyProtoData;
import io.grpc.xds.client.XdsClient;
import io.grpc.xds.client.XdsClient.ResourceWatcher;
import io.grpc.xds.internal.Matchers.HeaderMatcher;
import io.grpc.xds.internal.security.CommonTlsContextTestsUtil;
import io.grpc.xds.internal.security.SslContextProviderSupplier;
import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

@RunWith(JUnit4.class)
public class XdsServerWrapperTest {
  private static final int START_WAIT_AFTER_LISTENER_MILLIS = 100;
  private static final String ROUTER_FILTER_INSTANCE_NAME = "envoy.router";
  private static final RouterFilter.Provider ROUTER_FILTER_PROVIDER = new RouterFilter.Provider();

  // Readability: makes it simpler to distinguish resource parameters.
  private static final ImmutableMap<String, FilterConfig> NO_FILTER_OVERRIDES = ImmutableMap.of();

  private static final String STATEFUL_1 = "stateful_1";
  private static final String STATEFUL_2 = "stateful_2";

  @Rule
  public final MockitoRule mocks = MockitoJUnit.rule();

  @Mock
  private ServerBuilder<?> mockBuilder;
  @Mock
  private Server mockServer;
  @Mock
  private XdsServingStatusListener listener;

  private FilterChainSelectorManager selectorManager = new FilterChainSelectorManager();
  private FakeClock executor = new FakeClock();
  private FakeXdsClient xdsClient = new FakeXdsClient();
  private FilterRegistry filterRegistry = FilterRegistry.getDefaultRegistry();
  private XdsServerWrapper xdsServerWrapper;
  private ServerRoutingConfig noopConfig = ServerRoutingConfig.create(
      ImmutableList.<VirtualHost>of(), ImmutableMap.<Route, ServerInterceptor>of());

  @Before
  public void setup() {
    when(mockBuilder.build()).thenReturn(mockServer);
    xdsServerWrapper = new XdsServerWrapper("0.0.0.0:1", mockBuilder, listener,
            selectorManager, new FakeXdsClientPoolFactory(xdsClient),
            XdsServerTestHelper.RAW_BOOTSTRAP,
            filterRegistry, executor.getScheduledExecutorService());
  }

  @After
  public void tearDown() {
    xdsServerWrapper.shutdownNow();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void testBootstrap() throws Exception {
    Bootstrapper.BootstrapInfo b =
        Bootstrapper.BootstrapInfo.builder()
            .servers(Arrays.asList(
                Bootstrapper.ServerInfo.create("uri", InsecureChannelCredentials.create())))
            .node(EnvoyProtoData.Node.newBuilder().setId("id").build())
            .serverListenerResourceNameTemplate("grpc/server?udpa.resource.listening_address=%s")
            .build();
    XdsClient xdsClient = mock(XdsClient.class);
    XdsListenerResource listenerResource = XdsListenerResource.getInstance();
    when(xdsClient.getBootstrapInfo()).thenReturn(b);
    xdsServerWrapper = new XdsServerWrapper("[::FFFF:129.144.52.38]:80", mockBuilder, listener,
        selectorManager, new FakeXdsClientPoolFactory(xdsClient),
        XdsServerTestHelper.RAW_BOOTSTRAP, filterRegistry, executor.getScheduledExecutorService());
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          xdsServerWrapper.start();
        } catch (IOException ex) {
          // ignore
        }
      }
    });
    verify(xdsClient, timeout(5000)).watchXdsResource(
        eq(listenerResource),
        eq("grpc/server?udpa.resource.listening_address=[::FFFF:129.144.52.38]:80"),
        any(ResourceWatcher.class),
        any(SynchronizationContext.class));
  }

  @Test
  @SuppressWarnings("unchecked")
  public void testBootstrap_ldsResourceNameResolver() throws Exception {
    Bootstrapper.BootstrapInfo b =
        Bootstrapper.BootstrapInfo.builder()
            .servers(
                Arrays.asList(
                    Bootstrapper.ServerInfo.create("uri", InsecureChannelCredentials.create())))
            .node(EnvoyProtoData.Node.newBuilder().setId("id").build())
            .serverListenerResourceNameTemplate("grpc/server?udpa.resource.listening_address=%s")
            .build();
    XdsClient xdsClient = mock(XdsClient.class);
    XdsListenerResource listenerResource = XdsListenerResource.getInstance();
    when(xdsClient.getBootstrapInfo()).thenReturn(b);
    xdsServerWrapper =
        new XdsServerWrapper(
            "[::FFFF:129.144.52.38]:80",
            mockBuilder,
            listener,
            selectorManager,
            new FakeXdsClientPoolFactory(xdsClient),
            XdsServerTestHelper.RAW_BOOTSTRAP,
            addr -> "xdstp://resolved_name/" + addr,
            filterRegistry,
            new FixedObjectPool<>(executor.getScheduledExecutorService()),
            builder -> { });
    Executors.newSingleThreadExecutor()
        .execute(
            new Runnable() {
              @Override
              public void run() {
                try {
                  xdsServerWrapper.start();
                } catch (IOException ex) {
                  // ignore
                }
              }
            });
    verify(xdsClient, timeout(5000))
        .watchXdsResource(
            eq(listenerResource),
            eq("xdstp://resolved_name/[::FFFF:129.144.52.38]:80"),
            any(ResourceWatcher.class),
            any(SynchronizationContext.class));
  }

  @Test
  public void testBootstrap_noTemplate() throws Exception {
    Bootstrapper.BootstrapInfo b =
        Bootstrapper.BootstrapInfo.builder()
            .servers(Arrays.asList(
                Bootstrapper.ServerInfo.create("uri", InsecureChannelCredentials.create())))
            .node(EnvoyProtoData.Node.newBuilder().setId("id").build())
            .build();
    verifyBootstrapFail(b);
  }

  private void verifyBootstrapFail(Bootstrapper.BootstrapInfo b) throws Exception {
    XdsClient xdsClient = mock(XdsClient.class);
    when(xdsClient.getBootstrapInfo()).thenReturn(b);
    xdsServerWrapper = new XdsServerWrapper("0.0.0.0:1", mockBuilder, listener,
            selectorManager, new FakeXdsClientPoolFactory(xdsClient),
            XdsServerTestHelper.RAW_BOOTSTRAP, filterRegistry,
            executor.getScheduledExecutorService());
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    try {
      start.get(5000, TimeUnit.MILLISECONDS);
      fail("Start should throw exception");
    } catch (ExecutionException ex) {
      assertThat(ex.getCause()).isInstanceOf(IOException.class);
      Throwable cause = ex.getCause().getCause();
      assertThat(cause).isInstanceOf(StatusException.class);
      assertThat(((StatusException)cause).getStatus().getCode())
              .isEqualTo(Status.UNAVAILABLE.getCode());
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  public void testBootstrap_templateWithXdstp() throws Exception {
    Bootstrapper.BootstrapInfo b = Bootstrapper.BootstrapInfo.builder()
        .servers(Arrays.asList(
            Bootstrapper.ServerInfo.create(
                "uri", InsecureChannelCredentials.create())))
        .node(EnvoyProtoData.Node.newBuilder().setId("id").build())
        .serverListenerResourceNameTemplate(
            "xdstp://xds.authority.com/envoy.config.listener.v3.Listener/grpc/server/%s")
        .build();
    XdsClient xdsClient = mock(XdsClient.class);
    XdsListenerResource listenerResource = XdsListenerResource.getInstance();
    when(xdsClient.getBootstrapInfo()).thenReturn(b);
    xdsServerWrapper = new XdsServerWrapper("[::FFFF:129.144.52.38]:80", mockBuilder, listener,
        selectorManager, new FakeXdsClientPoolFactory(xdsClient),
        XdsServerTestHelper.RAW_BOOTSTRAP, filterRegistry,
        executor.getScheduledExecutorService());
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          xdsServerWrapper.start();
        } catch (IOException ex) {
          // ignore
        }
      }
    });
    verify(xdsClient, timeout(5000)).watchXdsResource(
        eq(listenerResource),
        eq("xdstp://xds.authority.com/envoy.config.listener.v3.Listener/grpc/server/"
            + "%5B::FFFF:129.144.52.38%5D:80"),
        any(ResourceWatcher.class),
        any(SynchronizationContext.class));
  }

  @Test
  public void shutdown() throws Exception {
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    String ldsWatched = xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    assertThat(ldsWatched).isEqualTo("grpc/server?udpa.resource.listening_address=0.0.0.0:1");
    HttpConnectionManager hcm_virtual = HttpConnectionManager.forVirtualHosts(
            0L, Collections.singletonList(createVirtualHost("virtual-host-0")),
            new ArrayList<NamedFilterConfig>());
    FilterChain f0 = createFilterChain("filter-chain-0", hcm_virtual);
    FilterChain f1 = createFilterChain("filter-chain-1", createRds("rds"));
    xdsClient.deliverLdsUpdate(Collections.singletonList(f0), f1);
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);
    xdsClient.deliverRdsUpdate("rds",
            Collections.singletonList(createVirtualHost("virtual-host-1")));
    verify(listener, timeout(5000)).onServing();
    start.get(START_WAIT_AFTER_LISTENER_MILLIS, TimeUnit.MILLISECONDS);
    verify(mockServer).start();
    xdsServerWrapper.shutdown();
    assertThat(xdsServerWrapper.isShutdown()).isTrue();
    assertThat(xdsClient.ldsResource).isNull();
    assertThat(xdsClient.isShutDown()).isTrue();
    verify(mockServer).shutdown();
    assertThat(f0.sslContextProviderSupplier().isShutdown()).isTrue();
    assertThat(f1.sslContextProviderSupplier().isShutdown()).isTrue();
    when(mockServer.isTerminated()).thenReturn(true);
    when(mockServer.awaitTermination(anyLong(), any(TimeUnit.class))).thenReturn(true);
    assertThat(xdsServerWrapper.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    xdsServerWrapper.awaitTermination();
    assertThat(xdsServerWrapper.isTerminated()).isTrue();
    assertThat(start.get()).isSameInstanceAs(xdsServerWrapper);
  }

  @Test
  public void shutdown_inflight() throws Exception {
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    String ldsWatched = xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    assertThat(ldsWatched).isEqualTo("grpc/server?udpa.resource.listening_address=0.0.0.0:1");
    HttpConnectionManager hcmVirtual = HttpConnectionManager.forVirtualHosts(
            0L, Collections.singletonList(createVirtualHost("virtual-host-0")),
            new ArrayList<NamedFilterConfig>());
    FilterChain f0 = createFilterChain("filter-chain-0", createRds("rds"));
    FilterChain f1 = createFilterChain("filter-chain-1", hcmVirtual);
    xdsClient.deliverLdsUpdate(Collections.singletonList(f0), f1);
    xdsServerWrapper.shutdown();
    when(mockServer.isTerminated()).thenReturn(true);
    when(mockServer.awaitTermination(anyLong(), any(TimeUnit.class))).thenReturn(true);
    assertThat(xdsServerWrapper.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    xdsServerWrapper.awaitTermination();
    assertThat(xdsServerWrapper.isTerminated()).isTrue();
    verify(mockServer, never()).start();
    assertThat(xdsServerWrapper.isShutdown()).isTrue();
    assertThat(xdsClient.ldsResource).isNull();
    assertThat(xdsClient.isShutDown()).isTrue();
    verify(mockServer).shutdown();
    assertThat(f0.sslContextProviderSupplier().isShutdown()).isTrue();
    assertThat(f1.sslContextProviderSupplier().isShutdown()).isTrue();
    assertThat(start.isDone()).isFalse(); //shall we set initialStatus when shutdown?
  }

  @Test
  public void shutdown_afterResourceNotExist() throws Exception {
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    String ldsResource = xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    Status notFoundStatus = Status.NOT_FOUND.withDescription("Resource not found: " + ldsResource);
    xdsClient.ldsWatcher.onResourceChanged(StatusOr.fromStatus(notFoundStatus));
    verify(listener, timeout(5000)).onNotServing(any());
    try {
      start.get(START_WAIT_AFTER_LISTENER_MILLIS, TimeUnit.MILLISECONDS);
      fail("server should not start() successfully.");
    } catch (TimeoutException ex) {
      // expect to block here.
      assertThat(start.isDone()).isFalse();
    }
    verify(mockBuilder, times(1)).build();
    verify(mockServer, never()).start();
    verify(mockServer).shutdown();
    when(mockServer.isShutdown()).thenReturn(true);
    when(mockServer.isTerminated()).thenReturn(true);
    verify(listener, times(1)).onNotServing(any(Throwable.class));
    xdsServerWrapper.shutdown();
    assertThat(xdsServerWrapper.isShutdown()).isTrue();
    assertThat(xdsClient.ldsResource).isNull();
    assertThat(xdsClient.isShutDown()).isTrue();
    verify(mockBuilder, times(1)).build();
    verify(mockServer, times(1)).shutdown();
    xdsServerWrapper.awaitTermination(1, TimeUnit.SECONDS);
    assertThat(xdsServerWrapper.isTerminated()).isTrue();
  }

  @Test
  public void shutdown_pendingRetry() throws Exception {
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    when(mockServer.start()).thenThrow(new IOException("error!"));
    FilterChain filterChain = createFilterChain("filter-chain-1", createRds("rds"));
    SslContextProviderSupplier sslSupplier = filterChain.sslContextProviderSupplier();
    xdsClient.deliverLdsUpdate(Collections.singletonList(filterChain), null);
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);
    xdsClient.deliverRdsUpdate("rds",
            Collections.singletonList(createVirtualHost("virtual-host-1")));
    try {
      start.get(5000, TimeUnit.MILLISECONDS);
      fail("Start should throw exception");
    } catch (ExecutionException ex) {
      assertThat(ex.getCause()).isInstanceOf(IOException.class);
    }
    assertThat(executor.getPendingTasks().size()).isEqualTo(1);
    verify(mockServer).start();
    verify(mockServer, never()).shutdown();
    xdsServerWrapper.shutdown();
    verify(mockServer).shutdown();
    when(mockServer.isTerminated()).thenReturn(true);
    assertThat(sslSupplier.isShutdown()).isTrue();
    assertThat(executor.getPendingTasks().size()).isEqualTo(0);
    verify(listener, never()).onNotServing(any(Throwable.class));
    verify(listener, never()).onServing();
    xdsServerWrapper.awaitTermination();
    assertThat(xdsServerWrapper.isTerminated()).isTrue();
  }

  @Test
  public void shutdownNow_startThreadShouldNotLeak() throws Exception {
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor()
        .execute(
            new Runnable() {
              @Override
              public void run() {
                try {
                  start.set(xdsServerWrapper.start());
                } catch (Exception ex) {
                  start.setException(ex);
                }
              }
            });
    assertThat(xdsClient.ldsResource.get(5, TimeUnit.SECONDS))
        .isEqualTo("grpc/server?udpa.resource.listening_address=0.0.0.0:1");
    xdsServerWrapper.shutdownNow();
    try {
      start.get(5, TimeUnit.SECONDS);
      fail("should have thrown but not");
    } catch (ExecutionException ex) {
      assertThat(ex).hasCauseThat().isInstanceOf(IOException.class);
      assertThat(ex).hasCauseThat().hasMessageThat().isEqualTo("server is forcefully shut down");
    }
  }

  @Test
  public void shutdownNow_afterShutdown_stillUnblocksStartThread() throws Exception {
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor()
        .execute(
            new Runnable() {
              @Override
              public void run() {
                try {
                  start.set(xdsServerWrapper.start());
                } catch (Exception ex) {
                  start.setException(ex);
                }
              }
            });
    assertThat(xdsClient.ldsResource.get(5, TimeUnit.SECONDS))
        .isEqualTo("grpc/server?udpa.resource.listening_address=0.0.0.0:1");
    xdsServerWrapper.shutdown();
    xdsServerWrapper.shutdownNow();
    try {
      start.get(5, TimeUnit.SECONDS);
      fail("should have thrown but not");
    } catch (ExecutionException ex) {
      assertThat(ex).hasCauseThat().isInstanceOf(IOException.class);
      assertThat(ex).hasCauseThat().hasMessageThat().isEqualTo("server is forcefully shut down");
    }
  }

  @Test
  public void shutdownNow_calledTwice_forcefullyShutsDownDelegateOnce() throws Exception {
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor()
        .execute(
            new Runnable() {
              @Override
              public void run() {
                try {
                  start.set(xdsServerWrapper.start());
                } catch (Exception ex) {
                  start.setException(ex);
                }
              }
            });
    assertThat(xdsClient.ldsResource.get(5, TimeUnit.SECONDS))
        .isEqualTo("grpc/server?udpa.resource.listening_address=0.0.0.0:1");
    xdsServerWrapper.shutdownNow();
    xdsServerWrapper.shutdownNow();
    try {
      start.get(5, TimeUnit.SECONDS);
      fail("should have thrown but not");
    } catch (ExecutionException ex) {
      assertThat(ex).hasCauseThat().isInstanceOf(IOException.class);
    }
    verify(mockServer, times(1)).shutdownNow();
  }

  @Test
  public void initialStartIoException() throws Exception {
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    when(mockServer.start()).thenThrow(new IOException("error!"));
    xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    FilterChain filterChain = createFilterChain("filter-chain-1", createRds("rds"));
    xdsClient.deliverLdsUpdate(Collections.singletonList(filterChain), null);
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);
    xdsClient.deliverRdsUpdate("rds",
            Collections.singletonList(createVirtualHost("virtual-host-1")));
    try {
      start.get(5000, TimeUnit.MILLISECONDS);
      fail("Start should throw exception");
    } catch (ExecutionException ex) {
      assertThat(ex.getCause()).isInstanceOf(IOException.class);
      assertThat(ex.getCause().getMessage()).isEqualTo("error!");
    }
  }

  @Test
  public void discoverState_virtualhost() throws Exception {
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    String ldsWatched = xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    assertThat(ldsWatched).isEqualTo("grpc/server?udpa.resource.listening_address=0.0.0.0:1");
    VirtualHost virtualHost =
            VirtualHost.create(
                    "virtual-host", Collections.singletonList("auth"), new ArrayList<Route>(),
                    ImmutableMap.<String, FilterConfig>of());
    HttpConnectionManager httpConnectionManager = HttpConnectionManager.forVirtualHosts(
            0L, Collections.singletonList(virtualHost), new ArrayList<NamedFilterConfig>());
    EnvoyServerProtoData.FilterChain filterChain = EnvoyServerProtoData.FilterChain.create(
            "filter-chain-foo", createMatch(), httpConnectionManager, createTls(),
            mock(TlsContextManager.class));
    xdsClient.deliverLdsUpdate(Collections.singletonList(filterChain), null);
    start.get(5000, TimeUnit.MILLISECONDS);
    assertThat(ldsWatched).isEqualTo("grpc/server?udpa.resource.listening_address=0.0.0.0:1");
    assertThat(selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().size())
        .isEqualTo(1);
    ServerRoutingConfig realConfig =
        selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().get(filterChain).get();
    assertThat(realConfig.virtualHosts()).isEqualTo(httpConnectionManager.virtualHosts());
    assertThat(realConfig.interceptors()).isEqualTo(ImmutableMap.of());
    verify(listener).onServing();
    verify(mockServer).start();
  }

  @Test
  public void discoverState_restart_afterResourceNotExist() throws Exception {
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    String ldsResource = xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    assertThat(ldsResource).isEqualTo("grpc/server?udpa.resource.listening_address=0.0.0.0:1");
    VirtualHost virtualHost =
            VirtualHost.create(
                    "virtual-host", Collections.singletonList("auth"), new ArrayList<Route>(),
                    ImmutableMap.<String, FilterConfig>of());
    HttpConnectionManager httpConnectionManager = HttpConnectionManager.forVirtualHosts(
            0L, Collections.singletonList(virtualHost), new ArrayList<NamedFilterConfig>());
    EnvoyServerProtoData.FilterChain filterChain = EnvoyServerProtoData.FilterChain.create(
            "filter-chain-foo", createMatch(), httpConnectionManager, createTls(),
            mock(TlsContextManager.class));
    xdsClient.deliverLdsUpdate(Collections.singletonList(filterChain), null);
    start.get(5000, TimeUnit.MILLISECONDS);
    verify(listener).onServing();
    verify(mockServer).start();

    // server shutdown after resourceDoesNotExist
    Status notFoundStatus = Status.NOT_FOUND.withDescription("Resource not found: " + ldsResource);
    xdsClient.ldsWatcher.onResourceChanged(StatusOr.fromStatus(notFoundStatus));
    verify(mockServer).shutdown();

    // re-deliver lds resource
    reset(mockServer);
    reset(listener);
    xdsClient.deliverLdsUpdate(Collections.singletonList(filterChain), null);
    verify(listener).onServing();
    verify(mockServer).start();
  }

  @Test
  public void onChanged_listenerIsNull()
      throws ExecutionException, InterruptedException, TimeoutException {
    xdsServerWrapper = new XdsServerWrapper("10.1.2.3:1", mockBuilder, listener,
        selectorManager, new FakeXdsClientPoolFactory(xdsClient),
        XdsServerTestHelper.RAW_BOOTSTRAP,
        filterRegistry, executor.getScheduledExecutorService());
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    String ldsResource = xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    assertThat(ldsResource).isEqualTo("grpc/server?udpa.resource.listening_address=10.1.2.3:1");
    VirtualHost virtualHost =
        VirtualHost.create(
            "virtual-host", Collections.singletonList("auth"), new ArrayList<Route>(),
            ImmutableMap.<String, FilterConfig>of());

    xdsClient.deliverLdsUpdateWithApiListener(0L, Arrays.asList(virtualHost));

    verify(listener, timeout(10000)).onNotServing(any());
  }

  @Test
  public void onChanged_listenerAddressMissingPort()
      throws ExecutionException, InterruptedException, TimeoutException {
    xdsServerWrapper = new XdsServerWrapper("10.1.2.3:1", mockBuilder, listener,
        selectorManager, new FakeXdsClientPoolFactory(xdsClient),
        XdsServerTestHelper.RAW_BOOTSTRAP,
        filterRegistry, executor.getScheduledExecutorService());
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    String ldsResource = xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    assertThat(ldsResource).isEqualTo("grpc/server?udpa.resource.listening_address=10.1.2.3:1");
    VirtualHost virtualHost =
        VirtualHost.create(
            "virtual-host", Collections.singletonList("auth"), new ArrayList<Route>(),
            ImmutableMap.<String, FilterConfig>of());
    HttpConnectionManager httpConnectionManager = HttpConnectionManager.forVirtualHosts(
        0L, Collections.singletonList(virtualHost), new ArrayList<NamedFilterConfig>());
    EnvoyServerProtoData.FilterChain filterChain = EnvoyServerProtoData.FilterChain.create(
        "filter-chain-foo", createMatch(), httpConnectionManager, createTls(),
        mock(TlsContextManager.class));
    LdsUpdate listenerUpdate = LdsUpdate.forTcpListener(
        Listener.create("listener", "20.3.4.5:",
            ImmutableList.copyOf(Collections.singletonList(filterChain)), null, Protocol.TCP));

    xdsClient.deliverLdsUpdate(listenerUpdate);

    verify(listener, timeout(10000)).onNotServing(any());
  }

  @Test
  public void onChanged_listenerAddressMismatch()
      throws ExecutionException, InterruptedException, TimeoutException {
    xdsServerWrapper = new XdsServerWrapper("10.1.2.3:1", mockBuilder, listener,
        selectorManager, new FakeXdsClientPoolFactory(xdsClient),
        XdsServerTestHelper.RAW_BOOTSTRAP,
        filterRegistry, executor.getScheduledExecutorService());
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    String ldsResource = xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    assertThat(ldsResource).isEqualTo("grpc/server?udpa.resource.listening_address=10.1.2.3:1");
    VirtualHost virtualHost =
        VirtualHost.create(
            "virtual-host", Collections.singletonList("auth"), new ArrayList<Route>(),
            ImmutableMap.<String, FilterConfig>of());
    HttpConnectionManager httpConnectionManager = HttpConnectionManager.forVirtualHosts(
        0L, Collections.singletonList(virtualHost), new ArrayList<NamedFilterConfig>());
    EnvoyServerProtoData.FilterChain filterChain = EnvoyServerProtoData.FilterChain.create(
        "filter-chain-foo", createMatch(), httpConnectionManager, createTls(),
        mock(TlsContextManager.class));
    // A wildcard port must not make a mismatched listener address valid.
    LdsUpdate listenerUpdate = LdsUpdate.forTcpListener(
        Listener.create("listener", "20.3.4.5:0",
            ImmutableList.copyOf(Collections.singletonList(filterChain)), null, Protocol.TCP));

    xdsClient.deliverLdsUpdate(listenerUpdate);

    verify(listener, timeout(10000)).onNotServing(any());
  }

  @Test
  public void onChanged_listenerAddressPortMismatch()
      throws ExecutionException, InterruptedException, TimeoutException {
    xdsServerWrapper = new XdsServerWrapper("10.1.2.3:1", mockBuilder, listener,
        selectorManager, new FakeXdsClientPoolFactory(xdsClient),
        XdsServerTestHelper.RAW_BOOTSTRAP,
        filterRegistry, executor.getScheduledExecutorService());
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    String ldsResource = xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    assertThat(ldsResource).isEqualTo("grpc/server?udpa.resource.listening_address=10.1.2.3:1");
    VirtualHost virtualHost =
        VirtualHost.create(
            "virtual-host", Collections.singletonList("auth"), new ArrayList<Route>(),
            ImmutableMap.<String, FilterConfig>of());
    HttpConnectionManager httpConnectionManager = HttpConnectionManager.forVirtualHosts(
        0L, Collections.singletonList(virtualHost), new ArrayList<NamedFilterConfig>());
    EnvoyServerProtoData.FilterChain filterChain = EnvoyServerProtoData.FilterChain.create(
        "filter-chain-foo", createMatch(), httpConnectionManager, createTls(),
        mock(TlsContextManager.class));
    LdsUpdate listenerUpdate = LdsUpdate.forTcpListener(
        Listener.create("listener", "10.1.2.3:2",
            ImmutableList.copyOf(Collections.singletonList(filterChain)), null, Protocol.TCP));

    xdsClient.deliverLdsUpdate(listenerUpdate);

    verify(listener, timeout(10000)).onNotServing(any());
  }

  @Test
  public void onChanged_listenerAddressWildcardPort()
      throws ExecutionException, InterruptedException, TimeoutException {
    xdsServerWrapper = new XdsServerWrapper("10.1.2.3:1", mockBuilder, listener,
        selectorManager, new FakeXdsClientPoolFactory(xdsClient),
        XdsServerTestHelper.RAW_BOOTSTRAP,
        filterRegistry, executor.getScheduledExecutorService());
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    String ldsResource = xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    assertThat(ldsResource).isEqualTo("grpc/server?udpa.resource.listening_address=10.1.2.3:1");
    VirtualHost virtualHost =
        VirtualHost.create(
            "virtual-host", Collections.singletonList("auth"), new ArrayList<Route>(),
            ImmutableMap.<String, FilterConfig>of());
    HttpConnectionManager httpConnectionManager = HttpConnectionManager.forVirtualHosts(
        0L, Collections.singletonList(virtualHost), new ArrayList<NamedFilterConfig>());
    EnvoyServerProtoData.FilterChain filterChain = EnvoyServerProtoData.FilterChain.create(
        "filter-chain-foo", createMatch(), httpConnectionManager, createTls(),
        mock(TlsContextManager.class));
    LdsUpdate listenerUpdate = LdsUpdate.forTcpListener(
        Listener.create("listener", "10.1.2.3:0",
            ImmutableList.copyOf(Collections.singletonList(filterChain)), null, Protocol.TCP));

    xdsClient.deliverLdsUpdate(listenerUpdate);

    verify(listener, timeout(10000)).onServing();
  }

  @Test
  public void discoverState_rds() throws Exception {
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    String ldsWatched = xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    assertThat(ldsWatched).isEqualTo("grpc/server?udpa.resource.listening_address=0.0.0.0:1");
    VirtualHost virtualHost = createVirtualHost("virtual-host-0");
    HttpConnectionManager hcmVirtual = HttpConnectionManager.forVirtualHosts(
            0L, Collections.singletonList(virtualHost), new ArrayList<NamedFilterConfig>());
    EnvoyServerProtoData.FilterChain f0 = createFilterChain("filter-chain-0", hcmVirtual);
    EnvoyServerProtoData.FilterChain f1 = createFilterChain("filter-chain-1", createRds("r0"));
    xdsClient.setExpectedRdsCount(3);
    xdsClient.deliverLdsUpdate(Arrays.asList(f0, f1), null);
    assertThat(start.isDone()).isFalse();
    assertThat(selectorManager.getSelectorToUpdateSelector()).isNull();
    verify(mockServer, never()).start();
    verify(listener, never()).onServing();

    EnvoyServerProtoData.FilterChain f2 = createFilterChain("filter-chain-2", createRds("r1"));
    EnvoyServerProtoData.FilterChain f3 = createFilterChain("filter-chain-3", createRds("r2"));
    xdsClient.deliverLdsUpdate(Arrays.asList(f0, f2), f3);
    verify(mockServer, never()).start();
    verify(listener, never()).onServing();
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);

    xdsClient.deliverRdsUpdate("r1",
            Collections.singletonList(createVirtualHost("virtual-host-1")));
    verify(mockServer, never()).start();
    xdsClient.deliverRdsUpdate("r2",
            Collections.singletonList(createVirtualHost("virtual-host-2")));
    start.get(5000, TimeUnit.MILLISECONDS);
    verify(mockServer).start();
    ServerRoutingConfig realConfig =
        selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().get(f0).get();
    assertThat(realConfig.virtualHosts()).isEqualTo(
        Collections.singletonList(createVirtualHost("virtual-host-0")));
    assertThat(realConfig.interceptors()).isEqualTo(ImmutableMap.of());
    assertThat(selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().size())
        .isEqualTo(2);
    realConfig = selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().get(f2).get();
    assertThat(realConfig.virtualHosts()).isEqualTo(
        Collections.singletonList(createVirtualHost("virtual-host-1")));
    assertThat(realConfig.interceptors()).isEqualTo(ImmutableMap.of());
    realConfig = selectorManager.getSelectorToUpdateSelector().getDefaultRoutingConfig().get();
    assertThat(realConfig.virtualHosts()).isEqualTo(
        Collections.singletonList(createVirtualHost("virtual-host-2")));
    assertThat(selectorManager.getSelectorToUpdateSelector().getDefaultSslContextProviderSupplier())
        .isEqualTo(f3.sslContextProviderSupplier());
  }

  @Test
  public void discoverState_oneRdsToMultipleFilterChain() throws Exception {
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    String ldsWatched = xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    assertThat(ldsWatched).isEqualTo("grpc/server?udpa.resource.listening_address=0.0.0.0:1");
    EnvoyServerProtoData.FilterChain f0 = createFilterChain("filter-chain-0", createRds("r0"));
    EnvoyServerProtoData.FilterChain f1 = createFilterChain("filter-chain-1", createRds("r0"));
    EnvoyServerProtoData.FilterChain f2 = createFilterChain("filter-chain-2", createRds("r0"));

    xdsClient.deliverLdsUpdate(Arrays.asList(f0, f1), f2);
    assertThat(start.isDone()).isFalse();
    assertThat(selectorManager.getSelectorToUpdateSelector()).isNull();

    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);
    xdsClient.deliverRdsUpdate("r0",
            Collections.singletonList(createVirtualHost("virtual-host-0")));
    start.get(5000, TimeUnit.MILLISECONDS);
    verify(mockServer, times(1)).start();
    ServerRoutingConfig realConfig =
        selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().get(f0).get();
    assertThat(realConfig.virtualHosts()).isEqualTo(
        Collections.singletonList(createVirtualHost("virtual-host-0")));
    assertThat(realConfig.interceptors()).isEqualTo(ImmutableMap.of());

    realConfig = selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().get(f1).get();
    assertThat(realConfig.virtualHosts()).isEqualTo(
        Collections.singletonList(createVirtualHost("virtual-host-0")));
    assertThat(realConfig.interceptors()).isEqualTo(ImmutableMap.of());

    realConfig = selectorManager.getSelectorToUpdateSelector().getDefaultRoutingConfig().get();
    assertThat(realConfig.virtualHosts()).isEqualTo(
        Collections.singletonList(createVirtualHost("virtual-host-0")));
    assertThat(realConfig.interceptors()).isEqualTo(ImmutableMap.of());
    assertThat(selectorManager.getSelectorToUpdateSelector().getDefaultSslContextProviderSupplier())
        .isSameInstanceAs(f2.sslContextProviderSupplier());

    EnvoyServerProtoData.FilterChain f3 = createFilterChain("filter-chain-3", createRds("r0"));
    EnvoyServerProtoData.FilterChain f4 = createFilterChain("filter-chain-4", createRds("r1"));
    EnvoyServerProtoData.FilterChain f5 = createFilterChain("filter-chain-4", createRds("r1"));
    xdsClient.setExpectedRdsCount(1);
    xdsClient.deliverLdsUpdate(Arrays.asList(f5, f3), f4);
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);
    xdsClient.deliverRdsUpdate("r1",
            Collections.singletonList(createVirtualHost("virtual-host-1")));
    xdsClient.deliverRdsUpdate("r0",
            Collections.singletonList(createVirtualHost("virtual-host-0")));

    assertThat(selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().size())
        .isEqualTo(2);
    realConfig = selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().get(f5).get();
    assertThat(realConfig.virtualHosts()).isEqualTo(
        Collections.singletonList(createVirtualHost("virtual-host-1")));
    assertThat(realConfig.interceptors()).isEqualTo(ImmutableMap.of());
    realConfig = selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().get(f3).get();
    assertThat(realConfig.virtualHosts()).isEqualTo(
        Collections.singletonList(createVirtualHost("virtual-host-0")));
    assertThat(realConfig.interceptors()).isEqualTo(ImmutableMap.of());

    realConfig = selectorManager.getSelectorToUpdateSelector().getDefaultRoutingConfig().get();
    assertThat(realConfig.virtualHosts()).isEqualTo(
        Collections.singletonList(createVirtualHost("virtual-host-1")));
    assertThat(realConfig.interceptors()).isEqualTo(ImmutableMap.of());

    assertThat(selectorManager.getSelectorToUpdateSelector().getDefaultSslContextProviderSupplier())
        .isSameInstanceAs(f4.sslContextProviderSupplier());
    verify(mockServer, times(1)).start();
    xdsServerWrapper.shutdown();
    verify(mockServer, times(1)).shutdown();
    when(mockServer.isTerminated()).thenReturn(true);
    xdsServerWrapper.awaitTermination();
    assertThat(xdsServerWrapper.isTerminated()).isTrue();
  }

  @Test
  public void discoverState_rds_onError_and_resourceNotExist() throws Exception {
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    String ldsWatched = xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    assertThat(ldsWatched).isEqualTo("grpc/server?udpa.resource.listening_address=0.0.0.0:1");
    VirtualHost virtualHost = createVirtualHost("virtual-host-0");
    HttpConnectionManager hcmVirtual = HttpConnectionManager.forVirtualHosts(
            0L, Collections.singletonList(virtualHost), new ArrayList<NamedFilterConfig>());
    EnvoyServerProtoData.FilterChain f0 = createFilterChain("filter-chain-0", hcmVirtual);
    EnvoyServerProtoData.FilterChain f1 = createFilterChain("filter-chain-1", createRds("r0"));
    xdsClient.deliverLdsUpdate(Arrays.asList(f0, f1), null);
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);
    xdsClient.rdsWatchers.get("r0").onResourceChanged(StatusOr.fromStatus(Status.CANCELLED));
    start.get(5000, TimeUnit.MILLISECONDS);
    assertThat(selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().size())
        .isEqualTo(2);
    ServerRoutingConfig realConfig =
        selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().get(f1).get();
    assertThat(realConfig.virtualHosts()).isEmpty();
    assertThat(realConfig.interceptors()).isEmpty();

    realConfig = selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().get(f0).get();
    assertThat(realConfig.virtualHosts()).isEqualTo(hcmVirtual.virtualHosts());
    assertThat(realConfig.interceptors()).isEqualTo(ImmutableMap.of());

    xdsClient.deliverRdsUpdate("r0",
            Collections.singletonList(createVirtualHost("virtual-host-1")));
    realConfig = selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().get(f1).get();
    assertThat(realConfig.virtualHosts()).isEqualTo(
        Collections.singletonList(createVirtualHost("virtual-host-1")));
    assertThat(realConfig.interceptors()).isEqualTo(ImmutableMap.of());

    xdsClient.rdsWatchers.get("r0").onAmbientError(Status.CANCELLED);
    realConfig = selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().get(f1).get();
    assertThat(realConfig.virtualHosts()).isEqualTo(
        Collections.singletonList(createVirtualHost("virtual-host-1")));
    assertThat(realConfig.interceptors()).isEqualTo(ImmutableMap.of());

    Status notFoundStatus = Status.NOT_FOUND.withDescription("Resource r0 does not exist");
    xdsClient.rdsWatchers.get("r0").onResourceChanged(StatusOr.fromStatus(notFoundStatus));
    realConfig = selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().get(f1).get();
    assertThat(realConfig.virtualHosts()).isEmpty();
    assertThat(realConfig.interceptors()).isEmpty();
  }

  @Test
  public void error() throws Exception {
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    String ldsResource = xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    Status notFoundStatus = Status.NOT_FOUND.withDescription(
        "FakeXdsClient: Resource not found: " + ldsResource);
    xdsClient.ldsWatcher.onResourceChanged(StatusOr.fromStatus(notFoundStatus));
    verify(listener, timeout(5000)).onNotServing(any());
    try {
      start.get(START_WAIT_AFTER_LISTENER_MILLIS, TimeUnit.MILLISECONDS);
      fail("server should not start()");
    } catch (TimeoutException ex) {
      // expect to block here.
      assertThat(start.isDone()).isFalse();
    }
    verify(listener, times(1)).onNotServing(any(StatusException.class));
    verify(mockBuilder, times(1)).build();
    FilterChain filterChain0 = createFilterChain("filter-chain-0", createRds("rds"));
    SslContextProviderSupplier sslSupplier0 = filterChain0.sslContextProviderSupplier();
    xdsClient.deliverLdsUpdate(Collections.singletonList(filterChain0), null);
    ResourceWatcher<RdsUpdate> saveRdsWatcher = xdsClient.rdsWatchers.get("rds");
    xdsClient.ldsWatcher.onResourceChanged(StatusOr.fromStatus(Status.INTERNAL));
    assertThat(selectorManager.getSelectorToUpdateSelector())
        .isSameInstanceAs(FilterChainSelector.NO_FILTER_CHAIN);
    verify(mockBuilder, times(1)).build();
    verify(listener, times(2)).onNotServing(any(StatusException.class));
    assertThat(sslSupplier0.isShutdown()).isFalse();

    when(mockServer.start()).thenThrow(new IOException("error!"))
            .thenReturn(mockServer);
    FilterChain filterChain1 = createFilterChain("filter-chain-1", createRds("rds"));
    SslContextProviderSupplier sslSupplier1 = filterChain1.sslContextProviderSupplier();
    xdsClient.deliverLdsUpdate(Collections.singletonList(filterChain1), null);
    assertThat(sslSupplier0.isShutdown()).isTrue();
    xdsClient.deliverRdsUpdate("rds",
            Collections.singletonList(createVirtualHost("virtual-host-1")));
    try {
      start.get(5000, TimeUnit.MILLISECONDS);
      fail("Start should throw exception");
    } catch (ExecutionException ex) {
      assertThat(ex.getCause()).isInstanceOf(IOException.class);
      assertThat(ex.getCause().getMessage()).isEqualTo("error!");
    }
    assertThat(executor.forwardNanos(RETRY_DELAY_NANOS)).isEqualTo(1);
    verify(mockBuilder, times(1)).build();
    verify(mockServer, times(2)).start();
    verify(listener, times(1)).onServing();
    assertThat(selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().size())
        .isEqualTo(1);
    ServerRoutingConfig realConfig =
        selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().get(filterChain1).get();
    assertThat(realConfig.virtualHosts()).isEqualTo(
        Collections.singletonList(createVirtualHost("virtual-host-1")));
    assertThat(realConfig.interceptors()).isEqualTo(ImmutableMap.of());

    // xds update after start
    xdsClient.deliverRdsUpdate("rds",
            Collections.singletonList(createVirtualHost("virtual-host-2")));
    assertThat(sslSupplier1.isShutdown()).isFalse();
    xdsClient.ldsWatcher.onAmbientError(Status.DEADLINE_EXCEEDED);
    verify(mockBuilder, times(1)).build();
    verify(mockServer, times(2)).start();
    verify(listener, times(2)).onNotServing(any(StatusException.class));
    assertThat(selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().size())
        .isEqualTo(1);
    realConfig = selectorManager.getSelectorToUpdateSelector().getRoutingConfigs()
        .get(filterChain1).get();
    assertThat(realConfig.virtualHosts()).isEqualTo(
        Collections.singletonList(createVirtualHost("virtual-host-2")));
    assertThat(realConfig.interceptors()).isEqualTo(ImmutableMap.of());

    assertThat(sslSupplier1.isShutdown()).isFalse();

    // not serving after serving
    xdsClient.ldsWatcher.onResourceChanged(StatusOr.fromStatus(notFoundStatus));
    assertThat(xdsClient.rdsWatchers).isEmpty();
    verify(mockServer, times(3)).shutdown(); // This is the 3rd shutdown in the test.
    when(mockServer.isShutdown()).thenReturn(true);
    assertThat(selectorManager.getSelectorToUpdateSelector())
        .isSameInstanceAs(FilterChainSelector.NO_FILTER_CHAIN);
    verify(listener, times(3)).onNotServing(any(StatusException.class));
    assertThat(sslSupplier1.isShutdown()).isTrue();
    assertThat(xdsClient.rdsWatchers.get("rds")).isNull();
    // no op
    saveRdsWatcher.onResourceChanged(StatusOr.fromValue(
        new RdsUpdate(Collections.singletonList(createVirtualHost("virtual-host-1")))));
    verify(mockBuilder, times(1)).build();
    verify(mockServer, times(2)).start();
    verify(listener, times(1)).onServing();

    // cancel retry
    when(mockServer.start()).thenThrow(new IOException("error1!"))
            .thenThrow(new IOException("error2!"))
            .thenReturn(mockServer);
    FilterChain filterChain2 = createFilterChain("filter-chain-2", createRds("rds"));
    SslContextProviderSupplier sslSupplier2 = filterChain2.sslContextProviderSupplier();
    xdsClient.deliverLdsUpdate(Collections.singletonList(filterChain2), null);
    xdsClient.deliverRdsUpdate("rds",
            Collections.singletonList(createVirtualHost("virtual-host-1")));
    assertThat(sslSupplier1.isShutdown()).isTrue();
    verify(mockBuilder, times(2)).build();
    when(mockServer.isShutdown()).thenReturn(false);
    verify(mockServer, times(3)).start();
    verify(listener, times(1)).onServing();
    verify(listener, times(3)).onNotServing(any(StatusException.class));
    assertThat(selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().size())
        .isEqualTo(1);
    realConfig = selectorManager.getSelectorToUpdateSelector().getRoutingConfigs()
        .get(filterChain2).get();
    assertThat(realConfig.virtualHosts()).isEqualTo(
        Collections.singletonList(createVirtualHost("virtual-host-1")));
    assertThat(realConfig.interceptors()).isEqualTo(ImmutableMap.of());

    assertThat(executor.numPendingTasks()).isEqualTo(1);
    xdsClient.ldsWatcher.onResourceChanged(StatusOr.fromStatus(notFoundStatus));
    verify(mockServer, times(4)).shutdown();
    verify(listener, times(4)).onNotServing(any(StatusException.class));
    verify(listener, times(1)).onNotServing(any(IOException.class));
    when(mockServer.isShutdown()).thenReturn(true);
    assertThat(executor.numPendingTasks()).isEqualTo(0);
    assertThat(sslSupplier2.isShutdown()).isTrue();

    // serving after not serving
    FilterChain filterChain3 = createFilterChain("filter-chain-2", createRds("rds"));
    SslContextProviderSupplier sslSupplier3 = filterChain3.sslContextProviderSupplier();
    xdsClient.deliverLdsUpdate(Collections.singletonList(filterChain3), null);
    xdsClient.deliverRdsUpdate("rds",
            Collections.singletonList(createVirtualHost("virtual-host-1")));
    verify(mockBuilder, times(3)).build();
    verify(mockServer, times(4)).start();
    verify(listener, times(1)).onServing();
    when(mockServer.isShutdown()).thenReturn(false);
    verify(listener, times(4)).onNotServing(any(StatusException.class));

    assertThat(selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().size())
        .isEqualTo(1);
    realConfig = selectorManager.getSelectorToUpdateSelector().getRoutingConfigs()
        .get(filterChain3).get();
    assertThat(realConfig.virtualHosts()).isEqualTo(
        Collections.singletonList(createVirtualHost("virtual-host-1")));
    assertThat(realConfig.interceptors()).isEqualTo(ImmutableMap.of());

    xdsServerWrapper.shutdown();
    verify(mockServer, times(5)).shutdown();
    assertThat(sslSupplier3.isShutdown()).isTrue();
    when(mockServer.awaitTermination(anyLong(), any(TimeUnit.class))).thenReturn(true);
    assertThat(xdsServerWrapper.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void interceptor_success() throws Exception {
    ArgumentCaptor<ConfigApplyingInterceptor> interceptorCaptor =
        ArgumentCaptor.forClass(ConfigApplyingInterceptor.class);
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    verify(mockBuilder).intercept(interceptorCaptor.capture());
    ConfigApplyingInterceptor interceptor = interceptorCaptor.getValue();
    RouteMatch routeMatch =
        RouteMatch.create(
            PathMatcher.fromPath("/FooService/barMethod", true),
            Collections.<HeaderMatcher>emptyList(), null);
    Route route = Route.forAction(routeMatch, null,
        ImmutableMap.<String, FilterConfig>of());
    VirtualHost virtualHost  = VirtualHost.create(
        "v1", Collections.singletonList("foo.google.com"), Arrays.asList(route),
        ImmutableMap.<String, FilterConfig>of());
    final List<Integer> interceptorTrace = new ArrayList<>();
    ServerInterceptor interceptor0 = new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
          Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        interceptorTrace.add(0);
        return next.startCall(call, headers);
      }
    };
    ServerRoutingConfig realConfig = ServerRoutingConfig.create(
        ImmutableList.of(virtualHost), ImmutableMap.of(route, interceptor0));
    ServerCall<Void, Void> serverCall = mock(ServerCall.class);
    when(serverCall.getMethodDescriptor()).thenReturn(createMethod("FooService/barMethod"));
    when(serverCall.getAttributes()).thenReturn(
        Attributes.newBuilder().set(ATTR_SERVER_ROUTING_CONFIG,
            new AtomicReference<>(realConfig)).build());
    when(serverCall.getAuthority()).thenReturn("foo.google.com");
    ServerCallHandler<Void, Void> next = mock(ServerCallHandler.class);
    interceptor.interceptCall(serverCall, new Metadata(), next);
    verify(next).startCall(eq(serverCall), any(Metadata.class));
    assertThat(interceptorTrace).isEqualTo(Arrays.asList(0));
  }

  @Test
  @SuppressWarnings("unchecked")
  public void interceptor_preferSuffixOverLongerPrefixVirtualHost() throws Exception {
    ArgumentCaptor<ConfigApplyingInterceptor> interceptorCaptor =
        ArgumentCaptor.forClass(ConfigApplyingInterceptor.class);
    SettableFuture<Server> start = SettableFuture.create();
    scheduleServerStart(xdsServerWrapper, start);
    xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    verify(mockBuilder).intercept(interceptorCaptor.capture());
    ConfigApplyingInterceptor interceptor = interceptorCaptor.getValue();
    RouteMatch routeMatch = RouteMatch.withPathExactOnly("/FooService/barMethod");
    Route prefixRoute = Route.forNonForwardingAction(
        routeMatch, ImmutableMap.of("prefix", mock(FilterConfig.class)));
    Route suffixRoute = Route.forNonForwardingAction(
        routeMatch, ImmutableMap.of("suffix", mock(FilterConfig.class)));
    VirtualHost prefixVhost = VirtualHost.create(
        "prefix-vhost", Collections.singletonList("foo.bar.*"),
        Collections.singletonList(prefixRoute), NO_FILTER_OVERRIDES);
    VirtualHost suffixVhost = VirtualHost.create(
        "suffix-vhost", Collections.singletonList("*.159"),
        Collections.singletonList(suffixRoute), NO_FILTER_OVERRIDES);
    final List<String> interceptorTrace = new ArrayList<>();
    ServerInterceptor prefixInterceptor = new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
          Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        interceptorTrace.add("prefix");
        return next.startCall(call, headers);
      }
    };
    ServerInterceptor suffixInterceptor = new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
          Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        interceptorTrace.add("suffix");
        return next.startCall(call, headers);
      }
    };
    ServerRoutingConfig routingConfig = ServerRoutingConfig.create(
        ImmutableList.of(prefixVhost, suffixVhost),
        ImmutableMap.of(prefixRoute, prefixInterceptor, suffixRoute, suffixInterceptor));
    ServerCall<Void, Void> serverCall = mock(ServerCall.class);
    when(serverCall.getMethodDescriptor()).thenReturn(createMethod("FooService/barMethod"));
    when(serverCall.getAttributes()).thenReturn(
        Attributes.newBuilder().set(ATTR_SERVER_ROUTING_CONFIG,
            new AtomicReference<>(routingConfig)).build());
    when(serverCall.getAuthority()).thenReturn("foo.bar.159");
    ServerCallHandler<Void, Void> next = mock(ServerCallHandler.class);
    interceptor.interceptCall(serverCall, new Metadata(), next);
    verify(next).startCall(eq(serverCall), any(Metadata.class));
    assertThat(interceptorTrace).containsExactly("suffix");
  }

  @Test
  @SuppressWarnings("unchecked")
  public void interceptor_virtualHostNotMatch() throws Exception {
    ArgumentCaptor<ConfigApplyingInterceptor> interceptorCaptor =
            ArgumentCaptor.forClass(ConfigApplyingInterceptor.class);
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    verify(mockBuilder).intercept(interceptorCaptor.capture());
    ConfigApplyingInterceptor interceptor = interceptorCaptor.getValue();
    ServerRoutingConfig routingConfig =
        createRoutingConfig("/FooService/barMethod", "foo.google.com");
    ServerCall<Void, Void> serverCall = mock(ServerCall.class);
    when(serverCall.getAttributes()).thenReturn(
        Attributes.newBuilder().set(ATTR_SERVER_ROUTING_CONFIG,
            new AtomicReference<>(routingConfig)).build());
    when(serverCall.getAuthority()).thenReturn("not-match.google.com");

    Filter.Provider filterProvider = mock(Filter.Provider.class);
    when(filterProvider.typeUrls()).thenReturn(new String[]{"filter-type-url"});
    when(filterProvider.isServerFilter()).thenReturn(true);
    filterRegistry.register(filterProvider);

    ServerCallHandler<Void, Void> next = mock(ServerCallHandler.class);
    interceptor.interceptCall(serverCall, new Metadata(), next);
    verify(next, never()).startCall(any(ServerCall.class), any(Metadata.class));
    ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
    verify(serverCall).close(statusCaptor.capture(), any(Metadata.class));
    Status status = statusCaptor.getValue();
    assertThat(status.getCode()).isEqualTo(Status.UNAVAILABLE.getCode());
    assertThat(status.getDescription()).isEqualTo("Could not find xDS virtual host matching RPC");
  }

  @Test
  @SuppressWarnings("unchecked")
  public void interceptor_routeNotMatch() throws Exception {
    ArgumentCaptor<ConfigApplyingInterceptor> interceptorCaptor =
            ArgumentCaptor.forClass(ConfigApplyingInterceptor.class);
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    verify(mockBuilder).intercept(interceptorCaptor.capture());
    ConfigApplyingInterceptor interceptor = interceptorCaptor.getValue();
    ServerRoutingConfig routingConfig =
        createRoutingConfig("/FooService/barMethod", "foo.google.com");
    ServerCall<Void, Void> serverCall = mock(ServerCall.class);
    when(serverCall.getAttributes()).thenReturn(
            Attributes.newBuilder()
                .set(ATTR_SERVER_ROUTING_CONFIG, new AtomicReference<>(routingConfig)).build());
    when(serverCall.getMethodDescriptor()).thenReturn(createMethod("NotMatchMethod"));
    when(serverCall.getAuthority()).thenReturn("foo.google.com");

    Filter.Provider filterProvider = mock(Filter.Provider.class);
    when(filterProvider.typeUrls()).thenReturn(new String[]{"filter-type-url"});
    when(filterProvider.isServerFilter()).thenReturn(true);
    filterRegistry.register(filterProvider);

    ServerCallHandler<Void, Void> next = mock(ServerCallHandler.class);
    interceptor.interceptCall(serverCall, new Metadata(), next);
    verify(next, never()).startCall(any(ServerCall.class), any(Metadata.class));
    ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
    verify(serverCall).close(statusCaptor.capture(), any(Metadata.class));
    Status status = statusCaptor.getValue();
    assertThat(status.getCode()).isEqualTo(Status.UNAVAILABLE.getCode());
    assertThat(status.getDescription()).isEqualTo("Could not find xDS route matching RPC");
  }

  @Test
  @SuppressWarnings("unchecked")
  public void interceptor_invalidRouteAction() throws Exception {
    ArgumentCaptor<ConfigApplyingInterceptor> interceptorCaptor =
        ArgumentCaptor.forClass(ConfigApplyingInterceptor.class);
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    verify(mockBuilder).intercept(interceptorCaptor.capture());
    ConfigApplyingInterceptor interceptor = interceptorCaptor.getValue();
    ServerRoutingConfig routingConfig =
        createRoutingConfig(
            "/FooService/barMethod",
            "foo.google.com",
            Route.RouteAction.forCluster(
                "cluster", Collections.<Route.RouteAction.HashPolicy>emptyList(), null, null,
                false));
    ServerCall<Void, Void> serverCall = mock(ServerCall.class);
    when(serverCall.getAttributes()).thenReturn(
        Attributes.newBuilder()
            .set(ATTR_SERVER_ROUTING_CONFIG, new AtomicReference<>(routingConfig)).build());
    when(serverCall.getMethodDescriptor()).thenReturn(createMethod("FooService/barMethod"));
    when(serverCall.getAuthority()).thenReturn("foo.google.com");

    Filter.Provider filterProvider = mock(Filter.Provider.class);
    when(filterProvider.typeUrls()).thenReturn(new String[]{"filter-type-url"});
    when(filterProvider.isServerFilter()).thenReturn(true);
    filterRegistry.register(filterProvider);

    ServerCallHandler<Void, Void> next = mock(ServerCallHandler.class);
    interceptor.interceptCall(serverCall, new Metadata(), next);
    verify(next, never()).startCall(any(ServerCall.class), any(Metadata.class));
    ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
    verify(serverCall).close(statusCaptor.capture(), any(Metadata.class));
    Status status = statusCaptor.getValue();
    assertThat(status.getCode()).isEqualTo(Status.UNAVAILABLE.getCode());
    assertThat(status.getDescription()).isEqualTo("Invalid xDS route action for matching "
        + "route: only Route.non_forwarding_action should be allowed.");
  }

  @Test
  @SuppressWarnings("unchecked")
  public void interceptor_failingRouterConfig() throws Exception {
    ArgumentCaptor<ConfigApplyingInterceptor> interceptorCaptor =
            ArgumentCaptor.forClass(ConfigApplyingInterceptor.class);
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    verify(mockBuilder).intercept(interceptorCaptor.capture());
    ConfigApplyingInterceptor interceptor = interceptorCaptor.getValue();
    ServerCall<Void, Void> serverCall = mock(ServerCall.class);

    when(serverCall.getAttributes()).thenReturn(
        Attributes.newBuilder().set(ATTR_SERVER_ROUTING_CONFIG,
            new AtomicReference<>(ServerRoutingConfig.FAILING_ROUTING_CONFIG)).build());

    ServerCallHandler<Void, Void> next = mock(ServerCallHandler.class);
    interceptor.interceptCall(serverCall, new Metadata(), next);
    verify(next, never()).startCall(any(ServerCall.class), any(Metadata.class));
    ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
    verify(serverCall).close(statusCaptor.capture(), any(Metadata.class));
    Status status = statusCaptor.getValue();
    assertThat(status.getCode()).isEqualTo(Status.UNAVAILABLE.getCode());
    assertThat(status.getDescription()).isEqualTo(
        "Missing or broken xDS routing config: RDS config unavailable.");
  }

  @Test
  @SuppressWarnings("unchecked")
  public void buildInterceptor_inline() throws Exception {
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    xdsClient.ldsResource.get(5, TimeUnit.SECONDS);
    RouteMatch routeMatch =
        RouteMatch.create(
            PathMatcher.fromPath("/FooService/barMethod", true),
            Collections.<HeaderMatcher>emptyList(), null);

    Filter filter = mock(Filter.class);
    Filter.Provider filterProvider = mock(Filter.Provider.class);
    when(filterProvider.typeUrls()).thenReturn(new String[]{"filter-type-url"});
    when(filterProvider.isServerFilter()).thenReturn(true);
    when(filterProvider.newInstance(any(FilterContext.class))).thenReturn(filter);
    filterRegistry.register(filterProvider);

    FilterConfig f0 = mock(FilterConfig.class);
    FilterConfig f0Override = mock(FilterConfig.class);
    when(f0.typeUrl()).thenReturn("filter-type-url");
    when(f0Override.typeUrl()).thenReturn("filter-type-url");
    final List<Integer> interceptorTrace = new ArrayList<>();
    ServerInterceptor interceptor0 = new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
          Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        interceptorTrace.add(0);
        return next.startCall(call, headers);
      }
    };
    ServerInterceptor interceptor1 = new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
          Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        interceptorTrace.add(1);
        return next.startCall(call, headers);
      }
    };
    when(filter.buildServerInterceptor(eq(f0), isNull(), any(ServerBuildContext.class)))
        .thenReturn(interceptor0);
    when(filter.buildServerInterceptor(eq(f0), eq(f0Override), any(ServerBuildContext.class)))
        .thenReturn(interceptor1);
    Route route = Route.forAction(routeMatch, null,
        ImmutableMap.<String, FilterConfig>of());
    VirtualHost virtualHost  = VirtualHost.create(
        "v1", Collections.singletonList("foo.google.com"), Arrays.asList(route),
        ImmutableMap.of("filter-config-name-0", f0Override));
    HttpConnectionManager hcmVirtual = HttpConnectionManager.forVirtualHosts(
        0L, Collections.singletonList(virtualHost),
        Arrays.asList(new NamedFilterConfig("filter-config-name-0", f0),
            new NamedFilterConfig("filter-config-name-1", f0)));
    EnvoyServerProtoData.FilterChain filterChain = createFilterChain("filter-chain-0", hcmVirtual);
    xdsClient.deliverLdsUpdate(Collections.singletonList(filterChain), null);
    start.get(5000, TimeUnit.MILLISECONDS);
    verify(mockServer).start();
    assertThat(selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().size())
        .isEqualTo(1);
    ServerInterceptor realInterceptor = selectorManager.getSelectorToUpdateSelector()
        .getRoutingConfigs().get(filterChain).get().interceptors().get(route);
    assertThat(realInterceptor).isNotNull();

    ServerCall<Void, Void> serverCall = mock(ServerCall.class);
    ServerCallHandler<Void, Void> mockNext = mock(ServerCallHandler.class);
    final ServerCall.Listener<Void> listener = new ServerCall.Listener<Void>() {};
    when(mockNext.startCall(any(ServerCall.class), any(Metadata.class))).thenReturn(listener);
    realInterceptor.interceptCall(serverCall, new Metadata(), mockNext);
    assertThat(interceptorTrace).isEqualTo(Arrays.asList(1, 0));
    verify(mockNext).startCall(eq(serverCall), any(Metadata.class));
  }

  @Test
  @SuppressWarnings("unchecked")
  public void buildInterceptor_rds() throws Exception {
    final SettableFuture<Server> start = SettableFuture.create();
    Executors.newSingleThreadExecutor().execute(new Runnable() {
      @Override
      public void run() {
        try {
          start.set(xdsServerWrapper.start());
        } catch (Exception ex) {
          start.setException(ex);
        }
      }
    });
    xdsClient.ldsResource.get(5, TimeUnit.SECONDS);

    Filter filter = mock(Filter.class);
    Filter.Provider filterProvider = mock(Filter.Provider.class);
    when(filterProvider.typeUrls()).thenReturn(new String[]{"filter-type-url"});
    when(filterProvider.isServerFilter()).thenReturn(true);
    when(filterProvider.newInstance(any(FilterContext.class))).thenReturn(filter);
    filterRegistry.register(filterProvider);

    FilterConfig f0 = mock(FilterConfig.class);
    FilterConfig f0Override = mock(FilterConfig.class);
    when(f0.typeUrl()).thenReturn("filter-type-url");
    when(f0Override.typeUrl()).thenReturn("filter-type-url");
    final List<Integer> interceptorTrace = new ArrayList<>();
    ServerInterceptor interceptor0 = new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
          Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        interceptorTrace.add(0);
        return next.startCall(call, headers);
      }
    };
    ServerInterceptor interceptor1 = new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
          Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        interceptorTrace.add(1);
        return next.startCall(call, headers);
      }
    };
    when(filter.buildServerInterceptor(eq(f0), isNull(), any(ServerBuildContext.class)))
        .thenReturn(interceptor0);
    when(filter.buildServerInterceptor(eq(f0), eq(f0Override), any(ServerBuildContext.class)))
        .thenReturn(interceptor1);
    RouteMatch routeMatch =
        RouteMatch.create(
            PathMatcher.fromPath("/FooService/barMethod", true),
            Collections.<HeaderMatcher>emptyList(), null);

    HttpConnectionManager rdsHcm = HttpConnectionManager.forRdsName(0L, "r0",
        Arrays.asList(new NamedFilterConfig("filter-config-name-0", f0),
            new NamedFilterConfig("filter-config-name-1", f0)));
    EnvoyServerProtoData.FilterChain filterChain = createFilterChain("filter-chain-0", rdsHcm);
    xdsClient.deliverLdsUpdate(Collections.singletonList(filterChain), null);
    Route route = Route.forAction(routeMatch, null,
        ImmutableMap.<String, FilterConfig>of());
    VirtualHost virtualHost  = VirtualHost.create(
        "v1", Collections.singletonList("foo.google.com"), Arrays.asList(route),
        ImmutableMap.of("filter-config-name-0", f0Override));
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);
    xdsClient.deliverRdsUpdate("r0", Collections.singletonList(virtualHost));
    start.get(5000, TimeUnit.MILLISECONDS);
    verify(mockServer).start();
    assertThat(selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().size())
        .isEqualTo(1);
    ServerInterceptor realInterceptor = selectorManager.getSelectorToUpdateSelector()
        .getRoutingConfigs().get(filterChain).get().interceptors().get(route);
    assertThat(realInterceptor).isNotNull();

    ServerCall<Void, Void> serverCall = mock(ServerCall.class);
    ServerCallHandler<Void, Void> mockNext = mock(ServerCallHandler.class);
    final ServerCall.Listener<Void> listener = new ServerCall.Listener<Void>() {};
    when(mockNext.startCall(any(ServerCall.class), any(Metadata.class))).thenReturn(listener);
    realInterceptor.interceptCall(serverCall, new Metadata(), mockNext);
    assertThat(interceptorTrace).isEqualTo(Arrays.asList(1, 0));
    verify(mockNext).startCall(eq(serverCall), any(Metadata.class));

    virtualHost  = VirtualHost.create(
        "v1", Collections.singletonList("foo.google.com"), Arrays.asList(route),
         ImmutableMap.<String, FilterConfig>of());
    xdsClient.deliverRdsUpdate("r0", Collections.singletonList(virtualHost));
    realInterceptor = selectorManager.getSelectorToUpdateSelector().getRoutingConfigs()
        .get(filterChain).get().interceptors().get(route);
    assertThat(realInterceptor).isNotNull();
    interceptorTrace.clear();
    realInterceptor.interceptCall(serverCall, new Metadata(), mockNext);
    assertThat(interceptorTrace).isEqualTo(Arrays.asList(0, 0));
    verify(mockNext, times(2)).startCall(eq(serverCall), any(Metadata.class));

    Status notFoundStatus = Status.NOT_FOUND.withDescription("Resource r0 does not exist");
    xdsClient.rdsWatchers.get("r0").onResourceChanged(StatusOr.fromStatus(notFoundStatus));
    assertThat(selectorManager.getSelectorToUpdateSelector().getRoutingConfigs()
        .get(filterChain).get()).isEqualTo(noopConfig);
  }

  // Begin filter state tests.

  @Test
  public void filterState_survivesLds() {
    StatefulFilter.Provider statefulFilterProvider = new StatefulFilter.Provider();
    FilterRegistry filterRegistry = filterStateTestFilterRegistry(statefulFilterProvider);
    SettableFuture<Server> serverStart = filterStateTestStartServer(filterRegistry);

    VirtualHost vhost = filterStateTestVhost();

    // LDS 1.
    FilterChain lds1FilterChain = createFilterChain("chain_0",
        createHcm(vhost, filterStateTestConfigs(STATEFUL_1, STATEFUL_2)));
    xdsClient.deliverLdsUpdate(lds1FilterChain, null);
    verifyServerStarted(serverStart);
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
    FilterChain lds2FilterChain = createFilterChain("chain_0",
        createHcm(vhost, filterStateTestConfigs(STATEFUL_1, STATEFUL_2)));
    xdsClient.deliverLdsUpdate(lds2FilterChain, null);
    ImmutableList<StatefulFilter> lds2Snapshot = statefulFilterProvider.getAllInstances();
    // Filter names hasn't changed, so expecting no new StatefulFilter instances.
    assertWithMessage("LDS 2: Expected Filter instances to be reused across LDS updates")
        .that(lds2Snapshot).isEqualTo(lds1Snapshot);

    // LDS 3: Filter "STATEFUL_2" removed.
    FilterChain lds3FilterChain = createFilterChain("chain_0",
        createHcm(vhost, filterStateTestConfigs(STATEFUL_1)));
    xdsClient.deliverLdsUpdate(lds3FilterChain, null);
    ImmutableList<StatefulFilter> lds3Snapshot = statefulFilterProvider.getAllInstances();
    // Again, no new StatefulFilter instances should be created.
    assertWithMessage("LDS 3: Expected Filter instances to be reused across LDS updates")
        .that(lds3Snapshot).isEqualTo(lds1Snapshot);
    // Verify the shutdown state.
    assertThat(lds1Filter1.isShutdown()).isFalse();
    assertWithMessage("LDS 3: Expected %s to be shut down", lds1Filter2)
        .that(lds1Filter2.isShutdown()).isTrue();

    // LDS 4: Filter "STATEFUL_2" added back.
    FilterChain lds4FilterChain = createFilterChain("chain_0",
        createHcm(vhost, filterStateTestConfigs(STATEFUL_1, STATEFUL_2)));
    xdsClient.deliverLdsUpdate(lds4FilterChain, null);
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

  @Test
  public void filterState_survivesRds() throws Exception {
    StatefulFilter.Provider statefulFilterProvider = new StatefulFilter.Provider();
    FilterRegistry filterRegistry = filterStateTestFilterRegistry(statefulFilterProvider);
    SettableFuture<Server> serverStart = filterStateTestStartServer(filterRegistry);

    String rdsName = "rds.example.com";

    // LDS 1.
    FilterChain fc1 = createFilterChain("fc1",
        createHcmForRds(rdsName, filterStateTestConfigs(STATEFUL_1, STATEFUL_2)));
    xdsClient.deliverLdsUpdate(fc1, null);
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);
    verify(listener, never()).onServing();
    // Filters are staged and created when the selector is published after RDS arrives.
    assertWithMessage("LDS 1: expected no filter instances before RDS resolves")
        .that(statefulFilterProvider.getAllInstances()).isEmpty();

    // RDS 1.
    VirtualHost vhost1 = filterStateTestVhost();
    xdsClient.deliverRdsUpdate(rdsName, vhost1);
    verifyServerStarted(serverStart);
    assertThat(getSelectorRoutingConfigs()).hasSize(1);
    assertThat(getSelectorVhosts(fc1)).containsExactly(vhost1);
    ImmutableList<StatefulFilter> rds1Snapshot = statefulFilterProvider.getAllInstances();
    assertWithMessage("RDS 1: expected to create filter instances").that(rds1Snapshot).hasSize(2);
    // Naming: rds<RDS#>Filter<name#>
    StatefulFilter rds1Filter1 = rds1Snapshot.get(0);
    StatefulFilter rds1Filter2 = rds1Snapshot.get(1);
    assertThat(rds1Filter1).isNotSameInstanceAs(rds1Filter2);

    // RDS 2: exactly the same as RDS 1.
    xdsClient.deliverRdsUpdate(rdsName, vhost1);
    assertThat(getSelectorRoutingConfigs()).hasSize(1);
    assertThat(getSelectorVhosts(fc1)).containsExactly(vhost1);
    ImmutableList<StatefulFilter> rds2Snapshot = statefulFilterProvider.getAllInstances();
    // Neither should any subsequent RDS updates.
    assertWithMessage("RDS 2: Expected Filter instances to be reused across RDS route updates")
        .that(rds2Snapshot).isEqualTo(rds1Snapshot);

    // RDS 3: Contains a per-route override for STATEFUL_1.
    VirtualHost vhost3 = filterStateTestVhost(vhost1.name(), ImmutableMap.of(
        STATEFUL_1, new Config("RDS3")
    ));
    xdsClient.deliverRdsUpdate(rdsName, vhost3);
    assertThat(getSelectorRoutingConfigs()).hasSize(1);
    assertThat(getSelectorVhosts(fc1)).containsExactly(vhost3);
    ImmutableList<StatefulFilter> rds3Snapshot = statefulFilterProvider.getAllInstances();
    // As with any other Route update, typed_per_filter_config overrides should not result in
    // creating new filter instances.
    assertWithMessage("RDS 3: Expected Filter instances to be reused on per-route filter overrides")
        .that(rds3Snapshot).isEqualTo(rds1Snapshot);
  }

  @Test
  public void filterState_uniquePerFilterChain() {
    StatefulFilter.Provider statefulFilterProvider = new StatefulFilter.Provider();
    FilterRegistry filterRegistry = filterStateTestFilterRegistry(statefulFilterProvider);
    SettableFuture<Server> serverStart = filterStateTestStartServer(filterRegistry);

    // Prepare multiple filter chains matchers for testing.
    FilterChainMatch matcherA = createMatchSrcIp("3fff:a::/32");
    FilterChainMatch matcherB = createMatchSrcIp("3fff:b::/32");

    // Vhosts won't change too.
    VirtualHost vhostA = filterStateTestVhost("stateful_vhost_a");
    VirtualHost vhostB = filterStateTestVhost("stateful_vhost_b");

    // LDS 1.
    FilterChain lds1ChainA = createFilterChain("chain_a",
        createHcm(vhostA, filterStateTestConfigs(STATEFUL_1, STATEFUL_2)),
        matcherA);
    FilterChain lds1ChainB = createFilterChain("chain_b",
        createHcm(vhostB, filterStateTestConfigs(STATEFUL_2)),
        matcherB);

    xdsClient.deliverLdsUpdate(ImmutableList.of(lds1ChainA, lds1ChainB), null);
    verifyServerStarted(serverStart);
    ImmutableList<StatefulFilter> lds1Snapshot = statefulFilterProvider.getAllInstances();
    // Verify that filter with name STATEFUL_2 produced separate instances unique per filter chain.
    assertWithMessage("LDS 1: expected to create filter instances").that(lds1Snapshot).hasSize(3);
    // Naming: lds<LDS#>Chain<name>Filter<name#>
    StatefulFilter lds1ChainAFilter1 = lds1Snapshot.get(0);
    StatefulFilter lds1ChainAFilter2 = lds1Snapshot.get(1);
    StatefulFilter lds1ChainBFilter2 = lds1Snapshot.get(2);
    assertThat(lds1ChainAFilter2).isNotSameInstanceAs(lds1ChainBFilter2);

    // LDS 2: In chain B filter with name STATEFUL_1 is replaced STATEFUL_2.
    FilterChain lds2ChainA = createFilterChain("chain_a",
        createHcm(vhostA, filterStateTestConfigs(STATEFUL_1, STATEFUL_2)),
        matcherA);
    FilterChain lds2ChainB = createFilterChain("chain_b",
        createHcm(vhostB, filterStateTestConfigs(STATEFUL_1)),
        matcherB);

    xdsClient.deliverLdsUpdate(ImmutableList.of(lds2ChainA, lds2ChainB), null);
    ImmutableList<StatefulFilter> lds2Snapshot = statefulFilterProvider.getAllInstances();
    assertWithMessage("LDS 2: expected a distinct instance of filter %s for Chain B", STATEFUL_1)
        .that(lds2Snapshot).hasSize(4);
    StatefulFilter lds2ChainBFilter1 = lds2Snapshot.get(3);
    assertThat(lds2ChainBFilter1).isNotSameInstanceAs(lds1ChainAFilter1);
    // Confirm correct STATEFUL_2 has been shut down.
    assertThat(lds1ChainBFilter2.isShutdown()).isTrue();
    assertThat(lds1ChainAFilter2.isShutdown()).isFalse();

    // LDS 3: Add default chain
    // Default filter chain is an exception from the uniqueness rule, and we need to make sure
    // that this is accounted for when we're tracking active filters per unique FilterChain.
    FilterChain lds3ChainDefault = createFilterChain("chain_default",
        createHcm(vhostA, filterStateTestConfigs(STATEFUL_1, STATEFUL_2)),
        matcherA);
    xdsClient.deliverLdsUpdate(ImmutableList.of(lds2ChainA, lds2ChainB), lds3ChainDefault);
    ImmutableList<StatefulFilter> lds3Snapshot = statefulFilterProvider.getAllInstances();
    assertWithMessage("LDS 3: Expected two new distinct filter instances for default chain")
        .that(lds3Snapshot).hasSize(6);
    StatefulFilter lds3ChainDefaultFilter1 = lds3Snapshot.get(4);
    StatefulFilter lds3ChainDefaultFilter2 = lds3Snapshot.get(5);
    // STATEFUL_1 in default chain not the same STATEFUL_1 in chain A or B
    assertThat(lds3ChainDefaultFilter1).isNotSameInstanceAs(lds1ChainAFilter1);
    assertThat(lds3ChainDefaultFilter1).isNotSameInstanceAs(lds2ChainBFilter1);
    // STATEFUL_2 in default chain not the same STATEFUL_1 in chain A
    assertThat(lds3ChainDefaultFilter2).isNotSameInstanceAs(lds1ChainAFilter2);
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
    // Setup the server with filter containing StatefulFilter.Provider for two distict type URLs.
    StatefulFilter.Provider statefulFilterProvider = new StatefulFilter.Provider();
    String altTypeUrl = "type.googleapis.com/grpc.test.AltStatefulFilter";
    StatefulFilter.Provider altStatefulFilterProvider = new StatefulFilter.Provider(altTypeUrl);
    FilterRegistry filterRegistry = FilterRegistry.newRegistry()
        .register(statefulFilterProvider, altStatefulFilterProvider, ROUTER_FILTER_PROVIDER);
    SettableFuture<Server> serverStart = filterStateTestStartServer(filterRegistry);

    // Test a normal chain and the default chain, as it's handled separately.
    VirtualHost vhost = filterStateTestVhost();

    // LDS 1.
    ImmutableList<NamedFilterConfig> lds1Confgs = filterStateTestConfigs(STATEFUL_1, STATEFUL_2);
    FilterChain lds1ChainA = createFilterChain("chain_a", createHcm(vhost, lds1Confgs));
    FilterChain lds1ChainDefault = createFilterChain("chain_default", createHcm(vhost, lds1Confgs));
    xdsClient.deliverLdsUpdate(lds1ChainA, lds1ChainDefault);
    verifyServerStarted(serverStart);
    ImmutableList<StatefulFilter> lds1Snapshot = statefulFilterProvider.getAllInstances();
    assertWithMessage("LDS 1: expected to create filter instances").that(lds1Snapshot).hasSize(4);
    // Naming: lds<LDS#>Chain<name>Filter<name#>
    StatefulFilter lds1ChainAFilter1 = lds1Snapshot.get(0);
    StatefulFilter lds1ChainAFilter2 = lds1Snapshot.get(1);
    StatefulFilter lds1ChainDefaultFilter1 = lds1Snapshot.get(2);
    StatefulFilter lds1ChainDefaultFilter2 = lds1Snapshot.get(3);

    // LDS 2: Filter STATEFUL_2 present, but with a different typeUrl: altTypeUrl.
    ImmutableList<NamedFilterConfig> lds2Confgs = ImmutableList.of(
        new NamedFilterConfig(STATEFUL_1, new StatefulFilter.Config(STATEFUL_1)),
        new NamedFilterConfig(STATEFUL_2, new StatefulFilter.Config(STATEFUL_2, altTypeUrl)),
        new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG)
    );
    FilterChain lds2ChainA = createFilterChain("chain_a", createHcm(vhost, lds2Confgs));
    FilterChain lds2ChainDefault = createFilterChain("chain_default", createHcm(vhost, lds2Confgs));
    xdsClient.deliverLdsUpdate(lds2ChainA, lds2ChainDefault);
    ImmutableList<StatefulFilter> lds2Snapshot = statefulFilterProvider.getAllInstances();
    ImmutableList<StatefulFilter> lds2SnapshotAlt = altStatefulFilterProvider.getAllInstances();
    // Filter "STATEFUL_2" has different typeUrl, and should be treated as a new filter.
    // No changes in the snapshot of normal stateful filters.
    assertThat(lds2Snapshot).isEqualTo(lds1Snapshot);
    // Two new filter instances is created by altStatefulFilterProvider for chainA and chainDefault.
    assertWithMessage("LDS 2: expected new filter instances for type %s", altTypeUrl)
        .that(lds2SnapshotAlt).hasSize(2);
    StatefulFilter lds2ChainAFilter2Alt = lds2SnapshotAlt.get(0);
    StatefulFilter lds2ChainADefault2Alt = lds2SnapshotAlt.get(1);
    // Confirm two new distict instances of STATEFUL_2 were created.
    assertThat(lds2ChainAFilter2Alt).isNotSameInstanceAs(lds1ChainAFilter2);
    assertThat(lds2ChainADefault2Alt).isNotSameInstanceAs(lds1ChainDefaultFilter2);
    assertThat(lds2ChainAFilter2Alt).isNotSameInstanceAs(lds2ChainADefault2Alt);
    // Verify the instance of STATEFUL_2 of the old type are shutdown.
    assertThat(lds1ChainAFilter2.isShutdown()).isTrue();
    assertThat(lds1ChainDefaultFilter2.isShutdown()).isTrue();
    // Verify the new instances of STATEFUL_2 and the old instances of STATEFUL_1 are running.
    assertThat(lds2ChainAFilter2Alt.isShutdown()).isFalse();
    assertThat(lds2ChainADefault2Alt.isShutdown()).isFalse();
    assertThat(lds1ChainAFilter1.isShutdown()).isFalse();
    assertThat(lds1ChainDefaultFilter1.isShutdown()).isFalse();
  }

  /**
   * Verifies that all filter instances are shutdown (closed) on LDS resource not found.
   */
  @Test
  public void filterState_shutdown_onLdsNotFound() {
    StatefulFilter.Provider statefulFilterProvider = new StatefulFilter.Provider();
    FilterRegistry filterRegistry = filterStateTestFilterRegistry(statefulFilterProvider);
    SettableFuture<Server> serverStart = filterStateTestStartServer(filterRegistry);

    // Test a normal chain and the default chain, as it's handled separately.
    VirtualHost vhost = filterStateTestVhost();
    FilterChain chainA = createFilterChain("chain_a",
        createHcm(vhost, filterStateTestConfigs(STATEFUL_1)));
    FilterChain chainDefault = createFilterChain("chain_default",
        createHcm(vhost, filterStateTestConfigs(STATEFUL_2)));

    // LDS 1.
    xdsClient.deliverLdsUpdate(chainA, chainDefault);
    verifyServerStarted(serverStart);
    ImmutableList<StatefulFilter> lds1Snapshot = statefulFilterProvider.getAllInstances();
    assertWithMessage("LDS 1: expected to create filter instances").that(lds1Snapshot).hasSize(2);
    // Naming: lds<LDS#>Chain<name>Filter<name#>
    StatefulFilter lds1ChainAFilter1 = lds1Snapshot.get(0);
    StatefulFilter lds1ChainDefaultFilter2 = lds1Snapshot.get(1);

    // LDS 2: resource not found.
    xdsClient.deliverLdsResourceNotFound();
    // Verify shutdown.
    assertThat(lds1ChainAFilter1.isShutdown()).isTrue();
    assertThat(lds1ChainDefaultFilter2.isShutdown()).isTrue();
  }

  /**
   * Verifies that all filter instances of a filter chain are shutdown when said chain is removed.
   */
  @Test
  public void filterState_shutdown_onChainRemoved() {
    StatefulFilter.Provider statefulFilterProvider = new StatefulFilter.Provider();
    FilterRegistry filterRegistry = filterStateTestFilterRegistry(statefulFilterProvider);
    SettableFuture<Server> serverStart = filterStateTestStartServer(filterRegistry);

    ImmutableList<NamedFilterConfig> configs = filterStateTestConfigs(STATEFUL_1, STATEFUL_2);
    FilterChain chainA = createFilterChain("chain_a",
        createHcm(filterStateTestVhost("stateful_vhost_a"), configs),
        createMatchSrcIp("3fff:a::/32"));
    FilterChain chainB = createFilterChain("chain_b",
        createHcm(filterStateTestVhost("stateful_vhost_b"), configs),
        createMatchSrcIp("3fff:b::/32"));
    FilterChain chainDefault = createFilterChain("chain_default",
        createHcm(filterStateTestVhost("stateful_vhost_default"), configs),
        createMatchSrcIp("3fff:defa::/32"));

    // LDS 1.
    xdsClient.deliverLdsUpdate(ImmutableList.of(chainA, chainB), chainDefault);
    verifyServerStarted(serverStart);
    ImmutableList<StatefulFilter> lds1Snapshot = statefulFilterProvider.getAllInstances();
    assertWithMessage("LDS 1: expected to create filter instances").that(lds1Snapshot).hasSize(6);
    StatefulFilter chainAFilter1 = lds1Snapshot.get(0);
    StatefulFilter chainAFilter2 = lds1Snapshot.get(1);
    StatefulFilter chainBFilter1 = lds1Snapshot.get(2);
    StatefulFilter chainBFilter2 = lds1Snapshot.get(3);
    StatefulFilter chainDefaultFilter1 = lds1Snapshot.get(4);
    StatefulFilter chainDefaultFilter2 = lds1Snapshot.get(5);

    // LDS 2: ChainB and ChainDefault are gone.
    xdsClient.deliverLdsUpdate(chainA, null);
    assertThat(statefulFilterProvider.getAllInstances()).isEqualTo(lds1Snapshot);
    // ChainA filters not shutdown (just in case).
    assertThat(chainAFilter1.isShutdown()).isFalse();
    assertThat(chainAFilter2.isShutdown()).isFalse();
    // ChainB and ChainDefault filters shutdown.
    assertWithMessage("chainBFilter1").that(chainBFilter1.isShutdown()).isTrue();
    assertWithMessage("chainBFilter2").that(chainBFilter2.isShutdown()).isTrue();
    assertWithMessage("chainDefaultFilter1").that(chainDefaultFilter1.isShutdown()).isTrue();
    assertWithMessage("chainDefaultFilter2").that(chainDefaultFilter2.isShutdown()).isTrue();
  }

  /**
   * Verifies that all filter instances are shutdown (closed) on LDS ResourceWatcher shutdown.
   */
  @Test
  public void filterState_shutdown_onServerShutdown() {
    StatefulFilter.Provider statefulFilterProvider = new StatefulFilter.Provider();
    FilterRegistry filterRegistry = filterStateTestFilterRegistry(statefulFilterProvider);
    SettableFuture<Server> serverStart = filterStateTestStartServer(filterRegistry);

    // Test a normal chain and the default chain, as it's handled separately.
    VirtualHost vhost = filterStateTestVhost();
    FilterChain chainA = createFilterChain("chain_a",
        createHcm(vhost, filterStateTestConfigs(STATEFUL_1)));
    FilterChain chainDefault = createFilterChain("chain_default",
        createHcm(vhost, filterStateTestConfigs(STATEFUL_2)));

    // LDS 1.
    xdsClient.deliverLdsUpdate(chainA, chainDefault);
    verifyServerStarted(serverStart);
    ImmutableList<StatefulFilter> lds1Snapshot = statefulFilterProvider.getAllInstances();
    assertWithMessage("LDS 1: expected to create filter instances").that(lds1Snapshot).hasSize(2);
    // Naming: lds<LDS#>Chain<name>Filter<name#>
    StatefulFilter lds1ChainAFilter1 = lds1Snapshot.get(0);
    StatefulFilter lds1ChainDefaultFilter2 = lds1Snapshot.get(1);

    // Shutdown.
    xdsServerWrapper.shutdown();
    assertThat(xdsServerWrapper.isShutdown()).isTrue();
    assertThat(xdsClient.isShutDown()).isTrue();
    // Verify shutdown.
    assertThat(lds1ChainAFilter1.isShutdown()).isTrue();
    assertThat(lds1ChainDefaultFilter2.isShutdown()).isTrue();
  }

  /**
   * Verifies that filter instances are NOT shutdown on RDS_RESOURCE_NAME not found.
   */
  @Test
  public void filterState_shutdown_noShutdownOnRdsNotFound() throws Exception {
    StatefulFilter.Provider statefulFilterProvider = new StatefulFilter.Provider();
    FilterRegistry filterRegistry = filterStateTestFilterRegistry(statefulFilterProvider);
    SettableFuture<Server> serverStart = filterStateTestStartServer(filterRegistry);

    String rdsName = "rds.example.com";
    // Test a normal chain and the default chain, as it's handled separately.
    FilterChain chainA = createFilterChain("chain_a",
        createHcmForRds(rdsName, filterStateTestConfigs(STATEFUL_1)));
    FilterChain chainDefault = createFilterChain("chain_default",
        createHcmForRds(rdsName, filterStateTestConfigs(STATEFUL_2)));

    xdsClient.deliverLdsUpdate(chainA, chainDefault);
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);
    verify(listener, never()).onServing();
    // Filters are staged and created when the selector is published after RDS resolves.
    assertWithMessage("LDS 1: expected no filter instances before RDS resolves")
        .that(statefulFilterProvider.getAllInstances()).isEmpty();

    // RDS 1: Standard vhost with a route.
    xdsClient.deliverRdsUpdate(rdsName, filterStateTestVhost());
    verifyServerStarted(serverStart);
    ImmutableList<StatefulFilter> rds1Snapshot = statefulFilterProvider.getAllInstances();
    assertWithMessage("RDS 1: expected to create filter instances").that(rds1Snapshot).hasSize(2);
    // Naming: rds<RDS#>Chain<name>Filter<name#>
    StatefulFilter rds1ChainAFilter1 = rds1Snapshot.get(0);
    StatefulFilter rds1ChainDefaultFilter2 = rds1Snapshot.get(1);

    // RDS 2: RDS_RESOURCE_NAME not found.
    xdsClient.deliverRdsResourceNotFound(rdsName);
    assertThat(rds1ChainAFilter1.isShutdown()).isFalse();
    assertThat(rds1ChainDefaultFilter2.isShutdown()).isFalse();
  }

  @Test
  public void rdsUpdate_equalNamedAndDefaultFilterChain_updatedIndependently() throws Exception {
    String typeUrl = "type.googleapis.com/grpc.test.LifecycleFilter";
    TestFilterProvider provider = new TestFilterProvider(typeUrl, false, true);
    SettableFuture<Server> serverStart = filterStateTestStartServer(
        FilterRegistry.newRegistry().register(provider, ROUTER_FILTER_PROVIDER));
    String rdsName = "rds.example.com";
    HttpConnectionManager rdsHcm = createHcmForRds(rdsName, ImmutableList.of(
        new NamedFilterConfig("f1", new TestFilterConfig(typeUrl, "base")),
        new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG)));
    FilterChain namedChain = FilterChain.create("same-chain", createMatch(), rdsHcm, null, null);
    FilterChain defaultChain = FilterChain.create("same-chain", createMatch(), rdsHcm, null, null);
    assertThat(namedChain).isEqualTo(defaultChain);
    xdsClient.deliverLdsUpdate(namedChain, defaultChain);
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);

    FilterConfig ov1 = new TestFilterConfig(typeUrl, "v1");
    VirtualHost vhost1 = filterStateTestVhost("vhost-1", ImmutableMap.of("f1", ov1));
    xdsClient.deliverRdsUpdate(rdsName, vhost1);
    verifyServerStarted(serverStart);
    assertThat(provider.instances).hasSize(2);
    TestFilter namedFilter = provider.instances.get(0);
    TestFilter defaultFilter = provider.instances.get(1);
    FilterChainSelector selector = selectorManager.getSelectorToUpdateSelector();
    AtomicReference<ServerRoutingConfig> namedRef = selector.getRoutingConfigs().get(namedChain);
    AtomicReference<ServerRoutingConfig> defaultRef = selector.getDefaultRoutingConfig();
    assertThat(namedRef).isNotSameInstanceAs(defaultRef);
    assertThat(namedFilter.seenOverrides).containsExactly(ov1);
    assertThat(defaultFilter.seenOverrides).containsExactly(ov1);

    FilterConfig ov2 = new TestFilterConfig(typeUrl, "v2");
    VirtualHost vhost2 = filterStateTestVhost("vhost-2", ImmutableMap.of("f1", ov2));
    xdsClient.deliverRdsUpdate(rdsName, vhost2);
    assertThat(provider.instances).hasSize(2);
    assertThat(namedRef.get().virtualHosts()).containsExactly(vhost2);
    assertThat(defaultRef.get().virtualHosts()).containsExactly(vhost2);
    assertThat(namedFilter.seenOverrides).containsExactly(ov1, ov2).inOrder();
    assertThat(defaultFilter.seenOverrides).containsExactly(ov1, ov2).inOrder();

    xdsClient.deliverRdsResourceNotFound(rdsName);
    assertThat(namedRef.get()).isSameInstanceAs(ServerRoutingConfig.FAILING_ROUTING_CONFIG);
    assertThat(defaultRef.get()).isSameInstanceAs(ServerRoutingConfig.FAILING_ROUTING_CONFIG);
    assertThat(namedFilter.closedCount.get()).isEqualTo(0);
    assertThat(defaultFilter.closedCount.get()).isEqualTo(0);
  }

  @Test
  public void rdsUpdate_collidingNameWithDistinctDefaultChainFilters() throws Exception {
    StatefulFilter.Provider statefulProvider = new StatefulFilter.Provider();
    SettableFuture<Server> serverStart =
        filterStateTestStartServer(filterStateTestFilterRegistry(statefulProvider));
    String rdsName = "rds.example.com";
    FilterChain namedChain = createFilterChain(
        "shared-name", createHcmForRds(rdsName, filterStateTestConfigs(STATEFUL_1)));
    FilterChain defaultChain = createFilterChain(
        "shared-name", createHcmForRds(rdsName, filterStateTestConfigs(STATEFUL_2)));
    xdsClient.deliverLdsUpdate(namedChain, defaultChain);
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);

    VirtualHost vhost1 = filterStateTestVhost("vhost-1");
    xdsClient.deliverRdsUpdate(rdsName, vhost1);
    verifyServerStarted(serverStart);
    ImmutableList<StatefulFilter> snapshot = statefulProvider.getAllInstances();
    assertThat(snapshot).hasSize(2);

    VirtualHost vhost2 = filterStateTestVhost("vhost-2");
    xdsClient.deliverRdsUpdate(rdsName, vhost2);
    assertThat(statefulProvider.getAllInstances()).isEqualTo(snapshot);
    assertThat(getSelectorVhosts(namedChain)).containsExactly(vhost2);
    assertThat(selectorManager.getSelectorToUpdateSelector()
        .getDefaultRoutingConfig().get().virtualHosts()).containsExactly(vhost2);
  }

  @Test
  public void filterState_postSwapClose_onLdsUpdateNotFoundAndShutdown() {
    String typeUrl = "type.googleapis.com/grpc.test.PostSwapClose";
    TestFilterProvider provider = new TestFilterProvider(typeUrl, false, true);
    IdentityHashMap<TestFilter, FilterChainSelector> selectorAtClose = new IdentityHashMap<>();
    provider.onClose = f -> selectorAtClose.put(f, selectorManager.getSelectorToUpdateSelector());
    SettableFuture<Server> serverStart = filterStateTestStartServer(
        FilterRegistry.newRegistry().register(provider, ROUTER_FILTER_PROVIDER));
    VirtualHost vhost = filterStateTestVhost();
    NamedFilterConfig cfgA = new NamedFilterConfig("fA", new TestFilterConfig(typeUrl, "a"));
    NamedFilterConfig cfgDef = new NamedFilterConfig("fDef", new TestFilterConfig(typeUrl, "def"));
    NamedFilterConfig routerCfg =
        new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG);

    xdsClient.deliverLdsUpdate(
        createFilterChain("chain_a", createHcm(vhost, ImmutableList.of(cfgA, routerCfg))),
        createFilterChain("chain_default", createHcm(vhost, ImmutableList.of(cfgDef, routerCfg))));
    verifyServerStarted(serverStart);
    FilterChainSelector selector1 = selectorManager.getSelectorToUpdateSelector();
    TestFilter filterA = provider.instances.get(0);
    TestFilter filterDef = provider.instances.get(1);

    xdsClient.deliverLdsUpdate(
        createFilterChain("chain_a", createHcm(vhost, ImmutableList.of(routerCfg))),
        createFilterChain("chain_default", createHcm(vhost, ImmutableList.of(cfgDef, routerCfg))));
    FilterChainSelector selector2 = selectorManager.getSelectorToUpdateSelector();
    assertThat(selector2).isNotSameInstanceAs(selector1);
    assertThat(filterA.closedCount.get()).isEqualTo(1);
    assertThat(selectorAtClose.get(filterA)).isSameInstanceAs(selector2);
    assertThat(filterDef.closedCount.get()).isEqualTo(0);

    xdsClient.deliverLdsResourceNotFound();
    assertThat(filterDef.closedCount.get()).isEqualTo(1);
    assertThat(selectorAtClose.get(filterDef))
        .isSameInstanceAs(FilterChainSelector.NO_FILTER_CHAIN);

    xdsClient.deliverLdsUpdate(
        createFilterChain("chain_a", createHcm(vhost, ImmutableList.of(cfgA, routerCfg))), null);
    TestFilter recovered = provider.instances.get(2);
    xdsServerWrapper.shutdown();
    assertThat(recovered.closedCount.get()).isEqualTo(1);
    assertThat(selectorAtClose.get(recovered))
        .isSameInstanceAs(FilterChainSelector.NO_FILTER_CHAIN);
  }

  @Test
  public void staleRdsWatcher_ignoredAfterRewatch() throws Exception {
    SettableFuture<Server> serverStart =
        filterStateTestStartServer(filterStateTestFilterRegistry(new StatefulFilter.Provider()));
    String rdsName = "rds.rewatch";
    FilterChain chainRds1 = createFilterChain(
        "chain_a", createHcmForRds(rdsName, filterStateTestConfigs(STATEFUL_1)));
    xdsClient.deliverLdsUpdate(chainRds1, null);
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);
    ResourceWatcher<RdsUpdate> oldWatcher = xdsClient.rdsWatchers.get(rdsName);
    VirtualHost vhost1 = filterStateTestVhost("vhost-1");
    xdsClient.deliverRdsUpdate(rdsName, vhost1);
    verifyServerStarted(serverStart);

    VirtualHost vhostInline = filterStateTestVhost("vhost-inline");
    FilterChain chainInline = createFilterChain(
        "chain_a", createHcm(vhostInline, filterStateTestConfigs(STATEFUL_1)));
    xdsClient.deliverLdsUpdate(chainInline, null);
    assertThat(xdsClient.rdsWatchers).isEmpty();

    xdsClient.setExpectedRdsCount(1);
    FilterChain chainRds2 = createFilterChain(
        "chain_a", createHcmForRds(rdsName, filterStateTestConfigs(STATEFUL_1)));
    xdsClient.deliverLdsUpdate(chainRds2, null);
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);
    ResourceWatcher<RdsUpdate> newWatcher = xdsClient.rdsWatchers.get(rdsName);
    assertThat(newWatcher).isNotSameInstanceAs(oldWatcher);

    oldWatcher.onResourceChanged(StatusOr.fromValue(
        new RdsUpdate(ImmutableList.of(filterStateTestVhost("vhost-stale")))));
    oldWatcher.onAmbientError(Status.UNAVAILABLE.withDescription("stale error"));
    assertThat(getSelectorVhosts(chainInline)).containsExactly(vhostInline);

    VirtualHost vhostNew = filterStateTestVhost("vhost-new");
    newWatcher.onResourceChanged(StatusOr.fromValue(new RdsUpdate(ImmutableList.of(vhostNew))));
    assertThat(getSelectorVhosts(chainRds2)).containsExactly(vhostNew);
  }

  private FilterRegistry filterStateTestFilterRegistry(
      StatefulFilter.Provider statefulFilterProvider) {
    return FilterRegistry.newRegistry().register(statefulFilterProvider, ROUTER_FILTER_PROVIDER);
  }

  private SettableFuture<Server> filterStateTestStartServer(FilterRegistry filterRegistry) {
    xdsServerWrapper = new XdsServerWrapper("0.0.0.0:1", mockBuilder, listener,
        selectorManager, new FakeXdsClientPoolFactory(xdsClient),
        XdsServerTestHelper.RAW_BOOTSTRAP, filterRegistry,
        executor.getScheduledExecutorService());
    SettableFuture<Server> serverStart = SettableFuture.create();
    scheduleServerStart(xdsServerWrapper, serverStart);
    return serverStart;
  }

  private static ImmutableList<NamedFilterConfig> filterStateTestConfigs(String... names) {
    ImmutableList.Builder<NamedFilterConfig> result = ImmutableList.builder();
    for (String name : names) {
      result.add(new NamedFilterConfig(name, new StatefulFilter.Config(name)));
    }
    result.add(new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG));
    return result.build();
  }

  private static Route filterStateTestRoute(ImmutableMap<String, FilterConfig> perRouteOverrides) {
    // Standard basic route for filterState tests.
    return Route.forAction(
        RouteMatch.withPathExactOnly("/grpc.test.HelloService/SayHello"), null, perRouteOverrides);
  }

  private static VirtualHost filterStateTestVhost() {
    return filterStateTestVhost("stateful-vhost", NO_FILTER_OVERRIDES);
  }

  private static VirtualHost filterStateTestVhost(String name) {
    return filterStateTestVhost(name, NO_FILTER_OVERRIDES);
  }

  private static VirtualHost filterStateTestVhost(
      String name, ImmutableMap<String, FilterConfig> perRouteOverrides) {
    return VirtualHost.create(
        name,
        ImmutableList.of("stateful.test.example.com"),
        ImmutableList.of(filterStateTestRoute(perRouteOverrides)),
        NO_FILTER_OVERRIDES);
  }

  // End filter state tests.

  private void verifyServerStarted(SettableFuture<Server> serverStart) {
    try {
      serverStart.get(5, TimeUnit.SECONDS);
    } catch (InterruptedException | ExecutionException | TimeoutException e) {
      throw new AssertionError("serverStart future failed to resolve within the timeout", e);
    }
    verify(listener).onServing();
    try {
      verify(mockServer).start();
    } catch (IOException e) {
      throw new AssertionError("mockServer.start() shouldn't throw", e);
    }
  }

  private Map<FilterChain, AtomicReference<ServerRoutingConfig>> getSelectorRoutingConfigs() {
    return selectorManager.getSelectorToUpdateSelector().getRoutingConfigs();
  }

  private ServerRoutingConfig getSelectorRoutingConfig(FilterChain fc) {
    return getSelectorRoutingConfigs().get(fc).get();
  }

  private ImmutableList<VirtualHost> getSelectorVhosts(FilterChain fc) {
    return getSelectorRoutingConfig(fc).virtualHosts();
  }

  public static void scheduleServerStart(
      XdsServerWrapper xdsServerWrapper, SettableFuture<Server> serverStart) {
    Executors.newSingleThreadExecutor().execute(() -> {
      try {
        serverStart.set(xdsServerWrapper.start());
      } catch (Exception e) {
        serverStart.setException(e);
      }
    });
  }

  private static FilterChain createFilterChain(String name, HttpConnectionManager hcm) {
    return createFilterChain(name, hcm, createMatch());
  }

  private static FilterChain createFilterChain(
      String name, HttpConnectionManager hcm, FilterChainMatch filterChainMatch) {
    TlsContextManager tlsContextManager = mock(TlsContextManager.class);
    return FilterChain.create(name, filterChainMatch, hcm, createTls(), tlsContextManager);
  }

  private static VirtualHost createVirtualHost(String name) {
    return VirtualHost.create(
            name, Collections.singletonList("auth"), new ArrayList<Route>(),
            ImmutableMap.<String, FilterConfig>of());
  }

  private static HttpConnectionManager createHcm(
      VirtualHost vhost, List<NamedFilterConfig> filterConfigs) {
    return HttpConnectionManager.forVirtualHosts(0L, ImmutableList.of(vhost), filterConfigs);
  }

  private static HttpConnectionManager createHcmForRds(
      String name, List<NamedFilterConfig> filterConfigs) {
    return HttpConnectionManager.forRdsName(0L, name, filterConfigs);
  }

  private static HttpConnectionManager createRds(String name) {
    NamedFilterConfig config =
        new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG);
    return createHcmForRds(name, ImmutableList.of(config));
  }

  /**
   * Returns the least-specific match-all Filter Chain Match.
   */
  static FilterChainMatch createMatch() {
    return FilterChainMatch.create(
        0,
        ImmutableList.of(),
        ImmutableList.of(),
        ImmutableList.of(),
        EnvoyServerProtoData.ConnectionSourceType.ANY,
        ImmutableList.of(),
        ImmutableList.of(),
        "");
  }

  private static FilterChainMatch createMatchSrcIp(String srcCidr) {
    String[] srcParts = srcCidr.split("/", 2);
    InetAddress ip = InetAddresses.forString(srcParts[0]);
    Integer subnetMask = Integer.valueOf(srcParts[1], 10);
    return FilterChainMatch.create(
        0,
        ImmutableList.of(),
        ImmutableList.of(),
        ImmutableList.of(CidrRange.create(ip, subnetMask)),
        EnvoyServerProtoData.ConnectionSourceType.ANY,
        ImmutableList.of(),
        ImmutableList.of(),
        "");
  }

  private static ServerRoutingConfig createRoutingConfig(String path, String domain) {
    return createRoutingConfig(path, domain, null);
  }

  private static ServerRoutingConfig createRoutingConfig(
      String path, String domain, Route.RouteAction action) {
    RouteMatch routeMatch =
        RouteMatch.create(
            PathMatcher.fromPath(path, true),
            Collections.<HeaderMatcher>emptyList(), null);
    VirtualHost virtualHost  = VirtualHost.create(
        "v1", Collections.singletonList(domain),
        Arrays.asList(Route.forAction(routeMatch, action,
            ImmutableMap.<String, FilterConfig>of())),
        Collections.<String, FilterConfig>emptyMap());
    return ServerRoutingConfig.create(ImmutableList.<VirtualHost>of(virtualHost),
        ImmutableMap.<Route, ServerInterceptor>of()
    );
  }

  private static MethodDescriptor<Void, Void> createMethod(String path) {
    return MethodDescriptor.<Void, Void>newBuilder()
            .setType(MethodDescriptor.MethodType.UNKNOWN)
            .setFullMethodName(path)
            .setRequestMarshaller(TestMethodDescriptors.voidMarshaller())
            .setResponseMarshaller(TestMethodDescriptors.voidMarshaller())
            .build();
  }

  static EnvoyServerProtoData.DownstreamTlsContext createTls() {
    return CommonTlsContextTestsUtil.buildTestInternalDownstreamTlsContext("CERT1", "VA1");
  }

  @Test
  public void childChannelConfigurator_passedToXdsClientPool() {
    ChannelConfigurator configurator = builder -> { };
    XdsClientPoolFactory mockPoolFactory = mock(XdsClientPoolFactory.class);
    @SuppressWarnings("unchecked")
    ObjectPool<XdsClient> mockPool = mock(ObjectPool.class);
    when(mockPool.getObject()).thenReturn(xdsClient);
    when(mockPoolFactory.getOrCreate(any(), any(), any(), any())).thenReturn(mockPool);

    XdsServerWrapper serverWrapper = new XdsServerWrapper(
        "0.0.0.0:1", mockBuilder, listener, selectorManager, mockPoolFactory,
        XdsServerTestHelper.RAW_BOOTSTRAP, null, filterRegistry,
        new FixedObjectPool<>(executor.getScheduledExecutorService()), configurator);

    Executors.newSingleThreadExecutor().execute(() -> {
      try {
        serverWrapper.start();
      } catch (IOException ex) {
        // ignore
      }
    });

    verify(mockPoolFactory, timeout(5000)).getOrCreate(
        any(), any(), any(), eq(configurator));
    serverWrapper.shutdownNow();
  }

  @Test
  public void compositeFilter_wrongSideNestedFilter_notInstantiated_andMatchedRpcFailsUnavailable()
      throws Exception {
    String clientOnlyType = "type.googleapis.com/grpc.test.ClientOnlyFilter";
    TestFilterProvider clientOnly = new TestFilterProvider(clientOnlyType, true, false);
    clientOnly.failOnNewInstance = true;

    try (PropertyScope unused = withSystemProperty(COMPOSITE_FLAG, "true")) {
      StatefulFilter.Provider statefulProvider = new StatefulFilter.Provider();
      FilterRegistry registry = FilterRegistry.newRegistry().register(
          new CompositeFilter.Provider(), clientOnly, statefulProvider, ROUTER_FILTER_PROVIDER);
      Any clientOnlyAny = typeOnlyAny(clientOnlyType);
      Any statefulAny = typeOnlyAny(StatefulFilter.DEFAULT_TYPE_URL);

      CompositeFilterConfig topComposite = parseComposite(registry, compositeAny(matcherList(
          headerMatcher("x-case", "lds-wrong", execute("cli-lds", clientOnlyAny)),
          headerMatcher("x-case", "lds-chain", executeChain(
              statefulChild("sf-in-wrong-chain", StatefulFilter.DEFAULT_TYPE_URL),
              child("cli-chain", clientOnlyAny))),
          headerMatcher("x-case", "lds-zero", executeSampled("cli-zero", 0, clientOnlyAny)),
          headerMatcher("x-case", "lds-ok", execute("sf-good", statefulAny)))));
      CompositeFilterConfig rdsOverride = parseCompositeOverride(registry, perRouteAnyRunning(
          executeChain(statefulChild("sf-rds-wrong-chain", StatefulFilter.DEFAULT_TYPE_URL),
              child("cli-rds", clientOnlyAny))));

      SettableFuture<Server> serverStart = filterStateTestStartServer(registry);
      String rdsName = "rds.wrong.side";
      FilterChain chain = createFilterChain("chain_wrong_side", createHcmForRds(rdsName,
          ImmutableList.of(new NamedFilterConfig("comp", topComposite),
              new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG))));
      xdsClient.deliverLdsUpdate(chain, null);
      xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);

      Route route1 = Route.forNonForwardingAction(
          RouteMatch.withPathExactOnly("/svc/r1"), ImmutableMap.of());
      Route route2 = Route.forNonForwardingAction(
          RouteMatch.withPathExactOnly("/svc/r2"), ImmutableMap.of("comp", rdsOverride));
      xdsClient.deliverRdsUpdate(rdsName, VirtualHost.create("vh",
          ImmutableList.of("example.com"), ImmutableList.of(route1, route2), ImmutableMap.of()));
      verifyServerStarted(serverStart);

      assertThat(clientOnly.instances).isEmpty();
      assertThat(statefulProvider.getAllInstances()).hasSize(1);
      Map<Route, ServerInterceptor> interceptors =
          getSelectorRoutingConfigs().get(chain).get().interceptors();
      assertServerCallOutcome(interceptors.get(route1), "svc/r1", headers("x-case", "lds-wrong"),
          Status.Code.UNAVAILABLE, "Filter cli-lds is not supported on server side");
      assertServerCallOutcome(interceptors.get(route1), "svc/r1", headers("x-case", "lds-chain"),
          Status.Code.UNAVAILABLE, "Filter cli-chain is not supported on server side");
      assertServerCallOutcome(interceptors.get(route1), "svc/r1", headers("x-case", "lds-zero"),
          Status.Code.OK, null);
      assertServerCallOutcome(interceptors.get(route1), "svc/r1", headers("x-case", "lds-ok"),
          Status.Code.OK, null);
      assertServerCallOutcome(interceptors.get(route2), "svc/r2", new Metadata(),
          Status.Code.UNAVAILABLE, "Filter cli-rds is not supported on server side");
      assertThat(clientOnly.instances).isEmpty();
    }
  }

  @Test
  public void compositeFilter_rdsNotFound_closesNestedPostSwap_andKeepsTopLevelHcmAlive()
      throws Exception {
    try (PropertyScope unused = withSystemProperty(COMPOSITE_FLAG, "true")) {
      String rdsOnlyType = "type.googleapis.com/grpc.test.RdsOnlyNestedFilter";
      StatefulFilter.Provider statefulProvider = new StatefulFilter.Provider();
      TestFilterProvider rdsOnlyProvider = new TestFilterProvider(rdsOnlyType, false, true);
      FilterRegistry registry = FilterRegistry.newRegistry().register(
          new CompositeFilter.Provider(), statefulProvider, rdsOnlyProvider,
          ROUTER_FILTER_PROVIDER);
      Any statefulAny = typeOnlyAny(StatefulFilter.DEFAULT_TYPE_URL);
      CompositeFilterConfig hcmComposite =
          parseComposite(registry, compositeAnyRunning(execute("hcm_nested", statefulAny)));
      CompositeFilterConfig rdsOverride = parseCompositeOverride(registry, perRouteAnyRunning(
          executeChain(child("hcm_nested", statefulAny),
              child("rds_only_nested", typeOnlyAny(rdsOnlyType)))));

      SettableFuture<Server> serverStart = filterStateTestStartServer(registry);
      String rdsName = "rds.reconcile";
      ImmutableList<NamedFilterConfig> hcmFilters = ImmutableList.of(
          new NamedFilterConfig("top_hcm", new Config("top_hcm")),
          new NamedFilterConfig("comp", hcmComposite),
          new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG));
      FilterChain namedChain = createFilterChain("chain_a", createHcmForRds(rdsName, hcmFilters));
      FilterChain defaultChain =
          createFilterChain("chain_default", createHcmForRds(rdsName, hcmFilters));
      xdsClient.deliverLdsUpdate(namedChain, defaultChain);
      xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);

      VirtualHost rdsVhost = filterStateTestVhost("vh-rds", ImmutableMap.of("comp", rdsOverride));
      xdsClient.deliverRdsUpdate(rdsName, rdsVhost);
      verifyServerStarted(serverStart);

      // Indices: [0]=named top_hcm, [1]=named hcm_nested, [2]=default top_hcm, [3]=default nested.
      assertThat(statefulProvider.getAllInstances()).hasSize(4);
      assertThat(rdsOnlyProvider.instances).hasSize(2);
      TestFilter namedRdsOnly = rdsOnlyProvider.instances.get(0);
      TestFilter defaultRdsOnly = rdsOnlyProvider.instances.get(1);
      AtomicReference<ServerRoutingConfig> namedRef =
          selectorManager.getSelectorToUpdateSelector().getRoutingConfigs().get(namedChain);
      AtomicReference<ServerRoutingConfig> defaultRef =
          selectorManager.getSelectorToUpdateSelector().getDefaultRoutingConfig();
      IdentityHashMap<TestFilter, ServerRoutingConfig> ownConfigAtClose = new IdentityHashMap<>();
      rdsOnlyProvider.onClose = closed -> ownConfigAtClose.put(
          closed, closed == namedRdsOnly ? namedRef.get() : defaultRef.get());

      // RDS NOT_FOUND closes all unbuilt nested filters post-swap; top-level HCM stays alive.
      xdsClient.deliverRdsResourceNotFound(rdsName);
      assertThat(namedRdsOnly.closedCount.get()).isEqualTo(1);
      assertThat(defaultRdsOnly.closedCount.get()).isEqualTo(1);
      assertThat(ownConfigAtClose.get(namedRdsOnly))
          .isSameInstanceAs(ServerRoutingConfig.FAILING_ROUTING_CONFIG);
      assertThat(ownConfigAtClose.get(defaultRdsOnly))
          .isSameInstanceAs(ServerRoutingConfig.FAILING_ROUTING_CONFIG);
      assertThat(statefulProvider.getInstance(0).isShutdown()).isFalse();
      assertThat(statefulProvider.getInstance(2).isShutdown()).isFalse();
      assertThat(statefulProvider.getInstance(1).isShutdown()).isTrue();
      assertThat(statefulProvider.getInstance(3).isShutdown()).isTrue();

      // Recovery reuses top-level HCM filters and recreates nested filters.
      rdsOnlyProvider.onClose = null;
      xdsClient.deliverRdsUpdate(rdsName, rdsVhost);
      assertThat(statefulProvider.getAllInstances()).hasSize(6);
      assertThat(rdsOnlyProvider.instances).hasSize(4);

      xdsServerWrapper.shutdown();
      for (StatefulFilter sf : statefulProvider.getAllInstances()) {
        assertThat(sf.isShutdown()).isTrue();
      }
      assertThat(rdsOnlyProvider.instances.get(2).closedCount.get()).isEqualTo(1);
      assertThat(rdsOnlyProvider.instances.get(3).closedCount.get()).isEqualTo(1);
    }
  }

  @Test
  public void rdsAmbientError_andUnstartedShutdown() throws Exception {
    XdsServerWrapper unstarted = new XdsServerWrapper("0.0.0.0:1", mockBuilder, listener,
        selectorManager, new FakeXdsClientPoolFactory(xdsClient),
        XdsServerTestHelper.RAW_BOOTSTRAP, filterRegistry,
        executor.getScheduledExecutorService());
    unstarted.shutdown();
    assertThat(unstarted.isShutdown()).isTrue();

    StatefulFilter.Provider statefulProvider = new StatefulFilter.Provider();
    SettableFuture<Server> serverStart =
        filterStateTestStartServer(filterStateTestFilterRegistry(statefulProvider));
    String rdsName = "rds.ambient";
    xdsClient.deliverLdsUpdate(createFilterChain("chain_ambient",
        createHcmForRds(rdsName, filterStateTestConfigs("sf_ambient"))), null);
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);
    xdsClient.deliverRdsUpdate(rdsName, filterStateTestVhost("vh-ambient"));
    verifyServerStarted(serverStart);
    xdsClient.rdsWatchers.get(rdsName).onAmbientError(Status.UNAVAILABLE);
    assertThat(statefulProvider.getInstance(0).isShutdown()).isFalse();
  }

  @Test
  public void compositeFilter_sharedFilterStateKey_andMultipleCompositesInHcm() throws Exception {
    try (PropertyScope unused = withSystemProperty(COMPOSITE_FLAG, "true")) {
      List<String> order = new ArrayList<>();
      String tagType = "type.googleapis.com/grpc.test.ServerTagFilter";
      TestFilterProvider tagProvider = new TestFilterProvider(tagType, false, true);
      tagProvider.onServerBuild = f -> new ServerInterceptor() {
        @Override
        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
            ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
          order.add(f.name);
          return next.startCall(call, headers);
        }
      };
      StatefulFilter.Provider statefulProvider = new StatefulFilter.Provider();
      FilterRegistry registry = FilterRegistry.newRegistry().register(
          new CompositeFilter.Provider(), statefulProvider, tagProvider, ROUTER_FILTER_PROVIDER);
      Any tagAny = typeOnlyAny(tagType);
      CompositeFilterConfig comp1 = parseComposite(registry,
          compositeAnyRunning(execute("c1_tag", tagAny)));
      CompositeFilterConfig comp2 = parseComposite(registry,
          compositeAnyRunning(execute("c2_tag", tagAny)));
      CompositeFilterConfig comp1Override = parseCompositeOverride(registry, perRouteAnyRunning(
          executeChain(statefulChild("shared_sf", StatefulFilter.DEFAULT_TYPE_URL),
              child("c1_override_tag", tagAny))));

      SettableFuture<Server> serverStart = filterStateTestStartServer(registry);
      String rdsName = "rds.multi.comp";
      FilterChain chain = createFilterChain("chain_multi", createHcmForRds(rdsName,
          ImmutableList.of(
              new NamedFilterConfig("shared_sf", new Config("shared_sf")),
              new NamedFilterConfig("comp1", comp1),
              new NamedFilterConfig("comp2", comp2),
              new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG))));
      xdsClient.deliverLdsUpdate(chain, null);
      xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);

      Route route = filterStateTestRoute(ImmutableMap.of("comp1", comp1Override));
      xdsClient.deliverRdsUpdate(rdsName, VirtualHost.create("vh-multi",
          ImmutableList.of("example.com"), ImmutableList.of(route), NO_FILTER_OVERRIDES));
      verifyServerStarted(serverStart);
      assertThat(statefulProvider.getAllInstances()).hasSize(1);
      StatefulFilter shared = statefulProvider.getInstance(0);

      assertServerCallOutcome(getSelectorRoutingConfig(chain).interceptors().get(route),
          "grpc.test.HelloService/SayHello", new Metadata(), Status.Code.OK, null);
      assertThat(order).containsExactly("c1_override_tag", "c2_tag").inOrder();

      xdsClient.deliverRdsUpdate(rdsName, filterStateTestVhost("vh-no-override"));
      assertThat(shared.isShutdown()).isFalse();

      xdsClient.deliverLdsUpdate(createFilterChain("chain_multi", createHcmForRds(rdsName,
          ImmutableList.of(new NamedFilterConfig("comp1", comp1),
              new NamedFilterConfig("comp2", comp2),
              new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG)))),
          null);
      assertThat(shared.isShutdown()).isTrue();
    }
  }

  private static void assertServerCallOutcome(ServerInterceptor interceptor, String methodFullName,
      Metadata requestHeaders, Status.Code expectedCode, @Nullable String expectedDescription) {
    AtomicReference<Status> closed = new AtomicReference<>();
    AtomicBoolean nextCalled = new AtomicBoolean();
    MethodDescriptor<Void, Void> method = createMethod(methodFullName);
    ServerCall<Void, Void> call = new NoopServerCall<Void, Void>() {
      @Override
      public void close(Status status, Metadata trailers) {
        closed.set(status);
      }

      @Override
      public MethodDescriptor<Void, Void> getMethodDescriptor() {
        return method;
      }

      @Override
      public String getAuthority() {
        return "example.com";
      }
    };
    interceptor.interceptCall(call, requestHeaders, (c, h) -> {
      nextCalled.set(true);
      return new ServerCall.Listener<Void>() {};
    });
    if (expectedCode == Status.Code.OK) {
      assertThat(closed.get()).isNull();
      assertThat(nextCalled.get()).isTrue();
    } else {
      assertThat(nextCalled.get()).isFalse();
      assertThat(closed.get().getCode()).isEqualTo(expectedCode);
      if (expectedDescription != null) {
        assertThat(closed.get().getDescription()).isEqualTo(expectedDescription);
      }
    }
  }

  @Test
  public void filterOverride_typeMismatch_bothDirectionsAndFallback() {
    String typeA = "type.googleapis.com/grpc.test.OverrideA";
    String typeB = "type.googleapis.com/grpc.test.OverrideB";
    TestFilterProvider providerA = new TestFilterProvider(typeA, false, true);
    TestFilterProvider providerB = new TestFilterProvider(typeB, false, true);
    RbacFilter.Provider rbacProvider = new RbacFilter.Provider();
    FilterRegistry registry = FilterRegistry.newRegistry().register(
        new CompositeFilter.Provider(), providerA, providerB, rbacProvider, ROUTER_FILTER_PROVIDER);
    TestFilterConfig unregistered = new TestFilterConfig("type.googleapis.com/unknown", "u");
    assertThat(registry.findOverride(
        new NamedFilterConfig("f", unregistered), ImmutableMap.of(),
        ImmutableMap.of("f", unregistered)))
        .isNull();
    // Multi-typeUrl provider (base RBAC + override RBACPerRoute share the same Filter.Provider).
    TestFilterConfig rbacBase = new TestFilterConfig(rbacProvider.typeUrls()[0], "rbac-base");
    TestFilterConfig rbacOverride = new TestFilterConfig(rbacProvider.typeUrls()[1], "rbac-ov");
    assertThat(registry.findOverride(
        new NamedFilterConfig("rbac", rbacBase), ImmutableMap.of("rbac", rbacOverride),
        ImmutableMap.of()))
        .isSameInstanceAs(rbacOverride);
    NamedFilterConfig routerCfg =
        new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG);
    TestFilterConfig baseA = new TestFilterConfig(typeA, "baseA");
    TestFilterConfig ovAVh = new TestFilterConfig(typeA, "ovA-vh");
    TestFilterConfig ovARoute = new TestFilterConfig(typeA, "ovA-route");
    TestFilterConfig ovB = new TestFilterConfig(typeB, "ovB");
    CompositeFilterConfig compSkip =
        parseCompositeOverride(registry, perRouteAnyRunning(skip()));

    SettableFuture<Server> serverStart = filterStateTestStartServer(registry);
    // Direction 1: route override is mismatched (typeB), falls back to vhost override (typeA).
    Route routeFallback = filterStateTestRoute(ImmutableMap.of("f", ovB));
    Route routeMatch = Route.forAction(
        RouteMatch.withPathExactOnly("/svc/match"), null, ImmutableMap.of("f", ovARoute));
    VirtualHost vhost1 = VirtualHost.create("vh1", ImmutableList.of("example.com"),
        ImmutableList.of(routeFallback, routeMatch), ImmutableMap.of("f", ovAVh));
    xdsClient.deliverLdsUpdate(createFilterChain("chain_a", createHcm(vhost1,
        ImmutableList.of(new NamedFilterConfig("f", baseA), routerCfg))), null);
    verifyServerStarted(serverStart);
    assertThat(providerA.instances.get(0).seenOverrides)
        .containsExactly(ovAVh, ovARoute).inOrder();

    // Direction 2: HCM switches to typeB / Composite while overrides still carry typeA; ignored.
    VirtualHost vhost2 = VirtualHost.create("vh2", ImmutableList.of("example.com"),
        ImmutableList.of(filterStateTestRoute(ImmutableMap.of("f", ovARoute))),
        ImmutableMap.of("f", ovAVh));
    xdsClient.deliverLdsUpdate(createFilterChain("chain_a", createHcm(vhost2,
        ImmutableList.of(new NamedFilterConfig("f", new TestFilterConfig(typeB, "baseB")),
            routerCfg))), null);
    assertThat(providerB.instances.get(0).seenOverrides).containsExactly((FilterConfig) null);

    // Composite filter ignores mismatched route override and falls back to vhost composite.
    CompositeFilterConfig compUnmatched = parseComposite(registry, compositeAny(matcherList(
        headerMatcher("x-never", "yes", skip()))));
    VirtualHost vhost3 = VirtualHost.create("vh3", ImmutableList.of("example.com"),
        ImmutableList.of(routeMatch), ImmutableMap.of("f", compSkip));
    FilterChain chain3 = createFilterChain("chain_a", createHcm(vhost3,
        ImmutableList.of(new NamedFilterConfig("f", compUnmatched), routerCfg)));
    xdsClient.deliverLdsUpdate(chain3, null);
    assertServerCallOutcome(getSelectorRoutingConfig(chain3).interceptors().get(routeMatch),
        "svc/match", new Metadata(), Status.Code.OK, null);
  }

  @Test
  public void failedUpdateSelector_preservesSavedRdsChains_andSubsequentRdsUpdateWorks()
      throws Exception {
    StatefulFilter.Provider statefulProvider = new StatefulFilter.Provider();
    String boomType = "type.googleapis.com/grpc.test.BoomServerFilter";
    TestFilterProvider boomProvider = new TestFilterProvider(boomType, false, true);
    boomProvider.onServerBuild = f -> {
      throw new RuntimeException("build boom");
    };
    SettableFuture<Server> serverStart = filterStateTestStartServer(FilterRegistry.newRegistry()
        .register(statefulProvider, boomProvider, ROUTER_FILTER_PROVIDER));
    String rdsName = "rds.preserve";
    FilterChain chain1 = createFilterChain(
        "chain_a", createHcmForRds(rdsName, filterStateTestConfigs(STATEFUL_1)));
    xdsClient.deliverLdsUpdate(chain1, null);
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);
    VirtualHost vhost1 = filterStateTestVhost("vh-1");
    xdsClient.deliverRdsUpdate(rdsName, vhost1);
    verifyServerStarted(serverStart);
    StatefulFilter f1 = statefulProvider.getInstance(0);
    assertThat(getSelectorVhosts(chain1)).containsExactly(vhost1);

    // LDS2 shares the already-resolved rdsName, so updateSelector runs immediately and throws.
    FilterChain chain2 = createFilterChain("chain_a", createHcmForRds(rdsName, ImmutableList.of(
        new NamedFilterConfig("boom", new TestFilterConfig(boomType, "b")),
        new NamedFilterConfig(ROUTER_FILTER_INSTANCE_NAME, RouterFilter.ROUTER_CONFIG))));
    xdsClient.deliverLdsUpdate(chain2, null);
    assertThat(getSelectorRoutingConfigs()).containsKey(chain1);
    assertThat(getSelectorVhosts(chain1)).containsExactly(vhost1);
    assertThat(f1.isShutdown()).isFalse();

    // Subsequent RDS update still applies to chain1 via the preserved savedRdsChains entry.
    VirtualHost vhost2 = filterStateTestVhost("vh-2");
    xdsClient.deliverRdsUpdate(rdsName, vhost2);
    assertThat(getSelectorVhosts(chain1)).containsExactly(vhost2);
    assertThat(f1.isShutdown()).isFalse();
  }

  @Test
  public void nullHttpFilterConfigs_whenSavedVirtualHostsNull_handledSafely() throws Exception {
    SettableFuture<Server> serverStart = filterStateTestStartServer(
        FilterRegistry.newRegistry().register(ROUTER_FILTER_PROVIDER));
    String rdsName = "rds.null.filters";
    FilterChain chain = createFilterChain("chain_null", createHcmForRds(rdsName, null));
    xdsClient.deliverLdsUpdate(chain, null);
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);
    xdsClient.deliverRdsResourceNotFound(rdsName);
    verifyServerStarted(serverStart);
    assertThat(getSelectorRoutingConfig(chain))
        .isSameInstanceAs(ServerRoutingConfig.FAILING_ROUTING_CONFIG);

    VirtualHost vhost1 = filterStateTestVhost("vh-1");
    xdsClient.deliverRdsUpdate(rdsName, vhost1);
    assertThat(getSelectorVhosts(chain)).containsExactly(vhost1);

    xdsClient.deliverRdsResourceNotFound(rdsName);
    assertThat(getSelectorRoutingConfig(chain))
        .isSameInstanceAs(ServerRoutingConfig.FAILING_ROUTING_CONFIG);
  }

  @Test
  public void ldsUpdateWithPendingRds_keepsOldFilterAliveUntilRdsArrives() throws Exception {
    StatefulFilter.Provider statefulProvider = new StatefulFilter.Provider();
    SettableFuture<Server> serverStart =
        filterStateTestStartServer(filterStateTestFilterRegistry(statefulProvider));
    FilterChain chain1 = createFilterChain(
        "chain_a", createHcmForRds("rds.1", filterStateTestConfigs(STATEFUL_1)));
    xdsClient.deliverLdsUpdate(chain1, null);
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);
    xdsClient.deliverRdsUpdate("rds.1", filterStateTestVhost("vh-1"));
    verifyServerStarted(serverStart);
    StatefulFilter f1 = statefulProvider.getInstance(0);
    assertThat(f1.isShutdown()).isFalse();

    xdsClient.setExpectedRdsCount(1);
    FilterChain chain2 = createFilterChain(
        "chain_a", createHcmForRds("rds.2", filterStateTestConfigs(STATEFUL_2)));
    xdsClient.deliverLdsUpdate(chain2, null);
    xdsClient.awaitRds(FakeXdsClient.DEFAULT_TIMEOUT);
    assertThat(f1.isShutdown()).isFalse();

    xdsClient.deliverRdsUpdate("rds.2", filterStateTestVhost("vh-2"));
    assertThat(f1.isShutdown()).isTrue();
    assertThat(statefulProvider.getInstance(1).isShutdown()).isFalse();
  }

  @Test
  public void closeUnused_isolatesThrowingClose() {
    String typeUrl = "type.googleapis.com/grpc.test.CloseIsolation";
    TestFilterProvider throwing = new TestFilterProvider(typeUrl, false, true);
    throwing.onClose = f -> {
      throw new RuntimeException("close boom");
    };
    TestFilterProvider normal = new TestFilterProvider(typeUrl + "2", false, true);
    MetricRecorder metrics = new MetricRecorder() {};
    TestFilter first = (TestFilter) throwing.newInstance(FilterContext.create("first", metrics));
    TestFilter second = (TestFilter) normal.newInstance(FilterContext.create("second", metrics));
    TestFilter kept = (TestFilter) normal.newInstance(FilterContext.create("kept", metrics));
    Map<String, Filter> active = new LinkedHashMap<>();
    active.put("first", first);
    active.put("second", second);
    active.put("kept", kept);

    FilterRegistry.closeUnused(active, Collections.singleton("kept"));
    assertThat(active.keySet()).containsExactly("kept");
    assertThat(first.closedCount.get()).isEqualTo(1);
    assertThat(second.closedCount.get()).isEqualTo(1);
    assertThat(kept.closedCount.get()).isEqualTo(0);
  }
}
