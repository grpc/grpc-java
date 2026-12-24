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

import com.google.protobuf.ByteString;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Unit tests for {@link HeaderValueValidationUtils}.
 */
@RunWith(JUnit4.class)
public class HeaderValueValidationUtilsTest {

  @Test
  public void isDisallowed_string_emptyKey() {
    assertThat(HeaderValueValidationUtils.isDisallowed("")).isTrue();
  }

  @Test
  public void isDisallowed_string_tooLongKey() {
    String longKey = new String(new char[32769]).replace('\0', 'a');
    assertThat(HeaderValueValidationUtils.isDisallowed(longKey)).isTrue();
  }

  @Test
  public void isDisallowed_string_maxLengthKey() {
    String maxKey = new String(new char[32768]).replace('\0', 'a');
    assertThat(HeaderValueValidationUtils.isDisallowed(maxKey)).isFalse();
  }

  @Test
  public void isDisallowed_string_notLowercase() {
    assertThat(HeaderValueValidationUtils.isDisallowed("Content-Type")).isTrue();
  }

  @Test
  public void isDisallowed_string_grpcPrefix() {
    assertThat(HeaderValueValidationUtils.isDisallowed("grpc-timeout")).isTrue();
  }

  @Test
  public void isDisallowed_string_systemHeader_colon() {
    assertThat(HeaderValueValidationUtils.isDisallowed(":authority")).isTrue();
  }

  @Test
  public void isDisallowed_string_systemHeader_host() {
    assertThat(HeaderValueValidationUtils.isDisallowed("host")).isTrue();
  }

  @Test
  public void isDisallowed_string_valid() {
    assertThat(HeaderValueValidationUtils.isDisallowed("content-type")).isFalse();
  }

  @Test
  public void isDisallowed_string_validCharset() {
    assertThat(HeaderValueValidationUtils.isDisallowed("a09_.-z")).isFalse();
  }

  @Test
  public void isDisallowed_string_invalidCharacters() {
    assertThat(HeaderValueValidationUtils.isDisallowed("bad key")).isTrue();
    assertThat(HeaderValueValidationUtils.isDisallowed("bad/key")).isTrue();
    assertThat(HeaderValueValidationUtils.isDisallowed("bad\tkey")).isTrue();
    assertThat(HeaderValueValidationUtils.isDisallowed("bad!key")).isTrue();
    assertThat(HeaderValueValidationUtils.isDisallowed("bad+key")).isTrue();
  }

  @Test
  public void isDisallowed_string_bareBinKey() {
    assertThat(HeaderValueValidationUtils.isDisallowed("-bin")).isTrue();
  }

  @Test
  public void isDisallowed_string_validBinKey() {
    assertThat(HeaderValueValidationUtils.isDisallowed("x-bin")).isFalse();
  }

  @Test
  public void isDisallowed_headerValue_valid() {
    HeaderValue header = HeaderValue.create("content-type", "application/grpc");
    assertThat(HeaderValueValidationUtils.isDisallowed(header)).isFalse();
  }

  @Test
  public void isDisallowed_headerValue_disallowedKeys() {
    assertThat(HeaderValueValidationUtils.isDisallowed(HeaderValue.create("host", "example.com")))
        .isTrue();
    assertThat(HeaderValueValidationUtils.isDisallowed(HeaderValue.create("grpc-timeout", "1S")))
        .isTrue();
    assertThat(HeaderValueValidationUtils.isDisallowed(HeaderValue.create("Upper-Key", "val")))
        .isTrue();
  }

  @Test
  public void validateAsciiHeaderValue_keyBoundaries() {
    HeaderValueValidationUtils.validateAsciiHeaderValue("a", "v");
    String maxKey = new String(new char[HeaderValueValidationUtils.MAX_HEADER_LENGTH])
        .replace('\0', 'a');
    HeaderValueValidationUtils.validateAsciiHeaderValue(maxKey, "v");
    assertThrows(IllegalArgumentException.class,
        () -> HeaderValueValidationUtils.validateAsciiHeaderValue("", "v"));
    String overLimitKey = new String(new char[HeaderValueValidationUtils.MAX_HEADER_LENGTH + 1])
        .replace('\0', 'a');
    assertThrows(IllegalArgumentException.class,
        () -> HeaderValueValidationUtils.validateAsciiHeaderValue(overLimitKey, "v"));
  }

  @Test
  public void validateAsciiHeaderValue_stringBoundaries() {
    HeaderValueValidationUtils.validateAsciiHeaderValue("content-type", " ~");
    HeaderValueValidationUtils.validateAsciiHeaderValue("content-type", "");
    String maxValue = new String(new char[HeaderValueValidationUtils.MAX_HEADER_LENGTH])
        .replace('\0', 'a');
    HeaderValueValidationUtils.validateAsciiHeaderValue("content-type", maxValue);

    IllegalArgumentException binKeyEx = assertThrows(IllegalArgumentException.class,
        () -> HeaderValueValidationUtils.validateAsciiHeaderValue("custom-bin", "val"));
    assertThat(binKeyEx).hasMessageThat().contains("Binary header must be created");

    String overLimitValue = new String(new char[HeaderValueValidationUtils.MAX_HEADER_LENGTH + 1])
        .replace('\0', 'a');
    IllegalArgumentException tooLongEx = assertThrows(IllegalArgumentException.class,
        () -> HeaderValueValidationUtils.validateAsciiHeaderValue("content-type", overLimitValue));
    assertThat(tooLongEx).hasMessageThat().contains("maximum allowed length");
  }

  @Test
  public void validateAsciiHeaderValue_stringRejectsControlAndTab() {
    IllegalArgumentException newlineEx = assertThrows(IllegalArgumentException.class,
        () -> HeaderValueValidationUtils.validateAsciiHeaderValue(
            "content-type", "application/grpc\n"));
    assertThat(newlineEx).hasMessageThat().contains("Invalid ASCII characters");

    IllegalArgumentException tabEx = assertThrows(IllegalArgumentException.class,
        () -> HeaderValueValidationUtils.validateAsciiHeaderValue(
            "content-type", "application/grpc\t"));
    assertThat(tabEx).hasMessageThat().contains("Invalid ASCII characters");

    IllegalArgumentException belowSpaceEx = assertThrows(IllegalArgumentException.class,
        () -> HeaderValueValidationUtils.validateAsciiHeaderValue("content-type", "\u001F"));
    assertThat(belowSpaceEx).hasMessageThat().contains("Invalid ASCII characters");

    IllegalArgumentException delEx = assertThrows(IllegalArgumentException.class,
        () -> HeaderValueValidationUtils.validateAsciiHeaderValue("content-type", "\u007F"));
    assertThat(delEx).hasMessageThat().contains("Invalid ASCII characters");
  }

  @Test
  public void validateBinaryHeaderValue_validAndInvalid() {
    HeaderValueValidationUtils.validateBinaryHeaderValue(
        "custom-bin", ByteString.copyFrom(new byte[HeaderValueValidationUtils.MAX_HEADER_LENGTH]));
    IllegalArgumentException asciiKeyEx = assertThrows(IllegalArgumentException.class,
        () -> HeaderValueValidationUtils.validateBinaryHeaderValue(
            "custom", ByteString.copyFromUtf8("val")));
    assertThat(asciiKeyEx).hasMessageThat().contains("ASCII header must be created");
    IllegalArgumentException tooLongEx = assertThrows(IllegalArgumentException.class,
        () -> HeaderValueValidationUtils.validateBinaryHeaderValue(
            "custom-bin",
            ByteString.copyFrom(new byte[HeaderValueValidationUtils.MAX_HEADER_LENGTH + 1])));
    assertThat(tooLongEx).hasMessageThat().contains("maximum allowed length");
    IllegalArgumentException emptyKeyEx = assertThrows(IllegalArgumentException.class,
        () -> HeaderValueValidationUtils.validateBinaryHeaderValue("", ByteString.EMPTY));
    assertThat(emptyKeyEx).hasMessageThat().contains("Invalid header key");
  }

  @Test
  public void isDisallowed_headerValue_binaryHeaderWithArbitraryBytes() {
    // Binary headers ending in -bin can contain any arbitrary bytes (like 0x00, 0x7F, etc.)
    HeaderValue headerRaw = HeaderValue.create(
        "custom-bin", ByteString.copyFrom(new byte[] {0x00, 0x7F}));
    assertThat(HeaderValueValidationUtils.isDisallowed(headerRaw)).isFalse();
  }
}
