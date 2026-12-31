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

package io.grpc.xds.internal;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import io.envoyproxy.envoy.config.route.v3.HeaderMatcher;
import io.envoyproxy.envoy.type.matcher.v3.RegexMatcher;
import io.envoyproxy.envoy.type.matcher.v3.StringMatcher;
import io.envoyproxy.envoy.type.v3.FractionalPercent;
import io.envoyproxy.envoy.type.v3.FractionalPercent.DenominatorType;
import io.envoyproxy.envoy.type.v3.Int64Range;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class MatcherParserTest {

  @Test
  public void parseStringMatcher_exact() {
    StringMatcher proto =
        StringMatcher.newBuilder().setExact("exact-match").setIgnoreCase(true).build();
    Matchers.StringMatcher matcher = MatcherParser.parseStringMatcher(proto);
    assertThat(matcher).isNotNull();
  }

  @Test
  public void parseStringMatcher_allTypes() {
    MatcherParser.parseStringMatcher(StringMatcher.newBuilder().setExact("test").build());
    MatcherParser.parseStringMatcher(StringMatcher.newBuilder().setPrefix("test").build());
    MatcherParser.parseStringMatcher(StringMatcher.newBuilder().setSuffix("test").build());
    MatcherParser.parseStringMatcher(StringMatcher.newBuilder().setContains("test").build());
    MatcherParser.parseStringMatcher(StringMatcher.newBuilder()
        .setSafeRegex(RegexMatcher.newBuilder().setRegex(".*").build()).build());
  }

  @Test
  public void parseStringMatcher_unknownTypeThrows() {
    StringMatcher unknownProto = StringMatcher.getDefaultInstance();
    IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
        () -> MatcherParser.parseStringMatcher(unknownProto));
    assertThat(exception).hasMessageThat().contains("Unknown StringMatcher match pattern");
  }

  @Test
  public void parseFractionMatcher_denominators() {
    Matchers.FractionMatcher hundred = MatcherParser.parseFractionMatcher(FractionalPercent
        .newBuilder().setNumerator(1).setDenominator(DenominatorType.HUNDRED).build());
    assertThat(hundred.numerator()).isEqualTo(1);
    assertThat(hundred.denominator()).isEqualTo(100);

    Matchers.FractionMatcher tenThousand = MatcherParser.parseFractionMatcher(FractionalPercent
        .newBuilder().setNumerator(2).setDenominator(DenominatorType.TEN_THOUSAND).build());
    assertThat(tenThousand.numerator()).isEqualTo(2);
    assertThat(tenThousand.denominator()).isEqualTo(10_000);

    Matchers.FractionMatcher million = MatcherParser.parseFractionMatcher(FractionalPercent
        .newBuilder().setNumerator(3).setDenominator(DenominatorType.MILLION).build());
    assertThat(million.numerator()).isEqualTo(3);
    assertThat(million.denominator()).isEqualTo(1_000_000);
  }

  @Test
  public void parseFractionMatcher_aboveHundredPercent_isCapped() {
    Matchers.FractionMatcher hundred = MatcherParser.parseFractionMatcher(FractionalPercent
        .newBuilder().setNumerator(101).setDenominator(DenominatorType.HUNDRED).build());
    assertThat(hundred.numerator()).isEqualTo(100);

    // The numerator is a uint32: 0xFFFFFFFF is a large value, not -1.
    Matchers.FractionMatcher million = MatcherParser.parseFractionMatcher(FractionalPercent
        .newBuilder().setNumerator(-1).setDenominator(DenominatorType.MILLION).build());
    assertThat(million.numerator()).isEqualTo(1_000_000);
  }

  @Test
  public void parseFractionMatcher_unknownDenominatorThrows() {
    FractionalPercent unknownProto =
        FractionalPercent.newBuilder().setDenominatorValue(999).build();
    IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
        () -> MatcherParser.parseFractionMatcher(unknownProto));
    assertThat(exception).hasMessageThat().contains("Unknown denominator type");
  }

  @Test
  @SuppressWarnings("deprecation") // Testing deprecated Envoy HeaderMatcher fields.
  public void parseHeaderMatcher_treatMissingHeaderAsEmpty() {
    // Inverted exact match with treat_missing_header_as_empty=true matches absent headers.
    Matchers.HeaderMatcher invertedExact = MatcherParser.parseHeaderMatcher(
        HeaderMatcher.newBuilder()
            .setName("x-access")
            .setExactMatch("trusted")
            .setInvertMatch(true)
            .setTreatMissingHeaderAsEmpty(true)
            .build());
    assertThat(invertedExact.matches(null)).isTrue();
    assertThat(invertedExact.matches("")).isTrue();
    assertThat(invertedExact.matches("trusted")).isFalse();
    assertThat(invertedExact.matches("other")).isTrue();

    // Non-inverted empty exact match with treat_missing_header_as_empty=true matches absent.
    Matchers.HeaderMatcher emptyExact = MatcherParser.parseHeaderMatcher(
        HeaderMatcher.newBuilder()
            .setName("x-access")
            .setExactMatch("")
            .setTreatMissingHeaderAsEmpty(true)
            .build());
    assertThat(emptyExact.matches(null)).isTrue();
    assertThat(emptyExact.matches("")).isTrue();
    assertThat(emptyExact.matches("x")).isFalse();

    // string_match with treat_missing_header_as_empty=true.
    Matchers.HeaderMatcher stringMatch = MatcherParser.parseHeaderMatcher(
        HeaderMatcher.newBuilder()
            .setName("x-access")
            .setStringMatch(StringMatcher.newBuilder().setExact("trusted").build())
            .setInvertMatch(true)
            .setTreatMissingHeaderAsEmpty(true)
            .build());
    assertThat(stringMatch.matches(null)).isTrue();
    assertThat(stringMatch.matches("trusted")).isFalse();

    // safe_regex_match, prefix_match, suffix_match, contains_match, range_match.
    assertThat(MatcherParser.parseHeaderMatcher(
        HeaderMatcher.newBuilder()
            .setName("x-h")
            .setSafeRegexMatch(RegexMatcher.newBuilder().setRegex("^$").build())
            .setTreatMissingHeaderAsEmpty(true)
            .build()).matches(null)).isTrue();
    assertThat(MatcherParser.parseHeaderMatcher(
        HeaderMatcher.newBuilder()
            .setName("x-h")
            .setPrefixMatch("ok")
            .setInvertMatch(true)
            .setTreatMissingHeaderAsEmpty(true)
            .build()).matches(null)).isTrue();
    assertThat(MatcherParser.parseHeaderMatcher(
        HeaderMatcher.newBuilder()
            .setName("x-h")
            .setSuffixMatch("ok")
            .setInvertMatch(true)
            .setTreatMissingHeaderAsEmpty(true)
            .build()).matches(null)).isTrue();
    assertThat(MatcherParser.parseHeaderMatcher(
        HeaderMatcher.newBuilder()
            .setName("x-h")
            .setContainsMatch("ok")
            .setInvertMatch(true)
            .setTreatMissingHeaderAsEmpty(true)
            .build()).matches(null)).isTrue();
    assertThat(MatcherParser.parseHeaderMatcher(
        HeaderMatcher.newBuilder()
            .setName("x-h")
            .setRangeMatch(Int64Range.newBuilder().setStart(1).setEnd(10).build())
            .setInvertMatch(true)
            .setTreatMissingHeaderAsEmpty(true)
            .build()).matches(null)).isTrue();

    // Envoy present_match x invert_match x treat_missing_header_as_empty
    // truth table (missing header).
    assertThat(MatcherParser.parseHeaderMatcher(HeaderMatcher.newBuilder()
        .setName("x-h").setPresentMatch(true).setInvertMatch(false)
        .setTreatMissingHeaderAsEmpty(true).build()).matches(null)).isTrue();
    assertThat(MatcherParser.parseHeaderMatcher(HeaderMatcher.newBuilder()
        .setName("x-h").setPresentMatch(true).setInvertMatch(true)
        .setTreatMissingHeaderAsEmpty(true).build()).matches(null)).isFalse();
    assertThat(MatcherParser.parseHeaderMatcher(HeaderMatcher.newBuilder()
        .setName("x-h").setPresentMatch(false).setInvertMatch(false)
        .setTreatMissingHeaderAsEmpty(true).build()).matches(null)).isFalse();
    assertThat(MatcherParser.parseHeaderMatcher(HeaderMatcher.newBuilder()
        .setName("x-h").setPresentMatch(false).setInvertMatch(true)
        .setTreatMissingHeaderAsEmpty(true).build()).matches(null)).isTrue();
  }
}
