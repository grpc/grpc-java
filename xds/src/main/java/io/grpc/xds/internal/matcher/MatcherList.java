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

import com.github.xds.core.v3.TypedExtensionConfig;
import com.github.xds.type.matcher.v3.Matcher;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.annotation.Nullable;

final class MatcherList<A> extends UnifiedMatcher<A> {
  private final List<FieldMatcher<A>> matchers;
  @Nullable
  private final OnMatch<A> onNoMatch;

  MatcherList(Matcher.MatcherList proto, @Nullable Matcher.OnMatch onNoMatchProto,
      boolean allowKeepMatching, boolean allowEmptyMatcher,
      Function<TypedExtensionConfig, A> actionParser) {
    if (proto.getMatchersCount() == 0) {
      throw new IllegalArgumentException("MatcherList must contain at least one FieldMatcher");
    }
    this.matchers = new ArrayList<>(proto.getMatchersCount());
    for (Matcher.MatcherList.FieldMatcher fm : proto.getMatchersList()) {
      matchers.add(
          new FieldMatcher<>(fm, allowKeepMatching, allowEmptyMatcher, actionParser));
    }
    if (onNoMatchProto != null) {
      this.onNoMatch = new OnMatch<>(
          onNoMatchProto, allowKeepMatching, allowEmptyMatcher, actionParser);
    } else {
      this.onNoMatch = null;
    }
  }

  @Override
  public MatchResult<A> match(MatchContext context) {
    List<A> accumulated = new ArrayList<>();
    for (FieldMatcher<A> matcher : matchers) {
      if (matcher.matches(context)) {
        MatchResult<A> result = matcher.onMatch.evaluate(context);
        accumulated.addAll(result.actions);

        if (result.matched) {
          if (!matcher.onMatch.keepMatching) {
            return MatchResult.create(accumulated);
          }
        }
      }
    }

    if (onNoMatch != null) {
      MatchResult<A> noMatchResult = onNoMatch.evaluate(context);
      accumulated.addAll(noMatchResult.actions);
      if (noMatchResult.matched) {
        return MatchResult.create(accumulated);
      }
    }
    return MatchResult.noMatch(accumulated);
  }

  @Override
  public void forEachAction(Consumer<A> actionConsumer) {
    for (FieldMatcher<A> matcher : matchers) {
      matcher.onMatch.forEachAction(actionConsumer);
    }
    if (onNoMatch != null) {
      onNoMatch.forEachAction(actionConsumer);
    }
  }

  private static final class FieldMatcher<A> {
    private final PredicateEvaluator predicate;
    private final OnMatch<A> onMatch;

    FieldMatcher(Matcher.MatcherList.FieldMatcher proto,
        boolean allowKeepMatching, boolean allowEmptyMatcher,
        Function<TypedExtensionConfig, A> actionParser) {
      this.predicate = PredicateEvaluator.fromProto(proto.getPredicate());
      this.onMatch = new OnMatch<>(
          proto.getOnMatch(), allowKeepMatching, allowEmptyMatcher, actionParser);
    }

    boolean matches(MatchContext context) {
      return predicate.evaluate(context);
    }
  }
}
