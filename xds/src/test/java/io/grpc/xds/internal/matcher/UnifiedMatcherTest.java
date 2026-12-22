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
import com.github.xds.type.matcher.v3.RegexMatcher;
import com.github.xds.type.matcher.v3.StringMatcher;
import com.google.common.io.BaseEncoding;
import com.google.protobuf.Any;
import io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput;
import io.grpc.Metadata;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class UnifiedMatcherTest {

  @Test
  public void matcherList_proceedsToNextMatcher_ifNestedNoMatch() {
    // matcher1: predicate matches, but nested matcher returns no-match (matched=false)
    // matcher2: predicate matches, and returns action "action2"
    // Expect: matcher1 fails to match, so we proceed to evaluate matcher2,
    // which successfully matches and returns action2.
    
    Matcher.MatcherList.FieldMatcher fm1 = Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(createHeaderMatchPredicate("h", "v"))
        .setOnMatch(Matcher.OnMatch.newBuilder()
            .setMatcher(Matcher.newBuilder())) // nested matcher that doesn't match
        .build();
    Matcher.MatcherList.FieldMatcher fm2 = Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(createHeaderMatchPredicate("h", "v"))
        .setOnMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("action2")))
        .build();
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(fm1)
            .addMatchers(fm2))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("no-match")))
        .build();

    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("h", "v"))
        .setPath("/test/path")
        .setHost("test.host")
        .setMethod("GET")
        .setId("test-id")
        .build();
    
    assertThat(context.getId()).isEqualTo("test-id");
    assertThat(context.getPath()).isEqualTo("/test/path");
    assertThat(context.getHost()).isEqualTo("test.host");
    assertThat(context.getMethod()).isEqualTo("GET");
    
    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    assertThat(result.actions.get(result.actions.size() - 1).getName()).isEqualTo("action2");
  }

  @Test
  public void matcherList_noMatch_returnsNoMatch() {
    Matcher.MatcherList.FieldMatcher fm1 = Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(createHeaderMatchPredicate("h", "missing"))
        .setOnMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("action1")))
        .build();
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder().addMatchers(fm1))
        .build();

    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("h", "v"))
        .build();
    
    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isFalse();
    assertThat(result.actions).isEmpty();
  }

  @Test
  public void matcherTree_exactMatch_fallsBackToOnNoMatch_ifNestedNoMatch() {
    Matcher nestedNoMatch = Matcher.newBuilder()
        .build();

    Matcher proto = Matcher.newBuilder()
        .setMatcherTree(Matcher.MatcherTree.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(
                HttpRequestHeaderMatchInput.newBuilder()
                        .setHeaderName("key").build())))
            .setExactMatchMap(Matcher.MatcherTree.MatchMap.newBuilder()
                .putMap("found", Matcher.OnMatch.newBuilder().setMatcher(nestedNoMatch).build())))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("tree-no-match")))
        .build();

    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("key", "found"))
        .build();

    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    assertThat(result.actions).hasSize(1);
    assertThat(result.actions.get(0).getName()).isEqualTo("tree-no-match");
  }

  @Test
  public void stringMatcherAdapter_nonStringInputThrows() throws Exception {
    io.grpc.xds.internal.Matchers.StringMatcher stringMatcher = 
        io.grpc.xds.internal.Matchers.StringMatcher.forExact("val", false);
    Class<?> adapterClass = Class.forName(
        "io.grpc.xds.internal.matcher.PredicateEvaluator"
            + "$SinglePredicateEvaluator$StringMatcherAdapter");
    java.lang.reflect.Constructor<?> constructor = 
        adapterClass.getDeclaredConstructor(io.grpc.xds.internal.Matchers.StringMatcher.class);
    constructor.setAccessible(true);
    io.grpc.xds.internal.matcher.Matcher adapter = 
        (io.grpc.xds.internal.matcher.Matcher) constructor.newInstance(stringMatcher);
    
    try {
      adapter.match(123);
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains(
          "StringMatcher expected a String input, but received: java.lang.Integer");
    }
  }

  @Test
  public void stringMatcher_contains_ignoreCase() {
    Matcher.MatcherList.Predicate.SinglePredicate predicate = 
        Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
        .setInput(TypedExtensionConfig.newBuilder()
            .setTypedConfig(Any.pack(
                HttpRequestHeaderMatchInput.newBuilder()
                .setHeaderName("key").build())))
        .setValueMatch(StringMatcher.newBuilder()
            .setContains("WoRlD")
            .setIgnoreCase(true))
        .build();

    PredicateEvaluator evaluator = PredicateEvaluator.fromProto(
        Matcher.MatcherList.Predicate.newBuilder().setSinglePredicate(predicate).build());
    
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("key", "hello world"))
        .build();
    
    assertThat(evaluator.evaluate(context)).isTrue();
  }

  @Test
  public void andMatcher_allTrue_matches() {
    Matcher.MatcherList.Predicate h1 = createHeaderMatchPredicate("h", "v");
    Matcher.MatcherList.Predicate h2 = createHeaderMatchPredicate("h", "v");
    
    PredicateEvaluator eval = PredicateEvaluator.fromProto(
        Matcher.MatcherList.Predicate.newBuilder()
            .setAndMatcher(Matcher.MatcherList.Predicate.PredicateList.newBuilder()
                .addPredicate(h1).addPredicate(h2)).build());
    
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("h", "v"))
        .build();
    assertThat(eval.evaluate(context)).isTrue();
  }

  @Test
  public void andMatcher_oneFalse_fails() {
    Matcher.MatcherList.Predicate h1 = createHeaderMatchPredicate("h", "v");
    Matcher.MatcherList.Predicate h2 = createHeaderMatchPredicate("h", "x");
    
    PredicateEvaluator eval = PredicateEvaluator.fromProto(
        Matcher.MatcherList.Predicate.newBuilder()
            .setAndMatcher(Matcher.MatcherList.Predicate.PredicateList.newBuilder()
                .addPredicate(h1).addPredicate(h2)).build());
    
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("h", "v"))
        .build();
    assertThat(eval.evaluate(context)).isFalse();
  }

  @Test
  public void orMatcher_oneTrue_matches() {
    Matcher.MatcherList.Predicate h1 = createHeaderMatchPredicate("h", "x"); // fail
    Matcher.MatcherList.Predicate h2 = createHeaderMatchPredicate("h", "v"); // match
    
    PredicateEvaluator eval = PredicateEvaluator.fromProto(
        Matcher.MatcherList.Predicate.newBuilder()
            .setOrMatcher(Matcher.MatcherList.Predicate.PredicateList.newBuilder()
                .addPredicate(h1).addPredicate(h2)).build());
    
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("h", "v"))
        .build();
    assertThat(eval.evaluate(context)).isTrue();
  }

  @Test
  public void orMatcher_allFalse_fails() {
    Matcher.MatcherList.Predicate h1 = createHeaderMatchPredicate("h", "x"); // fail
    Matcher.MatcherList.Predicate h2 = createHeaderMatchPredicate("h", "y"); // fail
    
    PredicateEvaluator eval = PredicateEvaluator.fromProto(
        Matcher.MatcherList.Predicate.newBuilder()
            .setOrMatcher(Matcher.MatcherList.Predicate.PredicateList.newBuilder()
                .addPredicate(h1).addPredicate(h2)).build());
    
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("h", "v"))
        .build();
    assertThat(eval.evaluate(context)).isFalse();
  }

  @Test
  public void notMatcher_invert() {
    Matcher.MatcherList.Predicate h1 = createHeaderMatchPredicate("h", "v");
    PredicateEvaluator eval = PredicateEvaluator.fromProto(
        Matcher.MatcherList.Predicate.newBuilder()
            .setNotMatcher(h1).build());
    
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("h", "v"))
        .build();
    assertThat(eval.evaluate(context)).isFalse();

    context = MatchContext.newBuilder()
        .setMetadata(metadataWith("h", "x"))
        .build();
    assertThat(eval.evaluate(context)).isTrue();
  }

  @Test
  public void matchInput_headerName_binary() {
    String headerName = "test-bin";
    byte[] bytes = new byte[] {1, 2, 3};
    String expected = BaseEncoding.base64().encode(bytes);
    
    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of(headerName, Metadata.BINARY_BYTE_MARSHALLER), bytes);
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .build();
    
    HttpRequestHeaderMatchInput proto = 
        HttpRequestHeaderMatchInput.newBuilder()
        .setHeaderName(headerName).build();
    MatchInput input = UnifiedMatcher.resolveInput(
        TypedExtensionConfig.newBuilder()
            .setTypedConfig(Any.pack(proto)).build());
    
    assertThat(input.apply(context)).isEqualTo(expected);
  }

  @Test
  public void matchInput_headerName_binary_aggregation() {
    String headerName = "test-bin";
    byte[] v1 = new byte[] {1, 2, 3};
    byte[] v2 = new byte[] {4, 5, 6};
    String expected = BaseEncoding.base64().encode(v1) + "," 
        + BaseEncoding.base64().encode(v2);
    
    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of(headerName, Metadata.BINARY_BYTE_MARSHALLER), v1);
    metadata.put(Metadata.Key.of(headerName, Metadata.BINARY_BYTE_MARSHALLER), v2);
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .build();
    
    HttpRequestHeaderMatchInput proto = 
        HttpRequestHeaderMatchInput.newBuilder()
        .setHeaderName(headerName).build();
    MatchInput input = UnifiedMatcher.resolveInput(
        TypedExtensionConfig.newBuilder()
            .setTypedConfig(Any.pack(proto)).build());
    
    assertThat(input.apply(context)).isEqualTo(expected);
  }

  @Test
  public void matchInput_headerName_binary_missing() {
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(new Metadata())
        .build();
    
    HttpRequestHeaderMatchInput proto = 
        HttpRequestHeaderMatchInput.newBuilder()
        .setHeaderName("missing-bin").build();
    MatchInput input = UnifiedMatcher.resolveInput(
        TypedExtensionConfig.newBuilder()
            .setTypedConfig(Any.pack(proto)).build());
    
    assertThat(input.apply(context)).isNull();
  }

  @Test
  public void matchInput_headerName_reservedHeadersUnknownPseudoAndPaddedBinary() {
    byte[] fourBytes = new byte[] {0, 1, 2, 3};
    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("x-custom", Metadata.ASCII_STRING_MARSHALLER), "from-meta");
    metadata.put(Metadata.Key.of("foo-bin", Metadata.BINARY_BYTE_MARSHALLER), new byte[] {1, 2, 3});
    metadata.put(Metadata.Key.of("host", Metadata.ASCII_STRING_MARSHALLER), "meta-host");
    metadata.put(
        Metadata.Key.of("content-type", Metadata.ASCII_STRING_MARSHALLER),
        "application/grpc+proto");
    metadata.put(Metadata.Key.of("four-bin", Metadata.BINARY_BYTE_MARSHALLER), fourBytes);

    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .setPath("/svc/method")
        .setMethod("POST")
        .setHost("ctx-host")
        .build();
    assertThat(new HeaderMatchInput(":path").apply(context)).isEqualTo("/svc/method");
    assertThat(new HeaderMatchInput(":method").apply(context)).isEqualTo("POST");
    assertThat(new HeaderMatchInput(":authority").apply(context)).isEqualTo("ctx-host");
    assertThat(new HeaderMatchInput("host").apply(context)).isEqualTo("ctx-host");
    assertThat(new HeaderMatchInput("content-type").apply(context)).isEqualTo("application/grpc");
    assertThat(new HeaderMatchInput(":scheme").apply(context)).isNull();
    assertThat(new HeaderMatchInput(":x-custom").apply(context)).isNull();
    assertThat(new HeaderMatchInput(":foo-bin").apply(context)).isNull();
    String encoded = new HeaderMatchInput("four-bin").apply(context);
    assertThat(encoded).isEqualTo(BaseEncoding.base64().encode(fourBytes));
    assertThat(encoded).endsWith("==");

    MatchContext nullHostCtx = MatchContext.newBuilder()
        .setMetadata(metadata)
        .setPath("/svc/method")
        .setMethod("POST")
        .build();
    assertThat(new HeaderMatchInput("host").apply(nullHostCtx)).isNull();
    assertThat(new HeaderMatchInput(":authority").apply(nullHostCtx)).isNull();
  }

  @Test
  public void matchInput_headerName_te_returnsNull() {
    String headerName = "te";
    Metadata metadata = new Metadata();
    // "te" is technically ASCII.
    metadata.put(
        Metadata.Key.of(headerName, Metadata.ASCII_STRING_MARSHALLER), "trailers");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .build();

    HttpRequestHeaderMatchInput proto = 
        HttpRequestHeaderMatchInput.newBuilder()
        .setHeaderName("te").build();
    MatchInput input = UnifiedMatcher.resolveInput(
        TypedExtensionConfig.newBuilder()
            .setTypedConfig(Any.pack(proto)).build());
    
    assertThat(input.apply(context)).isNull();
  }

  @Test
  public void noOpMatcher_delegatesToOnNoMatch() {
    Matcher proto = Matcher.newBuilder()
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("no-match-action")))
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    MatchResult<TypedExtensionConfig> result = matcher.match(MatchContext.newBuilder().build());
    
    assertThat(result.matched).isTrue();
    assertThat(result.actions).isNotEmpty();
    assertThat(result.actions.get(result.actions.size() - 1).getName())
        .isEqualTo("no-match-action");
  }

  @Test
  public void matcherRunner_checkMatch_returnsActions() {
    Matcher proto = Matcher.newBuilder()
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("action")))
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    List<TypedExtensionConfig> actions =
        MatcherRunner.checkMatch(matcher, MatchContext.newBuilder().build());
    assertThat(actions).hasSize(1);
    assertThat(actions.get(0).getName()).isEqualTo("action");
  }

  @Test
  public void matcherRunner_checkMatch_returnsNullOnNoMatch() {
    Matcher proto = Matcher.newBuilder()
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    List<TypedExtensionConfig> actions =
        MatcherRunner.checkMatch(matcher, MatchContext.newBuilder().build());
    assertThat(actions).isNull();
  }

  @Test
  public void singlePredicate_stringMatcher_safeRegex_matches() {
    Matcher.MatcherList.Predicate.SinglePredicate predicate = 
        Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
        .setInput(TypedExtensionConfig.newBuilder()
             .setTypedConfig(Any.pack(
                 HttpRequestHeaderMatchInput.newBuilder()
                 .setHeaderName("k").build())))
        .setValueMatch(StringMatcher.newBuilder()
            .setSafeRegex(RegexMatcher.newBuilder()
                .setRegex("v.*"))) // v followed by anything
        .build();
    PredicateEvaluator eval = PredicateEvaluator.fromProto(
        Matcher.MatcherList.Predicate.newBuilder().setSinglePredicate(predicate).build());
    
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("k", "val"))
        .build();
    assertThat(eval.evaluate(context)).isTrue();

    context = MatchContext.newBuilder()
        .setMetadata(metadataWith("k", "xal"))
        .build();
    assertThat(eval.evaluate(context)).isFalse();
  }

  @Test
  public void singlePredicate_stringMatcher_suffix_matches() {
    Matcher.MatcherList.Predicate.SinglePredicate predicate = 
        Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
        .setInput(TypedExtensionConfig.newBuilder()
             .setTypedConfig(Any.pack(
                 HttpRequestHeaderMatchInput.newBuilder()
                 .setHeaderName("k").build())))
        .setValueMatch(StringMatcher.newBuilder()
            .setSuffix("tail"))
        .build();
    PredicateEvaluator eval = PredicateEvaluator.fromProto(
        Matcher.MatcherList.Predicate.newBuilder().setSinglePredicate(predicate).build());
    
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("k", "detail"))
        .build();
    assertThat(eval.evaluate(context)).isTrue();

    context = MatchContext.newBuilder()
        .setMetadata(metadataWith("k", "detai"))
        .build();
    assertThat(eval.evaluate(context)).isFalse();
  }

  @Test
  public void singlePredicate_stringMatcher_prefix_matches() {
    Matcher.MatcherList.Predicate.SinglePredicate predicate = 
        Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
        .setInput(TypedExtensionConfig.newBuilder()
             .setTypedConfig(Any.pack(
                 HttpRequestHeaderMatchInput.newBuilder()
                 .setHeaderName("k").build())))
        .setValueMatch(StringMatcher.newBuilder()
            .setPrefix("pre"))
        .build();
    PredicateEvaluator eval = PredicateEvaluator.fromProto(
        Matcher.MatcherList.Predicate.newBuilder().setSinglePredicate(predicate).build());
    
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("k", "prefix"))
        .build();
    assertThat(eval.evaluate(context)).isTrue();
  }

  @Test
  public void matcherList_keepMatching() {
    Matcher.MatcherList.FieldMatcher fm1 = Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(createHeaderMatchPredicate("h1", "v"))
        .setOnMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("action1"))
            .setKeepMatching(true))
        .build();

    Matcher.MatcherList.FieldMatcher fm2 = Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(createHeaderMatchPredicate("h2", "v"))
        .setOnMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("action2")))
        .build();

    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(fm1)
            .addMatchers(fm2))
        .build();

    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("h1", Metadata.ASCII_STRING_MARSHALLER), "v");
    metadata.put(Metadata.Key.of("h2", Metadata.ASCII_STRING_MARSHALLER), "v");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .build();

    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    assertThat(result.actions).hasSize(2);
    assertThat(result.actions.get(0).getName()).isEqualTo("action1");
    assertThat(result.actions.get(1).getName()).isEqualTo("action2");
  }

  @Test
  public void matcherList_keepMatching_fallsThroughToOnNoMatch() {
    Matcher.MatcherList.FieldMatcher fm1 = Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(createHeaderMatchPredicate("h1", "v"))
        .setOnMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("action1"))
            .setKeepMatching(true))
        .build();

    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(fm1)) 
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("no-match")))
        .build();

    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("h1", "v"))
        .build();

    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    // onNoMatch IS executed because m1 had keepMatching=true and we reached end of list
    assertThat(result.actions).hasSize(2);
    assertThat(result.actions.get(0).getName()).isEqualTo("action1");
    assertThat(result.actions.get(1).getName()).isEqualTo("no-match");
  }

  @Test
  public void matcherList_example1_simpleLinearMatch() {
    Matcher.MatcherList.FieldMatcher fm1 = Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(createHeaderMatchPredicate("h1", "v")) // No match
        .setOnMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("action1")))
        .build();
    Matcher.MatcherList.FieldMatcher fm2 = Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(createHeaderMatchPredicate("h2", "v")) // Match
        .setOnMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("action2")))
        .build();
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder().addMatchers(fm1).addMatchers(fm2))
        .build();
        
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("h2", "v"))
        .build();
    
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    assertThat(result.actions).isNotEmpty();
    assertThat(result.actions.get(result.actions.size() - 1).getName()).isEqualTo("action2");
  }

  @Test
  public void matcherList_example2_keepMatching() {
    // M1 matches, keep_matching=true -> action1
    // M2 matches -> action2
    // Result: [action1, action2]
    Matcher.MatcherList.FieldMatcher fm1 = Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(createHeaderMatchPredicate("h", "v"))
        .setOnMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("action1"))
            .setKeepMatching(true))
        .build();
    Matcher.MatcherList.FieldMatcher fm2 = Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(createHeaderMatchPredicate("h", "v"))
        .setOnMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("action2")))
        .build();
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder().addMatchers(fm1).addMatchers(fm2))
        .build();
        
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("h", "v"))
        .build();
    
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    assertThat(result.actions).hasSize(2);
    assertThat(result.actions.get(0).getName()).isEqualTo("action1");
    assertThat(result.actions.get(1).getName()).isEqualTo("action2");
  }

  @Test
  public void matcherList_example3_nestedMatcher() {
    // M1 matches -> nested M2
    // M2 matches -> action2
    Matcher.MatcherList.FieldMatcher fm1 = Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(createHeaderMatchPredicate("h1", "v"))
        .setOnMatch(Matcher.OnMatch.newBuilder()
            .setMatcher(Matcher.newBuilder()
                .setMatcherList(Matcher.MatcherList.newBuilder()
                    .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                        .setPredicate(createHeaderMatchPredicate("h2", "v"))
                        .setOnMatch(Matcher.OnMatch.newBuilder()
                            .setAction(TypedExtensionConfig.newBuilder().setName("action2")))))))
        .build();
    
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder().addMatchers(fm1))
        .build();
    
    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("h1", Metadata.ASCII_STRING_MARSHALLER), "v");
    metadata.put(Metadata.Key.of("h2", Metadata.ASCII_STRING_MARSHALLER), "v");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .build();
    
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    assertThat(result.actions).isNotEmpty();
    assertThat(result.actions.get(result.actions.size() - 1).getName()).isEqualTo("action2");
  }
  

  @Test
  public void matcherList_keepMatching_verification() {
    // Verifying gRFC logic:
    // If a matcher sets keep_matching=true, we add its action and continue.
    // If subsequent matchers also match, we add their actions too.
    
    Matcher.MatcherList.FieldMatcher fm1 = Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(createHeaderMatchPredicate("h", "v"))
        .setOnMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("a1"))
            .setKeepMatching(true))
        .build();
    Matcher.MatcherList.FieldMatcher fm2 = Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(createHeaderMatchPredicate("h", "v"))
        .setOnMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("a2"))
            .setKeepMatching(true))
        .build();
    Matcher.MatcherList.FieldMatcher fm3 = Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(createHeaderMatchPredicate("h", "v"))
        .setOnMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("a3"))) // stops here
        .build();
        
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(fm1).addMatchers(fm2).addMatchers(fm3))
        .build();
        
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadataWith("h", "v"))
        .build();

    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    assertThat(result.actions).hasSize(3);
    assertThat(result.actions.get(0).getName()).isEqualTo("a1");
    assertThat(result.actions.get(1).getName()).isEqualTo("a2");
    assertThat(result.actions.get(2).getName()).isEqualTo("a3");
  }

  @Test
  public void absentInput_matchesNothingAndNotPredicateMatches() {
    Matcher.MatcherList.Predicate exactEmpty = createHeaderMatchPredicate("x-missing", "");
    Matcher.MatcherList.Predicate regexAll = Matcher.MatcherList.Predicate.newBuilder()
        .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
            .setInput(exactEmpty.getSinglePredicate().getInput())
            .setValueMatch(StringMatcher.newBuilder()
                .setSafeRegex(RegexMatcher.newBuilder().setRegex(".*"))))
        .build();
    MatchContext emptyCtx = MatchContext.newBuilder().setMetadata(new Metadata()).build();

    Matcher listMatcher = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(fieldMatcher(exactEmpty, action("matched", false)))
            .addMatchers(fieldMatcher(regexAll, action("matched", false))))
        .build();
    assertThat(UnifiedMatcher.fromProto(listMatcher).match(emptyCtx).matched).isFalse();

    Matcher notAbsent = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(fieldMatcher(
                Matcher.MatcherList.Predicate.newBuilder().setNotMatcher(exactEmpty).build(),
                action("matched", false))))
        .build();
    assertMatchNames(notAbsent, emptyCtx, true, "matched");
  }

  @Test
  public void matcherList_onNoMatch_keepMatchingTrue_returnsNoMatchAndContinuesOuter() {
    Matcher.MatcherList.Predicate pred = createHeaderMatchPredicate("h1", "v1");
    Matcher innerList = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(fieldMatcher(pred, action("inner_rule", true))))
        .setOnNoMatch(action("inner_on_no_match", true))
        .build();
    MatchContext ctx = MatchContext.newBuilder().setMetadata(metadataWith("h1", "v1")).build();
    assertMatchNames(innerList, ctx, false, "inner_rule", "inner_on_no_match");

    Matcher outerList = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(fieldMatcher(pred, Matcher.OnMatch.newBuilder()
                .setMatcher(innerList).build()))
            .addMatchers(fieldMatcher(pred, action("outer_next", false))))
        .build();
    assertMatchNames(outerList, ctx, true, "inner_rule", "inner_on_no_match", "outer_next");
  }

  @Test
  public void noOpMatcher_onNoMatch_keepMatchingTrue_returnsNoMatchAndContinuesOuter() {
    MatchContext emptyCtx = MatchContext.newBuilder().build();
    Matcher noOpLeaf = Matcher.newBuilder().setOnNoMatch(action("noop_action", true)).build();
    assertMatchNames(noOpLeaf, emptyCtx, false, "noop_action");

    Matcher noOpNested = Matcher.newBuilder()
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setMatcher(Matcher.newBuilder().setOnNoMatch(action("nested_action", false)))
            .setKeepMatching(true))
        .build();
    assertMatchNames(noOpNested, emptyCtx, false, "nested_action");

    Matcher outer = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(fieldMatcher(createHeaderMatchPredicate("h", "v"),
                Matcher.OnMatch.newBuilder().setMatcher(noOpLeaf).build())))
        .setOnNoMatch(action("outer_fallback", false))
        .build();
    assertMatchNames(outer, MatchContext.newBuilder().setMetadata(metadataWith("h", "v")).build(),
        true, "noop_action", "outer_fallback");
  }

  @Test
  public void matchContext_builderValidationAndDefaults() {
    assertThrows(NullPointerException.class, () -> MatchContext.newBuilder().setMetadata(null));
    MatchContext defaultCtx = MatchContext.newBuilder().setHost(null).build();
    assertThat(defaultCtx.getMetadata()).isNotNull();
    assertThat(defaultCtx.getMetadata().keys()).isEmpty();
    assertThat(defaultCtx.getHost()).isNull();
  }

  @Test
  public void matcherList_basicMatchWithKeepMatching() {
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(fieldMatcher(createHeaderMatchPredicate("h", "v"), action("match", true))))
        .build();
    MatchResult<String> result = UnifiedMatcher
        .fromProto(proto, /* allowKeepMatching= */ true, TypedExtensionConfig::getName)
        .match(MatchContext.newBuilder().setMetadata(metadataWith("h", "v")).build());
    assertThat(result.matched).isFalse();
    assertThat(result.actions).containsExactly("match");
  }

  @Test
  public void matcherList_keepMatchingFalse_stopsWithoutEvaluatingLaterRule() {
    Metadata.Key<byte[]> boomKey = Metadata.Key.of(
        "boom-bin", new Metadata.BinaryStreamMarshaller<byte[]>() {
          @Override
          public InputStream toStream(byte[] value) {
            throw new AssertionError("must not evaluate");
          }

          @Override
          public byte[] parseStream(InputStream stream) {
            throw new AssertionError("unexpected");
          }
        });
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(fieldMatcher(
                createHeaderMatchPredicate("h", "v"), action("action1", false)))
            .addMatchers(fieldMatcher(
                createHeaderMatchPredicate("boom-bin", "anything"), action("action2", false))))
        .build();
    UnifiedMatcher<String> matcher = UnifiedMatcher.fromProto(
        proto, /* allowKeepMatching= */ false, TypedExtensionConfig::getName);

    Metadata matching = metadataWith("h", "v");
    matching.put(boomKey, new byte[] {1});
    MatchResult<String> result =
        matcher.match(MatchContext.newBuilder().setMetadata(matching).build());
    assertThat(result.matched).isTrue();
    assertThat(result.actions).containsExactly("action1");

    Metadata missFirst = new Metadata();
    missFirst.put(boomKey, new byte[] {1});
    assertThrows(AssertionError.class,
        () -> matcher.match(MatchContext.newBuilder().setMetadata(missFirst).build()));
  }

  @Test
  public void matcherList_matchIgnoredIfNestedMatcherListDoesNotMatch() {
    Matcher nested = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(fieldMatcher(
                createHeaderMatchPredicate("inner", "miss"), action("nested_action", false))))
        .build();
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(fieldMatcher(createHeaderMatchPredicate("h", "v"),
                Matcher.OnMatch.newBuilder().setMatcher(nested).build()))
            .addMatchers(fieldMatcher(
                createHeaderMatchPredicate("h", "v"), action("action2", false))))
        .build();
    MatchResult<String> result = UnifiedMatcher
        .fromProto(proto, /* allowKeepMatching= */ false, TypedExtensionConfig::getName)
        .match(MatchContext.newBuilder().setMetadata(metadataWith("h", "v")).build());
    assertThat(result.matched).isTrue();
    assertThat(result.actions).containsExactly("action2");
  }

  @Test
  public void matcherList_onNoMatch_publicFromProto() {
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(fieldMatcher(
                createHeaderMatchPredicate("h", "v"), action("matched", false))))
        .setOnNoMatch(action("no_match", false))
        .build();
    MatchResult<String> result = UnifiedMatcher
        .fromProto(proto, /* allowKeepMatching= */ false, TypedExtensionConfig::getName)
        .match(MatchContext.newBuilder().setMetadata(metadataWith("h", "other")).build());
    assertThat(result.matched).isTrue();
    assertThat(result.actions).containsExactly("no_match");
  }

  @Test
  public void matcherList_keepMatchingTrue_continuesMatchingPublicFromProto() {
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(fieldMatcher(
                createHeaderMatchPredicate("h", "v"), action("action1", true)))
            .addMatchers(fieldMatcher(
                createHeaderMatchPredicate("h", "miss"), action("action2", true)))
            .addMatchers(fieldMatcher(
                createHeaderMatchPredicate("h", "v"), action("action3", false)))
            .addMatchers(fieldMatcher(
                createHeaderMatchPredicate("h", "v"), action("action4", false))))
        .build();
    MatchResult<String> result = UnifiedMatcher
        .fromProto(proto, /* allowKeepMatching= */ true, TypedExtensionConfig::getName)
        .match(MatchContext.newBuilder().setMetadata(metadataWith("h", "v")).build());
    assertThat(result.matched).isTrue();
    assertThat(result.actions).containsExactly("action1", "action3").inOrder();
  }

  @Test
  public void headerMatchInput_multiValueAscii_hostWithEmptyMetadata_andSafeRegexFullMatch() {
    Metadata multi = new Metadata();
    Metadata.Key<String> key = Metadata.Key.of("x-multi", Metadata.ASCII_STRING_MARSHALLER);
    multi.put(key, "a");
    multi.put(key, "b");
    assertThat(new HeaderMatchInput("x-multi").apply(
        MatchContext.newBuilder().setMetadata(multi).build())).isEqualTo("a,b");

    MatchContext hostOnly = MatchContext.newBuilder()
        .setMetadata(new Metadata()).setHost("host").build();
    assertThat(new HeaderMatchInput("host").apply(hostOnly)).isEqualTo("host");
    assertThat(new HeaderMatchInput(":authority").apply(hostOnly)).isEqualTo("host");

    Matcher regexMatcher = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(fieldMatcher(
                Matcher.MatcherList.Predicate.newBuilder()
                    .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                        .setInput(TypedExtensionConfig.newBuilder()
                            .setTypedConfig(Any.pack(HttpRequestHeaderMatchInput.newBuilder()
                                .setHeaderName("x-re").build())))
                        .setValueMatch(StringMatcher.newBuilder().setSafeRegex(
                            RegexMatcher.newBuilder().setRegex("regex.*"))))
                    .build(),
                action("hit", false))))
        .build();
    UnifiedMatcher<String> compiled = UnifiedMatcher.fromProto(
        regexMatcher, /* allowKeepMatching= */ false, TypedExtensionConfig::getName);
    assertThat(compiled.match(
        MatchContext.newBuilder().setMetadata(metadataWith("x-re", "regex-test")).build()).matched)
        .isTrue();
    assertThat(compiled.match(
        MatchContext.newBuilder().setMetadata(metadataWith("x-re", "xx-regex-test")).build())
        .matched).isFalse();
    assertThat(compiled.match(
        MatchContext.newBuilder().setMetadata(metadataWith("x-re", "Regex-test")).build()).matched)
        .isFalse();
  }

  private static Matcher.OnMatch action(String name, boolean keepMatching) {
    return Matcher.OnMatch.newBuilder()
        .setAction(TypedExtensionConfig.newBuilder().setName(name))
        .setKeepMatching(keepMatching)
        .build();
  }

  private static Matcher.MatcherList.FieldMatcher fieldMatcher(
      Matcher.MatcherList.Predicate predicate, Matcher.OnMatch onMatch) {
    return Matcher.MatcherList.FieldMatcher.newBuilder()
        .setPredicate(predicate).setOnMatch(onMatch).build();
  }

  private static void assertMatchNames(
      Matcher proto, MatchContext ctx, boolean matched, String... names) {
    MatchResult<TypedExtensionConfig> result = UnifiedMatcher.fromProto(proto).match(ctx);
    assertThat(result.matched).isEqualTo(matched);
    List<String> actual = new ArrayList<>(result.actions.size());
    for (TypedExtensionConfig action : result.actions) {
      actual.add(action.getName());
    }
    assertThat(actual).containsExactly((Object[]) names).inOrder();
  }

  private static Matcher.MatcherList.Predicate createHeaderMatchPredicate(
      String name, String value) {
    return Matcher.MatcherList.Predicate.newBuilder()
        .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(
                    HttpRequestHeaderMatchInput.newBuilder()
                        .setHeaderName(name).build())))
            .setValueMatch(StringMatcher.newBuilder()
                .setExact(value)))
        .build();
  }

  private static Metadata metadataWith(String key, String value) {
    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER), value);
    return metadata;
  }
}
