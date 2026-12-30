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

import com.google.auto.value.AutoValue;
import com.google.protobuf.ByteString;
import java.util.Optional;

/**
 * Represents a header to be mutated or added as part of xDS configuration. Avoids direct dependency
 * on Envoy's proto objects while providing an immutable representation.
 *
 * <p>Invariants: {@link #key()} is non-empty and at most
 * {@link HeaderValueValidationUtils#MAX_HEADER_LENGTH} characters (lowercase charset and
 * reserved-key policy are enforced separately by {@link HeaderValueParser} and
 * {@link HeaderValueValidationUtils#isDisallowed(String)}). Exactly one of {@link #asciiValue()}
 * or {@link #binaryValue()} is present: {@link #binaryValue()} is present if and only if
 * {@link #key()} ends with {@code -bin} (decoded raw bytes, at most
 * {@link HeaderValueValidationUtils#MAX_HEADER_LENGTH} bytes), and {@link #asciiValue()} is
 * present otherwise (printable ASCII {@code 0x20}-{@code 0x7E}, at most
 * {@link HeaderValueValidationUtils#MAX_HEADER_LENGTH} characters).
 */
@AutoValue
public abstract class HeaderValue {

  HeaderValue() {}

  /**
   * Creates an ASCII header value.
   *
   * @throws IllegalArgumentException if {@code key} is empty, exceeds
   *     {@link HeaderValueValidationUtils#MAX_HEADER_LENGTH}, or ends with {@code -bin}; or if
   *     {@code value} exceeds {@link HeaderValueValidationUtils#MAX_HEADER_LENGTH} or contains
   *     characters outside printable ASCII ({@code 0x20}-{@code 0x7E}).
   */
  public static HeaderValue create(String key, String value) {
    HeaderValueValidationUtils.validateAsciiHeaderValue(key, value);
    return new AutoValue_HeaderValue(key, Optional.of(value), Optional.empty());
  }

  /**
   * Creates a binary header value holding decoded raw bytes.
   *
   * @throws IllegalArgumentException if {@code key} is empty, exceeds
   *     {@link HeaderValueValidationUtils#MAX_HEADER_LENGTH}, or does not end with {@code -bin}; or
   *     if {@code binaryValue} exceeds {@link HeaderValueValidationUtils#MAX_HEADER_LENGTH}.
   */
  public static HeaderValue create(String key, ByteString binaryValue) {
    HeaderValueValidationUtils.validateBinaryHeaderValue(key, binaryValue);
    return new AutoValue_HeaderValue(key, Optional.empty(), Optional.of(binaryValue));
  }

  public abstract String key();

  /** Present for ASCII headers (key does not end with {@code -bin}); empty for binary headers. */
  public abstract Optional<String> asciiValue();

  /** Present for binary headers (key ends with {@code -bin}); empty for ASCII headers. */
  public abstract Optional<ByteString> binaryValue();
}
