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

import android.annotation.SuppressLint;
import android.os.Process;
import io.grpc.ExperimentalApi;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.net.SocketAddress;
import java.util.Arrays;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * {@link ServerInterceptor}s that authorize the callers of a server built by {@link
 * UdsServerBuilder}.
 *
 * <p>Each one decides by the uid that the kernel reported for the connection's peer when it
 * connected. A call whose peer is not allowed fails with {@link Status.Code#PERMISSION_DENIED}. A
 * call that did not arrive on a {@link UdsServerBuilder} server has no such uid and fails with
 * {@link Status.Code#UNAUTHENTICATED}.
 *
 * <p>The check is made on each call, not when a peer connects, and a call to a method the server
 * does not implement is answered {@code UNIMPLEMENTED} without it.
 */
@ExperimentalApi("A stopgap. Not intended to be stabilized")
public final class UdsServerInterceptors {
  private static final Logger logger = Logger.getLogger(UdsServerInterceptors.class.getName());

  /**
   * Allows only callers running under this process's uid: this app, in this Android user or
   * profile, and any app that shares its uid.
   */
  public static ServerInterceptor requireSameUid() {
    return anyOfUids(Process.myUid());
  }

  /**
   * Allows callers running under this process's uid, as {@link #requireSameUid()} does, and also
   * the shell user and root.
   *
   * <p>That is how {@code adb} connects: {@code adb forward} and {@code adb shell} run as the shell
   * user, or as root after {@code adb root}. Anyone with an authorized {@code adb} host connected
   * to the device can therefore call the server, so use this for debugging and testing only.
   */
  // SHELL_UID (2000) and ROOT_UID (0) are inlined by javac. They were only un-@hide'd in API 29
  // (fixed as AID_SHELL/AID_ROOT in AOSP since Android 1.0, and frozen on API 29+ by CDD 3.1 /
  // CTS CtsCurrentApiSignatureTestCases).
  @SuppressLint("InlinedApi")
  public static ServerInterceptor requireSameUidOrAdb() {
    return anyOfUids(Process.myUid(), Process.SHELL_UID, Process.ROOT_UID);
  }

  /** Allows callers running under any of {@code uids}. */
  static ServerInterceptor anyOfUids(int... uids) {
    int[] allowed = uids.clone();
    Arrays.sort(allowed);
    return new UidInterceptor(allowed);
  }

  private static final class UidInterceptor implements ServerInterceptor {
    private final int[] allowedUids; // Sorted.

    UidInterceptor(int[] allowedUids) {
      this.allowedUids = allowedUids;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
      SocketAddress peer = call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR);
      Status status = authorize(peer);
      if (status.isOk()) {
        return next.startCall(call, headers);
      }
      // Plain concatenation rather than {0}-style parameters: Android's logging handler does not
      // substitute them.
      logger.log(
          Level.INFO,
          "Denied " + call.getMethodDescriptor().getFullMethodName() + " from " + peer + ": "
              + status);
      call.close(status, new Metadata());
      return new ServerCall.Listener<ReqT>() {};
    }

    private Status authorize(SocketAddress peer) {
      // TODO(jdcormie): Today the peer's uid reaches us inside its "address", because that is the
      // one transport attribute a custom Socket can fill in through grpc-okhttp. But an address is
      // not an identity. We should add a transport attribute just for the uid, set by a
      // ServerTransportFilter that UdsServerBuilder installs, and read that here instead.
      // grpc-binder's BinderTransport.REMOTE_UID is a model. Do this before exposing peer identity
      // publicly.
      if (!(peer instanceof UdsPeerSocketAddress)) {
        return Status.UNAUTHENTICATED.withDescription("Peer uid is unavailable");
      }
      return Arrays.binarySearch(allowedUids, ((UdsPeerSocketAddress) peer).getUid()) >= 0
          ? Status.OK
          : Status.PERMISSION_DENIED.withDescription("Peer uid is not allowed");
    }

    @Override
    public String toString() {
      return "UdsServerInterceptors.anyOfUids" + Arrays.toString(allowedUids);
    }
  }

  private UdsServerInterceptors() {}
}
