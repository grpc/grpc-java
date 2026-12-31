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

import com.github.xds.core.v3.TypedExtensionConfig;
import com.github.xds.type.matcher.v3.HttpAttributesCelMatchInput;
import com.github.xds.type.matcher.v3.Matcher;
import com.google.common.collect.ImmutableMap;
import com.google.protobuf.Any;
import io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput;
import io.grpc.Metadata;
import java.util.Map;
import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class MatcherTreeTest {
  private static final UnifiedMatcher.ActionParser<TypedExtensionConfig> IDENTITY_PARSER =
      action -> action;

  @Test
  public void matcherTree_missingInput_throws() {
    Matcher.MatcherTree proto = Matcher.MatcherTree.newBuilder().build();
    try {
      new MatcherTree<>(proto, null, IDENTITY_PARSER);
      Assert.fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("MatcherTree must have input");
    }
  }

  @Test
  public void matcherTree_unsupportedCelInput_throws() {
    Matcher.MatcherTree proto = Matcher.MatcherTree.newBuilder()
        .setInput(TypedExtensionConfig.newBuilder().setTypedConfig(
            Any.pack(HttpAttributesCelMatchInput
                .getDefaultInstance())))
        .build();
    try {
      new MatcherTree<>(proto, null, IDENTITY_PARSER);
      Assert.fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat()
          .contains("HttpAttributesCelMatchInput cannot be used with MatcherTree");
    }
  }

  @Test
  public void matcherTree_emptyMaps_throws() {
    Matcher.MatcherTree proto = Matcher.MatcherTree.newBuilder()
        .setInput(TypedExtensionConfig.newBuilder().setTypedConfig(
             Any.pack(HttpRequestHeaderMatchInput.newBuilder()
                 .setHeaderName("path").build())))
        .setExactMatchMap(Matcher.MatcherTree.MatchMap.getDefaultInstance())
        .build();
    try {
      new MatcherTree<>(proto, null, IDENTITY_PARSER);
      Assert.fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat()
          .contains("MatcherTree exact_match_map must contain at least one entry");
    }
  }

  @Test
  public void matcherTree_nonStringInput_fallsBack() {
    
    Matcher.MatcherTree proto = Matcher.MatcherTree.newBuilder()
        .setInput(TypedExtensionConfig.newBuilder().setTypedConfig(
            Any.pack(HttpRequestHeaderMatchInput.newBuilder()
                .setHeaderName("foo").build())))
        .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
            .putMap("val", Matcher.OnMatch.newBuilder()
                .setAction(TypedExtensionConfig.newBuilder().setName("action")).build()))
        .build();
    
    MatcherTree<TypedExtensionConfig> tree = new MatcherTree<>(proto,
        Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("fallback")).build(),
        IDENTITY_PARSER);

    MatchContext context = MatchContext.newBuilder()
        .setMetadata(new Metadata())
        .build();
    
    MatchResult<TypedExtensionConfig> result = tree.match(context);
    assertThat(result.matched).isTrue(); // onNoMatch matched
    assertThat(result.actions).isNotEmpty();
    assertThat(result.actions.get(result.actions.size() - 1).getName()).isEqualTo("fallback");
  }

  @Test
  public void matcherTree_noExactMatch_fallsBackToOnNoMatch() {
    Matcher.MatcherTree proto = Matcher.MatcherTree.newBuilder()
        .setInput(TypedExtensionConfig.newBuilder().setTypedConfig(
             Any.pack(HttpRequestHeaderMatchInput.newBuilder()
                 .setHeaderName("foo").build())))
        .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
            .putMap("val", Matcher.OnMatch.newBuilder()
                .setAction(TypedExtensionConfig.newBuilder().setName("action")).build()))
        .build();
    
    Matcher.OnMatch onNoMatch = Matcher.OnMatch.newBuilder()
        .setAction(TypedExtensionConfig.newBuilder().setName("fallback"))
        .build();
    MatcherTree<TypedExtensionConfig> tree =
        new MatcherTree<>(proto, onNoMatch, IDENTITY_PARSER);

    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("foo", Metadata.ASCII_STRING_MARSHALLER), "other");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .build();

    MatchResult<TypedExtensionConfig> result = tree.match(context);
    assertThat(result.matched).isTrue();
    assertThat(result.actions).isNotEmpty();
    assertThat(result.actions.get(result.actions.size() - 1).getName()).isEqualTo("fallback");
  }

  @Test
  public void matcherTree_prefixFoundButNestedFailed_fallsBackToOnNoMatch() {
    Matcher.MatcherTree nestedProto = Matcher.MatcherTree.newBuilder()
        .setInput(TypedExtensionConfig.newBuilder().setTypedConfig(
             Any.pack(HttpRequestHeaderMatchInput.newBuilder()
                 .setHeaderName("bar").build())))
        .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
            .putMap("baz", Matcher.OnMatch.newBuilder()
                .setAction(TypedExtensionConfig.newBuilder().setName("n/a")).build()))
        .build();

    Matcher.MatcherTree proto = Matcher.MatcherTree.newBuilder()
        .setInput(TypedExtensionConfig.newBuilder().setTypedConfig(
             Any.pack(HttpRequestHeaderMatchInput.newBuilder()
                 .setHeaderName("path").build())))
        .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
            .putMap("/prefix", Matcher.OnMatch.newBuilder()
                .setMatcher(Matcher.newBuilder().setMatcherTree(nestedProto))
                .build()))
        .build();

    Matcher.OnMatch onNoMatch = Matcher.OnMatch.newBuilder()
        .setAction(TypedExtensionConfig.newBuilder().setName("fallback"))
        .build();

    MatcherTree<TypedExtensionConfig> tree =
        new MatcherTree<>(proto, onNoMatch, IDENTITY_PARSER);

    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("path", Metadata.ASCII_STRING_MARSHALLER),
        "/prefix/foo");
    metadata.put(Metadata.Key.of("bar", Metadata.ASCII_STRING_MARSHALLER), "wrong");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .build();

    MatchResult<TypedExtensionConfig> result = tree.match(context);

    assertThat(result.matched).isTrue();
    assertThat(result.actions).hasSize(1);
    assertThat(result.actions.get(0).getName()).isEqualTo("fallback");
  }

  @Test
  public void matcherTree_noMap_throws() {
    try {
      UnifiedMatcher.fromProto(Matcher.newBuilder()
          .setMatcherTree(Matcher.MatcherTree.newBuilder()
              .setInput(TypedExtensionConfig.newBuilder()
                  .setTypedConfig(Any.pack(
                      HttpRequestHeaderMatchInput.newBuilder()
                          .setHeaderName("key").build()))))
          .build());
      Assert.fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat()
          .contains("must have either exact_match_map or prefix_match_map");
    }
  }

  @Test
  public void matcherTree_customMatch_throws() {
    try {
      UnifiedMatcher.fromProto(Matcher.newBuilder()
          .setMatcherTree(Matcher.MatcherTree.newBuilder()
              .setInput(TypedExtensionConfig.newBuilder()
                  .setTypedConfig(Any.pack(
                      HttpRequestHeaderMatchInput.newBuilder()
                          .setHeaderName("key").build())))
              .setCustomMatch(TypedExtensionConfig.newBuilder().setName("custom")))
          .build());
      Assert.fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("does not support custom_match");
    }
  }

  @Test
  public void matcherTree_exactMatch() {
    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(
                    HttpRequestHeaderMatchInput.newBuilder()
                        .setHeaderName("x-key").build())))
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("foo", Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("matched_foo")).build())
                .putMap("bar", Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("matched_bar")).build())))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("no_match")))
        .build();

    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    Metadata headers = new Metadata();
    headers.put(Metadata.Key.of("x-key", Metadata.ASCII_STRING_MARSHALLER), "foo");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(headers)
        .build();

    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    assertThat(result.actions.get(result.actions.size() - 1).getName()).isEqualTo("matched_foo");
  }

  @Test
  public void matcherTree_prefixMatch() {
    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(
                    HttpRequestHeaderMatchInput.newBuilder()
                        .setHeaderName("path").build())))
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("/api", Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("api")).build())
                .putMap("/api/v1", Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("apiv1")).build())))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("no_match")))
        .build();

    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    Metadata headers = new Metadata();
    headers.put(Metadata.Key.of("path", Metadata.ASCII_STRING_MARSHALLER), "/api/v1/users");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(headers)
        .build();

    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    // Longest prefix wins
    assertThat(result.actions.get(result.actions.size() - 1).getName()).isEqualTo("apiv1");
  }

  @Test
  public void matcherTree_prefixMatch_emptyPrefix() {
    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(
                    HttpRequestHeaderMatchInput.newBuilder()
                        .setHeaderName("path").build())))
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("", Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("empty_prefix")).build())))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("no_match")))
        .build();

    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    Metadata headers = new Metadata();
    headers.put(Metadata.Key.of("path", Metadata.ASCII_STRING_MARSHALLER), "/any/path");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(headers)
        .build();

    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    // Empty prefix matches anything
    assertThat(result.actions.get(result.actions.size() - 1).getName()).isEqualTo("empty_prefix");
  }

  @Test
  public void matcherTree_keepMatching_aggregate() {
    // MatcherTree: Input = 'path'.
    // Map: '/prefix' -> Action 'A1', KeepMatching=True
    // OnNoMatch -> Action 'A2'

    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(
                    HttpRequestHeaderMatchInput.newBuilder()
                        .setHeaderName("path").build())))
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("/prefix", Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("A1"))
                    .setKeepMatching(true)
                    .build())))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("A2")))
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);

    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("path", Metadata.ASCII_STRING_MARSHALLER), "/prefix/something");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .build();

    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    assertThat(result.actions).hasSize(2);
    assertThat(result.actions.get(0).getName()).isEqualTo("A1");
    assertThat(result.actions.get(1).getName()).isEqualTo("A2");
  }

  @Test
  public void matcherTree_keepMatching_longestPrefixFirst() {
    // Prefix /abc: A1, keep=true
    // Prefix /ab:  A2, keep=true
    // Prefix /a:   A3, keep=FALSE

    Matcher.MatcherTree.MatchMap map = Matcher.MatcherTree.MatchMap.newBuilder()
        .putMap("/abc", Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("A1"))
            .setKeepMatching(true).build())
        .putMap("/ab", Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("A2"))
            .setKeepMatching(true).build())
        .putMap("/a", Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("A3"))
            .setKeepMatching(false).build())
        .build();
    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(
                    HttpRequestHeaderMatchInput.newBuilder()
                        .setHeaderName("path").build())))
            .setPrefixMatchMap(map))
        .build();

    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("path", "/abc"))
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    MatchResult<TypedExtensionConfig> result = matcher.match(context);

    assertThat(result.matched).isTrue();
    // Implementation sorts longest to shortest: /abc, /ab, /a
    // 1. /abc matches -> A1. keep=true.
    // 2. /ab matches  -> A2. keep=true.
    // 3. /a matches   -> A3. keep=false -> STOP.
    assertThat(result.actions).hasSize(3);
    assertThat(result.actions.get(0).getName()).isEqualTo("A1");
    assertThat(result.actions.get(1).getName()).isEqualTo("A2");
    assertThat(result.actions.get(2).getName()).isEqualTo("A3");
  }

  @Test
  public void matcherTree_example4_prefixMap() {
    Matcher.MatcherTree.MatchMap map = Matcher.MatcherTree.MatchMap.newBuilder()
        .putMap("grpc", Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("shorter_prefix")).build())
        .putMap("grpc.channelz", Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("longer_prefix")).build())
        .build();
    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(
                    HttpRequestHeaderMatchInput.newBuilder()
                        .setHeaderName("x-user-segment").build())))
            .setPrefixMatchMap(map))
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);

    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("x-user-segment", "grpc.channelz.v1.Channelz/GetTopChannels"))
        .build();
    MatchResult<TypedExtensionConfig> result = matcher.match(context);

    assertThat(result.matched).isTrue();
    assertThat(result.actions).isNotEmpty();
    assertThat(result.actions.get(result.actions.size() - 1).getName()).isEqualTo("longer_prefix");
  }

  @Test
  public void invalidInputCombination_matcherTreeWithCelInput_throws() {
    try {
      UnifiedMatcher.fromProto(Matcher.newBuilder()
          .setMatcherTree(Matcher.MatcherTree.newBuilder()
              .setInput(TypedExtensionConfig.newBuilder()
                  .setTypedConfig(Any.pack(
                      HttpAttributesCelMatchInput
                          .getDefaultInstance())))
              .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                  .putMap("key", Matcher.OnMatch.newBuilder()
                      .setAction(TypedExtensionConfig.newBuilder().setName("action")).build())))
          .build());
      Assert.fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat()
          .contains("HttpAttributesCelMatchInput cannot be used with MatcherTree");
    }
  }

  @Test
  public void matcherTree_prefixMap_noMatch_shouldFallbackToOnNoMatch() {
    Matcher.MatcherTree proto = Matcher.MatcherTree.newBuilder()
        .setInput(TypedExtensionConfig.newBuilder().setTypedConfig(
             Any.pack(HttpRequestHeaderMatchInput.newBuilder()
                 .setHeaderName("path").build())))
        .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
            .putMap("/a", Matcher.OnMatch.newBuilder()
                .setAction(TypedExtensionConfig.newBuilder().setName("actionA").build())
                .build()))
        .build();
    Matcher.OnMatch onNoMatch = Matcher.OnMatch.newBuilder()
        .setAction(TypedExtensionConfig.newBuilder().setName("actionB")).build();
    MatcherTree<TypedExtensionConfig> tree =
        new MatcherTree<>(proto, onNoMatch, IDENTITY_PARSER);

    Metadata metadata = new Metadata();
    metadata.put(
        Metadata.Key.of("path", Metadata.ASCII_STRING_MARSHALLER), "/b");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .build();

    MatchResult<TypedExtensionConfig> result = tree.match(context);
    assertThat(result.matched).isTrue();
    assertThat(result.actions).isNotEmpty();
    assertThat(result.actions.get(result.actions.size() - 1).getName()).isEqualTo("actionB");
  }

  @Test
  public void matcherTree_exactMatch_keepMatching_aggregate() {
    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(
                    HttpRequestHeaderMatchInput.newBuilder()
                        .setHeaderName("key").build())))
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("val", Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("A1"))
                    .setKeepMatching(true).build())))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("A2")))
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);

    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("key", Metadata.ASCII_STRING_MARSHALLER), "val");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .build();

    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    assertThat(result.actions).hasSize(2);
    assertThat(result.actions.get(0).getName()).isEqualTo("A1");
    assertThat(result.actions.get(1).getName()).isEqualTo("A2");
  }

  @Test
  public void matcherTree_exactMatch_keepMatching_nestedMatcher_fails() {
    // Exact match "val" -> Nested Matcher (fails), keepMatching=true.
    // Because the nested matcher does not match, the entry is considered not to have matched and
    // falls back to onNoMatch ("A2").

    Matcher.MatcherTree nestedProto = Matcher.MatcherTree.newBuilder()
        .setInput(TypedExtensionConfig.newBuilder().setTypedConfig(
             Any.pack(HttpRequestHeaderMatchInput.newBuilder()
                 .setHeaderName("bar").build())))
        .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
            .putMap("foo", Matcher.OnMatch.newBuilder()
                .setAction(TypedExtensionConfig.newBuilder().setName("n/a")).build()))
        .build();

    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(
                    HttpRequestHeaderMatchInput.newBuilder()
                        .setHeaderName("key").build())))
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("val", Matcher.OnMatch.newBuilder()
                    .setMatcher(Matcher.newBuilder().setMatcherTree(nestedProto))
                    .setKeepMatching(true).build())))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("A2")))
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);

    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("key", Metadata.ASCII_STRING_MARSHALLER), "val");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .build();

    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    assertThat(result.actions).hasSize(1);
    assertThat(result.actions.get(0).getName()).isEqualTo("A2");
  }

  @Test
  public void matcherTree_prefixMatch_keepMatching_aggregate_noOnNoMatch() {
    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(
                    HttpRequestHeaderMatchInput.newBuilder()
                        .setHeaderName("key").build())))
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("/prefix", Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("A1"))
                    .setKeepMatching(true).build())))
        // No onNoMatch configured
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);

    Metadata metadata = new Metadata();
    // "/prefix/val" matches "/prefix" -> A1, keepMatching=true
    metadata.put(Metadata.Key.of("key", Metadata.ASCII_STRING_MARSHALLER), "/prefix/val");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .build();

    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isFalse();
    assertThat(result.actions).hasSize(1);
    assertThat(result.actions.get(0).getName()).isEqualTo("A1");
  }

  @Test
  public void matcherTree_prefixMatch_longestNestedFails_fallsBackToShorterPrefix() {
    Matcher nestedBar = exactTree("bar", ImmutableMap.of("baz", actionOnMatch("A1", false)), null);
    UnifiedMatcher<String> matcher = parse(prefixTree(
        "path",
        ImmutableMap.of(
            "/api/v1", Matcher.OnMatch.newBuilder().setMatcher(nestedBar).build(),
            "/api", actionOnMatch("A2", false)),
        actionOnMatch("fallback", false)));

    assertMatch(matcher, ctx("path", "/api/v1/users", "bar", "wrong"), true, "A2");
    assertMatch(matcher, ctx("path", "/api/v1/users", "bar", "baz"), true, "A1");
  }

  @Test
  public void matcherTree_prefixMatch_keepMatching_fallsBackToShorterPrefixAndOnNoMatch() {
    Matcher nestedBar = exactTree("bar", ImmutableMap.of("baz", actionOnMatch("A2", false)), null);
    UnifiedMatcher<String> matcher = parse(prefixTree(
        "path",
        ImmutableMap.of(
            "/abc", actionOnMatch("A1", true),
            "/ab", Matcher.OnMatch.newBuilder().setMatcher(nestedBar).build(),
            "/a", actionOnMatch("A3", true)),
        actionOnMatch("A4", false)));

    assertMatch(matcher, ctx("path", "/abc", "bar", "baz"), true, "A1", "A2");
    assertMatch(matcher, ctx("path", "/abc", "bar", "wrong"), true, "A1", "A3", "A4");
  }

  @Test
  public void matcherTree_onNoMatch_keepMatchingTrue_returnsNoMatchWithActions() {
    UnifiedMatcher<String> exactMatcher = parse(exactTree(
        "key", ImmutableMap.of("val", actionOnMatch("A1", true)),
        actionOnMatch("A_on_no_match", true)));
    assertMatch(exactMatcher, ctx(), false, "A_on_no_match");
    assertMatch(exactMatcher, ctx("key", "other"), false, "A_on_no_match");
    assertMatch(exactMatcher, ctx("key", "val"), false, "A1", "A_on_no_match");

    Matcher nested = exactTree("inner", ImmutableMap.of("hit", actionOnMatch("A_nested", false)),
        null);
    UnifiedMatcher<String> prefixMatcher = parse(prefixTree(
        "path", ImmutableMap.of("/p", actionOnMatch("A_prefix", true)),
        Matcher.OnMatch.newBuilder().setMatcher(nested).setKeepMatching(true).build()));
    assertMatch(prefixMatcher, ctx("path", "/p/x", "inner", "hit"), false, "A_prefix", "A_nested");
  }

  @Test
  public void matcherTree_exactMatch_keepMatching_noOnNoMatch() {
    UnifiedMatcher<String> matcher = parse(
        exactTree("key", ImmutableMap.of("val", actionOnMatch("A1", true)), null));
    assertMatch(matcher, ctx("key", "val"), false, "A1");
  }

  @Test
  public void matcherTree_prefixAndExactMap_emptyKey_withOnNoMatch_keepMatchingBoth() {
    UnifiedMatcher<String> exactEmpty = parse(exactTree(
        "key", ImmutableMap.of("", actionOnMatch("exact_empty", false)),
        actionOnMatch("fallback", false)));
    assertMatch(exactEmpty, ctx("key", ""), true, "exact_empty");
    assertMatch(exactEmpty, ctx(), true, "fallback");

    for (boolean keepMatching : new boolean[] {false, true}) {
      UnifiedMatcher<String> matcher = parse(prefixTree(
          "key",
          ImmutableMap.of(
              "", actionOnMatch("empty_prefix", keepMatching),
              "foo", actionOnMatch("foo_prefix", keepMatching)),
          actionOnMatch("fallback", keepMatching)));
      assertMatch(matcher, ctx(), !keepMatching, "fallback");
      if (!keepMatching) {
        assertMatch(matcher, ctx("key", ""), true, "empty_prefix");
        assertMatch(matcher, ctx("key", "foobar"), true, "foo_prefix");
        assertMatch(matcher, ctx("key", "baz"), true, "empty_prefix");
      } else {
        assertMatch(matcher, ctx("key", ""), false, "empty_prefix", "fallback");
        assertMatch(matcher, ctx("key", "foobar"), false, "foo_prefix", "empty_prefix", "fallback");
        assertMatch(matcher, ctx("key", "baz"), false, "empty_prefix", "fallback");
      }
    }
  }

  private static UnifiedMatcher<String> parse(Matcher proto) {
    return UnifiedMatcher.fromProto(
        proto, /* allowKeepMatching= */ true, TypedExtensionConfig::getName);
  }

  private static Matcher exactTree(
      String header, Map<String, Matcher.OnMatch> map, Matcher.OnMatch onNoMatch) {
    Matcher.MatcherTree.Builder tree = Matcher.MatcherTree.newBuilder()
        .setInput(headerInput(header))
        .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder().putAllMap(map));
    Matcher.Builder builder = Matcher.newBuilder().setMatcherTree(tree);
    return onNoMatch == null ? builder.build() : builder.setOnNoMatch(onNoMatch).build();
  }

  private static Matcher prefixTree(
      String header, Map<String, Matcher.OnMatch> map, Matcher.OnMatch onNoMatch) {
    Matcher.MatcherTree.Builder tree = Matcher.MatcherTree.newBuilder()
        .setInput(headerInput(header))
        .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder().putAllMap(map));
    Matcher.Builder builder = Matcher.newBuilder().setMatcherTree(tree);
    return onNoMatch == null ? builder.build() : builder.setOnNoMatch(onNoMatch).build();
  }

  private static MatchContext ctx(String... kvs) {
    Metadata metadata = new Metadata();
    for (int i = 0; i < kvs.length; i += 2) {
      metadata.put(Metadata.Key.of(kvs[i], Metadata.ASCII_STRING_MARSHALLER), kvs[i + 1]);
    }
    return MatchContext.newBuilder().setMetadata(metadata).build();
  }

  private static void assertMatch(
      UnifiedMatcher<String> matcher, MatchContext ctx, boolean matched, String... actions) {
    MatchResult<String> result = matcher.match(ctx);
    assertThat(result.matched).isEqualTo(matched);
    assertThat(result.actions).containsExactly((Object[]) actions).inOrder();
  }

  @Test
  public void exactMap_noMatch_withoutOnNoMatch() {
    UnifiedMatcher<String> matcher = parse(
        exactTree("key", ImmutableMap.of("foo", actionOnMatch("hit", false)), null));
    assertMatch(matcher, ctx("key", "bar"), false);
    assertMatch(matcher, ctx("key", ""), false);
    assertMatch(matcher, ctx(), false);
  }

  @Test
  public void prefixMap_exactMatch_andNoMatchEdgeCases() {
    UnifiedMatcher<String> exact = parse(
        prefixTree("key", ImmutableMap.of("/foo/bar", actionOnMatch("exact", false)), null));
    assertMatch(exact, ctx("key", "/foo/bar"), true, "exact");

    UnifiedMatcher<String> matcher = parse(
        prefixTree("key", ImmutableMap.of("/a/b/c", actionOnMatch("v", false)), null));
    assertMatch(matcher, ctx("key", "/qux"), false);
    assertMatch(matcher, ctx("key", "/a/b"), false);
    assertMatch(matcher, ctx("key", ""), false);
    assertMatch(matcher, ctx(), false);
  }

  private static TypedExtensionConfig headerInput(String headerName) {
    return TypedExtensionConfig.newBuilder()
        .setTypedConfig(Any.pack(
            HttpRequestHeaderMatchInput.newBuilder().setHeaderName(headerName).build()))
        .build();
  }

  private static Matcher.OnMatch actionOnMatch(String name, boolean keepMatching) {
    return Matcher.OnMatch.newBuilder()
        .setAction(TypedExtensionConfig.newBuilder().setName(name))
        .setKeepMatching(keepMatching)
        .build();
  }

  private Metadata metadataWith(String key, String value) {
    Metadata m = new Metadata();
    m.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER), value);
    return m;
  }
}
