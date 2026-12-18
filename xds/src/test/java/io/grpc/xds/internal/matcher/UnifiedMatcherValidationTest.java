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

package io.grpc.xds.internal.matcher;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.fail;

import com.github.xds.core.v3.TypedExtensionConfig;
import com.github.xds.type.matcher.v3.Matcher;
import com.google.protobuf.Any;
import io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class UnifiedMatcherValidationTest {

  @Test
  public void actionParser_transformsLeavesAndForEachActionVisitsAll() {
    TypedExtensionConfig headerInput = TypedExtensionConfig.newBuilder()
        .setTypedConfig(Any.pack(
            HttpRequestHeaderMatchInput.newBuilder().setHeaderName("x-key").build()))
        .build();
    Matcher nestedPrefixTree = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput)
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("/a", Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("prefix-a")).build())
                .putMap("/a/b", Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("prefix-ab")).build())))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("nested-fallback")))
        .build();
    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput)
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("exact", Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("exact-action")).build())
                .putMap("nested",
                    Matcher.OnMatch.newBuilder().setMatcher(nestedPrefixTree).build())))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("top-fallback")))
        .build();

    UnifiedMatcher<String> matcher = UnifiedMatcher.fromProto(
        proto, /* allowKeepMatching= */ false, /* allowEmptyMatcher= */ false,
        TypedExtensionConfig::getName);

    List<String> visited = new ArrayList<>();
    matcher.forEachAction(visited::add);
    assertThat(visited)
        .containsExactly("exact-action", "prefix-a", "prefix-ab", "nested-fallback",
            "top-fallback");

    MatchResult<String> result = matcher.match(MatchContext.newBuilder().build());
    assertThat(result.matched).isTrue();
    assertThat(result.actions).containsExactly("top-fallback");

    // MatcherList + onNoMatch traversal.
    Matcher listProto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                    .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                        .setInput(headerInput)
                        .setValueMatch(com.github.xds.type.matcher.v3.StringMatcher.newBuilder()
                            .setExact("v"))))
                .setOnMatch(Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("list-action")))))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("list-fallback")))
        .build();
    List<String> listVisited = new ArrayList<>();
    UnifiedMatcher.fromProto(listProto, false, false, TypedExtensionConfig::getName)
        .forEachAction(listVisited::add);
    assertThat(listVisited).containsExactly("list-action", "list-fallback").inOrder();

    // NoOpMatcher traversal.
    Matcher noopProto = Matcher.newBuilder()
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("noop-action")))
        .build();
    List<String> noopVisited = new ArrayList<>();
    UnifiedMatcher.fromProto(noopProto, true, true, TypedExtensionConfig::getName)
        .forEachAction(noopVisited::add);
    assertThat(noopVisited).containsExactly("noop-action");
  }

  @Test
  public void actionParser_nullReturn_throwsNpe() {
    Matcher proto = Matcher.newBuilder()
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("action")))
        .build();
    assertThrows(NullPointerException.class, () ->
        UnifiedMatcher.fromProto(
            proto, /* allowKeepMatching= */ true, /* allowEmptyMatcher= */ true, action -> null));
  }

  @Test
  public void allowEmptyMatcherFalse_rejectsEmptyMatcherInEveryPosition() {
    TypedExtensionConfig headerInput = TypedExtensionConfig.newBuilder()
        .setTypedConfig(Any.pack(
            HttpRequestHeaderMatchInput.newBuilder().setHeaderName("x-key").build()))
        .build();
    Matcher.OnMatch okAction = Matcher.OnMatch.newBuilder()
        .setAction(TypedExtensionConfig.newBuilder().setName("ok"))
        .build();
    Matcher empty = Matcher.getDefaultInstance();
    Matcher onNoMatchOnly = Matcher.newBuilder().setOnNoMatch(okAction).build();
    Matcher.OnMatch nestedEmpty = Matcher.OnMatch.newBuilder().setMatcher(onNoMatchOnly).build();
    Matcher inList = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                    .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                        .setInput(headerInput)
                        .setValueMatch(com.github.xds.type.matcher.v3.StringMatcher.newBuilder()
                            .setExact("v"))))
                .setOnMatch(nestedEmpty)))
        .build();
    Matcher inExactTree = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput)
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder().putMap("k", nestedEmpty)))
        .build();
    Matcher inPrefixTree = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput)
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder().putMap("p", nestedEmpty)))
        .build();
    Matcher inOnNoMatch = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput)
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder().putMap("k", okAction)))
        .setOnNoMatch(nestedEmpty)
        .build();

    for (Matcher invalid : Arrays.asList(
        empty, onNoMatchOnly, inList, inExactTree, inPrefixTree, inOnNoMatch)) {
      IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
          UnifiedMatcher.fromProto(
              invalid, /* allowKeepMatching= */ true, /* allowEmptyMatcher= */ false, a -> a));
      assertThat(e).hasMessageThat().contains("xds_matcher: no matcher_list or matcher_tree");
    }
  }

  @Test
  public void allowKeepMatchingFalse_rejectsKeepMatchingInEveryPosition() {
    TypedExtensionConfig headerInput = TypedExtensionConfig.newBuilder()
        .setTypedConfig(Any.pack(
            HttpRequestHeaderMatchInput.newBuilder().setHeaderName("x-key").build()))
        .build();
    Matcher.OnMatch okAction = Matcher.OnMatch.newBuilder()
        .setAction(TypedExtensionConfig.newBuilder().setName("ok"))
        .build();
    Matcher.OnMatch badAction = Matcher.OnMatch.newBuilder()
        .setKeepMatching(true)
        .setAction(TypedExtensionConfig.newBuilder().setName("bad"))
        .build();
    Matcher.MatcherList.Predicate predicate = Matcher.MatcherList.Predicate.newBuilder()
        .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
            .setInput(headerInput)
            .setValueMatch(com.github.xds.type.matcher.v3.StringMatcher.newBuilder().setExact("v")))
        .build();
    Matcher validList = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(predicate)
                .setOnMatch(okAction)))
        .build();
    Matcher inList = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(predicate)
                .setOnMatch(badAction)))
        .build();
    Matcher inExactTree = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput)
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder().putMap("k", badAction)))
        .build();
    Matcher inPrefixTree = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput)
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder().putMap("p", badAction)))
        .build();
    Matcher inOnNoMatch = validList.toBuilder().setOnNoMatch(badAction).build();
    Matcher onNestedMatcher = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput)
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("k", Matcher.OnMatch.newBuilder()
                    .setKeepMatching(true)
                    .setMatcher(validList)
                    .build())))
        .build();
    Matcher deeplyNested = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(predicate)
                .setOnMatch(Matcher.OnMatch.newBuilder().setMatcher(inPrefixTree))))
        .build();
    Matcher inNoOp = Matcher.newBuilder().setOnNoMatch(badAction).build();

    for (Matcher invalid : Arrays.asList(
        inList, inExactTree, inPrefixTree, inOnNoMatch, onNestedMatcher, deeplyNested, inNoOp)) {
      IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
          UnifiedMatcher.fromProto(
              invalid, /* allowKeepMatching= */ false, /* allowEmptyMatcher= */ true, a -> a));
      assertThat(e).hasMessageThat().contains("keep_matching is not permitted");
    }
  }

  @Test
  public void recursionLimit_validation_should_fail_at_parse_time() {
    Matcher current = Matcher.newBuilder()
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("leaf")))
        .build();

    for (int i = 0; i < 20; i++) {
      Matcher wrapper = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                  .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                      .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                          .setCustomMatch(TypedExtensionConfig.newBuilder().setName("dummy")))) 
                  .setOnMatch(Matcher.OnMatch.newBuilder().setMatcher(current)))) 
          .build();
      current = wrapper;
    }
    
    try {
      UnifiedMatcher.fromProto(current);
      fail("Should have thrown IllegalArgumentException for depth > 16");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("exceeds limit");
    }
  }

  @Test
  public void recursionLimit_boundaryAndRejectsBeforeParsingEarlierSibling() {
    TypedExtensionConfig headerInput = TypedExtensionConfig.newBuilder()
        .setTypedConfig(Any.pack(
            HttpRequestHeaderMatchInput.newBuilder().setHeaderName("k").build()))
        .build();
    Matcher.MatcherList.Predicate predicate = Matcher.MatcherList.Predicate.newBuilder()
        .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
            .setInput(headerInput)
            .setValueMatch(com.github.xds.type.matcher.v3.StringMatcher
                .newBuilder().setExact("exact")))
        .build();
    Matcher depth16 = Matcher.newBuilder()
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("leaf")))
        .build();
    for (int i = 0; i < 16; i++) {
      depth16 = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                  .setPredicate(predicate)
                  .setOnMatch(Matcher.OnMatch.newBuilder().setMatcher(depth16))))
          .build();
    }
    // Depth 16 succeeds.
    assertThat(UnifiedMatcher.fromProto(depth16)).isNotNull();

    // Depth 17 throws exact message.
    Matcher depth17 = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(predicate)
                .setOnMatch(Matcher.OnMatch.newBuilder().setMatcher(depth16))))
        .build();
    IllegalArgumentException depth17Error = assertThrows(
        IllegalArgumentException.class, () -> UnifiedMatcher.fromProto(depth17));
    assertThat(depth17Error).hasMessageThat().isEqualTo("Matcher tree depth exceeds limit of 16");

    // Rule 0 has an action and rule 1 nests 17 levels deep: depth check must fail before
    // actionParser is invoked on rule 0.
    Matcher siblingBeforeTooDeep = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(predicate)
                .setOnMatch(Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("early"))))
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(predicate)
                .setOnMatch(Matcher.OnMatch.newBuilder().setMatcher(depth16))))
        .build();
    AtomicInteger parseCalls = new AtomicInteger();
    IllegalArgumentException siblingError = assertThrows(IllegalArgumentException.class, () ->
        UnifiedMatcher.fromProto(
            siblingBeforeTooDeep,
            /* allowKeepMatching= */ true,
            /* allowEmptyMatcher= */ true,
            action -> {
              parseCalls.incrementAndGet();
              return action;
            }));
    assertThat(siblingError).hasMessageThat().isEqualTo("Matcher tree depth exceeds limit of 16");
    assertThat(parseCalls.get()).isEqualTo(0);
  }

  @Test
  public void predicate_missingType_throws() {
    Matcher.MatcherList.Predicate proto = Matcher.MatcherList.Predicate.getDefaultInstance();
    try {
      PredicateEvaluator.fromProto(proto);
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("Predicate must have one of");
    }
  }

  @Test
  public void singlePredicate_unsupportedCustomMatcher_throws() {
    Matcher.MatcherList.Predicate proto = Matcher.MatcherList.Predicate.newBuilder()
        .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder().setTypedConfig(Any.pack(
                com.github.xds.type.matcher.v3.HttpAttributesCelMatchInput.getDefaultInstance())))
            .setCustomMatch(TypedExtensionConfig.newBuilder().setTypedConfig(
                Any.pack(com.google.protobuf.Empty.getDefaultInstance()))))
        .build();
    try {
      PredicateEvaluator.fromProto(proto);
      fail("Should have thrown");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("Unsupported custom_match matcher");
    }
  }

  @Test
  public void singlePredicate_missingInput_throws() {
    Matcher.MatcherList.Predicate proto = Matcher.MatcherList.Predicate.newBuilder()
        .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
            .setValueMatch(
                com.github.xds.type.matcher.v3.StringMatcher.newBuilder().setExact("foo")))
        .build();
    try {
      PredicateEvaluator.fromProto(proto);
      fail("Should have thrown");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("SinglePredicate must have input");
    }
  }

  @Test
  public void singlePredicate_missingMatcher_throws() {
    Matcher.MatcherList.Predicate proto = Matcher.MatcherList.Predicate.newBuilder()
        .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder().setTypedConfig(Any.pack(
                com.github.xds.type.matcher.v3.HttpAttributesCelMatchInput.getDefaultInstance()))))
        .build();
    try {
      PredicateEvaluator.fromProto(proto);
      fail("Should have thrown");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains(
          "SinglePredicate must have either value_match or custom_match");
    }
  }

  @Test
  public void orMatcher_tooFewPredicates_throws() {
    Matcher.MatcherList.Predicate.PredicateList protoList = 
        Matcher.MatcherList.Predicate.PredicateList.newBuilder()
        .addPredicate(Matcher.MatcherList.Predicate.newBuilder().setSinglePredicate(
            Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                .setInput(TypedExtensionConfig.newBuilder().setName("i"))
                .setValueMatch(
                    com.github.xds.type.matcher.v3.StringMatcher.newBuilder().setExact("v"))))
        .build();
    Matcher.MatcherList.Predicate proto = Matcher.MatcherList.Predicate.newBuilder()
        .setOrMatcher(protoList)
        .build();
    try {
      PredicateEvaluator.fromProto(proto);
      fail("Should have thrown");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("OrMatcher must have at least 2 predicates");
    }
  }

  @Test
  public void andMatcher_tooFewPredicates_throws() {
    Matcher.MatcherList.Predicate.PredicateList proto = 
        Matcher.MatcherList.Predicate.PredicateList.newBuilder()
        .addPredicate(Matcher.MatcherList.Predicate.newBuilder().setSinglePredicate(
            Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                .setInput(TypedExtensionConfig.newBuilder().setName("i"))
                .setValueMatch(
                    com.github.xds.type.matcher.v3.StringMatcher.newBuilder().setExact("v"))))
        .build();
    try {
      PredicateEvaluator.fromProto(
          Matcher.MatcherList.Predicate.newBuilder().setAndMatcher(proto).build());
      fail("Should have thrown");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("AndMatcher must have at least 2 predicates");
    }
  }

  @Test
  public void matcherTree_emptyMap_throws() {
    // Empty exact match map
    try {
      UnifiedMatcher.fromProto(Matcher.newBuilder()
          .setMatcherTree(Matcher.MatcherTree.newBuilder()
              .setInput(TypedExtensionConfig.newBuilder()
                  .setTypedConfig(Any.pack(
                      io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput.newBuilder()
                          .setHeaderName("key").build())))
              .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder())) // Empty map
          .build());
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("exact_match_map must contain at least one entry");
    }

    // Empty prefix match map
    try {
      UnifiedMatcher.fromProto(Matcher.newBuilder()
          .setMatcherTree(Matcher.MatcherTree.newBuilder()
              .setInput(TypedExtensionConfig.newBuilder()
                  .setTypedConfig(Any.pack(
                      io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput.newBuilder()
                          .setHeaderName("key").build())))
              .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder())) // Empty map
          .build());
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("prefix_match_map must contain at least one entry");
    }
  }

  @Test
  public void stringMatcher_emptyPatterns_throws() {
    // Empty Prefix
    try {
      UnifiedMatcher.fromProto(Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                  .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                      .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                          .setInput(TypedExtensionConfig.newBuilder()
                              .setTypedConfig(Any.pack(
                                  io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput
                                      .newBuilder()
                                      .setHeaderName("k").build())))
                          .setValueMatch(com.github.xds.type.matcher.v3.StringMatcher.newBuilder()
                              .setPrefix(""))))
                   .setOnMatch(Matcher.OnMatch.newBuilder()
                       .setAction(TypedExtensionConfig.newBuilder().setName("action")))))
          .build());
      fail("Should have thrown IllegalArgumentException for empty prefix");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("prefix (match_pattern) must be non-empty");
    }

    // Empty Suffix
    try {
      UnifiedMatcher.fromProto(Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                  .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                      .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                          .setInput(TypedExtensionConfig.newBuilder()
                              .setTypedConfig(Any.pack(
                                  io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput
                                      .newBuilder()
                                      .setHeaderName("k").build())))
                          .setValueMatch(com.github.xds.type.matcher.v3.StringMatcher.newBuilder()
                              .setSuffix(""))))
                   .setOnMatch(Matcher.OnMatch.newBuilder()
                       .setAction(TypedExtensionConfig.newBuilder().setName("action")))))
          .build());
      fail("Should have thrown IllegalArgumentException for empty suffix");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("suffix (match_pattern) must be non-empty");
    }

    // Empty Contains
    try {
      UnifiedMatcher.fromProto(Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                  .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                      .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                          .setInput(TypedExtensionConfig.newBuilder()
                              .setTypedConfig(Any.pack(
                                  io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput
                                      .newBuilder()
                                      .setHeaderName("k").build())))
                          .setValueMatch(com.github.xds.type.matcher.v3.StringMatcher.newBuilder()
                              .setContains(""))))
                   .setOnMatch(Matcher.OnMatch.newBuilder()
                       .setAction(TypedExtensionConfig.newBuilder().setName("action")))))
          .build());
      fail("Should have thrown IllegalArgumentException for empty contains");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("contains (match_pattern) must be non-empty");
    }

    // Empty Regex
    try {
      UnifiedMatcher.fromProto(Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                  .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                      .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                          .setInput(TypedExtensionConfig.newBuilder()
                              .setTypedConfig(Any.pack(
                                  io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput
                                      .newBuilder()
                                      .setHeaderName("k").build())))
                          .setValueMatch(com.github.xds.type.matcher.v3.StringMatcher.newBuilder()
                              .setSafeRegex(com.github.xds.type.matcher.v3.RegexMatcher.newBuilder()
                                  .setRegex("")))))
                   .setOnMatch(Matcher.OnMatch.newBuilder()
                       .setAction(TypedExtensionConfig.newBuilder().setName("action")))))
          .build());
      fail("Should have thrown IllegalArgumentException for empty regex");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("regex (match_pattern) must be non-empty");
    }
  }

  @Test
  public void resolveInput_malformedProto_throws() {
    TypedExtensionConfig config = TypedExtensionConfig.newBuilder()
        .setTypedConfig(com.google.protobuf.Any.newBuilder()
            .setTypeUrl("type.googleapis.com/envoy.type.matcher.v3.HttpRequestHeaderMatchInput")
            .setValue(com.google.protobuf.ByteString.copyFromUtf8("invalid-bytes"))
            .build())
        .build();
    try {
      UnifiedMatcher.resolveInput(config);
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("Invalid input config");
    }
  }

  @Test
  public void matchInput_headerName_invalidCharacters_throws() {
    io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput proto = 
        io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput.newBuilder()
        .setHeaderName("invalid$header")
        .build();
    TypedExtensionConfig config = TypedExtensionConfig.newBuilder()
        .setTypedConfig(com.google.protobuf.Any.pack(proto))
        .build();
    try {
      UnifiedMatcher.resolveInput(config);
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("Invalid header name");
    }
  }
  
  @Test
  public void checkRecursionDepth_nestedInTree_throws() {
    Matcher current = Matcher.newBuilder().build();
    for (int i = 0; i < 17; i++) {
      current = Matcher.newBuilder()
          .setMatcherTree(Matcher.MatcherTree.newBuilder()
              .setInput(TypedExtensionConfig.newBuilder()
                  .setTypedConfig(com.google.protobuf.Any.pack(
                      io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput.newBuilder()
                      .setHeaderName("k").build())))
              .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                  .putMap("key", Matcher.OnMatch.newBuilder().setMatcher(current).build())))
          .build();
    }
    try {
      UnifiedMatcher.fromProto(current);
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("exceeds limit");
    }
  }

  @Test
  public void checkRecursionDepth_nestedInPrefixTree_throws() {
    Matcher current = Matcher.newBuilder().build();
    for (int i = 0; i < 17; i++) {
      current = Matcher.newBuilder()
          .setMatcherTree(Matcher.MatcherTree.newBuilder()
              .setInput(TypedExtensionConfig.newBuilder()
                  .setTypedConfig(com.google.protobuf.Any.pack(
                      io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput.newBuilder()
                      .setHeaderName("k").build())))
              .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                  .putMap("prefix", Matcher.OnMatch.newBuilder().setMatcher(current).build())))
          .build();
    }
    try {
      UnifiedMatcher.fromProto(current);
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("exceeds limit");
    }
  }

  @Test
  public void checkRecursionDepth_nestedInOnNoMatch_throws() {
    Matcher current = Matcher.newBuilder().build();
    for (int i = 0; i < 17; i++) {
      current = Matcher.newBuilder()
          .setOnNoMatch(Matcher.OnMatch.newBuilder().setMatcher(current))
          .build();
    }
    try {
      UnifiedMatcher.fromProto(current);
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("exceeds limit");
    }
  }

  @Test
  public void checkRecursionDepth_nestedInOnNoMatch_success() {
    Matcher current = Matcher.newBuilder().build();
    for (int i = 0; i < 5; i++) {
      current = Matcher.newBuilder()
          .setOnNoMatch(Matcher.OnMatch.newBuilder().setMatcher(current))
          .build();
    }
    // This should not throw any exception as the depth (5) is within the limit (16).
    UnifiedMatcher.fromProto(current);
  }

  @Test
  public void checkRecursionDepth_nestedInList_success() {
    Matcher current = Matcher.newBuilder()
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("leaf")))
        .build();

    for (int i = 0; i < 5; i++) {
      current = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                  .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                      .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                          .setInput(TypedExtensionConfig.newBuilder()
                              .setTypedConfig(com.google.protobuf.Any.pack(
                                  io.envoyproxy.envoy.type.matcher.v3
                                      .HttpRequestHeaderMatchInput.newBuilder()
                                      .setHeaderName("k").build())))
                          .setValueMatch(com.github.xds.type.matcher.v3.StringMatcher
                              .newBuilder().setExact("exact")))) 
                  .setOnMatch(Matcher.OnMatch.newBuilder().setMatcher(current)))) 
          .build();
    }
    // This should not throw any exception as the depth (5) is within the limit (16).
    UnifiedMatcher.fromProto(current);
  }

  @Test
  public void checkRecursionDepth_nestedInTree_success() {
    Matcher current = Matcher.newBuilder().build();
    for (int i = 0; i < 5; i++) {
      current = Matcher.newBuilder()
          .setMatcherTree(Matcher.MatcherTree.newBuilder()
              .setInput(TypedExtensionConfig.newBuilder()
                  .setTypedConfig(com.google.protobuf.Any.pack(
                      io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput.newBuilder()
                      .setHeaderName("k").build())))
              .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                  .putMap("key", Matcher.OnMatch.newBuilder().setMatcher(current).build())))
          .build();
    }
    // This should not throw any exception as the depth (5) is within the limit (16).
    UnifiedMatcher.fromProto(current);
  }

  @Test
  public void checkRecursionDepth_nestedInPrefixTree_success() {
    Matcher current = Matcher.newBuilder().build();
    for (int i = 0; i < 5; i++) {
      current = Matcher.newBuilder()
          .setMatcherTree(Matcher.MatcherTree.newBuilder()
              .setInput(TypedExtensionConfig.newBuilder()
                  .setTypedConfig(com.google.protobuf.Any.pack(
                      io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput.newBuilder()
                      .setHeaderName("k").build())))
              .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                  .putMap("prefix", Matcher.OnMatch.newBuilder().setMatcher(current).build())))
          .build();
    }
    // This should not throw any exception as the depth (5) is within the limit (16).
    UnifiedMatcher.fromProto(current);
  }

  @Test
  public void onMatch_empty_throws() {
    Matcher proto = Matcher.newBuilder()
        .setOnNoMatch(Matcher.OnMatch.newBuilder())
        .build();
    
    try {
      UnifiedMatcher.fromProto(proto);
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("OnMatch must have either matcher or action");
    }
  }

  @Test
  public void matcherList_empty_throws() {
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()) 
        .build();
    
    try {
      UnifiedMatcher.fromProto(proto);
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("MatcherList must contain at least one FieldMatcher");
    }
  }

  @Test
  public void stringMatcher_emptySuffix_throws() {
    Matcher.MatcherList.Predicate.SinglePredicate predicate = 
        Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
        .setInput(TypedExtensionConfig.newBuilder()
            .setTypedConfig(Any.pack(
                io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput.newBuilder()
                .setHeaderName("host").build())))
        .setValueMatch(com.github.xds.type.matcher.v3.StringMatcher.newBuilder().setSuffix(""))
        .build();
        
    try {
      PredicateEvaluator.fromProto(
          Matcher.MatcherList.Predicate.newBuilder().setSinglePredicate(predicate).build());
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains(
          "StringMatcher suffix (match_pattern) must be non-empty");
    }
  }

  @Test
  public void stringMatcher_unknownPattern_throws() {
    Matcher.MatcherList.Predicate.SinglePredicate predicate = 
        Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
        .setInput(TypedExtensionConfig.newBuilder()
            .setTypedConfig(Any.pack(
                io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput.newBuilder()
                .setHeaderName("host").build())))
        .setValueMatch(com.github.xds.type.matcher.v3.StringMatcher.getDefaultInstance())
        .build();
        
    try {
      PredicateEvaluator.fromProto(
          Matcher.MatcherList.Predicate.newBuilder().setSinglePredicate(predicate).build());
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("Unknown StringMatcher match pattern");
    }
  }
  
  @Test
  public void headerName_empty_throws() {
    IllegalArgumentException e = org.junit.Assert.assertThrows(IllegalArgumentException.class, () ->
        new HeaderMatchInput(""));
    assertThat(e).hasMessageThat().contains("Header name length must be in range [1, 16384)");
  }

  @Test
  public void headerName_tooLong_throws() {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < 16384; i++) {
      sb.append("a");
    }
    String longHeader = sb.toString();
    IllegalArgumentException e = org.junit.Assert.assertThrows(IllegalArgumentException.class, () ->
        new HeaderMatchInput(longHeader));
    assertThat(e).hasMessageThat().contains("Header name length must be in range [1, 16384)");
  }

  @Test
  public void headerName_uppercase_throws() {
    IllegalArgumentException e = org.junit.Assert.assertThrows(IllegalArgumentException.class, () ->
        new HeaderMatchInput("X-Custom-Header"));
    assertThat(e).hasMessageThat().contains("Header name must be lowercase");
  }

  @Test
  public void headerName_valid() {
    HeaderMatchInput input = new HeaderMatchInput("x-custom-header");
    assertThat(input).isNotNull();
  }
}
