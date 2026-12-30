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

import com.google.auto.value.AutoValue;
import io.grpc.Status;
import io.grpc.xds.internal.headermutations.HeaderMutations;
import java.util.Optional;
import javax.annotation.Nullable;

/**
 * Represents the outcome of an authorization check, detailing whether the request is allowed,
 * denied, or failed response validation, along with any associated headers or status information.
 */
@AutoValue
abstract class AuthzResponse {

  /** Defines the authorization decision. */
  public enum Decision {
    /** The request is permitted. */
    ALLOW,
    /** The request is rejected. */
    DENY,
    /**
     * The authorization response contained invalid or disallowed header mutations and must be
     * handled as a Check RPC failure (applying {@code failure_mode_allow} /
     * {@code status_on_error}).
     */
    ERROR,
  }

  /**
   * Creates a builder for an ALLOW response, initializing with the specified request header
   * mutations.
   */
  static Builder allow(HeaderMutations requestHeaderMutations) {
    return allow(requestHeaderMutations, HeaderMutations.EMPTY_MUTATIONS);
  }

  /**
   * Creates a builder for an ALLOW response with both request and response header mutations.
   */
  static Builder allow(
      HeaderMutations requestHeaderMutations, HeaderMutations responseHeaderMutations) {
    return new AutoValue_AuthzResponse.Builder().setDecision(Decision.ALLOW)
        .setRequestHeaderMutations(requestHeaderMutations)
        .setResponseHeaderMutations(responseHeaderMutations);
  }

  /** Creates a builder for a DENY response, initializing with the specified status. */
  static Builder deny(Status status) {
    return deny(status, HeaderMutations.EMPTY_MUTATIONS);
  }

  /** Creates a builder for a DENY response with status and response trailer mutations. */
  static Builder deny(Status status, HeaderMutations responseHeaderMutations) {
    return new AutoValue_AuthzResponse.Builder().setDecision(Decision.DENY)
        .setResponseHeaderMutations(responseHeaderMutations)
        .setRequestHeaderMutations(HeaderMutations.EMPTY_MUTATIONS)
        .setStatus(status);
  }

  /**
   * Creates an ERROR response for invalid or disallowed header mutations in a {@code CheckResponse}
   * (request or response). Returns {@link AuthzResponse} directly (not a builder) so ERROR
   * responses always carry empty mutations. Callers handle {@code ERROR} as a Check RPC failure
   * via {@code failure_mode_allow} / {@code status_on_error}.
   */
  static AuthzResponse error(@Nullable String description, Throwable cause) {
    return new AutoValue_AuthzResponse.Builder().setDecision(Decision.ERROR)
        .setRequestHeaderMutations(HeaderMutations.EMPTY_MUTATIONS)
        .setResponseHeaderMutations(HeaderMutations.EMPTY_MUTATIONS)
        .setErrorDescription(Optional.ofNullable(description))
        .setErrorCause(cause)
        .build();
  }

  /** Returns the authorization decision. */
  public abstract Decision decision();

  /**
   * For DENY decisions, provides the non-OK status to return to the client. Empty for ALLOW and
   * ERROR decisions.
   */
  public abstract Optional<Status> status();

  /**
   * For ERROR decisions, provides the optional failure description surfaced when failing closed.
   * Empty for ALLOW and DENY decisions.
   */
  public abstract Optional<String> errorDescription();

  /**
   * For ERROR decisions, provides the underlying validation or filter exception. Empty for ALLOW
   * and DENY decisions.
   */
  public abstract Optional<Throwable> errorCause();

  /**
   * Returns mutations to be applied to the request headers. This is used for ALLOW decisions.
   * Empty for DENY and ERROR decisions.
   */
  public abstract HeaderMutations requestHeaderMutations();

  /**
   * Returns mutations to be applied to the response headers. This is used for both ALLOW and DENY
   * decisions. Empty for ERROR decisions.
   */
  public abstract HeaderMutations responseHeaderMutations();

  /** Builder for creating {@link AuthzResponse} instances. */
  @AutoValue.Builder
  abstract static class Builder {

    abstract Builder setDecision(Decision decision);

    abstract Builder setStatus(Status status);

    abstract Builder setErrorDescription(Optional<String> errorDescription);

    abstract Builder setErrorCause(Throwable errorCause);

    public abstract Builder setRequestHeaderMutations(
        HeaderMutations requestHeaderMutations);

    public abstract Builder setResponseHeaderMutations(
        HeaderMutations responseHeaderMutations);

    public abstract AuthzResponse build();
  }
}
