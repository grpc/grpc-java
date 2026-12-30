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

package io.grpc.xds.internal.headermutations;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.io.BaseEncoding;
import com.google.protobuf.BoolValue;
import com.google.protobuf.ByteString;
import io.grpc.xds.internal.grpcservice.HeaderValue;
import io.grpc.xds.internal.grpcservice.HeaderValueParseException;
import io.grpc.xds.internal.headermutations.HeaderValueOption.HeaderAppendAction;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Unit tests for {@link HeaderValueOptionParser}.
 */
@RunWith(JUnit4.class)
public class HeaderValueOptionParserTest {

  private static io.envoyproxy.envoy.config.core.v3.HeaderValue protoHeader(
      String key, String value) {
    return io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
        .setKey(key)
        .setValue(value)
        .build();
  }

  private static io.envoyproxy.envoy.config.core.v3.HeaderValue protoRawHeader(
      String key, ByteString rawValue) {
    return io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
        .setKey(key)
        .setRawValue(rawValue)
        .build();
  }

  private static io.envoyproxy.envoy.config.core.v3.HeaderValueOption protoOption(
      String key, String value) {
    return io.envoyproxy.envoy.config.core.v3.HeaderValueOption.newBuilder()
        .setHeader(protoHeader(key, value))
        .build();
  }

  @Test
  public void parse_appendIfExistsOrAdd() throws Exception {
    io.envoyproxy.envoy.config.core.v3.HeaderValueOption proto =
        io.envoyproxy.envoy.config.core.v3.HeaderValueOption.newBuilder()
            .setHeader(protoRawHeader("x-test", ByteString.copyFromUtf8("val")))
            .setAppendAction(io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                .HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD)
            .build();

    assertThat(HeaderValueOptionParser.parse(proto)).isEqualTo(
        HeaderValueOption.create(
            HeaderValue.create("x-test", "val"), HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD));
  }

  @Test
  public void parse_addIfAbsent() throws Exception {
    io.envoyproxy.envoy.config.core.v3.HeaderValueOption proto =
        io.envoyproxy.envoy.config.core.v3.HeaderValueOption.newBuilder()
            .setHeader(protoRawHeader("x-test", ByteString.copyFromUtf8("val")))
            .setAppendAction(io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                .HeaderAppendAction.ADD_IF_ABSENT)
            .build();

    assertThat(HeaderValueOptionParser.parse(proto)).isEqualTo(
        HeaderValueOption.create(
            HeaderValue.create("x-test", "val"), HeaderAppendAction.ADD_IF_ABSENT));
  }

  @Test
  public void parse_overwriteIfExistsOrAdd() throws Exception {
    io.envoyproxy.envoy.config.core.v3.HeaderValueOption proto =
        io.envoyproxy.envoy.config.core.v3.HeaderValueOption.newBuilder()
            .setHeader(protoRawHeader("x-test", ByteString.copyFromUtf8("val")))
            .setAppendAction(io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                .HeaderAppendAction.OVERWRITE_IF_EXISTS_OR_ADD)
            .build();

    assertThat(HeaderValueOptionParser.parse(proto)).isEqualTo(
        HeaderValueOption.create(
            HeaderValue.create("x-test", "val"), HeaderAppendAction.OVERWRITE_IF_EXISTS_OR_ADD));
  }

  @Test
  public void parse_overwriteIfExists() throws Exception {
    io.envoyproxy.envoy.config.core.v3.HeaderValueOption proto =
        io.envoyproxy.envoy.config.core.v3.HeaderValueOption.newBuilder()
            .setHeader(protoRawHeader("x-test", ByteString.copyFromUtf8("val")))
            .setAppendAction(io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                .HeaderAppendAction.OVERWRITE_IF_EXISTS)
            .build();

    assertThat(HeaderValueOptionParser.parse(proto)).isEqualTo(
        HeaderValueOption.create(
            HeaderValue.create("x-test", "val"), HeaderAppendAction.OVERWRITE_IF_EXISTS));
  }

  @Test
  @SuppressWarnings("deprecation")
  public void parse_ignoresDeprecatedAppendAndKeepEmptyValue() throws Exception {
    io.envoyproxy.envoy.config.core.v3.HeaderValueOption unsetActionWithAppendFalse =
        io.envoyproxy.envoy.config.core.v3.HeaderValueOption.newBuilder()
            .setHeader(protoHeader("x-test", ""))
            .setAppend(BoolValue.of(false))
            .setKeepEmptyValue(true)
            .build();
    assertThat(HeaderValueOptionParser.parse(unsetActionWithAppendFalse)).isEqualTo(
        HeaderValueOption.create(
            HeaderValue.create("x-test", ""), HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD));

    io.envoyproxy.envoy.config.core.v3.HeaderValueOption overwriteWithAppendTrue =
        io.envoyproxy.envoy.config.core.v3.HeaderValueOption.newBuilder()
            .setHeader(protoHeader("x-test", "val"))
            .setAppend(BoolValue.of(true))
            .setAppendAction(io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                .HeaderAppendAction.OVERWRITE_IF_EXISTS_OR_ADD)
            .build();
    assertThat(HeaderValueOptionParser.parse(overwriteWithAppendTrue)).isEqualTo(
        HeaderValueOption.create(
            HeaderValue.create("x-test", "val"), HeaderAppendAction.OVERWRITE_IF_EXISTS_OR_ADD));
  }

  @Test
  public void parse_unsetAppendActionDefaultsToAppendIfExistsOrAdd() throws Exception {
    io.envoyproxy.envoy.config.core.v3.HeaderValueOption proto =
        io.envoyproxy.envoy.config.core.v3.HeaderValueOption.newBuilder()
            .setHeader(protoHeader("x-test", ""))
            .build();

    HeaderValueOption option = HeaderValueOptionParser.parse(proto);

    assertThat(option.header().asciiValue()).hasValue("");
    assertThat(option.appendAction()).isEqualTo(HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD);
  }

  @Test
  public void parse_binaryHeader_decodesBase64() throws Exception {
    byte[] payload = new byte[] {0x01, (byte) 0x80, (byte) 0xFF};
    io.envoyproxy.envoy.config.core.v3.HeaderValueOption proto =
        io.envoyproxy.envoy.config.core.v3.HeaderValueOption.newBuilder()
            .setHeader(protoRawHeader(
                "x-data-bin", ByteString.copyFromUtf8(BaseEncoding.base64().encode(payload))))
            .setAppendAction(io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                .HeaderAppendAction.OVERWRITE_IF_EXISTS_OR_ADD)
            .build();

    HeaderValueOption option = HeaderValueOptionParser.parse(proto);

    assertThat(option.header().key()).isEqualTo("x-data-bin");
    assertThat(option.header().binaryValue()).hasValue(ByteString.copyFrom(payload));
    assertThat(option.appendAction()).isEqualTo(HeaderAppendAction.OVERWRITE_IF_EXISTS_OR_ADD);
  }

  @Test
  public void parse_missingOrInvalidHeaderThrows() {
    HeaderValueParseException missingEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueOptionParser.parse(
            io.envoyproxy.envoy.config.core.v3.HeaderValueOption.getDefaultInstance()));
    assertThat(missingEx).hasMessageThat().contains("missing header");

    HeaderValueParseException invalidValEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueOptionParser.parse(
            io.envoyproxy.envoy.config.core.v3.HeaderValueOption.newBuilder()
                .setHeader(protoHeader("x-test", "bad\tval"))
                .build()));
    assertThat(invalidValEx).hasMessageThat().contains("x-test");
  }

  @Test
  public void parse_reservedHeaderKeysThrow() {
    HeaderValueParseException hostEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueOptionParser.parse(protoOption("host", "dmFs")));
    assertThat(hostEx).hasMessageThat().isEqualTo("Invalid or disallowed header key: host");

    HeaderValueParseException pseudoEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueOptionParser.parse(protoOption(":path", "dmFs")));
    assertThat(pseudoEx).hasMessageThat().isEqualTo("Invalid or disallowed header key: :path");

    HeaderValueParseException pseudoBinEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueOptionParser.parse(protoOption(":grpc-trace-bin", "dmFs")));
    assertThat(pseudoBinEx).hasMessageThat()
        .isEqualTo("Invalid or disallowed header key: :grpc-trace-bin");

    HeaderValueParseException grpcEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueOptionParser.parse(protoOption("grpc-timeout", "dmFs")));
    assertThat(grpcEx).hasMessageThat()
        .isEqualTo("Invalid or disallowed header key: grpc-timeout");

    HeaderValueParseException grpcBinEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueOptionParser.parse(protoOption("grpc-trace-bin", "dmFs")));
    assertThat(grpcBinEx).hasMessageThat()
        .isEqualTo("Invalid or disallowed header key: grpc-trace-bin");
  }

  @Test
  public void parse_invalidSyntaxHeaderKeysThrow() {
    HeaderValueParseException upperEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueOptionParser.parse(protoOption("Upper", "dmFs")));
    assertThat(upperEx).hasMessageThat().isEqualTo("Invalid or disallowed header key: Upper");

    HeaderValueParseException upperBinEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueOptionParser.parse(protoOption("Upper-bin", "dmFs")));
    assertThat(upperBinEx).hasMessageThat()
        .isEqualTo("Invalid or disallowed header key: Upper-bin");

    HeaderValueParseException spaceEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueOptionParser.parse(protoOption("bad key", "dmFs")));
    assertThat(spaceEx).hasMessageThat().isEqualTo("Invalid or disallowed header key: bad key");

    HeaderValueParseException bareBinEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueOptionParser.parse(protoOption("-bin", "dmFs")));
    assertThat(bareBinEx).hasMessageThat().isEqualTo("Invalid or disallowed header key: -bin");
  }

  @Test
  public void parse_unrecognizedAppendActionThrows() {
    io.envoyproxy.envoy.config.core.v3.HeaderValueOption proto =
        io.envoyproxy.envoy.config.core.v3.HeaderValueOption.newBuilder()
            .setHeader(protoHeader("x-test", "val"))
            .setAppendActionValue(99)
            .build();

    HeaderValueParseException ex = assertThrows(
        HeaderValueParseException.class, () -> HeaderValueOptionParser.parse(proto));
    assertThat(ex).hasMessageThat().contains("99");
    assertThat(ex).hasMessageThat().contains("x-test");
  }
}
