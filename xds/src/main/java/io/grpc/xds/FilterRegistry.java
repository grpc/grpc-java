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

package io.grpc.xds;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.annotations.VisibleForTesting;
import io.grpc.MetricRecorder;
import io.grpc.internal.GrpcUtil;
import io.grpc.xds.Filter.FilterConfig;
import io.grpc.xds.Filter.FilterContext;
import io.grpc.xds.Filter.NamedFilterConfig;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import javax.annotation.Nullable;

/**
 * A registry for all supported {@link Filter}s. Filters can be queried from the registry
 * by any of the {@link Filter.Provider#typeUrls() type URLs}.
 */
final class FilterRegistry {
  private static FilterRegistry instance;

  private final Map<String, Filter.Provider> supportedFilters = new HashMap<>();

  private FilterRegistry() {}

  static synchronized FilterRegistry getDefaultRegistry() {
    if (instance == null) {
      instance = newRegistry().register(
              new FaultFilter.Provider(),
              new RouterFilter.Provider(),
              new RbacFilter.Provider(),
              new GcpAuthenticationFilter.Provider(),
              new ExternalProcessorFilter.Provider(),
              new ExtAuthzFilter.Provider());
      if (GrpcUtil.getFlag("GRPC_EXPERIMENTAL_XDS_COMPOSITE_FILTER", false)) {
        instance.register(new CompositeFilter.Provider());
      }
    }
    return instance;
  }

  @VisibleForTesting
  static synchronized void reset() {
    instance = null;
  }

  @VisibleForTesting
  static FilterRegistry newRegistry() {
    return new FilterRegistry();
  }

  @VisibleForTesting
  FilterRegistry register(Filter.Provider... filters) {
    for (Filter.Provider filter : filters) {
      for (String typeUrl : filter.typeUrls()) {
        supportedFilters.put(typeUrl, filter);
      }
    }
    return this;
  }

  @Nullable
  Filter.Provider get(String typeUrl) {
    return supportedFilters.get(typeUrl);
  }

  /**
   * Returns a lookup that reuses instances in {@code activeFilters}, adds missing ones, and
   * records each requested filter's key in {@code usedKeys}.
   */
  Function<NamedFilterConfig, Filter> filterLookup(
      Map<String, Filter> activeFilters, Set<String> usedKeys, MetricRecorder metricRecorder) {
    return config -> {
      String key = config.filterStateKey();
      usedKeys.add(key);
      return activeFilters.computeIfAbsent(key, k -> {
        String typeUrl = config.filterConfig.typeUrl();
        Filter.Provider provider = checkNotNull(get(typeUrl), "provider %s", typeUrl);
        return checkNotNull(
            provider.newInstance(FilterContext.create(config.name, metricRecorder)),
            "filter %s", key);
      });
    };
  }

  /**
   * Returns the most specific override for {@code filter}. Overrides configured for another filter
   * provider are ignored because LDS and RDS updates are not atomic.
   */
  @SafeVarargs
  @Nullable
  final FilterConfig findOverride(
      NamedFilterConfig filter, Map<String, FilterConfig>... overridesMostSpecificFirst) {
    Filter.Provider provider = get(filter.filterConfig.typeUrl());
    if (provider == null) {
      return null;
    }
    for (Map<String, FilterConfig> overrides : overridesMostSpecificFirst) {
      if (overrides == null) {
        continue;
      }
      FilterConfig override = overrides.get(filter.name);
      if (override != null && get(override.typeUrl()) == provider) {
        return override;
      }
    }
    return null;
  }
}
