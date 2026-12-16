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

package io.grpc.xds;

import com.google.common.collect.ImmutableList;
import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.Durations;
import io.envoyproxy.envoy.config.core.v3.GrpcService;
import io.envoyproxy.envoy.extensions.grpc_service.call_credentials.access_token.v3.AccessTokenCredentials;
import io.envoyproxy.envoy.extensions.grpc_service.channel_credentials.xds.v3.XdsCredentials;
import io.grpc.CallCredentials;
import io.grpc.CompositeCallCredentials;
import io.grpc.InsecureChannelCredentials;
import io.grpc.Metadata;
import io.grpc.NameResolverRegistry;
import io.grpc.SecurityLevel;
import io.grpc.Status;
import io.grpc.alts.GoogleDefaultChannelCredentials;
import io.grpc.xds.client.AllowedGrpcServices;
import io.grpc.xds.client.AllowedGrpcServices.AllowedGrpcService;
import io.grpc.xds.client.Bootstrapper;
import io.grpc.xds.client.ConfiguredChannelCredentials;
import io.grpc.xds.internal.grpcservice.GrpcServiceConfig;
import io.grpc.xds.internal.grpcservice.GrpcServiceParseException;
import io.grpc.xds.internal.grpcservice.HeaderValue;
import io.grpc.xds.internal.grpcservice.HeaderValueParseException;
import io.grpc.xds.internal.grpcservice.HeaderValueParser;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;

/**
 * Parser for {@link io.envoyproxy.envoy.config.core.v3.GrpcService} and related protos.
 */
final class GrpcServiceConfigParser {
  static final String XDS_CREDENTIALS_TYPE_URL =
      "type.googleapis.com/envoy.extensions.grpc_service.channel_credentials."
          + "xds.v3.XdsCredentials";
  static final String INSECURE_CREDENTIALS_TYPE_URL =
      "type.googleapis.com/envoy.extensions.grpc_service.channel_credentials."
          + "insecure.v3.InsecureCredentials";
  static final String GOOGLE_DEFAULT_CREDENTIALS_TYPE_URL =
      "type.googleapis.com/envoy.extensions.grpc_service.channel_credentials."
          + "google_default.v3.GoogleDefaultCredentials";
  static final String ACCESS_TOKEN_CREDENTIALS_TYPE_URL =
      "type.googleapis.com/envoy.extensions.grpc_service.call_credentials."
          + "access_token.v3.AccessTokenCredentials";

  /**
   * Parses the {@link io.envoyproxy.envoy.config.core.v3.GrpcService} proto to create a
   * {@link GrpcServiceConfig} instance.
   *
   * <p>When {@code serverInfo.isTrustedXdsServer()} is {@code false}, {@code initial_metadata}
   * and proto-supplied credential plugins are ignored without validation, and credentials are
   * resolved exclusively from bootstrap {@code allowed_grpc_services}. When {@code true},
   * {@code allowed_grpc_services} is ignored.
   *
   * @param grpcServiceProto The proto to parse.
   * @param bootstrapInfo Bootstrap configuration supplying {@code allowed_grpc_services}.
   * @param serverInfo Metadata for the xDS server supplying this config, including trust status.
   * @return A {@link GrpcServiceConfig} instance.
   * @throws GrpcServiceParseException if the proto is invalid, uses unsupported features, or an
   *     untrusted xDS server specifies a {@code target_uri} absent from
   *     {@code allowed_grpc_services}.
   */
  public static GrpcServiceConfig parse(GrpcService grpcServiceProto,
      Bootstrapper.BootstrapInfo bootstrapInfo, Bootstrapper.ServerInfo serverInfo)
      throws GrpcServiceParseException {
    if (!grpcServiceProto.hasGoogleGrpc()) {
      throw new GrpcServiceParseException("Unsupported: GrpcService must have GoogleGrpc");
    }
    GrpcServiceConfig.GoogleGrpcConfig googleGrpcConfig =
        parseGoogleGrpcConfig(grpcServiceProto.getGoogleGrpc(), bootstrapInfo, serverInfo);

    GrpcServiceConfig.Builder builder = GrpcServiceConfig.builder().googleGrpc(googleGrpcConfig);

    // Per xDS trust-boundary policy, ignore initial_metadata from untrusted control planes
    // without validating its contents.
    ImmutableList<HeaderValue> initialMetadata = serverInfo.isTrustedXdsServer()
        ? parseInitialMetadata(grpcServiceProto.getInitialMetadataList())
        : ImmutableList.of();
    builder.initialMetadata(initialMetadata);

    if (grpcServiceProto.hasTimeout()) {
      com.google.protobuf.Duration timeout = grpcServiceProto.getTimeout();
      if (!Durations.isValid(timeout) || Durations.compare(timeout, Durations.ZERO) <= 0) {
        throw new GrpcServiceParseException("Timeout must be strictly positive and valid");
      }
      builder.timeout(Duration.ofSeconds(timeout.getSeconds(), timeout.getNanos()));
    }
    return builder.build();
  }

  /**
   * Parses the {@link io.envoyproxy.envoy.config.core.v3.GrpcService.GoogleGrpc} proto to create a
   * {@link GrpcServiceConfig.GoogleGrpcConfig} instance.
   *
   * <p>When {@code serverInfo.isTrustedXdsServer()} is {@code false}, proto-supplied
   * {@code channel_credentials_plugin} and {@code call_credentials_plugin} entries are ignored
   * without validation and credentials are resolved exclusively from bootstrap
   * {@code allowed_grpc_services} keyed by {@code target_uri}. When {@code true},
   * {@code allowed_grpc_services} is ignored.
   *
   * @param googleGrpcProto The proto to parse.
   * @param bootstrapInfo Bootstrap configuration supplying {@code allowed_grpc_services}.
   * @param serverInfo Metadata for the xDS server supplying this config, including trust status.
   * @return A {@link GrpcServiceConfig.GoogleGrpcConfig} instance.
   * @throws GrpcServiceParseException if the proto is invalid or an untrusted xDS server specifies
   *     a {@code target_uri} absent from {@code allowed_grpc_services}.
   */
  public static GrpcServiceConfig.GoogleGrpcConfig parseGoogleGrpcConfig(
      GrpcService.GoogleGrpc googleGrpcProto, Bootstrapper.BootstrapInfo bootstrapInfo,
      Bootstrapper.ServerInfo serverInfo) throws GrpcServiceParseException {

    String targetUri = googleGrpcProto.getTargetUri();

    AllowedGrpcServices allowedGrpcServices =
        bootstrapInfo.implSpecificObject()
            .filter(GrpcBootstrapImplConfig.class::isInstance)
            .map(GrpcBootstrapImplConfig.class::cast)
            .map(GrpcBootstrapImplConfig::allowedGrpcServices)
            .orElse(AllowedGrpcServices.empty());

    boolean isTrustedControlPlane = serverInfo.isTrustedXdsServer();
    Optional<AllowedGrpcService> override =
        Optional.ofNullable(allowedGrpcServices.services().get(targetUri));

    boolean isTargetUriSchemeSupported = false;
    try {
      URI uri = new URI(targetUri);
      String scheme = uri.getScheme();
      if (scheme == null) {
        scheme = NameResolverRegistry.getDefaultRegistry().getDefaultScheme();
      }
      if (scheme != null) {
        isTargetUriSchemeSupported =
            NameResolverRegistry.getDefaultRegistry().getProviderForScheme(scheme) != null;
      }
    } catch (URISyntaxException e) {
      // Fallback or ignore if not a valid URI
    }

    if (!isTargetUriSchemeSupported) {
      throw new GrpcServiceParseException("Target URI scheme is not resolvable: " + targetUri);
    }

    if (!isTrustedControlPlane) {
      if (!override.isPresent()) {
        throw new GrpcServiceParseException(
            "Untrusted xDS server & URI not found in allowed_grpc_services: " + targetUri);
      }

      GrpcServiceConfig.GoogleGrpcConfig.Builder builder =
          GrpcServiceConfig.GoogleGrpcConfig.builder().target(targetUri)
              .configuredChannelCredentials(override.get().configuredChannelCredentials());
      if (override.get().callCredentials().isPresent()) {
        builder.callCredentials(override.get().callCredentials().get());
      }
      return builder.build();
    }

    ConfiguredChannelCredentials channelCreds =
        extractChannelCredentials(googleGrpcProto.getChannelCredentialsPluginList());

    Optional<CallCredentials> callCreds =
        extractCallCredentials(googleGrpcProto.getCallCredentialsPluginList());

    GrpcServiceConfig.GoogleGrpcConfig.Builder builder =
        GrpcServiceConfig.GoogleGrpcConfig.builder().target(googleGrpcProto.getTargetUri())
            .configuredChannelCredentials(channelCreds);
    if (callCreds.isPresent()) {
      builder.callCredentials(callCreds.get());
    }
    return builder.build();
  }

  private static ImmutableList<HeaderValue> parseInitialMetadata(
      List<io.envoyproxy.envoy.config.core.v3.HeaderValue> headers)
      throws GrpcServiceParseException {
    ImmutableList.Builder<HeaderValue> result = ImmutableList.builder();
    for (io.envoyproxy.envoy.config.core.v3.HeaderValue header : headers) {
      String key = header.getKey();
      try {
        result.add(HeaderValueParser.parse(header));
      } catch (HeaderValueParseException e) {
        throw new GrpcServiceParseException("Invalid initial metadata header: " + key, e);
      }
    }
    return result.build();
  }

  /**
   * Parses a single channel credential plugin. Returns {@link Optional#empty()} for unsupported or
   * unimplemented credential types so {@link #extractChannelCredentials} can fall back to
   * subsequent plugins; throws {@link GrpcServiceParseException} when a supported credential type
   * has invalid configuration.
   */
  private static Optional<ConfiguredChannelCredentials> channelCredsFromProto(Any cred)
      throws GrpcServiceParseException {
    String typeUrl = cred.getTypeUrl();
    try {
      switch (typeUrl) {
        case GOOGLE_DEFAULT_CREDENTIALS_TYPE_URL:
          return Optional.of(ConfiguredChannelCredentials.create(
              GoogleDefaultChannelCredentials.create(),
              new ProtoChannelCredsConfig(typeUrl, cred)));
        case INSECURE_CREDENTIALS_TYPE_URL:
          return Optional.of(ConfiguredChannelCredentials.create(
              InsecureChannelCredentials.create(), new ProtoChannelCredsConfig(typeUrl, cred)));
        case XDS_CREDENTIALS_TYPE_URL:
          XdsCredentials xdsConfig = cred.unpack(XdsCredentials.class);
          Optional<ConfiguredChannelCredentials> fallbackCreds =
              channelCredsFromProto(xdsConfig.getFallbackCredentials());
          if (!fallbackCreds.isPresent()) {
            throw new GrpcServiceParseException(
                "Unsupported fallback credentials type for XdsCredentials");
          }
          return Optional.of(ConfiguredChannelCredentials.create(
              XdsChannelCredentials.create(fallbackCreds.get().channelCredentials()),
              new ProtoChannelCredsConfig(typeUrl, cred)));
        default:
          // TODO: Support TlsCredentials plugin once certificate provider acquisition is deferred.
          return Optional.empty();
      }
    } catch (InvalidProtocolBufferException e) {
      throw new GrpcServiceParseException(
          "Failed to parse channel credentials: " + e.getMessage(), e);
    }
  }

  private static ConfiguredChannelCredentials extractChannelCredentials(
      List<Any> channelCredentialPlugins) throws GrpcServiceParseException {
    for (Any cred : channelCredentialPlugins) {
      Optional<ConfiguredChannelCredentials> parsed = channelCredsFromProto(cred);
      if (parsed.isPresent()) {
        return parsed.get();
      }
    }
    throw new GrpcServiceParseException("No valid supported channel_credentials found");
  }

  /**
   * Parses a single call credential plugin. Returns {@link Optional#empty()} for unsupported
   * credential types so {@link #extractCallCredentials} skips them; throws
   * {@link GrpcServiceParseException} when a supported credential type is malformed.
   */
  private static Optional<CallCredentials> callCredsFromProto(Any cred)
      throws GrpcServiceParseException {
    // Match exact type.googleapis.com/ URL; Any.is() ignores the type URL domain prefix.
    if (!ACCESS_TOKEN_CREDENTIALS_TYPE_URL.equals(cred.getTypeUrl())) {
      return Optional.empty();
    }
    AccessTokenCredentials accessToken;
    try {
      accessToken = cred.unpack(AccessTokenCredentials.class);
    } catch (InvalidProtocolBufferException e) {
      throw new GrpcServiceParseException(
          "Failed to parse access token credentials: " + e.getMessage(), e);
    }
    String token = accessToken.getToken();
    if (token.isEmpty()) {
      throw new GrpcServiceParseException("Missing or empty access token in call credentials.");
    }
    return Optional.of(new AccessTokenCallCredentials(token));
  }

  private static Optional<CallCredentials> extractCallCredentials(List<Any> callCredentialPlugins)
      throws GrpcServiceParseException {
    List<CallCredentials> creds = new ArrayList<>();
    for (Any cred : callCredentialPlugins) {
      Optional<CallCredentials> parsed = callCredsFromProto(cred);
      if (parsed.isPresent()) {
        creds.add(parsed.get());
      }
    }
    return creds.stream().reduce(CompositeCallCredentials::new);
  }

  private static final class AccessTokenCallCredentials extends CallCredentials {
    private static final Metadata.Key<String> AUTHORIZATION_HEADER =
        Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private final String bearerToken;

    AccessTokenCallCredentials(String token) {
      this.bearerToken = "Bearer " + token;
    }

    @Override
    public void applyRequestMetadata(RequestInfo requestInfo, Executor appExecutor,
        MetadataApplier applier) {
      if (!allowedSecurityLevel(requestInfo, SecurityLevel.PRIVACY_AND_INTEGRITY)) {
        applier.fail(Status.UNAUTHENTICATED.withDescription(
            "Credentials require channel with PRIVACY_AND_INTEGRITY security level. "
                + "Observed security level: " + requestInfo.getSecurityLevel()));
        return;
      }
      Metadata headers = new Metadata();
      headers.put(AUTHORIZATION_HEADER, bearerToken);
      applier.apply(headers);
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof AccessTokenCallCredentials)) {
        return false;
      }
      AccessTokenCallCredentials that = (AccessTokenCallCredentials) o;
      return bearerToken.equals(that.bearerToken);
    }

    @Override
    public int hashCode() {
      return bearerToken.hashCode();
    }

    @Override
    public String toString() {
      return "AccessTokenCallCredentials{<redacted>}";
    }
  }

  static final class ProtoChannelCredsConfig
      implements ConfiguredChannelCredentials.ChannelCredsConfig {
    private final String type;
    private final Any configProto;

    ProtoChannelCredsConfig(String type, Any configProto) {
      this.type = type;
      this.configProto = configProto;
    }

    @Override
    public String type() {
      return type;
    }

    Any configProto() {
      return configProto;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      ProtoChannelCredsConfig that = (ProtoChannelCredsConfig) o;
      return java.util.Objects.equals(type, that.type)
          && java.util.Objects.equals(configProto, that.configProto);
    }

    @Override
    public int hashCode() {
      return java.util.Objects.hash(type, configProto);
    }
  }



}
