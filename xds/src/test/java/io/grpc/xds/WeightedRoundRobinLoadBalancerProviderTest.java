/*
 * Copyright 2023 The gRPC Authors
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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.grpc.InternalServiceProviders;
import io.grpc.LoadBalancer;
import io.grpc.LoadBalancerProvider;
import io.grpc.NameResolver.ConfigOrError;
import io.grpc.SynchronizationContext;
import io.grpc.internal.FakeClock;
import io.grpc.internal.JsonParser;
import io.grpc.xds.WeightedRoundRobinLoadBalancer.WeightedRoundRobinLoadBalancerConfig;
import io.grpc.xds.internal.MetricReportUtils.ParsedMetricName;
import java.io.IOException;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link WeightedRoundRobinLoadBalancerProvider}. */
@RunWith(JUnit4.class)
public class WeightedRoundRobinLoadBalancerProviderTest {

  private static final String SLOW_START_FLAG = "GRPC_EXPERIMENTAL_WRR_SLOW_START";

  private final WeightedRoundRobinLoadBalancerProvider provider =
          new WeightedRoundRobinLoadBalancerProvider();

  private final SynchronizationContext syncContext = new SynchronizationContext(
      new Thread.UncaughtExceptionHandler() {
        @Override
        public void uncaughtException(Thread t, Throwable e) {
          throw new AssertionError(e);
        }
      });

  @Before
  public void enableSlowStart() {
    System.setProperty(SLOW_START_FLAG, "true");
  }

  @After
  public void clearSlowStart() {
    System.clearProperty(SLOW_START_FLAG);
  }

  @Test
  public void provided() {
    for (LoadBalancerProvider current : InternalServiceProviders.getCandidatesViaServiceLoader(
            LoadBalancerProvider.class, getClass().getClassLoader())) {
      if (current instanceof WeightedRoundRobinLoadBalancerProvider) {
        return;
      }
    }
    fail("WeightedRoundRobinLoadBalancerProvider not registered");
  }

  @Test
  public void providesLoadBalancer() {
    LoadBalancer.Helper helper = mock(LoadBalancer.Helper.class);
    when(helper.getSynchronizationContext()).thenReturn(syncContext);
    when(helper.getScheduledExecutorService()).thenReturn(
            new FakeClock().getScheduledExecutorService());
    assertThat(provider.newLoadBalancer(helper))
            .isInstanceOf(WeightedRoundRobinLoadBalancer.class);
  }

  @Test
  public void parseLoadBalancingConfig() throws IOException {
    String lbConfig =
        "{\"blackoutPeriod\" : \"20s\","
        + " \"weightExpirationPeriod\" : \"300s\","
        + " \"oobReportingPeriod\" : \"100s\","
        + " \"enableOobLoadReport\" : true,"
        + " \"weightUpdatePeriod\" : \"2s\","
        + " \"errorUtilizationPenalty\" : \"1.75\""
        + " }";

    ConfigOrError configOrError = provider.parseLoadBalancingPolicyConfig(
            parseJsonObject(lbConfig));
    assertThat(configOrError.getConfig()).isNotNull();
    WeightedRoundRobinLoadBalancerConfig config =
            (WeightedRoundRobinLoadBalancerConfig) configOrError.getConfig();
    assertThat(config.blackoutPeriodNanos).isEqualTo(20_000_000_000L);
    assertThat(config.weightExpirationPeriodNanos).isEqualTo(300_000_000_000L);
    assertThat(config.oobReportingPeriodNanos).isEqualTo(100_000_000_000L);
    assertThat(config.enableOobLoadReport).isEqualTo(true);
    assertThat(config.weightUpdatePeriodNanos).isEqualTo(2_000_000_000L);
    assertThat(config.errorUtilizationPenalty).isEqualTo(1.75F);
  }

  @Test
  public void parseLoadBalancingConfigDefaultValues() throws IOException {
    String lbConfig = "{\"weightUpdatePeriod\" : \"0.02s\"}";

    ConfigOrError configOrError = provider.parseLoadBalancingPolicyConfig(
            parseJsonObject(lbConfig));
    assertThat(configOrError.getConfig()).isNotNull();
    WeightedRoundRobinLoadBalancerConfig config =
            (WeightedRoundRobinLoadBalancerConfig) configOrError.getConfig();
    assertThat(config.blackoutPeriodNanos).isEqualTo(10_000_000_000L);
    assertThat(config.weightExpirationPeriodNanos).isEqualTo(180_000_000_000L);
    assertThat(config.enableOobLoadReport).isEqualTo(false);
    assertThat(config.weightUpdatePeriodNanos).isEqualTo(100_000_000L);
    assertThat(config.errorUtilizationPenalty).isEqualTo(1.0F);
  }

  @Test
  public void parseLoadBalancingConfigCustomMetricsIgnoresInvalid() throws IOException {
    System.setProperty("GRPC_EXPERIMENTAL_WRR_CUSTOM_METRICS", "true");
    try {
      String lbConfig =
          "{\"metricNamesForComputingUtilization\" : "
          + "[\"utilization.foo\", \"invalid_name\", \"named_metrics.bar\"]}";
      ConfigOrError configOrError = provider.parseLoadBalancingPolicyConfig(
          parseJsonObject(lbConfig));
      assertThat(configOrError.getConfig()).isNotNull();
      WeightedRoundRobinLoadBalancerConfig config =
          (WeightedRoundRobinLoadBalancerConfig) configOrError.getConfig();
      assertThat(config.parsedMetricNamesForComputingUtilization).containsExactly(
          ParsedMetricName.parse("utilization.foo"), ParsedMetricName.parse("named_metrics.bar"));
    } finally {
      System.clearProperty("GRPC_EXPERIMENTAL_WRR_CUSTOM_METRICS");
    }
  }

  @Test
  public void parseLoadBalancingConfig_slowStartDisabled_ignored() throws IOException {
    System.clearProperty(SLOW_START_FLAG);
    assertThat(parseSlowStartConfig("{\"slowStartWindow\" : \"30s\"}")).isNull();
    // Not even validated
    assertThat(parseSlowStartConfig("{\"aggression\" : 0}")).isNull();
    assertThat(parseSlowStartConfig("\"not an object\"")).isNull();

    System.setProperty(SLOW_START_FLAG, "false");
    assertThat(parseSlowStartConfig("{\"slowStartWindow\" : \"30s\"}")).isNull();
  }

  @Test
  public void parseLoadBalancingConfig_slowStart() throws IOException {
    SlowStartConfig config = parseSlowStartConfig(
        "{\"slowStartWindow\" : \"30s\", \"aggression\" : 1.5, \"minWeightPercent\" : 5}");
    assertThat(config).isEqualTo(SlowStartConfig.newBuilder()
        .setSlowStartWindowNanos(30_000_000_000L).setAggression(1.5).setMinWeightPercent(5)
        .build());
  }

  @Test
  public void parseLoadBalancingConfig_slowStartDefaultValues() throws IOException {
    SlowStartConfig config = parseSlowStartConfig("{\"slowStartWindow\" : \"30s\"}");
    assertThat(config.slowStartWindowNanos).isEqualTo(30_000_000_000L);
    assertThat(config.aggression).isEqualTo(1.0);
    assertThat(config.minWeightPercent).isEqualTo(10.0);
  }

  @Test
  public void parseLoadBalancingConfig_slowStartMinWeightPercentBounds() throws IOException {
    assertThat(parseSlowStartConfig("{\"slowStartWindow\" : \"30s\", \"minWeightPercent\" : 0}")
        .minWeightPercent).isEqualTo(0.0);
    assertThat(parseSlowStartConfig("{\"slowStartWindow\" : \"30s\", \"minWeightPercent\" : 100}")
        .minWeightPercent).isEqualTo(100.0);
  }

  @Test
  public void parseLoadBalancingConfig_slowStartInvalid() throws IOException {
    assertSlowStartConfigInvalid("{}", "slowStartWindow is required");
    assertSlowStartConfigInvalid(
        "{\"slowStartWindow\" : \"30s\", \"aggression\" : 0}", "aggression must be");
    assertSlowStartConfigInvalid(
        "{\"slowStartWindow\" : \"30s\", \"aggression\" : -1}", "aggression must be");
    assertSlowStartConfigInvalid(
        "{\"slowStartWindow\" : \"30s\", \"aggression\" : \"NaN\"}", "aggression must be");
    assertSlowStartConfigInvalid(
        "{\"slowStartWindow\" : \"30s\", \"minWeightPercent\" : -1}", "minWeightPercent must be");
    assertSlowStartConfigInvalid(
        "{\"slowStartWindow\" : \"30s\", \"minWeightPercent\" : 101}", "minWeightPercent must be");
    assertSlowStartConfigInvalid(
        "{\"slowStartWindow\" : \"30s\", \"minWeightPercent\" : \"NaN\"}",
        "minWeightPercent must be");
  }

  private ConfigOrError parseWithSlowStart(String slowStartConfig) throws IOException {
    return provider.parseLoadBalancingPolicyConfig(
        parseJsonObject("{\"slowStartConfig\" : " + slowStartConfig + "}"));
  }

  private SlowStartConfig parseSlowStartConfig(String slowStartConfig) throws IOException {
    ConfigOrError configOrError = parseWithSlowStart(slowStartConfig);
    assertThat(configOrError.getError()).isNull();
    return ((WeightedRoundRobinLoadBalancerConfig) configOrError.getConfig()).slowStartConfig;
  }

  private void assertSlowStartConfigInvalid(String slowStartConfig, String message)
      throws IOException {
    ConfigOrError configOrError = parseWithSlowStart(slowStartConfig);
    assertThat(configOrError.getConfig()).isNull();
    assertThat(configOrError.getError().getCause()).hasMessageThat().contains(message);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, ?> parseJsonObject(String json) throws IOException {
    return (Map<String, ?>) JsonParser.parse(json);
  }
}
