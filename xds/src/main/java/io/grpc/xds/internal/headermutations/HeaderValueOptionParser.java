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

import io.grpc.xds.internal.grpcservice.HeaderValue;
import io.grpc.xds.internal.grpcservice.HeaderValueParseException;
import io.grpc.xds.internal.grpcservice.HeaderValueParser;
import io.grpc.xds.internal.headermutations.HeaderValueOption.HeaderAppendAction;

/**
 * Parser for {@link io.envoyproxy.envoy.config.core.v3.HeaderValueOption} protos.
 */
public final class HeaderValueOptionParser {

  private HeaderValueOptionParser() {}

  /**
   * Parses and validates an Envoy {@code HeaderValueOption} proto: validates the required
   * {@code header} via {@link HeaderValueParser#parse}, maps {@code append_action} (defaulting to
   * {@link HeaderAppendAction#APPEND_IF_EXISTS_OR_ADD} when unset and rejecting unrecognized enum
   * values), and ignores the deprecated {@code append} and unsupported {@code keep_empty_value}
   * fields.
   *
   * @throws HeaderValueParseException if {@code header} is missing, has an invalid or disallowed
   *     key or value, or specifies an unrecognized {@code append_action}
   */
  public static HeaderValueOption parse(
      io.envoyproxy.envoy.config.core.v3.HeaderValueOption proto)
      throws HeaderValueParseException {
    if (!proto.hasHeader()) {
      throw new HeaderValueParseException("HeaderValueOption is missing header");
    }
    HeaderValue header = HeaderValueParser.parse(proto.getHeader());
    return HeaderValueOption.create(header, parseAppendAction(proto, header.key()));
  }

  private static HeaderAppendAction parseAppendAction(
      io.envoyproxy.envoy.config.core.v3.HeaderValueOption proto, String key)
      throws HeaderValueParseException {
    switch (proto.getAppendAction()) {
      case APPEND_IF_EXISTS_OR_ADD:
        return HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD;
      case ADD_IF_ABSENT:
        return HeaderAppendAction.ADD_IF_ABSENT;
      case OVERWRITE_IF_EXISTS_OR_ADD:
        return HeaderAppendAction.OVERWRITE_IF_EXISTS_OR_ADD;
      case OVERWRITE_IF_EXISTS:
        return HeaderAppendAction.OVERWRITE_IF_EXISTS;
      case UNRECOGNIZED:
      default:
        throw new HeaderValueParseException(
            "Unrecognized HeaderAppendAction " + proto.getAppendActionValue()
                + " for key: " + key);
    }
  }
}
