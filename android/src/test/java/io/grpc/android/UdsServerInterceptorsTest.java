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

import static com.google.common.truth.Truth.assertThat;

import android.os.Process;
import io.grpc.Attributes;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.NoopServerCall;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.Status.Code;
import io.grpc.StringMarshaller;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import javax.annotation.Nullable;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowProcess;

/** Unit tests for {@link UdsServerInterceptors}. */
@RunWith(RobolectricTestRunner.class)
public final class UdsServerInterceptorsTest {
  private static final int MY_UID = 10123;
  private static final int OTHER_UID = 10999;

  private static final MethodDescriptor<String, String> METHOD =
      MethodDescriptor.<String, String>newBuilder()
          .setType(MethodDescriptor.MethodType.UNARY)
          .setFullMethodName("test.Service/Method")
          .setRequestMarshaller(StringMarshaller.INSTANCE)
          .setResponseMarshaller(StringMarshaller.INSTANCE)
          .build();

  private final RecordingHandler handler = new RecordingHandler();

  @Before
  public void setUp() {
    ShadowProcess.setUid(MY_UID);
  }

  @Test
  public void requireSameUid_peerHasOwnUid_callReachesHandler() {
    RecordingCall call = callFromUid(MY_UID);

    UdsServerInterceptors.requireSameUid().interceptCall(call, new Metadata(), handler);

    assertThat(handler.startedCall).isSameInstanceAs(call);
    assertThat(call.closedWith).isNull();
  }

  @Test
  public void requireSameUid_peerHasOtherUid_closesWithPermissionDenied() {
    RecordingCall call = callFromUid(OTHER_UID);

    UdsServerInterceptors.requireSameUid().interceptCall(call, new Metadata(), handler);

    assertThat(handler.startedCall).isNull();
    assertThat(call.closedWith.getCode()).isEqualTo(Code.PERMISSION_DENIED);
  }

  @Test
  public void requireSameUid_peerIsShell_closesWithPermissionDenied() {
    RecordingCall call = callFromUid(Process.SHELL_UID);

    UdsServerInterceptors.requireSameUid().interceptCall(call, new Metadata(), handler);

    assertThat(handler.startedCall).isNull();
    assertThat(call.closedWith.getCode()).isEqualTo(Code.PERMISSION_DENIED);
  }

  @Test
  public void requireSameUidOrAdb_admitsOwnUidShellAndRoot() {
    ServerInterceptor interceptor = UdsServerInterceptors.requireSameUidOrAdb();

    for (int uid : new int[] {MY_UID, Process.SHELL_UID, Process.ROOT_UID}) {
      RecordingCall call = callFromUid(uid);
      RecordingHandler handler = new RecordingHandler();

      interceptor.interceptCall(call, new Metadata(), handler);

      assertThat(handler.startedCall).isSameInstanceAs(call);
      assertThat(call.closedWith).isNull();
    }
  }

  @Test
  public void requireSameUidOrAdb_peerHasOtherUid_closesWithPermissionDenied() {
    RecordingCall call = callFromUid(OTHER_UID);

    UdsServerInterceptors.requireSameUidOrAdb().interceptCall(call, new Metadata(), handler);

    assertThat(handler.startedCall).isNull();
    assertThat(call.closedWith.getCode()).isEqualTo(Code.PERMISSION_DENIED);
  }

  @Test
  public void noRemoteAddress_closesWithUnauthenticated() {
    RecordingCall call = new RecordingCall(Attributes.EMPTY);

    UdsServerInterceptors.requireSameUid().interceptCall(call, new Metadata(), handler);

    assertThat(handler.startedCall).isNull();
    assertThat(call.closedWith.getCode()).isEqualTo(Code.UNAUTHENTICATED);
  }

  @Test
  public void remoteAddressOfAnotherTransport_closesWithUnauthenticated() {
    RecordingCall call = new RecordingCall(attributesFor(new InetSocketAddress("127.0.0.1", 80)));

    UdsServerInterceptors.requireSameUid().interceptCall(call, new Metadata(), handler);

    assertThat(handler.startedCall).isNull();
    assertThat(call.closedWith.getCode()).isEqualTo(Code.UNAUTHENTICATED);
  }

  @Test
  public void anyOfUids_ignoresLaterChangesToTheArray() {
    int[] uids = {OTHER_UID};
    ServerInterceptor interceptor = UdsServerInterceptors.anyOfUids(uids);
    uids[0] = MY_UID;
    RecordingCall call = callFromUid(MY_UID);

    interceptor.interceptCall(call, new Metadata(), handler);

    assertThat(handler.startedCall).isNull();
    assertThat(call.closedWith.getCode()).isEqualTo(Code.PERMISSION_DENIED);
  }

  private static RecordingCall callFromUid(int uid) {
    return new RecordingCall(attributesFor(new UdsPeerSocketAddress(uid, uid, 4242)));
  }

  private static Attributes attributesFor(SocketAddress remoteAddress) {
    return Attributes.newBuilder().set(Grpc.TRANSPORT_ATTR_REMOTE_ADDR, remoteAddress).build();
  }

  private static final class RecordingCall extends NoopServerCall<String, String> {
    private final Attributes attributes;
    @Nullable Status closedWith;

    RecordingCall(Attributes attributes) {
      this.attributes = attributes;
    }

    @Override
    public Attributes getAttributes() {
      return attributes;
    }

    @Override
    public MethodDescriptor<String, String> getMethodDescriptor() {
      return METHOD;
    }

    @Override
    public void close(Status status, Metadata trailers) {
      closedWith = status;
    }
  }

  private static final class RecordingHandler implements ServerCallHandler<String, String> {
    @Nullable ServerCall<String, String> startedCall;

    @Override
    public ServerCall.Listener<String> startCall(
        ServerCall<String, String> call, Metadata headers) {
      startedCall = call;
      return new ServerCall.Listener<String>() {};
    }
  }
}
