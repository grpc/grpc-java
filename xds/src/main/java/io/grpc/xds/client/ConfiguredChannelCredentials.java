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

package io.grpc.xds.client;

import com.google.auto.value.AutoValue;
import com.google.protobuf.ByteString;
import io.grpc.ChannelCredentials;
import io.grpc.Internal;
import java.util.Objects;

/**
 * Composition of {@link ChannelCredentials} and the configuration they were built from.
 *
 * <p>Instances are equal when they have the same type and data. The credentials are not compared,
 * since {@link ChannelCredentials} doesn't implement {@code equals()}.
 */
@Internal
@AutoValue
public abstract class ConfiguredChannelCredentials {
  public abstract ChannelCredentials channelCredentials();

  /**
   * Returns the type of the credentials, such as the type URL of a proto config or the type name
   * in a JSON config.
   */
  public abstract String type();

  /**
   * Returns the configuration the credentials were built from, such as a serialized proto config
   * or a JSON config with sorted keys. Equal configs must have equal data.
   */
  public abstract ByteString data();

  public static ConfiguredChannelCredentials create(
      ChannelCredentials creds, String type, ByteString data) {
    return new AutoValue_ConfiguredChannelCredentials(creds, type, data);
  }

  @Override
  public final boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof ConfiguredChannelCredentials)) {
      return false;
    }
    ConfiguredChannelCredentials that = (ConfiguredChannelCredentials) o;
    return type().equals(that.type()) && data().equals(that.data());
  }

  @Override
  public final int hashCode() {
    return Objects.hash(type(), data());
  }
}
