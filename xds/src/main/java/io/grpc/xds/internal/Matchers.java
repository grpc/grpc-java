/*
 * Copyright 2021 The gRPC Authors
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

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.auto.value.AutoValue;
import com.google.re2j.Pattern;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Locale;
import java.util.Objects;
import javax.annotation.Nullable;

/**
 * Provides a group of request matchers. A matcher evaluates an input and tells whether certain
 * argument in the input matches a predefined matching pattern.
 */
public final class Matchers {
  // Prevent instantiation.
  private Matchers() {}

  /** Matcher for HTTP request headers. */
  @AutoValue
  public abstract static class HeaderMatcher {
    // Name of the header to be matched.
    public abstract String name();

    // Matches exact header value.
    @Nullable
    public abstract String exactValue();

    // Matches header value with the regular expression pattern.
    @Nullable
    public abstract Pattern safeRegEx();

    // Matches header value an integer value in the range.
    @Nullable
    public abstract Range range();

    // Matches header presence.
    @Nullable
    public abstract Boolean present();

    // Matches header value with the prefix.
    @Nullable
    public abstract String prefix();

    // Matches header value with the suffix.
    @Nullable
    public abstract String suffix();

    // Matches header value with the substring.
    @Nullable
    public abstract String contains();

    // Matches header value with the string matcher.
    @Nullable
    public abstract StringMatcher stringMatcher();

    // Whether the matching semantics is inverted. E.g., present && !inverted -> !present
    public abstract boolean inverted();

    // Whether an absent header should be evaluated as an empty string before matching/inversion.
    public abstract boolean treatMissingHeaderAsEmpty();

    /** The request header value should exactly match the specified value. */
    public static HeaderMatcher forExactValue(String name, String exactValue, boolean inverted) {
      checkNotNull(name, "name");
      checkNotNull(exactValue, "exactValue");
      return HeaderMatcher.create(
        name, exactValue, null, null, null, null, null, null, null, inverted);
    }

    /** The request header value should match the regular expression pattern. */
    public static HeaderMatcher forSafeRegEx(String name, Pattern safeRegEx, boolean inverted) {
      checkNotNull(name, "name");
      checkNotNull(safeRegEx, "safeRegEx");
      return HeaderMatcher.create(
        name, null, safeRegEx, null, null, null, null, null, null, inverted);
    }

    /** The request header value should be within the range. */
    public static HeaderMatcher forRange(String name, Range range, boolean inverted) {
      checkNotNull(name, "name");
      checkNotNull(range, "range");
      return HeaderMatcher.create(name, null, null, range, null, null, null, null, null, inverted);
    }

    /** The request header value should exist. */
    public static HeaderMatcher forPresent(String name, boolean present, boolean inverted) {
      checkNotNull(name, "name");
      return HeaderMatcher.create(
        name, null, null, null, present, null, null, null, null, inverted);
    }

    /** The request header value should have this prefix. */
    public static HeaderMatcher forPrefix(String name, String prefix, boolean inverted) {
      checkNotNull(name, "name");
      checkNotNull(prefix, "prefix");
      return HeaderMatcher.create(name, null, null, null, null, prefix, null, null, null, inverted);
    }

    /** The request header value should have this suffix. */
    public static HeaderMatcher forSuffix(String name, String suffix, boolean inverted) {
      checkNotNull(name, "name");
      checkNotNull(suffix, "suffix");
      return HeaderMatcher.create(name, null, null, null, null, null, suffix, null, null, inverted);
    }

    /** The request header value should have this substring. */
    public static HeaderMatcher forContains(String name, String contains, boolean inverted) {
      checkNotNull(name, "name");
      checkNotNull(contains, "contains");
      return HeaderMatcher.create(
        name, null, null, null, null, null, null, contains, null, inverted);
    }

    /** The request header value should match this stringMatcher. */
    public static HeaderMatcher forString(
        String name, StringMatcher stringMatcher, boolean inverted) {
      checkNotNull(name, "name");
      checkNotNull(stringMatcher, "stringMatcher");
      return HeaderMatcher.create(
        name, null, null, null, null, null, null, null, stringMatcher, inverted);
    }

    /** Returns a copy with {@link #treatMissingHeaderAsEmpty()} set to the given value. */
    public HeaderMatcher withTreatMissingHeaderAsEmpty(boolean treatMissingHeaderAsEmpty) {
      if (treatMissingHeaderAsEmpty == treatMissingHeaderAsEmpty()) {
        return this;
      }
      return new AutoValue_Matchers_HeaderMatcher(
          name(), exactValue(), safeRegEx(), range(), present(), prefix(), suffix(), contains(),
          stringMatcher(), inverted(), treatMissingHeaderAsEmpty);
    }

    private static HeaderMatcher create(String name, @Nullable String exactValue,
        @Nullable Pattern safeRegEx, @Nullable Range range,
        @Nullable Boolean present, @Nullable String prefix,
        @Nullable String suffix, @Nullable String contains,
        @Nullable StringMatcher stringMatcher, boolean inverted) {
      checkNotNull(name, "name");
      return new AutoValue_Matchers_HeaderMatcher(name, exactValue, safeRegEx, range, present,
          prefix, suffix, contains, stringMatcher, inverted, false);
    }

    /** Returns the matching result. */
    public boolean matches(@Nullable String value) {
      if (value == null) {
        if (!treatMissingHeaderAsEmpty()) {
          return present() != null && present() == inverted();
        }
        value = "";
      }
      boolean baseMatch;
      if (exactValue() != null) {
        baseMatch = exactValue().equals(value);
      } else if (safeRegEx() != null) {
        baseMatch = safeRegEx().matches(value);
      } else if (range() != null) {
        long numValue;
        try {
          numValue = Long.parseLong(value);
          baseMatch = numValue >= range().start()
              && numValue < range().end();
        } catch (NumberFormatException ignored) {
          baseMatch = false;
        }
      } else if (prefix() != null) {
        baseMatch = value.startsWith(prefix());
      } else if (present() != null) {
        baseMatch = present();
      } else if (suffix() != null) {
        baseMatch = value.endsWith(suffix());
      } else if (contains() != null) {
        baseMatch = value.contains(contains());
      } else {
        baseMatch = stringMatcher().matches(value);
      }
      return baseMatch != inverted();
    }

    /** Represents an integer range. The start is inclusive and the end is exclusive. */
    @AutoValue
    public abstract static class Range {
      public abstract long start();

      public abstract long end();

      public static Range create(long start, long end) {
        return new AutoValue_Matchers_HeaderMatcher_Range(start, end);
      }
    }
  }

  /** Represents a fractional value. */
  @AutoValue
  public abstract static class FractionMatcher {
    public abstract int numerator();

    public abstract int denominator();

    public static FractionMatcher create(int numerator, int denominator) {
      return new AutoValue_Matchers_FractionMatcher(numerator, denominator);
    }
  }

  /** Represents various ways to match a string .*/
  @AutoValue
  public abstract static class StringMatcher {
    @Nullable
    abstract String exact();

    // The input string has this prefix.
    @Nullable
    abstract String prefix();

    // The input string has this suffix.
    @Nullable
    abstract String suffix();

    // The input string matches the regular expression.
    @Nullable
    abstract Pattern regEx();

    // The input string has this substring.
    @Nullable
    abstract String contains();

    // If true, exact/prefix/suffix matching should be case insensitive.
    abstract boolean ignoreCase();

    /** The input string should exactly matches the specified string. */
    public static StringMatcher forExact(String exact, boolean ignoreCase) {
      checkNotNull(exact, "exact");
      return StringMatcher.create(exact, null, null, null, null,
          ignoreCase);
    }

    /** The input string should have the prefix. */
    public static StringMatcher forPrefix(String prefix, boolean ignoreCase) {
      checkNotNull(prefix, "prefix");
      return StringMatcher.create(null, prefix, null, null, null,
          ignoreCase);
    }

    /** The input string should have the suffix. */
    public static StringMatcher forSuffix(String suffix, boolean ignoreCase) {
      checkNotNull(suffix, "suffix");
      return StringMatcher.create(null, null, suffix, null, null,
          ignoreCase);
    }

    /** The input string should match this pattern. */
    public static StringMatcher forSafeRegEx(Pattern regEx) {
      checkNotNull(regEx, "regEx");
      return StringMatcher.create(null, null, null, regEx, null,
          false/* doesn't matter */);
    }

    /** The input string should contain this substring. */
    public static StringMatcher forContains(String contains, boolean ignoreCase) {
      checkNotNull(contains, "contains");
      return StringMatcher.create(null, null, null, null, contains,
          ignoreCase);
    }

    /** The input string should contain this substring. */
    public static StringMatcher forContains(String contains) {
      return forContains(contains, false);
    }

    /** Returns the matching result for this string. */
    public boolean matches(String args) {
      if (args == null) {
        return false;
      }
      if (exact() != null) {
        return ignoreCase()
            ? exact().equalsIgnoreCase(args)
            : exact().equals(args);
      } else if (prefix() != null) {
        return ignoreCase()
            ? args.toLowerCase(Locale.ROOT).startsWith(prefix().toLowerCase(Locale.ROOT))
            : args.startsWith(prefix());
      } else if (suffix() != null) {
        return ignoreCase()
            ? args.toLowerCase(Locale.ROOT).endsWith(suffix().toLowerCase(Locale.ROOT))
            : args.endsWith(suffix());
      } else if (contains() != null) {
        return ignoreCase()
            ? args.toLowerCase(Locale.ROOT).contains(contains().toLowerCase(Locale.ROOT))
            : args.contains(contains());
      }
      return regEx().matches(args);
    }

    private static StringMatcher create(@Nullable String exact, @Nullable String prefix,
        @Nullable String suffix, @Nullable Pattern regEx, @Nullable String contains,
        boolean ignoreCase) {
      return new AutoValue_Matchers_StringMatcher(exact, prefix, suffix, regEx, contains,
          ignoreCase);
    }
  }

  /** Matcher to evaluate whether an IPv4 or IPv6 address is within a CIDR range. */
  public static final class CidrMatcher {

    private final InetAddress addressPrefix;
    private final int prefixLen;
    private final int addrLen;
    private final int ipv4Mask;
    private final int ipv4MaskedPrefix;
    private final long ipv6MaskHi;
    private final long ipv6MaskLo;
    private final long ipv6MaskedPrefixHi;
    private final long ipv6MaskedPrefixLo;

    private CidrMatcher(InetAddress addressPrefix, int prefixLen) {
      this.addressPrefix = checkNotNull(addressPrefix, "addressPrefix");
      this.prefixLen = prefixLen;
      byte[] cidr = addressPrefix.getAddress();
      this.addrLen = cidr.length;
      if (cidr.length == 4) {
        int mask = prefixLen <= 0 ? 0 : (prefixLen >= 32 ? -1 : -1 << (32 - prefixLen));
        this.ipv4Mask = mask;
        this.ipv4MaskedPrefix = bytesToInt(cidr) & mask;
        this.ipv6MaskHi = 0L;
        this.ipv6MaskLo = 0L;
        this.ipv6MaskedPrefixHi = 0L;
        this.ipv6MaskedPrefixLo = 0L;
      } else {
        long maskHi = prefixLen <= 0 ? 0L : (prefixLen >= 64 ? -1L : -1L << (64 - prefixLen));
        long maskLo = prefixLen <= 64 ? 0L : (prefixLen >= 128 ? -1L : -1L << (128 - prefixLen));
        this.ipv4Mask = 0;
        this.ipv4MaskedPrefix = 0;
        this.ipv6MaskHi = maskHi;
        this.ipv6MaskLo = maskLo;
        this.ipv6MaskedPrefixHi = bytesToLong(cidr, 0) & maskHi;
        this.ipv6MaskedPrefixLo = bytesToLong(cidr, 8) & maskLo;
      }
    }

    /** Returns matching result for this address. */
    public boolean matches(InetAddress address) {
      if (address == null) {
        return false;
      }
      if (addrLen == 4) {
        if (!(address instanceof Inet4Address)) {
          return false;
        }
        if (ipv4Mask == 0) {
          return true;
        }
        return (bytesToInt(address.getAddress()) & ipv4Mask) == ipv4MaskedPrefix;
      } else {
        if (!(address instanceof Inet6Address)) {
          return false;
        }
        if (ipv6MaskHi == 0L && ipv6MaskLo == 0L) {
          return true;
        }
        byte[] addr = address.getAddress();
        if ((bytesToLong(addr, 0) & ipv6MaskHi) != ipv6MaskedPrefixHi) {
          return false;
        }
        return ipv6MaskLo == 0L || (bytesToLong(addr, 8) & ipv6MaskLo) == ipv6MaskedPrefixLo;
      }
    }

    /** Constructs a CidrMatcher with this prefix and prefix length.
     * Do not provide string addressPrefix constructor to avoid IO exception handling.
     * */
    public static CidrMatcher create(InetAddress addressPrefix, int prefixLen) {
      return new CidrMatcher(addressPrefix, prefixLen);
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof CidrMatcher)) {
        return false;
      }
      CidrMatcher that = (CidrMatcher) o;
      return prefixLen == that.prefixLen && addressPrefix.equals(that.addressPrefix);
    }

    @Override
    public int hashCode() {
      return Objects.hash(addressPrefix, prefixLen);
    }

    @Override
    public String toString() {
      return "CidrMatcher{addressPrefix=" + addressPrefix + ", prefixLen=" + prefixLen + "}";
    }

    private static int bytesToInt(byte[] b) {
      return ((b[0] & 0xff) << 24)
          | ((b[1] & 0xff) << 16)
          | ((b[2] & 0xff) << 8)
          | (b[3] & 0xff);
    }

    private static long bytesToLong(byte[] b, int offset) {
      return ((b[offset] & 0xffL) << 56)
          | ((b[offset + 1] & 0xffL) << 48)
          | ((b[offset + 2] & 0xffL) << 40)
          | ((b[offset + 3] & 0xffL) << 32)
          | ((b[offset + 4] & 0xffL) << 24)
          | ((b[offset + 5] & 0xffL) << 16)
          | ((b[offset + 6] & 0xffL) << 8)
          | (b[offset + 7] & 0xffL);
    }
  }
}
