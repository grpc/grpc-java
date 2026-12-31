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

import com.google.common.io.BaseEncoding;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelValidationException;
import dev.cel.common.types.SimpleType;
import dev.cel.compiler.CelCompiler;
import dev.cel.compiler.CelCompilerFactory;
import dev.cel.runtime.CelEvaluationException;
import dev.cel.runtime.CelRuntime;
import io.grpc.Metadata;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class CelEnvironmentTest {

  private static final CelCompiler LENIENT_COMPILER = 
        CelCompilerFactory.standardCelCompilerBuilder()
          .addVar("request", SimpleType.DYN)
          .build();

  private static CelAbstractSyntaxTree compileLenientAst(String expression)
      throws CelValidationException {
    return LENIENT_COMPILER.compile(expression).getAst();
  }

  @Test
  public void headersWrapper_resolvesPseudoHeaders() {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/path")
        .setMethod("POST")
        .setHost("example.com")
        .build();

    Map<String, String> headers = new HeadersWrapper(context);
    
    assertThat(headers.get(":path")).isEqualTo("/path");
    assertThat(headers.get(":method")).isEqualTo("POST");
    assertThat(headers.get(":authority")).isEqualTo("example.com");
  }

  @Test
  public void headersWrapper_resolvesStandardHeaders() {
    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("custom-key", Metadata.ASCII_STRING_MARSHALLER), "custom-val");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .setPath("/")
        .setHost("example.com")
        .setMethod("POST")
        .build();

    Map<String, String> headers = new HeadersWrapper(context);
    
    assertThat(headers.get("custom-key")).isEqualTo("custom-val");
    assertThat(headers.containsKey("custom-key")).isTrue();
  }

  @Test
  @SuppressWarnings("DoNotCall")
  public void headersWrapper_entrySet_unsupported() {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/").setHost("example.com").setMethod("POST").build();
    Map<String, String> headers = new HeadersWrapper(context);
    
    try {
      headers.entrySet();
      fail("Should throw UnsupportedOperationException");
    } catch (UnsupportedOperationException e) {
      assertThat(e).hasMessageThat().contains("Should not be called");
    }
  }

  @Test
  public void celEnvironment_resolvesRequestField() {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/foo")
        .setHost("example.com")
        .setMethod("POST")
        .build();
    
    GrpcCelEnvironment env = new GrpcCelEnvironment(context);
    
    Optional<Object> result = env.find("request");
    assertThat(result.isPresent()).isTrue();
    assertThat(result.get()).isInstanceOf(Map.class);
    
    @SuppressWarnings("unchecked")
    Map<String, Object> requestMap = (Map<String, Object>) result.get();
    assertThat(requestMap.get("path")).isEqualTo("/foo");
  }

  @Test
  public void headers_caseInsensitive() {
    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("User-Agent", Metadata.ASCII_STRING_MARSHALLER), "grpc-java");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .setPath("/")
        .setHost("example.com")
        .setMethod("POST")
        .build();
    
    Map<String, String> headers = new HeadersWrapper(context);
    
    // CEL lookup with different casing
    assertThat(headers.get("user-agent")).isEqualTo("grpc-java");
    assertThat(headers.get("USER-AGENT")).isEqualTo("grpc-java");
    assertThat(headers.containsKey("User-Agent")).isTrue();
    assertThat(headers.containsKey("user-agent")).isTrue();
  }

  @Test
  public void headers_ignoreTe() {
    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("te", Metadata.ASCII_STRING_MARSHALLER), "trailers");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .setPath("/")
        .setHost("example.com")
        .setMethod("POST")
        .build();

    Map<String, String> headers = new HeadersWrapper(context);
    
    // "te" should be hidden
    assertThat(headers.get("te")).isNull();
    assertThat(headers.containsKey("te")).isFalse();
    // Case insensitive check for "TE" logic too
    assertThat(headers.get("TE")).isNull();
    assertThat(headers.containsKey("TE")).isFalse();

    // Ensure "te" is also excluded from keySet() and size()
    assertThat(headers.keySet()).doesNotContain("te");
    assertThat(headers.keySet()).doesNotContain("TE");
    // Pseudo (:method, :path, :authority) + "host" + "content-type" = 5
    assertThat(headers.size()).isEqualTo(5);
  }

  @Test
  public void headers_hostAliasing() {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/")
        .setHost("example.com")
        .setMethod("POST")
        .build();
    Map<String, String> headers = new HeadersWrapper(context);
    
    assertThat(headers.get("host")).isEqualTo("example.com");
    assertThat(headers.get("HOST")).isEqualTo("example.com");
    assertThat(headers.get(":authority")).isEqualTo("example.com");

    // Verify containsKey and keySet contract works correctly for host alias
    assertThat(headers.containsKey("host")).isTrue();
    assertThat(headers.containsKey("HOST")).isTrue();
    assertThat(headers.keySet()).contains("host");
  }

  @Test
  public void headers_binaryHeader() {
    Metadata metadata = new Metadata();
    byte[] bytes = new byte[] { 0, 1, 2, 3 };
    metadata.put(Metadata.Key.of("test-bin", Metadata.BINARY_BYTE_MARSHALLER), bytes);
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .setPath("/")
        .setHost("example.com")
        .setMethod("POST")
        .build();

    Map<String, String> headers = new HeadersWrapper(context);
    // Expect Base64 encoded string without padding
    String expected = BaseEncoding.base64().omitPadding().encode(bytes);
    assertThat(headers.get("test-bin")).isEqualTo(expected);
    assertThat(headers.containsKey("test-bin")).isTrue();
  }

  @Test
  public void headersWrapper_invalidHeaderNames_returnsNullAndFalse() {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/")
        .setHost("example.com")
        .setMethod("POST")
        .build();

    Map<String, String> headers = new HeadersWrapper(context);

    // Invalid characters (spaces, special symbols) that gRPC Metadata.Key validations reject.
    assertThat(headers.get("invalid header name")).isNull();
    assertThat(headers.get("bad@key")).isNull();
    assertThat(headers.containsKey("invalid header name")).isFalse();
    assertThat(headers.containsKey("bad@key")).isFalse();
    assertThat(headers.get("bad@key-bin")).isNull();
    assertThat(headers.containsKey("bad@key-bin")).isFalse();
  }

  @Test
  public void celEnvironment_disabledFeatures_throwsValidationException() {
    // String concatenation
    try {
      CelMatcherTestHelper.compileAst("'a' + 'b'");
      Assert.fail("String concatenation should be disabled");
    } catch (CelValidationException e) {
      assertThat(e).hasMessageThat().contains("found no matching overload for '_+_'");
    }

    // List concatenation
    try {
      CelMatcherTestHelper.compileAst("[1] + [2]");
      Assert.fail("List concatenation should be disabled");
    } catch (CelValidationException e) {
      assertThat(e).hasMessageThat().contains("found no matching overload for '_+_'");
    }

    // String conversion
    try {
      CelMatcherTestHelper.compileAst("string(1)");
      Assert.fail("String conversion should be disabled");
    } catch (CelValidationException e) {
      assertThat(e).hasMessageThat().contains("undeclared reference to 'string'");
    }

    // Comprehensions
    try {
      CelMatcherTestHelper.compileAst("[1, 2, 3].all(x, x > 0)");
      Assert.fail("Comprehensions should be disabled");
    } catch (CelValidationException e) {
      assertThat(e).hasMessageThat().contains("undeclared reference to 'all'");
    }
  }

  @Test
  public void celEnvironment_runtime_disabledFeatures_throwsException() throws Exception {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/").setHost("example.com").setMethod("POST").build();
    GrpcCelEnvironment resolver = new GrpcCelEnvironment(context);

    // String concatenation fails at runtime evaluation (missing overload)
    CelAbstractSyntaxTree stringConcatAst = compileLenientAst("'a' + 'b'");
    CelRuntime.Program stringConcatProgram = CelCommon.RUNTIME.createProgram(stringConcatAst);
    Assert.assertThrows(
         "String concatenation evaluation should fail",
         CelEvaluationException.class,
         () -> stringConcatProgram.eval(resolver));

    // List concatenation fails at runtime evaluation
    CelAbstractSyntaxTree listConcatAst = compileLenientAst("[1] + [2]");
    CelRuntime.Program listConcatProgram = CelCommon.RUNTIME.createProgram(listConcatAst);
    Assert.assertThrows(
         "List concatenation evaluation should fail",
         CelEvaluationException.class,
         () -> listConcatProgram.eval(resolver));

    // String conversion fails at runtime evaluation
    CelAbstractSyntaxTree stringConvAst = compileLenientAst("string(1)");
    CelRuntime.Program stringConvProgram = CelCommon.RUNTIME.createProgram(stringConvAst);
    Assert.assertThrows(
         "String conversion evaluation should fail",
         CelEvaluationException.class,
         () -> stringConvProgram.eval(resolver));
  }

  @Test
  public void celEnvironment_resolvesLazyRequestMap() {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/").setHost("example.com").setMethod("POST").build();
    
    GrpcCelEnvironment env = new GrpcCelEnvironment(context);
    
    Optional<Object> result = env.find("request");
    assertThat(result.isPresent()).isTrue();
    assertThat(result.get()).isInstanceOf(Map.class);
    
    Map<?, ?> map = (Map<?, ?>) result.get();
    assertThat(map.containsKey("path")).isTrue();
    assertThat(map.size()).isAtLeast(1);
    
    try {
      map.entrySet();
      fail("Should throw UnsupportedOperationException");
    } catch (UnsupportedOperationException e) {
      // Expected
    }
  }

  @Test
  public void celEnvironment_timeField_supportedButNull() {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/").setHost("example.com").setMethod("POST").build();
    GrpcCelEnvironment env = new GrpcCelEnvironment(context);
    
    Optional<Object> result = env.find("request");
    assertThat(result.isPresent()).isTrue();
    @SuppressWarnings("unchecked")
    Map<String, Object> requestMap = (Map<String, Object>) result.get();
    assertThat(requestMap.containsKey("time")).isTrue();
    assertThat(requestMap.get("time")).isNull();
  }


  @Test
  public void headersWrapper_size() {
    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("k1", Metadata.ASCII_STRING_MARSHALLER), "v1");
    metadata.put(Metadata.Key.of("k2", Metadata.ASCII_STRING_MARSHALLER), "v2");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .setPath("/")
        .setHost("example.com")
        .setMethod("POST")
        .build();

    HeadersWrapper headers = new HeadersWrapper(context);
    
    // 2 custom headers + 3 pseudo headers (:method, :authority, :path) + "host" alias
    // + "content-type" = 7
    assertThat(headers.size()).isEqualTo(7);
  }

  @Test
  public void headersWrapper_nullHost_omittedFromContainsKeySetAndSize() {
    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("x-custom", Metadata.ASCII_STRING_MARSHALLER), "v");
    metadata.put(Metadata.Key.of("host", Metadata.ASCII_STRING_MARSHALLER), "ignored");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .setPath("/p")
        .setMethod("POST")
        .build();

    HeadersWrapper headers = new HeadersWrapper(context);
    assertThat(headers.get("host")).isNull();
    assertThat(headers.get(":authority")).isNull();
    assertThat(headers.containsKey("host")).isFalse();
    assertThat(headers.containsKey(":authority")).isFalse();
    assertThat(headers.containsKey(":path")).isTrue();
    assertThat(headers.containsKey(":method")).isTrue();
    assertThat(headers.containsKey("x-custom")).isTrue();
    assertThat(headers.keySet()).containsExactly("x-custom", ":path", ":method", "content-type");
    assertThat(headers.size()).isEqualTo(4);
  }

  @Test
  public void headersWrapper_contentType_prefersMetadataOverDefault() {
    Metadata metadata = new Metadata();
    HeadersWrapper headers =
        new HeadersWrapper(MatchContext.newBuilder().setMetadata(metadata).build());
    assertThat(headers.get("content-type")).isEqualTo("application/grpc");
    assertThat(headers.containsKey("content-type")).isTrue();
    assertThat(headers.keySet()).containsExactly(":method", "content-type");
    assertThat(headers.size()).isEqualTo(2);

    metadata.put(Metadata.Key.of("content-type", Metadata.ASCII_STRING_MARSHALLER),
        "application/grpc+proto");
    assertThat(headers.get("content-type")).isEqualTo("application/grpc+proto");
    assertThat(headers.containsKey("content-type")).isTrue();
    assertThat(headers.keySet()).containsExactly(":method", "content-type");
    assertThat(headers.size()).isEqualTo(2);
  }

  @Test
  public void celEnvironment_accessAllFields() {
    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER), "id-value");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .setPath("/")
        .setHost("host")
        .setMethod("GET")
        .build();

    GrpcCelEnvironment env = new GrpcCelEnvironment(context);
    Optional<Object> result = env.find("request");
    assertThat(result.isPresent()).isTrue();
    @SuppressWarnings("unchecked")
    Map<String, Object> requestMap = (Map<String, Object>) result.get();

    assertThat(requestMap.get("host")).isEqualTo("host");
    assertThat(requestMap.get("id")).isEqualTo("id-value");
    assertThat(requestMap.get("method")).isEqualTo("GET");
    assertThat(requestMap.get("scheme")).isEqualTo("");
    assertThat(requestMap.get("protocol")).isEqualTo("");
    assertThat(requestMap.get("query")).isEqualTo("");
    assertThat(requestMap.get("headers")).isInstanceOf(HeadersWrapper.class);
  }

  @Test
  public void celEnvironment_find_unknownField() {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/").setHost("example.com").setMethod("POST").build();
    GrpcCelEnvironment env = new GrpcCelEnvironment(context);
    
    Optional<Object> result = env.find("request");
    assertThat(result.isPresent()).isTrue();
    @SuppressWarnings("unchecked")
    Map<String, Object> requestMap = (Map<String, Object>) result.get();
    assertThat(requestMap.get("unknown")).isNull();
    
    assertThat(env.find("other").isPresent()).isFalse();
  }

  @Test
  public void lazyRequestMap_unknownKey_returnsNull() {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/").setHost("example.com").setMethod("POST").build();
    GrpcCelEnvironment env = new GrpcCelEnvironment(context);
    Map<?, ?> map = (Map<?, ?>) env.find("request").get();
    
    assertThat(map.get("unknown")).isNull();
    assertThat(map.get(new Object())).isNull();
    assertThat(map.containsKey(new Object())).isFalse();
  }

  @Test
  public void headersWrapper_get_nonStringKey_returnsNull() {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/").setHost("example.com").setMethod("POST").build();
    Map<String, String> headers = new HeadersWrapper(context);
    assertThat(headers.get(new Object())).isNull();
  }

  @Test
  public void headersWrapper_getHeader_binary_multipleValues() {
    Metadata metadata = new Metadata();
    byte[] val1 = new byte[] { 1, 2, 3 };
    byte[] val2 = new byte[] { 4, 5, 6 };
    Metadata.Key<byte[]> key = Metadata.Key.of("bin-header-bin", Metadata.BINARY_BYTE_MARSHALLER);
    metadata.put(key, val1);
    metadata.put(key, val2);
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .setPath("/")
        .setHost("example.com")
        .setMethod("POST")
        .build();

    Map<String, String> headers = new HeadersWrapper(context);
    String expected = com.google.common.io.BaseEncoding.base64().omitPadding().encode(val1) + ","
        + com.google.common.io.BaseEncoding.base64().omitPadding().encode(val2);
    assertThat(headers.get("bin-header-bin")).isEqualTo(expected);
  }

  @Test
  public void headersWrapper_containsKey_nonStringKey_returnsFalse() {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/").setHost("example.com").setMethod("POST").build();
    Map<String, String> headers = new HeadersWrapper(context);
    assertThat(headers.containsKey(new Object())).isFalse();
  }

  @Test
  public void headersWrapper_containsKey_pseudoHeader_returnsTrue() {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/").setHost("example.com").setMethod("POST").build();
    Map<String, String> headers = new HeadersWrapper(context);
    assertThat(headers.containsKey(":method")).isTrue();
    assertThat(headers.containsKey(":path")).isTrue();
    assertThat(headers.containsKey(":authority")).isTrue();
  }

  @Test
  public void headersWrapper_keySet_containsExpectedKeys() {
    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("custom-key", Metadata.ASCII_STRING_MARSHALLER), "val");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .setPath("/")
        .setHost("example.com")
        .setMethod("POST")
        .build();

    Map<String, String> headers = new HeadersWrapper(context);
    Set<String> keys = headers.keySet();
    
    assertThat(keys).containsAtLeast("custom-key", ":method", ":path", ":authority");
  }

  @Test
  public void headersWrapper_getHeader_missingBinaryHeader_returnsNull() {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/").setHost("example.com").setMethod("POST").build();
    Map<String, String> headers = new HeadersWrapper(context);
    assertThat(headers.get("missing-bin")).isNull();
  }

  @Test
  public void celEnvironment_resolvesRefererAndUserAgent() {
    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("referer", Metadata.ASCII_STRING_MARSHALLER), "http://example.com");
    metadata.put(Metadata.Key.of("user-agent", Metadata.ASCII_STRING_MARSHALLER), "grpc-test");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .setPath("/")
        .setHost("example.com")
        .setMethod("POST")
        .build();
    GrpcCelEnvironment env = new GrpcCelEnvironment(context);

    Optional<Object> result = env.find("request");
    assertThat(result.isPresent()).isTrue();
    @SuppressWarnings("unchecked")
    Map<String, Object> requestMap = (Map<String, Object>) result.get();
    assertThat(requestMap.get("referer")).isEqualTo("http://example.com");
    assertThat(requestMap.get("useragent")).isEqualTo("grpc-test");
  }

  @Test
  public void celEnvironment_joinsMultipleHeaderValues() {
    Metadata metadata = new Metadata();
    Metadata.Key<String> key = Metadata.Key.of("referer", Metadata.ASCII_STRING_MARSHALLER);
    metadata.put(key, "v1");
    metadata.put(key, "v2");
    MatchContext context = MatchContext.newBuilder()
        .setMetadata(metadata)
        .setPath("/")
        .setHost("example.com")
        .setMethod("POST")
        .build();
    GrpcCelEnvironment env = new GrpcCelEnvironment(context);

    Optional<Object> result = env.find("request");
    assertThat(result.isPresent()).isTrue();
    @SuppressWarnings("unchecked")
    Map<String, Object> requestMap = (Map<String, Object>) result.get();
    assertThat(requestMap.get("referer")).isEqualTo("v1,v2");
  }

  @Test
  public void celEnvironment_find_invalidFormat() {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/").setHost("example.com").setMethod("POST").build();
    GrpcCelEnvironment env = new GrpcCelEnvironment(context);

    assertThat(env.find("other.path").isPresent()).isFalse();
    
    Optional<Object> result = env.find("request");
    assertThat(result.isPresent()).isTrue();
    @SuppressWarnings("unchecked")
    Map<String, Object> requestMap = (Map<String, Object>) result.get();
    assertThat(requestMap.get("a")).isNull();
  }

  @Test
  public void lazyRequestMap_additionalMethods() {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/").setHost("example.com").setMethod("POST").build();
    GrpcCelEnvironment env = new GrpcCelEnvironment(context);
    Map<?, ?> map = (Map<?, ?>) env.find("request").get();

    assertThat(map.isEmpty()).isFalse();
    assertThat(map.get("time")).isNull();
  }

  @Test
  public void celEnvironment_missingHeader_returnsEmptyString() {
    MatchContext context = MatchContext.newBuilder()
        .setPath("/").setHost("example.com").setMethod("POST").build();
    GrpcCelEnvironment env = new GrpcCelEnvironment(context);

    Optional<Object> result = env.find("request");
    assertThat(result.isPresent()).isTrue();
    @SuppressWarnings("unchecked")
    Map<String, Object> requestMap = (Map<String, Object>) result.get();
    assertThat(requestMap.get("referer")).isEqualTo("");
  }



}
