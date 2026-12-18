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
import com.google.common.annotations.VisibleForTesting;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.annotation.Nullable;

/**
 * Represents a compiled xDS Matcher.
 */
public abstract class UnifiedMatcher<A> {

  private static final int MAX_RECURSION_DEPTH = 16;

  @VisibleForTesting
  protected UnifiedMatcher() {}

  public abstract MatchResult<A> match(MatchContext context);

  /** Invokes {@code actionConsumer} once for each leaf action in the matcher tree. */
  public abstract void forEachAction(Consumer<A> actionConsumer);

  static MatchInput resolveInput(TypedExtensionConfig config) {
    String typeUrl = config.getTypedConfig().getTypeUrl();
    MatchInputProvider provider = MatchInputRegistry.getDefaultRegistry().getProvider(typeUrl);
    if (provider == null) {
      throw new IllegalArgumentException("Unsupported input type: " + typeUrl);
    }
    return provider.getInput(config);
  }

  /**
   * Parses a proto Matcher into a UnifiedMatcher, retaining raw {@link TypedExtensionConfig}
   * actions.
   */
  static UnifiedMatcher<TypedExtensionConfig> fromProto(Matcher proto) {
    return fromProto(proto, /* allowKeepMatching= */ true, /* allowEmptyMatcher= */ true,
        Function.identity());
  }

  /**
   * Parses a proto Matcher into a UnifiedMatcher, transforming each leaf action with
   * {@code actionParser}.
   *
   * @param proto the proto matcher
   * @param allowKeepMatching whether {@code keep_matching=true} is permitted
   * @param allowEmptyMatcher whether a matcher without {@code matcher_list} or {@code matcher_tree}
   *     is permitted
   * @param actionParser parses each leaf action into {@code A} (may throw to reject unsupported
   *     actions; must not return null)
   */
  public static <A> UnifiedMatcher<A> fromProto(
      Matcher proto,
      boolean allowKeepMatching,
      boolean allowEmptyMatcher,
      Function<TypedExtensionConfig, A> actionParser) {
    checkRecursionDepth(proto, 0);
    return fromProtoInternal(proto, allowKeepMatching, allowEmptyMatcher, actionParser);
  }

  static <A> UnifiedMatcher<A> fromProtoInternal(
      Matcher proto,
      boolean allowKeepMatching,
      boolean allowEmptyMatcher,
      Function<TypedExtensionConfig, A> actionParser) {
    Matcher.OnMatch onNoMatch = proto.hasOnNoMatch() ? proto.getOnNoMatch() : null;
    if (proto.hasMatcherList()) {
      return new MatcherList<>(
          proto.getMatcherList(), onNoMatch, allowKeepMatching, allowEmptyMatcher, actionParser);
    } else if (proto.hasMatcherTree()) {
      return new MatcherTree<>(
          proto.getMatcherTree(), onNoMatch, allowKeepMatching, allowEmptyMatcher, actionParser);
    }
    if (!allowEmptyMatcher) {
      throw new IllegalArgumentException("xds_matcher: no matcher_list or matcher_tree specified");
    }
    return new NoOpMatcher<>(onNoMatch, allowKeepMatching, allowEmptyMatcher, actionParser);
  }

  private static void checkRecursionDepth(Matcher proto, int currentDepth) {
    if (currentDepth > MAX_RECURSION_DEPTH) {
      throw new IllegalArgumentException(
          "Matcher tree depth exceeds limit of " + MAX_RECURSION_DEPTH);
    }
    if (proto.hasMatcherList()) {
      for (Matcher.MatcherList.FieldMatcher fm : proto.getMatcherList().getMatchersList()) {
        if (fm.hasOnMatch() && fm.getOnMatch().hasMatcher()) {
          checkRecursionDepth(fm.getOnMatch().getMatcher(), currentDepth + 1);
        }
      }
    } else if (proto.hasMatcherTree()) {
      Matcher.MatcherTree tree = proto.getMatcherTree();
      if (tree.hasExactMatchMap()) {
        for (Matcher.OnMatch onMatch : tree.getExactMatchMap().getMapMap().values()) {
          if (onMatch.hasMatcher()) {
            checkRecursionDepth(onMatch.getMatcher(), currentDepth + 1);
          }
        }
      } else if (tree.hasPrefixMatchMap()) {
        for (Matcher.OnMatch onMatch : tree.getPrefixMatchMap().getMapMap().values()) {
          if (onMatch.hasMatcher()) {
            checkRecursionDepth(onMatch.getMatcher(), currentDepth + 1);
          }
        }
      }
    }
    if (proto.hasOnNoMatch() && proto.getOnNoMatch().hasMatcher()) {
      checkRecursionDepth(proto.getOnNoMatch().getMatcher(), currentDepth + 1);
    }
  }

  private static final class NoOpMatcher<A> extends UnifiedMatcher<A> {
    @Nullable
    private final OnMatch<A> onNoMatch;

    NoOpMatcher(@Nullable Matcher.OnMatch onNoMatchProto,
        boolean allowKeepMatching, boolean allowEmptyMatcher,
        Function<TypedExtensionConfig, A> actionParser) {
      if (onNoMatchProto != null) {
        this.onNoMatch = new OnMatch<>(
            onNoMatchProto, allowKeepMatching, allowEmptyMatcher, actionParser);
      } else {
        this.onNoMatch = null;
      }
    }

    @Override
    public MatchResult<A> match(MatchContext context) {
      if (onNoMatch != null) {
        return onNoMatch.evaluate(context);
      }
      return MatchResult.noMatch();
    }

    @Override
    public void forEachAction(Consumer<A> actionConsumer) {
      if (onNoMatch != null) {
        onNoMatch.forEachAction(actionConsumer);
      }
    }
  }
}
