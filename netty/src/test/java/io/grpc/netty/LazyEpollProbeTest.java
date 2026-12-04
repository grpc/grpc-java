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

package io.grpc.netty;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.base.Splitter;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Verifies that the epoll availability probe is not run eagerly. */
@RunWith(JUnit4.class)
public class LazyEpollProbeTest {

  @Test
  public void loadingUtils_doesNotProbeEpoll() throws Exception {
    try (RecordingClassLoader loader = new RecordingClassLoader()) {
      Class.forName("io.grpc.netty.Utils", true, loader);

      assertThat(loader.epollLoads).isEmpty();
    }
  }

  @Test
  public void loadingNettyChannelBuilder_doesNotProbeEpoll() throws Exception {
    try (RecordingClassLoader loader = new RecordingClassLoader()) {
      Class.forName("io.grpc.netty.NettyChannelBuilder", true, loader);

      assertThat(loader.epollLoads).isEmpty();
    }
  }

  @Test
  public void loadingNettyServerBuilder_doesNotProbeEpoll() throws Exception {
    try (RecordingClassLoader loader = new RecordingClassLoader()) {
      Class.forName("io.grpc.netty.NettyServerBuilder", true, loader);

      assertThat(loader.epollLoads).isEmpty();
    }
  }

  @Test
  public void loadingTcpMetrics_doesNotProbeEpoll() throws Exception {
    try (RecordingClassLoader loader = new RecordingClassLoader()) {
      Class.forName("io.grpc.netty.TcpMetrics", true, loader);

      assertThat(loader.epollLoads).isEmpty();
    }
  }

  @Test
  public void tcpMetricsWithNioChannel_doesNotProbeEpoll() throws Exception {
    try (RecordingClassLoader loader = new RecordingClassLoader()) {
      Class<?> metricsClass = Class.forName("io.grpc.netty.TcpMetrics", true, loader);
      Class<?> recorderClass = Class.forName("io.grpc.MetricRecorder", true, loader);
      Object recorder =
          Proxy.newProxyInstance(
              loader,
              new Class<?>[] {recorderClass},
              (proxy, method, args) -> {
                Class<?> returnType = method.getReturnType();
                if (returnType == boolean.class) {
                  return false;
                } else if (returnType == int.class) {
                  return 0;
                } else if (returnType == long.class) {
                  return 0L;
                } else if (returnType == double.class) {
                  return 0D;
                }
                return null;
              });
      Constructor<?> metricsConstructor = metricsClass.getDeclaredConstructor(recorderClass);
      metricsConstructor.setAccessible(true);
      Object metrics = metricsConstructor.newInstance(recorder);
      Class<?> channelClass = Class.forName("io.netty.channel.Channel", true, loader);
      Object channel =
          Class.forName("io.netty.channel.embedded.EmbeddedChannel", true, loader)
              .getConstructor()
              .newInstance();

      Method channelActive = metricsClass.getDeclaredMethod("channelActive", channelClass);
      channelActive.setAccessible(true);
      channelActive.invoke(metrics, channel);
      Method channelInactive = metricsClass.getDeclaredMethod("channelInactive", channelClass);
      channelInactive.setAccessible(true);
      channelInactive.invoke(metrics, channel);

      assertThat(loader.epollLoads).isEmpty();
    }
  }

  @Test
  public void explicitNioChannelBuilder_doesNotProbeEpoll() throws Exception {
    try (RecordingClassLoader loader = new RecordingClassLoader()) {
      Class<?> builderClass = Class.forName("io.grpc.netty.NettyChannelBuilder", true, loader);
      Object builder =
          builderClass.getMethod("forAddress", String.class, int.class)
              .invoke(null, "localhost", 443);

      Class<?> eventLoopGroupClass = Class.forName("io.netty.channel.EventLoopGroup", true, loader);
      Object eventLoopGroup =
          Class.forName("io.netty.channel.nio.NioEventLoopGroup", true, loader)
              .getConstructor(int.class)
              .newInstance(1);
      builderClass.getMethod("eventLoopGroup", eventLoopGroupClass)
          .invoke(builder, eventLoopGroup);
      builderClass.getMethod("channelType", Class.class)
          .invoke(builder, Class.forName("io.netty.channel.socket.nio.NioSocketChannel", true,
              loader));

      Method buildTransportFactory = builderClass.getDeclaredMethod("buildTransportFactory");
      buildTransportFactory.setAccessible(true);
      Object transportFactory = buildTransportFactory.invoke(builder);
      try {
        assertThat(loader.epollLoads).isEmpty();
      } finally {
        Method close = transportFactory.getClass().getMethod("close");
        close.setAccessible(true);
        close.invoke(transportFactory);
        shutdownGracefully(eventLoopGroup);
      }
    }
  }

  @Test
  public void explicitNioServerBuilder_doesNotProbeEpoll() throws Exception {
    try (RecordingClassLoader loader = new RecordingClassLoader()) {
      Class<?> builderClass = Class.forName("io.grpc.netty.NettyServerBuilder", true, loader);
      Object builder = builderClass.getMethod("forPort", int.class).invoke(null, 8080);

      Class<?> eventLoopGroupClass = Class.forName("io.netty.channel.EventLoopGroup", true, loader);
      Class<?> nioEventLoopGroupClass =
          Class.forName("io.netty.channel.nio.NioEventLoopGroup", true, loader);
      Object bossGroup = nioEventLoopGroupClass.getConstructor(int.class).newInstance(1);
      Object workerGroup = nioEventLoopGroupClass.getConstructor(int.class).newInstance(1);
      builderClass.getMethod("bossEventLoopGroup", eventLoopGroupClass).invoke(builder, bossGroup);
      builderClass.getMethod("workerEventLoopGroup", eventLoopGroupClass)
          .invoke(builder, workerGroup);
      builderClass.getMethod("channelType", Class.class)
          .invoke(builder,
              Class.forName("io.netty.channel.socket.nio.NioServerSocketChannel", true, loader));

      Method buildTransportServers =
          builderClass.getDeclaredMethod("buildTransportServers", List.class,
              Class.forName("io.grpc.MetricRecorder", true, loader));
      buildTransportServers.setAccessible(true);
      buildTransportServers.invoke(builder, Collections.emptyList(), null);
      try {
        assertThat(loader.epollLoads).isEmpty();
      } finally {
        shutdownGracefully(bossGroup);
        shutdownGracefully(workerGroup);
      }
    }
  }

  private static void shutdownGracefully(Object eventLoopGroup) throws Exception {
    eventLoopGroup.getClass().getMethod("shutdownGracefully").invoke(eventLoopGroup);
  }

  private static final class RecordingClassLoader extends URLClassLoader {
    final List<String> epollLoads = new ArrayList<>();

    RecordingClassLoader() throws Exception {
      // Use the JDK-only parent so application classes are loaded by this loader instead of
      // being delegated to the test runtime's class loader.
      super(classpath(), ClassLoader.getSystemClassLoader().getParent());
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (name.startsWith("io.netty.channel.epoll.")) {
        epollLoads.add(name);
      }
      return super.loadClass(name, resolve);
    }

    private static URL[] classpath() throws Exception {
      List<String> entries =
          Splitter.on(File.pathSeparatorChar)
              .splitToList(System.getProperty("java.class.path"));
      URL[] urls = new URL[entries.size()];
      for (int i = 0; i < entries.size(); i++) {
        urls[i] = new File(entries.get(i)).toURI().toURL();
      }
      return urls;
    }
  }
}