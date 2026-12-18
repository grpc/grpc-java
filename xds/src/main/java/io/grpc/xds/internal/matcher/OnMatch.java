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

import static com.google.common.base.Preconditions.checkNotNull;

import com.github.xds.core.v3.TypedExtensionConfig;
import com.github.xds.type.matcher.v3.Matcher;
import java.util.Collections;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.annotation.Nullable;

/**
 * Handles the action to take upon a match (recurse or return action).
 */
final class OnMatch<A> {
  @Nullable private final UnifiedMatcher<A> nestedMatcher;
  @Nullable private final A action;
  private final boolean keepMatching;

  OnMatch(Matcher.OnMatch proto, boolean allowKeepMatching, boolean allowEmptyMatcher,
      Function<TypedExtensionConfig, A> actionParser) {
    this.keepMatching = proto.getKeepMatching();
    if (!allowKeepMatching && this.keepMatching) {
      throw new IllegalArgumentException("keep_matching is not permitted");
    }
    if (proto.hasMatcher()) {
      this.nestedMatcher = UnifiedMatcher.fromProtoInternal(
          proto.getMatcher(), allowKeepMatching, allowEmptyMatcher, actionParser);
      this.action = null;
    } else if (proto.hasAction()) {
      this.nestedMatcher = null;
      this.action = checkNotNull(actionParser.apply(proto.getAction()), "action");
    } else {
      throw new IllegalArgumentException("OnMatch must have either matcher or action");
    }
  }

  MatchResult<A> evaluate(MatchContext context) {
    if (nestedMatcher != null) {
      MatchResult<A> result = nestedMatcher.match(context);
      if (result.matched && keepMatching) {
        return MatchResult.noMatch(result.actions);
      }
      return result;
    }
    return keepMatching
        ? MatchResult.noMatch(Collections.singletonList(action))
        : MatchResult.create(action);
  }

  void forEachAction(Consumer<A> consumer) {
    if (nestedMatcher != null) {
      nestedMatcher.forEachAction(consumer);
    } else {
      consumer.accept(action);
    }
  }
}
