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

package io.grpc.xds.internal.grpcservice;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.io.BaseEncoding;
import com.google.protobuf.ByteString;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Unit tests for {@link HeaderValueParser}.
 */
@RunWith(JUnit4.class)
public class HeaderValueParserTest {

  private static io.envoyproxy.envoy.config.core.v3.HeaderValue rawProto(
      String key, ByteString rawValue) {
    return io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
        .setKey(key)
        .setRawValue(rawValue)
        .build();
  }

  private static io.envoyproxy.envoy.config.core.v3.HeaderValue valueProto(
      String key, String value) {
    return io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
        .setKey(key)
        .setValue(value)
        .build();
  }

  @Test
  public void parse_ascii_prefersRawValueOverValue() throws Exception {
    io.envoyproxy.envoy.config.core.v3.HeaderValue proto =
        io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
            .setKey("x-test")
            .setValue("legacy")
            .setRawValue(ByteString.copyFromUtf8("preferred"))
            .build();

    HeaderValue parsed = HeaderValueParser.parse(proto);

    assertThat(parsed.key()).isEqualTo("x-test");
    assertThat(parsed.asciiValue().get()).isEqualTo("preferred");
    assertThat(parsed.binaryValue().isPresent()).isFalse();
  }

  @Test
  public void parse_ascii_fallsBackToValueWhenRawValueEmpty() throws Exception {
    io.envoyproxy.envoy.config.core.v3.HeaderValue proto =
        io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
            .setKey("x-test")
            .setValue("fallback")
            .build();

    HeaderValue parsed = HeaderValueParser.parse(proto);

    assertThat(parsed.asciiValue().get()).isEqualTo("fallback");
  }

  @Test
  public void parse_ascii_validRawBoundaries() throws Exception {
    io.envoyproxy.envoy.config.core.v3.HeaderValue proto =
        io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
            .setKey("x-test")
            .setRawValue(ByteString.copyFrom(new byte[] {0x20, 0x61, 0x7E}))
            .build();

    HeaderValue parsed = HeaderValueParser.parse(proto);

    assertThat(parsed.asciiValue().get()).isEqualTo(" a~");
  }

  @Test
  public void parse_ascii_rejectsInvalidRawBytes() {
    HeaderValueParseException nulEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(
            rawProto("x-test", ByteString.copyFrom(new byte[] {0x61, 0x00}))));
    assertThat(nulEx).hasMessageThat().contains("Invalid header value for key: x-test");

    HeaderValueParseException tabEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(
            rawProto("x-test", ByteString.copyFrom(new byte[] {0x61, 0x09}))));
    assertThat(tabEx).hasMessageThat().contains("Invalid header value for key: x-test");

    HeaderValueParseException belowSpaceEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(
            rawProto("x-test", ByteString.copyFrom(new byte[] {0x61, 0x1F}))));
    assertThat(belowSpaceEx).hasMessageThat().contains("Invalid header value for key: x-test");

    HeaderValueParseException delEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(
            rawProto("x-test", ByteString.copyFrom(new byte[] {0x61, 0x7F}))));
    assertThat(delEx).hasMessageThat().contains("Invalid header value for key: x-test");

    HeaderValueParseException highBitEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(
            rawProto("x-test", ByteString.copyFrom(new byte[] {0x61, (byte) 0x80}))));
    assertThat(highBitEx).hasMessageThat().contains("Invalid header value for key: x-test");

    HeaderValueParseException maxByteEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(
            rawProto("x-test", ByteString.copyFrom(new byte[] {0x61, (byte) 0xFF}))));
    assertThat(maxByteEx).hasMessageThat().contains("Invalid header value for key: x-test");
  }

  @Test
  public void parse_ascii_rejectsInvalidValueCharacters() {
    HeaderValueParseException nulEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("x-test", "\u0000")));
    assertThat(nulEx).hasMessageThat().contains("Invalid header value for key: x-test");

    HeaderValueParseException tabEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("x-test", "a\tb")));
    assertThat(tabEx).hasMessageThat().contains("Invalid header value for key: x-test");

    HeaderValueParseException newlineEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("x-test", "a\nb")));
    assertThat(newlineEx).hasMessageThat().contains("Invalid header value for key: x-test");

    HeaderValueParseException belowSpaceEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("x-test", "\u001F")));
    assertThat(belowSpaceEx).hasMessageThat().contains("Invalid header value for key: x-test");

    HeaderValueParseException delEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("x-test", "\u007F")));
    assertThat(delEx).hasMessageThat().contains("Invalid header value for key: x-test");

    HeaderValueParseException nonAsciiEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("x-test", "\u0080")));
    assertThat(nonAsciiEx).hasMessageThat().contains("Invalid header value for key: x-test");
  }

  @Test
  public void parse_ascii_invalidRawValueDoesNotFallBackToValidValue() {
    io.envoyproxy.envoy.config.core.v3.HeaderValue proto =
        io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
            .setKey("x-test")
            .setRawValue(ByteString.copyFromUtf8("bad\tval"))
            .setValue("valid")
            .build();
    HeaderValueParseException ex = assertThrows(
        HeaderValueParseException.class, () -> HeaderValueParser.parse(proto));
    assertThat(ex).hasMessageThat().contains("Invalid header value for key: x-test");
  }

  @Test
  public void parse_ascii_atMaxLengthSucceedsForRawValueAndValue() throws Exception {
    String atLimit =
        new String(new char[HeaderValueValidationUtils.MAX_HEADER_LENGTH]).replace('\0', 'a');
    HeaderValue fromRaw = HeaderValueParser.parse(
        io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
            .setKey("x-test")
            .setRawValue(ByteString.copyFromUtf8(atLimit))
            .build());
    HeaderValue fromValue = HeaderValueParser.parse(
        io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
            .setKey("x-test")
            .setValue(atLimit)
            .build());
    assertThat(fromRaw.asciiValue().get()).isEqualTo(atLimit);
    assertThat(fromValue.asciiValue().get()).isEqualTo(atLimit);
  }

  @Test
  public void parse_ascii_enforcesMaxLength() {
    String overLimit =
        new String(new char[HeaderValueValidationUtils.MAX_HEADER_LENGTH + 1]).replace('\0', 'a');
    HeaderValueParseException rawEx = assertThrows(
        HeaderValueParseException.class, () -> HeaderValueParser.parse(
            io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
                .setKey("x-test")
                .setRawValue(ByteString.copyFromUtf8(overLimit))
                .build()));
    assertThat(rawEx).hasMessageThat().contains("maximum allowed length");
    HeaderValueParseException valueEx = assertThrows(
        HeaderValueParseException.class, () -> HeaderValueParser.parse(
            io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
                .setKey("x-test")
                .setValue(overLimit)
                .build()));
    assertThat(valueEx).hasMessageThat().contains("maximum allowed length");
  }

  @Test
  public void parse_binary_prefersRawValueOverValue() throws Exception {
    byte[] expected = new byte[] {0x04, 0x05, 0x06};
    HeaderValue parsed = HeaderValueParser.parse(
        io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
            .setKey("x-data-bin")
            .setValue(BaseEncoding.base64().encode(new byte[] {0x01, 0x02, 0x03}))
            .setRawValue(ByteString.copyFromUtf8(BaseEncoding.base64().encode(expected)))
            .build());

    assertThat(parsed.binaryValue().get()).isEqualTo(ByteString.copyFrom(expected));
  }

  @Test
  public void parse_binary_decodesPaddedAndUnpaddedRawValue() throws Exception {
    byte[] payload = new byte[] {0x01, (byte) 0x80, (byte) 0xFF, 0x42};
    String padded = BaseEncoding.base64().encode(payload);
    String unpadded = BaseEncoding.base64().omitPadding().encode(payload);

    HeaderValue fromPadded = HeaderValueParser.parse(
        io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
            .setKey("x-data-bin")
            .setRawValue(ByteString.copyFromUtf8(padded))
            .build());
    HeaderValue fromUnpadded = HeaderValueParser.parse(
        io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
            .setKey("x-data-bin")
            .setRawValue(ByteString.copyFromUtf8(unpadded))
            .build());

    assertThat(fromPadded.binaryValue().get()).isEqualTo(ByteString.copyFrom(payload));
    assertThat(fromUnpadded.binaryValue().get()).isEqualTo(ByteString.copyFrom(payload));
  }

  @Test
  public void parse_binary_fallsBackToValueAndDecodes() throws Exception {
    byte[] payload = "hello".getBytes(StandardCharsets.UTF_8);
    HeaderValue parsed = HeaderValueParser.parse(
        io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
            .setKey("x-data-bin")
            .setValue(BaseEncoding.base64().encode(payload))
            .build());

    assertThat(parsed.binaryValue().get()).isEqualTo(ByteString.copyFrom(payload));
  }

  @Test
  public void parse_binary_invalidBase64Throws() {
    HeaderValueParseException invalidCharsEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(
            rawProto("x-data-bin", ByteString.copyFromUtf8("not base64!"))));
    assertThat(invalidCharsEx).hasMessageThat().contains("Invalid base64 binary header value");

    HeaderValueParseException urlSafeEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(rawProto("x-data-bin", ByteString.copyFromUtf8("ab-_"))));
    assertThat(urlSafeEx).hasMessageThat().contains("Invalid base64 binary header value");

    HeaderValueParseException singleCharEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(rawProto("x-data-bin", ByteString.copyFromUtf8("A"))));
    assertThat(singleCharEx).hasMessageThat().contains("Invalid base64 binary header value");

    HeaderValueParseException interiorPadEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(rawProto("x-data-bin", ByteString.copyFromUtf8("YQ=A"))));
    assertThat(interiorPadEx).hasMessageThat().contains("Invalid base64 binary header value");

    HeaderValueParseException spaceEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(rawProto("x-data-bin", ByteString.copyFromUtf8("Y Q"))));
    assertThat(spaceEx).hasMessageThat().contains("Invalid base64 binary header value");

    HeaderValueParseException newlineEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(rawProto("x-data-bin", ByteString.copyFromUtf8("YQ\n"))));
    assertThat(newlineEx).hasMessageThat().contains("Invalid base64 binary header value");

    HeaderValueParseException nonAsciiEx = assertThrows(
        HeaderValueParseException.class, () -> HeaderValueParser.parse(
            rawProto("x-data-bin", ByteString.copyFrom(
                new byte[] {(byte) 0x80, 0x01, 0x02, 0x03}))));
    assertThat(nonAsciiEx).hasMessageThat().contains("Invalid base64 binary header value");
  }

  @Test
  public void parse_binary_invalidValueBase64Throws() {
    HeaderValueParseException invalidCharsEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("x-data-bin", "not base64!")));
    assertThat(invalidCharsEx).hasMessageThat().contains("Invalid base64 binary header value");

    HeaderValueParseException urlSafeEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("x-data-bin", "ab-_")));
    assertThat(urlSafeEx).hasMessageThat().contains("Invalid base64 binary header value");

    HeaderValueParseException singleCharEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("x-data-bin", "A")));
    assertThat(singleCharEx).hasMessageThat().contains("Invalid base64 binary header value");

    HeaderValueParseException interiorPadEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("x-data-bin", "YQ=A")));
    assertThat(interiorPadEx).hasMessageThat().contains("Invalid base64 binary header value");

    HeaderValueParseException spaceEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("x-data-bin", "Y Q")));
    assertThat(spaceEx).hasMessageThat().contains("Invalid base64 binary header value");

    HeaderValueParseException newlineEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("x-data-bin", "YQ\n")));
    assertThat(newlineEx).hasMessageThat().contains("Invalid base64 binary header value");
  }

  @Test
  public void parse_binary_invalidRawValueDoesNotFallBackToValidValue() {
    io.envoyproxy.envoy.config.core.v3.HeaderValue proto =
        io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
            .setKey("x-data-bin")
            .setRawValue(ByteString.copyFromUtf8("not base64!"))
            .setValue(BaseEncoding.base64().encode(new byte[] {0x01, 0x02}))
            .build();
    HeaderValueParseException ex = assertThrows(
        HeaderValueParseException.class, () -> HeaderValueParser.parse(proto));
    assertThat(ex).hasMessageThat().contains("Invalid base64 binary header value");
  }

  @Test
  public void parse_binary_enforcesMaxLengthBeforeDecode() throws Exception {
    String atLimitBase64 =
        new String(new char[HeaderValueValidationUtils.MAX_HEADER_LENGTH]).replace('\0', 'A');
    ByteString expectedDecoded =
        ByteString.copyFrom(new byte[(HeaderValueValidationUtils.MAX_HEADER_LENGTH / 4) * 3]);
    HeaderValue validFromRaw = HeaderValueParser.parse(
        io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
            .setKey("x-data-bin")
            .setRawValue(ByteString.copyFromUtf8(atLimitBase64))
            .build());
    assertThat(validFromRaw.binaryValue().get()).isEqualTo(expectedDecoded);

    HeaderValue validFromValue = HeaderValueParser.parse(
        io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
            .setKey("x-data-bin")
            .setValue(atLimitBase64)
            .build());
    assertThat(validFromValue.binaryValue().get()).isEqualTo(expectedDecoded);

    String overLimitBase64 =
        new String(new char[HeaderValueValidationUtils.MAX_HEADER_LENGTH + 4]).replace('\0', 'A');
    HeaderValueParseException rawEx = assertThrows(
        HeaderValueParseException.class, () -> HeaderValueParser.parse(
            io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
                .setKey("x-data-bin")
                .setRawValue(ByteString.copyFromUtf8(overLimitBase64))
                .build()));
    assertThat(rawEx).hasMessageThat().contains("maximum allowed length");
    HeaderValueParseException valueEx = assertThrows(
        HeaderValueParseException.class, () -> HeaderValueParser.parse(
            io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
                .setKey("x-data-bin")
                .setValue(overLimitBase64)
                .build()));
    assertThat(valueEx).hasMessageThat().contains("maximum allowed length");
  }

  @Test
  public void parse_emptyValuesAllowed() throws Exception {
    HeaderValue asciiEmpty = HeaderValueParser.parse(
        io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
            .setKey("x-empty")
            .build());
    assertThat(asciiEmpty.asciiValue().get()).isEmpty();

    HeaderValue binEmpty = HeaderValueParser.parse(
        io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
            .setKey("x-empty-bin")
            .build());
    assertThat(binEmpty.binaryValue().get()).isEqualTo(ByteString.EMPTY);
  }

  @Test
  public void parse_rejectsEmptyAndOverLimitKeys() {
    HeaderValueParseException emptyEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("", "dmFs")));
    assertThat(emptyEx).hasMessageThat().isEqualTo("Invalid or disallowed header key: ");

    String overLimitKey =
        new String(new char[HeaderValueValidationUtils.MAX_HEADER_LENGTH + 1]).replace('\0', 'a');
    HeaderValueParseException overLimitEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto(overLimitKey, "dmFs")));
    assertThat(overLimitEx).hasMessageThat()
        .isEqualTo("Invalid or disallowed header key: " + overLimitKey);
  }

  @Test
  public void parse_rejectsReservedKeys() {
    HeaderValueParseException hostEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("host", "dmFs")));
    assertThat(hostEx).hasMessageThat().isEqualTo("Invalid or disallowed header key: host");

    HeaderValueParseException authorityEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto(":authority", "dmFs")));
    assertThat(authorityEx).hasMessageThat()
        .isEqualTo("Invalid or disallowed header key: :authority");

    HeaderValueParseException pseudoBinEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto(":grpc-trace-bin", "dmFs")));
    assertThat(pseudoBinEx).hasMessageThat()
        .isEqualTo("Invalid or disallowed header key: :grpc-trace-bin");

    HeaderValueParseException grpcPrefixEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("grpc-", "dmFs")));
    assertThat(grpcPrefixEx).hasMessageThat().isEqualTo("Invalid or disallowed header key: grpc-");

    HeaderValueParseException grpcTimeoutEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("grpc-timeout", "dmFs")));
    assertThat(grpcTimeoutEx).hasMessageThat()
        .isEqualTo("Invalid or disallowed header key: grpc-timeout");

    HeaderValueParseException grpcBinEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("grpc-trace-bin", "dmFs")));
    assertThat(grpcBinEx).hasMessageThat()
        .isEqualTo("Invalid or disallowed header key: grpc-trace-bin");
  }

  @Test
  public void parse_rejectsInvalidSyntaxAndBareBinKeys() {
    HeaderValueParseException bareBinEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("-bin", "dmFs")));
    assertThat(bareBinEx).hasMessageThat().isEqualTo("Invalid or disallowed header key: -bin");

    HeaderValueParseException upperEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("Upper-Key", "dmFs")));
    assertThat(upperEx).hasMessageThat().isEqualTo("Invalid or disallowed header key: Upper-Key");

    HeaderValueParseException upperBinEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("Upper-bin", "dmFs")));
    assertThat(upperBinEx).hasMessageThat()
        .isEqualTo("Invalid or disallowed header key: Upper-bin");

    HeaderValueParseException spaceEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("bad key", "dmFs")));
    assertThat(spaceEx).hasMessageThat().isEqualTo("Invalid or disallowed header key: bad key");

    HeaderValueParseException crlfEx = assertThrows(HeaderValueParseException.class,
        () -> HeaderValueParser.parse(valueProto("bad\r\nkey", "dmFs")));
    assertThat(crlfEx).hasMessageThat().isEqualTo("Invalid or disallowed header key: bad\r\nkey");
  }
}
