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

package io.grpc.xds.internal.extauthz;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableList;
import com.google.common.io.BaseEncoding;
import com.google.protobuf.ByteString;
import com.google.re2j.Pattern;
import com.google.rpc.Code;
import io.envoyproxy.envoy.config.core.v3.HeaderValue;
import io.envoyproxy.envoy.config.core.v3.HeaderValueOption;
import io.envoyproxy.envoy.service.auth.v3.CheckResponse;
import io.envoyproxy.envoy.service.auth.v3.DeniedHttpResponse;
import io.envoyproxy.envoy.service.auth.v3.OkHttpResponse;
import io.envoyproxy.envoy.type.v3.HttpStatus;
import io.grpc.Status;
import io.grpc.xds.internal.extauthz.AuthzResponse.Decision;
import io.grpc.xds.internal.grpcservice.HeaderValueParseException;
import io.grpc.xds.internal.headermutations.HeaderMutationDisallowedException;
import io.grpc.xds.internal.headermutations.HeaderMutationFilter;
import io.grpc.xds.internal.headermutations.HeaderMutationRulesConfig;
import io.grpc.xds.internal.headermutations.HeaderMutations;
import io.grpc.xds.internal.headermutations.HeaderValueOption.HeaderAppendAction;
import java.util.Optional;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Unit tests for {@link CheckResponseHandler}.
 */
@RunWith(JUnit4.class)
public class CheckResponseHandlerTest {

  private CheckResponseHandler responseHandler;

  @Before
  public void setUp() {
    responseHandler = new CheckResponseHandler(new HeaderMutationFilter(Optional.empty()));
  }

  @Test
  public void handleResponse_ok() {
    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.OK_VALUE).build()).build();
    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);
    assertThat(authzResponse.decision()).isEqualTo(Decision.ALLOW);
    assertThat(authzResponse.requestHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
  }

  @Test
  public void handleResponse_okWithMutations() {
    HeaderValueOption option1 =
        HeaderValueOption.newBuilder().setHeader(HeaderValue
            .newBuilder().setKey("test-key-1").setValue("val-1"))
            .setAppendAction(HeaderValueOption.HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD)
            .build();
    HeaderValueOption option2 =
        HeaderValueOption.newBuilder().setHeader(HeaderValue
            .newBuilder().setKey("test-key-2").setValue("val-2"))
            .setAppendAction(HeaderValueOption.HeaderAppendAction.ADD_IF_ABSENT)
            .build();
    HeaderValueOption option3 =
        HeaderValueOption.newBuilder().setHeader(HeaderValue
            .newBuilder().setKey("test-key-3").setValue("val-3"))
            .setAppendAction(HeaderValueOption.HeaderAppendAction.OVERWRITE_IF_EXISTS_OR_ADD)
            .build();
    HeaderValueOption option4 =
        HeaderValueOption.newBuilder().setHeader(HeaderValue
            .newBuilder().setKey("test-key-4").setValue("val-4"))
            .setAppendAction(HeaderValueOption.HeaderAppendAction.OVERWRITE_IF_EXISTS)
            .build();

    io.grpc.xds.internal.headermutations.HeaderValueOption expectedOption1 =
        io.grpc.xds.internal.headermutations.HeaderValueOption.create(
            io.grpc.xds.internal.grpcservice.HeaderValue.create("test-key-1", "val-1"),
            HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD);
    io.grpc.xds.internal.headermutations.HeaderValueOption expectedOption2 =
        io.grpc.xds.internal.headermutations.HeaderValueOption.create(
            io.grpc.xds.internal.grpcservice.HeaderValue.create("test-key-2", "val-2"),
            HeaderAppendAction.ADD_IF_ABSENT);
    io.grpc.xds.internal.headermutations.HeaderValueOption expectedOption3 =
        io.grpc.xds.internal.headermutations.HeaderValueOption.create(
            io.grpc.xds.internal.grpcservice.HeaderValue.create("test-key-3", "val-3"),
            HeaderAppendAction.OVERWRITE_IF_EXISTS_OR_ADD);
    io.grpc.xds.internal.headermutations.HeaderValueOption expectedOption4 =
        io.grpc.xds.internal.headermutations.HeaderValueOption.create(
            io.grpc.xds.internal.grpcservice.HeaderValue.create("test-key-4", "val-4"),
            HeaderAppendAction.OVERWRITE_IF_EXISTS);

    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.OK_VALUE).build())
        .setOkResponse(OkHttpResponse.newBuilder()
            .addHeaders(option1)
            .addHeaders(option2)
            .addHeaders(option3)
            .addHeaders(option4)
            .addHeadersToRemove("remove-key")
            .addResponseHeadersToAdd(option1)
            .build())
        .build();
    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);
    assertThat(authzResponse.decision()).isEqualTo(Decision.ALLOW);
    HeaderMutations expectedRequestMutations = HeaderMutations.create(
        ImmutableList.of(expectedOption1, expectedOption2, expectedOption3, expectedOption4),
        ImmutableList.of("remove-key"));
    HeaderMutations expectedResponseMutations = HeaderMutations.create(
        ImmutableList.of(expectedOption1), ImmutableList.of());
    assertThat(authzResponse.requestHeaderMutations()).isEqualTo(expectedRequestMutations);
    assertThat(authzResponse.responseHeaderMutations())
        .isEqualTo(expectedResponseMutations);
  }

  @Test
  public void handleResponse_notOk() {
    CheckResponse checkResponse = CheckResponse.newBuilder().setStatus(com.google.rpc.Status
        .newBuilder().setCode(Code.PERMISSION_DENIED_VALUE).setMessage("denied").build()).build();
    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);
    assertThat(authzResponse.decision()).isEqualTo(Decision.DENY);
    assertThat(authzResponse.status().isPresent()).isTrue();
    assertThat(authzResponse.status().get().getCode())
        .isEqualTo(Status.PERMISSION_DENIED.getCode());
    assertThat(authzResponse.status().get().getDescription())
        .isEqualTo("RPC denied by external authorization server: denied");
  }

  @Test
  public void handleResponse_deniedResponseWithoutStatusOverride() {
    HeaderValueOption option =
        HeaderValueOption.newBuilder().setHeader(HeaderValue
            .newBuilder().setKey("test-key").setValue("test-value")).build();
    io.grpc.xds.internal.headermutations.HeaderValueOption expectedOption =
        io.grpc.xds.internal.headermutations.HeaderValueOption.create(
            io.grpc.xds.internal.grpcservice.HeaderValue.create("test-key", "test-value"),
            HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD);
    DeniedHttpResponse deniedHttpResponse =
        DeniedHttpResponse.newBuilder().addHeaders(option).build();
    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.ABORTED_VALUE).build())
        .setDeniedResponse(deniedHttpResponse).build();
    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);
    assertThat(authzResponse.decision()).isEqualTo(Decision.DENY);
    assertThat(authzResponse.status().get().getCode())
        .isEqualTo(Status.PERMISSION_DENIED.getCode());
    assertThat(authzResponse.status().get().getDescription())
        .isEqualTo("RPC denied by external authorization server");
    HeaderMutations expectedMutations =
        HeaderMutations.create(ImmutableList.of(expectedOption), ImmutableList.of());
    assertThat(authzResponse.responseHeaderMutations()).isEqualTo(expectedMutations);
  }

  @Test
  public void handleResponse_deniedResponseWithStatusOverride() {
    DeniedHttpResponse deniedHttpResponse =
        DeniedHttpResponse.newBuilder().setStatus(HttpStatus.newBuilder().setCodeValue(401).build())
            .setBody("custom body").build();
    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.ABORTED_VALUE).build())
        .setDeniedResponse(deniedHttpResponse).build();
    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);
    assertThat(authzResponse.decision()).isEqualTo(Decision.DENY);
    assertThat(authzResponse.status().isPresent()).isTrue();
    Status status = authzResponse.status().get();
    assertThat(status.getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
    // Per gRFC A92: body is ignored for gRPC, so description comes from status message
    assertThat(status.getDescription())
        .isEqualTo("RPC denied by external authorization server");
    HeaderMutations expectedMutations =
        HeaderMutations.EMPTY_MUTATIONS;
    assertThat(authzResponse.responseHeaderMutations()).isEqualTo(expectedMutations);
  }

  @Test
  public void handleResponse_okWithDisallowedMutation_returnsError() {
    HeaderMutationRulesConfig rules = HeaderMutationRulesConfig.builder()
        .disallowAll(true)
        .disallowIsError(true)
        .build();
    CheckResponseHandler strictHandler =
        new CheckResponseHandler(new HeaderMutationFilter(Optional.of(rules)));
    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.OK_VALUE).build())
        .setOkResponse(OkHttpResponse.newBuilder()
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-blocked").setValue("v")))
            .build())
        .build();

    AuthzResponse authzResponse = strictHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.ERROR);
    assertThat(authzResponse.status()).isEmpty();
    assertThat(authzResponse.errorDescription().get()).contains("x-blocked");
    assertThat(authzResponse.errorDescription().get()).doesNotContain("INTERNAL:");
    assertThat(authzResponse.errorCause().get())
        .isInstanceOf(HeaderMutationDisallowedException.class);
    assertThat(authzResponse.requestHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
    assertThat(authzResponse.responseHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
  }

  @Test
  public void handleResponse_ok_binaryHeadersPreserved() {
    byte[] rawBytes = new byte[] {0x01, (byte) 0x80, (byte) 0xFF, 0x42};
    HeaderValueOption binaryOption =
        HeaderValueOption.newBuilder().setHeader(HeaderValue.newBuilder().setKey("test-bin")
            .setRawValue(ByteString.copyFromUtf8(BaseEncoding.base64().encode(rawBytes)))).build();

    io.grpc.xds.internal.headermutations.HeaderValueOption expectedBinaryOption =
        io.grpc.xds.internal.headermutations.HeaderValueOption.create(
            io.grpc.xds.internal.grpcservice.HeaderValue.create("test-bin",
                ByteString.copyFrom(rawBytes)),
            HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD);

    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.OK_VALUE).build())
        .setOkResponse(OkHttpResponse.newBuilder().addHeaders(binaryOption).build())
        .build();
    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.ALLOW);
    HeaderMutations expectedRequestMutations = HeaderMutations
        .create(ImmutableList.of(expectedBinaryOption), ImmutableList.of());

    assertThat(authzResponse.requestHeaderMutations()).isEqualTo(expectedRequestMutations);
  }

  @Test
  public void handleResponse_ok_grpcOwnedHeader_returnsError() {
    HeaderValueOption disallowedOption = HeaderValueOption.newBuilder()
        .setHeader(HeaderValue.newBuilder().setKey("host").setValue("disallowed")).build();

    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.OK_VALUE).build())
        .setOkResponse(OkHttpResponse.newBuilder().addHeaders(disallowedOption).build())
        .build();
    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.ERROR);
    assertThat(authzResponse.status()).isEmpty();
    assertThat(authzResponse.errorDescription().get()).contains("host");
    assertThat(authzResponse.errorDescription().get()).doesNotContain("INTERNAL:");
    assertThat(authzResponse.errorCause().get()).isInstanceOf(HeaderValueParseException.class);
    assertThat(authzResponse.requestHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
    assertThat(authzResponse.responseHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
  }

  @Test
  public void handleResponse_ok_invalidAppendAction_returnsError() {
    HeaderValueOption invalidActionOption = HeaderValueOption.newBuilder()
        .setHeader(HeaderValue.newBuilder().setKey("test-unknown-action").setValue("test-value"))
        .setAppendActionValue(999).build();

    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.OK_VALUE).build())
        .setOkResponse(OkHttpResponse.newBuilder().addHeaders(invalidActionOption).build())
        .build();
    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.ERROR);
    assertThat(authzResponse.status()).isEmpty();
    assertThat(authzResponse.errorDescription().get()).contains("test-unknown-action");
    assertThat(authzResponse.errorDescription().get()).contains("999");
    assertThat(authzResponse.errorDescription().get()).doesNotContain("INTERNAL:");
    assertThat(authzResponse.errorCause().get()).isInstanceOf(HeaderValueParseException.class);
    assertThat(authzResponse.requestHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
    assertThat(authzResponse.responseHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
  }

  @Test
  public void handleResponse_deniedResponseBodyIgnored() {
    DeniedHttpResponse deniedHttpResponse =
        DeniedHttpResponse.newBuilder().setStatus(HttpStatus.newBuilder().setCodeValue(403).build())
            .setBody("custom body text").build();
    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.PERMISSION_DENIED_VALUE).build())
        .setDeniedResponse(deniedHttpResponse).build();

    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.DENY);
    assertThat(authzResponse.status().isPresent()).isTrue();
    Status status = authzResponse.status().get();
    assertThat(status.getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    // Per gRFC A92: body is ignored for gRPC
    assertThat(status.getDescription())
        .isEqualTo("RPC denied by external authorization server");
  }

  @Test
  public void handleResponse_ok_overwriteIfExistsAction() {
    HeaderValueOption overwriteOption = HeaderValueOption.newBuilder()
        .setHeader(HeaderValue.newBuilder().setKey("x-custom").setValue("val"))
        .setAppendAction(
            io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                .HeaderAppendAction.OVERWRITE_IF_EXISTS)
        .build();

    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.OK_VALUE).build())
        .setOkResponse(OkHttpResponse.newBuilder().addHeaders(overwriteOption).build())
        .build();
    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.ALLOW);
    assertThat(authzResponse.requestHeaderMutations().headers()).hasSize(1);
    assertThat(authzResponse.requestHeaderMutations().headers().get(0).appendAction())
        .isEqualTo(HeaderAppendAction.OVERWRITE_IF_EXISTS);
  }

  @Test
  public void handleResponse_ok_addIfAbsentAction() {
    HeaderValueOption addIfAbsentOption = HeaderValueOption.newBuilder()
        .setHeader(HeaderValue.newBuilder().setKey("x-custom").setValue("val"))
        .setAppendAction(
            io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                .HeaderAppendAction.ADD_IF_ABSENT)
        .build();

    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.OK_VALUE).build())
        .setOkResponse(OkHttpResponse.newBuilder().addHeaders(addIfAbsentOption).build())
        .build();
    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.ALLOW);
    assertThat(authzResponse.requestHeaderMutations().headers()).hasSize(1);
    assertThat(authzResponse.requestHeaderMutations().headers().get(0).appendAction())
        .isEqualTo(HeaderAppendAction.ADD_IF_ABSENT);
  }

  @Test
  public void handleResponse_ok_overwriteIfExistsOrAddAction() {
    HeaderValueOption overwriteOrAddOption = HeaderValueOption.newBuilder()
        .setHeader(HeaderValue.newBuilder().setKey("x-custom").setValue("val"))
        .setAppendAction(
            io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                .HeaderAppendAction.OVERWRITE_IF_EXISTS_OR_ADD)
        .build();

    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.OK_VALUE).build())
        .setOkResponse(OkHttpResponse.newBuilder().addHeaders(overwriteOrAddOption).build())
        .build();
    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.ALLOW);
    assertThat(authzResponse.requestHeaderMutations().headers()).hasSize(1);
    assertThat(authzResponse.requestHeaderMutations().headers().get(0).appendAction())
        .isEqualTo(HeaderAppendAction.OVERWRITE_IF_EXISTS_OR_ADD);
  }

  @Test
  public void handleResponse_ok_asciiRawValuePreferredOverValue() {
    HeaderValueOption option = HeaderValueOption.newBuilder()
        .setHeader(HeaderValue.newBuilder()
            .setKey("x-custom")
            .setValue("legacy-val")
            .setRawValue(ByteString.copyFromUtf8("raw-val")))
        .build();

    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.OK_VALUE).build())
        .setOkResponse(OkHttpResponse.newBuilder().addHeaders(option).build())
        .build();
    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.ALLOW);
    io.grpc.xds.internal.headermutations.HeaderValueOption expected =
        io.grpc.xds.internal.headermutations.HeaderValueOption.create(
            io.grpc.xds.internal.grpcservice.HeaderValue.create("x-custom", "raw-val"),
            HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD);
    assertThat(authzResponse.requestHeaderMutations())
        .isEqualTo(HeaderMutations.create(ImmutableList.of(expected), ImmutableList.of()));
  }

  @Test
  public void handleResponse_ok_bareBinKeyInResponseHeadersToAdd_returnsError() {
    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.OK_VALUE))
        .setOkResponse(OkHttpResponse.newBuilder()
            .addResponseHeadersToAdd(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder()
                    .setKey("-bin").setRawValue(ByteString.copyFromUtf8("YWJj")))))
        .build();

    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.ERROR);
    assertThat(authzResponse.status()).isEmpty();
    assertThat(authzResponse.errorDescription().get()).contains("-bin");
    assertThat(authzResponse.errorDescription().get()).doesNotContain("INTERNAL:");
    assertThat(authzResponse.errorCause().get()).isInstanceOf(HeaderValueParseException.class);
    assertThat(authzResponse.requestHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
    assertThat(authzResponse.responseHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
  }

  @Test
  public void handleResponse_ok_bareBinKeyInHeadersToRemove_returnsError() {
    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.OK_VALUE))
        .setOkResponse(OkHttpResponse.newBuilder().addHeadersToRemove("-bin"))
        .build();

    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.ERROR);
    assertThat(authzResponse.status()).isEmpty();
    assertThat(authzResponse.errorDescription().get()).contains("-bin");
    assertThat(authzResponse.errorDescription().get()).doesNotContain("INTERNAL:");
    assertThat(authzResponse.errorCause().get())
        .isInstanceOf(HeaderMutationDisallowedException.class);
    assertThat(authzResponse.requestHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
    assertThat(authzResponse.responseHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
  }

  @Test
  public void handleResponse_ok_disallowedResponseHeaderWithDisallowIsError_returnsError() {
    HeaderMutationRulesConfig rules = HeaderMutationRulesConfig.builder()
        .disallowExpression(Pattern.compile("^x-secret-.*"))
        .disallowIsError(true)
        .build();
    CheckResponseHandler strictHandler =
        new CheckResponseHandler(new HeaderMutationFilter(Optional.of(rules)));
    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.OK_VALUE))
        .setOkResponse(OkHttpResponse.newBuilder()
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-good").setValue("v")))
            .addResponseHeadersToAdd(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-secret-id").setValue("1"))))
        .build();

    AuthzResponse authzResponse = strictHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.ERROR);
    assertThat(authzResponse.status()).isEmpty();
    assertThat(authzResponse.errorDescription().get()).contains("x-secret-id");
    assertThat(authzResponse.errorDescription().get()).doesNotContain("INTERNAL:");
    assertThat(authzResponse.errorCause().get())
        .isInstanceOf(HeaderMutationDisallowedException.class);
    assertThat(authzResponse.requestHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
    assertThat(authzResponse.responseHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
  }

  @Test
  public void handleResponse_ok_ruleDisallowedWithDisallowIsErrorFalse_dropsAndAllows() {
    HeaderMutationRulesConfig rules = HeaderMutationRulesConfig.builder()
        .disallowExpression(Pattern.compile("^x-secret-.*"))
        .disallowIsError(false)
        .build();
    CheckResponseHandler droppingHandler =
        new CheckResponseHandler(new HeaderMutationFilter(Optional.of(rules)));
    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.OK_VALUE))
        .setOkResponse(OkHttpResponse.newBuilder()
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-good").setValue("v")))
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-secret-id").setValue("1")))
            .addHeadersToRemove("x-good-rm")
            .addHeadersToRemove("x-secret-rm")
            .addResponseHeadersToAdd(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-good-resp").setValue("2")))
            .addResponseHeadersToAdd(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-secret-resp").setValue("3"))))
        .build();

    AuthzResponse authzResponse = droppingHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.ALLOW);
    assertThat(authzResponse.requestHeaderMutations().headers()).hasSize(1);
    assertThat(authzResponse.requestHeaderMutations().headers().get(0).header().key())
        .isEqualTo("x-good");
    assertThat(authzResponse.requestHeaderMutations().headersToRemove())
        .containsExactly("x-good-rm");
    assertThat(authzResponse.responseHeaderMutations().headers()).hasSize(1);
    assertThat(authzResponse.responseHeaderMutations().headers().get(0).header().key())
        .isEqualTo("x-good-resp");
  }

  @Test
  public void handleResponse_denied_statusZero_defaultsToPermissionDenied() {
    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder()
            .setCode(Code.PERMISSION_DENIED_VALUE).setMessage("blocked"))
        .setDeniedResponse(DeniedHttpResponse.newBuilder()
            .setStatus(HttpStatus.newBuilder().setCodeValue(0)))
        .build();

    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.DENY);
    assertThat(authzResponse.status().get().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(authzResponse.status().get().getDescription())
        .isEqualTo("RPC denied by external authorization server: blocked");
  }

  @Test
  public void handleResponse_mismatchedOneofVariants_ignoredPerSpec() {
    CheckResponse okWithInvalidDenied = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.OK_VALUE))
        .setDeniedResponse(DeniedHttpResponse.newBuilder()
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("bad key!").setValue("v"))))
        .build();
    AuthzResponse allowResp = responseHandler.handleResponse(okWithInvalidDenied);
    assertThat(allowResp.decision()).isEqualTo(Decision.ALLOW);
    assertThat(allowResp.requestHeaderMutations()).isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
    assertThat(allowResp.responseHeaderMutations()).isEqualTo(HeaderMutations.EMPTY_MUTATIONS);

    CheckResponse notOkWithInvalidOk = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.PERMISSION_DENIED_VALUE))
        .setOkResponse(OkHttpResponse.newBuilder()
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("bad key!").setValue("v"))))
        .build();
    AuthzResponse denyResp = responseHandler.handleResponse(notOkWithInvalidOk);
    assertThat(denyResp.decision()).isEqualTo(Decision.DENY);
    assertThat(denyResp.status().get().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(denyResp.requestHeaderMutations()).isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
    assertThat(denyResp.responseHeaderMutations()).isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
  }

  @Test
  public void handleResponse_denied_invalidHeaderValueDropsSiblingValidTrailer_returnsError() {
    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.PERMISSION_DENIED_VALUE))
        .setDeniedResponse(DeniedHttpResponse.newBuilder()
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-good-trailer").setValue("ok")))
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder()
                    .setKey("x-deny-reason").setValue("line1\nline2"))))
        .build();

    AuthzResponse authzResponse = responseHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.ERROR);
    assertThat(authzResponse.status()).isEmpty();
    assertThat(authzResponse.errorDescription().get()).contains("x-deny-reason");
    assertThat(authzResponse.errorDescription().get()).doesNotContain("INTERNAL:");
    assertThat(authzResponse.errorCause().get()).isInstanceOf(HeaderValueParseException.class);
    assertThat(authzResponse.requestHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
    assertThat(authzResponse.responseHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
  }

  @Test
  public void handleResponse_denied_disallowedMutationWithDisallowIsErrorTrue_returnsError() {
    HeaderMutationRulesConfig rules = HeaderMutationRulesConfig.builder()
        .disallowExpression(Pattern.compile("^x-deny-.*"))
        .disallowIsError(true)
        .build();
    CheckResponseHandler strictHandler =
        new CheckResponseHandler(new HeaderMutationFilter(Optional.of(rules)));
    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.PERMISSION_DENIED_VALUE))
        .setDeniedResponse(DeniedHttpResponse.newBuilder()
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-good-trailer").setValue("ok")))
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-deny-reason").setValue("policy"))))
        .build();

    AuthzResponse authzResponse = strictHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.ERROR);
    assertThat(authzResponse.status()).isEmpty();
    assertThat(authzResponse.errorDescription().get()).contains("x-deny-reason");
    assertThat(authzResponse.errorDescription().get()).doesNotContain("INTERNAL:");
    assertThat(authzResponse.errorCause().get())
        .isInstanceOf(HeaderMutationDisallowedException.class);
    assertThat(authzResponse.requestHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
    assertThat(authzResponse.responseHeaderMutations())
        .isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
  }

  @Test
  public void handleResponse_denied_disallowedMutationWithDisallowIsErrorFalse_dropsAndDenies() {
    HeaderMutationRulesConfig rules = HeaderMutationRulesConfig.builder()
        .disallowExpression(Pattern.compile("^x-secret-.*"))
        .disallowIsError(false)
        .build();
    CheckResponseHandler droppingHandler =
        new CheckResponseHandler(new HeaderMutationFilter(Optional.of(rules)));
    CheckResponse checkResponse = CheckResponse.newBuilder()
        .setStatus(com.google.rpc.Status.newBuilder().setCode(Code.PERMISSION_DENIED_VALUE))
        .setDeniedResponse(DeniedHttpResponse.newBuilder()
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-public").setValue("ok")))
            .addHeaders(HeaderValueOption.newBuilder()
                .setHeader(HeaderValue.newBuilder().setKey("x-secret-deny").setValue("drop"))))
        .build();

    AuthzResponse authzResponse = droppingHandler.handleResponse(checkResponse);

    assertThat(authzResponse.decision()).isEqualTo(Decision.DENY);
    assertThat(authzResponse.responseHeaderMutations().headers()).hasSize(1);
    assertThat(authzResponse.responseHeaderMutations().headers().get(0).header().key())
        .isEqualTo("x-public");
  }
}
