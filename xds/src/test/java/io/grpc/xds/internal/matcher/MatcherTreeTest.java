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
import com.github.xds.type.matcher.v3.StringMatcher;
import com.google.protobuf.Any;
import io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput;
import io.grpc.Metadata;
import java.util.function.Function;
import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class MatcherTreeTest {

  @Test
  public void matcherTree_missingInput_throws() {
    Matcher.MatcherTree proto = Matcher.MatcherTree.newBuilder().build();
    try {
      new MatcherTree<>(proto, null, true, true, Function.identity());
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
      new MatcherTree<>(proto, null, true, true, Function.identity());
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
      new MatcherTree<>(proto, null, true, true, Function.identity());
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
        true, true, Function.identity());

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
        new MatcherTree<>(proto, onNoMatch, true, true, Function.identity());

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
        new MatcherTree<>(proto, onNoMatch, true, true, Function.identity());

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
        new MatcherTree<>(proto, onNoMatch, true, true, Function.identity());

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
    Matcher nestedBar = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("bar"))
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("baz", actionOnMatch("A1", false))))
        .build();
    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("path"))
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("/api/v1", Matcher.OnMatch.newBuilder().setMatcher(nestedBar).build())
                .putMap("/api", actionOnMatch("A2", false))))
        .setOnNoMatch(actionOnMatch("fallback", false))
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);

    Metadata missNested = metadataWith("path", "/api/v1/users");
    missNested.put(Metadata.Key.of("bar", Metadata.ASCII_STRING_MARSHALLER), "wrong");
    MatchResult<TypedExtensionConfig> shorterResult =
        matcher.match(MatchContext.newBuilder().setMetadata(missNested).build());
    assertThat(shorterResult.matched).isTrue();
    assertThat(shorterResult.actions).hasSize(1);
    assertThat(shorterResult.actions.get(0).getName()).isEqualTo("A2");

    Metadata hitNested = metadataWith("path", "/api/v1/users");
    hitNested.put(Metadata.Key.of("bar", Metadata.ASCII_STRING_MARSHALLER), "baz");
    MatchResult<TypedExtensionConfig> longerResult =
        matcher.match(MatchContext.newBuilder().setMetadata(hitNested).build());
    assertThat(longerResult.matched).isTrue();
    assertThat(longerResult.actions).hasSize(1);
    assertThat(longerResult.actions.get(0).getName()).isEqualTo("A1");
  }

  @Test
  public void matcherTree_prefixMatch_allNestedFail_fallsBackToOnNoMatch() {
    Matcher nestedBar = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("bar"))
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("baz", actionOnMatch("A1", false))))
        .build();
    Matcher nestedQux = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("qux"))
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("quux", actionOnMatch("A2", false))))
        .build();
    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("path"))
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("/api/v1", Matcher.OnMatch.newBuilder().setMatcher(nestedBar).build())
                .putMap("/api", Matcher.OnMatch.newBuilder().setMatcher(nestedQux).build())))
        .setOnNoMatch(actionOnMatch("fallback", false))
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);

    Metadata metadata = metadataWith("path", "/api/v1/users");
    metadata.put(Metadata.Key.of("bar", Metadata.ASCII_STRING_MARSHALLER), "wrong");
    metadata.put(Metadata.Key.of("qux", Metadata.ASCII_STRING_MARSHALLER), "wrong");
    MatchResult<TypedExtensionConfig> result =
        matcher.match(MatchContext.newBuilder().setMetadata(metadata).build());
    assertThat(result.matched).isTrue();
    assertThat(result.actions).hasSize(1);
    assertThat(result.actions.get(0).getName()).isEqualTo("fallback");
  }

  @Test
  public void matcherTree_prefixMatch_keepMatching_fallsBackToShorterPrefixAndOnNoMatch() {
    Matcher nestedBar = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("bar"))
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("baz", actionOnMatch("A2", false))))
        .build();
    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("path"))
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("/abc", actionOnMatch("A1", true))
                .putMap("/ab", Matcher.OnMatch.newBuilder().setMatcher(nestedBar).build())
                .putMap("/a", actionOnMatch("A3", true))))
        .setOnNoMatch(actionOnMatch("A4", false))
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);

    Metadata hitShorter = metadataWith("path", "/abc");
    hitShorter.put(Metadata.Key.of("bar", Metadata.ASCII_STRING_MARSHALLER), "baz");
    MatchResult<TypedExtensionConfig> resultHit =
        matcher.match(MatchContext.newBuilder().setMetadata(hitShorter).build());
    assertThat(resultHit.matched).isTrue();
    assertThat(resultHit.actions).hasSize(2);
    assertThat(resultHit.actions.get(0).getName()).isEqualTo("A1");
    assertThat(resultHit.actions.get(1).getName()).isEqualTo("A2");

    Metadata missNested = metadataWith("path", "/abc");
    missNested.put(Metadata.Key.of("bar", Metadata.ASCII_STRING_MARSHALLER), "wrong");
    MatchResult<TypedExtensionConfig> resultFallback =
        matcher.match(MatchContext.newBuilder().setMetadata(missNested).build());
    assertThat(resultFallback.matched).isTrue();
    assertThat(resultFallback.actions).hasSize(3);
    assertThat(resultFallback.actions.get(0).getName()).isEqualTo("A1");
    assertThat(resultFallback.actions.get(1).getName()).isEqualTo("A3");
    assertThat(resultFallback.actions.get(2).getName()).isEqualTo("A4");
  }

  @Test
  public void matcherTree_exactMatch_nestedFails_fallsBackToOnNoMatch() {
    Matcher nestedBar = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("bar"))
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("baz", actionOnMatch("A1", false))))
        .build();
    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("key"))
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("k1", Matcher.OnMatch.newBuilder().setMatcher(nestedBar).build())))
        .setOnNoMatch(actionOnMatch("fallback", false))
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);

    Metadata metadata = metadataWith("key", "k1");
    metadata.put(Metadata.Key.of("bar", Metadata.ASCII_STRING_MARSHALLER), "wrong");
    MatchResult<TypedExtensionConfig> result =
        matcher.match(MatchContext.newBuilder().setMetadata(metadata).build());
    assertThat(result.matched).isTrue();
    assertThat(result.actions).hasSize(1);
    assertThat(result.actions.get(0).getName()).isEqualTo("fallback");
  }

  @Test
  public void matcherTree_multiLevelNesting_accumulatesAndFallsBack() {
    // prefix "/v1/admin" -> nested exact_match_map on "role":
    //   "user" -> nested MatcherList (env == "prod", keep_matching=true -> "inner_rule")
    //             with inner on_no_match -> "inner_no_match" (keep_matching=true)
    // prefix "/v1" -> nested exact_match_map on "fallback_mode":
    //   "enabled" -> "shorter_match"
    // outer on_no_match -> "outer_fallback"
    Matcher innerList = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                    .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                        .setInput(headerInput("env"))
                        .setValueMatch(StringMatcher.newBuilder().setExact("prod"))))
                .setOnMatch(actionOnMatch("inner_rule", true))))
        .setOnNoMatch(actionOnMatch("inner_no_match", true))
        .build();
    Matcher innerExact = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("role"))
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("user", Matcher.OnMatch.newBuilder().setMatcher(innerList).build())))
        .build();
    Matcher shorterExact = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("fallback_mode"))
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("enabled", actionOnMatch("shorter_match", false))))
        .build();
    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("path"))
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("/v1/admin", Matcher.OnMatch.newBuilder().setMatcher(innerExact).build())
                .putMap("/v1", Matcher.OnMatch.newBuilder().setMatcher(shorterExact).build())))
        .setOnNoMatch(actionOnMatch("outer_fallback", false))
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);

    Metadata toShorter = metadataWith("path", "/v1/admin/users");
    toShorter.put(Metadata.Key.of("role", Metadata.ASCII_STRING_MARSHALLER), "user");
    toShorter.put(Metadata.Key.of("env", Metadata.ASCII_STRING_MARSHALLER), "prod");
    toShorter.put(Metadata.Key.of("fallback_mode", Metadata.ASCII_STRING_MARSHALLER), "enabled");
    MatchResult<TypedExtensionConfig> shorterResult =
        matcher.match(MatchContext.newBuilder().setMetadata(toShorter).build());
    assertThat(shorterResult.matched).isTrue();
    assertThat(shorterResult.actions).hasSize(3);
    assertThat(shorterResult.actions.get(0).getName()).isEqualTo("inner_rule");
    assertThat(shorterResult.actions.get(1).getName()).isEqualTo("inner_no_match");
    assertThat(shorterResult.actions.get(2).getName()).isEqualTo("shorter_match");

    Metadata toOuter = metadataWith("path", "/v1/admin/users");
    toOuter.put(Metadata.Key.of("role", Metadata.ASCII_STRING_MARSHALLER), "user");
    toOuter.put(Metadata.Key.of("env", Metadata.ASCII_STRING_MARSHALLER), "prod");
    toOuter.put(Metadata.Key.of("fallback_mode", Metadata.ASCII_STRING_MARSHALLER), "disabled");
    MatchResult<TypedExtensionConfig> outerResult =
        matcher.match(MatchContext.newBuilder().setMetadata(toOuter).build());
    assertThat(outerResult.matched).isTrue();
    assertThat(outerResult.actions).hasSize(3);
    assertThat(outerResult.actions.get(0).getName()).isEqualTo("inner_rule");
    assertThat(outerResult.actions.get(1).getName()).isEqualTo("inner_no_match");
    assertThat(outerResult.actions.get(2).getName()).isEqualTo("outer_fallback");
  }

  @Test
  public void matcherTree_onNoMatch_keepMatchingTrue_returnsNoMatchWithActions() {
    Matcher exactWithKeepOnNoMatch = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("key"))
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("val", actionOnMatch("A1", true))))
        .setOnNoMatch(actionOnMatch("A_on_no_match", true))
        .build();
    UnifiedMatcher<TypedExtensionConfig> exactMatcher =
        UnifiedMatcher.fromProto(exactWithKeepOnNoMatch);

    // 1. Absent input -> on_no_match (keep_matching=true)
    MatchResult<TypedExtensionConfig> absentResult =
        exactMatcher.match(MatchContext.newBuilder().setMetadata(new Metadata()).build());
    assertThat(absentResult.matched).isFalse();
    assertThat(absentResult.actions).hasSize(1);
    assertThat(absentResult.actions.get(0).getName()).isEqualTo("A_on_no_match");

    // 2. Missed key -> on_no_match (keep_matching=true)
    MatchResult<TypedExtensionConfig> missedResult =
        exactMatcher.match(MatchContext.newBuilder()
            .setMetadata(metadataWith("key", "other")).build());
    assertThat(missedResult.matched).isFalse();
    assertThat(missedResult.actions).hasSize(1);
    assertThat(missedResult.actions.get(0).getName()).isEqualTo("A_on_no_match");

    // 3. Matched entry with keep_matching=true -> on_no_match (keep_matching=true)
    MatchResult<TypedExtensionConfig> keepResult =
        exactMatcher.match(MatchContext.newBuilder()
            .setMetadata(metadataWith("key", "val")).build());
    assertThat(keepResult.matched).isFalse();
    assertThat(keepResult.actions).hasSize(2);
    assertThat(keepResult.actions.get(0).getName()).isEqualTo("A1");
    assertThat(keepResult.actions.get(1).getName()).isEqualTo("A_on_no_match");

    // 4. Nested matcher in on_no_match with keep_matching=true on prefix_match_map
    Matcher nestedOnNoMatch = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("inner"))
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("hit", actionOnMatch("A_nested", false))))
        .build();
    Matcher prefixWithNestedKeepOnNoMatch = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("path"))
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("/p", actionOnMatch("A_prefix", true))))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setMatcher(nestedOnNoMatch)
            .setKeepMatching(true))
        .build();
    Metadata m = metadataWith("path", "/p/x");
    m.put(Metadata.Key.of("inner", Metadata.ASCII_STRING_MARSHALLER), "hit");
    MatchResult<TypedExtensionConfig> prefixResult =
        UnifiedMatcher.fromProto(prefixWithNestedKeepOnNoMatch)
            .match(MatchContext.newBuilder().setMetadata(m).build());
    assertThat(prefixResult.matched).isFalse();
    assertThat(prefixResult.actions).hasSize(2);
    assertThat(prefixResult.actions.get(0).getName()).isEqualTo("A_prefix");
    assertThat(prefixResult.actions.get(1).getName()).isEqualTo("A_nested");
  }

  @Test
  public void matcherTree_exactMatch_keepMatching_noOnNoMatch() {
    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("key"))
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("val", actionOnMatch("A1", true))))
        .build();
    MatchResult<TypedExtensionConfig> result = UnifiedMatcher.fromProto(proto)
        .match(MatchContext.newBuilder().setMetadata(metadataWith("key", "val")).build());
    assertThat(result.matched).isFalse();
    assertThat(result.actions).hasSize(1);
    assertThat(result.actions.get(0).getName()).isEqualTo("A1");
  }

  @Test
  public void matcherTree_emptyStringValue_matchesEmptyKey_unlikeAbsent() {
    Matcher exactProto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("key"))
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("", actionOnMatch("exact_empty", false))))
        .setOnNoMatch(actionOnMatch("fallback", false))
        .build();
    Matcher prefixProto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(headerInput("key"))
            .setPrefixMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("", actionOnMatch("prefix_empty", false))))
        .setOnNoMatch(actionOnMatch("fallback", false))
        .build();
    UnifiedMatcher<TypedExtensionConfig> exactMatcher = UnifiedMatcher.fromProto(exactProto);
    UnifiedMatcher<TypedExtensionConfig> prefixMatcher = UnifiedMatcher.fromProto(prefixProto);

    MatchContext emptyValueCtx =
        MatchContext.newBuilder().setMetadata(metadataWith("key", "")).build();
    MatchResult<TypedExtensionConfig> exactEmptyResult = exactMatcher.match(emptyValueCtx);
    assertThat(exactEmptyResult.matched).isTrue();
    assertThat(exactEmptyResult.actions).hasSize(1);
    assertThat(exactEmptyResult.actions.get(0).getName()).isEqualTo("exact_empty");

    MatchResult<TypedExtensionConfig> prefixEmptyResult = prefixMatcher.match(emptyValueCtx);
    assertThat(prefixEmptyResult.matched).isTrue();
    assertThat(prefixEmptyResult.actions).hasSize(1);
    assertThat(prefixEmptyResult.actions.get(0).getName()).isEqualTo("prefix_empty");

    MatchContext absentCtx = MatchContext.newBuilder().setMetadata(new Metadata()).build();
    MatchResult<TypedExtensionConfig> exactAbsentResult = exactMatcher.match(absentCtx);
    assertThat(exactAbsentResult.matched).isTrue();
    assertThat(exactAbsentResult.actions).hasSize(1);
    assertThat(exactAbsentResult.actions.get(0).getName()).isEqualTo("fallback");

    MatchResult<TypedExtensionConfig> prefixAbsentResult = prefixMatcher.match(absentCtx);
    assertThat(prefixAbsentResult.matched).isTrue();
    assertThat(prefixAbsentResult.actions).hasSize(1);
    assertThat(prefixAbsentResult.actions.get(0).getName()).isEqualTo("fallback");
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
