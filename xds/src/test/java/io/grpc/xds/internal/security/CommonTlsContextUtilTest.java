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

package io.grpc.xds.internal.security;

import static com.google.common.truth.Truth.assertThat;

import io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.CertificateProviderPluginInstance;
import io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.CertificateValidationContext;
import io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.CommonTlsContext;
import io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.CommonTlsContext.CombinedCertificateValidationContext;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link CommonTlsContextUtil}. */
@RunWith(JUnit4.class)
public class CommonTlsContextUtilTest {

  private static CertificateValidationContext validationContextWithCa(String instanceName) {
    return CertificateValidationContext.newBuilder()
        .setCaCertificateProviderInstance(CertificateProviderPluginInstance.newBuilder()
            .setInstanceName(instanceName).setCertificateName("root"))
        .build();
  }

  @SuppressWarnings("deprecation")
  private static CombinedCertificateValidationContext.Builder combinedWithDeprecatedRoot(
      String instanceName) {
    return CombinedCertificateValidationContext.newBuilder()
        .setValidationContextCertificateProviderInstance(
            CommonTlsContext.CertificateProviderInstance.newBuilder()
                .setInstanceName(instanceName).setCertificateName("ROOTCA"));
  }

  @Test
  public void getRootCertProviderInstance_validationContext() {
    CommonTlsContext commonTlsContext = CommonTlsContext.newBuilder()
        .setValidationContext(validationContextWithCa("root1"))
        .build();

    CommonTlsContext.CertificateProviderInstance instance =
        CommonTlsContextUtil.getRootCertProviderInstance(commonTlsContext);

    assertThat(instance.getInstanceName()).isEqualTo("root1");
    assertThat(instance.getCertificateName()).isEqualTo("root");
    assertThat(CommonTlsContextUtil.hasCertProviderInstance(commonTlsContext)).isTrue();
  }

  @Test
  public void getRootCertProviderInstance_combinedDefaultValidationContext() {
    CommonTlsContext commonTlsContext = CommonTlsContext.newBuilder()
        .setCombinedValidationContext(CombinedCertificateValidationContext.newBuilder()
            .setDefaultValidationContext(validationContextWithCa("root1")))
        .build();

    assertThat(CommonTlsContextUtil.getRootCertProviderInstance(commonTlsContext)
        .getInstanceName()).isEqualTo("root1");
  }

  @Test
  public void getRootCertProviderInstance_combinedDeprecatedField() {
    CommonTlsContext commonTlsContext = CommonTlsContext.newBuilder()
        .setCombinedValidationContext(combinedWithDeprecatedRoot("root2")
            .setDefaultValidationContext(CertificateValidationContext.getDefaultInstance()))
        .build();

    CommonTlsContext.CertificateProviderInstance instance =
        CommonTlsContextUtil.getRootCertProviderInstance(commonTlsContext);

    assertThat(instance.getInstanceName()).isEqualTo("root2");
    assertThat(instance.getCertificateName()).isEqualTo("ROOTCA");
    assertThat(CommonTlsContextUtil.hasCertProviderInstance(commonTlsContext)).isTrue();
  }

  @Test
  public void getRootCertProviderInstance_defaultValidationContextTakesPrecedence() {
    CommonTlsContext commonTlsContext = CommonTlsContext.newBuilder()
        .setCombinedValidationContext(combinedWithDeprecatedRoot("root2")
            .setDefaultValidationContext(validationContextWithCa("root1")))
        .build();

    assertThat(CommonTlsContextUtil.getRootCertProviderInstance(commonTlsContext)
        .getInstanceName()).isEqualTo("root1");
  }

  @Test
  @SuppressWarnings("deprecation")
  public void getRootCertProviderInstance_unsupportedOrMissingCa_returnsNull() {
    assertThat(CommonTlsContextUtil.getRootCertProviderInstance(
        CommonTlsContext.getDefaultInstance())).isNull();
    // Deprecated top-level CommonTlsContext field 12 is not supported.
    assertThat(CommonTlsContextUtil.getRootCertProviderInstance(CommonTlsContext.newBuilder()
        .setValidationContextCertificateProviderInstance(
            CommonTlsContext.CertificateProviderInstance.newBuilder().setInstanceName("root3"))
        .build())).isNull();
    assertThat(CommonTlsContextUtil.getRootCertProviderInstance(CommonTlsContext.newBuilder()
        .setValidationContext(CertificateValidationContext.newBuilder()
            .setSystemRootCerts(CertificateValidationContext.SystemRootCerts.getDefaultInstance()))
        .build())).isNull();
    assertThat(CommonTlsContextUtil.getRootCertProviderInstance(CommonTlsContext.newBuilder()
        .setCombinedValidationContext(CombinedCertificateValidationContext.newBuilder()
            .setDefaultValidationContext(CertificateValidationContext.getDefaultInstance()))
        .build())).isNull();
  }
}
