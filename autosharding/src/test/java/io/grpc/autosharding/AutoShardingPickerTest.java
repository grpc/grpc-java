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

package io.grpc.autosharding;

import static com.google.common.truth.Truth.assertThat;

import io.grpc.CallOptions;
import io.grpc.ConnectivityState;
import io.grpc.LoadBalancer.PickDetailsConsumer;
import io.grpc.LoadBalancer.PickResult;
import io.grpc.LoadBalancer.PickSubchannelArgs;
import io.grpc.LoadBalancer.SubchannelPicker;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.autosharding.PickerEndpoint.ExitIdler;
import io.grpc.autosharding.SliceMap.SliceEntry;
import io.grpc.internal.PickSubchannelArgsImpl;
import io.grpc.testing.TestMethodDescriptors;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class AutoShardingPickerTest {

  private static final MethodDescriptor<Void, Void> METHOD = TestMethodDescriptors.voidMethod();
  private static final ExitIdler NOOP_EXIT_IDLER = new ExitIdler() {
    @Override
    public void exitIdle() {}
  };
  private static final PickDetailsConsumer NOOP_CONSUMER = new PickDetailsConsumer() {};

  private PickSubchannelArgs createArgs(Metadata headers) {
    return new PickSubchannelArgsImpl(METHOD, headers, CallOptions.DEFAULT, NOOP_CONSUMER);
  }

  /** Headers carrying the key "k" under {@code headerName}. */
  private static Metadata keyed(String headerName) {
    Metadata headers = new Metadata();
    headers.put(Metadata.Key.of(headerName, Metadata.ASCII_STRING_MARSHALLER), "k");
    return headers;
  }

  private static class FakePicker extends SubchannelPicker {
    private final PickResult result;

    FakePicker(PickResult result) {
      this.result = result;
    }

    @Override
    public PickResult pickSubchannel(PickSubchannelArgs args) {
      return result;
    }
  }

  @Test
  public void pick_noSliceMap_fallbackEnabled_picksFromFallbackPool() {
    PickResult readyResult = PickResult.withNoResult(); // using as token
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(readyResult), NOOP_EXIT_IDLER);

    SliceMap emptySliceMap = new SliceMap(
        Collections.emptyList(), Collections.singletonList(0));
    AutoShardingPicker picker = new AutoShardingPicker(
        emptySliceMap,
        Collections.singletonList(ep0),
        true,
        AutoShardingPicker.createKeyHeader("x-slice-key"));

    Metadata headers = new Metadata();
    headers.put(
        Metadata.Key.of("x-slice-key", Metadata.ASCII_STRING_MARSHALLER), "user123");

    PickResult result = picker.pickSubchannel(createArgs(headers));
    assertThat(result).isSameInstanceAs(readyResult);
  }

  @Test
  public void pick_noSliceMap_fallbackDisabled_returnsUnavailableError() {
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(PickResult.withNoResult()), NOOP_EXIT_IDLER);

    SliceMap emptySliceMap = new SliceMap(
        Collections.emptyList(), Collections.singletonList(0));
    AutoShardingPicker picker = new AutoShardingPicker(
        emptySliceMap,
        Collections.singletonList(ep0),
        false,
        AutoShardingPicker.createKeyHeader("x-slice-key"));

    PickResult result = picker.pickSubchannel(createArgs(keyed("x-slice-key")));

    assertThat(result.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(result.getStatus().getDescription())
        .contains("No sharding assignment available and fallback disabled");
  }

  @Test
  public void pick_sliceFound_readyEndpoint_returnsPickResult() {
    PickResult expectedResult = PickResult.withNoResult();
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(expectedResult), NOOP_EXIT_IDLER);

    SliceEntry slice = new SliceEntry(
        "".getBytes(StandardCharsets.UTF_8), Collections.singletonList(0));
    SliceMap sliceMap = new SliceMap(
        Collections.singletonList(slice), Collections.singletonList(0));

    AutoShardingPicker picker = new AutoShardingPicker(
        sliceMap,
        Collections.singletonList(ep0),
        false,
        AutoShardingPicker.createKeyHeader("x-slice-key"));

    Metadata headers = new Metadata();
    headers.put(
        Metadata.Key.of("x-slice-key", Metadata.ASCII_STRING_MARSHALLER), "anyKey");

    PickResult result = picker.pickSubchannel(createArgs(headers));
    assertThat(result).isSameInstanceAs(expectedResult);
  }

  @Test
  public void pick_sliceFound_idleEndpoint_triggersConnectionAndQueues() {
    AtomicInteger connectCalls = new AtomicInteger(0);
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.IDLE,
        new FakePicker(PickResult.withNoResult()),
        connectCalls::incrementAndGet);

    SliceEntry slice = new SliceEntry(
        "".getBytes(StandardCharsets.UTF_8), Collections.singletonList(0));
    SliceMap sliceMap = new SliceMap(
        Collections.singletonList(slice), Collections.singletonList(0));

    AutoShardingPicker picker = new AutoShardingPicker(
        sliceMap,
        Collections.singletonList(ep0),
        false,
        AutoShardingPicker.createKeyHeader("x-slice-key"));

    PickResult result = picker.pickSubchannel(createArgs(keyed("x-slice-key")));

    assertThat(connectCalls.get()).isEqualTo(1);
    assertThat(result.hasResult()).isFalse();
  }

  @Test
  public void pick_sliceFound_connectingEndpoint_queuesPick() {
    AtomicInteger connectCalls = new AtomicInteger(0);
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.CONNECTING,
        new FakePicker(PickResult.withNoResult()),
        connectCalls::incrementAndGet);

    SliceEntry slice = new SliceEntry(
        "".getBytes(StandardCharsets.UTF_8), Collections.singletonList(0));
    SliceMap sliceMap = new SliceMap(
        Collections.singletonList(slice), Collections.singletonList(0));

    AutoShardingPicker picker = new AutoShardingPicker(
        sliceMap,
        Collections.singletonList(ep0),
        false,
        AutoShardingPicker.createKeyHeader("x-slice-key"));

    PickResult result = picker.pickSubchannel(createArgs(keyed("x-slice-key")));

    assertThat(connectCalls.get()).isEqualTo(0);
    assertThat(result.hasResult()).isFalse();
  }

  @Test
  public void pick_sliceFound_allTransientFailure_fallbackEnabled_picksFromFallbackPool() {
    PickResult fallbackReadyResult = PickResult.withNoResult();
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.TRANSIENT_FAILURE,
        new FakePicker(PickResult.withError(Status.UNAVAILABLE.withDescription("ep0 down"))),
        NOOP_EXIT_IDLER);
    PickerEndpoint ep1 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(fallbackReadyResult), NOOP_EXIT_IDLER);

    // Slice 0 only has ep0 (which is down)
    SliceEntry slice0 = new SliceEntry(
        "".getBytes(StandardCharsets.UTF_8), Collections.singletonList(0));
    // Fallback pool has ep1 (which is ready)
    SliceMap sliceMap = new SliceMap(
        Collections.singletonList(slice0), Collections.singletonList(1));

    AutoShardingPicker picker = new AutoShardingPicker(
        sliceMap,
        Arrays.asList(ep0, ep1),
        true,
        AutoShardingPicker.createKeyHeader("x-slice-key"));

    PickResult result = picker.pickSubchannel(createArgs(keyed("x-slice-key")));
    assertThat(result).isSameInstanceAs(fallbackReadyResult);
  }

  @Test
  public void pick_sliceFound_allTransientFailure_fallbackDisabled_delegatesToEndpointPicker() {
    Status epError = Status.UNAVAILABLE.withDescription("connection refused to ep0");
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.TRANSIENT_FAILURE,
        new FakePicker(PickResult.withError(epError)),
        NOOP_EXIT_IDLER);

    SliceEntry slice0 = new SliceEntry(
        "".getBytes(StandardCharsets.UTF_8), Collections.singletonList(0));
    SliceMap sliceMap = new SliceMap(
        Collections.singletonList(slice0), Collections.singletonList(0));

    AutoShardingPicker picker = new AutoShardingPicker(
        sliceMap,
        Collections.singletonList(ep0),
        false,
        AutoShardingPicker.createKeyHeader("x-slice-key"));

    PickResult result = picker.pickSubchannel(createArgs(keyed("x-slice-key")));
    assertThat(result.getStatus()).isEqualTo(epError);
  }

  @Test
  public void pick_binaryHeader_extractedProperly() {
    PickResult ready0 = PickResult.withNoResult();
    PickResult ready1 = PickResult.withNoResult();

    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(ready0), NOOP_EXIT_IDLER);
    PickerEndpoint ep1 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(ready1), NOOP_EXIT_IDLER);

    SliceEntry s0 = new SliceEntry(new byte[] {0x00}, Collections.singletonList(0));
    SliceEntry s1 = new SliceEntry(new byte[] {0x50}, Collections.singletonList(1));
    SliceMap sliceMap = new SliceMap(Arrays.asList(s0, s1), Arrays.asList(0, 1));

    AutoShardingPicker picker = new AutoShardingPicker(
        sliceMap,
        Arrays.asList(ep0, ep1),
        false,
        AutoShardingPicker.createKeyHeader("slice-key-bin"));

    Metadata headers = new Metadata();
    headers.put(
        Metadata.Key.of("slice-key-bin", Metadata.BINARY_BYTE_MARSHALLER),
        new byte[] {0x60});

    PickResult result = picker.pickSubchannel(createArgs(headers));
    assertThat(result).isSameInstanceAs(ready1);
  }

  @Test
  public void pick_keyHeaderRepeated_routesByTheValuesJoinedWithCommas() {
    PickResult fromEndpoint0 = PickResult.withError(Status.UNAVAILABLE.withDescription("ep0"));
    PickResult fromEndpoint1 = PickResult.withError(Status.UNAVAILABLE.withDescription("ep1"));
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(fromEndpoint0), NOOP_EXIT_IDLER);
    PickerEndpoint ep1 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(fromEndpoint1), NOOP_EXIT_IDLER);
    SliceEntry s0 = new SliceEntry(
        "".getBytes(StandardCharsets.UTF_8), Collections.singletonList(0));
    SliceEntry s1 = new SliceEntry(
        "a,".getBytes(StandardCharsets.UTF_8), Collections.singletonList(1));
    AutoShardingPicker picker = new AutoShardingPicker(
        new SliceMap(Arrays.asList(s0, s1), Arrays.asList(0, 1)),
        Arrays.asList(ep0, ep1),
        false,
        AutoShardingPicker.createKeyHeader("x-slice-key"));

    Metadata headers = new Metadata();
    Metadata.Key<String> key = Metadata.Key.of("x-slice-key", Metadata.ASCII_STRING_MARSHALLER);
    headers.put(key, "a");
    headers.put(key, "z");

    // "a,z" falls in the second slice; the first value alone, "a", would fall in the first.
    assertThat(picker.pickSubchannel(createArgs(headers))).isSameInstanceAs(fromEndpoint1);
  }

  @Test
  public void pick_binaryKeyHeaderRepeated_joinsTheDecodedValuesWithCommas() {
    PickResult fromEndpoint0 = PickResult.withError(Status.UNAVAILABLE.withDescription("ep0"));
    PickResult fromEndpoint1 = PickResult.withError(Status.UNAVAILABLE.withDescription("ep1"));
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(fromEndpoint0), NOOP_EXIT_IDLER);
    PickerEndpoint ep1 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(fromEndpoint1), NOOP_EXIT_IDLER);
    SliceEntry s0 = new SliceEntry(new byte[0], Collections.singletonList(0));
    SliceEntry s1 = new SliceEntry(new byte[] {0x01, ','}, Collections.singletonList(1));
    AutoShardingPicker picker = new AutoShardingPicker(
        new SliceMap(Arrays.asList(s0, s1), Arrays.asList(0, 1)),
        Arrays.asList(ep0, ep1),
        false,
        AutoShardingPicker.createKeyHeader("slice-key-bin"));

    Metadata headers = new Metadata();
    Metadata.Key<byte[]> key = Metadata.Key.of("slice-key-bin", Metadata.BINARY_BYTE_MARSHALLER);
    headers.put(key, new byte[] {0x01});
    headers.put(key, new byte[] {0x02});

    // {0x01, ',', 0x02} falls in the second slice; {0x01} alone would fall in the first.
    assertThat(picker.pickSubchannel(createArgs(headers))).isSameInstanceAs(fromEndpoint1);
  }

  @Test
  public void pick_missingKeyHeader_dropsWithoutConnecting() {
    AtomicInteger connectCalls = new AtomicInteger(0);
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.IDLE,
        new FakePicker(PickResult.withNoResult()),
        connectCalls::incrementAndGet);

    SliceEntry slice = new SliceEntry(
        "".getBytes(StandardCharsets.UTF_8), Collections.singletonList(0));
    SliceMap sliceMap = new SliceMap(
        Collections.singletonList(slice), Collections.singletonList(0));

    AutoShardingPicker picker = new AutoShardingPicker(
        sliceMap,
        Collections.singletonList(ep0),
        true,
        AutoShardingPicker.createKeyHeader("x-slice-key"));

    PickResult result = picker.pickSubchannel(createArgs(new Metadata()));

    // A drop, so that wait-for-ready RPCs fail too: waiting would not supply the key.
    assertThat(result.isDrop()).isTrue();
    assertThat(result.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(result.getStatus().getDescription()).contains("x-slice-key");
    assertThat(connectCalls.get()).isEqualTo(0);
  }

  @Test
  public void pick_emptySliceEndpoints_fallbackDisabled_returnsUnavailable() {
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(PickResult.withNoResult()), NOOP_EXIT_IDLER);

    SliceEntry emptySlice = new SliceEntry(
        "".getBytes(StandardCharsets.UTF_8), Collections.emptyList());
    SliceMap sliceMap = new SliceMap(
        Collections.singletonList(emptySlice), Collections.singletonList(0));

    AutoShardingPicker picker = new AutoShardingPicker(
        sliceMap,
        Collections.singletonList(ep0),
        false,
        AutoShardingPicker.createKeyHeader("x-slice-key"));

    PickResult result = picker.pickSubchannel(createArgs(keyed("x-slice-key")));
    assertThat(result.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(result.getStatus().getDescription())
        .contains("No valid endpoints in slice and fallback disabled");
  }

  @Test
  public void pick_emptySliceEndpoints_fallbackEnabled_routesToFallbackPool() {
    PickResult fallbackReadyResult = PickResult.withNoResult();
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(fallbackReadyResult), NOOP_EXIT_IDLER);

    // Gap slice with empty endpoints list
    SliceEntry gapSlice = new SliceEntry(
        "".getBytes(StandardCharsets.UTF_8), Collections.emptyList());
    // Fallback pool has ep0
    SliceMap sliceMap = new SliceMap(
        Collections.singletonList(gapSlice), Collections.singletonList(0));

    AutoShardingPicker picker = new AutoShardingPicker(
        sliceMap,
        Collections.singletonList(ep0),
        true,
        AutoShardingPicker.createKeyHeader("x-key"));

    Metadata headers = new Metadata();
    headers.put(
        Metadata.Key.of("x-key", Metadata.ASCII_STRING_MARSHALLER), "anyKey");

    PickResult result = picker.pickSubchannel(createArgs(headers));
    assertThat(result).isSameInstanceAs(fallbackReadyResult);
  }

  @Test
  public void pick_fallbackDisabledSlice_fallbackEnabled_failsInsteadOfFallingBack() {
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(PickResult.withNoResult()), NOOP_EXIT_IDLER);
    SliceEntry slice = new SliceEntry(
        "".getBytes(StandardCharsets.UTF_8), Collections.emptyList(), true);
    SliceMap sliceMap = new SliceMap(
        Collections.singletonList(slice), Collections.singletonList(0));

    AutoShardingPicker picker = new AutoShardingPicker(
        sliceMap,
        Collections.singletonList(ep0),
        true,
        AutoShardingPicker.createKeyHeader("x-key"));

    PickResult result = picker.pickSubchannel(createArgs(keyed("x-key")));
    // Not a drop: a later assignment may give the slice endpoints, so wait-for-ready RPCs wait.
    assertThat(result.isDrop()).isFalse();
    assertThat(result.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(result.getStatus().getDescription()).contains("fallback disabled");
  }

  @Test
  public void pick_fallbackDisabledSlice_fallbackDisabled_fails() {
    SliceEntry slice = new SliceEntry(
        "".getBytes(StandardCharsets.UTF_8), Collections.emptyList(), true);
    SliceMap sliceMap = new SliceMap(
        Collections.singletonList(slice), Collections.emptyList());

    AutoShardingPicker picker = new AutoShardingPicker(
        sliceMap,
        Collections.emptyList(),
        false,
        AutoShardingPicker.createKeyHeader("x-key"));

    PickResult result = picker.pickSubchannel(createArgs(keyed("x-key")));
    assertThat(result.isDrop()).isFalse();
    assertThat(result.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
  }

  @Test
  public void pick_emptyFallbackPool_fallbackEnabled_returnsUnavailable() {
    SliceEntry emptySlice = new SliceEntry(
        "".getBytes(StandardCharsets.UTF_8), Collections.emptyList());
    SliceMap sliceMap = new SliceMap(
        Collections.singletonList(emptySlice), Collections.emptyList());

    AutoShardingPicker picker = new AutoShardingPicker(
        sliceMap,
        Collections.emptyList(),
        true,
        AutoShardingPicker.createKeyHeader("x-key"));

    PickResult result = picker.pickSubchannel(createArgs(keyed("x-key")));
    assertThat(result.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(result.getStatus().getDescription())
        .contains("No endpoints available in fallback pool");
  }

  @Test
  public void pickerEndpoint_gettersAndToString() {
    FakePicker fakePicker = new FakePicker(PickResult.withNoResult());
    AtomicInteger count = new AtomicInteger();
    PickerEndpoint ep = new PickerEndpoint(
        ConnectivityState.IDLE, fakePicker, count::incrementAndGet);

    assertThat(ep.getState()).isEqualTo(ConnectivityState.IDLE);
    assertThat(ep.getPicker()).isSameInstanceAs(fakePicker);
    assertThat(ep.toString()).contains("state=IDLE");

    ep.requestConnection();
    assertThat(count.get()).isEqualTo(1);
  }

  @Test
  public void createKeyHeader_asciiHeader() {
    Metadata.Key<byte[]> key = AutoShardingPicker.createKeyHeader("x-slice-key");
    assertThat(key).isNotNull();
    assertThat(key.name()).isEqualTo("x-slice-key");
  }

  @Test
  public void createKeyHeader_binaryHeader() {
    Metadata.Key<byte[]> key = AutoShardingPicker.createKeyHeader("x-slice-key-bin");
    assertThat(key).isNotNull();
    assertThat(key.name()).isEqualTo("x-slice-key-bin");
  }

  @Test
  public void pick_deterministicRandom_selectsExpectedEndpoint() {
    PickResult ready0 = PickResult.withNoResult();
    PickResult ready1 = PickResult.withNoResult();
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(ready0), NOOP_EXIT_IDLER);
    PickerEndpoint ep1 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(ready1), NOOP_EXIT_IDLER);

    SliceEntry slice = new SliceEntry(
        "".getBytes(StandardCharsets.UTF_8), Arrays.asList(0, 1));
    SliceMap sliceMap = new SliceMap(
        Collections.singletonList(slice), Arrays.asList(0, 1));

    // Test picking index 0
    AutoShardingPicker picker0 = new AutoShardingPicker(
        sliceMap,
        Arrays.asList(ep0, ep1),
        false,
        AutoShardingPicker.createKeyHeader("x-key"),
        bound -> 0);
    PickResult result0 = picker0.pickSubchannel(createArgs(keyed("x-key")));
    assertThat(result0).isSameInstanceAs(ready0);

    // Test picking index 1
    AutoShardingPicker picker1 = new AutoShardingPicker(
        sliceMap,
        Arrays.asList(ep0, ep1),
        false,
        AutoShardingPicker.createKeyHeader("x-key"),
        bound -> 1);
    PickResult result1 = picker1.pickSubchannel(createArgs(keyed("x-key")));
    assertThat(result1).isSameInstanceAs(ready1);
  }

  @Test
  public void pick_invalidSliceEndpointIndex_throwsIndexOutOfBoundsException() {
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(PickResult.withNoResult()), NOOP_EXIT_IDLER);

    // Slice references index 5, but only 1 endpoint (index 0) exists
    SliceEntry slice = new SliceEntry(
        "".getBytes(StandardCharsets.UTF_8), Collections.singletonList(5));
    SliceMap sliceMap = new SliceMap(
        Collections.singletonList(slice), Collections.singletonList(0));

    AutoShardingPicker picker = new AutoShardingPicker(
        sliceMap,
        Collections.singletonList(ep0),
        false,
        AutoShardingPicker.createKeyHeader("x-key"));

    Assert.assertThrows(
        IndexOutOfBoundsException.class,
        () -> picker.pickSubchannel(createArgs(keyed("x-key"))));
  }

  @Test
  public void pick_negativeSliceEndpointIndex_throwsIndexOutOfBoundsException() {
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(PickResult.withNoResult()), NOOP_EXIT_IDLER);

    // Slice references negative index -1
    SliceEntry slice = new SliceEntry(
        "".getBytes(StandardCharsets.UTF_8), Collections.singletonList(-1));
    SliceMap sliceMap = new SliceMap(
        Collections.singletonList(slice), Collections.singletonList(0));

    AutoShardingPicker picker = new AutoShardingPicker(
        sliceMap,
        Collections.singletonList(ep0),
        false,
        AutoShardingPicker.createKeyHeader("x-key"));

    Assert.assertThrows(
        IndexOutOfBoundsException.class,
        () -> picker.pickSubchannel(createArgs(keyed("x-key"))));
  }

  @Test
  public void pick_invalidFallbackPoolIndex_throwsIndexOutOfBoundsException() {
    PickerEndpoint ep0 = new PickerEndpoint(
        ConnectivityState.READY, new FakePicker(PickResult.withNoResult()), NOOP_EXIT_IDLER);

    // Fallback pool references index 10, but only 1 endpoint exists
    SliceMap emptySliceMap = new SliceMap(
        Collections.emptyList(), Collections.singletonList(10));

    AutoShardingPicker picker = new AutoShardingPicker(
        emptySliceMap,
        Collections.singletonList(ep0),
        true,
        AutoShardingPicker.createKeyHeader("x-key"));

    Assert.assertThrows(
        IndexOutOfBoundsException.class,
        () -> picker.pickSubchannel(createArgs(keyed("x-key"))));
  }

  @Test
  public void constructor_nullInputs_throwsNullPointerException() {
    SliceMap sliceMap = new SliceMap(
        Collections.emptyList(), Collections.emptyList());
    Metadata.Key<byte[]> keyHeader = AutoShardingPicker.createKeyHeader("x-key");

    Assert.assertThrows(
        NullPointerException.class,
        () -> new AutoShardingPicker(
            null,
            Collections.emptyList(),
            false,
            keyHeader));

    Assert.assertThrows(
        NullPointerException.class,
        () -> new AutoShardingPicker(
            sliceMap,
            null,
            false,
            keyHeader));

    Assert.assertThrows(
        NullPointerException.class,
        () -> new AutoShardingPicker(
            sliceMap,
            Collections.emptyList(),
            false,
            null));

    Assert.assertThrows(
        NullPointerException.class,
        () -> new AutoShardingPicker(
            sliceMap,
            Collections.emptyList(),
            false,
            keyHeader,
            null));
  }
}
