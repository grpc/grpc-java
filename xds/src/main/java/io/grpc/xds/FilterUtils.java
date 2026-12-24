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

import com.github.udpa.udpa.type.v1.TypedStruct;
import com.google.common.collect.ImmutableList;
import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientInterceptors;
import io.grpc.InternalServerInterceptors;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import java.util.List;

/** Shared utilities for xDS HTTP filters. */
final class FilterUtils {
  private FilterUtils() {}

  /** Result of unwrapping a UDPA or xDS {@code TypedStruct} envelope, if present. */
  static final class UnpackedFilterConfig {
    final String typeUrl;
    final Message rawConfig;

    UnpackedFilterConfig(String typeUrl, Message rawConfig) {
      this.typeUrl = typeUrl;
      this.rawConfig = rawConfig;
    }
  }

  /**
   * Unwraps a {@code udpa.type.v1.TypedStruct} or {@code xds.type.v3.TypedStruct} {@link Any} into
   * its inner type URL and {@link com.google.protobuf.Struct} value; returns {@code any} as-is
   * otherwise.
   */
  static UnpackedFilterConfig unpackTypedStruct(Any any) throws InvalidProtocolBufferException {
    String typeUrl = any.getTypeUrl();
    if ("type.googleapis.com/udpa.type.v1.TypedStruct".equals(typeUrl)) {
      TypedStruct typedStruct = any.unpack(TypedStruct.class);
      return new UnpackedFilterConfig(typedStruct.getTypeUrl(), typedStruct.getValue());
    }
    if ("type.googleapis.com/xds.type.v3.TypedStruct".equals(typeUrl)) {
      com.github.xds.type.v3.TypedStruct typedStruct =
          any.unpack(com.github.xds.type.v3.TypedStruct.class);
      return new UnpackedFilterConfig(typedStruct.getTypeUrl(), typedStruct.getValue());
    }
    return new UnpackedFilterConfig(typeUrl, any);
  }

  static final ClientInterceptor NOOP_CLIENT_INTERCEPTOR = new ClientInterceptor() {
    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
        MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
      return next.newCall(method, callOptions);
    }
  };

  static final ServerInterceptor NOOP_SERVER_INTERCEPTOR = new ServerInterceptor() {
    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
      return next.startCall(call, headers);
    }
  };

  /** Combines client interceptors into a single interceptor executing them in list order. */
  static ClientInterceptor combineClientInterceptors(List<ClientInterceptor> interceptors) {
    if (interceptors.isEmpty()) {
      return NOOP_CLIENT_INTERCEPTOR;
    }
    if (interceptors.size() == 1) {
      return interceptors.get(0);
    }
    final ImmutableList<ClientInterceptor> chain = ImmutableList.copyOf(interceptors);
    return new ClientInterceptor() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
          MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
        return ClientInterceptors.interceptForward(next, chain).newCall(method, callOptions);
      }
    };
  }

  /** Combines server interceptors into a single interceptor executing them in list order. */
  static ServerInterceptor combineServerInterceptors(List<ServerInterceptor> interceptors) {
    if (interceptors.isEmpty()) {
      return NOOP_SERVER_INTERCEPTOR;
    }
    if (interceptors.size() == 1) {
      return interceptors.get(0);
    }
    final ImmutableList<ServerInterceptor> chain = ImmutableList.copyOf(interceptors);
    return new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
          ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        for (int i = chain.size() - 1; i >= 0; i--) {
          next = InternalServerInterceptors.interceptCallHandlerCreate(chain.get(i), next);
        }
        return next.startCall(call, headers);
      }
    };
  }
}
