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
import static org.junit.Assert.fail;

import com.github.xds.core.v3.TypedExtensionConfig;
import com.github.xds.type.matcher.v3.CelMatcher;
import com.github.xds.type.matcher.v3.HttpAttributesCelMatchInput;
import com.github.xds.type.matcher.v3.Matcher;
import com.github.xds.type.matcher.v3.StringMatcher;
import com.github.xds.type.v3.CelExpression;
import com.github.xds.type.v3.CelExtractString;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelProtoAbstractSyntaxTree;
import dev.cel.common.types.SimpleType;
import dev.cel.compiler.CelCompiler;
import dev.cel.compiler.CelCompilerFactory;
import dev.cel.expr.ParsedExpr;
import io.envoyproxy.envoy.type.matcher.v3.HttpRequestHeaderMatchInput;
import io.grpc.Metadata;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class CelStateMatcherTest {

  private static CelCompiler COMPILER;

  @BeforeClass
  public static void setupCompiler() {
    COMPILER = CelCompilerFactory.standardCelCompilerBuilder()
        .addVar("request", SimpleType.DYN)
        .build();
  }

  private static CelMatcher createCelMatcher(String expression) {
    try {
      CelAbstractSyntaxTree ast = COMPILER.compile(expression).getAst();
      CelProtoAbstractSyntaxTree protoAst = CelProtoAbstractSyntaxTree.fromCelAst(ast);
      return CelMatcher.newBuilder()
          .setExprMatch(CelExpression.newBuilder()
              .setCelExprChecked(protoAst.toCheckedExpr())
              .build())
          .build();
    } catch (Exception e) {
      throw new RuntimeException("Failed to create CelMatcher for test", e);
    }
  }

  @Test
  public void verifyCelExtractStringInputNotSupported() {
    CelExtractString proto = CelExtractString.getDefaultInstance();
    TypedExtensionConfig config = TypedExtensionConfig.newBuilder()
        .setTypedConfig(Any.pack(proto))
        .build();
    try {
      UnifiedMatcher.resolveInput(config);
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("Unsupported input type");
    }
  }

  @Test
  public void celMatcher_match() {
    CelMatcher celMatcher = createCelMatcher("request.path == '/good'");
    Matcher.MatcherList.Predicate.SinglePredicate predicate = 
        Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(
                    HttpAttributesCelMatchInput
                        .getDefaultInstance())))
            .setCustomMatch(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(celMatcher)))
            .build();
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                    .setSinglePredicate(predicate))
                .setOnMatch(Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("action1")))))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("no-match")))
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    MatchContext context = MatchContext.newBuilder()
        .setPath("/good")
        .setMetadata(new Metadata())
        .setId("123")
        .build();
    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    TypedExtensionConfig action = result.actions.get(result.actions.size() - 1);
    assertThat(action.getName()).isEqualTo("action1");
    
    context = MatchContext.newBuilder()
        .setPath("/bad")
        .setMetadata(new Metadata())
        .setId("123")
        .build();
    result = matcher.match(context);
    TypedExtensionConfig noMatchAction = result.actions.get(result.actions.size() - 1);
    assertThat(noMatchAction.getName()).isEqualTo("no-match");
  }

  @Test
  public void celMatcher_throwsIfReturnsString() {
    try {
      CelMatcherTestHelper.compile("'should be bool'");
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("must evaluate to boolean");
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  @Test
  public void celMatcher_runtimeReturnsString_throwsCelEvaluationException() throws Exception {
    dev.cel.runtime.CelRuntime.Program mockProgram =
        org.mockito.Mockito.mock(dev.cel.runtime.CelRuntime.Program.class);
    org.mockito.Mockito.when(
            mockProgram.eval(
                org.mockito.ArgumentMatchers.any(dev.cel.runtime.CelVariableResolver.class)))
        .thenReturn("not-a-bool");

    java.lang.reflect.Constructor<io.grpc.xds.internal.matcher.CelMatcher> constructor = 
        io.grpc.xds.internal.matcher.CelMatcher.class.getDeclaredConstructor(
            dev.cel.runtime.CelRuntime.Program.class);
    constructor.setAccessible(true);
    io.grpc.xds.internal.matcher.CelMatcher celMatcher = constructor.newInstance(mockProgram);

    try {
      dev.cel.runtime.CelVariableResolver resolver = new dev.cel.runtime.CelVariableResolver() {
        @Override
        public java.util.Optional<Object> find(String name) {
          return java.util.Optional.empty();
        }
      };
      celMatcher.match(resolver);
      fail("Should have thrown CelEvaluationException");
    } catch (dev.cel.runtime.CelEvaluationException e) {
      assertThat(e).hasMessageThat()
          .contains("CEL expression must evaluate to boolean, got: java.lang.String");
    }
  }

  @Test
  public void celMatcher_evaluationError_returnsFalse() {
    CelMatcher celMatcher = createCelMatcher("int(request.path) == 0");
    Matcher.MatcherList.Predicate.SinglePredicate predicate = 
        Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(
                    HttpAttributesCelMatchInput
                        .getDefaultInstance())))
            .setCustomMatch(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(celMatcher)))
            .build();
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                    .setSinglePredicate(predicate))
                .setOnMatch(Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("matched")))))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("no-match")))
        .build();

    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    MatchContext context = MatchContext.newBuilder()
        .setPath("not-an-int")
        .setMetadata(new Metadata())
        .setId("1")
        .build();

    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    assertThat(result.actions.get(result.actions.size() - 1).getName()).isEqualTo("no-match");
  }

  @Test
  public void celStringExtractor_throwsIfReturnsBool() {
    try {
      CelMatcherTestHelper.compileStringExtractor("true");
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("must evaluate to string");
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  @Test
  public void celMatcher_unsupportedInputThrows() {
    try {
      io.grpc.xds.internal.matcher.CelMatcher celMatcher = CelMatcherTestHelper.compile("true");
      celMatcher.match("Not a CelVariableResolver");
      fail("Should have thrown CelEvaluationException");
    } catch (Exception e) {
      assertThat(e.getClass().getName())
          .isEqualTo("dev.cel.runtime.CelEvaluationException");
      assertThat(e).hasMessageThat()
          .contains("Unsupported input type for CEL evaluation: java.lang.String");
    }
  }

  @Test
  public void celMatcher_nullInputThrows() {
    try {
      io.grpc.xds.internal.matcher.CelMatcher celMatcher = CelMatcherTestHelper.compile("true");
      celMatcher.match(null);
      fail("Should have thrown CelEvaluationException");
    } catch (Exception e) {
      assertThat(e.getClass().getName()).isEqualTo("dev.cel.runtime.CelEvaluationException");
      assertThat(e).hasMessageThat().contains("Unsupported input type for CEL evaluation: null");
    }
  }

  @Test
  public void celMatcher_headers() {
    CelMatcher celMatcher = createCelMatcher("request.headers['x-test'] == 'value'");
    Matcher.MatcherList.Predicate.SinglePredicate predicate = 
        Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(
                    HttpAttributesCelMatchInput
                        .getDefaultInstance())))
            .setCustomMatch(TypedExtensionConfig.newBuilder()
                .setTypedConfig(Any.pack(celMatcher)))
            .build();
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                    .setSinglePredicate(predicate))
                .setOnMatch(Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("matched")))))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("no-match")))
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    
    Metadata headers = new Metadata();
    headers.put(Metadata.Key.of("x-test", Metadata.ASCII_STRING_MARSHALLER), "value");
    MatchContext context = MatchContext.newBuilder()
        .setPath("/")
        .setMetadata(headers)
        .setId("123")
        .build();

    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    TypedExtensionConfig action = result.actions.get(result.actions.size() - 1);
    assertThat(action.getName()).isEqualTo("matched");
  }

  @Test
  public void requestUrlPath_available() {
    CelMatcher celMatcher = createCelMatcher("request.url_path == '/path/without/query'");
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                    .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                        .setInput(TypedExtensionConfig.newBuilder()
                            .setTypedConfig(Any.pack(
                                HttpAttributesCelMatchInput
                                    .getDefaultInstance())))
                        .setCustomMatch(TypedExtensionConfig.newBuilder()
                            .setTypedConfig(Any.pack(celMatcher)))))
                .setOnMatch(Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("matched")))))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("no-match")))
        .build();
    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    
    MatchContext context = MatchContext.newBuilder()
        .setPath("/path/without/query")
        .setMetadata(new Metadata())
        .setId("123")
        .build();
    
    MatchResult<TypedExtensionConfig> result = matcher.match(context);
    assertThat(result.matched).isTrue();
    assertThat(result.actions.get(result.actions.size() - 1).getName()).isEqualTo("matched");
  }

  @Test
  public void requestHeaders_equalityCheck_failsSafely() {
    // request.headers == {'a':'1','b':'2','c':'3'} requires entrySet(),
    // which throws UnsupportedOperationException
    // We want to ensure this is caught and treated as a mismatch or error, not a crash.
    // HeadersWrapper has 3 pseudo headers, 1 host alias, and content-type when populated (size 5).
    // We match size to force entrySet check.
    CelMatcher celMatcher = createCelMatcher(
        "request.headers == {'a':'1','b':'2','c':'3','d':'4','e':'5'}");
    Matcher proto = Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                    .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                        .setInput(TypedExtensionConfig.newBuilder()
                            .setTypedConfig(Any.pack(
                                HttpAttributesCelMatchInput
                                    .getDefaultInstance())))
                        .setCustomMatch(TypedExtensionConfig.newBuilder()
                            .setTypedConfig(Any.pack(celMatcher)))))
                .setOnMatch(Matcher.OnMatch.newBuilder()
                    .setAction(TypedExtensionConfig.newBuilder().setName("matched")))))
        .setOnNoMatch(Matcher.OnMatch.newBuilder()
            .setAction(TypedExtensionConfig.newBuilder().setName("no-match")))
        .build();

    UnifiedMatcher<TypedExtensionConfig> matcher = UnifiedMatcher.fromProto(proto);
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(new Metadata())
        .setPath("/")
        .setMethod("POST")
        .setHost("h")
        .build();
    assertThat(new HeadersWrapper(context).size()).isEqualTo(5);
    MatchResult<TypedExtensionConfig> result = matcher.match(context);

    assertThat(result.matched).isTrue();
    assertThat(result.actions).isNotEmpty();
    assertThat(result.actions.get(result.actions.size() - 1).getName()).isEqualTo("no-match");
  }

  @Test
  public void celMatcher_missingExprMatch_throws() {
    CelMatcher celProto = 
        CelMatcher.getDefaultInstance();
    Matcher.MatcherList.Predicate proto = Matcher.MatcherList.Predicate.newBuilder()
        .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
            .setInput(TypedExtensionConfig.newBuilder().setTypedConfig(Any.pack(
                HttpAttributesCelMatchInput.getDefaultInstance())))
            .setCustomMatch(TypedExtensionConfig.newBuilder().setTypedConfig(Any.pack(celProto))))
        .build();
    try {
      PredicateEvaluator.fromProto(proto);
      fail("Should have thrown");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("Invalid CelMatcher config");
    }
  }

  @Test
  public void invalidInputCombination_stringMatcherWithCelInput_throws() {
    try {
      UnifiedMatcher.fromProto(Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                  .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                      .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                          .setInput(TypedExtensionConfig.newBuilder()
                              .setTypedConfig(Any.pack(
                                  HttpAttributesCelMatchInput
                                      .getDefaultInstance())))
                          .setValueMatch(StringMatcher.newBuilder()
                              .setExact("any"))))))
          .build());
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat()
          .contains("Type mismatch");
    }
  }

  @Test
  public void celMatcher_wrongInput_throws() {
    HttpRequestHeaderMatchInput inputProto =
        HttpRequestHeaderMatchInput.newBuilder()
        .setHeaderName("test").build();
    CelMatcher celMatcherProto = createCelMatcher("true");

    try {
      UnifiedMatcher.fromProto(Matcher.newBuilder()
          .setMatcherList(Matcher.MatcherList.newBuilder()
              .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                  .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                      .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                          .setInput(TypedExtensionConfig.newBuilder()
                              .setTypedConfig(Any.pack(inputProto)))
                          .setCustomMatch(TypedExtensionConfig.newBuilder()
                              .setTypedConfig(Any.pack(celMatcherProto))
                              .setName("cel_matcher"))))
                   .setOnMatch(Matcher.OnMatch.newBuilder()
                       .setAction(TypedExtensionConfig.newBuilder().setName("action")))))
          .build());
      fail("Should have thrown IllegalArgumentException for incompatible input");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat()
          .contains("Type mismatch");
    }
  }

  @Test
  public void celMatcher_withoutCelExprChecked_throws() {
    CelMatcher celMatcherParsed = 
        CelMatcher.newBuilder()
        .setExprMatch(CelExpression.newBuilder()
            .setCelExprParsed(ParsedExpr.getDefaultInstance()))
        .build();

    try {
      UnifiedMatcher.fromProto(wrapInMatcher(celMatcherParsed));
      fail(
          "Should have thrown IllegalArgumentException for missing cel_expr_checked");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("Invalid CelMatcher config");
    }
  }

  @Test
  public void celMatcher_withCelExprString_throws() {
    ParsedExpr parsedExpr = 
        ParsedExpr.getDefaultInstance();
    CelMatcher celMatcherParsed = 
        CelMatcher.newBuilder()
        .setExprMatch(CelExpression.newBuilder()
            .setCelExprParsed(parsedExpr)
            .build())
        .build();
    Matcher proto = wrapInMatcher(celMatcherParsed);

    try {
      UnifiedMatcher.fromProto(proto);
      fail(
          "Should have thrown IllegalArgumentException for using cel_expr_parsed");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("Invalid CelMatcher config");
    }
  }

  private Matcher wrapInMatcher(CelMatcher celMatcher) {
    return Matcher.newBuilder()
        .setMatcherList(Matcher.MatcherList.newBuilder()
            .addMatchers(Matcher.MatcherList.FieldMatcher.newBuilder()
                .setPredicate(Matcher.MatcherList.Predicate.newBuilder()
                    .setSinglePredicate(Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
                        .setInput(TypedExtensionConfig.newBuilder()
                            .setTypedConfig(Any.pack(
                                HttpAttributesCelMatchInput
                                    .getDefaultInstance())))
                        .setCustomMatch(TypedExtensionConfig.newBuilder()
                            .setTypedConfig(Any.pack(celMatcher))
                            .setName("cel_matcher"))))
                 .setOnMatch(Matcher.OnMatch.newBuilder()
                     .setAction(TypedExtensionConfig.newBuilder().setName("action")))))
        .build();
  }

  @Test
  public void singlePredicate_invalidCelMatcherProto_throws() {
    TypedExtensionConfig config = TypedExtensionConfig.newBuilder()
        .setTypedConfig(Any.newBuilder()
            .setTypeUrl("type.googleapis.com/xds.type.matcher.v3.CelMatcher")
            .setValue(ByteString.copyFromUtf8("invalid"))
            .build())
        .build();

    Matcher.MatcherList.Predicate.SinglePredicate predicate = 
        Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
        .setInput(TypedExtensionConfig.newBuilder()
            .setTypedConfig(Any.pack(
                HttpAttributesCelMatchInput.getDefaultInstance())))
        .setCustomMatch(config)
        .build();
    
    try {
      PredicateEvaluator.fromProto(
          Matcher.MatcherList.Predicate.newBuilder().setSinglePredicate(predicate).build());
      fail("Should have thrown IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertThat(e).hasMessageThat().contains("Invalid CelMatcher config");
    }
  }

  @Test
  public void singlePredicate_celEvalError_returnsFalse() {
    // We rely on a runtime failure (division by zero) to trigger CelEvaluationException.
    Matcher.MatcherList.Predicate.SinglePredicate predicate = 
        Matcher.MatcherList.Predicate.SinglePredicate.newBuilder()
        .setInput(TypedExtensionConfig.newBuilder()
            .setTypedConfig(Any.pack(
                HttpAttributesCelMatchInput.getDefaultInstance())))
        .setCustomMatch(TypedExtensionConfig.newBuilder()
            .setTypedConfig(Any.pack(createCelMatcher("1/0 == 0"))))
        .build();
        
    PredicateEvaluator evaluator = PredicateEvaluator.fromProto(
        Matcher.MatcherList.Predicate.newBuilder().setSinglePredicate(predicate).build());
        
    assertThat(evaluator.evaluate(MatchContext.newBuilder().build())).isFalse();
  }
}
