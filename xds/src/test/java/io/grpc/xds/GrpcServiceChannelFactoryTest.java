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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.SynchronizationContext;
import io.grpc.autosharding.ChannelFactory.ChannelLease;
import io.grpc.xds.client.ConfiguredChannelCredentials;
import io.grpc.xds.internal.grpcservice.GrpcServiceConfig;
import io.grpc.xds.internal.grpcservice.GrpcServiceConfig.GoogleGrpcConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link GrpcServiceChannelFactory}. */
@RunWith(JUnit4.class)
public class GrpcServiceChannelFactoryTest {
  private static final String TARGET_1 = "dns:///one.example.com";
  private static final String TARGET_2 = "dns:///two.example.com";
  private static final GrpcServiceConfig GRPC_SERVICE_1 = grpcService(TARGET_1);
  private static final GrpcServiceConfig GRPC_SERVICE_2 = grpcService(TARGET_2);

  /** The target of each channel created, in order. */
  private final List<String> createdTargets = new ArrayList<>();
  private final List<ManagedChannel> createdChannels = new ArrayList<>();
  private RuntimeException channelCreationError;
  private final SynchronizationContext syncContext = new SynchronizationContext((t, e) -> {
    Throwables.throwIfUnchecked(e);
    throw new AssertionError(e);
  });
  private final GrpcServiceChannelFactory factory =
      new GrpcServiceChannelFactory(
          syncContext,
          grpcService -> {
            if (channelCreationError != null) {
              throw channelCreationError;
            }
            createdTargets.add(grpcService.googleGrpc().target());
            ManagedChannel channel = mock(ManagedChannel.class);
            createdChannels.add(channel);
            return channel;
          });

  @Test
  public void leasesOnOneKey_shareOneChannel() {
    update(ImmutableMap.of("key1", GRPC_SERVICE_1));

    ChannelLease lease1 = createChannel("key1");
    ChannelLease lease2 = createChannel("key1");

    assertThat(createdTargets).containsExactly(TARGET_1);
    assertThat(lease1.channel()).isSameInstanceAs(createdChannels.get(0));
    assertThat(lease2.channel()).isSameInstanceAs(createdChannels.get(0));
  }

  @Test
  public void leasesOnDifferentKeys_getDifferentChannels() {
    update(ImmutableMap.of("key1", GRPC_SERVICE_1, "key2", GRPC_SERVICE_2));

    ChannelLease lease1 = createChannel("key1");
    ChannelLease lease2 = createChannel("key2");

    assertThat(createdTargets).containsExactly(TARGET_1, TARGET_2).inOrder();
    assertThat(lease1.channel()).isSameInstanceAs(createdChannels.get(0));
    assertThat(lease2.channel()).isSameInstanceAs(createdChannels.get(1));
  }

  @Test
  public void closingTheLastLease_shutsDownTheChannel() {
    update(ImmutableMap.of("key1", GRPC_SERVICE_1));
    ChannelLease lease1 = createChannel("key1");
    ChannelLease lease2 = createChannel("key1");

    close(lease1);
    close(lease1);
    verify(createdChannels.get(0), never()).shutdown();

    close(lease2);
    verify(createdChannels.get(0)).shutdown();
  }

  @Test
  public void leaseAfterTheChannelIsShutDown_createsANewChannel() {
    update(ImmutableMap.of("key1", GRPC_SERVICE_1));
    close(createChannel("key1"));

    ChannelLease lease = createChannel("key1");

    assertThat(createdTargets).containsExactly(TARGET_1, TARGET_1);
    assertThat(lease.channel()).isSameInstanceAs(createdChannels.get(1));
    verify(createdChannels.get(1), never()).shutdown();
  }

  @Test
  public void unknownKey_throwsWithoutTheKeyInTheMessage() {
    update(ImmutableMap.of("key1", GRPC_SERVICE_1));

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> createChannel("secret-key"));

    assertThat(e).hasMessageThat().doesNotContain("secret-key");
    assertThat(createdTargets).isEmpty();
  }

  @Test
  public void channelCreationFailure_isThrownAndTakesNoLease() {
    update(ImmutableMap.of("key1", GRPC_SERVICE_1));
    channelCreationError = new IllegalArgumentException("bad target");

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> createChannel("key1"));
    assertThat(e).isSameInstanceAs(channelCreationError);

    channelCreationError = null;
    close(createChannel("key1"));
    verify(createdChannels.get(0)).shutdown();
  }

  @Test
  public void removedKey_isUnknownButItsLeasesKeepTheChannel() {
    update(ImmutableMap.of("key1", GRPC_SERVICE_1));
    ChannelLease lease = createChannel("key1");

    update(ImmutableMap.of());

    assertThrows(IllegalArgumentException.class, () -> createChannel("key1"));
    verify(createdChannels.get(0), never()).shutdown();
    close(lease);
    verify(createdChannels.get(0)).shutdown();
  }

  @Test
  public void knownKey_keepsItsGrpcService() {
    update(ImmutableMap.of("key1", GRPC_SERVICE_1));

    update(ImmutableMap.of("key1", GRPC_SERVICE_2));
    createChannel("key1");

    assertThat(createdTargets).containsExactly(TARGET_1);
  }

  @Test
  public void keyReaddedWhileInUse_getsANewChannel() {
    update(ImmutableMap.of("key1", GRPC_SERVICE_1));
    ChannelLease oldLease = createChannel("key1");
    update(ImmutableMap.of());
    update(ImmutableMap.of("key1", GRPC_SERVICE_2));

    ChannelLease newLease = createChannel("key1");

    assertThat(createdTargets).containsExactly(TARGET_1, TARGET_2).inOrder();
    assertThat(newLease.channel()).isSameInstanceAs(createdChannels.get(1));
    close(oldLease);
    verify(createdChannels.get(0)).shutdown();
    verify(createdChannels.get(1), never()).shutdown();
  }

  @Test
  public void shutdown_shutsDownLeasedChannels() {
    update(ImmutableMap.of("key1", GRPC_SERVICE_1, "key2", GRPC_SERVICE_2));
    ChannelLease lease1 = createChannel("key1");
    ChannelLease lease2 = createChannel("key2");
    update(ImmutableMap.of("key2", GRPC_SERVICE_2));

    shutdownFactory();

    verify(createdChannels.get(0)).shutdown();
    verify(createdChannels.get(1)).shutdown();
    assertThrows(IllegalArgumentException.class, () -> createChannel("key2"));
    close(lease1);
    close(lease2);
    verify(createdChannels.get(0)).shutdown();
    verify(createdChannels.get(1)).shutdown();
  }

  @Test
  public void callsOutsideTheSynchronizationContext_throw() {
    update(ImmutableMap.of("key1", GRPC_SERVICE_1));
    ChannelLease lease = createChannel("key1");

    assertThrows(IllegalStateException.class, () -> factory.update(ImmutableMap.of()));
    assertThrows(IllegalStateException.class, () -> factory.createChannel("key1"));
    assertThrows(IllegalStateException.class, lease::close);
    assertThrows(IllegalStateException.class, factory::shutdown);
  }

  // The factory must be used from the synchronization context, so the tests go through it.

  private void update(Map<String, GrpcServiceConfig> grpcServices) {
    syncContext.execute(() -> factory.update(grpcServices));
  }

  private ChannelLease createChannel(String key) {
    AtomicReference<ChannelLease> lease = new AtomicReference<>();
    syncContext.execute(() -> lease.set(factory.createChannel(key)));
    return lease.get();
  }

  private void close(ChannelLease lease) {
    syncContext.execute(lease::close);
  }

  private void shutdownFactory() {
    syncContext.execute(factory::shutdown);
  }

  private static GrpcServiceConfig grpcService(String target) {
    return GrpcServiceConfig.builder()
        .googleGrpc(
            GoogleGrpcConfig.builder()
                .target(target)
                .configuredChannelCredentials(
                    ConfiguredChannelCredentials.create(
                        InsecureChannelCredentials.create(), () -> "insecure"))
                .build())
        .initialMetadata(ImmutableList.of())
        .build();
  }
}
