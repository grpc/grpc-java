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

import com.google.common.collect.ImmutableList;
import io.envoyproxy.envoy.service.auth.v3.CheckResponse;
import io.envoyproxy.envoy.service.auth.v3.DeniedHttpResponse;
import io.envoyproxy.envoy.service.auth.v3.OkHttpResponse;
import io.grpc.Status;
import io.grpc.internal.GrpcUtil;
import io.grpc.xds.internal.grpcservice.HeaderValueParseException;
import io.grpc.xds.internal.headermutations.HeaderMutationDisallowedException;
import io.grpc.xds.internal.headermutations.HeaderMutationFilter;
import io.grpc.xds.internal.headermutations.HeaderMutations;
import io.grpc.xds.internal.headermutations.HeaderValueOption;
import io.grpc.xds.internal.headermutations.HeaderValueOptionParser;
import java.util.List;
import javax.annotation.concurrent.ThreadSafe;

/**
 * Handles the response from the external authorization service, processing it to determine the
 * authorization decision and applying any necessary header mutations.
 */
@ThreadSafe
public class CheckResponseHandler {
  private final HeaderMutationFilter headerMutationFilter;

  public CheckResponseHandler(HeaderMutationFilter headerMutationFilter) {
    this.headerMutationFilter = headerMutationFilter;
  }

  AuthzResponse handleResponse(final CheckResponse response) {
    try {
      if (response.getStatus().getCode() == Status.Code.OK.value()) {
        return handleOkResponse(response);
      } else {
        return handleNotOkResponse(response);
      }
    } catch (HeaderMutationDisallowedException e) {
      return AuthzResponse.deny(e.getStatus()).build();
    } catch (HeaderValueParseException e) {
      // TODO: Route header parse failures as Check RPC errors instead of denials so they
      // record failed_rpcs rather than only denied_rpcs.
      return AuthzResponse.deny(
          Status.INTERNAL.withDescription(e.getMessage()).withCause(e)).build();
    }
  }

  private AuthzResponse handleOkResponse(final CheckResponse response)
      throws HeaderMutationDisallowedException, HeaderValueParseException {
    if (!response.hasOkResponse()) {
      return AuthzResponse.allow(HeaderMutations.EMPTY_MUTATIONS).build();
    }
    CheckResponseMutations allowedMutations =
        buildHeaderMutationsFromOkResponse(response.getOkResponse());

    return AuthzResponse.allow(
        allowedMutations.requestMutations(), allowedMutations.responseMutations()).build();
  }

  private CheckResponseMutations buildHeaderMutationsFromOkResponse(OkHttpResponse okResponse)
      throws HeaderMutationDisallowedException, HeaderValueParseException {
    HeaderMutations requestMutations = HeaderMutations.create(
        convertHeaders(okResponse.getHeadersList()),
        ImmutableList.copyOf(okResponse.getHeadersToRemoveList()));
    HeaderMutations responseMutations = HeaderMutations.create(
        convertHeaders(okResponse.getResponseHeadersToAddList()),
        ImmutableList.of());
    // Always run headerMutationFilter.filter() even with empty rules: it is the sole validator
    // rejecting invalid or reserved keys in headers_to_remove before Metadata.Key.of() runs.
    return CheckResponseMutations.create(
        headerMutationFilter.filter(requestMutations),
        headerMutationFilter.filter(responseMutations));
  }

  private AuthzResponse handleNotOkResponse(CheckResponse response)
      throws HeaderMutationDisallowedException, HeaderValueParseException {
    String baseMsg = "RPC denied by external authorization server";
    String outerMsg = response.getStatus().getMessage();
    String description = outerMsg.isEmpty() ? baseMsg : baseMsg + ": " + outerMsg;

    if (!response.hasDeniedResponse()) {
      return AuthzResponse.deny(Status.PERMISSION_DENIED.withDescription(description)).build();
    }
    DeniedHttpResponse deniedResponse = response.getDeniedResponse();
    HeaderMutations responseMutations = buildResponseTrailerMutations(deniedResponse);

    Status status = Status.PERMISSION_DENIED;
    if (deniedResponse.hasStatus()) {
      status = GrpcUtil.httpStatusToGrpcStatus(deniedResponse.getStatus().getCodeValue());
    }
    // Per gRFC A92: deniedResponse.body is ignored for gRPC (doesn't apply to gRPC).
    return AuthzResponse.deny(status.withDescription(description), responseMutations).build();
  }

  private HeaderMutations buildResponseTrailerMutations(
      DeniedHttpResponse deniedResponse)
      throws HeaderMutationDisallowedException, HeaderValueParseException {
    return headerMutationFilter.filter(HeaderMutations.create(
        convertHeaders(deniedResponse.getHeadersList()),
        ImmutableList.of()));
  }

  private static ImmutableList<HeaderValueOption> convertHeaders(
      List<io.envoyproxy.envoy.config.core.v3.HeaderValueOption> headersList)
      throws HeaderValueParseException {
    ImmutableList.Builder<HeaderValueOption> builder =
        ImmutableList.builderWithExpectedSize(headersList.size());
    for (io.envoyproxy.envoy.config.core.v3.HeaderValueOption optionProto : headersList) {
      builder.add(HeaderValueOptionParser.parse(optionProto));
    }
    return builder.build();
  }
}

