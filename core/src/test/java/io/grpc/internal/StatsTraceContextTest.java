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

package io.grpc.internal;

import static com.google.common.truth.Truth.assertThat;

import io.grpc.Attributes;
import io.grpc.ClientStreamTracer;
import io.grpc.Context;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerStreamTracer;
import io.grpc.Status;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Unit tests for {@link StatsTraceContext}, in particular that an exception thrown by a
 * user-implemented {@link io.grpc.StreamTracer} method never propagates out of {@link
 * StatsTraceContext}, which previously could hang the RPC (see
 * https://github.com/grpc/grpc-java/issues/7373).
 */
@RunWith(JUnit4.class)
public class StatsTraceContextTest {
  private static final class ThrowingClientStreamTracer extends ClientStreamTracer {
    @Override
    public void streamCreated(Attributes transportAttrs, Metadata headers) {
      throw new RuntimeException("boom: streamCreated");
    }

    @Override
    public void outboundHeaders() {
      throw new RuntimeException("boom: outboundHeaders");
    }

    @Override
    public void inboundHeaders(Metadata headers) {
      throw new RuntimeException("boom: inboundHeaders");
    }

    @Override
    public void inboundTrailers(Metadata trailers) {
      throw new RuntimeException("boom: inboundTrailers");
    }

    @Override
    public void streamClosed(Status status) {
      throw new RuntimeException("boom: streamClosed");
    }
  }

  private static final class ThrowingServerStreamTracer extends ServerStreamTracer {
    @Override
    public Context filterContext(Context context) {
      throw new RuntimeException("boom: filterContext");
    }

    @Override
    public void serverCallStarted(ServerCallInfo<?, ?> callInfo) {
      throw new RuntimeException("boom: serverCallStarted");
    }

    @Override
    public void streamClosed(Status status) {
      throw new RuntimeException("boom: streamClosed");
    }
  }

  @Test
  public void clientMethods_tracerExceptionDoesNotPropagate() {
    ClientStreamTracer tracer = new ThrowingClientStreamTracer();
    StatsTraceContext ctx = StatsTraceContext.newClientContext(
        new ClientStreamTracer[] {tracer}, Attributes.EMPTY, new Metadata());

    // None of these should throw, even though the tracer throws from every method.
    ctx.clientOutboundHeaders();
    ctx.clientInboundHeaders(new Metadata());
    ctx.clientInboundTrailers(new Metadata());
    ctx.streamClosed(Status.OK);
  }

  @Test
  public void serverMethods_tracerExceptionDoesNotPropagate() {
    ServerStreamTracer.Factory factory = new ServerStreamTracer.Factory() {
      @Override
      public ServerStreamTracer newServerStreamTracer(String fullMethodName, Metadata headers) {
        return new ThrowingServerStreamTracer();
      }
    };
    StatsTraceContext ctx = StatsTraceContext.newServerContext(
        Collections.singletonList(factory), "service/method", new Metadata());

    Context context = Context.ROOT;
    // filterContext should fall back to returning the input context unchanged, not throw.
    assertThat(ctx.serverFilterContext(context)).isSameInstanceAs(context);
    ctx.serverCallStarted(new ServerStreamTracer.ServerCallInfo<Object, Object>() {
      @Override
      public MethodDescriptor<Object, Object> getMethodDescriptor() {
        return null;
      }

      @Override
      public Attributes getAttributes() {
        return Attributes.EMPTY;
      }

      @Override
      public String getAuthority() {
        return null;
      }
    });
    ctx.streamClosed(Status.OK);
  }

  @Test
  public void commonMethods_tracerExceptionDoesNotPropagate() {
    AtomicInteger callCount = new AtomicInteger();
    ClientStreamTracer tracer = new ClientStreamTracer() {
      @Override
      public void outboundMessage(int seqNo) {
        callCount.incrementAndGet();
        throw new RuntimeException("boom: outboundMessage");
      }

      @Override
      public void inboundMessage(int seqNo) {
        callCount.incrementAndGet();
        throw new RuntimeException("boom: inboundMessage");
      }

      @Override
      public void outboundMessageSent(int seqNo, long wireSize, long uncompressedSize) {
        callCount.incrementAndGet();
        throw new RuntimeException("boom: outboundMessageSent");
      }

      @Override
      public void inboundMessageRead(int seqNo, long wireSize, long uncompressedSize) {
        callCount.incrementAndGet();
        throw new RuntimeException("boom: inboundMessageRead");
      }

      @Override
      public void outboundUncompressedSize(long bytes) {
        callCount.incrementAndGet();
        throw new RuntimeException("boom: outboundUncompressedSize");
      }

      @Override
      public void outboundWireSize(long bytes) {
        callCount.incrementAndGet();
        throw new RuntimeException("boom: outboundWireSize");
      }

      @Override
      public void inboundUncompressedSize(long bytes) {
        callCount.incrementAndGet();
        throw new RuntimeException("boom: inboundUncompressedSize");
      }

      @Override
      public void inboundWireSize(long bytes) {
        callCount.incrementAndGet();
        throw new RuntimeException("boom: inboundWireSize");
      }
    };
    StatsTraceContext ctx = StatsTraceContext.newClientContext(
        new ClientStreamTracer[] {tracer}, Attributes.EMPTY, new Metadata());

    ctx.outboundMessage(0);
    ctx.inboundMessage(0);
    ctx.outboundMessageSent(0, 10, 10);
    ctx.inboundMessageRead(0, 10, 10);
    ctx.outboundUncompressedSize(10);
    ctx.outboundWireSize(10);
    ctx.inboundUncompressedSize(10);
    ctx.inboundWireSize(10);

    assertThat(callCount.get()).isEqualTo(8);
  }
}
