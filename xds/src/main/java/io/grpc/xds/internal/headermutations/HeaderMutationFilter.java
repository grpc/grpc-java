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

package io.grpc.xds.internal.headermutations;

import com.google.common.collect.ImmutableList;
import io.grpc.xds.internal.grpcservice.HeaderValueValidationUtils;
import java.util.Collection;
import java.util.Optional;
import java.util.function.Function;

/**
 * The HeaderMutationFilter class is responsible for filtering header mutations based on a given set
 * of rules.
 */
public class HeaderMutationFilter {
  private static final HeaderMutationRulesConfig ALLOW_ALL_RULES =
      HeaderMutationRulesConfig.builder().build();

  private final HeaderMutationRulesConfig mutationRules;

  public HeaderMutationFilter(Optional<HeaderMutationRulesConfig> mutationRules) {
    this.mutationRules = mutationRules.orElse(ALLOW_ALL_RULES);
  }

  /**
   * Filters the given header mutations based on the configured rules and returns the allowed
   * mutations.
   *
   * <p>Evaluated sequentially per header entry ({@code headers()}, then {@code headersToRemove()}),
   * short-circuiting on the first failing entry. For each header key, precedence is: (1) invalid or
   * reserved keys ({@link HeaderValueValidationUtils#isDisallowed(String)}) unconditionally throw
   * {@link HeaderMutationDisallowedException} regardless of {@code disallowIsError} or configured
   * rules; (2) {@code disallowAll}; (3) {@code disallowExpression}; (4) {@code allowExpression} as
   * an allowlist (non-matching headers are disallowed); (5) otherwise allowed.
   *
   * @param mutations The header mutations to filter
   * @return The allowed header mutations.
   * @throws HeaderMutationDisallowedException if an invalid/reserved header key is encountered, or
   *         if a rule-disallowed mutation is encountered while {@code disallowIsError} is true.
   */
  public HeaderMutations filter(HeaderMutations mutations)
      throws HeaderMutationDisallowedException {
    ImmutableList<HeaderValueOption> allowedHeaders =
        filterCollection(mutations.headers(), option -> option.header().key());
    ImmutableList<String> allowedHeadersToRemove =
        filterCollection(mutations.headersToRemove(), Function.identity());
    return HeaderMutations.create(allowedHeaders, allowedHeadersToRemove);
  }

  private <T> ImmutableList<T> filterCollection(
      Collection<T> items, Function<T, String> keyExtractor)
      throws HeaderMutationDisallowedException {
    ImmutableList.Builder<T> allowed = ImmutableList.builder();
    for (T item : items) {
      String key = keyExtractor.apply(item);
      // Invalid or reserved keys are validation errors rather than rule denials, so fail closed
      // unconditionally regardless of disallowIsError or configured mutation rules.
      if (HeaderValueValidationUtils.isDisallowed(key)) {
        throw new HeaderMutationDisallowedException(
            "Invalid or disallowed header key for mutation: " + key);
      }
      if (isHeaderMutationAllowed(key)) {
        allowed.add(item);
      } else if (mutationRules.disallowIsError()) {
        throw new HeaderMutationDisallowedException("Header mutation disallowed: " + key);
      }
    }
    return allowed.build();
  }

  private boolean isHeaderMutationAllowed(String headerName) {
    if (mutationRules.disallowAll()) {
      return false;
    }
    if (mutationRules.disallowExpression().isPresent()
        && mutationRules.disallowExpression().get().matcher(headerName).matches()) {
      return false;
    }
    if (mutationRules.allowExpression().isPresent()) {
      return mutationRules.allowExpression().get().matcher(headerName).matches();
    }
    return true;
  }
}
