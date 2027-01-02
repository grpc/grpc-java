/*
 * Copyright 2022 The gRPC Authors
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

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Struct;
import com.google.protobuf.util.Durations;
import com.google.protobuf.util.JsonFormat;
import io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.envoyproxy.envoy.config.cluster.v3.Cluster.LeastRequestLbConfig;
import io.envoyproxy.envoy.config.cluster.v3.Cluster.RingHashLbConfig;
import io.envoyproxy.envoy.config.cluster.v3.LoadBalancingPolicy;
import io.envoyproxy.envoy.config.cluster.v3.LoadBalancingPolicy.Policy;
import io.envoyproxy.envoy.extensions.load_balancing_policies.autosharding.v3.Autosharding;
import io.envoyproxy.envoy.extensions.load_balancing_policies.client_side_weighted_round_robin.v3.ClientSideWeightedRoundRobin;
import io.envoyproxy.envoy.extensions.load_balancing_policies.common.v3.SlowStartConfig;
import io.envoyproxy.envoy.extensions.load_balancing_policies.least_request.v3.LeastRequest;
import io.envoyproxy.envoy.extensions.load_balancing_policies.pick_first.v3.PickFirst;
import io.envoyproxy.envoy.extensions.load_balancing_policies.ring_hash.v3.RingHash;
import io.envoyproxy.envoy.extensions.load_balancing_policies.round_robin.v3.RoundRobin;
import io.envoyproxy.envoy.extensions.load_balancing_policies.wrr_locality.v3.WrrLocality;
import io.grpc.InternalLogId;
import io.grpc.LoadBalancerRegistry;
import io.grpc.internal.JsonParser;
import io.grpc.xds.LoadBalancerConfigFactory.LoadBalancingPolicyConverter.MaxRecursionReachedException;
import io.grpc.xds.client.Bootstrapper.BootstrapInfo;
import io.grpc.xds.client.Bootstrapper.ServerInfo;
import io.grpc.xds.client.XdsLogger;
import io.grpc.xds.client.XdsLogger.XdsLogLevel;
import io.grpc.xds.client.XdsResourceType.ResourceInvalidException;
import io.grpc.xds.internal.grpcservice.GrpcServiceConfig;
import io.grpc.xds.internal.grpcservice.GrpcServiceParseException;
import java.io.IOException;
import java.util.Map;
import java.util.function.Function;

/**
 * Creates service config JSON  load balancer config objects for a given xDS Cluster message.
 * Supports both the "legacy" configuration style and the new, more advanced one that utilizes the
 * xDS "typed extension" mechanism.
 *
 * <p>Legacy configuration is done by setting the lb_policy enum field and any supporting
 * configuration fields needed by the particular policy.
 *
 * <p>The new approach is to set the load_balancing_policy field that contains both the policy
 * selection as well as any supporting configuration data. Providing a list of acceptable policies
 * is also supported. Note that if this field is used, it will override any configuration set using
 * the legacy approach. The new configuration approach is explained in detail in the <a href="
 * https://github.com/grpc/proposal/blob/master/A52-xds-custom-lb-policies.md">Custom LB Policies
 * gRFC</a>
 */
class LoadBalancerConfigFactory {

  private static final XdsLogger logger = XdsLogger.withLogId(
      InternalLogId.allocate("xds-client-lbconfig-factory", null));

  static final String ROUND_ROBIN_FIELD_NAME = "round_robin";

  static final String RING_HASH_FIELD_NAME = "ring_hash_experimental";
  static final String MIN_RING_SIZE_FIELD_NAME = "minRingSize";
  static final String MAX_RING_SIZE_FIELD_NAME = "maxRingSize";

  static final String LEAST_REQUEST_FIELD_NAME = "least_request_experimental";
  static final String CHOICE_COUNT_FIELD_NAME = "choiceCount";

  static final String WRR_LOCALITY_FIELD_NAME = "wrr_locality_experimental";
  static final String CHILD_POLICY_FIELD = "childPolicy";

  static final String BLACK_OUT_PERIOD = "blackoutPeriod";

  static final String WEIGHT_EXPIRATION_PERIOD = "weightExpirationPeriod";

  static final String OOB_REPORTING_PERIOD = "oobReportingPeriod";

  static final String ENABLE_OOB_LOAD_REPORT = "enableOobLoadReport";

  static final String WEIGHT_UPDATE_PERIOD = "weightUpdatePeriod";

  static final String PICK_FIRST_FIELD_NAME = "pick_first";
  static final String SHUFFLE_ADDRESS_LIST_FIELD_NAME = "shuffleAddressList";

  static final String ERROR_UTILIZATION_PENALTY = "errorUtilizationPenalty";
  static final String METRIC_NAMES_FOR_COMPUTING_UTILIZATION = "metricNamesForComputingUtilization";

  static final String AUTOSHARDING_FIELD_NAME = "autosharding_experimental";
  static final String CHANNEL_FACTORY_KEY_FIELD_NAME = "channelFactoryKey";
  static final String AUTOSHARDING_TARGET_FIELD_NAME = "autoshardingTarget";
  static final String KEY_HEADER_NAME_FIELD_NAME = "keyHeaderName";
  static final String ENABLE_FALLBACK_FIELD_NAME = "enableFallback";
  static final String INITIAL_ASSIGNMENT_TIMEOUT_FIELD_NAME = "initialAssignmentTimeout";

  // TODO(shivaspeaks): Key by the whole GrpcService, not just its target, before autosharding is
  // enabled by default. Until then, a change to a GrpcService that keeps its target is ignored.
  /**
   * Gives the key under which the cluster update carries a GrpcService, and which the
   * autosharding policy passes to the channel factory for it.
   */
  @VisibleForTesting
  static Function<GrpcServiceConfig, String> channelFactoryKeyFunction =
      grpcService -> grpcService.googleGrpc().target();

  static final String SLOW_START_CONFIG = "slowStartConfig";
  static final String SLOW_START_WINDOW = "slowStartWindow";
  static final String AGGRESSION = "aggression";
  static final String MIN_WEIGHT_PERCENT = "minWeightPercent";

  /**
   * Factory method for creating a new {link LoadBalancerConfigConverter} for a given xDS {@link
   * Cluster}.
   *
   * @param options the inputs converters need beyond the policy config
   * @throws ResourceInvalidException If the {@link Cluster} has an invalid LB configuration.
   */
  static ConverterResult newConfig(
      Cluster cluster, boolean enableLeastRequest, ConverterOptions options)
      throws ResourceInvalidException {
    // The new load_balancing_policy will always be used if it is set, but for backward
    // compatibility we will fall back to using the old lb_policy field if the new field is not set.
    if (cluster.hasLoadBalancingPolicy()) {
      try {
        return LoadBalancingPolicyConverter.convertToServiceConfig(cluster.getLoadBalancingPolicy(),
            0, options);
      } catch (MaxRecursionReachedException e) {
        throw new ResourceInvalidException("Maximum LB config recursion depth reached", e);
      }
    } else {
      return new ConverterResult(
          LegacyLoadBalancingPolicyConverter.convertToServiceConfig(cluster, enableLeastRequest));
    }
  }

  /** What converting a cluster's LB policy needs beyond the policy config itself. */
  static final class ConverterOptions {
    private final boolean enableAutosharding;
    private final BootstrapInfo bootstrapInfo;
    private final ServerInfo serverInfo;

    /**
     * Creates the options.
     *
     * @param enableAutosharding whether the Autosharding policy is converted, or skipped like a
     *     policy gRPC does not support
     * @param bootstrapInfo the bootstrap, needed to parse a GrpcService
     * @param serverInfo the xDS server that sent the cluster, needed to parse a GrpcService
     */
    ConverterOptions(
        boolean enableAutosharding,
        BootstrapInfo bootstrapInfo,
        ServerInfo serverInfo) {
      this.enableAutosharding = enableAutosharding;
      this.bootstrapInfo = checkNotNull(bootstrapInfo, "bootstrapInfo");
      this.serverInfo = checkNotNull(serverInfo, "serverInfo");
    }
  }

  /** A converted LB policy config, and the GrpcServices that it refers to. */
  static final class ConverterResult {
    private final ImmutableMap<String, ?> config;
    private final ImmutableMap<String, GrpcServiceConfig> grpcServices;

    /** Creates a result for a config that refers to no GrpcServices. */
    ConverterResult(ImmutableMap<String, ?> config) {
      this(config, ImmutableMap.of());
    }

    ConverterResult(
        ImmutableMap<String, ?> config, ImmutableMap<String, GrpcServiceConfig> grpcServices) {
      this.config = config;
      this.grpcServices = grpcServices;
    }

    /** Returns the service config JSON object for the LB policy. */
    ImmutableMap<String, ?> config() {
      return config;
    }

    /** Returns the GrpcServices that the config refers to, by channel factory key. */
    ImmutableMap<String, GrpcServiceConfig> grpcServices() {
      return grpcServices;
    }
  }

  /**
   * Builds a service config JSON object for the ring_hash load balancer config based on the given
   * config values.
   */
  private static ImmutableMap<String, ?> buildRingHashConfig(Long minRingSize, Long maxRingSize) {
    ImmutableMap.Builder<String, Object> configBuilder = ImmutableMap.builder();
    if (minRingSize != null) {
      configBuilder.put(MIN_RING_SIZE_FIELD_NAME, minRingSize.doubleValue());
    }
    if (maxRingSize != null) {
      configBuilder.put(MAX_RING_SIZE_FIELD_NAME, maxRingSize.doubleValue());
    }
    return ImmutableMap.of(RING_HASH_FIELD_NAME, configBuilder.buildOrThrow());
  }

  /**
   * Builds a service config JSON object for the weighted_round_robin load balancer config based on
   * the given config values.
   */
  private static ImmutableMap<String, ?> buildWrrConfig(String blackoutPeriod,
      String weightExpirationPeriod, String oobReportingPeriod, Boolean enableOobLoadReport,
      String weightUpdatePeriod, Float errorUtilizationPenalty,
      ImmutableList<String> metricNamesForComputingUtilization,
      ImmutableMap<String, ?> slowStartConfig) {
    ImmutableMap.Builder<String, Object> configBuilder = ImmutableMap.builder();
    if (blackoutPeriod != null) {
      configBuilder.put(BLACK_OUT_PERIOD, blackoutPeriod);
    }
    if (weightExpirationPeriod != null) {
      configBuilder.put(WEIGHT_EXPIRATION_PERIOD, weightExpirationPeriod);
    }
    if (oobReportingPeriod != null) {
      configBuilder.put(OOB_REPORTING_PERIOD, oobReportingPeriod);
    }
    if (enableOobLoadReport != null) {
      configBuilder.put(ENABLE_OOB_LOAD_REPORT, enableOobLoadReport);
    }
    if (weightUpdatePeriod != null) {
      configBuilder.put(WEIGHT_UPDATE_PERIOD, weightUpdatePeriod);
    }
    if (errorUtilizationPenalty != null) {
      configBuilder.put(ERROR_UTILIZATION_PENALTY, errorUtilizationPenalty.doubleValue());
    }
    if (metricNamesForComputingUtilization != null
        && !metricNamesForComputingUtilization.isEmpty()) {
      configBuilder.put(METRIC_NAMES_FOR_COMPUTING_UTILIZATION, metricNamesForComputingUtilization);
    }
    if (slowStartConfig != null) {
      configBuilder.put(SLOW_START_CONFIG, slowStartConfig);
    }
    return ImmutableMap.of(WeightedRoundRobinLoadBalancerProvider.SCHEME,
        configBuilder.buildOrThrow());
  }

  /**
   * Builds the slow start part of the weighted_round_robin load balancer config based on the given
   * config values.
   */
  private static ImmutableMap<String, ?> buildSlowStartConfig(String slowStartWindow,
      Double aggression, Double minWeightPercent) {
    ImmutableMap.Builder<String, Object> configBuilder = ImmutableMap.builder();
    if (slowStartWindow != null) {
      configBuilder.put(SLOW_START_WINDOW, slowStartWindow);
    }
    if (aggression != null) {
      configBuilder.put(AGGRESSION, aggression);
    }
    if (minWeightPercent != null) {
      configBuilder.put(MIN_WEIGHT_PERCENT, minWeightPercent);
    }
    return configBuilder.buildOrThrow();
  }

  /**
   * Builds a service config JSON object for the least_request load balancer config based on the
   * given config values.
   */
  private static ImmutableMap<String, ?> buildLeastRequestConfig(Integer choiceCount) {
    ImmutableMap.Builder<String, Object> configBuilder = ImmutableMap.builder();
    if (choiceCount != null) {
      configBuilder.put(CHOICE_COUNT_FIELD_NAME, choiceCount.doubleValue());
    }
    return ImmutableMap.of(LEAST_REQUEST_FIELD_NAME, configBuilder.buildOrThrow());
  }

  /**
   * Builds a service config JSON wrr_locality by wrapping another policy config.
   */
  private static ImmutableMap<String, ?> buildWrrLocalityConfig(
      ImmutableMap<String, ?> childConfig) {
    return ImmutableMap.<String, Object>builder().put(WRR_LOCALITY_FIELD_NAME,
        ImmutableMap.of(CHILD_POLICY_FIELD, ImmutableList.of(childConfig))).buildOrThrow();
  }

  /**
   * Builds an empty service config JSON config object for round robin (it is not configurable).
   */
  private static ImmutableMap<String, ?> buildRoundRobinConfig() {
    return ImmutableMap.of(ROUND_ROBIN_FIELD_NAME, ImmutableMap.of());
  }

  /**
   * Builds a service config JSON object for the pick_first load balancer config based on the
   * given config values.
   */
  private static ImmutableMap<String, ?> buildPickFirstConfig(boolean shuffleAddressList) {
    ImmutableMap.Builder<String, Object> configBuilder = ImmutableMap.builder();
    configBuilder.put(SHUFFLE_ADDRESS_LIST_FIELD_NAME, shuffleAddressList);
    return ImmutableMap.of(PICK_FIRST_FIELD_NAME, configBuilder.buildOrThrow());
  }

  /**
   * Responsible for converting from a {@code envoy.config.cluster.v3.LoadBalancingPolicy} proto
   * message to a gRPC service config format.
   */
  static class LoadBalancingPolicyConverter {

    private static final int MAX_RECURSION = 16;

    /**
     * Converts a {@link LoadBalancingPolicy} object to a service config JSON object. The result
     * also has the GrpcServices that the config refers to.
     */
    private static ConverterResult convertToServiceConfig(
        LoadBalancingPolicy loadBalancingPolicy, int recursionDepth, ConverterOptions options)
        throws ResourceInvalidException, MaxRecursionReachedException {
      if (recursionDepth > MAX_RECURSION) {
        throw new MaxRecursionReachedException();
      }

      for (Policy policy : loadBalancingPolicy.getPoliciesList()) {
        Any typedConfig = policy.getTypedExtensionConfig().getTypedConfig();
        ConverterResult result = null;
        try {
          if (typedConfig.is(RingHash.class)) {
            result = new ConverterResult(
                convertRingHashConfig(typedConfig.unpack(RingHash.class)));
          } else if (typedConfig.is(WrrLocality.class)) {
            result = convertWrrLocalityConfig(typedConfig.unpack(WrrLocality.class),
                recursionDepth, options);
          } else if (typedConfig.is(RoundRobin.class)) {
            result = new ConverterResult(convertRoundRobinConfig());
          } else if (typedConfig.is(LeastRequest.class)) {
            result = new ConverterResult(
                convertLeastRequestConfig(typedConfig.unpack(LeastRequest.class)));
          } else if (typedConfig.is(ClientSideWeightedRoundRobin.class)) {
            result = new ConverterResult(convertWeightedRoundRobinConfig(
                typedConfig.unpack(ClientSideWeightedRoundRobin.class)));
          } else if (typedConfig.is(PickFirst.class)) {
            result = new ConverterResult(
                convertPickFirstConfig(typedConfig.unpack(PickFirst.class)));
          } else if (options.enableAutosharding && typedConfig.is(Autosharding.class)) {
            result = convertAutoshardingConfig(typedConfig.unpack(Autosharding.class), options);
          } else if (typedConfig.is(com.github.xds.type.v3.TypedStruct.class)) {
            result = new ConverterResult(convertCustomConfig(
                typedConfig.unpack(com.github.xds.type.v3.TypedStruct.class)));
          } else if (typedConfig.is(com.github.udpa.udpa.type.v1.TypedStruct.class)) {
            result = new ConverterResult(convertCustomConfig(
                typedConfig.unpack(com.github.udpa.udpa.type.v1.TypedStruct.class)));
          }

          // TODO: support least_request once it is added to the envoy protos.
        } catch (InvalidProtocolBufferException e) {
          throw new ResourceInvalidException(
              "Unable to unpack typedConfig for: " + typedConfig.getTypeUrl(), e);
        }
        // The service config is expected to have a single root entry, where the name of that entry
        // is the name of the policy. A Load balancer with this name must exist in the registry.
        if (result == null || LoadBalancerRegistry.getDefaultRegistry()
            .getProvider(Iterables.getOnlyElement(result.config().keySet())) == null) {
          logger.log(XdsLogLevel.WARNING, "Policy {0} not found in the LB registry, skipping",
              typedConfig.getTypeUrl());
          continue;
        } else {
          return result;
        }
      }

      // If we could not find a Policy that we could both convert as well as find a provider for
      // then we have an invalid LB policy configuration.
      throw new ResourceInvalidException("Invalid LoadBalancingPolicy: " + loadBalancingPolicy);
    }

    /**
     * Converts a ring_hash {@link Any} configuration to service config format.
     */
    private static ImmutableMap<String, ?> convertRingHashConfig(RingHash ringHash)
        throws ResourceInvalidException {
      // The hash function needs to be validated here as it is not exposed in the returned
      // configuration for later validation.
      if (RingHash.HashFunction.XX_HASH != ringHash.getHashFunction()) {
        throw new ResourceInvalidException(
            "Invalid ring hash function: " + ringHash.getHashFunction());
      }

      return buildRingHashConfig(
          ringHash.hasMinimumRingSize() ? ringHash.getMinimumRingSize().getValue() : null,
          ringHash.hasMaximumRingSize() ? ringHash.getMaximumRingSize().getValue() : null);
    }

    private static ImmutableMap<String, ?> convertWeightedRoundRobinConfig(
        ClientSideWeightedRoundRobin wrr) throws ResourceInvalidException {
      try {
        return buildWrrConfig(
            wrr.hasBlackoutPeriod() ? Durations.toString(wrr.getBlackoutPeriod()) : null,
            wrr.hasWeightExpirationPeriod()
                ? Durations.toString(wrr.getWeightExpirationPeriod()) : null,
            wrr.hasOobReportingPeriod() ? Durations.toString(wrr.getOobReportingPeriod()) : null,
            wrr.hasEnableOobLoadReport() ? wrr.getEnableOobLoadReport().getValue() : null,
            wrr.hasWeightUpdatePeriod() ? Durations.toString(wrr.getWeightUpdatePeriod()) : null,
            wrr.hasErrorUtilizationPenalty() ? wrr.getErrorUtilizationPenalty().getValue() : null,
            ImmutableList.copyOf(wrr.getMetricNamesForComputingUtilizationList()),
            wrr.hasSlowStartConfig() && WeightedRoundRobinLoadBalancerProvider.isSlowStartEnabled()
                ? convertSlowStartConfig(wrr.getSlowStartConfig()) : null);
      } catch (IllegalArgumentException ex) {
        throw new ResourceInvalidException("Invalid duration in weighted round robin config: "
            + ex.getMessage());
      }
    }

    /**
     * Converts a slow start configuration to service config format. The values are validated when
     * the service config is parsed.
     */
    private static ImmutableMap<String, ?> convertSlowStartConfig(SlowStartConfig config)
        throws ResourceInvalidException {
      try {
        return buildSlowStartConfig(
            config.hasSlowStartWindow() ? Durations.toString(config.getSlowStartWindow()) : null,
            config.hasAggression() ? config.getAggression().getDefaultValue() : null,
            config.hasMinWeightPercent() ? config.getMinWeightPercent().getValue() : null);
      } catch (IllegalArgumentException ex) {
        throw new ResourceInvalidException("Invalid duration in slow start config: "
            + ex.getMessage());
      }
    }

    /**
     * Converts a wrr_locality {@link Any} configuration to service config format. The result keeps
     * the GrpcServices of the endpoint picking policy.
     */
    private static ConverterResult convertWrrLocalityConfig(WrrLocality wrrLocality,
        int recursionDepth, ConverterOptions options)
        throws ResourceInvalidException, MaxRecursionReachedException {
      ConverterResult endpointPickingPolicy = convertToServiceConfig(
          wrrLocality.getEndpointPickingPolicy(), recursionDepth + 1, options);
      return new ConverterResult(
          buildWrrLocalityConfig(endpointPickingPolicy.config()),
          endpointPickingPolicy.grpcServices());
    }

    /**
     * "Converts" a round_robin configuration to service config format.
     */
    private static ImmutableMap<String, ?> convertRoundRobinConfig() {
      return buildRoundRobinConfig();
    }

    /**
     * "Converts" a pick_first configuration to service config format.
     */
    private static ImmutableMap<String, ?> convertPickFirstConfig(PickFirst pickFirst) {
      return buildPickFirstConfig(pickFirst.getShuffleAddressList());
    }

    /**
     * Converts an autosharding configuration to service config format. The result has the parsed
     * GrpcService under the channel factory key in the config.
     */
    private static ConverterResult convertAutoshardingConfig(
        Autosharding autosharding, ConverterOptions options) throws ResourceInvalidException {
      if (!autosharding.hasGrpcService()) {
        throw new ResourceInvalidException("Autosharding LB policy has no grpc_service");
      }
      GrpcServiceConfig grpcService;
      try {
        grpcService = GrpcServiceConfigParser.parse(
            autosharding.getGrpcService(), options.bootstrapInfo, options.serverInfo);
      } catch (GrpcServiceParseException e) {
        throw new ResourceInvalidException("Invalid grpc_service in autosharding LB policy", e);
      }
      String channelFactoryKey = channelFactoryKeyFunction.apply(grpcService);

      ImmutableMap.Builder<String, Object> configBuilder = ImmutableMap.builder();
      configBuilder.put(CHANNEL_FACTORY_KEY_FIELD_NAME, channelFactoryKey);
      configBuilder.put(AUTOSHARDING_TARGET_FIELD_NAME, autosharding.getAutoshardingTarget());
      configBuilder.put(KEY_HEADER_NAME_FIELD_NAME, autosharding.getKeyHeaderName());
      configBuilder.put(ENABLE_FALLBACK_FIELD_NAME, autosharding.getEnableFallback());
      if (autosharding.hasInitialAssignmentTimeout()) {
        com.google.protobuf.Duration timeout = autosharding.getInitialAssignmentTimeout();
        if (!Durations.isValid(timeout) || Durations.compare(timeout, Durations.ZERO) <= 0) {
          throw new ResourceInvalidException(
              "initial_assignment_timeout in autosharding LB policy must be a valid, positive "
                  + "duration");
        }
        configBuilder.put(INITIAL_ASSIGNMENT_TIMEOUT_FIELD_NAME, Durations.toString(timeout));
      }
      return new ConverterResult(
          ImmutableMap.of(AUTOSHARDING_FIELD_NAME, configBuilder.buildOrThrow()),
          ImmutableMap.of(channelFactoryKey, grpcService));
    }

    /**
     * Converts a least_request {@link Any} configuration to service config format.
     */
    private static ImmutableMap<String, ?> convertLeastRequestConfig(LeastRequest leastRequest)
        throws ResourceInvalidException {
      return buildLeastRequestConfig(
          leastRequest.hasChoiceCount() ? leastRequest.getChoiceCount().getValue() : null);
    }

    /**
     * Converts a custom TypedStruct LB config to service config format.
     */
    @SuppressWarnings("unchecked")
    private static ImmutableMap<String, ?> convertCustomConfig(
        com.github.xds.type.v3.TypedStruct configTypedStruct)
        throws ResourceInvalidException {
      return ImmutableMap.of(parseCustomConfigTypeName(configTypedStruct.getTypeUrl()),
          (Map<String, ?>) parseCustomConfigJson(configTypedStruct.getValue()));
    }

    /**
     * Converts a custom UDPA (legacy) TypedStruct LB config to service config format.
     */
    @SuppressWarnings("unchecked")
    private static ImmutableMap<String, ?> convertCustomConfig(
        com.github.udpa.udpa.type.v1.TypedStruct configTypedStruct)
        throws ResourceInvalidException {
      return ImmutableMap.of(parseCustomConfigTypeName(configTypedStruct.getTypeUrl()),
          (Map<String, ?>) parseCustomConfigJson(configTypedStruct.getValue()));
    }

    /**
     * Print the config Struct into JSON and then parse that into our internal representation.
     */
    private static Object parseCustomConfigJson(Struct configStruct)
        throws ResourceInvalidException {
      Object rawJsonConfig = null;
      try {
        rawJsonConfig = JsonParser.parse(JsonFormat.printer().print(configStruct));
      } catch (IOException e) {
        throw new ResourceInvalidException("Unable to parse custom LB config JSON", e);
      }

      if (!(rawJsonConfig instanceof Map)) {
        throw new ResourceInvalidException("Custom LB config does not contain a JSON object");
      }
      return rawJsonConfig;
    }


    private static String parseCustomConfigTypeName(String customConfigTypeName) {
      if (customConfigTypeName.contains("/")) {
        customConfigTypeName = customConfigTypeName.substring(
            customConfigTypeName.lastIndexOf("/") + 1);
      }
      return customConfigTypeName;
    }

    // Used to signal that the LB config goes too deep.
    static class MaxRecursionReachedException extends Exception {
      static final long serialVersionUID = 1L;
    }
  }

  /**
   * Builds a JSON LB configuration based on the old style of using the xDS Cluster proto message.
   * The lb_policy field is used to select the policy and configuration is extracted from various
   * policy specific fields in Cluster.
   */
  static class LegacyLoadBalancingPolicyConverter {

    /**
     * Factory method for creating a new {link LoadBalancerConfigConverter} for a given xDS {@link
     * Cluster}.
     *
     * @throws ResourceInvalidException If the {@link Cluster} has an invalid LB configuration.
     */
    static ImmutableMap<String, ?> convertToServiceConfig(Cluster cluster,
        boolean enableLeastRequest) throws ResourceInvalidException {
      switch (cluster.getLbPolicy()) {
        case RING_HASH:
          return convertRingHashConfig(cluster);
        case ROUND_ROBIN:
          return buildWrrLocalityConfig(buildRoundRobinConfig());
        case LEAST_REQUEST:
          if (enableLeastRequest) {
            return buildWrrLocalityConfig(convertLeastRequestConfig(cluster));
          }
          break;
        default:
      }
      throw new ResourceInvalidException(
          "Cluster " + cluster.getName() + ": unsupported lb policy: " + cluster.getLbPolicy());
    }

    /**
     * Creates a new ring_hash service config JSON object based on the old {@link RingHashLbConfig}
     * config message.
     */
    private static ImmutableMap<String, ?> convertRingHashConfig(Cluster cluster)
        throws ResourceInvalidException {
      RingHashLbConfig lbConfig = cluster.getRingHashLbConfig();

      // The hash function needs to be validated here as it is not exposed in the returned
      // configuration for later validation.
      if (lbConfig.getHashFunction() != RingHashLbConfig.HashFunction.XX_HASH) {
        throw new ResourceInvalidException(
            "Cluster " + cluster.getName() + ": invalid ring hash function: " + lbConfig);
      }

      return buildRingHashConfig(
          lbConfig.hasMinimumRingSize() ? (Long) lbConfig.getMinimumRingSize().getValue() : null,
          lbConfig.hasMaximumRingSize() ? (Long) lbConfig.getMaximumRingSize().getValue() : null);
    }

    /**
     * Creates a new least_request service config JSON object based on the old {@link
     * LeastRequestLbConfig} config message.
     */
    private static ImmutableMap<String, ?> convertLeastRequestConfig(Cluster cluster) {
      LeastRequestLbConfig lbConfig = cluster.getLeastRequestLbConfig();
      return buildLeastRequestConfig(
          lbConfig.hasChoiceCount() ? (Integer) lbConfig.getChoiceCount().getValue() : null);
    }
  }
}
