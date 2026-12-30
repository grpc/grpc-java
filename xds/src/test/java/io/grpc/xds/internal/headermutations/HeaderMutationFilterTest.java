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

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.protobuf.ByteString;
import com.google.re2j.Pattern;
import io.grpc.Status;
import io.grpc.xds.internal.grpcservice.HeaderValue;
import io.grpc.xds.internal.grpcservice.HeaderValueValidationUtils;
import io.grpc.xds.internal.headermutations.HeaderValueOption.HeaderAppendAction;
import java.util.Optional;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class HeaderMutationFilterTest {
  private static HeaderValueOption header(String key, String value) {
    return HeaderValueOption.create(HeaderValue.create(key, value),
        HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD);
  }

  private static HeaderValueOption binaryHeader(String key, String value) {
    return HeaderValueOption.create(HeaderValue.create(key, ByteString.copyFromUtf8(value)),
        HeaderAppendAction.APPEND_IF_EXISTS_OR_ADD);
  }

  @Test
  public void filter_validationRules_allowsValidHeadersWithoutRules() throws Exception {
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.empty());
    String maxLengthKey =
        new String(new char[HeaderValueValidationUtils.MAX_HEADER_LENGTH]).replace('\0', 'a');
    HeaderMutations mutations = HeaderMutations.create(
        ImmutableList.of(
            header("add-key", "add-value"),
            header("resp-add-key", "resp-add-value"),
            header("user-agent", "new-agent"),
            header("valid-key-lower", "value"),
            binaryHeader("x-data-bin", "binary-value"),
            header(maxLengthKey, "value")),
        ImmutableList.of("remove-key", "lower-remove", "x-data-bin", maxLengthKey));

    HeaderMutations filtered = filter.filter(mutations);

    assertThat(filtered.headersToRemove())
        .containsExactly("remove-key", "lower-remove", "x-data-bin", maxLengthKey);
    assertThat(filtered.headers()).containsExactly(
        header("add-key", "add-value"), header("resp-add-key", "resp-add-value"),
        header("user-agent", "new-agent"), header("valid-key-lower", "value"),
        binaryHeader("x-data-bin", "binary-value"), header(maxLengthKey, "value"));
  }

  @Test
  public void filter_rejectsReservedPseudoHeaders() {
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.empty());

    HeaderMutationDisallowedException addAuthority = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header("x-valid", "v"), header(":authority", "new-authority")),
            ImmutableList.of("x-valid-remove"))));
    assertThat(addAuthority.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(addAuthority.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: :authority");

    HeaderMutationDisallowedException addBinPseudo = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(binaryHeader(":grpc-trace-bin", "binary-value")),
            ImmutableList.of())));
    assertThat(addBinPseudo.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(addBinPseudo.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: :grpc-trace-bin");

    HeaderMutationDisallowedException removePath = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header("x-valid", "v")),
            ImmutableList.of("x-valid-remove", ":path"))));
    assertThat(removePath.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(removePath.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: :path");
  }

  @Test
  public void filter_rejectsHostAndGrpcPrefixHeaders() {
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.empty());

    HeaderMutationDisallowedException addHost = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header("host", "new-host")), ImmutableList.of())));
    assertThat(addHost.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(addHost.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: host");

    HeaderMutationDisallowedException addGrpcPrefix = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header("grpc-", "value")), ImmutableList.of())));
    assertThat(addGrpcPrefix.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(addGrpcPrefix.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: grpc-");

    HeaderMutationDisallowedException addGrpcBin = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(binaryHeader("grpc-trace-bin", "binary-value")),
            ImmutableList.of())));
    assertThat(addGrpcBin.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(addGrpcBin.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: grpc-trace-bin");

    HeaderMutationDisallowedException removeGrpc = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(), ImmutableList.of("grpc-timeout"))));
    assertThat(removeGrpc.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(removeGrpc.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: grpc-timeout");
  }

  @Test
  public void filter_rejectsInvalidSyntaxAndLengthKeys() {
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.empty());

    HeaderMutationDisallowedException addUpper = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header("Valid-Key", "value")), ImmutableList.of())));
    assertThat(addUpper.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: Valid-Key");

    HeaderMutationDisallowedException addBadChar = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header("bad key", "value")), ImmutableList.of())));
    assertThat(addBadChar.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: bad key");

    HeaderMutationDisallowedException addBareBin = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(binaryHeader("-bin", "binary-value")), ImmutableList.of())));
    assertThat(addBareBin.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: -bin");

    HeaderMutationDisallowedException removeEmpty = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(ImmutableList.of(), ImmutableList.of(""))));
    assertThat(removeEmpty.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: ");

    String overLimitKey =
        new String(new char[HeaderValueValidationUtils.MAX_HEADER_LENGTH + 1]).replace('\0', 'a');
    HeaderMutationDisallowedException removeTooLong = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(
            HeaderMutations.create(ImmutableList.of(), ImmutableList.of(overLimitKey))));
    assertThat(removeTooLong.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: " + overLimitKey);
  }

  @Test
  public void filter_invalidKeyThrows_withDisallowIsErrorTrue() {
    HeaderMutationFilter filter = new HeaderMutationFilter(
        Optional.of(HeaderMutationRulesConfig.builder().disallowIsError(true).build()));

    HeaderMutationDisallowedException addEx = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header("x-valid", "v"), header(":authority", "bad")),
            ImmutableList.of("x-valid-remove"))));
    assertThat(addEx.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(addEx.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: :authority");

    HeaderMutationDisallowedException removeEx = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header("x-valid", "v")),
            ImmutableList.of("x-valid-remove", "grpc-timeout"))));
    assertThat(removeEx.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(removeEx.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: grpc-timeout");
  }

  @Test
  public void filter_invalidKeyThrows_withAllowAllAndDisallowIsErrorFalse() {
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(
        HeaderMutationRulesConfig.builder()
            .allowExpression(Pattern.compile(".*")).disallowIsError(false).build()));

    HeaderMutationDisallowedException addEx = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header("x-valid", "v"), header(":authority", "bad")),
            ImmutableList.of("x-valid-remove"))));
    assertThat(addEx.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: :authority");

    HeaderMutationDisallowedException removeEx = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header("x-valid", "v")),
            ImmutableList.of("x-valid-remove", "grpc-timeout"))));
    assertThat(removeEx.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: grpc-timeout");
  }

  @Test
  public void filter_invalidKeyThrows_withDisallowAllAndDisallowIsErrorFalse() {
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(
        HeaderMutationRulesConfig.builder().disallowAll(true).disallowIsError(false).build()));

    HeaderMutationDisallowedException addEx = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header("x-valid", "v"), header(":authority", "bad")),
            ImmutableList.of("x-valid-remove"))));
    assertThat(addEx.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: :authority");

    HeaderMutationDisallowedException removeEx = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header("x-valid", "v")),
            ImmutableList.of("x-valid-remove", "grpc-timeout"))));
    assertThat(removeEx.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: grpc-timeout");
  }

  @Test
  public void filter_invalidKeyThrows_withDisallowAllExprAndDisallowIsErrorFalse() {
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(
        HeaderMutationRulesConfig.builder()
            .disallowExpression(Pattern.compile(".*")).disallowIsError(false).build()));

    HeaderMutationDisallowedException addEx = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header("x-valid", "v"), header(":authority", "bad")),
            ImmutableList.of("x-valid-remove"))));
    assertThat(addEx.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: :authority");

    HeaderMutationDisallowedException removeEx = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header("x-valid", "v")),
            ImmutableList.of("x-valid-remove", "grpc-timeout"))));
    assertThat(removeEx.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: grpc-timeout");
  }

  @Test
  public void filter_invalidKeyThrows_withDisallowAllAndDisallowIsErrorTrue() {
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(
        HeaderMutationRulesConfig.builder().disallowAll(true).disallowIsError(true).build()));

    HeaderMutationDisallowedException addEx = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header(":authority", "bad")), ImmutableList.of())));
    assertThat(addEx.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: :authority");

    HeaderMutationDisallowedException removeEx = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(), ImmutableList.of("grpc-timeout"))));
    assertThat(removeEx.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: grpc-timeout");
  }

  private static void assertRuleDisallowed(
      HeaderMutationFilter filter, String addKey, String removeKey) {
    HeaderMutationDisallowedException addEx = assertThrows(
        "Expected rule denial for add key=" + addKey,
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header(addKey, "value")), ImmutableList.of())));
    assertWithMessage("add key=%s", addKey).that(addEx.getStatus().getCode())
        .isEqualTo(Status.Code.INTERNAL);
    assertWithMessage("add key=%s", addKey).that(addEx.getStatus().getDescription())
        .isEqualTo("Header mutation disallowed: " + addKey);

    HeaderMutationDisallowedException removeEx = assertThrows(
        "Expected rule denial for remove key=" + removeKey,
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(), ImmutableList.of(removeKey))));
    assertWithMessage("remove key=%s", removeKey).that(removeEx.getStatus().getCode())
        .isEqualTo(Status.Code.INTERNAL);
    assertWithMessage("remove key=%s", removeKey).that(removeEx.getStatus().getDescription())
        .isEqualTo("Header mutation disallowed: " + removeKey);
  }


  @Test
  public void filter_mutationRules_disallowAll_dropsAll() throws Exception {
    HeaderMutationRulesConfig rules = HeaderMutationRulesConfig.builder().disallowAll(true).build();
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(rules));
    HeaderMutations mutations = HeaderMutations.create(
        ImmutableList.of(header("add-key", "add-value"), header("resp-add-key", "resp-add-value")),
        ImmutableList.of("remove-key"));

    HeaderMutations filtered = filter.filter(mutations);

    assertThat(filtered.headers()).isEmpty();
    assertThat(filtered.headersToRemove()).isEmpty();
  }

  @Test
  public void filter_mutationRules_disallowAll_throws() {
    HeaderMutationRulesConfig rules =
        HeaderMutationRulesConfig.builder().disallowAll(true).disallowIsError(true).build();
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(rules));
    assertRuleDisallowed(filter, "add-key", "remove-key");
  }

  @Test
  public void filter_mutationRules_disallowAllWithDisallowIsError_allowsEmptyMutations()
      throws Exception {
    HeaderMutationRulesConfig rules =
        HeaderMutationRulesConfig.builder().disallowAll(true).disallowIsError(true).build();
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(rules));

    HeaderMutations filtered = filter.filter(HeaderMutations.EMPTY_MUTATIONS);

    assertThat(filtered).isEqualTo(HeaderMutations.EMPTY_MUTATIONS);
  }

  @Test
  public void filter_mutationRules_disallowIsError_allowsPermittedMutations() throws Exception {
    HeaderMutationRulesConfig rules = HeaderMutationRulesConfig.builder()
        .allowExpression(Pattern.compile("^x-allowed-.*"))
        .disallowExpression(Pattern.compile("^x-allowed-secret-.*"))
        .disallowIsError(true)
        .build();
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(rules));
    HeaderMutations mutations = HeaderMutations.create(
        ImmutableList.of(header("x-allowed-ok", "value")),
        ImmutableList.of("x-allowed-remove"));

    assertThat(filter.filter(mutations)).isEqualTo(mutations);
  }

  @Test
  public void filter_shortCircuitsOnFirstFailingEntryInOrder() {
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(
        HeaderMutationRulesConfig.builder().disallowAll(true).disallowIsError(true).build()));

    HeaderMutationDisallowedException ruleFirst = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header("x-valid", "value"), header(":authority", "bad")),
            ImmutableList.of("grpc-timeout"))));
    assertThat(ruleFirst.getStatus().getDescription())
        .isEqualTo("Header mutation disallowed: x-valid");

    HeaderMutationDisallowedException invalidFirst = assertThrows(
        HeaderMutationDisallowedException.class,
        () -> filter.filter(HeaderMutations.create(
            ImmutableList.of(header(":authority", "bad")),
            ImmutableList.of("x-valid-remove"))));
    assertThat(invalidFirst.getStatus().getDescription())
        .isEqualTo("Invalid or disallowed header key for mutation: :authority");
  }


  @Test
  public void filter_mutationRules_disallowExpression_dropsMatching() throws Exception {
    HeaderMutationRulesConfig rules = HeaderMutationRulesConfig.builder()
        .disallowExpression(Pattern.compile("^x-private-.*")).build();
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(rules));
    HeaderMutations mutations = HeaderMutations.create(
        ImmutableList.of(header("x-public", "value"), header("x-private-key", "value"),
            header("x-public-resp", "value"), header("x-private-resp", "value")),
        ImmutableList.of("x-public-remove", "x-private-remove"));

    HeaderMutations filtered = filter.filter(mutations);

    assertThat(filtered.headersToRemove()).containsExactly("x-public-remove");
    assertThat(filtered.headers()).containsExactly(header("x-public", "value"),
            header("x-public-resp", "value"));
  }

  @Test
  public void filter_mutationRules_disallowExpression_throws() {
    HeaderMutationRulesConfig rules = HeaderMutationRulesConfig.builder()
        .disallowExpression(Pattern.compile("^x-private-.*")).disallowIsError(true).build();
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(rules));
    assertRuleDisallowed(filter, "x-private-key", "x-private-remove");
  }


  @Test
  public void filter_mutationRules_disallowAllOverridesAllowExpression() throws Exception {
    HeaderMutationRulesConfig rules = HeaderMutationRulesConfig.builder()
        .disallowAll(true)
        .allowExpression(Pattern.compile("^x-allowed-.*"))
        .build();
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(rules));
    HeaderMutations mutations = HeaderMutations.create(
        ImmutableList.of(header("x-allowed-key", "value"), header("not-allowed", "value")),
        ImmutableList.of("x-allowed-remove", "not-allowed-remove"));

    HeaderMutations filtered = filter.filter(mutations);

    assertThat(filtered.headers()).isEmpty();
    assertThat(filtered.headersToRemove()).isEmpty();
  }

  @Test
  public void filter_mutationRules_disallowExpressionOverridesAllowExpression() throws Exception {
    HeaderMutationRulesConfig rules = HeaderMutationRulesConfig.builder()
        .allowExpression(Pattern.compile("^x-allowed-.*"))
        .disallowExpression(Pattern.compile("^x-allowed-but-disallowed-.*"))
        .build();
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(rules));
    HeaderMutations mutations = HeaderMutations.create(
        ImmutableList.of(
            header("x-allowed-key", "value"),
            header("x-allowed-but-disallowed-key", "value"),
            header("other-key", "value")),
        ImmutableList.of("x-allowed-remove", "x-allowed-but-disallowed-remove", "other-remove"));

    HeaderMutations filtered = filter.filter(mutations);

    assertThat(filtered.headers()).containsExactly(header("x-allowed-key", "value"));
    assertThat(filtered.headersToRemove()).containsExactly("x-allowed-remove");
  }

  @Test
  public void filter_mutationRules_disallowAllOverridesAllowExpression_throws() {
    HeaderMutationRulesConfig rules = HeaderMutationRulesConfig.builder()
        .disallowAll(true)
        .allowExpression(Pattern.compile("^x-allowed-.*"))
        .disallowIsError(true)
        .build();
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(rules));
    assertRuleDisallowed(filter, "x-allowed-key", "x-allowed-remove");
  }

  @Test
  public void filter_mutationRules_disallowExpressionOverridesAllowExpression_throws() {
    HeaderMutationRulesConfig rules = HeaderMutationRulesConfig.builder()
        .allowExpression(Pattern.compile("^x-allowed-.*"))
        .disallowExpression(Pattern.compile("^x-allowed-but-disallowed-.*"))
        .disallowIsError(true)
        .build();
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(rules));
    assertRuleDisallowed(
        filter, "x-allowed-but-disallowed-key", "x-allowed-but-disallowed-remove");
  }

  @Test
  public void filter_mutationRules_allowExpression_actsAsAllowlist() throws Exception {
    HeaderMutationRulesConfig rules = HeaderMutationRulesConfig.builder()
        .allowExpression(Pattern.compile("^x-allowed-.*"))
        .build();
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(rules));
    HeaderMutations mutations = HeaderMutations.create(
        ImmutableList.of(header("x-allowed-key", "value"), header("other-key", "value")),
        ImmutableList.of("x-allowed-remove", "other-remove"));

    HeaderMutations filtered = filter.filter(mutations);

    assertThat(filtered.headers()).containsExactly(header("x-allowed-key", "value"));
    assertThat(filtered.headersToRemove()).containsExactly("x-allowed-remove");
  }

  @Test
  public void filter_mutationRules_allowExpression_throwsOnNonMatch() {
    HeaderMutationRulesConfig rules = HeaderMutationRulesConfig.builder()
        .allowExpression(Pattern.compile("^x-allowed-.*"))
        .disallowIsError(true)
        .build();
    HeaderMutationFilter filter = new HeaderMutationFilter(Optional.of(rules));
    assertRuleDisallowed(filter, "other-key", "other-remove");
  }

  @Test
  public void filter_mutationRules_expressionsRequireFullMatch() throws Exception {
    HeaderMutationRulesConfig allowRules = HeaderMutationRulesConfig.builder()
        .allowExpression(Pattern.compile("x-allowed"))
        .build();
    HeaderMutationFilter allowFilter = new HeaderMutationFilter(Optional.of(allowRules));
    HeaderMutations allowFiltered = allowFilter.filter(HeaderMutations.create(
        ImmutableList.of(
            header("x-allowed", "v"),
            header("x-allowed-extra", "v"),
            header("prefix-x-allowed", "v")),
        ImmutableList.of("x-allowed", "x-allowed-extra", "prefix-x-allowed")));
    assertThat(allowFiltered.headers()).containsExactly(header("x-allowed", "v"));
    assertThat(allowFiltered.headersToRemove()).containsExactly("x-allowed");

    HeaderMutationRulesConfig disallowRules = HeaderMutationRulesConfig.builder()
        .disallowExpression(Pattern.compile("x-disallowed"))
        .build();
    HeaderMutationFilter disallowFilter = new HeaderMutationFilter(Optional.of(disallowRules));
    HeaderMutations disallowFiltered = disallowFilter.filter(HeaderMutations.create(
        ImmutableList.of(
            header("x-disallowed", "v"),
            header("x-disallowed-extra", "v"),
            header("prefix-x-disallowed", "v")),
        ImmutableList.of("x-disallowed", "x-disallowed-extra", "prefix-x-disallowed")));
    assertThat(disallowFiltered.headers()).containsExactly(
        header("x-disallowed-extra", "v"), header("prefix-x-disallowed", "v"));
    assertThat(disallowFiltered.headersToRemove()).containsExactly(
        "x-disallowed-extra", "prefix-x-disallowed");
  }
}
