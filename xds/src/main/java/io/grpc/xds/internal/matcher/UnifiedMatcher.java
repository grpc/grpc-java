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
import com.google.common.annotations.VisibleForTesting;

/**
 * Represents a compiled xDS Matcher.
 */
public abstract class UnifiedMatcher<A> {

  static final int MAX_RECURSION_DEPTH = 16;
 
  UnifiedMatcher() {}

  public abstract MatchResult<A> match(MatchContext context);

  static MatchInput resolveInput(TypedExtensionConfig config) {
    String typeUrl = config.getTypedConfig().getTypeUrl();
    MatchInputProvider provider = MatchInputRegistry.getDefaultRegistry().getProvider(typeUrl);
    if (provider == null) {
      throw new IllegalArgumentException("Unsupported input type: " + typeUrl);
    }
    return provider.getInput(config);
  }

  /** Parses a leaf matcher action proto into a compiled action {@code A}. */
  public interface ActionParser<A> {
    /**
     * Parses {@code action} into a non-null {@code A}, or throws {@link IllegalArgumentException}.
     */
    A parse(TypedExtensionConfig action);
  }

  /**
   * Parses a proto Matcher into a UnifiedMatcher, transforming each leaf action with
   * {@code actionParser}. Empty matchers lacking both {@code matcher_list} and
   * {@code matcher_tree} are rejected.
   *
   * @param proto the proto matcher
   * @param allowKeepMatching if {@code false}, rejects {@code keep_matching=true}
   * @param actionParser parses each leaf action into {@code A} (may throw to reject unsupported
   *     actions; must not return null)
   */
  public static <A> UnifiedMatcher<A> fromProto(
      Matcher proto, boolean allowKeepMatching, ActionParser<A> actionParser) {
    checkNotNull(proto, "proto");
    checkNotNull(actionParser, "actionParser");
    validateMatcher(proto, /* currentDepth= */ 1, allowKeepMatching);
    return fromProtoInternal(proto, actionParser);
  }

  /** Parses a proto Matcher, allowing all actions and {@code keep_matching}. */
  @VisibleForTesting
  static UnifiedMatcher<TypedExtensionConfig> fromProto(Matcher proto) {
    return fromProto(proto, /* allowKeepMatching= */ true, action -> action);
  }

  static <A> UnifiedMatcher<A> fromProtoInternal(
      Matcher proto, ActionParser<A> actionParser) {
    Matcher.OnMatch onNoMatch = proto.hasOnNoMatch() ? proto.getOnNoMatch() : null;
    if (proto.hasMatcherList()) {
      return new MatcherList<>(proto.getMatcherList(), onNoMatch, actionParser);
    } else if (proto.hasMatcherTree()) {
      return new MatcherTree<>(proto.getMatcherTree(), onNoMatch, actionParser);
    }
    throw new IllegalArgumentException("no matcher_list or matcher_tree specified");
  }

  // Count Matcher nodes on the current path, including the root.
  private static void validateMatcher(
      Matcher proto, int currentDepth, boolean allowKeepMatching) {
    if (currentDepth > MAX_RECURSION_DEPTH) {
      throw new IllegalArgumentException(
          "Matcher tree depth exceeds limit of " + MAX_RECURSION_DEPTH);
    }
    if (proto.hasMatcherList()) {
      for (Matcher.MatcherList.FieldMatcher fm : proto.getMatcherList().getMatchersList()) {
        if (fm.hasOnMatch()) {
          checkOnMatch(fm.getOnMatch(), currentDepth + 1, allowKeepMatching);
        }
      }
    } else if (proto.hasMatcherTree()) {
      Matcher.MatcherTree tree = proto.getMatcherTree();
      if (tree.hasExactMatchMap()) {
        for (Matcher.OnMatch onMatch : tree.getExactMatchMap().getMapMap().values()) {
          checkOnMatch(onMatch, currentDepth + 1, allowKeepMatching);
        }
      } else if (tree.hasPrefixMatchMap()) {
        for (Matcher.OnMatch onMatch : tree.getPrefixMatchMap().getMapMap().values()) {
          checkOnMatch(onMatch, currentDepth + 1, allowKeepMatching);
        }
      }
    } else {
      throw new IllegalArgumentException("no matcher_list or matcher_tree specified");
    }
    if (proto.hasOnNoMatch()) {
      checkOnMatch(proto.getOnNoMatch(), currentDepth + 1, allowKeepMatching);
    }
  }

  private static void checkOnMatch(
      Matcher.OnMatch onMatch, int nextDepth, boolean allowKeepMatching) {
    if (!allowKeepMatching && onMatch.getKeepMatching()) {
      throw new IllegalArgumentException("keep_matching is not permitted");
    }
    if (onMatch.hasMatcher()) {
      validateMatcher(onMatch.getMatcher(), nextDepth, allowKeepMatching);
    }
  }
}
