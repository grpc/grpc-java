/*
 * Copyright 2016 The gRPC Authors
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

import com.google.errorprone.annotations.CanIgnoreReturnValue;
import io.grpc.Attributes;
import io.grpc.Status;
import io.grpc.internal.DisconnectError;
import io.grpc.internal.ManagedClientTransport;
import io.grpc.internal.SimpleDisconnectError;
import io.netty.handler.codec.http2.StreamBufferingEncoder.Http2ChannelClosedException;
import java.nio.channels.ClosedChannelException;

/** Maintainer of transport lifecycle status. */
final class ClientTransportLifecycleManager {
  private final ManagedClientTransport.Listener listener;
  private boolean transportReady;
  private boolean transportShutdown;
  private boolean transportInUse;
  /** null iff !transportShutdown. */
  private Status shutdownStatus;
  /** The DisconnectError that produced shutdownStatus. Valid iff shutdownStatus != null. */
  private DisconnectError shutdownDisconnectError;
  /** null iff !transportShutdown. */
  private boolean transportTerminated;

  public ClientTransportLifecycleManager(ManagedClientTransport.Listener listener) {
    this.listener = listener;
  }

  public Attributes filterAttributes(Attributes attributes) {
    if (transportReady || transportShutdown) {
      return attributes;
    }
    return listener.filterTransport(attributes);
  }

  public void notifyReady() {
    if (transportReady || transportShutdown) {
      return;
    }
    transportReady = true;
    listener.transportReady();
  }

  /**
   * Marks transport as shutdown, but does not set the error status. This must eventually be
   * followed by a call to notifyShutdown.
   */
  public void notifyGracefulShutdown(Status s, DisconnectError disconnectError) {
    if (transportShutdown) {
      return;
    }
    transportShutdown = true;
    listener.transportShutdown(s, disconnectError);
  }

  /** Returns {@code true} if was the first shutdown. */
  @CanIgnoreReturnValue
  public boolean notifyShutdown(Status s, DisconnectError disconnectError) {
    notifyGracefulShutdown(s, disconnectError);
    if (shutdownStatus != null) {
      // A self-initiated shutdown (e.g. parent channel/subchannel shutdown) only reflects the
      // caller's intent, not the actual reason the transport went away. If the transport then
      // dies for a real, independent reason (network reset, socket error, GOAWAY, etc.), surface
      // that reason instead so open RPCs don't fail with a misleading "shutdown invoked" status.
      // A later status is only treated as the "real" reason when it carries an actual diagnostic
      // cause: statuses without one (e.g. "Transport closed for unknown reason", or routine
      // closure artifacts like ClosedChannelException/Http2ChannelClosedException) are themselves
      // just side effects of the shutdown completing, not independent evidence of a failure.
      boolean wasSelfInitiated =
          shutdownDisconnectError == SimpleDisconnectError.SUBCHANNEL_SHUTDOWN;
      boolean hasDiagnosticCause = s.getCause() != null
          && !(s.getCause() instanceof ClosedChannelException)
          && !(s.getCause() instanceof Http2ChannelClosedException);
      if (wasSelfInitiated
          && disconnectError != SimpleDisconnectError.SUBCHANNEL_SHUTDOWN
          && hasDiagnosticCause) {
        shutdownStatus = s;
        shutdownDisconnectError = disconnectError;
      }
      return false;
    }
    shutdownStatus = s;
    shutdownDisconnectError = disconnectError;
    return true;
  }

  public void notifyInUse(boolean inUse) {
    if (inUse == transportInUse) {
      return;
    }
    transportInUse = inUse;
    listener.transportInUse(inUse);
  }

  public void notifyTerminated(Status s, DisconnectError disconnectError) {
    if (transportTerminated) {
      return;
    }
    transportTerminated = true;
    notifyShutdown(s, disconnectError);
    listener.transportTerminated();
  }

  public Status getShutdownStatus() {
    return shutdownStatus;
  }

}
