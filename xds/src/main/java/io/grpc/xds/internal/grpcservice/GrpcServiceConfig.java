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
import com.google.common.collect.ImmutableList;
import com.google.common.hash.Hashing;
import com.google.common.io.BaseEncoding;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.protobuf.ByteString;
import io.grpc.CallCredentials;
import io.grpc.CompositeCallCredentials;
import io.grpc.xds.client.ConfiguredCallCredentials;
import io.grpc.xds.client.ConfiguredChannelCredentials;
import io.grpc.xds.client.ConfiguredChannelCredentials.ChannelCredsConfig;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;


/**
 * This class encapsulates the configuration for a gRPC service, including target URI, credentials,
 * and other settings. This class is immutable and uses the AutoValue library for its
 * implementation.
 */
@AutoValue
public abstract class GrpcServiceConfig {
  private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

  public static Builder builder() {
    return new AutoValue_GrpcServiceConfig.Builder();
  }

  public abstract GoogleGrpcConfig googleGrpc();

  public abstract Optional<Duration> timeout();

  public abstract ImmutableList<HeaderValue> initialMetadata();

  /**
   * Returns a string that identifies this config, for use as a map key. Two configs have the same
   * key exactly when they are equal, barring SHA-256 collisions. The key is a hash, so it holds no
   * credentials or metadata.
   */
  public String key() {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("target", googleGrpc().target());
    ChannelCredsConfig channelCreds =
        googleGrpc().configuredChannelCredentials().channelCredsConfig();
    fields.put("channelCredentials", credentialsFields(channelCreds.type(), channelCreds.data()));
    List<Object> callCreds = new ArrayList<>();
    for (ConfiguredCallCredentials creds : googleGrpc().configuredCallCredentials()) {
      callCreds.add(credentialsFields(creds.type(), creds.data()));
    }
    fields.put("callCredentials", callCreds);
    if (timeout().isPresent()) {
      fields.put("timeout", timeout().get().toString());
    }
    List<Object> metadata = new ArrayList<>();
    for (HeaderValue header : initialMetadata()) {
      Map<String, String> entry = new LinkedHashMap<>();
      entry.put("key", header.key());
      if (header.value().isPresent()) {
        entry.put("value", header.value().get());
      }
      if (header.rawValue().isPresent()) {
        entry.put("rawValue", base64(header.rawValue().get()));
      }
      metadata.add(entry);
    }
    fields.put("initialMetadata", metadata);
    return Hashing.sha256().hashString(GSON.toJson(fields), StandardCharsets.UTF_8).toString();
  }

  private static Map<String, String> credentialsFields(String type, ByteString data) {
    Map<String, String> fields = new LinkedHashMap<>();
    fields.put("type", type);
    fields.put("data", base64(data));
    return fields;
  }

  private static String base64(ByteString bytes) {
    return BaseEncoding.base64().encode(bytes.toByteArray());
  }

  @AutoValue.Builder
  public abstract static class Builder {
    public abstract Builder googleGrpc(GoogleGrpcConfig googleGrpc);

    public abstract Builder timeout(Duration timeout);

    public abstract Builder initialMetadata(ImmutableList<HeaderValue> initialMetadata);

    public abstract GrpcServiceConfig build();
  }

  /**
   * This class encapsulates settings specific to Google's gRPC implementation, such as target URI
   * and credentials.
   */
  @AutoValue
  public abstract static class GoogleGrpcConfig {

    public static Builder builder() {
      return new AutoValue_GrpcServiceConfig_GoogleGrpcConfig.Builder()
          .configuredCallCredentials(ImmutableList.of());
    }

    public abstract String target();

    public abstract ConfiguredChannelCredentials configuredChannelCredentials();

    public abstract ImmutableList<ConfiguredCallCredentials> configuredCallCredentials();

    /** Returns the call credentials combined into one, or empty if there are none. */
    public Optional<CallCredentials> callCredentials() {
      return configuredCallCredentials().stream()
          .map(ConfiguredCallCredentials::callCredentials)
          .reduce(CompositeCallCredentials::new);
    }

    @AutoValue.Builder
    public abstract static class Builder {
      public abstract Builder target(String target);

      public abstract Builder configuredChannelCredentials(
          ConfiguredChannelCredentials channelCredentials);

      public abstract Builder configuredCallCredentials(
          ImmutableList<ConfiguredCallCredentials> callCredentials);

      public abstract GoogleGrpcConfig build();
    }
  }


}
