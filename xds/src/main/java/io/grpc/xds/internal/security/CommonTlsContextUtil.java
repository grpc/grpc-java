/*
 * Copyright 2019 The gRPC Authors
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

package io.grpc.xds.internal.security;

import io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.CertificateProviderPluginInstance;
import io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.CertificateValidationContext;
import io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.CommonTlsContext;
import javax.annotation.Nullable;

/** Class for utility functions for {@link CommonTlsContext}. */
public final class CommonTlsContextUtil {

  private CommonTlsContextUtil() {}

  public static boolean hasCertProviderInstance(CommonTlsContext commonTlsContext) {
    if (commonTlsContext == null) {
      return false;
    }
    @SuppressWarnings("deprecation")
    boolean hasDeprecatedField = commonTlsContext.hasTlsCertificateCertificateProviderInstance();
    return commonTlsContext.hasTlsCertificateProviderInstance()
        || hasDeprecatedField
        || hasValidationProviderInstance(commonTlsContext);
  }

  private static boolean hasValidationProviderInstance(CommonTlsContext commonTlsContext) {
    return getRootCertProviderInstance(commonTlsContext) != null;
  }

  /**
   * Returns the certificate provider instance that supplies the root (CA) certificates used to
   * validate peer certificates, or {@code null} if none is configured.
   *
   * <p>This is the single source of truth for the root CA lookup, shared by xDS resource
   * validation and by the {@code SslContext} providers, so that a config accepted as having a CA
   * is always built with that CA. Precedence: {@code ca_certificate_provider_instance} in
   * {@code validation_context} or in the combined context's {@code default_validation_context},
   * then the combined context's deprecated {@code validation_context_certificate_provider_instance}
   * (field 4) for backward compatibility with Istio.
   */
  @Nullable
  public static CommonTlsContext.CertificateProviderInstance getRootCertProviderInstance(
      CommonTlsContext commonTlsContext) {
    if (commonTlsContext.hasValidationContext()) {
      CertificateValidationContext validationContext = commonTlsContext.getValidationContext();
      return validationContext.hasCaCertificateProviderInstance()
          ? convert(validationContext.getCaCertificateProviderInstance())
          : null;
    }
    if (commonTlsContext.hasCombinedValidationContext()) {
      CommonTlsContext.CombinedCertificateValidationContext combined =
          commonTlsContext.getCombinedValidationContext();
      if (combined.hasDefaultValidationContext()
          && combined.getDefaultValidationContext().hasCaCertificateProviderInstance()) {
        return convert(combined.getDefaultValidationContext().getCaCertificateProviderInstance());
      }
      @SuppressWarnings("deprecation")
      CommonTlsContext.CertificateProviderInstance deprecatedInstance =
          combined.hasValidationContextCertificateProviderInstance()
              ? combined.getValidationContextCertificateProviderInstance()
              : null;
      return deprecatedInstance;
    }
    return null;
  }

  /**
   * Converts {@link CertificateProviderPluginInstance} to
   * {@link CommonTlsContext.CertificateProviderInstance}.
   */
  public static CommonTlsContext.CertificateProviderInstance convert(
      CertificateProviderPluginInstance pluginInstance) {
    return CommonTlsContext.CertificateProviderInstance.newBuilder()
        .setInstanceName(pluginInstance.getInstanceName())
        .setCertificateName(pluginInstance.getCertificateName()).build();
  }

  public static boolean isUsingSystemRootCerts(CommonTlsContext commonTlsContext) {
    if (commonTlsContext.hasCombinedValidationContext()) {
      return commonTlsContext.getCombinedValidationContext().getDefaultValidationContext()
          .hasSystemRootCerts();
    }
    if (commonTlsContext.hasValidationContext()) {
      return commonTlsContext.getValidationContext().hasSystemRootCerts();
    }
    return false;
  }
}
