/*
 * Copyright 2025 The gRPC Authors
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

package io.grpc.xds.internal.extauthz;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableList;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.xds.internal.extauthz.ExtAuthzTestHelper.CapturingListener;
import io.grpc.xds.internal.grpcservice.HeaderValue;
import io.grpc.xds.internal.headermutations.HeaderMutations;
import io.grpc.xds.internal.headermutations.HeaderMutator;
import io.grpc.xds.internal.headermutations.HeaderValueOption;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Unit tests for {@link FailingCallWithTrailerMutations}.
 */
@RunWith(JUnit4.class)
public class FailingCallWithTrailerMutationsTest {

  private static final Metadata.Key<String> TEST_KEY =
      Metadata.Key.of("test-key", Metadata.ASCII_STRING_MARSHALLER);

  private Status failStatus;
  private FailingCallWithTrailerMutations<Void, Void> failingCall;

  @Before
  public void setUp() {
    HeaderValueOption option = HeaderValueOption.create(
        HeaderValue.create("test-key", "test-value"),
        HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD);
    HeaderMutations responseMutations =
        HeaderMutations.create(ImmutableList.of(option), ImmutableList.of());
    failStatus = Status.PERMISSION_DENIED.withDescription("authz denied");

    failingCall = new FailingCallWithTrailerMutations<>(
        failStatus,
        responseMutations,
        HeaderMutator.HEADER_MUTATOR);
  }

  @Test
  public void start_appliesTrailersMutationsAndClosesListener() {
    Metadata headers = new Metadata();
    CapturingListener<Void> listener = new CapturingListener<>();

    failingCall.start(listener, headers);

    assertThat(listener.getCloseStatus()).isEqualTo(failStatus);
    assertThat(listener.getCloseTrailers()).isNotNull();
    assertThat(listener.getCloseTrailers().get(TEST_KEY)).isEqualTo("test-value");
  }

  @Test
  public void outboundMethods_areNoOpsAndSafe() {
    // Verify that calling any outbound transport methods does not throw any exceptions
    assertThat(failingCall.isReady()).isFalse();
    failingCall.sendMessage(null);
    failingCall.request(1);
    failingCall.halfClose();
    failingCall.cancel("cancel", null);
  }

  @Test
  public void start_calledTwice_firesOnCloseTwice() {
    CapturingListener<Void> firstListener = new CapturingListener<>();
    Metadata headers1 = new Metadata();
    failingCall.start(firstListener, headers1);
    assertThat(firstListener.getCloseStatus()).isEqualTo(failStatus);
    assertThat(firstListener.getCloseTrailers().get(TEST_KEY)).isEqualTo("test-value");

    // Call start again with a different listener
    CapturingListener<Void> secondListener = new CapturingListener<>();
    Metadata headers2 = new Metadata();
    failingCall.start(secondListener, headers2);
    assertThat(secondListener.getCloseStatus()).isEqualTo(failStatus);
    assertThat(secondListener.getCloseTrailers().get(TEST_KEY)).isEqualTo("test-value");
    assertThat(secondListener.getCloseTrailers())
        .isNotSameInstanceAs(firstListener.getCloseTrailers());
  }

  @Test
  public void start_invalidResponseMutation_failsWithInternalAndCleanTrailers() {
    HeaderMutations invalidResponseMutations = HeaderMutations.create(
        ImmutableList.of(
            HeaderValueOption.create(
                HeaderValue.create("x-partial", "should-not-leak"),
                HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD),
            HeaderValueOption.create(
                HeaderValue.create("invalid key", "val"),
                HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD)),
        ImmutableList.of());
    FailingCallWithTrailerMutations<Void, Void> call = new FailingCallWithTrailerMutations<>(
        failStatus, invalidResponseMutations, HeaderMutator.HEADER_MUTATOR);
    CapturingListener<Void> listener = new CapturingListener<>();

    call.start(listener, new Metadata());

    assertThat(listener.getCloseStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(listener.getCloseStatus().getDescription()).contains("response header mutations");
    assertThat(listener.getCloseStatus().getCause()).isInstanceOf(IllegalArgumentException.class);
    assertThat(listener.getCloseTrailers().keys()).isEmpty();
  }
}
