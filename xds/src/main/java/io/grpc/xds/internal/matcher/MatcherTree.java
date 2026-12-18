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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.annotation.Nullable;

final class MatcherTree<A> extends UnifiedMatcher<A> {
  private static final String TYPE_URL_HTTP_ATTRIBUTES_CEL_INPUT =
      "type.googleapis.com/xds.type.matcher.v3.HttpAttributesCelMatchInput";
  private final MatchInput input;
  @Nullable
  private final Map<String, OnMatch<A>> exactMatchMap;
  @Nullable
  private final PrefixTrie<A> prefixTrie;
  @Nullable
  private final OnMatch<A> onNoMatch;

  MatcherTree(Matcher.MatcherTree proto, @Nullable Matcher.OnMatch onNoMatchProto,
      boolean allowKeepMatching, boolean allowEmptyMatcher,
      Function<TypedExtensionConfig, A> actionParser) {
    if (!proto.hasInput()) {
      throw new IllegalArgumentException("MatcherTree must have input");
    }
    if (proto.getInput().getTypedConfig().getTypeUrl()
        .equals(TYPE_URL_HTTP_ATTRIBUTES_CEL_INPUT)) {
      throw new IllegalArgumentException(
          "HttpAttributesCelMatchInput cannot be used with MatcherTree");
    }

    if (proto.hasCustomMatch()) {
      throw new IllegalArgumentException("MatcherTree does not support custom_match");
    }

    this.input = UnifiedMatcher.resolveInput(proto.getInput());

    if (proto.hasExactMatchMap()) {
      Matcher.MatcherTree.MatchMap matchMap = proto.getExactMatchMap();
      if (matchMap.getMapCount() == 0) {
        throw new IllegalArgumentException(
            "MatcherTree exact_match_map must contain at least one entry");
      }
      this.exactMatchMap = new HashMap<>();
      for (Map.Entry<String, Matcher.OnMatch> entry :
          matchMap.getMapMap().entrySet()) {
        this.exactMatchMap.put(entry.getKey(),
            new OnMatch<>(entry.getValue(), allowKeepMatching, allowEmptyMatcher, actionParser));
      }
      this.prefixTrie = null;
    } else if (proto.hasPrefixMatchMap()) {
      Matcher.MatcherTree.MatchMap matchMap = proto.getPrefixMatchMap();
      if (matchMap.getMapCount() == 0) {
        throw new IllegalArgumentException(
            "MatcherTree prefix_match_map must contain at least one entry");
      }
      this.prefixTrie = new PrefixTrie<>();
      for (Map.Entry<String, Matcher.OnMatch> entry :
          matchMap.getMapMap().entrySet()) {
        this.prefixTrie.insert(entry.getKey(),
            new OnMatch<>(entry.getValue(), allowKeepMatching, allowEmptyMatcher, actionParser));
      }
      this.exactMatchMap = null;
    } else {
      throw new IllegalArgumentException(
          "MatcherTree must have either exact_match_map or prefix_match_map");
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
    Object valueObj = input.apply(context);
    if (!(valueObj instanceof String)) {
      return onNoMatch != null ? onNoMatch.evaluate(context) : MatchResult.noMatch();
    }
    String value = (String) valueObj;
    if (exactMatchMap != null) {
      return matchExact(value, context);
    }
    return matchPrefix(value, context);
  }

  @Override
  public void forEachAction(Consumer<A> actionConsumer) {
    if (exactMatchMap != null) {
      for (OnMatch<A> onMatch : exactMatchMap.values()) {
        onMatch.forEachAction(actionConsumer);
      }
    } else {
      prefixTrie.forEachOnMatch(onMatch -> onMatch.forEachAction(actionConsumer));
    }
    if (onNoMatch != null) {
      onNoMatch.forEachAction(actionConsumer);
    }
  }

  private MatchResult<A> matchExact(String value, MatchContext context) {
    OnMatch<A> match = exactMatchMap.get(value);
    if (match != null) {
      MatchResult<A> result = match.evaluate(context);
      if (result.matched) {
        return result;
      }
      if (onNoMatch == null) {
        return result;
      }
      return evaluateOnNoMatch(context, new ArrayList<>(result.actions));
    }
    return onNoMatch != null ? onNoMatch.evaluate(context) : MatchResult.noMatch();
  }

  private MatchResult<A> matchPrefix(String value, MatchContext context) {
    List<OnMatch<A>> matchingPrefixes = prefixTrie.matchPrefixes(value);

    if (matchingPrefixes.isEmpty()) {
      return onNoMatch != null ? onNoMatch.evaluate(context) : MatchResult.noMatch();
    }

    List<A> accumulatedActions = new ArrayList<>();

    for (OnMatch<A> onMatch : matchingPrefixes) {
      MatchResult<A> result = onMatch.evaluate(context);
      accumulatedActions.addAll(result.actions);

      if (result.matched) {
        return MatchResult.create(accumulatedActions);
      }
    }

    return evaluateOnNoMatch(context, accumulatedActions);
  }

  private MatchResult<A> evaluateOnNoMatch(MatchContext context, List<A> accumulated) {
    if (onNoMatch != null) {
      MatchResult<A> noMatchResult = onNoMatch.evaluate(context);
      accumulated.addAll(noMatchResult.actions);
      if (noMatchResult.matched) {
        return MatchResult.create(accumulated);
      }
    }
    return MatchResult.noMatch(accumulated);
  }

  private static final class PrefixTrie<A> {
    private final TrieNode<A> root = new TrieNode<>();

    void insert(String prefix, OnMatch<A> onMatch) {
      TrieNode<A> current = root;
      for (int i = 0; i < prefix.length(); i++) {
        char c = prefix.charAt(i);
        TrieNode<A> child = current.children.get(c);
        if (child == null) {
          child = new TrieNode<>();
          current.children.put(c, child);
        }
        current = child;
      }
      current.onMatch = onMatch;
    }

    List<OnMatch<A>> matchPrefixes(String value) {
      List<OnMatch<A>> matchingPrefixes = new ArrayList<>();
      TrieNode<A> current = root;
      if (current.onMatch != null) {
        matchingPrefixes.add(current.onMatch);
      }
      for (int i = 0; i < value.length(); i++) {
        char c = value.charAt(i);
        current = current.children.get(c);
        if (current == null) {
          break;
        }
        if (current.onMatch != null) {
          matchingPrefixes.add(current.onMatch);
        }
      }

      // Evaluate longest matching prefix first
      Collections.reverse(matchingPrefixes);
      return matchingPrefixes;
    }

    void forEachOnMatch(Consumer<OnMatch<A>> consumer) {
      Deque<TrieNode<A>> stack = new ArrayDeque<>();
      stack.push(root);
      while (!stack.isEmpty()) {
        TrieNode<A> node = stack.pop();
        if (node.onMatch != null) {
          consumer.accept(node.onMatch);
        }
        for (TrieNode<A> child : node.children.values()) {
          stack.push(child);
        }
      }
    }

    private static final class TrieNode<A> {
      final Map<Character, TrieNode<A>> children = new HashMap<>();
      @Nullable
      OnMatch<A> onMatch;
    }
  }
}
