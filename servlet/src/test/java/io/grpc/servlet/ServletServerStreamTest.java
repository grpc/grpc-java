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

package io.grpc.servlet;

import static com.google.common.truth.Truth.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.Attributes;
import io.grpc.InternalLogId;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.internal.GrpcUtil;
import io.grpc.internal.ServerStreamListener;
import io.grpc.internal.StatsTraceContext;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.servlet.AsyncContext;
import javax.servlet.ServletOutputStream;
import javax.servlet.http.HttpServletResponse;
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

/** Unit tests for {@link ServletServerStream}. */
@RunWith(JUnit4.class)
public class ServletServerStreamTest {
  private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(5);

  @Rule public final MockitoRule mocks = MockitoJUnit.rule();

  @Mock private AsyncContext asyncContext;
  @Mock private HttpServletResponse response;
  @Mock private ServletOutputStream outputStream;
  @Mock private ServerStreamListener listener;
  @Captor private ArgumentCaptor<Supplier<Map<String, String>>> trailerSupplierCaptor;

  private ServletServerStream stream;

  @Before
  public void setUp() throws Exception {
    when(asyncContext.getResponse()).thenReturn(response);
    when(response.getOutputStream()).thenReturn(outputStream);
    stream = new ServletServerStream(
        asyncContext,
        StatsTraceContext.NOOP,
        Integer.MAX_VALUE,
        Attributes.EMPTY,
        "localhost:443",
        InternalLogId.allocate(ServletServerStreamTest.class, null));
    stream.setListener(listener);
  }

  @Test
  public void cancelRacingWithWriteHeaders_stillSendsGrpcHeadersAndTrailers() throws Exception {
    Metadata headers = new Metadata();
    FutureTask<Void> writeHeaders =
        new FutureTask<>(() -> stream.writeHeaders(headers, true), null);
    Thread applicationThread = new Thread(writeHeaders);
    // The Sink synchronizes on itself. Holding its lock lets this thread, acting as a container
    // thread, close the stream after AbstractServerStream.writeHeaders() has marked the headers as
    // sent but before the Sink has written them.
    Object sinkLock = stream.abstractServerStreamSink();
    synchronized (sinkLock) {
      applicationThread.start();
      long deadline = System.nanoTime() + TIMEOUT_NANOS;
      while (applicationThread.getState() != Thread.State.BLOCKED) {
        if (!applicationThread.isAlive() || System.nanoTime() - deadline > 0) {
          throw new AssertionError("Application thread did not block on the Sink's lock");
        }
        Thread.sleep(1);
      }
      // As done by e.g. AsyncListener.onError() after the client reset the stream.
      stream.cancel(Status.CANCELLED);
    }
    // The application's headers are dropped as the stream is already closed.
    writeHeaders.get(TIMEOUT_NANOS, TimeUnit.NANOSECONDS);

    verify(response).setContentType(GrpcUtil.CONTENT_TYPE_GRPC);
    verify(response).setTrailerFields(trailerSupplierCaptor.capture());
    assertThat(trailerSupplierCaptor.getValue().get())
        .containsEntry("grpc-status", String.valueOf(Status.Code.CANCELLED.value()));
  }
}
