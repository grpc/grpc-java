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

import static com.google.common.base.Preconditions.checkNotNull;
import static java.nio.charset.StandardCharsets.US_ASCII;

import com.google.common.annotations.VisibleForTesting;
import com.google.errorprone.annotations.CheckReturnValue;
import io.grpc.InternalMetadata;
import io.grpc.Metadata;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.logging.Logger;

/**
 * Utility functions for transport layer framing.
 *
 * <p>Within a given transport frame we reserve the first byte to indicate the type of compression
 * used for the contents of the transport frame.
 */
public final class TransportFrameUtil {

  private static final Logger logger = Logger.getLogger(TransportFrameUtil.class.getName());

  private static final byte[] binaryHeaderSuffixBytes =
      Metadata.BINARY_HEADER_SUFFIX.getBytes(US_ASCII);

  private static final byte[] EMPTY_BYTES = new byte[0];

  // Maximum input byte[] length whose unpadded Base64 encoding fits in a byte[] (<= MAX_VALUE).
  @VisibleForTesting
  static final int MAX_BASE64_ENCODE_INPUT_LENGTH = (Integer.MAX_VALUE / 4) * 3 + 2;

  private static final byte[] BASE64_ENCODE_TABLE = {
      'A', 'B', 'C', 'D', 'E', 'F', 'G', 'H', 'I', 'J', 'K', 'L', 'M',
      'N', 'O', 'P', 'Q', 'R', 'S', 'T', 'U', 'V', 'W', 'X', 'Y', 'Z',
      'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm',
      'n', 'o', 'p', 'q', 'r', 's', 't', 'u', 'v', 'w', 'x', 'y', 'z',
      '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', '+', '/'
  };

  private static final byte[] BASE64_DECODE_TABLE = new byte[256];

  static {
    Arrays.fill(BASE64_DECODE_TABLE, (byte) -1);
    for (int i = 0; i < BASE64_ENCODE_TABLE.length; i++) {
      BASE64_DECODE_TABLE[BASE64_ENCODE_TABLE[i]] = (byte) i;
    }
  }

  /**
   * Transform the given headers to a format where only spec-compliant ASCII characters are allowed.
   * Binary header values are encoded by Base64 in the result.  It is safe to modify the returned
   * array, but not to modify any of the underlying byte arrays.
   *
   * @return the interleaved keys and values.
   */
  public static byte[][] toHttp2Headers(Metadata headers) {
    byte[][] serializedHeaders = InternalMetadata.serialize(headers);
    // TODO(carl-mastrangelo): eventually remove this once all callers are updated.
    if (serializedHeaders == null) {
      return new byte[][]{};
    }
    int k = 0;
    for (int i = 0; i < serializedHeaders.length; i += 2) {
      byte[] key = serializedHeaders[i];
      byte[] value = serializedHeaders[i + 1];
      if (endsWith(key, binaryHeaderSuffixBytes)) {
        // Binary header.
        serializedHeaders[k] = key;
        serializedHeaders[k + 1] = encodeBase64OmitPadding(value);
        k += 2;
      } else {
        // Non-binary header.
        // Filter out headers that contain non-spec-compliant ASCII characters.
        // TODO(zhangkun83): only do such check in development mode since it's expensive
        if (isSpecCompliantAscii(value)) {
          serializedHeaders[k] = key;
          serializedHeaders[k + 1] = value;
          k += 2;
        } else {
          String keyString = new String(key, US_ASCII);
          logger.warning("Metadata key=" + keyString + ", value=" + Arrays.toString(value)
              + " contains invalid ASCII characters");
        }
      }
    }
    // Fast path, everything worked out fine.
    if (k == serializedHeaders.length) {
      return serializedHeaders;
    }
    return Arrays.copyOfRange(serializedHeaders, 0, k);
  }

  /**
   * Transform HTTP/2-compliant headers to the raw serialized format which can be deserialized by
   * metadata marshallers. It decodes the Base64-encoded binary headers.
   *
   * <p>Warning: This function may partially modify the headers in place by modifying the input
   * array (but not modifying any single byte), so the input reference {@code http2Headers} can not
   * be used again.
   *
   * @param http2Headers the interleaved keys and values of HTTP/2-compliant headers
   * @return the interleaved keys and values in the raw serialized format
   */
  @CheckReturnValue
  public static byte[][] toRawSerializedHeaders(byte[][] http2Headers) {
    for (int i = 0; i < http2Headers.length; i += 2) {
      byte[] key = http2Headers[i];
      byte[] value = http2Headers[i + 1];
      if (endsWith(key, binaryHeaderSuffixBytes)) {
        // Binary header
        for (int idx = 0; idx < value.length; idx++) {
          if (value[idx] == (byte) ',') {
            return serializeHeadersWithCommasInBin(http2Headers, i);
          }
        }
        http2Headers[i + 1] = decodeBase64(value, 0, value.length);
      } else {
        // Non-binary header
        // Nothing to do, the value is already in the right place.
      }
    }
    return http2Headers;
  }

  private static byte[][] serializeHeadersWithCommasInBin(byte[][] http2Headers, int resumeFrom) {
    List<byte[]> headerList = new ArrayList<>(http2Headers.length + 10);
    for (int i = 0; i < resumeFrom; i++) {
      headerList.add(http2Headers[i]);
    }
    for (int i = resumeFrom; i < http2Headers.length; i += 2) {
      byte[] key = http2Headers[i];
      byte[] value = http2Headers[i + 1];
      if (!endsWith(key, binaryHeaderSuffixBytes)) {
        headerList.add(key);
        headerList.add(value);
        continue;
      }
      // Binary header
      int prevIdx = 0;
      for (int idx = 0; idx <= value.length; idx++) {
        if (idx != value.length && value[idx] != (byte) ',') {
          continue;
        }
        byte[] decodedVal = decodeBase64(value, prevIdx, idx - prevIdx);
        prevIdx = idx + 1;
        headerList.add(key);
        headerList.add(decodedVal);
      }
    }
    return headerList.toArray(new byte[0][]);
  }

  @VisibleForTesting
  static int base64EncodedLength(int inputLength) {
    if (inputLength < 0 || inputLength > MAX_BASE64_ENCODE_INPUT_LENGTH) {
      throw new IllegalArgumentException(
          "Input length out of Base64 encodable range: " + inputLength);
    }
    int fullGroups = inputLength / 3;
    int rem = inputLength - fullGroups * 3;
    return fullGroups * 4 + (rem == 0 ? 0 : rem + 1);
  }

  /**
   * Encodes {@code src} into unpadded standard Base64 ASCII bytes.
   */
  @VisibleForTesting
  static byte[] encodeBase64OmitPadding(byte[] src) {
    checkNotNull(src, "src");
    int len = src.length;
    if (len == 0) {
      return EMPTY_BYTES;
    }
    int outLen = base64EncodedLength(len);
    byte[] dst = new byte[outLen];
    byte[] table = BASE64_ENCODE_TABLE;
    int rem = len % 3;
    int fullEnd = len - rem;
    int sp = 0;
    int dp = 0;
    while (sp < fullEnd) {
      int bits = ((src[sp] & 0xff) << 16)
          | ((src[sp + 1] & 0xff) << 8)
          | (src[sp + 2] & 0xff);
      dst[dp] = table[bits >>> 18];
      dst[dp + 1] = table[(bits >>> 12) & 0x3f];
      dst[dp + 2] = table[(bits >>> 6) & 0x3f];
      dst[dp + 3] = table[bits & 0x3f];
      sp += 3;
      dp += 4;
    }
    if (rem == 1) {
      int b0 = src[sp] & 0xff;
      dst[dp] = table[b0 >>> 2];
      dst[dp + 1] = table[(b0 & 0x03) << 4];
    } else if (rem == 2) {
      int b0 = src[sp] & 0xff;
      int b1 = src[sp + 1] & 0xff;
      dst[dp] = table[b0 >>> 2];
      dst[dp + 1] = table[((b0 & 0x03) << 4) | (b1 >>> 4)];
      dst[dp + 2] = table[(b1 & 0x0f) << 2];
    }
    return dst;
  }

  /**
   * Decodes standard Base64 ASCII bytes (padded or unpadded) directly from a slice of {@code src}.
   *
   * <p>Matches the decoding semantics of Guava {@code BaseEncoding.base64().decode(...)}: trailing
   * {@code '='} padding characters are stripped before length validation, non-zero trailing bits in
   * final partial quantums are ignored, and any invalid length or non-alphabet byte throws
   * {@link IllegalArgumentException}.
   */
  public static byte[] decodeBase64(byte[] src, int offset, int length) {
    checkNotNull(src, "src");
    if (offset < 0 || length < 0 || offset > src.length - length) {
      throw new IndexOutOfBoundsException(
          "Invalid slice: offset=" + offset + ", length=" + length + ", src.length=" + src.length);
    }
    int end = offset + length;
    while (end > offset && src[end - 1] == '=') {
      end--;
    }
    int trimmedLen = end - offset;
    if (trimmedLen == 0) {
      return EMPTY_BYTES;
    }
    int rem = trimmedLen & 3;
    if (rem == 1) {
      throw new IllegalArgumentException("Invalid base64 input length: " + trimmedLen);
    }
    int fullGroups = trimmedLen >>> 2;
    int outLen = fullGroups * 3 + (rem == 0 ? 0 : rem - 1);
    byte[] dst = new byte[outLen];
    byte[] table = BASE64_DECODE_TABLE;
    int sp = offset;
    int dp = 0;
    int fullEnd = offset + (fullGroups << 2);
    int err = 0;
    while (sp < fullEnd) {
      int bits = (table[src[sp] & 0xff] << 18)
          | (table[src[sp + 1] & 0xff] << 12)
          | (table[src[sp + 2] & 0xff] << 6)
          | table[src[sp + 3] & 0xff];
      err |= bits;
      dst[dp] = (byte) (bits >>> 16);
      dst[dp + 1] = (byte) (bits >>> 8);
      dst[dp + 2] = (byte) bits;
      sp += 4;
      dp += 3;
    }
    if (rem == 2) {
      int b0 = table[src[sp] & 0xff];
      int b1 = table[src[sp + 1] & 0xff];
      err |= b0 | b1;
      dst[dp] = (byte) ((b0 << 2) | (b1 >>> 4));
    } else if (rem == 3) {
      int b0 = table[src[sp] & 0xff];
      int b1 = table[src[sp + 1] & 0xff];
      int b2 = table[src[sp + 2] & 0xff];
      err |= b0 | b1 | b2;
      dst[dp] = (byte) ((b0 << 2) | (b1 >>> 4));
      dst[dp + 1] = (byte) ((b1 << 4) | (b2 >>> 2));
    }
    if (err < 0) {
      throw new IllegalArgumentException("Unrecognized base64 character");
    }
    return dst;
  }

  /**
   * Returns {@code true} if {@code subject} ends with {@code suffix}.
   */
  private static boolean endsWith(byte[] subject, byte[] suffix) {
    int start = subject.length - suffix.length;
    if (start < 0) {
      return false;
    }
    for (int i = start; i < subject.length; i++) {
      if (subject[i] != suffix[i - start]) {
        return false;
      }
    }
    return true;
  }

  /**
   * Returns {@code true} if {@code subject} contains only bytes that are spec-compliant ASCII
   * characters and space.
   */
  private static boolean isSpecCompliantAscii(byte[] subject) {
    for (byte b : subject) {
      if (b < 32 || b > 126) {
        return false;
      }
    }
    return true;
  }

  private TransportFrameUtil() {}
}
