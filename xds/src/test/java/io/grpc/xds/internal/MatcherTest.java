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

import static com.google.common.truth.Truth.assertThat;

import com.google.common.net.InetAddresses;
import com.google.common.testing.EqualsTester;
import com.google.re2j.Pattern;
import io.grpc.xds.internal.Matchers.CidrMatcher;
import io.grpc.xds.internal.Matchers.HeaderMatcher;
import io.grpc.xds.internal.Matchers.HeaderMatcher.Range;
import io.grpc.xds.internal.Matchers.StringMatcher;
import java.math.BigInteger;
import java.net.InetAddress;
import java.util.Random;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class MatcherTest {

  @Test
  public void ipMatcher_ipv4() throws Exception {
    CidrMatcher matcher = CidrMatcher.create(InetAddress.getByName("10.10.24.10"), 20);
    assertThat(matcher.matches(InetAddress.getByName("::0"))).isFalse();
    assertThat(matcher.matches(InetAddress.getByName("10.10.20.0"))).isTrue();
    assertThat(matcher.matches(InetAddress.getByName("10.10.16.0"))).isTrue();
    assertThat(matcher.matches(InetAddress.getByName("10.10.24.10"))).isTrue();
    assertThat(matcher.matches(InetAddress.getByName("10.10.31.0"))).isTrue();
    assertThat(matcher.matches(InetAddress.getByName("10.10.17.0"))).isTrue();
    assertThat(matcher.matches(InetAddress.getByName("10.32.20.0"))).isFalse();
    assertThat(matcher.matches(InetAddress.getByName("10.10.40.0"))).isFalse();
    matcher = CidrMatcher.create(InetAddress.getByName("0.0.0.0"), 20);
    assertThat(matcher.matches(InetAddress.getByName("10.32.20.0"))).isFalse();
    assertThat(matcher.matches(InetAddress.getByName("0.0.31.0"))).isFalse();
    assertThat(matcher.matches(InetAddress.getByName("0.0.15.0"))).isTrue();
    assertThat(matcher.matches(null)).isFalse();
  }

  @Test
  public void ipMatcher_ipv4_prefixLenZero() {
    CidrMatcher allIpv4 = CidrMatcher.create(InetAddresses.forString("0.0.0.0"), 0);
    assertThat(allIpv4.matches(InetAddresses.forString("0.0.0.0"))).isTrue();
    assertThat(allIpv4.matches(InetAddresses.forString("127.255.255.255"))).isTrue();
    assertThat(allIpv4.matches(InetAddresses.forString("128.0.0.0"))).isTrue();
    assertThat(allIpv4.matches(InetAddresses.forString("172.30.1.49"))).isTrue();
    assertThat(allIpv4.matches(InetAddresses.forString("255.255.255.255"))).isTrue();
    assertThat(allIpv4.matches(InetAddresses.forString("::1"))).isFalse();

    // Non-zero prefix with MSB=1 and /0 must still match lower-half IPv4 addresses.
    CidrMatcher upperPrefixZero = CidrMatcher.create(InetAddresses.forString("192.168.1.1"), 0);
    assertThat(upperPrefixZero.matches(InetAddresses.forString("10.0.0.1"))).isTrue();
    assertThat(upperPrefixZero.matches(InetAddresses.forString("172.30.1.49"))).isTrue();
  }

  @Test
  public void ipMatcher_ipv4_boundaries() {
    CidrMatcher lowerHalf = CidrMatcher.create(InetAddresses.forString("0.0.0.0"), 1);
    assertThat(lowerHalf.matches(InetAddresses.forString("127.255.255.255"))).isTrue();
    assertThat(lowerHalf.matches(InetAddresses.forString("128.0.0.0"))).isFalse();

    CidrMatcher upperHalf = CidrMatcher.create(InetAddresses.forString("128.0.0.0"), 1);
    assertThat(upperHalf.matches(InetAddresses.forString("127.255.255.255"))).isFalse();
    assertThat(upperHalf.matches(InetAddresses.forString("128.0.0.0"))).isTrue();
    assertThat(upperHalf.matches(InetAddresses.forString("255.255.255.255"))).isTrue();

    CidrMatcher slash31 = CidrMatcher.create(InetAddresses.forString("192.168.1.2"), 31);
    assertThat(slash31.matches(InetAddresses.forString("192.168.1.2"))).isTrue();
    assertThat(slash31.matches(InetAddresses.forString("192.168.1.3"))).isTrue();
    assertThat(slash31.matches(InetAddresses.forString("192.168.1.1"))).isFalse();

    CidrMatcher slash32 = CidrMatcher.create(InetAddresses.forString("172.30.1.49"), 32);
    assertThat(slash32.matches(InetAddresses.forString("172.30.1.49"))).isTrue();
    assertThat(slash32.matches(InetAddresses.forString("172.30.1.48"))).isFalse();
  }

  @Test
  public void ipMatcher_ipv6() throws Exception {
    CidrMatcher matcher = CidrMatcher.create(InetAddress.getByName("2012:00fe:d808::"), 36);
    assertThat(matcher.matches(InetAddress.getByName("0.0.0.0"))).isFalse();
    assertThat(matcher.matches(InetAddress.getByName("2012:00fe:d000::0"))).isTrue();
    assertThat(matcher.matches(InetAddress.getByName("2012:00fe:d808::"))).isTrue();
    assertThat(matcher.matches(InetAddress.getByName("2012:00fe:da81:0909:0008:4018:e930:b019")))
        .isTrue();
    assertThat(matcher.matches(InetAddress.getByName("2013:00fe:d000::0"))).isFalse();
  }

  @Test
  public void ipMatcher_ipv6_prefixLenZero() {
    CidrMatcher allIpv6 = CidrMatcher.create(InetAddresses.forString("::"), 0);
    assertThat(allIpv6.matches(InetAddresses.forString("::"))).isTrue();
    assertThat(allIpv6.matches(InetAddresses.forString("7fff::1"))).isTrue();
    assertThat(allIpv6.matches(InetAddresses.forString("8000::"))).isTrue();
    assertThat(allIpv6.matches(InetAddresses.forString("fc00::1"))).isTrue();
    assertThat(allIpv6.matches(InetAddresses.forString("fe80::1"))).isTrue();
    assertThat(allIpv6.matches(InetAddresses.forString("ffff::1"))).isTrue();
    assertThat(allIpv6.matches(InetAddresses.forString("10.0.0.1"))).isFalse();

    CidrMatcher upperPrefixZero = CidrMatcher.create(InetAddresses.forString("fe80::1"), 0);
    assertThat(upperPrefixZero.matches(InetAddresses.forString("::1"))).isTrue();
    assertThat(upperPrefixZero.matches(InetAddresses.forString("fe80::2"))).isTrue();
  }

  @Test
  public void ipMatcher_ipv6_boundaries() {
    CidrMatcher lowerHalf = CidrMatcher.create(InetAddresses.forString("::"), 1);
    assertThat(lowerHalf.matches(InetAddresses.forString("7fff:ffff:ffff:ffff::1"))).isTrue();
    assertThat(lowerHalf.matches(InetAddresses.forString("8000::"))).isFalse();

    CidrMatcher upperHalf = CidrMatcher.create(InetAddresses.forString("8000::"), 1);
    assertThat(upperHalf.matches(InetAddresses.forString("7fff::1"))).isFalse();
    assertThat(upperHalf.matches(InetAddresses.forString("8000::"))).isTrue();
    assertThat(upperHalf.matches(InetAddresses.forString("ffff::1"))).isTrue();

    CidrMatcher slash63 = CidrMatcher.create(InetAddresses.forString("2001:db8:1:2::"), 63);
    assertThat(slash63.matches(InetAddresses.forString("2001:db8:1:2::1"))).isTrue();
    assertThat(slash63.matches(InetAddresses.forString("2001:db8:1:3:ffff::1"))).isTrue();
    assertThat(slash63.matches(InetAddresses.forString("2001:db8:1:4::"))).isFalse();

    CidrMatcher slash64 = CidrMatcher.create(InetAddresses.forString("2001:db8:1:2::"), 64);
    assertThat(slash64.matches(InetAddresses.forString("2001:db8:1:2:ffff::1"))).isTrue();
    assertThat(slash64.matches(InetAddresses.forString("2001:db8:1:3::1"))).isFalse();

    CidrMatcher slash65 = CidrMatcher.create(InetAddresses.forString("2001:db8:1:2:8000::"), 65);
    assertThat(slash65.matches(InetAddresses.forString("2001:db8:1:2:ffff::1"))).isTrue();
    assertThat(slash65.matches(InetAddresses.forString("2001:db8:1:2:7fff::1"))).isFalse();

    CidrMatcher slash127 = CidrMatcher.create(InetAddresses.forString("2001:db8::2"), 127);
    assertThat(slash127.matches(InetAddresses.forString("2001:db8::2"))).isTrue();
    assertThat(slash127.matches(InetAddresses.forString("2001:db8::3"))).isTrue();
    assertThat(slash127.matches(InetAddresses.forString("2001:db8::1"))).isFalse();

    CidrMatcher slash128 = CidrMatcher.create(InetAddresses.forString("2001:db8::1"), 128);
    assertThat(slash128.matches(InetAddresses.forString("2001:db8::1"))).isTrue();
    assertThat(slash128.matches(InetAddresses.forString("2001:db8::2"))).isFalse();
    assertThat(slash128.matches(null)).isFalse();
  }

  @Test
  public void ipMatcher_equalsAndHashCode() {
    CidrMatcher a = CidrMatcher.create(InetAddresses.forString("10.10.24.10"), 20);
    CidrMatcher b = CidrMatcher.create(InetAddresses.forString("10.10.24.10"), 20);
    CidrMatcher diffPrefix = CidrMatcher.create(InetAddresses.forString("10.10.24.11"), 20);
    CidrMatcher diffLen = CidrMatcher.create(InetAddresses.forString("10.10.24.10"), 24);

    new EqualsTester()
        .addEqualityGroup(a, b)
        .addEqualityGroup(diffPrefix)
        .addEqualityGroup(diffLen)
        .testEquals();
    assertThat(a.toString()).contains("prefixLen=20");
  }

  @Test
  public void ipMatcher_allPrefixLengthsMatchBigIntegerReference() throws Exception {
    Random random = new Random(0xC1D8L);
    // Test every prefix length 0..32 for IPv4 and 0..128 for IPv6, flipping each bit position.
    for (int byteLen : new int[] {4, 16}) {
      int totalBits = byteLen * 8;
      byte[] baseBytes = new byte[byteLen];
      random.nextBytes(baseBytes);
      InetAddress base = InetAddress.getByAddress(baseBytes);
      for (int prefixLen = 0; prefixLen <= totalBits; prefixLen++) {
        CidrMatcher matcher = CidrMatcher.create(base, prefixLen);
        assertThat(matcher.matches(base)).isTrue();
        for (int bitToFlip = 0; bitToFlip < totalBits; bitToFlip++) {
          byte[] candidateBytes = baseBytes.clone();
          candidateBytes[bitToFlip / 8] ^= (byte) (1 << (7 - (bitToFlip % 8)));
          InetAddress candidate = InetAddress.getByAddress(candidateBytes);
          boolean expected = bigIntegerMatches(baseBytes, candidateBytes, prefixLen);
          assertThat(matcher.matches(candidate)).isEqualTo(expected);
        }
      }
    }
  }

  private static boolean bigIntegerMatches(byte[] cidr, byte[] addr, int prefixLen) {
    BigInteger cidrInt = new BigInteger(1, cidr);
    BigInteger addrInt = new BigInteger(1, addr);
    int shiftAmount = 8 * cidr.length - prefixLen;
    return cidrInt.shiftRight(shiftAmount).equals(addrInt.shiftRight(shiftAmount));
  }

  @Test
  public void stringMatcher() {
    StringMatcher matcher = StringMatcher.forExact("essence", false);
    assertThat(matcher.matches("elite")).isFalse();
    assertThat(matcher.matches("ess")).isFalse();
    assertThat(matcher.matches("")).isFalse();
    assertThat(matcher.matches("essential")).isFalse();
    assertThat(matcher.matches("Essence")).isFalse();
    assertThat(matcher.matches("essence")).isTrue();
    assertThat(matcher.matches((String)null)).isFalse();
    matcher = StringMatcher.forExact("essence", true);
    assertThat(matcher.matches("Essence")).isTrue();
    assertThat(matcher.matches("essence")).isTrue();
    matcher = StringMatcher.forExact("", true);
    assertThat(matcher.matches("essence")).isFalse();
    assertThat(matcher.matches("")).isTrue();

    matcher = StringMatcher.forPrefix("Ess", false);
    assertThat(matcher.matches("elite")).isFalse();
    assertThat(matcher.matches("ess")).isFalse();
    assertThat(matcher.matches("")).isFalse();
    assertThat(matcher.matches("e")).isFalse();
    assertThat(matcher.matches("essential")).isFalse();
    assertThat(matcher.matches("Essence")).isTrue();
    assertThat(matcher.matches("essence")).isFalse();
    assertThat(matcher.matches((String)null)).isFalse();
    matcher = StringMatcher.forPrefix("Ess", true);
    assertThat(matcher.matches("esSEncE")).isTrue();
    assertThat(matcher.matches("ess")).isTrue();
    assertThat(matcher.matches("ES")).isFalse();
    matcher = StringMatcher.forPrefix("", false);
    assertThat(matcher.matches("elite")).isTrue();

    matcher = StringMatcher.forSuffix("ess", false);
    assertThat(matcher.matches("elite")).isFalse();
    assertThat(matcher.matches("es")).isFalse();
    assertThat(matcher.matches("")).isFalse();
    assertThat(matcher.matches("ess")).isTrue();
    assertThat(matcher.matches("Excess")).isTrue();
    assertThat(matcher.matches("ExcesS")).isFalse();
    assertThat(matcher.matches((String)null)).isFalse();
    matcher = StringMatcher.forSuffix("ess", true);
    assertThat(matcher.matches("esSEncESs")).isTrue();
    assertThat(matcher.matches("ess")).isTrue();
    matcher = StringMatcher.forSuffix("", true);
    assertThat(matcher.matches("")).isTrue();
    assertThat(matcher.matches("any")).isTrue();

    matcher = StringMatcher.forContains("ess");
    assertThat(matcher.matches("elite")).isFalse();
    assertThat(matcher.matches("es")).isFalse();
    assertThat(matcher.matches("")).isFalse();
    assertThat(matcher.matches("essence")).isTrue();
    assertThat(matcher.matches("eSs")).isFalse();
    assertThat(matcher.matches("ExcesS")).isFalse();
    assertThat(matcher.matches((String)null)).isFalse();

    matcher = StringMatcher.forSafeRegEx(Pattern.compile("^es*.*"));
    assertThat(matcher.matches("essence")).isTrue();
    assertThat(matcher.matches("")).isFalse();
  }

  @Test
  public void headerMatcher() {
    HeaderMatcher matcher = HeaderMatcher.forExactValue("version", "v1", false);
    assertThat(matcher.matches("v1")).isTrue();
    assertThat(matcher.matches("v2")).isFalse();
    assertThat(matcher.matches(null)).isFalse();

    matcher = HeaderMatcher.forExactValue("version", "v1", true);
    assertThat(matcher.matches("v1")).isFalse();
    assertThat(matcher.matches( "v2")).isTrue();
    assertThat(matcher.matches(null)).isFalse();

    matcher = HeaderMatcher.forPresent("version", true, false);
    assertThat(matcher.matches("any")).isTrue();
    assertThat(matcher.matches(null)).isFalse();
    matcher = HeaderMatcher.forPresent("version", true, true);
    assertThat(matcher.matches("version")).isFalse();
    assertThat(matcher.matches(null)).isTrue();
    matcher = HeaderMatcher.forPresent("version", false, true);
    assertThat(matcher.matches("tag")).isTrue();
    assertThat(matcher.matches(null)).isFalse();
    matcher = HeaderMatcher.forPresent("version", false, false);
    assertThat(matcher.matches("tag")).isFalse();
    assertThat(matcher.matches(null)).isTrue();

    matcher = HeaderMatcher.forPrefix("version", "v2", false);
    assertThat(matcher.matches("v22")).isTrue();
    assertThat(matcher.matches(null)).isFalse();
    matcher = HeaderMatcher.forPrefix("version", "v2", true);
    assertThat(matcher.matches("v22")).isFalse();
    assertThat(matcher.matches(null)).isFalse();

    matcher = HeaderMatcher.forSuffix("version", "v1", false);
    assertThat(matcher.matches("xv1")).isTrue();
    assertThat(matcher.matches("v1x")).isFalse();
    assertThat(matcher.matches(null)).isFalse();
    matcher = HeaderMatcher.forSuffix("version", "v2", true);
    assertThat(matcher.matches("xv1")).isTrue();
    assertThat(matcher.matches("1v2")).isFalse();
    assertThat(matcher.matches(null)).isFalse();

    matcher = HeaderMatcher.forContains("version", "v1", false);
    assertThat(matcher.matches("xv1")).isTrue();
    assertThat(matcher.matches("1vx")).isFalse();
    assertThat(matcher.matches(null)).isFalse();
    matcher = HeaderMatcher.forContains("version", "v1", true);
    assertThat(matcher.matches("xv1")).isFalse();
    assertThat(matcher.matches("1vx")).isTrue();
    assertThat(matcher.matches(null)).isFalse();

    matcher = HeaderMatcher.forSafeRegEx("version", Pattern.compile("v2.*"), false);
    assertThat(matcher.matches("v2..")).isTrue();
    assertThat(matcher.matches("v1")).isFalse();
    assertThat(matcher.matches(null)).isFalse();
    matcher = HeaderMatcher.forSafeRegEx("version", Pattern.compile("v1\\..*"), true);
    assertThat(matcher.matches("v1.43")).isFalse();
    assertThat(matcher.matches("v2")).isTrue();
    assertThat(matcher.matches(null)).isFalse();

    matcher = HeaderMatcher.forRange("version", Range.create(8080L, 8090L), false);
    assertThat(matcher.matches("8080")).isTrue();
    assertThat(matcher.matches("8089")).isTrue();
    assertThat(matcher.matches("8090")).isFalse();
    assertThat(matcher.matches("1")).isFalse();
    assertThat(matcher.matches(null)).isFalse();
    matcher = HeaderMatcher.forRange("version", Range.create(8080L, 8090L), true);
    assertThat(matcher.matches("1")).isTrue();
    assertThat(matcher.matches("8080")).isFalse();
    assertThat(matcher.matches("8089")).isFalse();
    assertThat(matcher.matches("8090")).isTrue();
    assertThat(matcher.matches(null)).isFalse();

    matcher = HeaderMatcher.forString("version", StringMatcher.forExact("v1", true), false);
    assertThat(matcher.matches("v1")).isTrue();
    assertThat(matcher.matches("v1x")).isFalse();
    assertThat(matcher.matches(null)).isFalse();
    matcher = HeaderMatcher.forString("version", StringMatcher.forExact("v1", true), true);
    assertThat(matcher.matches("v1x")).isTrue();
    assertThat(matcher.matches("v1")).isFalse();
    assertThat(matcher.matches(null)).isFalse();
  }
}
