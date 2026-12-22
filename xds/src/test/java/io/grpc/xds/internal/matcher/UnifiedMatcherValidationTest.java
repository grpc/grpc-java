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

import com.github.udpa.udpa.type.v1.TypedStruct;
import com.github.xds.core.v3.TypedExtensionConfig;
import com.github.xds.type.matcher.v3.Matcher;
import com.github.xds.type.matcher.v3.StringMatcher;
import com.google.protobuf.Any;
import io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput;
import io.grpc.Metadata;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class UnifiedMatcherValidationTest {

  @Test
  public void actionParser_transformsLeavesAcrossAllMatcherTypes() {
    TypedExtensionConfig input = headerInput("x-key");
    Matcher nestedPrefix = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder().setInput(input)
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("/a", action("prefix-a", false))
                .putMap("/a/b", action("prefix-ab", false))))
        .setOnNoMatch(action("nested-fallback", false))
        .build();
    Matcher treeProto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder().setInput(input)
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("exact", action("exact-action", false))
                .putMap("nested", nested(nestedPrefix))))
        .setOnNoMatch(action("top-fallback", false))
        .build();
    List<String> visited = new ArrayList<>();
    Function<TypedExtensionConfig, String> recorder = a -> {
      visited.add(a.getName());
      return "parsed:" + a.getName();
    };
    UnifiedMatcher<String> matcher =
        UnifiedMatcher.fromProto(treeProto, /* allowKeepMatching= */ false, recorder);
    assertThat(visited).containsExactly(
        "exact-action", "prefix-a", "prefix-ab", "nested-fallback", "top-fallback");
    MatchResult<String> result = matcher.match(MatchContext.newBuilder().build());
    assertThat(result.matched).isTrue();
    assertThat(result.actions).containsExactly("parsed:top-fallback");

    visited.clear();
    Matcher listProto = listOf(headerPredicate(input, "v"), action("list-action", false))
        .toBuilder().setOnNoMatch(action("list-fallback", false)).build();
    UnifiedMatcher.fromProto(listProto, /* allowKeepMatching= */ false, recorder);
    assertThat(visited).containsExactly("list-action", "list-fallback").inOrder();

    Matcher noopProto = Matcher.newBuilder().setOnNoMatch(action("noop-action", false)).build();
    MatchResult<TypedExtensionConfig> noopResult =
        UnifiedMatcher.fromProto(noopProto).match(MatchContext.newBuilder().build());
    assertThat(noopResult.matched).isTrue();
    assertThat(noopResult.actions).hasSize(1);
    assertThat(noopResult.actions.get(0).getName()).isEqualTo("noop-action");
  }

  @Test
  public void fromProto_nullArgumentsAndParserErrors() {
    Matcher proto = listOf(headerPredicate(headerInput("x-key"), "v"), action("bad-action", false));
    assertThrows(NullPointerException.class, () -> UnifiedMatcher.fromProto(null, true, a -> a));
    assertThrows(NullPointerException.class, () -> UnifiedMatcher.fromProto(proto, true, null));
    assertThrows(NullPointerException.class,
        () -> UnifiedMatcher.fromProto(proto, true, action -> null));
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
        UnifiedMatcher.fromProto(proto, true, a -> {
          throw new IllegalArgumentException("Unsupported action: " + a.getName());
        }));
    assertThat(e).hasMessageThat().contains("Unsupported action: bad-action");
  }

  @Test
  public void publicFromProto_rejectsEmptyMatcherInEveryPosition() {
    TypedExtensionConfig input = headerInput("x-key");
    Matcher.MatcherList.Predicate pred = headerPredicate(input, "v");
    Matcher onNoMatchOnly = Matcher.newBuilder().setOnNoMatch(action("ok", false)).build();
    Matcher.OnMatch nestedEmpty = nested(onNoMatchOnly);
    for (boolean allowKeepMatching : Arrays.asList(false, true)) {
      for (Matcher invalid : Arrays.asList(
          Matcher.getDefaultInstance(),
          onNoMatchOnly,
          listOf(pred, nestedEmpty),
          wrapInExactMatchTree(input, "k", onNoMatchOnly),
          wrapInPrefixMatchTree(input, "p", onNoMatchOnly),
          exactOf(input, "k", action("ok", false)).toBuilder().setOnNoMatch(nestedEmpty).build())) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> UnifiedMatcher.fromProto(invalid, allowKeepMatching, a -> a));
        assertThat(e).hasMessageThat().isEqualTo("no matcher_list or matcher_tree specified");
      }
    }
  }

  @Test
  public void disallowKeepMatching_rejectsKeepMatchingInEveryPosition() {
    TypedExtensionConfig input = headerInput("x-key");
    Matcher.MatcherList.Predicate pred = headerPredicate(input, "v");
    Matcher.OnMatch bad = action("bad", true);
    Matcher validList = listOf(pred, action("ok", false));
    Matcher inPrefixTree = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder().setInput(input)
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder().putMap("p", bad)))
        .build();
    for (Matcher invalid : Arrays.asList(
        listOf(pred, bad),
        exactOf(input, "k", bad),
        inPrefixTree,
        validList.toBuilder().setOnNoMatch(bad).build(),
        exactOf(input, "k", nested(validList).toBuilder().setKeepMatching(true).build()),
        listOf(pred, nested(inPrefixTree)))) {
      IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
          () -> UnifiedMatcher.fromProto(invalid, /* allowKeepMatching= */ false, a -> a));
      assertThat(e).hasMessageThat().contains("keep_matching is not permitted");
    }
    assertThat(UnifiedMatcher.fromProto(
        listOf(pred, bad), /* allowKeepMatching= */ true, a -> a)).isNotNull();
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
      fail("Should have thrown IllegalArgumentException for depth >= 16");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("exceeds limit");
    }
  }

  @Test
  public void recursionLimit_exactBoundary16Pass17Throw_allNestingTypes() {
    TypedExtensionConfig input = headerInput("k");
    Matcher.MatcherList.Predicate pred = headerPredicate(input, "exact");
    Matcher.MatcherList.Predicate never = headerPredicate(input, "never");
    Matcher leaf = listOf(pred, action("leaf", false));
    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("k", Metadata.ASCII_STRING_MARSHALLER), "exact");
    MatchContext matchCtx = MatchContext.newBuilder().setMetadata(metadata).build();

    List<UnaryOperator<Matcher>> wrappers = Arrays.asList(
        inner -> listOf(pred, nested(inner)),
        inner -> wrapInExactMatchTree(input, "exact", inner),
        inner -> wrapInPrefixMatchTree(input, "ex", inner),
        inner -> listOf(never, action("skip", false)).toBuilder()
            .setOnNoMatch(nested(inner)).build());
    List<Matcher> depth16s = new ArrayList<>();
    for (UnaryOperator<Matcher> wrap : wrappers) {
      Matcher m = leaf;
      for (int i = 0; i < 15; i++) {
        m = wrap.apply(m);
      }
      depth16s.add(m);
      MatchResult<String> res = UnifiedMatcher
          .fromProto(m, /* allowKeepMatching= */ false, TypedExtensionConfig::getName)
          .match(matchCtx);
      assertThat(res.matched).isTrue();
      assertThat(res.actions).containsExactly("leaf");

      Matcher depth17 = wrap.apply(m);
      IllegalArgumentException err = assertThrows(IllegalArgumentException.class,
          () -> UnifiedMatcher.fromProto(depth17, /* allowKeepMatching= */ false,
              TypedExtensionConfig::getName));
      assertThat(err).hasMessageThat().isEqualTo("Matcher tree depth exceeds limit of 16");
    }

    // Rejects before invoking actionParser on earlier siblings across list, exact, prefix,
    // on_no_match.
    Matcher.OnMatch early = action("early", false);
    for (Matcher tooDeep : Arrays.asList(
        Matcher.newBuilder().setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(pred).setOnMatch(early))
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(pred).setOnMatch(nested(depth16s.get(0))))).build(),
        Matcher.newBuilder().setMatcherTree(Matcher.MatcherTree.newBuilder().setInput(input)
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("a", early).putMap("b", nested(depth16s.get(1))))).build(),
        Matcher.newBuilder().setMatcherTree(Matcher.MatcherTree.newBuilder().setInput(input)
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("a", early).putMap("b", nested(depth16s.get(2))))).build(),
        listOf(pred, early).toBuilder().setOnNoMatch(nested(depth16s.get(3))).build())) {
      AtomicInteger parseCalls = new AtomicInteger();
      IllegalArgumentException err = assertThrows(IllegalArgumentException.class,
          () -> UnifiedMatcher.fromProto(tooDeep, /* allowKeepMatching= */ false, a -> {
            parseCalls.incrementAndGet();
            return a;
          }));
      assertThat(err).hasMessageThat().isEqualTo("Matcher tree depth exceeds limit of 16");
      assertThat(parseCalls.get()).isEqualTo(0);
    }
  }

  private static TypedExtensionConfig headerInput(String name) {
    return TypedExtensionConfig.newBuilder()
        .setTypedConfig(Any.pack(
            HttpRequestHeaderMatchInput.newBuilder().setHeaderName(name).build()))
        .build();
  }

  private static Matcher.MatcherList.Predicate headerPredicate(
      TypedExtensionConfig input, String exact) {
    return Matcher.MatcherList.Predicate.newBuilder()
        .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
            .setInput(input)
            .setValueMatch(StringMatcher.newBuilder().setExact(exact)))
        .build();
  }

  private static Matcher.OnMatch action(String name, boolean keepMatching) {
    return Matcher.OnMatch.newBuilder()
        .setAction(TypedExtensionConfig.newBuilder().setName(name))
        .setKeepMatching(keepMatching)
        .build();
  }

  private static Matcher.OnMatch nested(Matcher inner) {
    return Matcher.OnMatch.newBuilder().setMatcher(inner).build();
  }

  private static Matcher listOf(Matcher.MatcherList.Predicate pred, Matcher.OnMatch onMatch) {
    return Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(pred).setOnMatch(onMatch)))
        .build();
  }

  private static Matcher exactOf(TypedExtensionConfig input, String key, Matcher.OnMatch onMatch) {
    return Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder().setInput(input)
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder().putMap(key, onMatch)))
        .build();
  }

  private static Matcher wrapInExactMatchTree(
      TypedExtensionConfig input, String key, Matcher inner) {
    return exactOf(input, key, nested(inner));
  }

  private static Matcher wrapInPrefixMatchTree(
      TypedExtensionConfig input, String prefix, Matcher inner) {
    return Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder().setInput(input)
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap(prefix, nested(inner))))
        .build();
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
    for (int i = 0; i < 16; i++) {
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
    for (int i = 0; i < 16; i++) {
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
    for (int i = 0; i < 16; i++) {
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

  @Test
  public void headerName_pseudoHeaders_acceptedAndInvalidRejected() {
    for (String valid : Arrays.asList(
        ":path", ":method", ":authority", ":scheme", ":x-custom", ":foo-bin")) {
      assertThat(new HeaderMatchInput(valid)).isNotNull();
    }
    for (String invalid : Arrays.asList(":", "::path", ":PATH")) {
      assertThrows(IllegalArgumentException.class, () -> new HeaderMatchInput(invalid));
    }
  }

  @Test
  public void headerName_maxLength16383_accepted() {
    StringBuilder sb = new StringBuilder(16383);
    for (int i = 0; i < 16383; i++) {
      sb.append('a');
    }
    String maxValid = sb.toString();
    assertThat(new HeaderMatchInput(maxValid)).isNotNull();
    assertThat(UnifiedMatcher.resolveInput(headerInput(maxValid))).isNotNull();
  }

  @Test
  public void matcherList_emptyFieldMatcherAndMissingOnMatch_throws() {
    TypedExtensionConfig input = headerInput("x-key");
    for (Matcher.MatcherList.FieldMatcher invalid : Arrays.asList(
        Matcher.MatcherList.FieldMatcher.getDefaultInstance(),
        Matcher.MatcherList.FieldMatcher.newBuilder()
            .setPredicate(headerPredicate(input, "v")).build())) {
      Matcher proto = Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder().addMatchers(invalid))
          .build();
      assertThrows(IllegalArgumentException.class,
          () -> UnifiedMatcher.fromProto(proto, /* allowKeepMatching= */ false, a -> a));
    }
  }

  @Test
  public void matcherList_emptyPredicateList_throws() {
    Matcher.MatcherList.Predicate emptyAnd = Matcher.MatcherList.Predicate.newBuilder()
        .setAndMatcher(Matcher.MatcherList.Predicate.PredicateList.getDefaultInstance()).build();
    Matcher.MatcherList.Predicate emptyOr = Matcher.MatcherList.Predicate.newBuilder()
        .setOrMatcher(Matcher.MatcherList.Predicate.PredicateList.getDefaultInstance()).build();
    for (Matcher.MatcherList.Predicate pred : Arrays.asList(emptyAnd, emptyOr)) {
      Matcher proto = listOf(pred, action("a", false));
      assertThrows(IllegalArgumentException.class,
          () -> UnifiedMatcher.fromProto(proto, /* allowKeepMatching= */ false, a -> a));
    }
  }

  @Test
  public void singlePredicate_invalidAndTypedStructInputs_throws() {
    TypedExtensionConfig unsetTypedConfig = TypedExtensionConfig.getDefaultInstance();
    TypedExtensionConfig emptyAny = TypedExtensionConfig.newBuilder()
        .setTypedConfig(Any.getDefaultInstance()).build();
    TypedExtensionConfig xdsTypedStruct = TypedExtensionConfig.newBuilder()
        .setTypedConfig(Any.pack(com.github.xds.type.v3.TypedStruct.newBuilder()
            .setTypeUrl(HeaderMatchInput.TYPE_URL).build()))
        .build();
    TypedExtensionConfig udpaTypedStruct = TypedExtensionConfig.newBuilder()
        .setTypedConfig(Any.pack(TypedStruct.newBuilder()
            .setTypeUrl(HeaderMatchInput.TYPE_URL).build()))
        .build();
    for (TypedExtensionConfig badInput : Arrays.asList(
        unsetTypedConfig, emptyAny, xdsTypedStruct, udpaTypedStruct)) {
      Matcher proto = listOf(headerPredicate(badInput, "v"), action("a", false));
      assertThrows(IllegalArgumentException.class,
          () -> UnifiedMatcher.fromProto(proto, /* allowKeepMatching= */ false, a -> a));
    }
  }
}
