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

package io.grpc.xds;

import static com.google.common.base.Preconditions.checkArgument;

import com.google.common.base.MoreObjects;
import java.util.Objects;

/** Slow start configuration of the {@code weighted_round_robin} policy. */
final class SlowStartConfig {
  final double minWeightPercent;
  final double aggression;
  final long slowStartWindowNanos;

  static Builder newBuilder() {
    return new Builder();
  }

  private SlowStartConfig(double minWeightPercent, double aggression, long slowStartWindowNanos) {
    this.minWeightPercent = minWeightPercent;
    this.aggression = aggression;
    this.slowStartWindowNanos = slowStartWindowNanos;
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof SlowStartConfig)) {
      return false;
    }
    SlowStartConfig that = (SlowStartConfig) o;
    return Double.compare(this.minWeightPercent, that.minWeightPercent) == 0
        && Double.compare(this.aggression, that.aggression) == 0
        && this.slowStartWindowNanos == that.slowStartWindowNanos;
  }

  @Override
  public int hashCode() {
    return Objects.hash(minWeightPercent, aggression, slowStartWindowNanos);
  }

  @Override
  public String toString() {
    return MoreObjects.toStringHelper(this)
        .add("minWeightPercent", minWeightPercent)
        .add("aggression", aggression)
        .add("slowStartWindowNanos", slowStartWindowNanos)
        .toString();
  }

  static final class Builder {
    private double minWeightPercent = 10.0;
    private double aggression = 1.0;
    private Long slowStartWindowNanos;

    private Builder() {
    }

    Builder setMinWeightPercent(double minWeightPercent) {
      this.minWeightPercent = minWeightPercent;
      return this;
    }

    Builder setAggression(double aggression) {
      this.aggression = aggression;
      return this;
    }

    Builder setSlowStartWindowNanos(long slowStartWindowNanos) {
      this.slowStartWindowNanos = slowStartWindowNanos;
      return this;
    }

    SlowStartConfig build() {
      checkArgument(slowStartWindowNanos != null, "slowStartWindow is required");
      // These conditions are false for NaN.
      checkArgument(aggression > 0, "aggression must be greater than 0: %s", aggression);
      checkArgument(minWeightPercent >= 0 && minWeightPercent <= 100,
          "minWeightPercent must be in the range [0, 100]: %s", minWeightPercent);
      return new SlowStartConfig(minWeightPercent, aggression, slowStartWindowNanos);
    }
  }
}
