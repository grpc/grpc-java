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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.annotation.Nullable;

/**
 * A registry for all supported {@link Filter}s. Filters can be queried from the registry
 * by any of the {@link Filter.Provider#typeUrls() type URLs}.
 */
final class FilterRegistry {
  private static final Logger logger = Logger.getLogger(FilterRegistry.class.getName());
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

  FilterLookup newFilterLookup(Map<String, Filter> activeFilters, MetricRecorder metricRecorder) {
    return new FilterLookup(this, activeFilters, metricRecorder);
  }

  /**
   * Reuses filter instances in {@code activeFilters}, creates missing ones, tracks used keys for a
   * single reconciliation pass, and closes unused filters when {@link #closeUnused()} is called.
   */
  static final class FilterLookup {
    private final FilterRegistry registry;
    private final Map<String, Filter> activeFilters;
    private final MetricRecorder metricRecorder;
    private final Set<String> usedKeys = new HashSet<>();

    private FilterLookup(
        FilterRegistry registry, Map<String, Filter> activeFilters, MetricRecorder metricRecorder) {
      this.registry = checkNotNull(registry, "registry");
      this.activeFilters = checkNotNull(activeFilters, "activeFilters");
      this.metricRecorder = checkNotNull(metricRecorder, "metricRecorder");
    }

    Filter getOrCreate(NamedFilterConfig config) {
      String key = config.filterStateKey();
      usedKeys.add(key);
      Filter filter = activeFilters.get(key);
      if (filter == null) {
        String typeUrl = config.filterConfig.typeUrl();
        Filter.Provider provider = checkNotNull(registry.get(typeUrl), "provider %s", typeUrl);
        filter = checkNotNull(
            provider.newInstance(FilterContext.create(config.name, metricRecorder)),
            "filter %s", key);
        activeFilters.put(key, filter);
      }
      return filter;
    }

    void retainAll(@Nullable List<NamedFilterConfig> configs) {
      if (configs == null) {
        return;
      }
      for (NamedFilterConfig config : configs) {
        getOrCreate(config);
      }
    }

    void closeUnused() {
      FilterRegistry.closeUnused(activeFilters, usedKeys);
    }
  }

  /** Removes and closes all filters in {@code activeFilters}. */
  static void closeAll(Map<String, Filter> activeFilters) {
    closeUnused(activeFilters, Collections.emptySet());
  }

  /**
   * Removes and closes all filters in {@code activeFilters} whose key is not in {@code usedKeys}.
   */
  static void closeUnused(Map<String, Filter> activeFilters, Set<String> usedKeys) {
    List<Filter> toClose = null;
    Iterator<Map.Entry<String, Filter>> it = activeFilters.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<String, Filter> entry = it.next();
      if (!usedKeys.contains(entry.getKey())) {
        if (toClose == null) {
          toClose = new ArrayList<>();
        }
        toClose.add(entry.getValue());
        it.remove();
      }
    }
    if (toClose == null) {
      return;
    }
    for (Filter filter : toClose) {
      try {
        filter.close();
      } catch (RuntimeException e) {
        logger.log(Level.WARNING, "Failed to close filter", e);
      }
    }
  }

  /**
   * Returns the most specific override for {@code filter} (route over virtual host). Overrides
   * configured for another filter provider are ignored because LDS and RDS updates are not atomic.
   */
  @Nullable
  FilterConfig findOverride(
      NamedFilterConfig filter,
      Map<String, FilterConfig> routeOverrides,
      Map<String, FilterConfig> virtualHostOverrides) {
    return findOverride(filter, null, routeOverrides, virtualHostOverrides);
  }

  /**
   * Returns the most specific override for {@code filter} (weighted cluster, then route, then
   * virtual host). Overrides configured for another filter provider are ignored because LDS and
   * RDS updates are not atomic.
   */
  @Nullable
  FilterConfig findOverride(
      NamedFilterConfig filter,
      @Nullable Map<String, FilterConfig> weightOverrides,
      Map<String, FilterConfig> routeOverrides,
      Map<String, FilterConfig> virtualHostOverrides) {
    Filter.Provider provider = get(filter.filterConfig.typeUrl());
    if (provider == null) {
      return null;
    }
    FilterConfig override = compatibleOverride(weightOverrides, filter.name, provider);
    if (override != null) {
      return override;
    }
    override = compatibleOverride(routeOverrides, filter.name, provider);
    if (override != null) {
      return override;
    }
    return compatibleOverride(virtualHostOverrides, filter.name, provider);
  }

  @Nullable
  private FilterConfig compatibleOverride(
      @Nullable Map<String, FilterConfig> overrides, String filterName, Filter.Provider provider) {
    if (overrides == null) {
      return null;
    }
    FilterConfig override = overrides.get(filterName);
    return (override != null && get(override.typeUrl()) == provider) ? override : null;
  }
}
