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

package io.grpc.xds.internal.grpcservice;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.protobuf.ByteString;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class HeaderValueTest {

  @Test
  public void create_withStringValue_success() {
    HeaderValue headerValue = HeaderValue.create("key1", "value1");
    assertThat(headerValue.key()).isEqualTo("key1");
    assertThat(headerValue.asciiValue().isPresent()).isTrue();
    assertThat(headerValue.asciiValue().get()).isEqualTo("value1");
    assertThat(headerValue.binaryValue().isPresent()).isFalse();
  }

  @Test
  public void create_withByteStringValue_success() {
    ByteString rawValue = ByteString.copyFromUtf8("raw_value");
    HeaderValue headerValue = HeaderValue.create("key2-bin", rawValue);
    assertThat(headerValue.key()).isEqualTo("key2-bin");
    assertThat(headerValue.binaryValue().isPresent()).isTrue();
    assertThat(headerValue.binaryValue().get()).isEqualTo(rawValue);
    assertThat(headerValue.asciiValue().isPresent()).isFalse();
  }

  @Test
  public void create_stringWithBinKey_throws() {
    assertThrows(IllegalArgumentException.class, () -> HeaderValue.create("key-bin", "value"));
  }

  @Test
  public void create_bytesWithAsciiKey_throws() {
    assertThrows(IllegalArgumentException.class,
        () -> HeaderValue.create("key", ByteString.copyFromUtf8("value")));
  }

  @Test(expected = IllegalArgumentException.class)
  public void create_emptyKey_throws() {
    HeaderValue.create("", "value");
  }

  @Test(expected = IllegalArgumentException.class)
  public void create_tooLongValue_throws() {
    String longVal = new String(new char[32769]).replace('\0', 'v');
    HeaderValue.create("key", longVal);
  }

  @Test
  public void create_maxLengthValue_succeeds() {
    String maxVal = new String(new char[32768]).replace('\0', 'v');
    HeaderValue headerValue = HeaderValue.create("key", maxVal);
    assertThat(headerValue.asciiValue().get()).isEqualTo(maxVal);
  }

  @Test
  public void create_maxLengthRawValue_succeeds() {
    ByteString maxVal = ByteString.copyFrom(new byte[32768]);
    HeaderValue headerValue = HeaderValue.create("key-bin", maxVal);
    assertThat(headerValue.binaryValue().get()).isEqualTo(maxVal);
  }

  @Test(expected = IllegalArgumentException.class)
  public void create_tooLongRawValue_throws() {
    HeaderValue.create("key-bin", ByteString.copyFrom(new byte[32769]));
  }


}
