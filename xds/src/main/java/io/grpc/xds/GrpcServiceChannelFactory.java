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

import static com.google.common.base.Preconditions.checkNotNull;

import io.grpc.Channel;
import io.grpc.ManagedChannel;
import io.grpc.autosharding.ChannelFactory;
import io.grpc.xds.internal.grpcservice.GrpcServiceConfig;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import javax.annotation.Nullable;

/**
 * The {@link ChannelFactory} that the {@code cds_experimental} LB policy passes to its children.
 * Creates the channel to the GrpcService under a channel factory key on the first lease, shares it
 * between the leases on that key, and shuts it down when the last lease is closed.
 *
 * <p>Not thread-safe: use only from the synchronization context.
 */
final class GrpcServiceChannelFactory implements ChannelFactory {
  private final Function<GrpcServiceConfig, ManagedChannel> channelCreator;
  /** The channels to the current GrpcServices, by channel factory key. */
  private final Map<String, SharedChannel> channels = new HashMap<>();
  /** The channels that are open, including those whose key has been removed. */
  private final Set<SharedChannel> openChannels = new HashSet<>();

  GrpcServiceChannelFactory(Function<GrpcServiceConfig, ManagedChannel> channelCreator) {
    this.channelCreator = checkNotNull(channelCreator, "channelCreator");
  }

  /**
   * Sets the GrpcServices to create channels to. A key that is already known keeps its
   * GrpcService, and the channel under a removed key stays open until its leases are closed.
   */
  void update(Map<String, GrpcServiceConfig> grpcServices) {
    for (Map.Entry<String, GrpcServiceConfig> entry : grpcServices.entrySet()) {
      if (!channels.containsKey(entry.getKey())) {
        channels.put(entry.getKey(), new SharedChannel(entry.getValue()));
      }
    }
    channels.keySet().retainAll(grpcServices.keySet());
  }

  @Override
  public ChannelLease createChannel(String channelFactoryKey) {
    SharedChannel channel = channels.get(channelFactoryKey);
    if (channel == null) {
      throw new IllegalArgumentException("No GrpcService for the channel factory key");
    }
    return channel.lease();
  }

  /** Shuts down every open channel, including those with leases that are still open. */
  void shutdown() {
    for (SharedChannel channel : new ArrayList<>(openChannels)) {
      channel.shutdown();
    }
    channels.clear();
  }

  /** The channel to one GrpcService, open while it has leases. */
  private final class SharedChannel {
    private final GrpcServiceConfig grpcService;
    @Nullable
    private ManagedChannel channel;
    private int leaseCount;

    SharedChannel(GrpcServiceConfig grpcService) {
      this.grpcService = grpcService;
    }

    ChannelLease lease() {
      if (channel == null) {
        channel = channelCreator.apply(grpcService);
        openChannels.add(this);
      }
      leaseCount++;
      return new Lease(this, channel);
    }

    void release() {
      leaseCount--;
      if (leaseCount == 0 && channel != null) {
        shutdown();
      }
    }

    void shutdown() {
      channel.shutdown();
      channel = null;
      openChannels.remove(this);
    }
  }

  private static final class Lease implements ChannelLease {
    private final SharedChannel sharedChannel;
    private final ManagedChannel channel;
    private boolean closed;

    Lease(SharedChannel sharedChannel, ManagedChannel channel) {
      this.sharedChannel = sharedChannel;
      this.channel = channel;
    }

    @Override
    public Channel channel() {
      return channel;
    }

    @Override
    public void close() {
      if (!closed) {
        closed = true;
        sharedChannel.release();
      }
    }
  }
}
