/*
 * Copyright 2014 The gRPC Authors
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

package io.grpc.internal;

import static io.grpc.Metadata.ASCII_STRING_MARSHALLER;
import static io.grpc.Metadata.BINARY_BYTE_MARSHALLER;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.google.common.collect.Iterables;
import com.google.common.io.BaseEncoding;
import io.grpc.InternalMetadata;
import io.grpc.Metadata;
import io.grpc.Metadata.BinaryMarshaller;
import java.util.Arrays;
import java.util.Random;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link TransportFrameUtil}. */
@RunWith(JUnit4.class)
public class TransportFrameUtilTest {

  private static final String NONCOMPLIANT_ASCII_STRING = new String(new char[]{1, 2, 3});

  private static final String COMPLIANT_ASCII_STRING = "Kyle";

  private static final BinaryMarshaller<String> UTF8_STRING_MARSHALLER =
      new BinaryMarshaller<String>() {
        @Override
        public byte[] toBytes(String value) {
          return value.getBytes(UTF_8);
        }

        @Override
        public String parseBytes(byte[] serialized) {
          return new String(serialized, UTF_8);
        }
      };

  private static final Metadata.Key<String> PLAIN_STRING =
      Metadata.Key.of("plainstring", ASCII_STRING_MARSHALLER);
  private static final Metadata.Key<String> BINARY_STRING =
      Metadata.Key.of("string-bin", UTF8_STRING_MARSHALLER);
  private static final Metadata.Key<String> BINARY_STRING_WITHOUT_SUFFIX =
      Metadata.Key.of("string", ASCII_STRING_MARSHALLER);
  private static final Metadata.Key<byte[]> BINARY_BYTES =
      Metadata.Key.of("bytes-bin", BINARY_BYTE_MARSHALLER);

  @Test
  public void testToHttp2Headers() {
    Metadata headers = new Metadata();
    headers.put(PLAIN_STRING, COMPLIANT_ASCII_STRING);
    headers.put(BINARY_STRING, NONCOMPLIANT_ASCII_STRING);
    headers.put(BINARY_STRING_WITHOUT_SUFFIX, NONCOMPLIANT_ASCII_STRING);
    byte[][] http2Headers = TransportFrameUtil.toHttp2Headers(headers);
    // BINARY_STRING_WITHOUT_SUFFIX should not get in because it contains non-compliant ASCII
    // characters but doesn't have "-bin" in the name.
    byte[][] answer = new byte[][] {
        "plainstring".getBytes(US_ASCII), COMPLIANT_ASCII_STRING.getBytes(US_ASCII),
        "string-bin".getBytes(US_ASCII),
        base64Encode(NONCOMPLIANT_ASCII_STRING.getBytes(US_ASCII))};
    assertEquals(answer.length, http2Headers.length);
    // http2Headers may re-sort the keys, so we cannot compare it with the answer side-by-side.
    for (int i = 0; i < answer.length; i += 2) {
      assertContains(http2Headers, answer[i], answer[i + 1]);
    }
  }

  @Test(expected = IllegalArgumentException.class)
  public void binaryHeaderWithoutSuffix() {
    Metadata.Key.of("plainstring", UTF8_STRING_MARSHALLER);
  }

  @Test
  public void binaryHeaderEncodedWithoutPadding() {
    Metadata headers = new Metadata();
    headers.put(BINARY_BYTES, new byte[] {1, 2, 3, 4, 5});
    byte[][] http2Headers = TransportFrameUtil.toHttp2Headers(headers);
    assertContains(
        http2Headers, BINARY_BYTES.name().getBytes(US_ASCII), "AQIDBAU".getBytes(US_ASCII));
  }

  @Test
  public void testToAndFromHttp2Headers() {
    Metadata headers = new Metadata();
    headers.put(PLAIN_STRING, COMPLIANT_ASCII_STRING);
    headers.put(BINARY_STRING, NONCOMPLIANT_ASCII_STRING);
    headers.put(BINARY_STRING_WITHOUT_SUFFIX, NONCOMPLIANT_ASCII_STRING);
    byte[][] http2Headers = TransportFrameUtil.toHttp2Headers(headers);
    byte[][] rawSerialized = TransportFrameUtil.toRawSerializedHeaders(http2Headers);
    Metadata recoveredHeaders = InternalMetadata.newMetadata(rawSerialized);
    assertEquals(COMPLIANT_ASCII_STRING, recoveredHeaders.get(PLAIN_STRING));
    assertEquals(NONCOMPLIANT_ASCII_STRING, recoveredHeaders.get(BINARY_STRING));
    assertNull(recoveredHeaders.get(BINARY_STRING_WITHOUT_SUFFIX));
  }

  @Test
  public void dupBinHeadersWithComma() {
    byte[][] http2Headers = new byte[][] {
        BINARY_BYTES.name().getBytes(US_ASCII),
        "BaS,e6,,4+,padding==".getBytes(US_ASCII),
        BINARY_BYTES.name().getBytes(US_ASCII),
        "more".getBytes(US_ASCII),
        BINARY_BYTES.name().getBytes(US_ASCII),
        "".getBytes(US_ASCII)};
    byte[][] rawSerialized = TransportFrameUtil.toRawSerializedHeaders(http2Headers);
    Metadata recoveredHeaders = InternalMetadata.newMetadata(rawSerialized);
    byte[][] values = Iterables.toArray(recoveredHeaders.getAll(BINARY_BYTES), byte[].class);

    assertTrue(Arrays.deepEquals(
        new byte[][] {
            BaseEncoding.base64().decode("BaS"),
            BaseEncoding.base64().decode("e6"),
            BaseEncoding.base64().decode(""),
            BaseEncoding.base64().decode("4+"),
            BaseEncoding.base64().decode("padding"),
            BaseEncoding.base64().decode("more"),
            BaseEncoding.base64().decode("")},
        values));
  }

  @Test
  public void binaryHeaderDecodesPaddedBase64() {
    byte[][] http2Headers = new byte[][] {
        BINARY_BYTES.name().getBytes(US_ASCII), "AQIDBAU=".getBytes(US_ASCII)};
    byte[][] rawSerialized = TransportFrameUtil.toRawSerializedHeaders(http2Headers);
    Metadata recoveredHeaders = InternalMetadata.newMetadata(rawSerialized);
    assertArrayEquals(new byte[] {1, 2, 3, 4, 5}, recoveredHeaders.get(BINARY_BYTES));
  }

  @Test
  public void binaryHeaderDecodesUnpaddedBase64() {
    byte[][] http2Headers = new byte[][] {
        BINARY_BYTES.name().getBytes(US_ASCII), "AQIDBAU".getBytes(US_ASCII)};
    byte[][] rawSerialized = TransportFrameUtil.toRawSerializedHeaders(http2Headers);
    Metadata recoveredHeaders = InternalMetadata.newMetadata(rawSerialized);
    assertArrayEquals(new byte[] {1, 2, 3, 4, 5}, recoveredHeaders.get(BINARY_BYTES));
  }

  @Test
  public void base64RoundTripAllLengthsUpTo1024() {
    for (int len = 0; len <= 1024; len++) {
      byte[] input = new byte[len];
      for (int i = 0; i < len; i++) {
        input[i] = (byte) ((i * 31 + len * 17) & 0xff);
      }
      byte[] encoded = TransportFrameUtil.encodeBase64OmitPadding(input);
      assertArrayEquals("encode len=" + len, base64Encode(input), encoded);
      assertArrayEquals(
          "decode unpadded len=" + len,
          input,
          TransportFrameUtil.decodeBase64(encoded, 0, encoded.length));

      byte[] padded = BaseEncoding.base64().encode(input).getBytes(US_ASCII);
      assertArrayEquals(
          "decode padded len=" + len,
          input,
          TransportFrameUtil.decodeBase64(padded, 0, padded.length));
    }
  }

  @Test
  public void base64AllByteValuesInAllPositions() {
    for (int b = 0; b < 256; b++) {
      byte val = (byte) b;
      byte[][] inputs = new byte[][] {
          new byte[] {val},
          new byte[] {val, (byte) ~b},
          new byte[] {(byte) ~b, val},
          new byte[] {val, 0, 0},
          new byte[] {0, val, 0},
          new byte[] {0, 0, val},
          new byte[] {val, val, val}
      };
      for (byte[] input : inputs) {
        byte[] encoded = TransportFrameUtil.encodeBase64OmitPadding(input);
        assertArrayEquals(base64Encode(input), encoded);
        assertArrayEquals(input, TransportFrameUtil.decodeBase64(encoded, 0, encoded.length));
      }
    }
  }

  @Test
  public void base64FuzzDifferentialAgainstGuava() {
    Random random = new Random(0x5EED1234L);
    for (int iter = 0; iter < 500; iter++) {
      int len = random.nextInt(2049);
      byte[] input = new byte[len];
      random.nextBytes(input);

      byte[] encoded = TransportFrameUtil.encodeBase64OmitPadding(input);
      assertArrayEquals(base64Encode(input), encoded);
      assertArrayEquals(input, TransportFrameUtil.decodeBase64(encoded, 0, encoded.length));

      String paddedStr = BaseEncoding.base64().encode(input);
      byte[] paddedBytes = paddedStr.getBytes(US_ASCII);
      assertArrayEquals(
          BaseEncoding.base64().decode(paddedStr),
          TransportFrameUtil.decodeBase64(paddedBytes, 0, paddedBytes.length));

      Metadata headers = new Metadata();
      headers.put(BINARY_BYTES, input);
      byte[][] http2Headers = TransportFrameUtil.toHttp2Headers(headers);
      byte[][] rawSerialized = TransportFrameUtil.toRawSerializedHeaders(http2Headers);
      Metadata recovered = InternalMetadata.newMetadata(rawSerialized);
      assertArrayEquals(input, recovered.get(BINARY_BYTES));
    }
  }

  @Test
  public void base64DecodePaddingEdgeCasesMatchGuava() {
    String[] cases = new String[] {
        "", "=", "==", "===", "====",
        "AQ", "AQ=", "AQ==", "AQ===",
        "AQI", "AQI=", "AQI==",
        "AQID", "AQID=", "AQID==", "AQID===",
        "padding", "padding=", "padding==", "padding==="
    };
    for (String input : cases) {
      byte[] bytes = input.getBytes(US_ASCII);
      assertArrayEquals(
          "input=" + input,
          BaseEncoding.base64().decode(input),
          TransportFrameUtil.decodeBase64(bytes, 0, bytes.length));
    }
  }

  @Test
  public void base64DecodeNonZeroTrailingBitsMatchGuava() {
    String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    for (int i = 0; i < alphabet.length(); i++) {
      char c = alphabet.charAt(i);
      String twoChar = "A" + c;
      byte[] twoBytes = twoChar.getBytes(US_ASCII);
      assertArrayEquals(
          "twoChar=" + twoChar,
          BaseEncoding.base64().decode(twoChar),
          TransportFrameUtil.decodeBase64(twoBytes, 0, twoBytes.length));

      String threeChar = "AB" + c;
      byte[] threeBytes = threeChar.getBytes(US_ASCII);
      assertArrayEquals(
          "threeChar=" + threeChar,
          BaseEncoding.base64().decode(threeChar),
          TransportFrameUtil.decodeBase64(threeBytes, 0, threeBytes.length));
    }
  }

  @Test
  public void base64DecodeSliceOffsetsWithSentinelSurroundingBytes() {
    byte[] raw = new byte[] {10, 20, 30, 40, 50};
    byte[] payload = BaseEncoding.base64().encode(raw).getBytes(US_ASCII);
    byte[] buf = new byte[payload.length + 6];
    buf[0] = (byte) 0xff;
    buf[1] = '!';
    buf[2] = '=';
    System.arraycopy(payload, 0, buf, 3, payload.length);
    buf[3 + payload.length] = '=';
    buf[4 + payload.length] = '!';
    buf[5 + payload.length] = (byte) 0x80;

    assertArrayEquals(raw, TransportFrameUtil.decodeBase64(buf, 3, payload.length));
    assertArrayEquals(new byte[0], TransportFrameUtil.decodeBase64(buf, 0, 0));
    assertArrayEquals(new byte[0], TransportFrameUtil.decodeBase64(buf, buf.length, 0));
  }

  @Test
  public void base64DecodeRejectsAllInvalidBytesInEveryPosition() {
    String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    boolean[] isValid = new boolean[256];
    for (int i = 0; i < alphabet.length(); i++) {
      isValid[alphabet.charAt(i)] = true;
    }

    for (int b = 0; b < 256; b++) {
      if (isValid[b]) {
        continue;
      }
      byte bad = (byte) b;
      // 4-char full quantum (every position; for '=' skip trailing position 3 where Guava trims it)
      for (int pos = 0; pos < 4; pos++) {
        if (bad == '=' && pos == 3) {
          continue;
        }
        byte[] sample = new byte[] {'A', 'A', 'A', 'A'};
        sample[pos] = bad;
        assertDecodeMatchesGuavaFailure(sample);
      }
      // 2-char remainder (skip trailing '=' which trims to length 1, still invalid, tested below)
      for (int pos = 0; pos < 2; pos++) {
        byte[] sample = new byte[] {'A', 'A'};
        sample[pos] = bad;
        assertDecodeMatchesGuavaFailure(sample);
      }
      // 3-char remainder (skip trailing '=' which trims to length 2 and is valid in Guava)
      for (int pos = 0; pos < 3; pos++) {
        if (bad == '=' && pos == 2) {
          continue;
        }
        byte[] sample = new byte[] {'A', 'A', 'A'};
        sample[pos] = bad;
        assertDecodeMatchesGuavaFailure(sample);
      }
    }
  }

  @Test
  public void base64DecodeRejectsInvalidLengths() {
    String[] badInputs = new String[] {
        "A", "A=", "A==", "A===",
        "AAAAA", "AAAAA=", "AAAAA==",
        "AAAAAAAAA", "AAAAAAAAA=="
    };
    for (String bad : badInputs) {
      byte[] bytes = bad.getBytes(US_ASCII);
      assertDecodeMatchesGuavaFailure(bytes);
    }
  }

  @Test
  public void base64BoundsNullAndOverflowChecks() {
    try {
      TransportFrameUtil.encodeBase64OmitPadding(null);
      fail("Expected NullPointerException");
    } catch (NullPointerException expected) {
      // expected
    }
    try {
      TransportFrameUtil.decodeBase64(null, 0, 0);
      fail("Expected NullPointerException");
    } catch (NullPointerException expected) {
      // expected
    }

    byte[] sample = "AQID".getBytes(US_ASCII);
    int[][] badSlices = new int[][] {
        {-1, 0},
        {0, -1},
        {5, 0},
        {2, 3},
        {Integer.MAX_VALUE, 1},
        {1, Integer.MAX_VALUE},
        {Integer.MAX_VALUE, Integer.MAX_VALUE}
    };
    for (int[] slice : badSlices) {
      try {
        TransportFrameUtil.decodeBase64(sample, slice[0], slice[1]);
        fail("Expected IndexOutOfBoundsException for " + Arrays.toString(slice));
      } catch (IndexOutOfBoundsException expected) {
        // expected
      }
    }

    assertEquals(0, TransportFrameUtil.base64EncodedLength(0));
    assertEquals(2, TransportFrameUtil.base64EncodedLength(1));
    assertEquals(3, TransportFrameUtil.base64EncodedLength(2));
    assertEquals(4, TransportFrameUtil.base64EncodedLength(3));
    assertEquals(
        Integer.MAX_VALUE,
        TransportFrameUtil.base64EncodedLength(TransportFrameUtil.MAX_BASE64_ENCODE_INPUT_LENGTH));
    int[] badLengths = new int[] {
        -1,
        TransportFrameUtil.MAX_BASE64_ENCODE_INPUT_LENGTH + 1,
        Integer.MAX_VALUE
    };
    for (int badLen : badLengths) {
      try {
        TransportFrameUtil.base64EncodedLength(badLen);
        fail("Expected IllegalArgumentException for length " + badLen);
      } catch (IllegalArgumentException expected) {
        // expected
      }
    }
  }

  @Test
  public void toRawSerializedHeadersCommaEdgeCases() {
    byte[][] http2Headers = new byte[][] {
        BINARY_BYTES.name().getBytes(US_ASCII),
        ",AQ==,AQI=,AQID,AQIDBAU,padding==,".getBytes(US_ASCII),
        BINARY_BYTES.name().getBytes(US_ASCII),
        ",".getBytes(US_ASCII)};
    byte[][] rawSerialized = TransportFrameUtil.toRawSerializedHeaders(http2Headers);
    Metadata recovered = InternalMetadata.newMetadata(rawSerialized);
    byte[][] values = Iterables.toArray(recovered.getAll(BINARY_BYTES), byte[].class);

    assertTrue(Arrays.deepEquals(
        new byte[][] {
            new byte[0],
            BaseEncoding.base64().decode("AQ=="),
            BaseEncoding.base64().decode("AQI="),
            BaseEncoding.base64().decode("AQID"),
            BaseEncoding.base64().decode("AQIDBAU"),
            BaseEncoding.base64().decode("padding=="),
            new byte[0],
            new byte[0],
            new byte[0]
        },
        values));

    byte[][] invalidCommaHeaders = new byte[][] {
        BINARY_BYTES.name().getBytes(US_ASCII),
        "AQID,A".getBytes(US_ASCII)};
    try {
      byte[][] unused = TransportFrameUtil.toRawSerializedHeaders(invalidCommaHeaders);
      fail("Expected IllegalArgumentException for invalid comma segment, got " + unused.length);
    } catch (IllegalArgumentException expected) {
      // expected
    }
  }

  private static void assertDecodeMatchesGuavaFailure(byte[] input) {
    try {
      BaseEncoding.base64().decode(new String(input, US_ASCII));
      fail("Expected Guava to reject " + Arrays.toString(input));
    } catch (IllegalArgumentException expected) {
      // expected
    }
    try {
      TransportFrameUtil.decodeBase64(input, 0, input.length);
      fail("Expected decodeBase64 to reject " + Arrays.toString(input));
    } catch (IllegalArgumentException expected) {
      // expected
    }
  }

  private static void assertContains(byte[][] headers, byte[] key, byte[] value) {
    String keyString = new String(key, US_ASCII);
    for (int i = 0; i < headers.length; i += 2) {
      if (Arrays.equals(headers[i], key)) {
        assertArrayEquals("value for key=" + keyString, value, headers[i + 1]);
        return;
      }
    }
    fail("key=" + keyString + " not found");
  }

  private static byte[] base64Encode(byte[] input) {
    return InternalMetadata.BASE64_ENCODING_OMIT_PADDING.encode(input).getBytes(US_ASCII);
  }

}
