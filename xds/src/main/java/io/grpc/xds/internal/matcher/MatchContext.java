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

import com.google.common.base.Preconditions;
import io.grpc.Metadata;
import javax.annotation.Nullable;

public final class MatchContext {
  private final Metadata metadata;
  @Nullable private final String path;
  @Nullable private final String host;
  private final String method;
  @Nullable private final String id;

  private MatchContext(Metadata metadata, @Nullable String path,
      @Nullable String host, String method,
      @Nullable String id) {
    this.metadata = metadata;
    this.path = path;
    this.host = host;
    this.method = method;
    this.id = id;
  }

  Metadata getMetadata() {
    return metadata;
  }

  @Nullable
  String getPath() {
    return path;
  }

  @Nullable
  String getHost() {
    return host;
  }

  String getMethod() {
    return method;
  }

  @Nullable
  String getId() {
    return id;
  }

  public static Builder newBuilder() {
    return new Builder();
  }

  public static final class Builder {
    @Nullable private Metadata metadata;
    @Nullable private String path;
    @Nullable private String host;
    private String method = "POST";
    @Nullable private String id;

    private Builder() {}

    public Builder setMetadata(Metadata metadata) {
      this.metadata = Preconditions.checkNotNull(metadata, "metadata");
      return this;
    }

    public Builder setPath(String path) {
      this.path = Preconditions.checkNotNull(path, "path");
      return this;
    }

    public Builder setHost(@Nullable String host) {
      this.host = host;
      return this;
    }

    public Builder setMethod(String method) {
      this.method = Preconditions.checkNotNull(method, "method");
      return this;
    }

    Builder setId(@Nullable String id) {
      this.id = id;
      return this;
    }

    public MatchContext build() {
      return new MatchContext(
          metadata != null ? metadata : new Metadata(), path, host, method, id);
    }
  }
}
