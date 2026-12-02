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

package io.grpc.android;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

import android.net.LocalSocketAddress.Namespace;
import io.grpc.ExperimentalApi;
import io.grpc.InsecureServerCredentials;
import io.grpc.ServerBuilder;
import io.grpc.ServerCredentials;
import java.lang.reflect.InvocationTargetException;
import java.net.SocketAddress;
import javax.annotation.Nullable;
import javax.net.ServerSocketFactory;

/**
 * Builds a gRPC server that listens on an Android Unix domain socket, the counterpart of {@link
 * UdsChannelBuilder}.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * Server server = UdsServerBuilder.forPath("my.app.service", Namespace.ABSTRACT)
 *     .addService(new MyServiceImpl())
 *     .build()
 *     .start();
 * }</pre>
 *
 * <p>Currently requires {@code grpc-okhttp} at runtime. Only plaintext is supported ({@link
 * io.grpc.ServerCall#getSecurityLevel()} is {@link io.grpc.SecurityLevel#NONE}). Only {@link
 * Namespace#ABSTRACT} is supported. Once started, {@link io.grpc.Server#getPort()} returns
 * {@code -1}, and {@link io.grpc.Server#getListenSockets()} and {@link
 * io.grpc.Grpc#TRANSPORT_ATTR_LOCAL_ADDR} report the bound {@link SocketAddress}.
 *
 * <h2>Security</h2>
 *
 * <p>Like any gRPC server, a UDS server does not itself decide who may call it. The address it
 * listens on decides who can <em>reach</em> it, and application code (interceptors and services)
 * decides what each caller may <em>do</em>.
 *
 * <p>Always install one of the {@link UdsServerInterceptors}, either on the whole server or on
 * individual services:
 *
 * <pre>{@code
 * Server server = UdsServerBuilder.forPath("my.app.service", Namespace.ABSTRACT)
 *     .addService(new MyServiceImpl())
 *     .intercept(UdsServerInterceptors.requireSameUid())
 *     .build()
 *     .start();
 * }</pre>
 *
 * <p>Without one, the only protection is who Android allows to connect, which is hard for an
 * application to know.
 *
 * <p>Who can connect to an abstract name is decided by the device's SELinux policy, not by this
 * class and not by file permissions. Android's <a
 * href="https://source.android.com/docs/security/app-sandbox">application sandbox</a> normally
 * keeps out apps running under a different uid, but the exceptions vary by Android version and
 * kind of app, so do not treat it as authorization. Anyone with an authorized {@code adb} host
 * connected to the device can also connect, using {@code adb forward} or, under a debuggable
 * app's own uid, {@code adb shell run-as}.
 *
 * <p>Do not rely on a secret abstract name for access control either: who can list bound abstract
 * names varies by Android version and kind of process, {@code adb} can list them, and a hardcoded
 * name is visible in the APK.
 *
 * <p>Like a TCP port, nothing reserves an abstract name: another app can bind it first. A client
 * cannot tell, because {@link UdsChannelBuilder} does not authenticate the server either.
 *
 * <h2>Lifecycle</h2>
 *
 * <p>An abstract name needs no cleanup, and {@code Server.start()} fails if the name is already in
 * use.
 */
@ExperimentalApi("A stopgap. Not intended to be stabilized")
public final class UdsServerBuilder {
  @Nullable
  @SuppressWarnings("rawtypes")
  private static final Class<? extends ServerBuilder> OKHTTP_SERVER_BUILDER_CLASS = findOkHttp();

  @SuppressWarnings("rawtypes")
  private static Class<? extends ServerBuilder> findOkHttp() {
    try {
      return Class.forName("io.grpc.okhttp.OkHttpServerBuilder").asSubclass(ServerBuilder.class);
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  /**
   * Returns a server builder that will listen on the UDS endpoint specified by {@code path}.
   *
   * <p>Linux limits {@code sun_path} to 107 UTF-8 bytes; longer names make {@code Server.start()}
   * fail with {@link java.io.IOException}.
   *
   * @param path abstract socket name to listen on, without the leading NUL byte
   * @param namespace the namespace {@code path} belongs to; only {@link Namespace#ABSTRACT} is
   *     supported
   * @throws IllegalArgumentException if {@code namespace} is not {@link Namespace#ABSTRACT}
   * @throws UnsupportedOperationException if {@code grpc-okhttp} is not available at runtime
   */
  public static ServerBuilder<?> forPath(String path, Namespace namespace) {
    checkNotNull(path, "path");
    checkNotNull(namespace, "namespace");
    checkArgument(
        namespace == Namespace.ABSTRACT, "Only Namespace.ABSTRACT is supported, not %s", namespace);
    return forAddress(UdsSocketAddress.forAbstractName(path));
  }

  private static ServerBuilder<?> forAddress(UdsSocketAddress address) {
    if (OKHTTP_SERVER_BUILDER_CLASS == null) {
      throw new UnsupportedOperationException("OkHttpServerBuilder not found on the classpath");
    }
    try {
      // TLS is unsupported because Conscrypt assumes the platform Socket implementation to improve
      // performance by using the file descriptor directly.
      Object o = OKHTTP_SERVER_BUILDER_CLASS
          .getMethod("forPort", SocketAddress.class, ServerCredentials.class)
          .invoke(null, address, InsecureServerCredentials.create());
      ServerBuilder<?> builder = OKHTTP_SERVER_BUILDER_CLASS.cast(o);
      OKHTTP_SERVER_BUILDER_CLASS
          .getMethod("socketFactory", ServerSocketFactory.class)
          .invoke(builder, UdsServerSocketFactory.create());
      return builder;
    } catch (IllegalAccessException | NoSuchMethodException e) {
      throw new UnsupportedOperationException("Failed to create OkHttpServerBuilder", e);
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException) {
        throw (RuntimeException) cause;
      }
      if (cause instanceof Error) {
        throw (Error) cause;
      }
      throw new AssertionError(e);
    }
  }

  private UdsServerBuilder() {}
}
