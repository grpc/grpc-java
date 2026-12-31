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

package io.grpc.rls;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static io.grpc.rls.CachingRlsLbClient.RLS_DATA_KEY;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.base.Converter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.SettableFuture;
import io.grpc.Attributes;
import io.grpc.CallOptions;
import io.grpc.ChannelCredentials;
import io.grpc.ChannelLogger;
import io.grpc.ConnectivityState;
import io.grpc.EquivalentAddressGroup;
import io.grpc.ForwardingChannelBuilder2;
import io.grpc.LoadBalancer;
import io.grpc.LoadBalancer.Helper;
import io.grpc.LoadBalancer.PickDetailsConsumer;
import io.grpc.LoadBalancer.PickResult;
import io.grpc.LoadBalancer.SubchannelPicker;
import io.grpc.LoadBalancerProvider;
import io.grpc.LongGaugeMetricInstrument;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.MetricRecorder;
import io.grpc.MetricRecorder.BatchCallback;
import io.grpc.MetricRecorder.BatchRecorder;
import io.grpc.MetricRecorder.Registration;
import io.grpc.NameResolver.ConfigOrError;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.Status.Code;
import io.grpc.SynchronizationContext;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.internal.BackoffPolicy;
import io.grpc.internal.FakeClock;
import io.grpc.internal.GrpcUtil;
import io.grpc.internal.ObjectPool;
import io.grpc.internal.PickSubchannelArgsImpl;
import io.grpc.internal.SharedResourcePool;
import io.grpc.lookup.v1.RouteLookupServiceGrpc;
import io.grpc.rls.CachingRlsLbClient.CacheEntry;
import io.grpc.rls.CachingRlsLbClient.CachedRouteLookupResponse;
import io.grpc.rls.CachingRlsLbClient.RlsPicker;
import io.grpc.rls.LbPolicyConfiguration.ChildLoadBalancingPolicy;
import io.grpc.rls.LbPolicyConfiguration.ChildPolicyWrapper;
import io.grpc.rls.LruCache.EvictionListener;
import io.grpc.rls.LruCache.EvictionType;
import io.grpc.rls.RlsProtoConverters.RouteLookupResponseConverter;
import io.grpc.rls.RlsProtoData.ExtraKeys;
import io.grpc.rls.RlsProtoData.GrpcKeyBuilder;
import io.grpc.rls.RlsProtoData.GrpcKeyBuilder.Name;
import io.grpc.rls.RlsProtoData.NameMatcher;
import io.grpc.rls.RlsProtoData.RouteLookupConfig;
import io.grpc.rls.RlsProtoData.RouteLookupRequest;
import io.grpc.rls.RlsProtoData.RouteLookupResponse;
import io.grpc.stub.StreamObserver;
import io.grpc.testing.GrpcCleanupRule;
import io.grpc.testing.TestMethodDescriptors;
import java.io.IOException;
import java.lang.Thread.UncaughtExceptionHandler;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.annotation.Nonnull;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatcher;
import org.mockito.Captor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

@RunWith(JUnit4.class)
public class CachingRlsLbClientTest {

  private static final RouteLookupConfig ROUTE_LOOKUP_CONFIG = getRouteLookupConfig();
  private static final int SERVER_LATENCY_MILLIS = 10;
  private static final String DEFAULT_TARGET = "fallback.cloudbigtable.googleapis.com";

  @Rule
  public final MockitoRule mocks = MockitoJUnit.rule();
  @Rule
  public final GrpcCleanupRule grpcCleanupRule = new GrpcCleanupRule();

  @Mock
  private EvictionListener<RlsProtoData.RouteLookupRequestKey, CacheEntry> evictionListener;
  @Mock
  private SocketAddress socketAddress;
  @Mock
  private MetricRecorder mockMetricRecorder;
  @Mock
  private BatchRecorder mockBatchRecorder;
  @Mock
  private Registration mockGaugeRegistration;
  @Captor
  private ArgumentCaptor<BatchCallback> gaugeBatchCallbackCaptor;


  private final SynchronizationContext syncContext =
      new SynchronizationContext(new UncaughtExceptionHandler() {
        @Override
        public void uncaughtException(Thread t, Throwable e) {
          throw new RuntimeException(e);
        }
      });
  private final FakeBackoffProvider fakeBackoffProvider = new FakeBackoffProvider();
  private final ResolvedAddressFactory resolvedAddressFactory =
      new ChildLbResolvedAddressFactory(
          ImmutableList.of(new EquivalentAddressGroup(socketAddress)), Attributes.EMPTY);
  private final TestLoadBalancerProvider lbProvider = new TestLoadBalancerProvider();
  private final FakeClock fakeClock = new FakeClock();
  private final StaticFixedDelayRlsServerImpl rlsServerImpl =
      new StaticFixedDelayRlsServerImpl(
          TimeUnit.MILLISECONDS.toNanos(SERVER_LATENCY_MILLIS),
          fakeClock.getScheduledExecutorService());
  private final ChildLoadBalancingPolicy childLbPolicy =
      new ChildLoadBalancingPolicy("target", Collections.<String, Object>emptyMap(), lbProvider);
  private final FakeHelper fakeHelper = new FakeHelper();
  private final Helper helper =
      mock(Helper.class, delegatesTo(fakeHelper));
  private final FakeThrottler fakeThrottler = new FakeThrottler();
  private final LbPolicyConfiguration lbPolicyConfiguration =
      new LbPolicyConfiguration(ROUTE_LOOKUP_CONFIG, null, childLbPolicy);

  private CachingRlsLbClient rlsLbClient;
  private Map<String, ?> rlsChannelServiceConfig;
  private String rlsChannelOverriddenAuthority;

  private void setUpRlsLbClient() {
    fakeThrottler.resetCounts();
    rlsLbClient =
        CachingRlsLbClient.newBuilder()
            .setBackoffProvider(fakeBackoffProvider)
            .setResolvedAddressesFactory(resolvedAddressFactory)
            .setEvictionListener(evictionListener)
            .setHelper(helper)
            .setLbPolicyConfig(lbPolicyConfiguration)
            .setThrottler(fakeThrottler)
            .setTicker(fakeClock.getTicker())
            .build();
  }

  @Before
  public void setUpMockMetricRecorder() {
    when(mockMetricRecorder.registerBatchCallback(any(), any())).thenReturn(mockGaugeRegistration);
  }

  @After
  public void tearDown() throws Exception {
    if (rlsLbClient != null) {
      rlsLbClient.close();
    }
    assertWithMessage(
            "On client shut down, RlsLoadBalancer must shut down with all its child loadbalancers.")
        .that(lbProvider.loadBalancers).isEmpty();
  }

  private CachedRouteLookupResponse getInSyncContext(
      final RlsProtoData.RouteLookupRequestKey routeLookupRequestKey)
      throws ExecutionException, InterruptedException, TimeoutException {
    final SettableFuture<CachedRouteLookupResponse> responseSettableFuture =
        SettableFuture.create();
    syncContext.execute(new Runnable() {
      @Override
      public void run() {
        responseSettableFuture.set(rlsLbClient.get(routeLookupRequestKey));
      }
    });
    return responseSettableFuture.get(5, TimeUnit.SECONDS);
  }

  /**
   * Waits until the RLS channel reaches {@code expectedState}. The channel state listener
   * notifies on every state change, so a single {@code wait()} can wake up for an
   * intermediate state (e.g. CONNECTING on the way to READY); loop until the expected
   * state is observed or the deadline passes. The deadline is generous because recovery
   * waits out the channel reconnect backoff, which can take well over a second on a
   * loaded CI machine.
   */
  private static void waitForChannelState(
      Runnable channelStateListener, ConnectivityState[] rlsChannelState,
      ConnectivityState expectedState) throws InterruptedException {
    long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    synchronized (channelStateListener) {
      while (rlsChannelState[0] != expectedState) {
        long remainingMillis =
            TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        if (remainingMillis <= 0) {
          break;
        }
        channelStateListener.wait(remainingMillis);
      }
    }
    assertThat(rlsChannelState[0]).isEqualTo(expectedState);
  }

  @Test
  public void get_noError_lifeCycle() throws Exception {
    setUpRlsLbClient();
    InOrder inOrder = inOrder(evictionListener);
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of(
            "server", "bigtable.googleapis.com", "service-key", "foo", "method-key", "bar"));
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(ImmutableList.of("target"), "header")));

    // initial request
    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.isPending()).isTrue();

    // server response
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();

    // cache hit for staled entry
    fakeClock.forwardTime(ROUTE_LOOKUP_CONFIG.staleAgeInNanos(), TimeUnit.NANOSECONDS);

    rlsServerImpl.routeLookupReason = null;
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();

    // async refresh finishes
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    inOrder
        .verify(evictionListener)
        .onEviction(eq(routeLookupRequestKey), any(CacheEntry.class), eq(EvictionType.REPLACED));

    resp = getInSyncContext(routeLookupRequestKey);

    assertThat(rlsServerImpl.routeLookupReason).isEqualTo(
        io.grpc.lookup.v1.RouteLookupRequest.Reason.REASON_STALE);
    assertThat(resp.hasData()).isTrue();

    // existing cache expired
    fakeClock.forwardTime(ROUTE_LOOKUP_CONFIG.maxAgeInNanos(), TimeUnit.NANOSECONDS);

    resp = getInSyncContext(routeLookupRequestKey);

    assertThat(resp.isPending()).isTrue();
    inOrder
        .verify(evictionListener)
        .onEviction(eq(routeLookupRequestKey), any(CacheEntry.class), eq(EvictionType.EXPIRED));

    inOrder.verifyNoMoreInteractions();
  }

  @Test
  public void asyncRefresh_sendsStaleHeaderData() throws Exception {
    setUpRlsLbClient();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of(
                "server", "bigtable.googleapis.com", "service-key", "foo", "method-key", "bar"));
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(ImmutableList.of("target"), "stale-header-v1")));

    // Initial lookup: cache miss
    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.isPending()).isTrue();

    // RLS server response arrives
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    assertThat(resp.getHeaderData()).isEqualTo("stale-header-v1");
    assertThat(rlsServerImpl.routeLookupReason).isEqualTo(
        io.grpc.lookup.v1.RouteLookupRequest.Reason.REASON_MISS);

    // Advance fake clock past staleAge
    fakeClock.forwardTime(ROUTE_LOOKUP_CONFIG.staleAgeInNanos(), TimeUnit.NANOSECONDS);

    rlsServerImpl.routeLookupReason = null;
    rlsServerImpl.routeLookupStaleHeaderData = null;

    // Lookup on stale entry: returns cached response immediately
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    assertThat(resp.getHeaderData()).isEqualTo("stale-header-v1");

    // Async refresh finishes
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    assertThat(rlsServerImpl.routeLookupReason).isEqualTo(
        io.grpc.lookup.v1.RouteLookupRequest.Reason.REASON_STALE);
    assertThat(rlsServerImpl.routeLookupStaleHeaderData).isEqualTo("stale-header-v1");
  }

  @Test
  public void updatedHeaderData_replacesCachedHeaderData() throws Exception {
    setUpRlsLbClient();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of(
                "server", "bigtable.googleapis.com", "service-key", "foo", "method-key", "bar"));
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(ImmutableList.of("target"), "stale-header-v1")));

    // Initial lookup
    getInSyncContext(routeLookupRequestKey);
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    // RLS server updated to return new header data
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(ImmutableList.of("target"), "updated-header-v2")));

    // Advance fake clock past staleAge
    fakeClock.forwardTime(ROUTE_LOOKUP_CONFIG.staleAgeInNanos(), TimeUnit.NANOSECONDS);

    // Stale lookup triggers background refresh
    getInSyncContext(routeLookupRequestKey);
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    // Verify cache entry is updated with new header data
    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.getHeaderData()).isEqualTo("updated-header-v2");

    // Advance past staleAge again
    fakeClock.forwardTime(ROUTE_LOOKUP_CONFIG.staleAgeInNanos(), TimeUnit.NANOSECONDS);
    rlsServerImpl.routeLookupStaleHeaderData = null;

    // Next stale refresh sends updated stale_header_data
    getInSyncContext(routeLookupRequestKey);
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    assertThat(rlsServerImpl.routeLookupStaleHeaderData).isEqualTo("updated-header-v2");
  }

  @Test
  public void expiredEntry_cacheMiss_clearsStaleHeaderData() throws Exception {
    setUpRlsLbClient();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of(
                "server", "bigtable.googleapis.com", "service-key", "foo", "method-key", "bar"));
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(ImmutableList.of("target"), "stale-header-v1")));

    // Initial lookup
    getInSyncContext(routeLookupRequestKey);
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    // Advance fake clock past maxAge (expiration)
    fakeClock.forwardTime(ROUTE_LOOKUP_CONFIG.maxAgeInNanos(), TimeUnit.NANOSECONDS);

    rlsServerImpl.routeLookupReason = null;
    rlsServerImpl.routeLookupStaleHeaderData = null;

    // Expired entry triggers cache miss
    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.isPending()).isTrue();

    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    assertThat(rlsServerImpl.routeLookupReason).isEqualTo(
        io.grpc.lookup.v1.RouteLookupRequest.Reason.REASON_MISS);
    assertThat(rlsServerImpl.routeLookupStaleHeaderData).isEmpty();
  }

  @Test
  public void rlsPicker_attachesHeaderDataToPickedRpcs() throws Exception {
    setUpRlsLbClient();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of(
                "server", "bigtable.googleapis.com", "service-key", "service1",
                "method-key", "create"));
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(
                ImmutableList.of("primary.cloudbigtable.googleapis.com"),
                "header-rls-data-value")));

    // Populate cache and wait for server response
    getInSyncContext(routeLookupRequestKey);
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    ArgumentCaptor<SubchannelPicker> pickerCaptor =
        ArgumentCaptor.forClass(SubchannelPicker.class);
    verify(helper, times(3))
        .updateBalancingState(any(ConnectivityState.class), pickerCaptor.capture());

    Metadata headers = new Metadata();
    headers.put(RLS_DATA_KEY, "old-header-data");

    PickResult pickResult = getPickResultForCreate(pickerCaptor, headers);

    assertThat(pickResult.getStatus().isOk()).isTrue();
    assertThat(headers.get(RLS_DATA_KEY)).isEqualTo("header-rls-data-value");
  }


  @Test
  public void rls_withCustomRlsChannelServiceConfig() throws Exception {
    Map<String, ?> routeLookupChannelServiceConfig =
        ImmutableMap.of(
            "loadBalancingConfig",
            ImmutableList.of(ImmutableMap.of(
                "grpclb",
                ImmutableMap.of(
                    "childPolicy",
                    ImmutableList.of(ImmutableMap.of("pick_first", ImmutableMap.of())),
                    "serviceName",
                    "service1"))));
    LbPolicyConfiguration lbPolicyConfiguration = new LbPolicyConfiguration(
        ROUTE_LOOKUP_CONFIG, routeLookupChannelServiceConfig, childLbPolicy);
    rlsLbClient =
        CachingRlsLbClient.newBuilder()
            .setBackoffProvider(fakeBackoffProvider)
            .setResolvedAddressesFactory(resolvedAddressFactory)
            .setEvictionListener(evictionListener)
            .setHelper(helper)
            .setLbPolicyConfig(lbPolicyConfiguration)
            .setThrottler(fakeThrottler)
            .setTicker(fakeClock.getTicker())
            .build();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of(
            "server", "bigtable.googleapis.com", "service-key", "foo", "method-key", "bar"));
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(ImmutableList.of("target"), "header")));

    rlsServerImpl.routeLookupReason = null;
    // initial request
    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.isPending()).isTrue();

    // server response
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    assertThat(rlsServerImpl.routeLookupReason).isEqualTo(
        io.grpc.lookup.v1.RouteLookupRequest.Reason.REASON_MISS);

    assertThat(rlsChannelOverriddenAuthority).isEqualTo("bigtable.googleapis.com:443");
    assertThat(rlsChannelServiceConfig).isEqualTo(routeLookupChannelServiceConfig);
  }

  @Test
  public void backoffTimerEnd_updatesPicker() throws Exception {
    setUpRlsLbClient();
    InOrder inOrder = inOrder(helper);
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of(
                "server", "bigtable.googleapis.com", "service-key", "foo", "method-key", "bar"));
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(ImmutableList.of("target"), "header")));

    fakeThrottler.nextResult = true;
    fakeBackoffProvider.nextPolicy = createBackoffPolicy(10, TimeUnit.MILLISECONDS);

    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasError()).isTrue();

    fakeClock.forwardTime(10, TimeUnit.MILLISECONDS);
    // Assert that Rls LB policy picker was updated which picks the fallback target
    ArgumentCaptor<SubchannelPicker> pickerCaptor = ArgumentCaptor.forClass(SubchannelPicker.class);
    ArgumentCaptor<ConnectivityState> stateCaptor =
        ArgumentCaptor.forClass(ConnectivityState.class);

    inOrder.verify(helper, times(3))
        .updateBalancingState(stateCaptor.capture(), pickerCaptor.capture());
    assertThat(new HashSet<>(pickerCaptor.getAllValues())).hasSize(1);
    assertThat(stateCaptor.getAllValues())
        .containsExactly(ConnectivityState.TRANSIENT_FAILURE, ConnectivityState.CONNECTING,
            ConnectivityState.CONNECTING);
    Metadata headers = new Metadata();
    PickResult pickResult = getPickResultForCreate(pickerCaptor, headers);
    assertThat(pickResult.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(pickResult.getStatus().getDescription()).isEqualTo("fallback not available");
  }

  @Test
  public void get_throttledTwice_usesSameBackoffpolicy() throws Exception {
    setUpRlsLbClient();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of(
            "server", "bigtable.googleapis.com", "service-key", "foo", "method-key", "bar"));
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(ImmutableList.of("target"), "header")));

    fakeThrottler.nextResult = true;
    fakeBackoffProvider.nextPolicy = createBackoffPolicy(10, TimeUnit.MILLISECONDS);

    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);

    assertThat(resp.hasError()).isTrue();

    fakeClock.forwardTime(10, TimeUnit.MILLISECONDS);

    // Assert that the same backoff policy is still in effect for the cache entry.
    // The below provider should not get used, so the back off time will still be set to 10ms.
    fakeBackoffProvider.nextPolicy = createBackoffPolicy(20, TimeUnit.MILLISECONDS);
    // let it be throttled again
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasError()).isTrue();

    fakeClock.forwardTime(10, TimeUnit.MILLISECONDS);

    // Backoff entry's backoff timer has gone off, so next rpc should not be backed off.
    fakeThrottler.nextResult = false;
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.isPending()).isTrue();

    rlsServerImpl.routeLookupReason = null;
    // server responses
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    assertThat(rlsServerImpl.routeLookupReason).isEqualTo(
        io.grpc.lookup.v1.RouteLookupRequest.Reason.REASON_MISS);
  }

  @Test
  public void get_errorResponseTwice_usesSameBackoffPolicy() throws Exception {
    setUpRlsLbClient();
    RlsProtoData.RouteLookupRequestKey invalidRouteLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(ImmutableMap.of());
    CachedRouteLookupResponse resp = getInSyncContext(invalidRouteLookupRequestKey);
    assertThat(resp.isPending()).isTrue();
    fakeBackoffProvider.nextPolicy = createBackoffPolicy(10, TimeUnit.MILLISECONDS);
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    assertThat(rlsServerImpl.routeLookupReason).isEqualTo(
        io.grpc.lookup.v1.RouteLookupRequest.Reason.REASON_MISS);

    resp = getInSyncContext(invalidRouteLookupRequestKey);
    assertThat(resp.hasError()).isTrue();

    // Backoff time expiry
    fakeClock.forwardTime(10, TimeUnit.MILLISECONDS);
    resp = getInSyncContext(invalidRouteLookupRequestKey);
    assertThat(resp.isPending()).isTrue();
    // Assert that the same backoff policy is still in effect for the cache entry.
    // The below provider should not get used, so the back off time will still be set to 10ms.
    fakeBackoffProvider.nextPolicy = createBackoffPolicy(20, TimeUnit.MILLISECONDS);
    // Gets error again and backed off again
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    resp = getInSyncContext(invalidRouteLookupRequestKey);
    assertThat(resp.hasError()).isTrue();

    // Backoff time expiry
    fakeClock.forwardTime(10, TimeUnit.MILLISECONDS);
    resp = getInSyncContext(invalidRouteLookupRequestKey);
    assertThat(resp.isPending()).isTrue();

    rlsServerImpl.routeLookupReason = null;
    // server responses
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    assertThat(rlsServerImpl.routeLookupReason).isEqualTo(
        io.grpc.lookup.v1.RouteLookupRequest.Reason.REASON_MISS);
  }

  private RlsProtoData.RouteLookupRequestKey populateCacheWithStaleEntry() throws Exception {
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of(
                "server", "bigtable.googleapis.com", "service-key", "foo", "method-key", "bar"));
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(ImmutableList.of("target"), "header")));
    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.isPending()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    // Entry becomes stale but is well within maxAge.
    fakeClock.forwardTime(ROUTE_LOOKUP_CONFIG.staleAgeInNanos(), TimeUnit.NANOSECONDS);
    return routeLookupRequestKey;
  }

  @Test
  public void staleRefreshFails_keepsServingCachedDataUntilMaxAge() throws Exception {
    setUpRlsLbClient();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey = populateCacheWithStaleEntry();

    // Stale refresh will fail: server no longer knows the key.
    rlsServerImpl.setLookupTable(ImmutableMap.of());
    fakeBackoffProvider.nextPolicy = createBackoffPolicy(10, TimeUnit.SECONDS);

    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    assertThat(rlsServerImpl.routeLookupReason).isEqualTo(
        io.grpc.lookup.v1.RouteLookupRequest.Reason.REASON_STALE);

    // Refresh failed, but cached data is still within maxAge and must keep being served
    // instead of falling back.
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    assertThat(resp.getHeaderData()).isEqualTo("header");

    // No new refresh is attempted while in the backoff period.
    int numRequests = rlsServerImpl.numRequests;
    fakeClock.forwardTime(5, TimeUnit.SECONDS);
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    assertThat(rlsServerImpl.numRequests).isEqualTo(numRequests);

    // After the backoff period, the refresh is retried as REASON_STALE with header data,
    // and its failure still does not evict the cached data.
    fakeClock.forwardTime(6, TimeUnit.SECONDS);
    rlsServerImpl.routeLookupReason = null;
    rlsServerImpl.routeLookupStaleHeaderData = null;
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    assertThat(rlsServerImpl.numRequests).isEqualTo(numRequests + 1);
    assertThat(rlsServerImpl.routeLookupReason).isEqualTo(
        io.grpc.lookup.v1.RouteLookupRequest.Reason.REASON_STALE);
    assertThat(rlsServerImpl.routeLookupStaleHeaderData).isEqualTo("header");
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    assertThat(resp.getHeaderData()).isEqualTo("header");
  }

  @Test
  public void staleRefreshThrottled_keepsServingCachedData() throws Exception {
    setUpRlsLbClient();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey = populateCacheWithStaleEntry();

    fakeThrottler.nextResult = true;
    fakeBackoffProvider.nextPolicy = createBackoffPolicy(10, TimeUnit.SECONDS);

    // Throttled stale refresh must not replace the cached data with an error.
    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    assertThat(resp.getHeaderData()).isEqualTo("header");

    // Within the backoff period no further refresh is attempted.
    int numRequests = rlsServerImpl.numRequests;
    fakeClock.forwardTime(5, TimeUnit.SECONDS);
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    assertThat(rlsServerImpl.numRequests).isEqualTo(numRequests);

    // After the backoff period the refresh goes through.
    fakeClock.forwardTime(6, TimeUnit.SECONDS);
    fakeThrottler.nextResult = false;
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    assertThat(rlsServerImpl.numRequests).isEqualTo(numRequests + 1);
    assertThat(rlsServerImpl.routeLookupReason).isEqualTo(
        io.grpc.lookup.v1.RouteLookupRequest.Reason.REASON_STALE);
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
  }

  @Test
  public void staleRefreshFails_backoffPolicyRetainedAndAdvances() throws Exception {
    setUpRlsLbClient();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey = populateCacheWithStaleEntry();
    rlsServerImpl.setLookupTable(ImmutableMap.of());

    // Backoff delays advance on each consecutive failure: 10s, then 20s.
    final long[] delaysSeconds = {10, 20, 40};
    final int[] nextDelayIndex = {0};
    fakeBackoffProvider.nextPolicy = new BackoffPolicy() {
      @Override
      public long nextBackoffNanos() {
        return TimeUnit.SECONDS.toNanos(delaysSeconds[nextDelayIndex[0]++]);
      }
    };

    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    int numRequests = rlsServerImpl.numRequests;

    // First backoff is 10s; retry after it fails again and backs off for 20s.
    fakeClock.forwardTime(11, TimeUnit.SECONDS);
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    assertThat(rlsServerImpl.numRequests).isEqualTo(numRequests + 1);

    // 11s into the second (20s) backoff: still no retry, proving the same policy advanced
    // instead of a fresh policy restarting at 10s.
    fakeClock.forwardTime(11, TimeUnit.SECONDS);
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    assertThat(rlsServerImpl.numRequests).isEqualTo(numRequests + 1);

    // After the full 20s backoff the retry happens.
    fakeClock.forwardTime(10, TimeUnit.SECONDS);
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    assertThat(rlsServerImpl.numRequests).isEqualTo(numRequests + 2);
  }

  @Test
  public void maxAgeExpiresDuringBackoff_returnsErrorThenRetriesAfterBackoff() throws Exception {
    setUpRlsLbClient();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey = populateCacheWithStaleEntry();
    rlsServerImpl.setLookupTable(ImmutableMap.of());
    // Backoff (120s) outlives the remaining maxAge window (60s after staleAge).
    fakeBackoffProvider.nextPolicy = createBackoffPolicy(120, TimeUnit.SECONDS);

    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();

    // Past maxAge but still in backoff: cached data must no longer be served.
    fakeClock.forwardTime(61, TimeUnit.SECONDS);
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasError()).isTrue();
    assertThat(resp.hasData()).isFalse();
    assertThat(resp.getStatus()).isNotNull();
    assertThat(resp.getStatus().getCode()).isEqualTo(Status.Code.UNKNOWN);

    // After the backoff period a new lookup is attempted and can succeed.
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(ImmutableList.of("target"), "header2")));
    fakeClock.forwardTime(60, TimeUnit.SECONDS);
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.isPending()).isTrue();
    // A second get while the post-maxAge lookup is in flight returns the pending entry
    // instead of starting another lookup or serving the expired data.
    int numRequests = rlsServerImpl.numRequests;
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.isPending()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    assertThat(rlsServerImpl.numRequests).isEqualTo(numRequests + 1);
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    assertThat(resp.getHeaderData()).isEqualTo("header2");
  }

  @Test
  public void closeDuringStaleBackoff_releasesChildPolicyOnce() throws Exception {
    setUpRlsLbClient();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey = populateCacheWithStaleEntry();
    rlsServerImpl.setLookupTable(ImmutableMap.of());
    fakeBackoffProvider.nextPolicy = createBackoffPolicy(10, TimeUnit.SECONDS);

    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();

    rlsLbClient.close();
    rlsLbClient = null;
    // All child load balancers are shut down exactly once, and the pending backoff timer
    // does not fire into the closed client.
    assertThat(lbProvider.loadBalancers).isEmpty();
    fakeClock.forwardTime(30, TimeUnit.SECONDS);
    assertThat(lbProvider.loadBalancers).isEmpty();
  }

  @Test
  public void controlPlaneTransientToReady_staleBackoffCanceledAndRefreshRetried()
      throws Exception {
    setUpRlsLbClient();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey = populateCacheWithStaleEntry();
    rlsServerImpl.setLookupTable(ImmutableMap.of());
    fakeBackoffProvider.nextPolicy = createBackoffPolicy(10, TimeUnit.SECONDS);

    // Stale refresh fails; cached data is kept with a pending backoff timer.
    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    int numRequests = rlsServerImpl.numRequests;

    final ConnectivityState[] rlsChannelState = new ConnectivityState[1];
    Runnable channelStateListener = new Runnable() {
      @Override
      public void run() {
        rlsChannelState[0] = fakeHelper.oobChannel.getState(false);
        fakeHelper.oobChannel.notifyWhenStateChanged(rlsChannelState[0], this);
        synchronized (this) {
          notify();
        }
      }
    };
    fakeHelper.oobChannel.notifyWhenStateChanged(fakeHelper.oobChannel.getState(false),
        channelStateListener);

    fakeHelper.server.shutdown();
    try {
      if (!fakeHelper.server.awaitTermination(10, TimeUnit.SECONDS)) {
        fakeHelper.server.shutdownNow();
      }
    } catch (InterruptedException e) {
      fakeHelper.server.shutdownNow();
    }
    // Drive the RLS channel into TRANSIENT_FAILURE with a new key.
    RlsProtoData.RouteLookupRequestKey otherKey =
        RlsProtoData.RouteLookupRequestKey.create(ImmutableMap.of(
            "server", "bigtable.googleapis.com", "service-key", "foo2", "method-key", "bar"));
    assertThat(getInSyncContext(otherKey).isPending()).isTrue();
    waitForChannelState(
        channelStateListener, rlsChannelState, ConnectivityState.TRANSIENT_FAILURE);

    // Control plane recovers: the stale entry's backoff timer is canceled, so the next
    // get retries the refresh immediately instead of waiting out the backoff.
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(ImmutableList.of("target"), "header2")));
    fakeHelper.createServerAndRegister("service1");
    waitForChannelState(channelStateListener, rlsChannelState, ConnectivityState.READY);

    // The recovery handler cancels the backoff asynchronously, so poll until the retried
    // refresh lands instead of assuming it has already run. Each iteration advances the
    // fake clock only by the server latency, so the total fake time stays well within
    // the 10s backoff period and cannot expire it naturally.
    for (int i = 0; i < 100; i++) {
      resp = getInSyncContext(routeLookupRequestKey);
      assertThat(resp.hasData()).isTrue();
      if ("header2".equals(resp.getHeaderData())) {
        break;
      }
      fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
      Thread.sleep(50);
    }
    assertThat(rlsServerImpl.numRequests).isGreaterThan(numRequests);
    assertThat(resp.getHeaderData()).isEqualTo("header2");
  }

  @Test
  public void controlPlaneTransientToReady_backOffEntriesRemovedAndPickerUpdated()
      throws Exception {
    setUpRlsLbClient();
    InOrder inOrder = inOrder(helper);
    final ConnectivityState[] rlsChannelState = new ConnectivityState[1];
    Runnable channelStateListener = new Runnable() {
      @Override
      public void run() {
        rlsChannelState[0] = fakeHelper.oobChannel.getState(false);
        fakeHelper.oobChannel.notifyWhenStateChanged(rlsChannelState[0], this);
        synchronized (this) {
          notify();
        }
      }
    };
    fakeHelper.oobChannel.notifyWhenStateChanged(fakeHelper.oobChannel.getState(false),
        channelStateListener);

    fakeHelper.server.shutdown();
    // Channel goes to IDLE state from the shutdown listener handling.
    try {
      if (!fakeHelper.server.awaitTermination(10, TimeUnit.SECONDS)) {
        fakeHelper.server.shutdownNow(); // Forceful shutdown if graceful timeout expires
      }
    } catch (InterruptedException e) {
      fakeHelper.server.shutdownNow();
    }
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(ImmutableMap.of(
        "server", "bigtable.googleapis.com", "service-key", "foo", "method-key", "bar"));
    // Rls channel will go to TRANSIENT_FAILURE (connection back-off).
    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.isPending()).isTrue();
    waitForChannelState(
        channelStateListener, rlsChannelState, ConnectivityState.TRANSIENT_FAILURE);
    // Throttle the next rpc call.
    fakeThrottler.nextResult = true;
    fakeBackoffProvider.nextPolicy = createBackoffPolicy(10, TimeUnit.MILLISECONDS);

    // Cause two cache misses by using new request keys. This will create back-off Rls cache
    // entries. RLS control plane state transitioning to READY should reset both back-offs but
    // update picker only once.
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey2 =
        RlsProtoData.RouteLookupRequestKey.create(ImmutableMap.of(
        "server", "bigtable.googleapis.com", "service-key", "foo2", "method-key", "bar"));
    resp = getInSyncContext(routeLookupRequestKey2);
    assertThat(resp.hasError()).isTrue();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey3 =
        RlsProtoData.RouteLookupRequestKey.create(ImmutableMap.of(
            "server", "bigtable.googleapis.com", "service-key", "foo3", "method-key", "bar"));
    resp = getInSyncContext(routeLookupRequestKey3);
    assertThat(resp.hasError()).isTrue();

    fakeHelper.createServerAndRegister("service1");
    // Wait for Rls control plane channel back-off expiry and its moving to READY
    waitForChannelState(channelStateListener, rlsChannelState, ConnectivityState.READY);
    final ObjectPool<? extends Executor> defaultExecutorPool =
        SharedResourcePool.forResource(GrpcUtil.SHARED_CHANNEL_EXECUTOR);
    AtomicBoolean isSuccess = new AtomicBoolean(false);
    ((ExecutorService) defaultExecutorPool.getObject()).submit(() -> {
      // Assert that Rls LB policy picker was updated which picks the fallback target
      ArgumentCaptor<SubchannelPicker> pickerCaptor =
          ArgumentCaptor.forClass(SubchannelPicker.class);
      ArgumentCaptor<ConnectivityState> stateCaptor =
          ArgumentCaptor.forClass(ConnectivityState.class);

      inOrder.verify(helper, times(4))
          .updateBalancingState(stateCaptor.capture(), pickerCaptor.capture());
      assertThat(new HashSet<>(pickerCaptor.getAllValues())).hasSize(1);
      assertThat(stateCaptor.getAllValues())
          .containsExactly(ConnectivityState.TRANSIENT_FAILURE, ConnectivityState.CONNECTING,
              ConnectivityState.CONNECTING, ConnectivityState.CONNECTING);
      Metadata headers = new Metadata();
      PickResult pickResult = getPickResultForCreate(pickerCaptor, headers);
      assertThat(pickResult.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(pickResult.getStatus().getDescription()).isEqualTo("fallback not available");
      isSuccess.set(true);
    }).get();
    assertThat(isSuccess.get()).isTrue();

    fakeThrottler.nextResult = false;
    // Rpcs are not backed off now.
    assertThat(getInSyncContext(routeLookupRequestKey2).isPending()).isTrue();
    assertThat(getInSyncContext(routeLookupRequestKey3).isPending()).isTrue();
  }

  @Test
  public void get_updatesLbState() throws Exception {
    setUpRlsLbClient();
    InOrder inOrder = inOrder(helper);
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of(
            "server", "bigtable.googleapis.com", "service-key", "service1",
                "method-key", "create"));
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(
                ImmutableList.of("primary.cloudbigtable.googleapis.com"),
                "header-rls-data-value")));

    // valid channel
    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.isPending()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();

    ArgumentCaptor<SubchannelPicker> pickerCaptor = ArgumentCaptor.forClass(SubchannelPicker.class);
    ArgumentCaptor<ConnectivityState> stateCaptor =
        ArgumentCaptor.forClass(ConnectivityState.class);
    inOrder.verify(helper, times(3))
        .updateBalancingState(stateCaptor.capture(), pickerCaptor.capture());

    assertThat(new HashSet<>(pickerCaptor.getAllValues())).hasSize(1);
    // TRANSIENT_FAILURE is because the test setup pretends fallback is not available.
    assertThat(stateCaptor.getAllValues())
        .containsExactly(ConnectivityState.TRANSIENT_FAILURE, ConnectivityState.CONNECTING,
            ConnectivityState.READY);
    Metadata headers = new Metadata();
    PickResult pickResult = getPickResultForCreate(pickerCaptor, headers);
    assertThat(pickResult.getStatus().isOk()).isTrue();
    assertThat(pickResult.getSubchannel()).isNotNull();
    assertThat(headers.get(RLS_DATA_KEY)).isEqualTo("header-rls-data-value");
    assertThat(fakeThrottler.getNumThrottled()).isEqualTo(0);
    assertThat(fakeThrottler.getNumUnthrottled()).isEqualTo(1);

    // move backoff further back to only test error behavior
    fakeBackoffProvider.nextPolicy = createBackoffPolicy(100, TimeUnit.MILLISECONDS);
    // try to get invalid
    RlsProtoData.RouteLookupRequestKey invalidRouteLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(ImmutableMap.<String, String>of());
    CachedRouteLookupResponse errorResp = getInSyncContext(invalidRouteLookupRequestKey);
    assertThat(errorResp.isPending()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    errorResp = getInSyncContext(invalidRouteLookupRequestKey);
    assertThat(errorResp.hasError()).isTrue();

    // Channel is still READY because the subchannel for method /service1/create is still READY.
    // Method /doesn/exists will use fallback child balancer and fail immediately.
    inOrder.verify(helper)
        .updateBalancingState(eq(ConnectivityState.READY), pickerCaptor.capture());
    pickResult = pickerCaptor.getValue().pickSubchannel(
        new PickSubchannelArgsImpl(
            TestMethodDescriptors.voidMethod().toBuilder()
                .setFullMethodName("doesn/exists")
                .build(),
            headers,
            CallOptions.DEFAULT,
            new PickDetailsConsumer() {}));
    assertThat(pickResult.getStatus().getCode()).isEqualTo(Code.UNAVAILABLE);
    assertThat(pickResult.getStatus().getDescription()).contains("fallback not available");
    assertThat(fakeThrottler.getNumThrottled()).isEqualTo(1);
    assertThat(fakeThrottler.getNumUnthrottled()).isEqualTo(1);
  }

  @Test
  public void rls_pendingLookup_returnsDelayAttributes() throws Exception {
    setUpRlsLbClient();
    ArgumentCaptor<SubchannelPicker> pickerCaptor =
        ArgumentCaptor.forClass(SubchannelPicker.class);
    verify(helper)
        .updateBalancingState(eq(ConnectivityState.CONNECTING), pickerCaptor.capture());
    PickResult pickResult = pickerCaptor.getValue().pickSubchannel(
        new PickSubchannelArgsImpl(
            TestMethodDescriptors.voidMethod().toBuilder()
                .setFullMethodName("service1/create").build(),
            new Metadata(),
            CallOptions.DEFAULT,
            new PickDetailsConsumer() {}));
    assertThat(pickResult.getDelayType()).isEqualTo("rls_lookup_pending");
    assertThat(pickResult.getDelayReason()).contains("Route Lookup Service query pending");
  }

  @Test
  public void rls_childPolicyDelayed_returnsDelayAttributes() throws Exception {
    setUpRlsLbClient();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of(
                "server", "bigtable.googleapis.com", "service-key", "service1",
                "method-key", "create"));
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(
                ImmutableList.of("target1"), "header")));

    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isFalse();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();

    LbPolicyConfiguration.ChildPolicyWrapper wrapper = resp.getChildPolicyWrapper();
    wrapper.getHelper().updateBalancingState(ConnectivityState.CONNECTING, new SubchannelPicker() {
      @Override
      public PickResult pickSubchannel(LoadBalancer.PickSubchannelArgs args) {
        return PickResult.withNoResult("connecting", "TCP handshake in progress");
      }
    });

    ArgumentCaptor<SubchannelPicker> pickerCaptor =
        ArgumentCaptor.forClass(SubchannelPicker.class);
    verify(helper, atLeastOnce())
        .updateBalancingState(any(), pickerCaptor.capture());
    PickResult pickResult = pickerCaptor.getValue().pickSubchannel(
        new PickSubchannelArgsImpl(
            TestMethodDescriptors.voidMethod().toBuilder()
                .setFullMethodName("service1/create").build(),
            new Metadata(),
            CallOptions.DEFAULT,
            new PickDetailsConsumer() {}));
    assertThat(pickResult.hasResult()).isFalse();
    assertThat(pickResult.getDelayType()).isEqualTo("connecting");
    assertThat(pickResult.getDelayReason()).isEqualTo(
        "RLS child (target1) delayed: TCP handshake in progress");
  }

  @Test
  public void timeout_not_changing_picked_subchannel() throws Exception {
    setUpRlsLbClient();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of(
            "server", "bigtable.googleapis.com", "service-key", "service1",
                "method-key", "create"));
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(
                ImmutableList.of("primary.cloudbigtable.googleapis.com", "target2", "target3"),
                "header-rls-data-value")));

    // valid channel
    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isFalse();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();

    ArgumentCaptor<SubchannelPicker> pickerCaptor = ArgumentCaptor.forClass(SubchannelPicker.class);
    ArgumentCaptor<ConnectivityState> stateCaptor =
        ArgumentCaptor.forClass(ConnectivityState.class);
    verify(helper, times(5)).updateBalancingState(stateCaptor.capture(), pickerCaptor.capture());

    Metadata headers = new Metadata();
    PickResult pickResult = getPickResultForCreate(pickerCaptor, headers);
    assertThat(pickResult.getStatus().isOk()).isTrue();
    assertThat(pickResult.getSubchannel().toString())
        .isEqualTo("primary.cloudbigtable.googleapis.com");

    fakeClock.forwardTime(5, TimeUnit.MINUTES);
    PickResult pickResult2 = getPickResultForCreate(pickerCaptor, headers);
    assertThat(pickResult2.getSubchannel()).isNull();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);
    PickResult pickResult3 = getPickResultForCreate(pickerCaptor, headers);
    assertThat(pickResult3.getSubchannel()).isNotNull();
    assertThat(pickResult3.getSubchannel().toString())
        .isEqualTo(pickResult.getSubchannel().toString());
  }

  private static PickResult getPickResultForCreate(ArgumentCaptor<SubchannelPicker> pickerCaptor,
      Metadata headers) {
    return pickerCaptor.getValue().pickSubchannel(
        new PickSubchannelArgsImpl(
            TestMethodDescriptors.voidMethod().toBuilder().setFullMethodName("service1/create")
                .build(),
            headers,
            CallOptions.DEFAULT,
            new PickDetailsConsumer() {}));
  }

  @Test
  public void get_withAdaptiveThrottler() throws Exception {
    AdaptiveThrottler adaptiveThrottler =
        new AdaptiveThrottler.Builder()
            .setHistorySeconds(1)
            .setRatioForAccepts(1.0f)
            .setRequestsPadding(1)
            .setTicker(fakeClock.getTicker())
            .build();

    this.rlsLbClient =
        CachingRlsLbClient.newBuilder()
            .setBackoffProvider(fakeBackoffProvider)
            .setResolvedAddressesFactory(resolvedAddressFactory)
            .setEvictionListener(evictionListener)
            .setHelper(helper)
            .setLbPolicyConfig(lbPolicyConfiguration)
            .setThrottler(adaptiveThrottler)
            .setTicker(fakeClock.getTicker())
            .build();
    InOrder inOrder = inOrder(helper);
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of(
            "server", "bigtable.googleapis.com", "service-key", "service1",
                "method-key", "create"));
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(
                ImmutableList.of("primary.cloudbigtable.googleapis.com"),
                "header-rls-data-value")));

    // valid channel
    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.isPending()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();

    ArgumentCaptor<SubchannelPicker> pickerCaptor = ArgumentCaptor.forClass(SubchannelPicker.class);
    ArgumentCaptor<ConnectivityState> stateCaptor =
        ArgumentCaptor.forClass(ConnectivityState.class);
    inOrder.verify(helper, times(3))
        .updateBalancingState(stateCaptor.capture(), pickerCaptor.capture());

    Metadata headers = new Metadata();
    PickResult pickResult = getPickResultForCreate(pickerCaptor, headers);
    assertThat(pickResult.getSubchannel()).isNotNull();
    assertThat(headers.get(RLS_DATA_KEY)).isEqualTo("header-rls-data-value");

    // move backoff further back to only test error behavior
    fakeBackoffProvider.nextPolicy = createBackoffPolicy(100, TimeUnit.MILLISECONDS);
    // try to get invalid
    RlsProtoData.RouteLookupRequestKey invalidRouteLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(ImmutableMap.<String, String>of());
    CachedRouteLookupResponse errorResp = getInSyncContext(invalidRouteLookupRequestKey);
    assertThat(errorResp.isPending()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    errorResp = getInSyncContext(invalidRouteLookupRequestKey);
    assertThat(errorResp.hasError()).isTrue();

    // Channel is still READY because the subchannel for method /service1/create is still READY.
    // Method /doesn/exists will use fallback child balancer and fail immediately.
    inOrder.verify(helper)
        .updateBalancingState(eq(ConnectivityState.READY), pickerCaptor.capture());
    PickSubchannelArgsImpl invalidArgs = getInvalidArgs(headers);
    pickResult = pickerCaptor.getValue().pickSubchannel(invalidArgs);
    assertThat(pickResult.getStatus().getCode()).isEqualTo(Code.UNAVAILABLE);
    assertThat(pickResult.getStatus().getDescription()).contains("fallback not available");
    long time = fakeClock.getTicker().read();
    assertThat(adaptiveThrottler.requestStat.get(time)).isEqualTo(2L);
    assertThat(adaptiveThrottler.throttledStat.get(time)).isEqualTo(1L);
  }

  private PickSubchannelArgsImpl getInvalidArgs(Metadata headers) {
    PickSubchannelArgsImpl invalidArgs = new PickSubchannelArgsImpl(
        TestMethodDescriptors.voidMethod().toBuilder()
            .setFullMethodName("doesn/exists")
            .build(),
        headers,
        CallOptions.DEFAULT,
        new PickDetailsConsumer() {});
    return invalidArgs;
  }

  @Test
  public void get_childPolicyWrapper_reusedForSameTarget() throws Exception {
    setUpRlsLbClient();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of(
            "server", "bigtable.googleapis.com", "service-key", "foo", "method-key", "bar"));
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey2 =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of(
            "server", "bigtable.googleapis.com", "service-key", "foo", "method-key", "baz"));
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(ImmutableList.of("target"), "header"),
            routeLookupRequestKey2,
            RouteLookupResponse.create(ImmutableList.of("target"), "header2")));

    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.isPending()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    assertThat(resp.getHeaderData()).isEqualTo("header");

    ChildPolicyWrapper childPolicyWrapper = resp.getChildPolicyWrapper();
    assertNotNull(childPolicyWrapper);
    assertThat(childPolicyWrapper.getTarget()).isEqualTo("target");
    assertThat(childPolicyWrapper.getPicker()).isNotInstanceOf(RlsPicker.class);

    // request2 has same target, it should reuse childPolicyWrapper
    CachedRouteLookupResponse resp2 = getInSyncContext(routeLookupRequestKey2);
    assertThat(resp2.isPending()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    resp2 = getInSyncContext(routeLookupRequestKey2);
    assertThat(resp2.hasData()).isTrue();
    assertThat(resp2.getHeaderData()).isEqualTo("header2");
    assertThat(resp2.getChildPolicyWrapper()).isEqualTo(resp.getChildPolicyWrapper());
  }

  @Test
  public void get_childPolicyWrapper_multiTarget() throws Exception {
    setUpRlsLbClient();
    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of(
            "server", "bigtable.googleapis.com", "service-key", "foo", "method-key", "bar"));
    rlsServerImpl.setLookupTable(
        ImmutableMap.of(
            routeLookupRequestKey,
            RouteLookupResponse.create(
                ImmutableList.of("target1", "target2", "target3"),
                "header")));

    CachedRouteLookupResponse resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.isPending()).isTrue();
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    resp = getInSyncContext(routeLookupRequestKey);
    assertThat(resp.hasData()).isTrue();
    List<ChildPolicyWrapper> policyWrappers = new ArrayList<>();

    for (int i = 1; i <= 3; i++) {
      String target = "target" + i;
      policyWrappers.add(resp.getChildPolicyWrapper(target));
    }

    // Set to states: null, READY, null
    setState(policyWrappers.get(1), ConnectivityState.READY);
    ChildPolicyWrapper childPolicy = resp.getChildPolicyWrapper();
    assertSame(policyWrappers.get(0), childPolicy);

    // Set to states: null, CONNECTING, null
    setState(policyWrappers.get(1), ConnectivityState.CONNECTING);
    childPolicy = resp.getChildPolicyWrapper();
    assertSame(policyWrappers.get(0), childPolicy);

    // Set to states: null, CONNECTING, READY
    setState(policyWrappers.get(2), ConnectivityState.READY);
    childPolicy = resp.getChildPolicyWrapper();
    assertSame(policyWrappers.get(0), childPolicy);

    // Set to states: READY, CONNECTING, READY
    setState(policyWrappers.get(0), ConnectivityState.READY);
    childPolicy = resp.getChildPolicyWrapper();
    assertSame(policyWrappers.get(0), childPolicy);

    // Set to states: TRANSIENT_FAILURE, CONNECTING, READY
    setState(policyWrappers.get(0), ConnectivityState.TRANSIENT_FAILURE);
    childPolicy = resp.getChildPolicyWrapper();
    assertSame(policyWrappers.get(1), childPolicy);

    // Set to states: TRANSIENT_FAILURE, TRANSIENT_FAILURE, TRANSIENT_FAILURE
    setState(policyWrappers.get(1), ConnectivityState.TRANSIENT_FAILURE);
    setState(policyWrappers.get(2), ConnectivityState.TRANSIENT_FAILURE);
    childPolicy = resp.getChildPolicyWrapper();
    assertSame(policyWrappers.get(0), childPolicy);

    // Set to states: TRANSIENT_FAILURE, TRANSIENT_FAILURE, READY
    setState(policyWrappers.get(2), ConnectivityState.READY);
    childPolicy = resp.getChildPolicyWrapper();
    assertSame(policyWrappers.get(2), childPolicy);
  }

  private void setState(ChildPolicyWrapper policyWrapper, ConnectivityState newState) {
    policyWrapper.getHelper().updateBalancingState(newState, policyWrapper.getPicker());
  }

  @Test
  public void metricGauges() throws ExecutionException, InterruptedException, TimeoutException {
    setUpRlsLbClient();

    verify(mockMetricRecorder).registerBatchCallback(gaugeBatchCallbackCaptor.capture(),
        any());

    BatchCallback gaugeBatchCallback = gaugeBatchCallbackCaptor.getValue();

    // Verify the correct cache gauge values when requested at this point.
    InOrder inOrder = inOrder(mockBatchRecorder);
    gaugeBatchCallback.accept(mockBatchRecorder);
    inOrder.verify(mockBatchRecorder).recordLongGauge(
        argThat(new LongGaugeInstrumentArgumentMatcher("grpc.lb.rls.cache_entries")), eq(0L),
        any(), any());
    inOrder.verify(mockBatchRecorder)
        .recordLongGauge(argThat(new LongGaugeInstrumentArgumentMatcher("grpc.lb.rls.cache_size")),
            eq(0L), any(), any());

    RlsProtoData.RouteLookupRequestKey routeLookupRequestKey =
        RlsProtoData.RouteLookupRequestKey.create(
            ImmutableMap.of("server", "bigtable.googleapis.com", "service-key", "foo", "method-key",
                "bar"));
    rlsServerImpl.setLookupTable(ImmutableMap.of(routeLookupRequestKey,
        RouteLookupResponse.create(ImmutableList.of("target"), "header")));

    // Make a request that will populate the cache with an entry
    getInSyncContext(routeLookupRequestKey);
    fakeClock.forwardTime(SERVER_LATENCY_MILLIS, TimeUnit.MILLISECONDS);

    // Gauge values should reflect the new cache entry.
    gaugeBatchCallback.accept(mockBatchRecorder);
    inOrder.verify(mockBatchRecorder).recordLongGauge(
        argThat(new LongGaugeInstrumentArgumentMatcher("grpc.lb.rls.cache_entries")), eq(1L),
        any(), any());
    inOrder.verify(mockBatchRecorder)
        .recordLongGauge(argThat(new LongGaugeInstrumentArgumentMatcher("grpc.lb.rls.cache_size")),
            eq(260L), any(), any());

    inOrder.verifyNoMoreInteractions();

    // Shutdown
    rlsLbClient.close();
    rlsLbClient = null;
    verify(mockGaugeRegistration).close();
  }

  private static RouteLookupConfig getRouteLookupConfig() {
    return RouteLookupConfig.builder()
        .grpcKeybuilders(ImmutableList.of(
            GrpcKeyBuilder.create(
                ImmutableList.of(Name.create("service1", "create")),
                ImmutableList.of(
                    NameMatcher.create("user", ImmutableList.of("User", "Parent")),
                    NameMatcher.create("id", ImmutableList.of("X-Google-Id"))),
                ExtraKeys.create("server", "service-key", "method-key"),
                ImmutableMap.<String, String>of())))
        .lookupService("service1")
        .lookupServiceTimeoutInNanos(TimeUnit.SECONDS.toNanos(10))
        .maxAgeInNanos(TimeUnit.SECONDS.toNanos(300))
        .staleAgeInNanos(TimeUnit.SECONDS.toNanos(240))
        .cacheSizeBytes(1000)
        .defaultTarget(DEFAULT_TARGET)
        .build();
  }

  private static BackoffPolicy createBackoffPolicy(final long delay, final TimeUnit unit) {
    checkArgument(delay > 0, "delay should be positive");
    checkNotNull(unit, "unit");
    return
        new BackoffPolicy() {
          @Override
          public long nextBackoffNanos() {
            return TimeUnit.NANOSECONDS.convert(delay, unit);
          }
        };
  }

  private static class LongGaugeInstrumentArgumentMatcher implements
      ArgumentMatcher<LongGaugeMetricInstrument> {

    private final String instrumentName;

    public LongGaugeInstrumentArgumentMatcher(String instrumentName) {
      this.instrumentName = instrumentName;
    }

    @Override
    public boolean matches(LongGaugeMetricInstrument instrument) {
      return instrument.getName().equals(instrumentName);
    }
  }

  private static final class FakeBackoffProvider implements BackoffPolicy.Provider {

    private BackoffPolicy nextPolicy = createBackoffPolicy(100, TimeUnit.MILLISECONDS);

    @Override
    public BackoffPolicy get() {
      return nextPolicy;
    }
  }

  /**
   * A load balancer that immediately goes to READY when using the rls response target and
   * immediately fails when using the fallback target.
   */
  private static final class TestLoadBalancerProvider extends LoadBalancerProvider {
    final Set<LoadBalancer> loadBalancers = new HashSet<>();

    @Override
    public boolean isAvailable() {
      return true;
    }

    @Override
    public int getPriority() {
      return 0;
    }

    @Override
    public String getPolicyName() {
      return null;
    }

    @Override
    public ConfigOrError parseLoadBalancingPolicyConfig(
        Map<String, ?> rawLoadBalancingPolicyConfig) {
      return ConfigOrError.fromConfig(rawLoadBalancingPolicyConfig);
    }

    @Override
    public LoadBalancer newLoadBalancer(final Helper helper) {
      LoadBalancer loadBalancer = new LoadBalancer() {

        @Override
        public Status acceptResolvedAddresses(ResolvedAddresses resolvedAddresses) {
          Map<?, ?> config = (Map<?, ?>) resolvedAddresses.getLoadBalancingPolicyConfig();
          if (DEFAULT_TARGET.equals(config.get("target"))) {
            helper.updateBalancingState(
                ConnectivityState.TRANSIENT_FAILURE,
                new SubchannelPicker() {
                  @Override
                  public PickResult pickSubchannel(PickSubchannelArgs args) {
                    return PickResult.withError(
                            Status.UNAVAILABLE.withDescription("fallback not available"));
                  }
                });
          } else {
            helper.updateBalancingState(
                ConnectivityState.READY,
                new SubchannelPicker() {
                  @Override
                  public PickResult pickSubchannel(PickSubchannelArgs args) {
                    return PickResult.withSubchannel(
                        mock(Subchannel.class, config.get("target").toString()));
                  }
                });
          }

          return Status.OK;
        }

        @Override
        public void handleNameResolutionError(final Status error) {
          helper.updateBalancingState(
              ConnectivityState.TRANSIENT_FAILURE,
              new FixedResultPicker(PickResult.withError(error)));
        }

        @Override
        public void shutdown() {
          loadBalancers.remove(this);
        }
      };

      loadBalancers.add(loadBalancer);
      return loadBalancer;
    }
  }

  private static final class StaticFixedDelayRlsServerImpl
      extends RouteLookupServiceGrpc.RouteLookupServiceImplBase {

    private static final Converter<io.grpc.lookup.v1.RouteLookupRequest, RouteLookupRequest>
        REQUEST_CONVERTER = new RlsProtoConverters.RouteLookupRequestConverter();
    private static final Converter<RouteLookupResponse, io.grpc.lookup.v1.RouteLookupResponse>
        RESPONSE_CONVERTER = new RouteLookupResponseConverter().reverse();

    private final long responseDelayNano;
    private final ScheduledExecutorService scheduledExecutorService;

    private Map<RlsProtoData.RouteLookupRequestKey, RouteLookupResponse> lookupTable =
        ImmutableMap.of();
    io.grpc.lookup.v1.RouteLookupRequest.Reason routeLookupReason;
    String routeLookupStaleHeaderData;
    int numRequests;

    public StaticFixedDelayRlsServerImpl(
        long responseDelayNano, ScheduledExecutorService scheduledExecutorService) {
      checkArgument(responseDelayNano > 0, "delay must be positive");
      this.responseDelayNano = responseDelayNano;
      this.scheduledExecutorService =
          checkNotNull(scheduledExecutorService, "scheduledExecutorService");
    }

    private void setLookupTable(Map<RlsProtoData.RouteLookupRequestKey,
        RouteLookupResponse> lookupTable) {
      this.lookupTable = checkNotNull(lookupTable, "lookupTable");
    }

    @Override
    public void routeLookup(final io.grpc.lookup.v1.RouteLookupRequest request,
        final StreamObserver<io.grpc.lookup.v1.RouteLookupResponse> responseObserver) {
      ScheduledFuture<?> unused =
          scheduledExecutorService.schedule(
              new Runnable() {
                @Override
                public void run() {
                  numRequests++;
                  routeLookupReason = request.getReason();
                  routeLookupStaleHeaderData = request.getStaleHeaderData();
                  RouteLookupResponse response =
                      lookupTable.get(
                          RlsProtoData.RouteLookupRequestKey.create(
                              REQUEST_CONVERTER.convert(request).keyMap()));
                  if (response == null) {
                    responseObserver.onError(new RuntimeException("not found"));
                  } else {
                    responseObserver.onNext(RESPONSE_CONVERTER.convert(response));
                    responseObserver.onCompleted();
                  }
                }
              }, responseDelayNano, TimeUnit.NANOSECONDS);
    }
  }

  private final class FakeHelper extends Helper {

    Server server;
    ManagedChannel oobChannel;

    void createServerAndRegister(String target) throws IOException {
      server = InProcessServerBuilder.forName(target)
          .addService(rlsServerImpl)
          .directExecutor()
          .build()
          .start();
      grpcCleanupRule.register(server);
    }

    @Override
    public ManagedChannelBuilder<?> createResolvingOobChannelBuilder(
        String target, ChannelCredentials creds) {
      try {
        createServerAndRegister(target);
      } catch (IOException e) {
        throw new RuntimeException("cannot create server: " + target, e);
      }
      final InProcessChannelBuilder builder =
          InProcessChannelBuilder.forName(target).directExecutor();

      class CleaningChannelBuilder extends ForwardingChannelBuilder2<CleaningChannelBuilder> {

        @Override
        protected ManagedChannelBuilder<?> delegate() {
          return builder;
        }

        @Override
        public ManagedChannel build() {
          oobChannel = super.build();
          return grpcCleanupRule.register(oobChannel);
        }

        @Override
        public CleaningChannelBuilder defaultServiceConfig(Map<String, ?> serviceConfig) {
          rlsChannelServiceConfig = serviceConfig;
          delegate().defaultServiceConfig(serviceConfig);
          return this;
        }

        @Override
        public CleaningChannelBuilder overrideAuthority(String authority) {
          rlsChannelOverriddenAuthority = authority;
          delegate().overrideAuthority(authority);
          return this;
        }
      }

      return new CleaningChannelBuilder();
    }

    @Override
    public ManagedChannel createOobChannel(EquivalentAddressGroup eag, String authority) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void updateBalancingState(
        @Nonnull ConnectivityState newState, @Nonnull SubchannelPicker newPicker) {
    }

    @Override
    public String getAuthority() {
      return "bigtable.googleapis.com:443";
    }

    @Override
    public ChannelCredentials getUnsafeChannelCredentials() {
      // In test we don't do any authentication.
      return new ChannelCredentials() {
        @Override
        public ChannelCredentials withoutBearerTokens() {
          return this;
        }
      };
    }

    @Override
    public ScheduledExecutorService getScheduledExecutorService() {
      return fakeClock.getScheduledExecutorService();
    }

    @Override
    public SynchronizationContext getSynchronizationContext() {
      return syncContext;
    }

    @Override
    public ChannelLogger getChannelLogger() {
      return mock(ChannelLogger.class);
    }

    @Override
    public MetricRecorder getMetricRecorder() {
      return mockMetricRecorder;
    }

    @Override
    public String getChannelTarget() {
      return "channelTarget";
    }
  }

  private static final class FakeThrottler implements Throttler {
    int numUnthrottled;
    int numThrottled;

    private boolean nextResult = false;

    @Override
    public boolean shouldThrottle() {
      return nextResult;
    }

    @Override
    public void registerBackendResponse(boolean throttled) {
      if (throttled) {
        numThrottled++;
      } else {
        numUnthrottled++;
      }
    }

    public int getNumUnthrottled() {
      return numUnthrottled;
    }

    public int getNumThrottled() {
      return numThrottled;
    }

    public void resetCounts() {
      numThrottled = 0;
      numUnthrottled = 0;
    }
  }
}
