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

package io.grpc.xds.internal.grpcservice;

import com.google.common.base.CharMatcher;
import com.google.protobuf.ByteString;
import io.grpc.Metadata;

/**
 * Utility class for validating HTTP headers.
 */
public final class HeaderValueValidationUtils {
  public static final int MAX_HEADER_LENGTH = 32768;

  // TODO: Reuse gRPC Metadata header key and ASCII value validation once exposed internally.
  private static final CharMatcher VALID_HEADER_KEY_CHARS =
      CharMatcher.inRange('a', 'z')
          .or(CharMatcher.inRange('0', '9'))
          .or(CharMatcher.anyOf("-_."))
          .precomputed();
  private static final CharMatcher VALID_ASCII_VALUE_CHARS = CharMatcher.inRange(' ', '~');

  private HeaderValueValidationUtils() {}

  /**
   * Validates that the header key is non-empty and within allowed length.
   * Throws {@link IllegalArgumentException} if invalid.
   */
  private static void validateHeaderKey(String key) {
    if (key.isEmpty() || key.length() > MAX_HEADER_LENGTH) {
      throw new IllegalArgumentException("Invalid header key: " + key);
    }
  }

  /**
   * Validates an ASCII header key and string value. Rejects {@code -bin} keys, values exceeding
   * {@link #MAX_HEADER_LENGTH}, and characters outside printable ASCII ({@code ' '} to
   * {@code '~'}). Throws {@link IllegalArgumentException} if invalid.
   */
  static void validateAsciiHeaderValue(String key, String value) {
    validateHeaderKey(key);
    if (key.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
      throw new IllegalArgumentException(
          "Binary header must be created with binary bytes, not String: " + key);
    }
    if (value.length() > MAX_HEADER_LENGTH) {
      throw new IllegalArgumentException(
          "Header value length exceeds maximum allowed length for key: " + key);
    }
    if (!VALID_ASCII_VALUE_CHARS.matchesAllOf(value)) {
      throw new IllegalArgumentException(
          "Invalid ASCII characters in header value for key: " + key);
    }
  }

  /**
   * Validates a binary ({@code -bin}) header key and decoded raw value. Rejects non-{@code -bin}
   * keys and values exceeding {@link #MAX_HEADER_LENGTH}. Throws {@link IllegalArgumentException}
   * if invalid.
   */
  static void validateBinaryHeaderValue(String key, ByteString binaryValue) {
    validateHeaderKey(key);
    if (!key.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
      throw new IllegalArgumentException(
          "ASCII header must be created with String, not binary bytes: " + key);
    }
    if (binaryValue.size() > MAX_HEADER_LENGTH) {
      throw new IllegalArgumentException(
          "Header value length exceeds maximum allowed length for key: " + key);
    }
  }

  /**
   * Returns {@code true} if the header key is syntactically invalid or reserved in xDS header
   * configurations: empty, longer than {@link #MAX_HEADER_LENGTH}, bare {@code "-bin"}, contains
   * characters outside lowercase {@code [0-9a-z_.-]}, or reserved ({@code "host"} or prefixed with
   * {@code "grpc-"}).
   *
   * @param key The header key (e.g., "content-type")
   */
  public static boolean isDisallowed(String key) {
    if (key.isEmpty() || key.length() > MAX_HEADER_LENGTH) {
      return true;
    }
    if (key.equals(Metadata.BINARY_HEADER_SUFFIX) || !VALID_HEADER_KEY_CHARS.matchesAllOf(key)) {
      return true;
    }
    if (key.startsWith("grpc-") || key.equals("host")) {
      return true;
    }
    return false;
  }

  /**
   * Returns true if the header is disallowed for mutations.
   *
   * @param header The HeaderValue
   */
  public static boolean isDisallowed(HeaderValue header) {
    return isDisallowed(header.key());
  }
}
