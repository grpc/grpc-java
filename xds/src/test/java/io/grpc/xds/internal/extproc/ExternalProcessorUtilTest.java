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

package io.grpc.xds.internal.extproc;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.io.BaseEncoding;
import com.google.protobuf.ByteString;
import io.envoyproxy.envoy.config.core.v3.HeaderValue;
import io.envoyproxy.envoy.config.core.v3.HeaderValueOption;
import io.envoyproxy.envoy.service.ext_proc.v3.HeaderMutation;
import io.grpc.Metadata;
import io.grpc.xds.internal.grpcservice.HeaderValueParseException;
import io.grpc.xds.internal.headermutations.HeaderMutationDisallowedException;
import io.grpc.xds.internal.headermutations.HeaderMutationFilter;
import io.grpc.xds.internal.headermutations.HeaderMutator;
import java.util.Optional;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link ExternalProcessorUtil#applyHeaderMutations}. */
@RunWith(JUnit4.class)
public class ExternalProcessorUtilTest {

  private final HeaderMutationFilter allowAllFilter = new HeaderMutationFilter(Optional.empty());

  @Test
  public void applyHeaderMutations_appliesAsciiRawValueAndBase64BinaryHeaders() throws Exception {
    Metadata metadata = new Metadata();
    byte[] expectedBytes = new byte[] {0x01, (byte) 0x80, 0x02};
    HeaderMutation mutation = HeaderMutation.newBuilder()
        .addSetHeaders(HeaderValueOption.newBuilder()
            .setHeader(HeaderValue.newBuilder()
                .setKey("x-custom")
                .setValue("legacy")
                .setRawValue(ByteString.copyFromUtf8("raw-value"))))
        .addSetHeaders(HeaderValueOption.newBuilder()
            .setHeader(HeaderValue.newBuilder()
                .setKey("x-data-bin")
                .setRawValue(
                    ByteString.copyFromUtf8(BaseEncoding.base64().encode(expectedBytes)))))
        .build();

    ExternalProcessorUtil.applyHeaderMutations(
        metadata, mutation, allowAllFilter, HeaderMutator.HEADER_MUTATOR);

    assertThat(metadata.get(Metadata.Key.of("x-custom", Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("raw-value");
    assertThat(metadata.get(Metadata.Key.of("x-data-bin", Metadata.BINARY_BYTE_MARSHALLER)))
        .isEqualTo(expectedBytes);
  }

  @Test
  public void applyHeaderMutations_invalidBase64_throwsAndLeavesMetadataUnmodified() {
    Metadata metadata = new Metadata();
    Metadata.Key<String> existingKey =
        Metadata.Key.of("x-existing", Metadata.ASCII_STRING_MARSHALLER);
    metadata.put(existingKey, "original");
    HeaderMutation mutation = HeaderMutation.newBuilder()
        .addSetHeaders(HeaderValueOption.newBuilder()
            .setHeader(HeaderValue.newBuilder().setKey("x-good").setValue("should-not-apply")))
        .addSetHeaders(HeaderValueOption.newBuilder()
            .setHeader(HeaderValue.newBuilder()
                .setKey("x-data-bin")
                .setRawValue(ByteString.copyFromUtf8("not!base64"))))
        .build();

    HeaderValueParseException e = assertThrows(
        HeaderValueParseException.class,
        () -> ExternalProcessorUtil.applyHeaderMutations(
            metadata, mutation, allowAllFilter, HeaderMutator.HEADER_MUTATOR));
    assertThat(e).hasMessageThat().contains("x-data-bin");
    assertThat(metadata.keys()).containsExactly("x-existing");
    assertThat(metadata.get(existingKey)).isEqualTo("original");
  }

  @Test
  public void applyHeaderMutations_unrecognizedAppendAction_throwsHeaderValueParseException() {
    Metadata metadata = new Metadata();
    HeaderMutation mutation = HeaderMutation.newBuilder()
        .addSetHeaders(HeaderValueOption.newBuilder()
            .setHeader(HeaderValue.newBuilder().setKey("x-custom").setValue("val"))
            .setAppendActionValue(999))
        .build();

    HeaderValueParseException e = assertThrows(
        HeaderValueParseException.class,
        () -> ExternalProcessorUtil.applyHeaderMutations(
            metadata, mutation, allowAllFilter, HeaderMutator.HEADER_MUTATOR));
    assertThat(e).hasMessageThat().contains("x-custom");
    assertThat(e).hasMessageThat().contains("999");
  }

  @Test
  public void applyHeaderMutations_emptyRemoveHeader_throwsAndLeavesMetadataUnmodified() {
    Metadata metadata = new Metadata();
    Metadata.Key<String> existingKey =
        Metadata.Key.of("x-existing", Metadata.ASCII_STRING_MARSHALLER);
    metadata.put(existingKey, "original");
    HeaderMutation mutation = HeaderMutation.newBuilder()
        .addSetHeaders(HeaderValueOption.newBuilder()
            .setHeader(HeaderValue.newBuilder().setKey("x-good").setValue("should-not-apply")))
        .addRemoveHeaders("")
        .build();

    HeaderMutationDisallowedException e = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> ExternalProcessorUtil.applyHeaderMutations(
            metadata, mutation, allowAllFilter, HeaderMutator.HEADER_MUTATOR));
    assertThat(e.getStatus().getDescription()).contains("Invalid or disallowed header key");
    assertThat(metadata.keys()).containsExactly("x-existing");
    assertThat(metadata.get(existingKey)).isEqualTo("original");
  }
}
