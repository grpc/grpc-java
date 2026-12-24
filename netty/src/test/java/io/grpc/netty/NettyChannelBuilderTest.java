/*
 * Copyright 2015 The gRPC Authors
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

package io.grpc.netty;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import io.grpc.CallOptions;
import io.grpc.ChannelCredentials;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.StaticTestingClassLoader;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.internal.ClientTransportFactory;
import io.grpc.internal.ClientTransportFactory.SwapChannelCredentialsResult;
import io.grpc.netty.NettyTestUtil.TrackingObjectPoolForTest;
import io.grpc.netty.ProtocolNegotiators.PlaintextProtocolNegotiatorClientFactory;
import io.grpc.stub.ClientCalls;
import io.grpc.testing.TestMethodDescriptors;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFactory;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import io.netty.handler.ssl.SslContext;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class NettyChannelBuilderTest {

  private final SslContext noSslContext = null;

  @Test
  public void neverIndexMetadataKeyIsFluentAndAdditive() {
    NettyChannelBuilder builder = NettyChannelBuilder.forTarget("foo");
    Metadata.Key<String> key =
        Metadata.Key.of("X-High-Cardinality", Metadata.ASCII_STRING_MARSHALLER);
    Metadata.Key<String> sameNormalizedKey =
        Metadata.Key.of("x-high-cardinality", Metadata.ASCII_STRING_MARSHALLER);

    assertThat(builder.neverIndexMetadataKey(key)).isSameInstanceAs(builder);
    assertThat(builder.neverIndexMetadataKey(sameNormalizedKey)).isSameInstanceAs(builder);
  }

  @Test
  public void neverIndexMetadataKeyRejectsNull() {
    NettyChannelBuilder builder = NettyChannelBuilder.forTarget("foo");

    NullPointerException exception =
        assertThrows(NullPointerException.class, () -> builder.neverIndexMetadataKey(null));

    assertThat(exception).hasMessageThat().isEqualTo("key");
  }

  @Test
  public void neverIndexMetadataKeysIsFluentAdditiveAndIgnoresDuplicates() {
    NettyChannelBuilder builder = NettyChannelBuilder.forTarget("foo");
    Metadata.Key<String> stringKey =
        Metadata.Key.of("x-high-cardinality", Metadata.ASCII_STRING_MARSHALLER);
    Metadata.Key<String> duplicateStringKey =
        Metadata.Key.of("X-High-Cardinality", Metadata.ASCII_STRING_MARSHALLER);
    Metadata.Key<byte[]> binaryKey =
        Metadata.Key.of("trace-bin", Metadata.BINARY_BYTE_MARSHALLER);

    assertThat(builder.neverIndexMetadataKey(stringKey)).isSameInstanceAs(builder);
    assertThat(builder.neverIndexMetadataKeys(
        Arrays.asList(stringKey, duplicateStringKey, binaryKey)))
        .isSameInstanceAs(builder);
  }

  @Test
  public void neverIndexMetadataKeysRejectsNullCollection() {
    NettyChannelBuilder builder = NettyChannelBuilder.forTarget("foo");

    NullPointerException exception =
        assertThrows(NullPointerException.class, () -> builder.neverIndexMetadataKeys(null));

    assertThat(exception).hasMessageThat().isEqualTo("keys");
  }

  @Test
  public void neverIndexMetadataKeysRejectsNullElementWithoutPartialMutation() throws Exception {
    NettyChannelBuilder builder = NettyChannelBuilder.forTarget("foo");
    Metadata.Key<String> validKey =
        Metadata.Key.of("valid-key", Metadata.ASCII_STRING_MARSHALLER);

    NullPointerException exception = assertThrows(
        NullPointerException.class,
        () -> builder.neverIndexMetadataKeys(
            Arrays.<Metadata.Key<?>>asList(validKey, null)));

    assertThat(exception).hasMessageThat().isEqualTo("key");
    Field field = NettyChannelBuilder.class.getDeclaredField("neverIndexedMetadataKeys");
    field.setAccessible(true);
    assertThat((Set<?>) field.get(builder)).isEmpty();
  }

  private void shutdown(ManagedChannel mc) throws Exception {
    mc.shutdownNow();
    assertTrue(mc.awaitTermination(1, TimeUnit.SECONDS));
  }

  @Test
  public void authorityIsReadable() throws Exception {
    NettyChannelBuilder builder = NettyChannelBuilder.forAddress("original", 1234);

    ManagedChannel b = builder.build();
    try {
      assertEquals("original:1234", b.authority());
    } finally {
      shutdown(b);
    }
  }

  @Test
  public void overrideAuthorityIsReadableForAddress() throws Exception {
    NettyChannelBuilder builder = NettyChannelBuilder.forAddress("original", 1234);
    overrideAuthorityIsReadableHelper(builder, "override:5678");
  }

  @Test
  public void overrideAuthorityIsReadableForTarget() throws Exception {
    NettyChannelBuilder builder = NettyChannelBuilder.forTarget("original:1234");
    overrideAuthorityIsReadableHelper(builder, "override:5678");
  }

  private static SocketAddress getTestSocketAddress() {
    return new InetSocketAddress("1.1.1.1", 80);
  }

  @Test
  public void overrideAuthorityIsReadableForSocketAddress() throws Exception {
    NettyChannelBuilder builder = NettyChannelBuilder.forAddress(
        getTestSocketAddress());
    overrideAuthorityIsReadableHelper(builder, "override:5678");
  }

  private void overrideAuthorityIsReadableHelper(NettyChannelBuilder builder,
      String overrideAuthority) throws Exception {
    builder.overrideAuthority(overrideAuthority);
    ManagedChannel channel = builder.build();
    try {
      assertEquals(overrideAuthority, channel.authority());
    } finally {
      shutdown(channel);
    }
  }

  @Test
  public void failOverrideInvalidAuthority() {
    NettyChannelBuilder builder = new NettyChannelBuilder(getTestSocketAddress());

    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> builder.overrideAuthority("[invalidauthority"));
    assertThat(e).hasMessageThat().isEqualTo("Invalid authority: [invalidauthority");
  }

  @Test
  public void disableCheckAuthorityAllowsInvalidAuthority() {
    NettyChannelBuilder builder = new NettyChannelBuilder(getTestSocketAddress())
        .disableCheckAuthority();

    Object unused = builder.overrideAuthority("[invalidauthority")
        .negotiationType(NegotiationType.PLAINTEXT)
        .buildTransportFactory();
  }

  @Test
  public void enableCheckAuthorityFailOverrideInvalidAuthority() {
    NettyChannelBuilder builder = new NettyChannelBuilder(getTestSocketAddress())
        .disableCheckAuthority()
        .enableCheckAuthority();
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> builder.overrideAuthority("[invalidauthority"));
    assertThat(e).hasMessageThat().isEqualTo("Invalid authority: [invalidauthority");
  }

  @Test
  public void failInvalidAuthority() {
    @SuppressWarnings("AddressSelection") // We actually expect zero addresses!
    InetSocketAddress address = new InetSocketAddress("invalid_authority", 1234);
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> NettyChannelBuilder.forAddress(address));
    assertThat(e).hasMessageThat().isEqualTo("Invalid host or port: invalid_authority 1234");
  }

  @Test
  public void sslContextCanBeNull() {
    NettyChannelBuilder builder = new NettyChannelBuilder(getTestSocketAddress());
    builder.sslContext(null);
  }

  @Test
  public void failIfSslContextIsNotClient() {
    SslContext sslContext = mock(SslContext.class);
    NettyChannelBuilder builder = new NettyChannelBuilder(getTestSocketAddress());

    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> builder.sslContext(sslContext));
    assertThat(e).hasMessageThat()
        .isEqualTo("Server SSL context can not be used for client channel");
  }

  @Test
  public void failNegotiationTypeWithChannelCredentials_target() {
    NettyChannelBuilder builder = NettyChannelBuilder.forTarget(
        "fakeTarget", InsecureChannelCredentials.create());

    IllegalStateException e = assertThrows(IllegalStateException.class,
        () -> builder.negotiationType(NegotiationType.TLS));
    assertThat(e).hasMessageThat()
        .isEqualTo("Cannot change security when using ChannelCredentials");
  }

  @Test
  public void failNegotiationTypeWithChannelCredentials_socketAddress() {
    NettyChannelBuilder builder = NettyChannelBuilder.forAddress(
        getTestSocketAddress(), InsecureChannelCredentials.create());

    IllegalStateException e = assertThrows(IllegalStateException.class,
        () -> builder.negotiationType(NegotiationType.TLS));
    assertThat(e).hasMessageThat()
        .isEqualTo("Cannot change security when using ChannelCredentials");
  }

  @Test
  public void createProtocolNegotiatorByType_plaintext() {
    ProtocolNegotiator negotiator = NettyChannelBuilder.createProtocolNegotiatorByType(
        NegotiationType.PLAINTEXT,
        noSslContext, null);
    // just check that the classes are the same, and that negotiator is not null.
    assertTrue(negotiator instanceof ProtocolNegotiators.PlaintextProtocolNegotiator);
    negotiator.close();
  }

  @Test
  public void createProtocolNegotiatorByType_plaintextUpgrade() {
    ProtocolNegotiator negotiator = NettyChannelBuilder.createProtocolNegotiatorByType(
        NegotiationType.PLAINTEXT_UPGRADE,
        noSslContext, null);
    // just check that the classes are the same, and that negotiator is not null.
    assertTrue(negotiator instanceof ProtocolNegotiators.PlaintextUpgradeProtocolNegotiator);
    negotiator.close();
  }

  @Test
  public void createProtocolNegotiatorByType_tlsWithNoContext() {
    assertThrows(NullPointerException.class,
        () -> NettyChannelBuilder.createProtocolNegotiatorByType(
            NegotiationType.TLS, noSslContext, null));
  }

  @Test
  public void createProtocolNegotiatorByType_tlsWithExecutor() throws Exception {
    TrackingObjectPoolForTest executorPool = new TrackingObjectPoolForTest();
    assertEquals(false, executorPool.isInUse());
    SslContext localSslContext = GrpcSslContexts.forClient().build();
    ProtocolNegotiator negotiator = NettyChannelBuilder.createProtocolNegotiatorByType(
        NegotiationType.TLS,
        localSslContext, executorPool);
    assertEquals(true, executorPool.isInUse());
    assertNotNull(negotiator);
    negotiator.close();
    assertEquals(false, executorPool.isInUse());
  }

  @Test
  public void createProtocolNegotiatorByType_tlsWithClientContext() throws SSLException {
    ProtocolNegotiators.HostPort hostPort = ProtocolNegotiators.parseAuthority("authority:1234");

    assertEquals("authority", hostPort.host);
    assertEquals(1234, hostPort.port);
  }

  @Test
  public void createProtocolNegotiatorByType_tlsWithAuthorityFallback() throws SSLException {
    ProtocolNegotiators.HostPort hostPort = ProtocolNegotiators.parseAuthority("bad_authority");

    assertEquals("bad_authority", hostPort.host);
    assertEquals(-1, hostPort.port);
  }

  @Test
  public void negativeKeepAliveTime() {
    NettyChannelBuilder builder = NettyChannelBuilder.forTarget("fakeTarget");

    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> builder.keepAliveTime(-1L, TimeUnit.HOURS));
    assertThat(e).hasMessageThat().isEqualTo("keepalive time must be positive");
  }

  @Test
  public void negativeKeepAliveTimeout() {
    NettyChannelBuilder builder = NettyChannelBuilder.forTarget("fakeTarget");

    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> builder.keepAliveTimeout(-1L, TimeUnit.HOURS));
    assertThat(e).hasMessageThat().isEqualTo("keepalive timeout must be positive");
  }

  @Test
  public void assertEventLoopAndChannelType_onlyGroupProvided() {
    NettyChannelBuilder builder = NettyChannelBuilder.forTarget("fakeTarget");
    builder.eventLoopGroup(mock(EventLoopGroup.class));

    IllegalStateException e = assertThrows(IllegalStateException.class,
        builder::assertEventLoopAndChannelType);
    assertThat(e).hasMessageThat()
        .isEqualTo("Both EventLoopGroup and ChannelType should be provided or neither should be");
  }

  @Test
  public void assertEventLoopAndChannelType_onlyTypeProvided() {
    NettyChannelBuilder builder = NettyChannelBuilder.forTarget("fakeTarget");
    builder.channelType(LocalChannel.class, LocalAddress.class);

    IllegalStateException e = assertThrows(IllegalStateException.class,
        builder::assertEventLoopAndChannelType);
    assertThat(e).hasMessageThat()
        .isEqualTo("Both EventLoopGroup and ChannelType should be provided or neither should be");
  }

  @Test
  public void assertEventLoopAndChannelType_onlyFactoryProvided() {
    NettyChannelBuilder builder = NettyChannelBuilder.forTarget("fakeTarget");
    builder.channelFactory(new ChannelFactory<Channel>() {
      @Override
      public Channel newChannel() {
        return null;
      }
    });

    IllegalStateException e = assertThrows(IllegalStateException.class,
        builder::assertEventLoopAndChannelType);
    assertThat(e).hasMessageThat()
        .isEqualTo("Both EventLoopGroup and ChannelType should be provided or neither should be");
  }

  @Test
  public void assertEventLoopAndChannelType_usingDefault() {
    NettyChannelBuilder builder = NettyChannelBuilder.forTarget("fakeTarget");

    builder.assertEventLoopAndChannelType();
  }

  @Test
  public void assertEventLoopAndChannelType_bothProvided() {
    NettyChannelBuilder builder = NettyChannelBuilder.forTarget("fakeTarget");
    builder.eventLoopGroup(mock(EventLoopGroup.class));
    builder.channelType(LocalChannel.class, LocalAddress.class);

    builder.assertEventLoopAndChannelType();
  }

  @Test
  public void useNioTransport_shouldNotFallBack() {
    NettyChannelBuilder builder = NettyChannelBuilder.forTarget("fakeTarget");
    InternalNettyChannelBuilder.useNioTransport(builder);

    builder.assertEventLoopAndChannelType();
  }

  @Test
  public void explicitTransport_doesNotCheckEpoll() throws Exception {
    Set<String> requestedEpollClasses = ConcurrentHashMap.newKeySet();
    ClassLoader recordingLoader = new ClassLoader(getClass().getClassLoader()) {
      @Override
      protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (name.startsWith("io.netty.channel.epoll.")) {
          requestedEpollClasses.add(name);
        }
        return super.loadClass(name, resolve);
      }
    };
    // Classes defined by this loader look up the classes they use through recordingLoader
    ClassLoader classLoader = new StaticTestingClassLoader(
        recordingLoader, Pattern.compile("io\\.grpc\\.netty\\.[^.]+"));
    Class<?> callable = classLoader.loadClass(ExplicitTransportCall.class.getName());
    ((Callable<?>) callable.getDeclaredConstructor().newInstance()).call();

    // TcpMetrics still refers to epoll classes that do not load the native library, so an empty set
    // would mean the recorder saw nothing
    assertThat(requestedEpollClasses).isNotEmpty();
    // Epoll's static initializer loads its native library
    assertThat(requestedEpollClasses).doesNotContain("io.netty.channel.epoll.Epoll");
  }

  // UsedReflectively
  public static final class ExplicitTransportCall implements Callable<Void> {
    @Override
    public Void call() throws Exception {
      EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
      LocalAddress address = new LocalAddress("explicitTransport_doesNotCheckEpoll");
      Server server = NettyServerBuilder.forAddress(address)
          .channelType(LocalServerChannel.class)
          .bossEventLoopGroup(group)
          .workerEventLoopGroup(group)
          .build()
          .start();
      ManagedChannel channel = NettyChannelBuilder.forAddress(address)
          .channelType(LocalChannel.class, LocalAddress.class)
          .eventLoopGroup(group)
          .usePlaintext()
          .build();
      try {
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
            () -> ClientCalls.blockingUnaryCall(
                channel, TestMethodDescriptors.voidMethod(), CallOptions.DEFAULT, null));
        assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNIMPLEMENTED);
      } finally {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
      }
      return null;
    }
  }

  @Test
  public void transportFactorySupportsNettyChannelCreds() {
    NettyChannelBuilder builder = NettyChannelBuilder.forTarget("foo");
    ClientTransportFactory transportFactory = builder.buildTransportFactory();

    SwapChannelCredentialsResult result = transportFactory.swapChannelCredentials(
        mock(ChannelCredentials.class));
    assertThat(result).isNull();

    result = transportFactory.swapChannelCredentials(
        NettyChannelCredentials.create(new PlaintextProtocolNegotiatorClientFactory()));
    assertThat(result).isNotNull();
  }
}
