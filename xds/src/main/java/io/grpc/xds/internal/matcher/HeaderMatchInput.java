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

package io.grpc.xds.internal.matcher;

import static com.google.common.base.Preconditions.checkNotNull;

import com.github.xds.core.v3.TypedExtensionConfig;
import com.google.common.io.BaseEncoding;
import com.google.protobuf.InvalidProtocolBufferException;
import io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput;
import io.grpc.Metadata;
import java.util.Locale;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/**
 * MatchInput for extracting HTTP headers.
 */
final class HeaderMatchInput implements MatchInput {
  private static final BaseEncoding BASE64 = BaseEncoding.base64().omitPadding();
  // The characters Metadata.Key allows, after the leading colon.
  private static final Pattern PSEUDO_HEADER_NAME = Pattern.compile(":[a-z0-9._-]+");

  private final String headerName;
  // Both are null for pseudo-headers, "te", and HeadersWrapper.RESERVED_HEADERS.
  @Nullable private final Metadata.Key<byte[]> binaryKey;
  @Nullable private final Metadata.Key<String> stringKey;

  static final String TYPE_URL =
      "type.googleapis.com/envoy.type.matcher.v3.HttpRequestHeaderMatchInput";
    
  HeaderMatchInput(String headerName) {
    this.headerName = checkNotNull(headerName, "headerName");
    if (headerName.isEmpty() || headerName.length() >= 16384) {
      throw new IllegalArgumentException(
          "Header name length must be in range [1, 16384): " + headerName.length());
    }
    if (!headerName.equals(headerName.toLowerCase(Locale.ROOT))) {
      throw new IllegalArgumentException("Header name must be lowercase: " + headerName);
    }
    boolean pseudo = headerName.startsWith(":");
    if (pseudo && !PSEUDO_HEADER_NAME.matcher(headerName).matches()) {
      throw new IllegalArgumentException("Invalid header name: " + headerName);
    }
    if (pseudo || "te".equals(headerName) || HeadersWrapper.RESERVED_HEADERS.contains(headerName)) {
      binaryKey = null;
      stringKey = null;
      return;
    }
    boolean binary = headerName.endsWith(Metadata.BINARY_HEADER_SUFFIX);
    try {
      binaryKey = binary ? Metadata.Key.of(headerName, Metadata.BINARY_BYTE_MARSHALLER) : null;
      stringKey = binary ? null : Metadata.Key.of(headerName, Metadata.ASCII_STRING_MARSHALLER);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Invalid header name: " + headerName, e);
    }
  }

  @Override
  @Nullable
  public String apply(MatchContext context) {
    if (stringKey != null) {
      Iterable<String> values = context.getMetadata().getAll(stringKey);
      return values != null ? String.join(",", values) : null;
    }
    if (binaryKey != null) {
      Iterable<byte[]> values = context.getMetadata().getAll(binaryKey);
      if (values == null) {
        return null;
      }
      StringBuilder sb = new StringBuilder();
      boolean first = true;
      for (byte[] value : values) {
        if (!first) {
          sb.append(",");
        }
        first = false;
        sb.append(BASE64.encode(value));
      }
      return sb.toString();
    }
    return HeadersWrapper.getReservedHeader(context, headerName);
  }

  @Override
  public Class<?> outputType() {
    return String.class;
  }

  static final class Provider implements MatchInputProvider {
    @Override
    public HeaderMatchInput getInput(TypedExtensionConfig config) {
      try {
        HttpRequestHeaderMatchInput proto = config.getTypedConfig()
            .unpack(HttpRequestHeaderMatchInput.class);
        return new HeaderMatchInput(proto.getHeaderName());
      } catch (InvalidProtocolBufferException e) {
        throw new IllegalArgumentException(
            "Invalid input config: " + config.getTypedConfig().getTypeUrl(), e);
      }
    }

    @Override
    public String typeUrl() {
      return TYPE_URL;
    }
  }
}
