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

import com.google.common.io.BaseEncoding;
import com.google.protobuf.ByteString;
import io.grpc.Metadata;
import java.nio.charset.StandardCharsets;

/**
 * Parser for {@link io.envoyproxy.envoy.config.core.v3.HeaderValue} protos.
 */
public final class HeaderValueParser {

  private HeaderValueParser() {}

  /**
   * Parses and validates an Envoy {@code HeaderValue} proto: rejects invalid or disallowed header
   * keys ({@link HeaderValueValidationUtils#isDisallowed(String)}), reads {@code raw_value} first
   * and falls back to {@code value} only when {@code raw_value} is empty, and base64-decodes
   * {@code -bin} values after enforcing {@link HeaderValueValidationUtils#MAX_HEADER_LENGTH}.
   */
  public static HeaderValue parse(io.envoyproxy.envoy.config.core.v3.HeaderValue proto)
      throws HeaderValueParseException {
    String key = proto.getKey();
    if (HeaderValueValidationUtils.isDisallowed(key)) {
      throw new HeaderValueParseException("Invalid or disallowed header key: " + key);
    }
    try {
      String rawOrValue = extractBoundedValue(proto, key);
      if (key.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
        return HeaderValue.create(key, decodeBinaryHeaderValue(key, rawOrValue));
      }
      return HeaderValue.create(key, rawOrValue);
    } catch (IllegalArgumentException e) {
      throw new HeaderValueParseException("Invalid header value for key: " + key, e);
    }
  }

  private static String extractBoundedValue(
      io.envoyproxy.envoy.config.core.v3.HeaderValue proto, String key)
      throws HeaderValueParseException {
    ByteString rawValue = proto.getRawValue();
    if (!rawValue.isEmpty()) {
      if (rawValue.size() > HeaderValueValidationUtils.MAX_HEADER_LENGTH) {
        throw new HeaderValueParseException(
            "Header value length exceeds maximum allowed length for key: " + key);
      }
      // ISO-8859-1 maps bytes 0x00-0xFF 1:1 to chars so high-bit bytes fail downstream
      // printable-ASCII and base64 checks without replacement-character ambiguity.
      return rawValue.toString(StandardCharsets.ISO_8859_1);
    }
    String value = proto.getValue();
    if (value.length() > HeaderValueValidationUtils.MAX_HEADER_LENGTH) {
      throw new HeaderValueParseException(
          "Header value length exceeds maximum allowed length for key: " + key);
    }
    return value;
  }

  private static ByteString decodeBinaryHeaderValue(String key, String encoded)
      throws HeaderValueParseException {
    if (encoded.isEmpty()) {
      return ByteString.EMPTY;
    }
    try {
      return ByteString.copyFrom(BaseEncoding.base64().decode(encoded));
    } catch (IllegalArgumentException e) {
      throw new HeaderValueParseException(
          "Invalid base64 binary header value for key: " + key, e);
    }
  }
}
